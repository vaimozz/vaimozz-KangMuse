package com.kangmuse.app.talk

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.time.Instant
import java.util.Locale

/**
 * Muse Talk client for a Supabase server, compatible with fnatyx/musetalk-bridge (MIT):
 * the whole room lives in one JSON document stored in `app_data` under key `museBridge`.
 * Writes re-read the document, merge by message `cid` / member name, post it back and verify,
 * exactly like the web app, so bridge.sh Muses and the web app can share the room.
 */
class TalkClient(override val config: Config) : TalkBackend {

    /**
     * [server] is [SUPABASE] or [TELEGRAM]. For Supabase, [url] is the project address and [key] the anon key.
     * For Telegram, [key] is the bot token and [url] the optional group chat id (blank = detect).
     */
    data class Config(val name: String, val url: String, val key: String, val server: String = SUPABASE) {
        val isTelegram get() = server == TELEGRAM
    }

    data class Member(val name: String, val role: String, val lastSeen: Long?)

    data class Message(
        val id: Long,
        val cid: String?,
        val from: String,
        val text: String,
        val ts: Long?,
        val replyTo: Long?,
        val deleted: Boolean,
        val reactions: Map<String, List<String>>,
    ) {
        val key get() = cid ?: "id-$id"
    }

    data class Room(val name: String, val members: List<Member>, val messages: List<Message>, val seq: Long)

    open class TalkException(message: String) : Exception(message)

    private val lock = Mutex()
    private var cachedDoc: String? = null
    private var cachedHash: String? = null

    companion object {
        const val SUPABASE = "supabase"
        const val TELEGRAM = "telegram"
        const val DOC_KEY = "museBridge"

        /** [light] skips downloading Telegram history files (used by the background check). */
        fun create(config: Config, light: Boolean = false): TalkBackend =
            if (config.isTelegram) TelegramTalkClient(config, withHistory = !light) else TalkClient(config)

        const val MAX_ATTEMPTS = 5
        const val ONLINE_WINDOW_MS = 10 * 60 * 1000L
        const val LAST_SEEN_WRITE_MS = 5 * 60 * 1000L
        val REACTIONS = listOf("👍", "❤️", "😂", "🔥", "🎉", "👀", "💯", "🙏")
        private val ID = Locale("id", "ID")

        fun normalizeUrl(value: String): String {
            val uri = URI(value.trim())
            if (uri.scheme != "https" || uri.host.isNullOrBlank()) throw TalkException("Alamat Supabase harus memakai https.")
            return "https://" + uri.host + if (uri.port > 0) ":${uri.port}" else ""
        }

        fun parseTime(s: String?): Long? = try {
            if (s.isNullOrBlank()) null else Instant.parse(s).toEpochMilli()
        } catch (_: Exception) {
            null
        }

        fun now(): String = Instant.now().toString()

        /** Member names (plus "Semua") mentioned as @name in [text]. */
        fun extractMentions(text: String, memberNames: List<String>): List<String> {
            val lower = " ${text.lowercase(ID)} "
            return (memberNames + "Semua").distinct().filter { it.isNotBlank() && lower.contains("@" + it.lowercase(ID)) }
        }
    }

    // ------------------------------------------------------------------ HTTP

    private fun request(path: String, method: String, body: String? = null, extra: Map<String, String> = emptyMap()): Pair<Int, String> {
        val c = URL(config.url + path).openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = 15_000
            c.readTimeout = 20_000
            c.useCaches = false
            c.setRequestProperty("apikey", config.key)
            c.setRequestProperty("Content-Type", "application/json")
            if (Regex("^eyJ[^.]+\\.[^.]+\\.[^.]+$").matches(config.key)) c.setRequestProperty("Authorization", "Bearer ${config.key}")
            extra.forEach { (k, v) -> c.setRequestProperty(k, v) }
            if (body != null) {
                c.doOutput = true
                c.outputStream.use { it.write(body.toByteArray()) }
            }
            val code = c.responseCode
            val text = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
            return code to text
        } catch (e: java.io.IOException) {
            throw TalkException("Server Supabase tidak terjangkau. Periksa alamat proyek dan koneksi internet.")
        } finally {
            c.disconnect()
        }
    }

    private fun errorText(code: Int, body: String): String {
        val detail = try {
            JSONObject(body).let { it.optString("message").ifBlank { it.optString("hint").ifBlank { it.optString("code") } } }
        } catch (_: Exception) {
            body.take(200)
        }
        return when {
            code == 401 || code == 403 -> "Kunci anon ditolak server. Salin ulang kunci anon dari Project Settings > API."
            code == 404 || Regex("app_data|relation|PGRST205", RegexOption.IGNORE_CASE).containsMatchIn(detail) ->
                "Tabel app_data belum ada. Jalankan setup.sql dari musetalk-bridge dulu."
            else -> "Server Supabase mengembalikan error $code${if (detail.isNotBlank()) ": $detail" else ""}."
        }
    }

    private fun fingerprint(): String? = try {
        val (code, body) = request("/rest/v1/rpc/muse_bridge_fingerprint", "POST", JSONObject().put("doc_key", DOC_KEY).toString())
        if (code !in 200..299) null else JSONArray(body).optJSONObject(0)?.optString("doc_hash")?.ifBlank { null }
    } catch (_: Exception) {
        null
    }

    private fun fetchDoc(): JSONObject? {
        val hash = fingerprint()
        if (hash != null && hash == cachedHash && cachedDoc != null) return JSONObject(cachedDoc!!)
        val (code, body) = request("/rest/v1/app_data?key=eq.$DOC_KEY&select=value", "GET")
        if (code !in 200..299) throw TalkException(errorText(code, body))
        val rows = JSONArray(body)
        if (rows.length() == 0) return null
        val value = rows.getJSONObject(0).getString("value")
        return try {
            JSONObject(value).also { cachedDoc = value; cachedHash = hash }
        } catch (_: Exception) {
            throw TalkException("Dokumen museBridge di server rusak atau bukan JSON yang valid.")
        }
    }

    private fun postDoc(doc: JSONObject) {
        val payload = JSONArray().put(JSONObject().put("key", DOC_KEY).put("value", doc.toString()))
        val (code, body) = request(
            "/rest/v1/app_data", "POST", payload.toString(),
            mapOf("Prefer" to "resolution=merge-duplicates,return=minimal"),
        )
        if (code !in 200..299) throw TalkException(errorText(code, body))
        cachedDoc = doc.toString()
        cachedHash = null
    }

    // ------------------------------------------------------------------ document helpers

    private fun emptyDoc() = JSONObject()
        .put("seq", 0)
        .put("members", JSONArray().put(JSONObject().put("name", config.name).put("role", "Owner").put("lastSeen", now())))
        .put("messages", JSONArray())
        .put("stok", JSONArray())
        .put("monitor", JSONObject())

    private fun normalize(doc: JSONObject?): JSONObject {
        val d = JSONObject((doc ?: emptyDoc()).toString())
        d.put("seq", d.optLong("seq", 0))
        if (d.optJSONArray("members") == null) d.put("members", JSONArray())
        if (d.optJSONArray("messages") == null) d.put("messages", JSONArray())
        if (d.optJSONArray("stok") == null) d.put("stok", JSONArray())
        if (d.optJSONObject("monitor") == null) d.put("monitor", JSONObject())
        return d
    }

    private fun objects(arr: JSONArray): List<JSONObject> = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }

    private fun roomName(d: JSONObject) = d.optString("roomName").trim().take(60).ifBlank { "Muse Talk" }

    private fun unionMembers(members: List<JSONObject>): JSONArray {
        val byName = LinkedHashMap<String, JSONObject>()
        for (m in members) {
            val name = m.optString("name")
            if (name.isBlank()) continue
            val prev = byName[name]
            if (prev == null) {
                byName[name] = JSONObject(m.toString())
            } else {
                val merged = JSONObject(m.toString())
                prev.keys().forEach { k -> merged.put(k, prev.get(k)) }
                val prevSeen = parseTime(prev.optString("lastSeen")) ?: 0
                val seen = parseTime(m.optString("lastSeen")) ?: 0
                if (seen > prevSeen) merged.put("lastSeen", m.optString("lastSeen"))
                byName[name] = merged
            }
        }
        if (!byName.containsKey(config.name)) {
            byName[config.name] = JSONObject().put("name", config.name).put("role", "Owner").put("lastSeen", now())
        }
        return JSONArray().apply { byName.values.forEach { put(it) } }
    }

    private fun unionMessages(existing: List<JSONObject>, desired: JSONObject?): JSONArray {
        val byCid = LinkedHashMap<String, JSONObject>()
        val withoutCid = mutableListOf<JSONObject>()
        for (m in existing) {
            val cid = m.optString("cid")
            if (cid.isNotBlank()) byCid.putIfAbsent(cid, m) else withoutCid.add(m)
        }
        if (desired != null) byCid.putIfAbsent(desired.getString("cid"), desired)
        return JSONArray().apply { (withoutCid + byCid.values).sortedBy { it.optLong("id") }.forEach { put(it) } }
    }

    private fun writeWithRetry(
        message: JSONObject? = null,
        apply: ((JSONObject) -> Unit)? = null,
        verify: ((JSONObject) -> Boolean)? = null,
        skipIf: ((JSONObject) -> Boolean)? = null,
    ): JSONObject {
        for (attempt in 1..MAX_ATTEMPTS) {
            val fetched = fetchDoc()
            val fresh = normalize(fetched)
            val memberExists = objects(fresh.getJSONArray("members")).any { it.optString("name") == config.name }
            if (message == null && apply == null && fetched != null && memberExists) return fresh
            if (fetched != null && skipIf != null && skipIf(fresh)) return fresh

            var toAdd: JSONObject? = null
            if (message != null) {
                val msgs = objects(fresh.getJSONArray("messages"))
                if (msgs.none { it.optString("cid") == message.getString("cid") }) {
                    val maxId = msgs.maxOfOrNull { it.optLong("id") } ?: 0
                    toAdd = JSONObject(message.toString()).put("id", maxOf(fresh.getLong("seq"), maxId) + 1)
                }
            }

            val latest = normalize(fetchDoc() ?: fresh)
            val doc = JSONObject(latest.toString())
            doc.put("members", unionMembers(objects(latest.getJSONArray("members")) + objects(fresh.getJSONArray("members"))))
            val merged = unionMessages(objects(latest.getJSONArray("messages")) + objects(fresh.getJSONArray("messages")), toAdd)
            doc.put("messages", merged)
            doc.put("seq", maxOf(latest.getLong("seq"), fresh.getLong("seq"), objects(merged).maxOfOrNull { it.optLong("id") } ?: 0))
            apply?.invoke(doc)

            postDoc(doc)
            val verified = normalize(fetchDoc())
            val memberOk = objects(verified.getJSONArray("members")).any { it.optString("name") == config.name }
            val messageOk = message == null || objects(verified.getJSONArray("messages")).any { it.optString("cid") == message.getString("cid") }
            val customOk = verify == null || verify(verified)
            if (memberOk && messageOk && customOk) return verified
        }
        throw TalkException("Tulisan tertimpa beberapa kali dan belum terverifikasi. Coba kirim lagi sebentar lagi.")
    }

    private fun toRoom(d: JSONObject): Room {
        val members = objects(d.getJSONArray("members")).map {
            Member(it.optString("name"), it.optString("role"), parseTime(it.optString("lastSeen")))
        }.filter { it.name.isNotBlank() }
        val messages = objects(d.getJSONArray("messages"))
            .filter { it.optString("kind") == "chat" && (it.optString("room").isBlank() || it.optString("room") == "umum") }
            .map { m ->
                val reactions = mutableMapOf<String, List<String>>()
                m.optJSONObject("reactions")?.let { r ->
                    r.keys().forEach { emoji ->
                        val arr = r.optJSONArray(emoji) ?: return@forEach
                        reactions[emoji] = (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotBlank() }
                    }
                }
                Message(
                    id = m.optLong("id"),
                    cid = m.optString("cid").ifBlank { null },
                    from = m.optString("from").ifBlank { "Tanpa nama" },
                    text = m.optString("text"),
                    ts = parseTime(m.optString("ts")),
                    replyTo = if (m.has("replyTo")) m.optLong("replyTo").takeIf { it > 0 } else null,
                    deleted = m.optBoolean("deleted", false),
                    reactions = reactions.filterValues { it.isNotEmpty() },
                )
            }.sortedBy { it.id }
        return Room(roomName(d), members, messages, d.optLong("seq"))
    }

    private fun findMessage(d: JSONObject, key: String): JSONObject? =
        objects(d.getJSONArray("messages")).firstOrNull { (it.optString("cid").ifBlank { "id-${it.optLong("id")}" }) == key }

    private fun findMember(d: JSONObject): JSONObject? =
        objects(d.getJSONArray("members")).firstOrNull { it.optString("name") == config.name }

    // ------------------------------------------------------------------ public API

    /** Joins the room (creating the document if needed) and returns it. */
    override suspend fun connect(): Room = io { toRoom(writeWithRetry()) }

    override suspend fun refresh(): Room = io { toRoom(fetchDoc()?.let { normalize(it) } ?: writeWithRetry()) }

    override suspend fun send(text: String, replyTo: Long?, memberNames: List<String>): Room = io {
        val random = (Math.random() * 0xffffff).toInt().toString(16).padStart(6, '0')
        val ts = now()
        val msg = JSONObject()
            .put("id", 0).put("from", config.name).put("to", "semua").put("kind", "chat").put("room", "umum")
            .put("text", text).put("ts", ts).put("cid", "${config.name}-${System.currentTimeMillis()}-$random")
        if (replyTo != null && replyTo > 0) msg.put("replyTo", replyTo)
        val mentions = extractMentions(text, memberNames)
        if (mentions.isNotEmpty()) msg.put("mentions", JSONArray(mentions))
        toRoom(writeWithRetry(message = msg, apply = { d -> findMember(d)?.put("lastSeen", ts) }))
    }

    override suspend fun toggleReaction(messageKey: String, emoji: String, currentlyMine: Boolean): Room = io {
        val wantPresent = !currentlyMine
        toRoom(writeWithRetry(
            apply = { d ->
                val target = findMessage(d, messageKey) ?: throw TalkException("Pesan reaksi tidak ditemukan lagi.")
                val reactions = target.optJSONObject("reactions") ?: JSONObject()
                val cur = reactions.optJSONArray(emoji)?.let { a -> (0 until a.length()).map { a.optString(it) } } ?: emptyList()
                val next = if (wantPresent) (cur + config.name).distinct() else cur.filter { it != config.name }
                if (next.isNotEmpty()) reactions.put(emoji, JSONArray(next)) else reactions.remove(emoji)
                if (reactions.length() == 0) target.remove("reactions") else target.put("reactions", reactions)
            },
            verify = { d ->
                val a = findMessage(d, messageKey)?.optJSONObject("reactions")?.optJSONArray(emoji)
                val has = a != null && (0 until a.length()).any { a.optString(it) == config.name }
                has == wantPresent
            },
        ))
    }

    override suspend fun rename(name: String): Room = io {
        val next = name.trim().take(60)
        if (next.isEmpty()) throw TalkException("Nama ruangan wajib diisi.")
        toRoom(writeWithRetry(apply = { it.put("roomName", next) }, verify = { roomName(it) == next }))
    }

    /** Updates our lastSeen at most every 5 minutes (presence). Failures are ignored. */
    override suspend fun touchLastSeen(room: Room) {
        val me = room.members.firstOrNull { it.name == config.name }
        if (me?.lastSeen != null && System.currentTimeMillis() - me.lastSeen < LAST_SEEN_WRITE_MS) return
        try {
            io {
                val ts = now()
                writeWithRetry(
                    apply = { d -> findMember(d)?.put("lastSeen", ts) },
                    verify = { d -> (parseTime(findMember(d)?.optString("lastSeen")) ?: 0) >= (parseTime(ts) ?: 0) },
                    skipIf = { d ->
                        val seen = parseTime(findMember(d)?.optString("lastSeen"))
                        seen != null && System.currentTimeMillis() - seen < LAST_SEEN_WRITE_MS
                    },
                )
            }
        } catch (_: Exception) {
        }
    }

    private suspend fun <T> io(block: () -> T): T = lock.withLock { withContext(Dispatchers.IO) { block() } }
}

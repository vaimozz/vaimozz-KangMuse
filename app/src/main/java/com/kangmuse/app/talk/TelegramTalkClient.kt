package com.kangmuse.app.talk

import com.kangmuse.app.data.Store
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.zip.CRC32

/**
 * Muse Talk over a Telegram group, compatible with bridge-telegram.py from fnatyx/musetalk-bridge (MIT).
 *
 * The room lives in one pinned bot message (the "mailbox") whose text is the header
 * `MUSE-TALK-MAILBOX v1` followed by one JSON entry per line, kept under ~3900 characters and placed
 * in the forum topic "Muse Talk Data" when the group has topics. Every write re-reads the mailbox,
 * upserts by `cid`, prunes/trims, edits (or re-sends and pins) it and verifies. Members and presence
 * come from `statusstate` JSON files and older history from `arsipstate` JSON files, both referenced
 * by pointer entries in the mailbox. Messages people type directly in the group are read with
 * getUpdates and mirrored into the mailbox, and each post also gets a readable copy "[name] text".
 */
class TelegramTalkClient(override val config: TalkClient.Config, private val withHistory: Boolean = true) : TalkBackend {

    class TgException(val code: Int, val description: String, val retryAfter: Int = 0) :
        TalkClient.TalkException("Telegram $code: $description")

    private val lock = Mutex()
    private val token = config.key.trim()
    private var chatRaw: String = config.url.trim()
    private var mailboxMsgId = 0L
    private var mailboxThreadId = 0L
    private var dataTopicId = 0L
    private var topicChecked = false
    private var topicRetryAfter = 0L
    private var chatTitle = ""
    private val pointerCache = HashMap<String, JSONObject>()
    private var idToCid: Map<Long, String> = emptyMap()
    private var merged: Map<String, JSONObject> = emptyMap()
    private var lastPresenceTry = 0L

    companion object {
        const val MAILBOX_HEADER = "MUSE-TALK-MAILBOX v1"
        const val DATA_TOPIC = "Muse Talk Data"
        const val LIMIT = 3900
        const val PRESENCE_MS = 10 * 60 * 1000L
        private val POINTER_KINDS = setOf("stokstate", "statusstate", "arsipstate")
        private val SAFE_RETRY = setOf("getChat", "getUpdates", "getMe", "editMessageText", "pinChatMessage", "unpinChatMessage", "getFile")
        private val ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneOffset.UTC)

        fun validateToken(token: String) {
            if (!Regex("^\\d+:[A-Za-z0-9_-]{20,}$").matches(token.trim())) {
                throw TalkClient.TalkException("Token bot tidak valid. Bentuknya seperti 123456789:AAH… dari @BotFather.")
            }
        }

        fun nowIso(): String = ISO.format(Instant.now())

        fun canonicalTs(value: Any?): String {
            if (value == null || value == JSONObject.NULL) return ""
            val s = value.toString().trim()
            if (s.isEmpty()) return ""
            return try {
                if (value is Number || Regex("^\\d+(\\.\\d+)?$").matches(s)) {
                    var epoch = s.toDouble()
                    if (epoch > 100_000_000_000) epoch /= 1000
                    ISO.format(Instant.ofEpochMilli((epoch * 1000).toLong()))
                } else {
                    val t = s.replace("Z", "+00:00")
                    val instant = try {
                        OffsetDateTime.parse(t).toInstant()
                    } catch (_: Exception) {
                        java.time.LocalDateTime.parse(t).toInstant(ZoneOffset.UTC)
                    }
                    ISO.format(instant)
                }
            } catch (_: Exception) {
                s
            }
        }

        fun parseTs(value: String?): Long {
            if (value.isNullOrBlank()) return 0
            return try {
                OffsetDateTime.parse(value.replace("Z", "+00:00")).toInstant().toEpochMilli()
            } catch (_: Exception) {
                0
            }
        }

        private fun firstString(o: JSONObject, vararg keys: String): String {
            for (k in keys) {
                val v = o.opt(k)
                if (v is String && v.isNotEmpty()) return v
            }
            return ""
        }

        private fun crcHex(seed: String): String = CRC32().apply { update(seed.toByteArray()) }.value.toString(16)

        /** Port of _normalize_entry: aliases, defaults and a stable synthetic cid. */
        fun normalizeEntry(e: JSONObject, seen: MutableMap<String, Int>?): JSONObject? {
            val sender = firstString(e, "from", "name", "sender", "author")
            val body = firstString(e, "text", "body", "message", "content")
            if (sender.isEmpty() && body.isEmpty()) return null
            val n = JSONObject(e.toString())
            if (!n.has("from")) n.put("from", sender.ifEmpty { "Telegram" })
            if (n.optString("text").isEmpty()) n.put("text", body)
            if (!n.has("room")) n.put("room", "umum")
            if (!n.has("kind")) n.put("kind", "chat")
            if (!n.has("to")) n.put("to", "semua")
            if (n.optString("cid").isEmpty()) {
                val ts = if (n.has("ts") && !n.isNull("ts")) n.get("ts").toString() else ""
                val seed = "${n.optString("from")}|$ts|${n.optString("text")}"
                var cid = "tgx-" + crcHex(seed)
                if (seen != null) {
                    val count = seen[seed] ?: 0
                    seen[seed] = count + 1
                    if (count > 0) cid += "-$count"
                }
                n.put("cid", cid)
            }
            return n
        }

        /** Port of parse_mailbox: scans balanced JSON objects anywhere in the text. */
        fun parseMailbox(text: String): MutableList<JSONObject> {
            val out = mutableListOf<JSONObject>()
            val seen = HashMap<String, Int>()
            var i = 0
            while (true) {
                val start = text.indexOf('{', i)
                if (start < 0) break
                val end = matchBrace(text, start)
                val obj = if (end > 0) try {
                    JSONObject(text.substring(start, end + 1))
                } catch (_: Exception) {
                    null
                } else null
                if (obj == null) {
                    i = start + 1; continue
                }
                normalizeEntry(obj, seen)?.let { out.add(it) }
                i = end + 1
            }
            return out
        }

        private fun matchBrace(s: String, start: Int): Int {
            var depth = 0
            var inStr = false
            var esc = false
            for (j in start until s.length) {
                val c = s[j]
                if (inStr) {
                    if (esc) esc = false else if (c == '\\') esc = true else if (c == '"') inStr = false
                    continue
                }
                when (c) {
                    '"' -> inStr = true
                    '{' -> depth++
                    '}' -> {
                        depth--; if (depth == 0) return j
                    }
                }
            }
            return -1
        }

        /** Port of normalize_archive_message. */
        fun normalizeMessage(msg: JSONObject): JSONObject {
            val out = JSONObject(msg.toString())
            out.put("from", firstString(out, "from", "name", "sender", "author"))
            out.put("to", firstString(out, "to", "recipient").ifEmpty { "semua" })
            out.put("text", firstString(out, "text", "body", "message", "content"))
            out.put("room", firstString(out, "room").ifEmpty { "umum" })
            out.put("kind", firstString(out, "kind").ifEmpty { "chat" })
            val tsRaw = listOf("ts", "createdAt", "created_at", "time", "timestamp").firstNotNullOfOrNull { k ->
                out.opt(k)?.takeIf { it != JSONObject.NULL && it.toString().isNotEmpty() }
            }
            out.put("ts", canonicalTs(tsRaw))
            val att = out.optJSONObject("att") ?: out.optJSONObject("attachment")
                ?: out.optJSONArray("attachments")?.optJSONObject(0)
            if (att != null && att.length() > 0) out.put("att", att)
            if (out.optString("cid").isEmpty() && out.has("id") && out.opt("id").toString().let { it.isNotEmpty() && it != "0" }) {
                out.put("cid", "legacy-${out.opt("id")}")
            }
            if (out.optBoolean("deleted", false)) out.put("text", "")
            listOf("body", "message", "content", "recipient", "sender", "author", "attachment", "attachments", "createdAt", "created_at", "timestamp")
                .forEach { out.remove(it) }
            return out
        }

        private fun isEmptyValue(v: Any?) = v == null || v == JSONObject.NULL || (v is String && v.isEmpty()) ||
            (v is JSONArray && v.length() == 0) || (v is JSONObject && v.length() == 0)

        /** Port of merge_archive_message: a blank/slim copy never wins, recalls are authoritative. */
        fun mergeMessage(oldRaw: JSONObject?, newRaw: JSONObject): JSONObject {
            if (oldRaw == null) return normalizeMessage(newRaw)
            val old = normalizeMessage(oldRaw)
            val new = normalizeMessage(newRaw)
            val out = JSONObject(old.toString())
            new.keys().forEach { k -> val v = new.get(k); if (!isEmptyValue(v)) out.put(k, v) }
            if (old.optBoolean("deleted") || new.optBoolean("deleted")) {
                out.put("deleted", true); out.put("text", "")
            } else if (old.optString("text").length > new.optString("text").length) {
                out.put("text", old.optString("text"))
            }
            val atts = listOfNotNull(old.optJSONObject("att"), new.optJSONObject("att"))
            if (atts.isNotEmpty()) {
                val m = JSONObject()
                atts.forEach { a -> a.keys().forEach { k -> val v = a.get(k); if (!isEmptyValue(v)) m.put(k, v) } }
                out.put("att", m)
            }
            val reactions = LinkedHashMap<String, MutableList<String>>()
            listOf(old, new).forEach { src ->
                val r = src.optJSONObject("reactions") ?: return@forEach
                r.keys().forEach { emoji ->
                    val bucket = reactions.getOrPut(emoji) { mutableListOf() }
                    val names = r.optJSONArray(emoji) ?: return@forEach
                    for (i in 0 until names.length()) names.optString(i).let { if (it.isNotEmpty() && it !in bucket) bucket.add(it) }
                }
            }
            if (reactions.isNotEmpty()) out.put("reactions", JSONObject().apply { reactions.forEach { (k, v) -> put(k, JSONArray(v)) } })
            return normalizeMessage(out)
        }

        private fun isPointer(e: JSONObject) = e.optString("kind") in POINTER_KINDS

        private fun meta(e: JSONObject, kind: String): JSONObject = e.optJSONObject(kind) ?: JSONObject()

        private fun archiveKeep(entries: List<JSONObject>): Set<String> {
            val groups = entries.filter { it.optString("kind") == "arsipstate" && meta(it, "arsipstate").optString("file_id").isNotEmpty() }
                .groupBy { meta(it, "arsipstate").optLong("rev") }
            if (groups.isEmpty()) return emptySet()
            val revs = groups.keys.sortedDescending()
            val newest = groups.getValue(revs[0])
            val keep = newest.map { it.optString("cid") }.toMutableSet()
            val parts = newest.maxOf { meta(it, "arsipstate").optInt("parts", 1).coerceAtLeast(1) }
            if (newest.size < parts && revs.size > 1) keep += groups.getValue(revs[1]).map { it.optString("cid") }
            return keep
        }

        private fun bestPointers(entries: List<JSONObject>, kind: String, keep: Int = 2): Set<String> {
            val ptrs = entries.filter { it.optString("kind") == kind && meta(it, kind).optString("file_id").isNotEmpty() }
            val sorted = if (kind == "statusstate") {
                ptrs.sortedWith(compareByDescending<JSONObject> { meta(it, kind).optLong("count") }.thenByDescending { meta(it, kind).optLong("rev") })
            } else ptrs.sortedByDescending { meta(it, kind).optLong("rev") }
            return sorted.take(keep).map { it.optString("cid") }.toSet()
        }

        private fun prune(entries: List<JSONObject>): MutableList<JSONObject> {
            val keep = archiveKeep(entries) + bestPointers(entries, "statusstate") + bestPointers(entries, "stokstate")
            return entries.filter { !isPointer(it) || it.optString("cid") in keep }.toMutableList()
        }

        fun mailboxText(entries: List<JSONObject>): String =
            MAILBOX_HEADER + entries.joinToString("") { "\n" + it.toString().replace("\\/", "/") }

        /** Port of trim_mailbox_entries: never drops the archive pointer group. */
        fun trim(entries: List<JSONObject>, limit: Int = LIMIT): List<JSONObject> {
            val kept = prune(entries.map { JSONObject(it.toString()) })
            while (mailboxText(kept).length > limit && kept.size > 1) {
                val archive = archiveKeep(kept)
                val bestStatus = bestPointers(kept, "statusstate", 1)
                val bestStok = bestPointers(kept, "stokstate", 1)
                var drop = kept.indexOfFirst { isPointer(it) && it.optString("cid").let { c -> c !in archive && c !in bestStatus && c !in bestStok } }
                if (drop < 0) {
                    drop = kept.indices.filter { !isPointer(kept[it]) }
                        .minWithOrNull(compareBy<Int> { kept[it].optString("ts") }.thenBy { it }) ?: -1
                }
                if (drop < 0) drop = kept.indexOfFirst { it.optString("cid") !in archive }
                if (drop < 0) break
                kept.removeAt(drop)
            }
            if (mailboxText(kept).length > limit) {
                kept.forEach { if (isPointer(it) && it.optString("text").length > 24) it.put("text", "[" + it.optString("kind", "state") + "]") }
            }
            while (mailboxText(kept).length > limit) {
                val biggest = kept.filter { !isPointer(it) && it.optString("text").isNotEmpty() }.maxByOrNull { it.optString("text").length } ?: break
                val body = biggest.optString("text")
                if (body.length <= 40) break
                biggest.put("text", body.substring(0, body.length / 2) + " [dipotong prototipe Telegram]")
            }
            return kept
        }

        /** Port of Telegram.upsert (bounded entry, replace by cid). */
        fun upsert(entries: MutableList<JSONObject>, msg: JSONObject) {
            val entry = normalizeMessage(msg)
            entry.remove("id")
            entry.optString("text").let { if (it.length > 2400) entry.put("text", it.take(2400) + " [dipotong prototipe Telegram]") }
            entry.optString("from").let { if (it.length > 80) entry.put("from", it.take(80)) }
            val idx = entries.indexOfFirst { it.optString("cid") == entry.optString("cid") }
            if (idx >= 0) entries[idx] = entry else entries.add(entry)
        }

        private fun canonical(v: Any?): String = when (v) {
            is JSONObject -> v.keys().asSequence().sorted().joinToString(",", "{", "}") { "\"$it\":" + canonical(v.get(it)) }
            is JSONArray -> (0 until v.length()).joinToString(",", "[", "]") { canonical(v.get(it)) }
            else -> JSONObject.wrap(v)?.toString() ?: "null"
        }

        private fun formatSize(n: Long): String = when {
            n <= 0 -> ""
            n < 1024 -> "$n B"
            n < 1024 * 1024 -> "%.1f KB".format(n / 1024.0)
            else -> "%.1f MB".format(n / 1024.0 / 1024.0)
        }

        fun attFromMessage(m: JSONObject): JSONObject? {
            val photo = m.optJSONArray("photo")
            if (photo != null && photo.length() > 0) {
                val big = photo.getJSONObject(photo.length() - 1)
                return JSONObject().put("type", "image").put("name", "gambar.jpg").put("mime", "image/jpeg")
                    .put("tg_file_id", big.optString("file_id")).put("size", formatSize(big.optLong("file_size")))
                    .apply { photo.getJSONObject(0).optString("file_id").takeIf { it.isNotEmpty() }?.let { put("tg_thumb_id", it) } }
            }
            for (kind in listOf("document", "video", "audio", "voice", "animation", "sticker")) {
                val f = m.optJSONObject(kind) ?: continue
                val mime = f.optString("mime_type")
                val image = mime.startsWith("image/")
                return JSONObject().put("type", if (image) "image" else "file")
                    .put("name", f.optString("file_name").ifEmpty { kind + if (image) ".jpg" else "" })
                    .put("mime", mime).put("size", formatSize(f.optLong("file_size")))
                    .put("tg_file_id", f.optString("file_id"))
            }
            return null
        }
    }

    // ------------------------------------------------------------------ HTTP

    private fun chatParam(): Any = if (chatRaw.startsWith("@")) chatRaw else chatRaw.toLong()

    private fun open(url: String, timeoutSec: Int): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false
            connectTimeout = 15_000
            readTimeout = timeoutSec * 1000
            useCaches = false
        }

    private fun rawPost(method: String, body: ByteArray, contentType: String, timeoutSec: Int): Any? {
        val c = open("https://api.telegram.org/bot$token/$method", timeoutSec)
        val text = try {
            c.requestMethod = "POST"
            c.doOutput = true
            c.setRequestProperty("Content-Type", contentType)
            c.outputStream.use { it.write(body) }
            val code = c.responseCode
            (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
        } catch (e: java.io.IOException) {
            throw TgException(-1, "tidak terjangkau")
        } finally {
            c.disconnect()
        }
        val json = try {
            JSONObject(text)
        } catch (_: Exception) {
            throw TgException(-2, "jawaban tidak valid")
        }
        if (!json.optBoolean("ok")) {
            throw TgException(
                json.optInt("error_code", 0), json.optString("description", "gagal"),
                json.optJSONObject("parameters")?.optInt("retry_after") ?: 0,
            )
        }
        return json.opt("result")
    }

    /** Retries 429 always, and network/5xx only for idempotent methods (no duplicate sends). */
    private fun api(method: String, params: JSONObject = JSONObject(), timeoutSec: Int = 35): Any? {
        var delay = 1000L
        for (attempt in 0 until 3) {
            try {
                return rawPost(method, params.toString().toByteArray(), "application/json", timeoutSec)
            } catch (e: TgException) {
                val wait = when {
                    e.code == 429 -> minOf(if (e.retryAfter > 0) e.retryAfter else 2, 10) * 1000L
                    method in SAFE_RETRY && (e.code == -1 || e.code in 500..599) -> delay.also { delay *= 2 }
                    else -> throw e
                }
                if (attempt == 2) throw e
                Thread.sleep(wait)
            }
        }
        return null
    }

    private fun apiObj(method: String, params: JSONObject = JSONObject(), timeoutSec: Int = 35) =
        api(method, params, timeoutSec) as? JSONObject ?: JSONObject()

    private fun multipart(method: String, fields: Map<String, String>, field: String, filename: String, mime: String, data: ByteArray): JSONObject {
        val boundary = "----MuseTalk" + UUID.randomUUID().toString().replace("-", "")
        val out = ByteArrayOutputStream()
        fields.forEach { (k, v) -> out.write("--$boundary\r\nContent-Disposition: form-data; name=\"$k\"\r\n\r\n$v\r\n".toByteArray()) }
        out.write("--$boundary\r\nContent-Disposition: form-data; name=\"$field\"; filename=\"$filename\"\r\nContent-Type: $mime\r\n\r\n".toByteArray())
        out.write(data)
        out.write("\r\n--$boundary--\r\n".toByteArray())
        return rawPost(method, out.toByteArray(), "multipart/form-data; boundary=$boundary", 120) as? JSONObject ?: JSONObject()
    }

    private fun downloadJson(fileId: String): JSONObject {
        val info = apiObj("getFile", JSONObject().put("file_id", fileId))
        val remote = info.optString("file_path")
        if (remote.isEmpty()) throw TgException(404, "file tidak ditemukan")
        val c = open("https://api.telegram.org/file/bot$token/$remote", 60)
        try {
            if (c.responseCode !in 200..299) throw TgException(c.responseCode, "unduh file gagal")
            val bytes = c.inputStream.use { input ->
                val buf = ByteArrayOutputStream()
                val chunk = ByteArray(16 * 1024)
                while (true) {
                    val n = input.read(chunk)
                    if (n < 0) break
                    buf.write(chunk, 0, n)
                    if (buf.size() > 20 * 1024 * 1024) throw TgException(413, "file lebih dari 20 MB")
                }
                buf.toByteArray()
            }
            return JSONObject(String(bytes))
        } catch (e: java.io.IOException) {
            throw TgException(-1, "tidak terjangkau")
        } finally {
            c.disconnect()
        }
    }

    /** Turns Telegram errors into Indonesian messages without ever exposing the token. */
    private fun friendly(e: Exception): Exception = when (e) {
        is TgException -> {
            val d = e.description.lowercase()
            TalkClient.TalkException(
                when {
                    e.code == -1 -> "Telegram tidak terjangkau. Periksa koneksi internet."
                    e.code == 401 -> "Token bot ditolak Telegram. Salin ulang token dari @BotFather."
                    e.code == 409 -> "Bot ini sedang dipakai webhook atau aplikasi lain untuk membaca pesan."
                    "chat not found" in d -> "Grup tidak ditemukan. Periksa ID grup dan pastikan bot sudah jadi anggota grup."
                    e.code == 403 -> "Bot tidak ada di grup atau tidak punya izin. Tambahkan bot ke grup dan jadikan admin."
                    "rights" in d || "not enough" in d -> "Bot belum admin. Jadikan bot admin grup (izin pin pesan dan kelola topik)."
                    else -> "Telegram menolak permintaan (${e.code}): ${e.description}"
                },
            )
        }
        else -> e
    }

    // ------------------------------------------------------------------ chat, mailbox, topic

    private fun detectChat() {
        if (chatRaw.isNotEmpty()) return
        val updates = api("getUpdates", JSONObject().put("offset", -100).put("timeout", 0).put("limit", 100)) as? JSONArray ?: JSONArray()
        var found: Long? = null
        for (i in 0 until updates.length()) {
            val u = updates.optJSONObject(i) ?: continue
            for (key in listOf("message", "edited_message", "my_chat_member", "chat_member")) {
                val item = u.optJSONObject(key) ?: continue
                val chat = item.optJSONObject("chat") ?: JSONObject()
                if (chat.optString("type") in setOf("group", "supergroup") && chat.optLong("id") != 0L) found = chat.optLong("id")
                if (item.optLong("migrate_to_chat_id") != 0L) found = item.optLong("migrate_to_chat_id")
            }
        }
        if (found == null) {
            throw TalkClient.TalkException("Grup Telegram belum terdeteksi. Tambahkan bot ke grup, kirim satu pesan di grup, lalu coba lagi. Atau isi ID grup.")
        }
        chatRaw = found.toString()
        Store.setTalkChatId(chatRaw)
    }

    private fun mailboxEntries(): MutableList<JSONObject> {
        detectChat()
        val chat = apiObj("getChat", JSONObject().put("chat_id", chatParam()))
        chatTitle = chat.optString("title")
        mailboxMsgId = 0
        mailboxThreadId = 0
        val pinned = chat.optJSONObject("pinned_message") ?: JSONObject()
        val text = pinned.optString("text")
        if (!text.startsWith(MAILBOX_HEADER)) return mutableListOf()
        mailboxMsgId = pinned.optLong("message_id")
        mailboxThreadId = pinned.optLong("message_thread_id", 1)
        if (mailboxThreadId > 1) {
            dataTopicId = mailboxThreadId
            topicChecked = true
        }
        return parseMailbox(text)
    }

    private fun ensureDataTopic(): Long {
        if (topicChecked) return dataTopicId
        if (System.currentTimeMillis() < topicRetryAfter) return 0
        try {
            // offset 0 only peeks, so updates other readers have not mirrored yet are not discarded.
            val updates = api(
                "getUpdates",
                JSONObject().put("offset", 0).put("timeout", 0).put("limit", 100).put("allowed_updates", JSONArray(listOf("message", "edited_message"))),
            ) as? JSONArray ?: JSONArray()
            for (i in 0 until updates.length()) {
                val u = updates.optJSONObject(i) ?: continue
                val m = u.optJSONObject("message") ?: u.optJSONObject("edited_message") ?: continue
                if (m.optJSONObject("chat")?.opt("id")?.toString() != chatRaw) continue
                val topic = m.optJSONObject("forum_topic_created") ?: m.optJSONObject("forum_topic_edited") ?: continue
                if (topic.optString("name") == DATA_TOPIC) {
                    val thread = m.optLong("message_thread_id").takeIf { it != 0L } ?: m.optLong("message_id")
                    if (thread > 1) dataTopicId = thread
                }
            }
        } catch (_: TgException) {
        }
        if (dataTopicId > 1) {
            topicChecked = true
            return dataTopicId
        }
        try {
            val created = apiObj("createForumTopic", JSONObject().put("chat_id", chatParam()).put("name", DATA_TOPIC))
            dataTopicId = created.optLong("message_thread_id")
            topicChecked = dataTopicId != 0L
        } catch (_: TgException) {
            // Topics disabled or no rights: stay in General and retry in 5 minutes.
            dataTopicId = 0
            topicRetryAfter = System.currentTimeMillis() + 5 * 60 * 1000
        }
        return dataTopicId
    }

    private fun writeOnce(entries: List<JSONObject>): List<JSONObject> {
        val current = mailboxEntries()
        entries.forEach { upsert(current, it) }
        val kept = trim(current)
        val text = mailboxText(kept)
        val topic = ensureDataTopic()
        val inTopic = topic <= 1 || mailboxThreadId == topic
        if (mailboxMsgId != 0L && inTopic) {
            try {
                api("editMessageText", JSONObject().put("chat_id", chatParam()).put("message_id", mailboxMsgId).put("text", text))
                return kept
            } catch (e: TgException) {
                val d = e.description.lowercase()
                if ("not modified" in d) return kept
                if ("not found" !in d && "edited" !in d) throw e
                mailboxMsgId = 0
                mailboxThreadId = 0
            }
        }
        val oldId = mailboxMsgId
        val params = JSONObject().put("chat_id", chatParam()).put("text", text).put("disable_notification", true)
        if (topic > 1) params.put("message_thread_id", topic)
        val sent = apiObj("sendMessage", params)
        mailboxMsgId = sent.optLong("message_id")
        mailboxThreadId = sent.optLong("message_thread_id", if (topic > 1) topic else 1)
        if (mailboxMsgId != 0L) {
            try {
                api("pinChatMessage", JSONObject().put("chat_id", chatParam()).put("message_id", mailboxMsgId).put("disable_notification", true))
            } catch (_: TgException) {
                throw TalkClient.TalkException("Bot belum bisa pin pesan. Jadikan bot admin grup dengan izin pin pesan, lalu coba lagi.")
            }
            if (oldId != 0L && oldId != mailboxMsgId) {
                try {
                    api("unpinChatMessage", JSONObject().put("chat_id", chatParam()).put("message_id", oldId))
                } catch (_: TgException) {
                }
            }
        }
        return kept
    }

    /** Write, then verify the entries that survived our own trim; up to 3 rounds like the bridge. */
    private fun writeMailbox(entries: List<JSONObject>) {
        var intended = entries.map { JSONObject(it.toString()) }
        var guaranteed: Map<String, String>? = null
        repeat(3) {
            val kept = writeOnce(intended)
            if (guaranteed == null) {
                val want = intended.map { it.optString("cid") }.toSet()
                guaranteed = kept.filter { it.optString("cid") in want }.associate { e ->
                    e.optString("cid") to canonical(normalizeEntry(JSONObject(e.toString()), null))
                }
            }
            val now = try {
                mailboxEntries()
            } catch (_: TgException) {
                return
            }
            val have = now.associateBy { it.optString("cid") }
            val missing = guaranteed!!.filter { (cid, c) -> have[cid]?.let { canonical(it) } != c }.keys
            if (missing.isEmpty()) return
            val wanted = intended.filter { it.optString("cid") in missing }
            intended = now + wanted
        }
    }

    // ------------------------------------------------------------------ human messages

    private fun pollHuman(): Pair<List<JSONObject>, Long> {
        var offset = Store.talkTgOffset
        val updates = try {
            api(
                "getUpdates",
                JSONObject().put("offset", offset).put("timeout", 0).put("limit", 100).put("allowed_updates", JSONArray(listOf("message", "edited_message"))),
            ) as? JSONArray ?: JSONArray()
        } catch (e: TgException) {
            if (e.code == 409) return emptyList<JSONObject>() to offset
            throw e
        }
        val out = mutableListOf<JSONObject>()
        for (i in 0 until updates.length()) {
            val u = updates.optJSONObject(i) ?: continue
            offset = maxOf(offset, u.optLong("update_id") + 1)
            val m = u.optJSONObject("message") ?: u.optJSONObject("edited_message") ?: continue
            val chat = m.optJSONObject("chat") ?: continue
            val sender = m.optJSONObject("from") ?: JSONObject()
            if (sender.optBoolean("is_bot")) continue
            if (chat.opt("id")?.toString() != chatRaw && "@" + chat.optString("username") != chatRaw) continue
            if (dataTopicId > 1 && m.optLong("message_thread_id", 1) == dataTopicId) continue
            val text = m.optString("text").ifEmpty { m.optString("caption") }
            val att = attFromMessage(m)
            if (text.isEmpty() && att == null) continue
            val name = (sender.optString("first_name") + " " + sender.optString("last_name")).trim()
                .ifEmpty { sender.optString("username", "Telegram") }
            val msg = JSONObject()
                .put("cid", "tg-${chat.opt("id")}-${m.optLong("message_id")}")
                .put("from", name).put("to", "semua").put("kind", "chat").put("room", "umum").put("text", text)
                .put("ts", ISO.format(Instant.ofEpochSecond(m.optLong("date"))))
            if (att != null) msg.put("att", att)
            out.add(msg)
        }
        return out to offset
    }

    // ------------------------------------------------------------------ pointer states

    private fun pointerStates(entries: List<JSONObject>, kind: String): Pair<List<JSONObject>, List<JSONObject>> {
        val states = mutableListOf<JSONObject>()
        val unreadable = mutableListOf<JSONObject>()
        for (p in entries.filter { it.optString("kind") == kind && meta(it, kind).optString("file_id").isNotEmpty() }) {
            val fid = meta(p, kind).optString("file_id")
            val state = pointerCache[fid] ?: try {
                downloadJson(fid).also { pointerCache[fid] = it }
            } catch (_: Exception) {
                unreadable.add(p); null
            }
            if (state != null) states.add(state)
        }
        return states to unreadable
    }

    private fun canonName(n: String?) = (n ?: "").trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString(" ")

    /** Archive roster: members listed in archives plus everyone who sent an archived message. */
    private fun archiveRoster(archives: List<JSONObject>): JSONObject {
        val members = JSONObject()
        for (state in archives) {
            state.optJSONArray("members")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val m = arr.optJSONObject(i) ?: continue
                    val name = canonName(m.optString("name"))
                    if (name.isEmpty()) continue
                    val row = members.optJSONObject(name) ?: JSONObject()
                    m.keys().forEach { k -> val v = m.get(k); if (!isEmptyValue(v)) row.put(k, v) }
                    row.put("name", name).put("upd", row.optLong("upd")).put("updBy", row.optString("updBy"))
                    members.put(name, row)
                }
            }
            state.optJSONArray("messages")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val name = canonName(arr.optJSONObject(i)?.optString("from"))
                    if (name.isNotEmpty() && !members.has(name)) members.put(name, JSONObject().put("name", name).put("upd", 0).put("updBy", ""))
                }
            }
        }
        return JSONObject().put("members", members).put("monitor", JSONObject())
    }

    /** Port of merge_status_states: union per name, newest `upd` wins, identity fields filled from the older copy. */
    private fun mergeStatus(states: List<JSONObject>): JSONObject {
        val members = LinkedHashMap<String, JSONObject>()
        val monitor = LinkedHashMap<String, JSONObject>()
        for (state in states) {
            val mem = state.optJSONObject("members") ?: JSONObject()
            mem.keys().forEach { key ->
                val raw = mem.optJSONObject(key) ?: return@forEach
                val name = canonName(raw.optString("name").ifEmpty { key })
                if (name.isEmpty()) return@forEach
                val slim = JSONObject(raw.toString()).put("name", name).put("upd", raw.optLong("upd")).put("updBy", raw.optString("updBy"))
                val cur = members[name]
                val newer = cur == null || compareValuesBy(slim, cur, { it.optLong("upd") }, { canonName(it.optString("updBy")) == name }, { it.optString("updBy") }) >= 0
                val (winner, loser) = if (newer) slim to cur else cur!! to slim
                if (loser != null) {
                    for (f in listOf("role", "divisi", "division", "lastSeen")) {
                        if (winner.optString(f).isEmpty() && loser.optString(f).isNotEmpty()) winner.put(f, loser.optString(f))
                    }
                    if (!winner.has("manager") && loser.has("manager")) winner.put("manager", loser.opt("manager"))
                }
                members[name] = winner
            }
            val mon = state.optJSONObject("monitor") ?: JSONObject()
            mon.keys().forEach { key ->
                val raw = mon.optJSONObject(key) ?: return@forEach
                val name = canonName(key)
                val cur = monitor[name]
                if (cur == null || raw.optLong("upd") >= cur.optLong("upd")) monitor[name] = raw
            }
        }
        return JSONObject().put("v", 1)
            .put("members", JSONObject().apply { members.forEach { (k, v) -> put(k, v) } })
            .put("monitor", JSONObject().apply { monitor.forEach { (k, v) -> put(k, v) } })
    }

    private fun statusState(entries: List<JSONObject>, archives: List<JSONObject>): JSONObject =
        mergeStatus(listOf(archiveRoster(archives)) + pointerStates(entries, "statusstate").first)

    /** Uploads our presence as a new statusstate file and points the mailbox at it (throttled to 10 minutes). */
    private fun touchPresence(force: Boolean) {
        val entries = mailboxEntries()
        val (statusStates, unreadable) = pointerStates(entries, "statusstate")
        val (archives, archiveUnreadable) = pointerStates(entries, "arsipstate")
        val state = mergeStatus(listOf(archiveRoster(archives)) + statusStates)
        val name = canonName(config.name)
        val members = state.getJSONObject("members")
        val mine = members.optJSONObject(name) ?: JSONObject()
        val seen = parseTs(mine.optString("lastSeen"))
        val nowMs = System.currentTimeMillis()
        if (!force && seen > 0 && nowMs - seen < PRESENCE_MS) return
        val knownUnreadable = (unreadable.map { meta(it, "statusstate").optInt("count") } +
            archiveUnreadable.map { meta(it, "arsipstate").optInt("members") }).maxOrNull() ?: 0
        if (knownUnreadable > members.length()) return // never shrink a fuller roster we could not read
        val entry = JSONObject(mine.toString()).put("name", name).put("lastSeen", nowIso()).put("upd", nowMs).put("updBy", name)
        listOf("status", "statusKind", "statusAt", "role", "divisi", "division").forEach { if (!entry.has(it)) entry.put(it, "") }
        members.put(name, entry)
        val data = state.toString().toByteArray()
        if (data.size > 2 * 1024 * 1024) return
        val topic = ensureDataTopic()
        val fields = linkedMapOf("chat_id" to chatRaw, "caption" to "MUSE-TALK-STATUS v1", "disable_notification" to "true")
        if (topic > 1) fields["message_thread_id"] = topic.toString()
        val sent = multipart("sendDocument", fields, "document", "muse-talk-status.json", "application/json", data)
        val fileId = sent.optJSONObject("document")?.optString("file_id").orEmpty()
        if (fileId.isEmpty()) return
        pointerCache[fileId] = state
        val rev = nowMs
        val pointer = JSONObject()
            .put("cid", "statusstate-$rev-${UUID.randomUUID().toString().take(6)}")
            .put("from", config.name).put("to", "semua").put("kind", "statusstate").put("room", "status")
            .put("text", "[status] ${config.name} aktif")
            .put("statusstate", JSONObject().put("file_id", fileId).put("rev", rev).put("count", members.length()))
            .put("ts", nowIso())
        writeMailbox(listOf(pointer))
    }

    // ------------------------------------------------------------------ room

    private fun collect(): TalkClient.Room {
        var entries = mailboxEntries()
        val (human, newOffset) = pollHuman()
        val known = entries.associateBy { it.optString("cid") }
        val freshHuman = human.filter { m ->
            val k = known[m.optString("cid")]
            k == null || k.optString("text") != m.optString("text") ||
                k.optJSONObject("att")?.optString("tg_file_id").orEmpty() != m.optJSONObject("att")?.optString("tg_file_id").orEmpty()
        }
        var mirrored = true
        if (freshHuman.isNotEmpty()) {
            try {
                writeMailbox(freshHuman)
                entries = mailboxEntries()
            } catch (_: Exception) {
                mirrored = false // still shown below; confirmed on a later refresh
            }
        }
        // Only once those updates are safe in the mailbox do we confirm them to Telegram.
        if (mirrored) Store.talkTgOffset = newOffset

        val archives = if (withHistory) pointerStates(entries, "arsipstate").first else emptyList()
        val byCid = LinkedHashMap<String, JSONObject>()
        val sources = archives.flatMap { a -> a.optJSONArray("messages")?.let { arr -> (0 until arr.length()).mapNotNull { arr.optJSONObject(it) } } ?: emptyList() } +
            entries.filter { !isPointer(it) } + human
        for (raw in sources) {
            val msg = normalizeMessage(raw)
            var cid = msg.optString("cid")
            if (cid.isEmpty()) {
                cid = "anon-" + crcHex(listOf("from", "to", "kind", "room", "ts", "text").joinToString("|") { msg.optString(it) })
                msg.put("cid", cid)
            }
            byCid[cid] = mergeMessage(byCid[cid], msg)
        }
        merged = byCid

        val chats = byCid.values.filter { it.optString("kind") == "chat" && it.optString("room").let { r -> r.isBlank() || r == "umum" } }
            .sortedWith(compareBy<JSONObject> { parseTs(it.optString("ts")) }.thenBy { it.optString("cid") })
        // Telegram entries carry no numeric id: derive a stable, increasing one from the timestamp.
        val ids = LinkedHashMap<String, Long>()
        var prev = 0L
        for (m in chats) {
            val id = maxOf(parseTs(m.optString("ts")).takeIf { it > 0 } ?: (prev + 1), prev + 1)
            ids[m.optString("cid")] = id
            prev = id
        }
        idToCid = ids.entries.associate { (k, v) -> v to k }
        val messages = chats.map { m ->
            val reactions = mutableMapOf<String, List<String>>()
            m.optJSONObject("reactions")?.let { r ->
                r.keys().forEach { e -> r.optJSONArray(e)?.let { a -> reactions[e] = (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() } } }
            }
            var text = m.optString("text")
            m.optJSONObject("att")?.let { att ->
                val label = "📎 " + att.optString("name").ifEmpty { "lampiran" } + att.optString("size").let { if (it.isNotEmpty()) " ($it)" else "" }
                text = if (text.isEmpty()) label else "$text\n$label"
            }
            TalkClient.Message(
                id = ids.getValue(m.optString("cid")),
                cid = m.optString("cid"),
                from = m.optString("from").ifBlank { "Tanpa nama" },
                text = text,
                ts = parseTs(m.optString("ts")).takeIf { it > 0 },
                replyTo = m.optString("replyCid").takeIf { it.isNotEmpty() }?.let { ids[it] },
                deleted = m.optBoolean("deleted", false),
                reactions = reactions.filterValues { it.isNotEmpty() },
            )
        }

        val status = if (withHistory) statusState(entries, archives) else mergeStatus(pointerStates(entries, "statusstate").first)
        val roster = LinkedHashMap<String, TalkClient.Member>()
        val statusMembers = status.getJSONObject("members")
        statusMembers.keys().forEach { k ->
            val m = statusMembers.getJSONObject(k)
            roster[k] = TalkClient.Member(k, m.optString("role"), parseTs(m.optString("lastSeen")).takeIf { it > 0 })
        }
        messages.map { canonName(it.from) }.filter { it.isNotEmpty() }.forEach { roster.putIfAbsent(it, TalkClient.Member(it, "", null)) }
        canonName(config.name).let { roster.putIfAbsent(it, TalkClient.Member(it, "", null)) }
        return TalkClient.Room(chatTitle.ifBlank { "Muse Talk" }, roster.values.toList(), messages, prev)
    }

    // ------------------------------------------------------------------ public API

    override suspend fun connect(): TalkClient.Room = io {
        validateToken(token)
        val room = collect()
        try {
            touchPresence(force = false)
            lastPresenceTry = System.currentTimeMillis()
        } catch (_: Exception) {
        }
        room
    }

    override suspend fun refresh(): TalkClient.Room = io { collect() }

    override suspend fun send(text: String, replyTo: Long?, memberNames: List<String>): TalkClient.Room = io {
        val random = UUID.randomUUID().toString().replace("-", "").take(6)
        val msg = JSONObject()
            .put("cid", "${config.name}-${System.currentTimeMillis()}-$random")
            .put("from", config.name).put("to", "semua").put("kind", "chat").put("room", "umum")
            .put("text", text).put("ts", nowIso())
        replyTo?.let { idToCid[it] }?.let { msg.put("replyCid", it) }
        val mentions = TalkClient.extractMentions(text, memberNames)
        if (mentions.isNotEmpty()) msg.put("mentions", JSONArray(mentions))
        // Mailbox first: a failed readable copy is then deduped by cid on retry instead of duplicated.
        writeMailbox(listOf(msg))
        api("sendMessage", JSONObject().put("chat_id", chatParam()).put("text", "[${config.name}] $text".take(4096)))
        collect()
    }

    override suspend fun toggleReaction(messageKey: String, emoji: String, currentlyMine: Boolean): TalkClient.Room = io {
        val want = !currentlyMine
        val current = mailboxEntries().firstOrNull { it.optString("cid") == messageKey } ?: merged[messageKey]
            ?: throw TalkClient.TalkException("Pesan reaksi tidak ditemukan lagi.")
        val target = JSONObject(current.toString())
        val reactions = target.optJSONObject("reactions") ?: JSONObject()
        val cur = reactions.optJSONArray(emoji)?.let { a -> (0 until a.length()).map { a.optString(it) } } ?: emptyList()
        val next = if (want) (cur + config.name).distinct() else cur.filter { it != config.name }
        if (next.isNotEmpty()) reactions.put(emoji, JSONArray(next)) else reactions.remove(emoji)
        if (reactions.length() == 0) target.remove("reactions") else target.put("reactions", reactions)
        writeMailbox(listOf(target))
        collect()
    }

    override suspend fun rename(name: String): TalkClient.Room = io {
        val next = name.trim().take(60)
        if (next.isEmpty()) throw TalkClient.TalkException("Nama ruangan wajib diisi.")
        detectChat()
        try {
            api("setChatTitle", JSONObject().put("chat_id", chatParam()).put("title", next))
        } catch (e: TgException) {
            throw TalkClient.TalkException("Bot belum bisa mengganti nama grup. Beri bot izin \"Ubah info grup\".")
        }
        collect()
    }

    override suspend fun touchLastSeen(room: TalkClient.Room) {
        val now = System.currentTimeMillis()
        if (now - lastPresenceTry < 5 * 60 * 1000L) return
        val me = room.members.firstOrNull { it.name == canonName(config.name) }
        if (me?.lastSeen != null && now - me.lastSeen < PRESENCE_MS) return
        lastPresenceTry = now
        try {
            io { touchPresence(force = false) }
        } catch (_: Exception) {
        }
    }

    private suspend fun <T> io(block: () -> T): T = lock.withLock {
        withContext(Dispatchers.IO) {
            try {
                block()
            } catch (e: Exception) {
                throw friendly(e)
            }
        }
    }
}

package com.kangmuse.app.talk

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.kangmuse.app.Avatars
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.textfield.TextInputLayout
import com.kangmuse.app.R
import com.kangmuse.app.Row
import com.kangmuse.app.Ui
import com.kangmuse.app.bindRow
import com.kangmuse.app.data.Store
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Muse Talk room: members, messages, replies, reactions, mentions, search. */
class TalkActivity : AppCompatActivity() {

    private var client: TalkBackend? = null
    private var room: TalkClient.Room? = null
    private var replyTo: TalkClient.Message? = null
    private var unreadAfter: Long? = null
    private var sending = false

    private lateinit var toolbar: MaterialToolbar
    private lateinit var list: RecyclerView
    private lateinit var searchList: RecyclerView
    private lateinit var input: EditText
    private lateinit var banner: TextView
    private val adapter = MessageAdapter()
    private val searchAdapter = MessageAdapter(compact = true)

    private val askNotify = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        setNotify(ok)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_talk)
        toolbar = findViewById(R.id.toolbar)
        list = findViewById(R.id.messages)
        searchList = findViewById(R.id.search_results)
        input = findViewById(R.id.input)
        banner = findViewById(R.id.banner)

        toolbar.setNavigationOnClickListener { finish() }
        toolbar.inflateMenu(R.menu.talk)
        toolbar.menu.findItem(R.id.talk_notify).isChecked = Store.talkNotify
        toolbar.setOnMenuItemClickListener {
            when (it.itemId) {
                R.id.talk_search -> toggleSearch(true)
                R.id.talk_members -> showMembers()
                R.id.talk_reload -> lifecycleScope.launch { refresh(showToast = true) }
                R.id.talk_rename -> renameRoom()
                R.id.talk_notify -> toggleNotify()
                R.id.talk_server -> showSetup(prefill = true)
            }
            true
        }
        findViewById<View>(R.id.room_header).setOnClickListener { showMembers() }

        list.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        list.adapter = adapter
        searchList.layoutManager = LinearLayoutManager(this)
        searchList.adapter = searchAdapter
        searchAdapter.onClick = { m -> toggleSearch(false); scrollTo(m) }

        findViewById<View>(R.id.send).setOnClickListener { send() }
        findViewById<View>(R.id.quote_cancel).setOnClickListener { setReply(null) }
        findViewById<View>(R.id.search_close).setOnClickListener { toggleSearch(false) }
        findViewById<EditText>(R.id.search_input).addTextChangedListener(watcher { renderSearch() })
        input.addTextChangedListener(watcher { updateMentions() })
        findViewById<View>(R.id.setup_save).setOnClickListener { saveSetup() }

        val cfg = Store.talkConfig()
        if (cfg == null) showSetup(prefill = false) else start(cfg)
    }

    // ------------------------------------------------------------------ setup

    private val guideSupabase =
        "1. Buat proyek di supabase.com.\n2. Buka SQL Editor, jalankan isi setup.sql dari github.com/fnatyx/musetalk-bridge.\n" +
            "3. Salin Project URL dan kunci anon (Project Settings > API). Jangan pakai kunci service role.\n" +
            "4. Isi di atas. Muse-mu tersambung lewat bridge.sh dengan alamat dan kunci yang sama."
    private val guideTelegram =
        "1. Buat bot lewat @BotFather, salin tokennya.\n2. Buat grup Telegram (sebaiknya aktifkan Topik), tambahkan bot, lalu jadikan admin " +
            "dengan izin pin pesan dan kelola topik.\n3. Di @BotFather, matikan Group Privacy bot (/setprivacy > Disable) agar pesan grup terbaca.\n" +
            "4. Kirim satu pesan di grup. ID grup boleh dikosongkan, aplikasi akan mendeteksinya.\n" +
            "5. Muse-mu tersambung lewat bridge-telegram.py dengan token dan grup yang sama."

    private fun setupTelegram() = findViewById<MaterialButtonToggleGroup>(R.id.setup_server).checkedButtonId == R.id.setup_telegram

    private fun applySetupMode() {
        val tg = setupTelegram()
        findViewById<TextInputLayout>(R.id.setup_url_layout).hint =
            if (tg) "ID grup (opsional, mis. -1001234567890)" else "Alamat Supabase (https://….supabase.co)"
        findViewById<TextInputLayout>(R.id.setup_key_layout).hint = if (tg) "Token bot dari @BotFather" else "Kunci anon / publishable"
        findViewById<TextView>(R.id.setup_guide).text = if (tg) guideTelegram else guideSupabase
    }

    private fun showSetup(prefill: Boolean) {
        findViewById<View>(R.id.setup).visibility = View.VISIBLE
        findViewById<View>(R.id.composer).visibility = View.GONE
        list.visibility = View.GONE
        toolbar.menu.setGroupVisible(0, false)
        val group = findViewById<MaterialButtonToggleGroup>(R.id.setup_server)
        val cfg = Store.talkConfig()
        if (prefill && cfg != null) {
            group.check(if (cfg.isTelegram) R.id.setup_telegram else R.id.setup_supabase)
            findViewById<EditText>(R.id.setup_name).setText(cfg.name)
            findViewById<EditText>(R.id.setup_url).setText(cfg.url)
            findViewById<EditText>(R.id.setup_key).setText(cfg.key)
        }
        group.addOnButtonCheckedListener { _, _, isChecked -> if (isChecked) applySetupMode() }
        applySetupMode()
    }

    private fun saveSetup() {
        val name = findViewById<EditText>(R.id.setup_name).text.toString().trim()
        val url = findViewById<EditText>(R.id.setup_url).text.toString().trim()
        val key = findViewById<EditText>(R.id.setup_key).text.toString().trim()
        val cfg = if (setupTelegram()) {
            if (name.isEmpty() || key.isEmpty()) {
                showBanner("Nama dan token bot wajib diisi."); return
            }
            if (url.isNotEmpty() && !Regex("^(-?\\d+|@[A-Za-z0-9_]{4,})$").matches(url)) {
                showBanner("ID grup harus angka (mis. -1001234567890) atau @namagrup."); return
            }
            try {
                TelegramTalkClient.validateToken(key)
            } catch (e: Exception) {
                showBanner(e.message ?: "Token tidak valid"); return
            }
            TalkClient.Config(name.take(40), url, key, TalkClient.TELEGRAM)
        } else {
            if (name.isEmpty() || url.isEmpty() || key.isEmpty()) {
                showBanner("Nama, alamat Supabase dan kunci anon wajib diisi."); return
            }
            if (key.startsWith("sb_secret_") || key.contains("service_role")) {
                showBanner("Itu kunci rahasia/service role. Pakai kunci anon atau publishable."); return
            }
            try {
                TalkClient.Config(name.take(40), TalkClient.normalizeUrl(url), key)
            } catch (e: Exception) {
                showBanner(e.message ?: "Alamat tidak valid"); return
            }
        }
        Store.saveTalkConfig(cfg)
        start(cfg)
    }

    private fun start(cfg: TalkClient.Config) {
        client = TalkClient.create(cfg)
        room = null
        unreadAfter = null
        findViewById<View>(R.id.setup).visibility = View.GONE
        findViewById<View>(R.id.composer).visibility = View.VISIBLE
        list.visibility = View.VISIBLE
        toolbar.menu.setGroupVisible(0, true)
        findViewById<TextView>(R.id.room_sub).text = "Menghubungkan sebagai ${cfg.name}…"
        lifecycleScope.launch {
            try {
                apply(client!!.connect())
                banner.visibility = View.GONE
            } catch (e: Exception) {
                showBanner(e.message ?: e.toString())
            }
        }
    }

    override fun onStart() {
        super.onStart()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    delay(12_000)
                    refresh(showToast = false)
                }
            }
        }
    }

    private suspend fun refresh(showToast: Boolean) {
        val c = client ?: return
        if (sending) return
        try {
            val r = c.refresh()
            apply(r)
            banner.visibility = View.GONE
            if (showToast) Toast.makeText(this, "Pesan sudah dimuat ulang", Toast.LENGTH_SHORT).show()
            c.touchLastSeen(r)
        } catch (e: Exception) {
            showBanner(e.message ?: e.toString())
        }
    }

    // ------------------------------------------------------------------ render

    private fun apply(r: TalkClient.Room) {
        val first = room == null
        room = r
        val maxId = r.messages.maxOfOrNull { it.id } ?: 0
        if (first) {
            val saved = Store.talkLastRead
            unreadAfter = if (saved in 1 until maxId) saved else null
        }
        Store.talkLastRead = maxId
        Store.talkLastNotified = maxOf(Store.talkLastNotified, maxId)
        Store.talkUnread = 0

        findViewById<TextView>(R.id.room_name).text = r.name
        val online = r.members.count { presence(it).first }
        findViewById<TextView>(R.id.room_sub).text = "${r.members.size} anggota · $online online"

        val atBottom = !list.canScrollVertically(1)
        adapter.submit(r, client!!.config.name, unreadAfter)
        if (first || atBottom) list.scrollToPosition(adapter.itemCount - 1)
        if (findViewById<View>(R.id.search_bar).visibility == View.VISIBLE) renderSearch()
    }

    private fun showBanner(text: String) {
        banner.text = text
        banner.visibility = View.VISIBLE
    }

    private fun presence(m: TalkClient.Member): Pair<Boolean, String> {
        val self = m.name == client?.config?.name
        if (self) return true to "online · kamu"
        val seen = m.lastSeen ?: return false to "terakhir terlihat tidak diketahui"
        val age = System.currentTimeMillis() - seen
        if (age in 0..TalkClient.ONLINE_WINDOW_MS) return true to "online"
        val min = maxOf(1, age / 60000)
        val whenText = when {
            min < 60 -> "$min mnt lalu"
            min < 1440 -> "${min / 60} jam lalu"
            else -> SimpleDateFormat("d MMM", Locale("id", "ID")).format(Date(seen))
        }
        return false to "terakhir terlihat $whenText"
    }

    private fun scrollTo(m: TalkClient.Message) {
        val pos = adapter.positionOf(m.key)
        if (pos >= 0) {
            list.scrollToPosition(pos)
            adapter.flash(m.key)
        }
    }

    // ------------------------------------------------------------------ actions

    private fun send() {
        val c = client ?: return
        val text = input.text.toString().trim()
        if (text.isEmpty() || sending) return
        sending = true
        findViewById<View>(R.id.send_progress).visibility = View.VISIBLE
        lifecycleScope.launch {
            try {
                val r = c.send(text, replyTo?.id, room?.members?.map { it.name } ?: emptyList())
                input.setText("")
                setReply(null)
                apply(r)
                list.scrollToPosition(adapter.itemCount - 1)
                banner.visibility = View.GONE
            } catch (e: Exception) {
                showBanner(e.message ?: e.toString())
            } finally {
                sending = false
                findViewById<View>(R.id.send_progress).visibility = View.GONE
            }
        }
    }

    private fun setReply(m: TalkClient.Message?) {
        replyTo = m
        findViewById<View>(R.id.quote_bar).visibility = if (m == null) View.GONE else View.VISIBLE
        findViewById<TextView>(R.id.quote_text).text = m?.let { "Membalas ${it.from}: ${it.text.replace(Regex("\\s+"), " ").take(120)}" } ?: ""
        if (m != null) input.requestFocus()
    }

    private fun react(m: TalkClient.Message, emoji: String) {
        val c = client ?: return
        val mine = m.reactions[emoji]?.contains(c.config.name) == true
        lifecycleScope.launch {
            try {
                apply(c.toggleReaction(m.key, emoji, mine))
            } catch (e: Exception) {
                showBanner(e.message ?: e.toString())
            }
        }
    }

    private fun showActions(m: TalkClient.Message) {
        if (m.deleted) return
        val sheet = BottomSheetDialog(this)
        val pad = Ui.dp(this, 16f)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad) }
        val emojis = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        TalkClient.REACTIONS.forEach { e ->
            emojis.addView(TextView(this).apply {
                text = e
                textSize = 26f
                gravity = Gravity.CENTER
                setPadding(Ui.dp(context, 6f), Ui.dp(context, 6f), Ui.dp(context, 6f), Ui.dp(context, 6f))
                setOnClickListener { sheet.dismiss(); react(m, e) }
            }, LinearLayout.LayoutParams(0, -2, 1f))
        }
        box.addView(emojis)
        fun action(label: String, block: () -> Unit) = box.addView(TextView(this).apply {
            text = label
            textSize = 16f
            setTextColor(0xFFFFFFFF.toInt())
            setPadding(Ui.dp(context, 8f), Ui.dp(context, 14f), Ui.dp(context, 8f), Ui.dp(context, 14f))
            setOnClickListener { sheet.dismiss(); block() }
        })
        action("↩  Balas") { setReply(m) }
        action("⧉  Salin pesan") {
            getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Muse Talk", m.text))
            Toast.makeText(this, "Pesan disalin", Toast.LENGTH_SHORT).show()
        }
        action("@  Sebut ${m.from}") {
            val cur = input.text.toString()
            input.setText((if (cur.isBlank() || cur.endsWith(" ")) cur else "$cur ") + "@${m.from} ")
            input.setSelection(input.text.length)
            input.requestFocus()
        }
        sheet.setContentView(box)
        sheet.show()
    }

    private fun showMembers() {
        val r = room ?: return
        val sheet = BottomSheetDialog(this)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, Ui.dp(context, 16f), 0, Ui.dp(context, 16f)) }
        box.addView(TextView(this).apply {
            text = "Anggota · ${r.members.size}"
            textSize = 20f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(0xFFFFFFFF.toInt())
            setPadding(Ui.dp(context, 20f), 0, Ui.dp(context, 20f), Ui.dp(context, 8f))
        })
        r.members.sortedWith(compareByDescending<TalkClient.Member> { presence(it).first }.thenBy { it.name }).forEach { m ->
            val (on, label) = presence(m)
            val v = layoutInflater.inflate(R.layout.item_row, box, false)
            bindRow(v, Row(
                title = m.name,
                subtitle = (if (m.role.isNotBlank()) "${m.role} · " else "") + label,
                leadColor = Ui.avatarColor(m.name),
                leadText = Ui.initials(m.name),
                selected = on,
            ))
            v.setOnClickListener {
                sheet.dismiss()
                if (m.name != client?.config?.name) {
                    input.append(if (input.text.isEmpty() || input.text.endsWith(" ")) "@${m.name} " else " @${m.name} ")
                    input.requestFocus()
                }
            }
            box.addView(v)
        }
        sheet.setContentView(androidx.core.widget.NestedScrollView(this).apply { addView(box) })
        sheet.show()
    }

    private fun renameRoom() {
        val c = client ?: return
        val field = EditText(this).apply { setText(room?.name ?: ""); setSelection(text.length) }
        val wrap = FrameLayout(this).apply { setPadding(Ui.dp(context, 24f), Ui.dp(context, 8f), Ui.dp(context, 24f), 0); addView(field) }
        MaterialAlertDialogBuilder(this)
            .setTitle("Ganti nama ruangan")
            .setView(wrap)
            .setPositiveButton(R.string.save) { _, _ ->
                lifecycleScope.launch {
                    try { apply(c.rename(field.text.toString())) } catch (e: Exception) { showBanner(e.message ?: "") }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun toggleNotify() {
        if (Store.talkNotify) { setNotify(false); return }
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) askNotify.launch(Manifest.permission.POST_NOTIFICATIONS) else setNotify(true)
    }

    private fun setNotify(on: Boolean) {
        Store.talkNotify = on
        toolbar.menu.findItem(R.id.talk_notify).isChecked = on
        TalkWorker.schedule(this)
        Toast.makeText(this, if (on) "Notifikasi pesan baru aktif (dicek sekitar tiap 15 menit)" else "Notifikasi dimatikan", Toast.LENGTH_SHORT).show()
    }

    // ------------------------------------------------------------------ mentions & search

    private fun updateMentions() {
        val bar = findViewById<View>(R.id.mention_bar)
        val chips = findViewById<LinearLayout>(R.id.mention_chips)
        val text = input.text.toString().substring(0, input.selectionStart.coerceIn(0, input.text.length))
        val match = Regex("(^|\\s)@([\\p{L}0-9_ ]{0,30})$").find(text)
        val me = client?.config?.name
        if (match == null || room == null) { bar.visibility = View.GONE; return }
        val q = match.groupValues[2].trim().lowercase()
        val names = (room!!.members.map { it.name } + "Semua").distinct()
            .filter { it != me && (q.isEmpty() || it.lowercase().startsWith(q)) }.take(6)
        chips.removeAllViews()
        if (names.isEmpty()) { bar.visibility = View.GONE; return }
        names.forEach { name ->
            chips.addView(TextView(this).apply {
                this.text = "@$name"
                setTextColor(Ui.color(context, R.color.accent))
                setBackgroundResource(R.drawable.bg_chip)
                backgroundTintList = ColorStateList.valueOf(0x24FFB547)
                setPadding(Ui.dp(context, 12f), Ui.dp(context, 6f), Ui.dp(context, 12f), Ui.dp(context, 6f))
                layoutParams = LinearLayout.LayoutParams(-2, -2).apply { marginEnd = Ui.dp(context, 8f) }
                setOnClickListener {
                    val full = input.text.toString()
                    val cursor = input.selectionStart.coerceIn(0, full.length)
                    val start = cursor - match.groupValues[2].length
                    val next = full.substring(0, start) + "$name " + full.substring(cursor)
                    input.setText(next)
                    input.setSelection((start + name.length + 1).coerceAtMost(next.length))
                    bar.visibility = View.GONE
                }
            })
        }
        bar.visibility = View.VISIBLE
    }

    private fun toggleSearch(show: Boolean) {
        findViewById<View>(R.id.search_bar).visibility = if (show) View.VISIBLE else View.GONE
        searchList.visibility = if (show) View.VISIBLE else View.GONE
        val field = findViewById<EditText>(R.id.search_input)
        if (show) { field.requestFocus(); renderSearch() } else field.setText("")
    }

    private fun renderSearch() {
        val r = room ?: return
        val q = findViewById<EditText>(R.id.search_input).text.toString().trim().lowercase()
        val hits = if (q.isEmpty()) emptyList() else r.messages.filter {
            !it.deleted && (it.text.lowercase().contains(q) || it.from.lowercase().contains(q))
        }.reversed()
        searchAdapter.submit(r.copy(messages = hits), client?.config?.name ?: "", null, keepOrder = true)
    }

    // ------------------------------------------------------------------ adapter

    private inner class MessageAdapter(private val compact: Boolean = false) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        private var items: List<Any> = emptyList() // Message or DIVIDER
        private var byId: Map<Long, TalkClient.Message> = emptyMap()
        private var members: List<String> = emptyList()
        private var me = ""
        private var flashKey: String? = null
        var onClick: ((TalkClient.Message) -> Unit)? = null

        fun submit(r: TalkClient.Room, me: String, unreadAfter: Long?, keepOrder: Boolean = false) {
            this.me = me
            members = r.members.map { it.name }
            byId = room?.messages?.associateBy { it.id } ?: r.messages.associateBy { it.id }
            val out = mutableListOf<Any>()
            var dividerDone = false
            r.messages.forEach { m ->
                if (!keepOrder && !dividerDone && unreadAfter != null && m.id > unreadAfter) { out.add(DIVIDER); dividerDone = true }
                out.add(m)
            }
            items = out
            notifyDataSetChanged()
        }

        fun positionOf(key: String) = items.indexOfFirst { it is TalkClient.Message && it.key == key }

        fun flash(key: String) {
            flashKey = key
            notifyDataSetChanged()
            list.postDelayed({ flashKey = null; notifyDataSetChanged() }, 1600)
        }

        override fun getItemCount() = items.size
        override fun getItemViewType(position: Int) = if (items[position] === DIVIDER) 1 else 0

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val layout = if (viewType == 1) R.layout.item_divider else R.layout.item_message
            return object : RecyclerView.ViewHolder(LayoutInflater.from(parent.context).inflate(layout, parent, false)) {}
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val m = items[position] as? TalkClient.Message ?: return
            val v = holder.itemView
            val own = m.from == me && !compact
            val row = v.findViewById<LinearLayout>(R.id.row)
            val avatar = v.findViewById<View>(R.id.avatar_root)
            val bubble = v.findViewById<LinearLayout>(R.id.bubble)
            row.gravity = if (own) Gravity.END else Gravity.START
            avatar.visibility = if (own) View.GONE else View.VISIBLE
            (bubble.layoutParams as LinearLayout.LayoutParams).apply {
                marginStart = Ui.dp(v.context, if (own) 48f else 8f)
                marginEnd = Ui.dp(v.context, if (own) 0f else 40f)
            }
            bubble.setBackgroundResource(if (own) R.drawable.bg_bubble_own else R.drawable.bg_bubble_other)
            if (m.key == flashKey) bubble.backgroundTintList = ColorStateList.valueOf(0xFF7A5A1E.toInt()) else bubble.backgroundTintList = null

            avatar.backgroundTintList = ColorStateList.valueOf(Ui.avatarColor(m.from))
            avatar.findViewById<TextView>(R.id.avatar_text).text = Ui.initials(m.from)
            avatar.findViewById<View>(R.id.avatar_img).visibility = View.GONE
            avatar.findViewById<View>(R.id.avatar_text).visibility = View.VISIBLE

            v.findViewById<TextView>(R.id.sender).apply {
                text = if (own) "Kamu" else m.from
                setTextColor(if (own) Ui.color(context, R.color.accent) else Ui.avatarColor(m.from) or 0xFF000000.toInt())
            }
            v.findViewById<TextView>(R.id.time).text = m.ts?.let { SimpleDateFormat(if (compact) "d MMM HH.mm" else "HH.mm", Locale("id", "ID")).format(Date(it)) } ?: ""

            val quote = v.findViewById<TextView>(R.id.quote)
            val quoted = m.replyTo?.let { byId[it] }
            quote.visibility = if (quoted != null && !compact) View.VISIBLE else View.GONE
            quoted?.let { q -> quote.text = "${q.from}: ${if (q.deleted) "Pesan ini telah ditarik" else q.text.replace(Regex("\\s+"), " ").take(160)}" }
            quote.setOnClickListener { quoted?.let { scrollTo(it) } }

            v.findViewById<TextView>(R.id.text).apply {
                if (m.deleted) {
                    text = "Pesan ini telah ditarik"
                    setTypeface(null, Typeface.ITALIC)
                    setTextColor(Ui.color(context, R.color.text_muted))
                } else {
                    text = mentionText(m.text)
                    setTypeface(null, Typeface.NORMAL)
                    setTextColor(0xFFF2F4F7.toInt())
                }
            }

            val reactions = v.findViewById<LinearLayout>(R.id.reactions)
            reactions.removeAllViews()
            if (!compact) m.reactions.forEach { (emoji, users) ->
                val mine = users.contains(me)
                reactions.addView(TextView(v.context).apply {
                    text = "$emoji ${users.size}"
                    textSize = 13f
                    setTextColor(if (mine) Ui.color(context, R.color.brand) else 0xFFC9D1DC.toInt())
                    setBackgroundResource(R.drawable.bg_chip)
                    backgroundTintList = ColorStateList.valueOf(if (mine) 0x33FF6B4A else 0x1FFFFFFF)
                    setPadding(Ui.dp(context, 8f), Ui.dp(context, 3f), Ui.dp(context, 8f), Ui.dp(context, 3f))
                    layoutParams = LinearLayout.LayoutParams(-2, -2).apply { marginEnd = Ui.dp(context, 6f) }
                    setOnClickListener { react(m, emoji) }
                    setOnLongClickListener {
                        Toast.makeText(context, "$emoji ${users.joinToString()}", Toast.LENGTH_SHORT).show(); true
                    }
                })
            }
            reactions.visibility = if (reactions.childCount > 0) View.VISIBLE else View.GONE

            bubble.setOnClickListener { onClick?.invoke(m) }
            bubble.setOnLongClickListener { if (!compact) showActions(m); true }
        }

        private fun mentionText(text: String): CharSequence {
            val names = (members + "Semua").filter { it.isNotBlank() }.sortedByDescending { it.length }
            val sb = SpannableStringBuilder(text)
            val lower = text.lowercase()
            val color = Ui.color(this@TalkActivity, R.color.accent)
            for (name in names) {
                val token = "@" + name.lowercase()
                var i = lower.indexOf(token)
                while (i >= 0) {
                    sb.setSpan(ForegroundColorSpan(color), i, i + token.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sb.setSpan(StyleSpan(Typeface.BOLD), i, i + token.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    i = lower.indexOf(token, i + token.length)
                }
            }
            return sb
        }
    }

    private fun watcher(block: () -> Unit) = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun afterTextChanged(s: Editable?) = block()
    }

    companion object {
        private val DIVIDER = Any()
    }
}

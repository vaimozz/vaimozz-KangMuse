package com.kangmuse.app

import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.text.InputType
import android.text.format.DateUtils
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.kangmuse.app.data.Account
import com.kangmuse.app.data.Store
import com.kangmuse.app.vpn.VpnManager
import com.kangmuse.app.vpn.AutoVpn
import com.kangmuse.app.vpn.IpCheck
import com.kangmuse.app.web.SessionPool
import com.kangmuse.app.web.WebProfiles
import kotlinx.coroutines.launch

/** Home screen: account grid, quick actions and a short summary. */
class AccountsActivity : TabActivity() {

    companion object {
        const val EXTRA_ADD = "add"
        private const val PICK_COUNTRY = "__pick__"
    }

    override val tab = Tab.ACCOUNTS

    private lateinit var grid: LinearLayout
    private lateinit var tiles: LinearLayout
    private var photoFor: String? = null

    private val pickPhoto = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        val id = photoFor ?: return@registerForActivityResult
        photoFor = null
        if (uri != null) {
            if (!Avatars.save(this, id, uri)) Toast.makeText(this, "Foto tidak bisa dipakai", Toast.LENGTH_SHORT).show()
            refresh()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_home)
        grid = findViewById(R.id.grid)
        tiles = findViewById(R.id.tiles)
        findViewById<View>(R.id.open_web).setOnClickListener { openAccount(Store.activeAccount().id) }
        findViewById<View>(R.id.vpn_button).setOnClickListener { go(Tab.VPN) }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { VpnManager.status.collect { refresh(); checkIp() } }
                launch { AutoVpn.status.collect { refresh(); if (it is AutoVpn.Status.Connected || it is AutoVpn.Status.Idle) checkIp() } }
            }
        }
        if (savedInstanceState == null && intent.getBooleanExtra(EXTRA_ADD, false)) addAccount()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(EXTRA_ADD, false)) addAccount()
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        val accounts = Store.accounts().ifEmpty { listOf(Store.activeAccount()) }
        val activeId = Store.activeAccount().id

        // Quick VPN button
        val auto = AutoVpn.status.value
        val vpnLabel = if (auto is AutoVpn.Status.Connected) auto.country.let { c ->
            Store.vpnProfile(Store.globalVpnId())?.takeIf { it.autoCountry != null }?.name ?: c
        } else when (val s = VpnManager.status.value) {
            is VpnManager.Status.On -> s.profileName
            is VpnManager.Status.Connecting -> "Menyambung…"
            is VpnManager.Status.Error -> "VPN gagal"
            VpnManager.Status.Off -> Store.vpnProfile(Store.globalVpnId())?.name ?: "Atur VPN"
        }
        findViewById<MaterialButton>(R.id.vpn_button).apply {
            text = vpnLabel
            iconTint = ColorStateList.valueOf(
                Ui.color(this@AccountsActivity, if (VpnManager.status.value is VpnManager.Status.On || auto is AutoVpn.Status.Connected) R.color.ok else R.color.text)
            )
        }

        // Summary
        val week = Store.last7Days().sumOf { it.second }
        findViewById<TextView>(R.id.summary_pill).text = "$week dibuka minggu ini"
        val loggedIn = accounts.count { WebProfiles.hasSession(it.id) }
        Ui.fillTiles(
            tiles, listOf(
                "Profil" to "${accounts.size} Akun",
                "Punya sesi" to "$loggedIn/${accounts.size}",
                "IP" to (ipText ?: "Memeriksa…"),
                "Total dibuka" to "${accounts.sumOf { it.openCount }}x",
            )
        )

        // Grid, two per row, plus the "add" card
        grid.removeAllViews()
        val cards = accounts.map { accountCard(it, it.id == activeId) } + addCard()
        cards.chunked(2).forEachIndexed { i, pair ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                isBaselineAligned = false
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { if (i > 0) topMargin = Ui.dp(context, 12f) }
            }
            pair.forEachIndexed { j, v ->
                (v.layoutParams as LinearLayout.LayoutParams).apply { if (j == 1) marginStart = Ui.dp(this@AccountsActivity, 12f) }
                row.addView(v)
            }
            if (pair.size == 1) row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f).apply { marginStart = Ui.dp(this@AccountsActivity, 12f) })
            grid.addView(row)
        }

        findViewById<TextView>(R.id.fallback_note).apply {
            visibility = if (WebProfiles.multiProfileSupported) View.GONE else View.VISIBLE
            text = "Android System WebView di HP ini belum mendukung multi-profil. Akun dipisah dengan mode cadangan dan tab hangat tidak tersedia. Perbarui Android System WebView dari Play Store."
        }
    }

    private var ipText: String? = null
    private var ipJob: kotlinx.coroutines.Job? = null

    private fun checkIp() {
        ipJob?.cancel()
        ipJob = lifecycleScope.launch {
            ipText = try {
                IpCheck.check().let { "${it.flag} ${it.ip}" }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                "Gagal cek"
            }
            refresh()
        }
    }

    private fun accountCard(a: Account, active: Boolean): View {
        val v = layoutInflater.inflate(R.layout.item_account_card, grid, false)
        Avatars.bind(v.findViewById(R.id.avatar_root), a)
        v.findViewById<View>(R.id.active_badge).visibility = if (active) View.VISIBLE else View.GONE
        v.findViewById<TextView>(R.id.name).text = a.name

        val (status, colorRes) = when {
            SessionPool.contains(a.id) -> "Tab hangat aktif" to R.color.ok
            a.lastOpened > 0 -> "Terakhir " + DateUtils.getRelativeTimeSpanString(
                a.lastOpened, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS, DateUtils.FORMAT_ABBREV_RELATIVE
            ) to R.color.text_muted
            else -> "Belum pernah dibuka" to R.color.text_muted
        }
        v.findViewById<TextView>(R.id.status).text = status
        v.findViewById<View>(R.id.status_dot).backgroundTintList = ColorStateList.valueOf(Ui.color(this, colorRes))

        val vpn = Store.effectiveVpn(a)
        v.findViewById<TextView>(R.id.vpn).apply {
            val c = if (vpn != null) Ui.color(context, R.color.accent) else Ui.color(context, R.color.text_muted)
            text = vpn?.let { "VPN · ${it.name}" } ?: "Tanpa VPN"
            setTextColor(c)
            backgroundTintList = ColorStateList.valueOf((c and 0x00FFFFFF) or 0x24000000)
        }
        v.setOnClickListener { openAccount(a.id) }
        v.findViewById<View>(R.id.edit).setOnClickListener { showOptions(a) }
        v.findViewById<View>(R.id.reset).setOnClickListener {
            confirm("Reset ${a.name}?", "Cookie dan data login akun ini dihapus. Kamu perlu login ulang ke muse.ai.") {
                SessionPool.close(a.id)
                WebProfiles.clearAccountData(a.id, inUse = false)
                Toast.makeText(this, "Login ${a.name} direset", Toast.LENGTH_SHORT).show()
                refresh()
            }
        }
        return v
    }

    private fun addCard(): View = layoutInflater.inflate(R.layout.item_add_card, grid, false).apply {
        setOnClickListener { addAccount() }
    }

    private fun openAccount(id: String) {
        Store.setActiveAccount(id)
        startActivity(Intent(this, MainActivity::class.java))
    }

    private fun addAccount() {
        promptName("Tambah akun", "Akun ${Store.accounts().size + 1}") { name ->
            val acc = Account(Store.newId(), name)
            Store.upsertAccount(acc)
            refresh()
            MaterialAlertDialogBuilder(this)
                .setTitle("Akun \"$name\" dibuat")
                .setMessage("Buka sekarang untuk login ke muse.ai?")
                .setPositiveButton("Buka") { _, _ -> openAccount(acc.id) }
                .setNegativeButton("Nanti", null)
                .show()
        }
    }

    private fun showOptions(a: Account) {
        val hasPhoto = Avatars.has(this, a.id)
        val actions = buildList<Pair<String, () -> Unit>> {
            add("Buka akun" to { openAccount(a.id) })
            add("Ganti nama" to { promptName("Ganti nama", a.name) { Store.upsertAccount(a.copy(name = it)); refresh() } })
            add("Pilih foto profil" to {
                photoFor = a.id
                pickPhoto.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            })
            if (hasPhoto) add("Hapus foto" to { Avatars.delete(this@AccountsActivity, a.id); refresh() })
            add("Atur VPN akun ini" to { chooseVpn(a) })
            add("Hapus akun" to { deleteAccount(a) })
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(a.name)
            .setItems(actions.map { it.first }.toTypedArray()) { _, i -> actions[i].second() }
            .show()
    }

    private fun deleteAccount(a: Account) {
        if (Store.accounts().size <= 1) {
            MaterialAlertDialogBuilder(this).setMessage("Minimal harus ada satu akun.")
                .setPositiveButton(R.string.ok, null).show()
            return
        }
        confirm("Hapus ${a.name}?", "Akun dan data loginnya dihapus dari HP ini.") {
            SessionPool.close(a.id)
            WebProfiles.clearAccountData(a.id, inUse = false)
            Avatars.delete(this, a.id)
            Store.deleteAccount(a.id)
            refresh()
        }
    }

    private fun chooseVpn(a: Account) {
        val profiles = Store.vpnProfiles()
        val global = Store.vpnProfile(Store.globalVpnId())
        val current = Store.vpnProfile(a.vpn)?.takeIf { it.type == com.kangmuse.app.data.VpnType.AUTO }
        val labels = listOf(
            "Ikuti VPN global" + (global?.let { " (${it.name})" } ?: " (belum diatur)"),
            "Tanpa VPN",
            "VPN otomatis: " + (current?.name ?: "pilih negara…"),
        ) + profiles.map { "${it.name} · ${it.type.label}" }
        val values = listOf(Account.VPN_GLOBAL, Account.VPN_NONE, current?.id ?: PICK_COUNTRY) + profiles.map { it.id }
        val checked = values.indexOf(a.vpn).coerceAtLeast(0)
        MaterialAlertDialogBuilder(this)
            .setTitle("VPN untuk ${a.name}")
            .setSingleChoiceItems(labels.toTypedArray(), checked) { d, which ->
                d.dismiss()
                if (which == 2) {
                    CountryPicker.show(this) { code ->
                        Store.upsertAccount(a.copy(vpn = Store.autoId(code)))
                        refresh()
                    }
                } else {
                    Store.upsertAccount(a.copy(vpn = values[which]))
                    refresh()
                }
            }
            .setNeutralButton("Tambah profil VPN…") { _, _ -> go(Tab.VPN) }
            .show()
    }

    private fun promptName(title: String, initial: String, onOk: (String) -> Unit) {
        val layout = TextInputLayout(this, null, com.google.android.material.R.attr.textInputOutlinedStyle).apply {
            hint = "Nama akun"
        }
        val input = TextInputEditText(layout.context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            setText(initial)
            setSelection(initial.length)
        }
        layout.addView(input)
        val box = FrameLayout(this).apply {
            val pad = Ui.dp(this@AccountsActivity, 24f)
            setPadding(pad, Ui.dp(this@AccountsActivity, 8f), pad, 0)
            addView(layout)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setView(box)
            .setPositiveButton(R.string.save) { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotEmpty()) onOk(name)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun confirm(title: String, message: String, onYes: () -> Unit) {
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(R.string.ok) { _, _ -> onYes() }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }
}

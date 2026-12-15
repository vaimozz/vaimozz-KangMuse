package com.kangmuse.app

import android.net.Uri
import android.net.VpnService
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.InputType
import android.view.Gravity
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.kangmuse.app.data.Account
import com.kangmuse.app.data.Store
import com.kangmuse.app.data.VpnProfile
import com.kangmuse.app.data.VpnType
import com.kangmuse.app.vpn.VpnManager
import com.kangmuse.app.vpn.AutoVpn
import com.kangmuse.app.vpn.IpCheck
import com.kangmuse.app.vpn.OpenVpnBridge
import com.kangmuse.app.vpn.VpnGate
import kotlinx.coroutines.launch

/**
 * Manage VPN profiles: import WireGuard (.conf) / OpenVPN (.ovpn) files or paste them,
 * pick the app-wide (global) VPN, and connect / disconnect manually.
 */
class VpnActivity : TabActivity() {

    override val tab = Tab.VPN

    private lateinit var list: LinearLayout
    private lateinit var tiles: LinearLayout
    private var profiles: List<VpnProfile> = emptyList()
    private var pendingConnect: VpnProfile? = null
    private val openVpnSetup = OpenVpnSetup(this)
    private var ipJob: kotlinx.coroutines.Job? = null

    private val importFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importFrom(uri)
    }

    private val vpnPermission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val p = pendingConnect
        pendingConnect = null
        if (it.resultCode == RESULT_OK && p != null) connect(p)
        else Toast.makeText(this, "Izin VPN ditolak", Toast.LENGTH_SHORT).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_vpn)
        list = findViewById(R.id.list)
        tiles = findViewById(R.id.tiles)
        findViewById<View>(R.id.add).setOnClickListener {
            MaterialAlertDialogBuilder(this@VpnActivity)
                .setTitle("Tambah profil VPN")
                .setItems(arrayOf(getString(R.string.import_file), getString(R.string.paste_config))) { _, which ->
                    if (which == 0) importFile.launch(arrayOf("*/*")) else pasteDialog()
                }
                .show()
        }
        findViewById<View>(R.id.disconnect).setOnClickListener {
            lifecycleScope.launch {
                VpnManager.disconnect()
                AutoVpn.disconnect(this@VpnActivity)
            }
        }
        findViewById<View>(R.id.auto_pick).setOnClickListener {
            CountryPicker.show(this) { code ->
                Store.setGlobalVpn(Store.autoId(code))
                Toast.makeText(this, "VPN global: ${VpnGate.flagOf(code)} ${VpnGate.countryName(code)}", Toast.LENGTH_SHORT).show()
                refresh()
                connectAuto(code)
            }
        }
        findViewById<View>(R.id.auto_toggle).setOnClickListener {
            if (AutoVpn.status.value is AutoVpn.Status.Connected || AutoVpn.status.value is AutoVpn.Status.Connecting) {
                lifecycleScope.launch { AutoVpn.disconnect(this@VpnActivity) }
            } else {
                val cc = Store.vpnProfile(Store.globalVpnId())?.autoCountry
                if (cc == null) findViewById<View>(R.id.auto_pick).performClick() else connectAuto(cc)
            }
        }
        findViewById<View>(R.id.ip_refresh).setOnClickListener { checkIp() }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { VpnManager.status.collect { refresh(); checkIp() } }
                launch { AutoVpn.status.collect { refresh(); if (it !is AutoVpn.Status.Connecting && it !is AutoVpn.Status.Loading) checkIp() } }
            }
        }
    }

    private fun connectAuto(code: String) {
        lifecycleScope.launch {
            if (!openVpnSetup.ensure()) return@launch
            VpnManager.disconnect()
            try {
                AutoVpn.connect(this@VpnActivity, code)
            } catch (e: Exception) {
                MaterialAlertDialogBuilder(this@VpnActivity)
                    .setTitle("VPN otomatis gagal")
                    .setMessage("${e.message}\n\nCoba lagi atau pilih negara lain.")
                    .setPositiveButton(R.string.ok, null).show()
            }
        }
    }

    private fun checkIp() {
        ipJob?.cancel()
        val value = findViewById<TextView>(R.id.ip_value)
        value.text = "Memeriksa…"
        ipJob = lifecycleScope.launch {
            try {
                val info = IpCheck.check()
                value.text = info.ip
                Ui.fillTiles(findViewById(R.id.ip_tiles), listOf(
                    "Negara" to "${info.flag} ${info.country}",
                    "Kota" to info.city.ifBlank { "-" },
                    "Provider" to info.isp.ifBlank { "-" },
                    "Lewat VPN" to if (OpenVpnBridge.state.value.connected || VpnManager.status.value is VpnManager.Status.On) "Ya" else "Tidak",
                ))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                value.text = "Gagal cek IP"
                Ui.fillTiles(findViewById(R.id.ip_tiles), listOf("Keterangan" to (e.message ?: "tidak ada koneksi")))
            }
        }
    }

    private fun refreshAuto() {
        val global = Store.vpnProfile(Store.globalVpnId())
        val cc = global?.autoCountry
        findViewById<TextView>(R.id.auto_flag).text = cc?.let { VpnGate.flagOf(it) } ?: "🌐"
        findViewById<TextView>(R.id.auto_country).text = cc?.let { VpnGate.countryName(it) } ?: "Belum memilih negara"
        val st = AutoVpn.status.value
        findViewById<TextView>(R.id.auto_status).apply {
            val (t, c) = when (st) {
                AutoVpn.Status.Idle -> (if (OpenVpnBridge.isInstalled(context)) "Tidak tersambung" else "Perlu aplikasi OpenVPN for Android") to R.color.text_muted
                is AutoVpn.Status.Loading -> "Mencari server ${st.country}…" to R.color.warn
                is AutoVpn.Status.Connecting -> "Mencoba server ${st.attempt}/${st.total}: ${st.host}" to R.color.warn
                is AutoVpn.Status.Connected -> "Tersambung · ${st.host}" to R.color.ok
                is AutoVpn.Status.Failed -> "Gagal: ${st.message}" to R.color.err
            }
            text = t
            setTextColor(Ui.color(context, c))
        }
        (findViewById<View>(R.id.auto_toggle) as com.google.android.material.button.MaterialButton).text =
            if (st is AutoVpn.Status.Connected || st is AutoVpn.Status.Connecting || st is AutoVpn.Status.Loading) "Putuskan" else "Sambungkan"
    }

    private fun refresh() {
        refreshAuto()
        profiles = Store.vpnProfiles()
        val global = Store.vpnProfile(Store.globalVpnId())
        val st = VpnManager.status.value
        val (pill, pillColor) = when (st) {
            VpnManager.Status.Off -> "Mati" to Ui.color(this, R.color.text_muted)
            is VpnManager.Status.Connecting -> "Menyambung" to Ui.color(this, R.color.warn)
            is VpnManager.Status.On -> "Tersambung" to Ui.color(this, R.color.ok)
            is VpnManager.Status.Error -> "Gagal" to Ui.color(this, R.color.err)
        }
        findViewById<TextView>(R.id.status_pill).apply {
            text = pill
            setTextColor(pillColor)
            backgroundTintList = android.content.res.ColorStateList.valueOf((pillColor and 0x00FFFFFF) or 0x29000000)
        }
        val accounts = Store.accounts()
        Ui.fillTiles(tiles, listOf(
            "Profil" to "${profiles.size} VPN",
            "VPN global" to (global?.name ?: "Tidak ada"),
            "Tunnel aktif" to when (st) {
                is VpnManager.Status.On -> st.profileName
                is VpnManager.Status.Connecting -> st.profileName
                else -> "-"
            },
            "Akun ber-VPN" to "${accounts.count { Store.effectiveVpn(it) != null }}/${accounts.size}",
        ))
        findViewById<TextView>(R.id.status_detail).text = buildString {
            if (st is VpnManager.Status.Error) append("Error: ${st.message}\n\n")
            append("VPN global dipakai akun yang memilih \"Ikuti VPN global\". Hanya lalu lintas aplikasi ini yang lewat VPN. ")
            append("WireGuard berjalan di dalam aplikasi; OpenVPN dibuka lewat aplikasi OpenVPN.")
        }
        findViewById<View>(R.id.disconnect).isEnabled = st is VpnManager.Status.On || OpenVpnBridge.startedByUs
        findViewById<View>(R.id.empty).visibility = if (profiles.isEmpty()) View.VISIBLE else View.GONE

        val activeId = VpnManager.activeProfileId
        val ok = Ui.color(this, R.color.ok)
        val brand = Ui.color(this, R.color.brand)
        val accent = Ui.color(this, R.color.accent)
        val muted = Ui.color(this, R.color.text_muted)
        list.removeAllViews()
        profiles.forEach { p ->
            val users = accounts.filter { it.vpn == p.id }.map { it.name }
            val v = layoutInflater.inflate(R.layout.item_row, list, false)
            bindRow(v, Row(
                title = p.name,
                subtitle = when (p.type) {
                    VpnType.WIREGUARD -> "WireGuard · berjalan di dalam aplikasi"
                    VpnType.OPENVPN -> "OpenVPN · lewat aplikasi OpenVPN"
                    VpnType.AUTO -> "Otomatis"
                } + if (users.isNotEmpty()) "\nAkun: " + users.joinToString() else "",
                leadColor = if (p.type == VpnType.WIREGUARD) brand else 0xFF3B82F6.toInt(),
                leadIcon = R.drawable.ic_key,
                badges = buildList {
                    if (p.id == activeId) add(Badge("● Tersambung", ok))
                    if (p.id == global?.id) add(Badge("Global", accent))
                    add(Badge(p.type.label, muted))
                },
                selected = p.id == activeId,
            ))
            v.setOnClickListener { showOptions(p) }
            list.addView(v)
        }
    }

    private fun showOptions(p: VpnProfile) {
        val isGlobal = Store.globalVpnId() == p.id
        val isOn = VpnManager.activeProfileId == p.id
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        actions += (if (isGlobal) "Berhenti jadikan VPN global" else "Jadikan VPN global") to {
            Store.setGlobalVpn(if (isGlobal) null else p.id); refresh()
        }
        actions += "Pakai untuk akun…" to { assignToAccount(p) }
        when (p.type) {
            VpnType.WIREGUARD -> actions += (if (isOn) "Putuskan" else "Hubungkan sekarang") to {
                if (isOn) lifecycleScope.launch { VpnManager.disconnect() } else requestConnect(p)
            }
            VpnType.AUTO -> {}
            VpnType.OPENVPN -> actions += "Hubungkan sekarang" to {
                lifecycleScope.launch {
                    if (!openVpnSetup.ensure()) return@launch
                    VpnManager.disconnect()
                    try {
                        AutoVpn.connectProfile(this@VpnActivity, p)
                    } catch (e: Exception) {
                        MaterialAlertDialogBuilder(this@VpnActivity)
                            .setTitle("Gagal terhubung")
                            .setMessage("${e.message}\n\nJika profil butuh username/password, buka di aplikasi OpenVPN.")
                            .setPositiveButton(R.string.ok, null).show()
                    }
                }
            }
        }
        if (p.type == VpnType.OPENVPN) {
            actions += "Buka di aplikasi OpenVPN" to {
                if (!VpnManager.openInOpenVpnApp(this, p)) {
                    MaterialAlertDialogBuilder(this)
                        .setMessage("Aplikasi OpenVPN belum terpasang. Pasang \"OpenVPN for Android\"?")
                        .setPositiveButton("Buka Play Store") { _, _ ->
                            runCatching { startActivity(VpnManager.openVpnStoreIntent()) }
                        }
                        .setNegativeButton(R.string.cancel, null).show()
                }
            }
        }
        actions += getString(R.string.delete) to {
            MaterialAlertDialogBuilder(this)
                .setMessage("Hapus profil VPN \"${p.name}\"?")
                .setPositiveButton(R.string.delete) { _, _ ->
                    lifecycleScope.launch {
                        if (isOn) VpnManager.disconnect()
                        Store.deleteVpnProfile(p.id)
                        refresh()
                    }
                }
                .setNegativeButton(R.string.cancel, null).show()
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("${p.name} · ${p.type.label}")
            .setItems(actions.map { it.first }.toTypedArray()) { _, which -> actions[which].second() }
            .show()
    }

    private fun assignToAccount(p: VpnProfile) {
        val accounts = Store.accounts()
        val checked = accounts.map { it.vpn == p.id }.toBooleanArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("Akun yang memakai ${p.name}")
            .setMultiChoiceItems(accounts.map { it.name }.toTypedArray(), checked) { _, i, on -> checked[i] = on }
            .setPositiveButton(R.string.save) { _, _ ->
                accounts.forEachIndexed { i, a ->
                    when {
                        checked[i] && a.vpn != p.id -> Store.upsertAccount(a.copy(vpn = p.id))
                        !checked[i] && a.vpn == p.id -> Store.upsertAccount(a.copy(vpn = Account.VPN_GLOBAL))
                    }
                }
                refresh()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun requestConnect(p: VpnProfile) {
        val intent = VpnService.prepare(this)
        if (intent == null) connect(p) else {
            pendingConnect = p
            vpnPermission.launch(intent)
        }
    }

    private fun connect(p: VpnProfile) {
        lifecycleScope.launch {
            try {
                VpnManager.connect(p)
                Toast.makeText(this@VpnActivity, "Terhubung: ${p.name}", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                MaterialAlertDialogBuilder(this@VpnActivity)
                    .setTitle("Gagal terhubung")
                    .setMessage(e.message ?: e.toString())
                    .setPositiveButton(R.string.ok, null).show()
            }
        }
    }

    // ---------------------------------------------------------------- import

    private fun importFrom(uri: Uri) {
        val text = try {
            contentResolver.openInputStream(uri)?.use { it.readBytes() }
                ?.takeIf { it.size < 512 * 1024 }?.toString(Charsets.UTF_8)
        } catch (e: Exception) {
            null
        }
        if (text == null) {
            Toast.makeText(this, "File tidak bisa dibaca", Toast.LENGTH_LONG).show(); return
        }
        val name = displayName(uri)?.substringBeforeLast('.') ?: "VPN ${profiles.size + 1}"
        addProfile(name, text)
    }

    private fun displayName(uri: Uri): String? =
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }

    private fun pasteDialog() {
        val pad = (16 * resources.displayMetrics.density).toInt()
        val nameInput = EditText(this).apply { hint = "Nama profil"; setText("VPN ${profiles.size + 1}") }
        val configInput = EditText(this).apply {
            hint = "Tempel isi file .conf / .ovpn di sini"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            minLines = 6
            maxLines = 12
            gravity = Gravity.TOP
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = 12f
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(nameInput)
            addView(configInput)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.paste_config)
            .setView(box)
            .setPositiveButton(R.string.save) { _, _ ->
                addProfile(nameInput.text.toString().trim().ifEmpty { "VPN" }, configInput.text.toString())
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun addProfile(name: String, text: String) {
        val type = VpnProfile.detectType(text)
        if (type == null) {
            MaterialAlertDialogBuilder(this)
                .setTitle("Format tidak dikenali")
                .setMessage("File harus berupa konfigurasi WireGuard (.conf, berisi [Interface] dan [Peer]) atau OpenVPN (.ovpn).")
                .setPositiveButton(R.string.ok, null).show()
            return
        }
        if (type == VpnType.WIREGUARD) {
            try {
                VpnManager.validateWireGuard(text)
            } catch (e: Exception) {
                MaterialAlertDialogBuilder(this)
                    .setTitle("Konfigurasi WireGuard tidak valid")
                    .setMessage(e.message ?: e.toString())
                    .setPositiveButton(R.string.ok, null).show()
                return
            }
        }
        val profile = VpnProfile(Store.newId(), name, type, text)
        Store.addVpnProfile(profile)
        if (Store.globalVpnId() == null) {
            MaterialAlertDialogBuilder(this)
                .setMessage("Profil \"$name\" ditambahkan. Jadikan VPN global untuk semua akun?")
                .setPositiveButton("Ya") { _, _ -> Store.setGlobalVpn(profile.id); refresh() }
                .setNegativeButton("Tidak", null).show()
        }
        refresh()
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }
}

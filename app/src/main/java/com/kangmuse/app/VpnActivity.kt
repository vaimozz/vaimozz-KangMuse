package com.kangmuse.app

import android.net.Uri
import android.net.VpnService
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.InputType
import android.view.Gravity
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.floatingactionbutton.ExtendedFloatingActionButton
import com.kangmuse.app.data.Account
import com.kangmuse.app.data.Store
import com.kangmuse.app.data.VpnProfile
import com.kangmuse.app.data.VpnType
import com.kangmuse.app.vpn.VpnManager
import kotlinx.coroutines.launch

/**
 * Manage VPN profiles: import WireGuard (.conf) / OpenVPN (.ovpn) files or paste them,
 * pick the app-wide (global) VPN, and connect / disconnect manually.
 */
class VpnActivity : AppCompatActivity() {

    private lateinit var list: ListView
    private lateinit var header: ListHeader
    private lateinit var adapter: RowAdapter
    private var profiles: List<VpnProfile> = emptyList()
    private var pendingConnect: VpnProfile? = null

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
        setContentView(R.layout.activity_list)
        findViewById<MaterialToolbar>(R.id.toolbar).apply {
            title = getString(R.string.title_vpn)
            setNavigationOnClickListener { finish() }
        }
        list = findViewById(R.id.list)
        header = ListHeader(layoutInflater.inflate(R.layout.list_header, list, false))
        list.addHeaderView(header.view, null, false)
        adapter = RowAdapter(this, emptyList())
        list.adapter = adapter
        findViewById<ExtendedFloatingActionButton>(R.id.fab).apply {
            text = "Tambah VPN"
            setOnClickListener {
                MaterialAlertDialogBuilder(this@VpnActivity)
                    .setTitle("Tambah profil VPN")
                    .setItems(arrayOf(getString(R.string.import_file), getString(R.string.paste_config))) { _, which ->
                        if (which == 0) importFile.launch(arrayOf("*/*")) else pasteDialog()
                    }
                    .show()
            }
        }
        list.setOnItemClickListener { _, _, pos, _ ->
            profiles.getOrNull(pos - list.headerViewsCount)?.let { showOptions(it) }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                VpnManager.status.collect { refresh() }
            }
        }
    }

    private fun refresh() {
        profiles = Store.vpnProfiles()
        val global = Store.vpnProfile(Store.globalVpnId())
        val status = when (val s = VpnManager.status.value) {
            VpnManager.Status.Off -> "Tidak ada VPN yang tersambung"
            is VpnManager.Status.Connecting -> "Menghubungkan ${s.profileName}…"
            is VpnManager.Status.On -> "Tersambung: ${s.profileName}"
            is VpnManager.Status.Error -> "Gagal: ${s.profileName} (${s.message})"
        }
        header.set(
            iconRes = R.drawable.ic_shield,
            title = "VPN global",
            value = global?.name ?: "Belum diatur",
            body = "$status\n\nVPN global dipakai akun yang memilih \"Ikuti VPN global\". " +
                "Lalu lintas yang dialihkan hanya milik aplikasi ini, bukan seluruh HP.",
            section = "Profil VPN",
            emptyText = if (profiles.isEmpty())
                "Belum ada profil VPN.\nTekan \"Tambah VPN\" untuk mengimpor file .conf (WireGuard) " +
                    "atau .ovpn (OpenVPN) dari penyedia VPN Anda." else null,
        )
        val activeId = VpnManager.activeProfileId
        val accounts = Store.accounts()
        val ok = Ui.color(this, R.color.ok)
        val brand = Ui.color(this, R.color.brand)
        val accent = Ui.color(this, R.color.accent)
        val muted = Ui.color(this, R.color.text_muted)
        adapter.rows = profiles.map { p ->
            val users = accounts.filter { it.vpn == p.id }.map { it.name }
            Row(
                title = p.name,
                subtitle = when (p.type) {
                    VpnType.WIREGUARD -> "WireGuard · berjalan di dalam aplikasi"
                    VpnType.OPENVPN -> "OpenVPN · lewat aplikasi OpenVPN"
                } + if (users.isNotEmpty()) "\nAkun: " + users.joinToString() else "",
                leadColor = if (p.type == VpnType.WIREGUARD) 0xFF7C3AED.toInt() else 0xFFEA580C.toInt(),
                leadIcon = R.drawable.ic_key,
                badges = buildList {
                    if (p.id == activeId) add(Badge("● Tersambung", ok))
                    if (p.id == global?.id) add(Badge("Global", accent))
                    add(Badge(p.type.label, if (p.type == VpnType.WIREGUARD) brand else muted))
                },
                selected = p.id == activeId,
            )
        }
        adapter.notifyDataSetChanged()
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
            VpnType.OPENVPN -> actions += "Buka di aplikasi OpenVPN" to {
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

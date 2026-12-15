package com.kangmuse.app

import android.content.Intent
import android.os.Bundle
import android.text.InputType
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import android.widget.FrameLayout
import android.widget.ListView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.floatingactionbutton.ExtendedFloatingActionButton
import com.kangmuse.app.data.Account
import com.kangmuse.app.data.Store
import com.kangmuse.app.web.WebProfiles

class AccountsActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_SWITCH_TO = "switch_to"
        const val EXTRA_WIPE = "wipe"
        const val EXTRA_ADD = "add"
    }

    private lateinit var list: ListView
    private lateinit var header: ListHeader
    private lateinit var adapter: RowAdapter
    private var accounts: List<Account> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_list)
        findViewById<MaterialToolbar>(R.id.toolbar).apply {
            title = getString(R.string.title_accounts)
            setNavigationOnClickListener { finish() }
        }
        list = findViewById(R.id.list)
        header = ListHeader(layoutInflater.inflate(R.layout.list_header, list, false))
        list.addHeaderView(header.view, null, false)
        adapter = RowAdapter(this, emptyList())
        list.adapter = adapter
        findViewById<ExtendedFloatingActionButton>(R.id.fab).apply {
            text = getString(R.string.add_account)
            setOnClickListener { addAccount() }
        }
        list.setOnItemClickListener { _, _, pos, _ ->
            accounts.getOrNull(pos - list.headerViewsCount)?.let { showOptions(it) }
        }
        refresh()
        if (savedInstanceState == null && intent.getBooleanExtra(EXTRA_ADD, false)) addAccount()
    }

    private fun addAccount() {
        promptName("Tambah akun", "Akun ${Store.accounts().size + 1}") { name ->
            val acc = Account(Store.newId(), name)
            Store.upsertAccount(acc)
            refresh()
            MaterialAlertDialogBuilder(this)
                .setTitle("Akun \"$name\" dibuat")
                .setMessage("Buka sekarang untuk login ke muse.ai?")
                .setPositiveButton("Buka") { _, _ -> finishWith(EXTRA_SWITCH_TO, acc.id) }
                .setNegativeButton("Nanti", null)
                .show()
        }
    }

    private fun refresh() {
        accounts = Store.accounts()
        val activeId = Store.activeAccount().id
        header.set(
            iconRes = R.drawable.ic_people,
            title = "Akun muse.ai",
            value = "${accounts.size} akun",
            body = "Setiap akun punya login, cookie dan penyimpanan sendiri, jadi semuanya tetap login. " +
                "Ketuk akun untuk membuka, mengganti nama, atau mengatur VPN-nya." +
                if (WebProfiles.multiProfileSupported) "" else
                    "\n\n⚠ WebView di HP ini belum mendukung multi-profil; pemisahan akun memakai mode cadangan.",
            section = "Daftar akun",
            emptyText = null,
        )
        adapter.rows = accounts.map { a ->
            val vpn = Store.effectiveVpn(a)
            Row(
                title = a.name,
                subtitle = vpnLabel(a),
                leadColor = Ui.avatarColor(a.id),
                leadText = Ui.initials(a.name),
                badges = buildList {
                    if (a.id == activeId) add(Badge("Sedang dibuka", Ui.color(this@AccountsActivity, R.color.accent)))
                    if (vpn != null) add(Badge("VPN " + vpn.type.label, Ui.color(this@AccountsActivity, R.color.ok)))
                    else add(Badge("Tanpa VPN", Ui.color(this@AccountsActivity, R.color.text_muted)))
                },
                selected = a.id == activeId,
            )
        }
        adapter.notifyDataSetChanged()
    }

    private fun vpnLabel(a: Account): String = when (a.vpn) {
        Account.VPN_NONE -> "Tanpa VPN"
        Account.VPN_GLOBAL -> "Ikuti VPN global" +
            (Store.vpnProfile(Store.globalVpnId())?.let { " (${it.name})" } ?: " (belum diatur)")
        else -> Store.vpnProfile(a.vpn)?.let { "VPN khusus: ${it.name} · ${it.type.label}" } ?: "Ikuti VPN global"
    }

    private fun showOptions(a: Account) {
        val isActive = a.id == Store.activeAccount().id
        val options = listOf("Buka akun ini", "Ganti nama", "Atur VPN akun ini", "Keluar (hapus data login)", "Hapus akun")
        MaterialAlertDialogBuilder(this)
            .setTitle(a.name)
            .setItems(options.toTypedArray()) { _, which ->
                when (which) {
                    0 -> finishWith(EXTRA_SWITCH_TO, a.id)
                    1 -> promptName("Ganti nama", a.name) { Store.upsertAccount(a.copy(name = it)); refresh() }
                    2 -> chooseVpn(a)
                    3 -> confirm("Hapus cookie & data login \"${a.name}\"? Anda perlu login ulang.") {
                        if (isActive) finishWith(EXTRA_WIPE, a.id)
                        else WebProfiles.clearAccountData(a.id, inUse = false)
                    }
                    4 -> {
                        if (Store.accounts().size <= 1) {
                            MaterialAlertDialogBuilder(this).setMessage("Minimal harus ada satu akun.")
                                .setPositiveButton(R.string.ok, null).show()
                        } else confirm("Hapus akun \"${a.name}\" beserta data loginnya?") {
                            if (isActive) {
                                val next = Store.accounts().first { it.id != a.id }
                                Store.setActiveAccount(next.id)
                                // MainActivity switches away first, then the profile can be deleted.
                                setResult(RESULT_OK, Intent().putExtra(EXTRA_SWITCH_TO, next.id))
                                Store.deleteAccount(a.id)
                                pendingProfileDelete = a.id
                                finish()
                            } else {
                                WebProfiles.clearAccountData(a.id, inUse = false)
                                Store.deleteAccount(a.id)
                                refresh()
                            }
                        }
                    }
                }
            }
            .show()
    }

    private fun chooseVpn(a: Account) {
        val profiles = Store.vpnProfiles()
        val global = Store.vpnProfile(Store.globalVpnId())
        val labels = listOf(
            "Ikuti VPN global" + (global?.let { " (${it.name})" } ?: " (belum diatur)"),
            "Tanpa VPN",
        ) + profiles.map { "${it.name} · ${it.type.label}" }
        val values = listOf(Account.VPN_GLOBAL, Account.VPN_NONE) + profiles.map { it.id }
        val checked = values.indexOf(a.vpn).coerceAtLeast(0)
        MaterialAlertDialogBuilder(this)
            .setTitle("VPN untuk ${a.name}")
            .setSingleChoiceItems(labels.toTypedArray(), checked) { d, which ->
                Store.upsertAccount(a.copy(vpn = values[which]))
                d.dismiss()
                refresh()
            }
            .setNeutralButton("Tambah profil VPN…") { _, _ ->
                startActivity(Intent(this, VpnActivity::class.java))
            }
            .show()
    }

    private fun finishWith(key: String, id: String) {
        setResult(RESULT_OK, Intent().putExtra(key, id))
        finish()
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

    private fun confirm(message: String, onYes: () -> Unit) {
        MaterialAlertDialogBuilder(this)
            .setMessage(message)
            .setPositiveButton(R.string.ok) { _, _ -> onYes() }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }
}

/**
 * Profile of a deleted active account; MainActivity removes it after its WebView
 * has switched to another account (a profile in use cannot be deleted).
 */
var pendingProfileDelete: String? = null

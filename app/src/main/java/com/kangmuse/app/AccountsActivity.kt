package com.kangmuse.app

import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ListView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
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
    }

    private lateinit var list: ListView
    private lateinit var header: TextView
    private var accounts: List<Account> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_list)
        findViewById<MaterialToolbar>(R.id.toolbar).apply {
            title = getString(R.string.title_accounts)
            setNavigationOnClickListener { finish() }
        }
        header = findViewById(R.id.header)
        list = findViewById(R.id.list)
        findViewById<ExtendedFloatingActionButton>(R.id.fab).apply {
            text = getString(R.string.add_account)
            setOnClickListener { promptName("Tambah akun", "Akun ${Store.accounts().size + 1}") { name ->
                val acc = Account(Store.newId(), name)
                Store.upsertAccount(acc)
                refresh()
                AlertDialog.Builder(this@AccountsActivity)
                    .setMessage("Akun \"$name\" dibuat. Buka sekarang untuk login ke muse.ai?")
                    .setPositiveButton("Buka") { _, _ -> finishWith(EXTRA_SWITCH_TO, acc.id) }
                    .setNegativeButton("Nanti", null)
                    .show()
            } }
        }
        list.setOnItemClickListener { _, _, pos, _ -> showOptions(accounts[pos]) }
        refresh()
    }

    private fun refresh() {
        accounts = Store.accounts()
        val activeId = Store.activeAccount().id
        header.text = "Setiap akun punya login, cookie dan penyimpanan sendiri. " +
            "Ketuk akun untuk membuka, mengganti nama, atau mengatur VPN-nya." +
            if (WebProfiles.multiProfileSupported) "" else
                "\n\n⚠ WebView di HP ini belum mendukung multi-profil; pemisahan akun memakai mode cadangan."
        list.adapter = TwoLineAdapter(this, accounts.map { a ->
            (if (a.id == activeId) "✓ " else "") + a.name to vpnLabel(a)
        })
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
        AlertDialog.Builder(this)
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
                            AlertDialog.Builder(this).setMessage("Minimal harus ada satu akun.")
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
        AlertDialog.Builder(this)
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
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            setText(initial)
            setSelection(initial.length)
        }
        val box = FrameLayout(this).apply {
            setPadding(48, 16, 48, 0)
            addView(input)
        }
        AlertDialog.Builder(this)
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
        AlertDialog.Builder(this)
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

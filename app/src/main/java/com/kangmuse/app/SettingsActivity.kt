package com.kangmuse.app

import android.os.Bundle
import android.widget.TextView
import android.widget.Toast
import androidx.webkit.WebViewCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.kangmuse.app.data.Store
import com.kangmuse.app.web.SessionPool
import com.kangmuse.app.web.WebProfiles

class SettingsActivity : TabActivity() {
    override val tab = Tab.SETTINGS

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        findViewById<MaterialSwitch>(R.id.desktop).apply {
            isChecked = Store.getBool(Store.KEY_DESKTOP)
            setOnCheckedChangeListener { _, on -> Store.setBool(Store.KEY_DESKTOP, on) }
        }
        findViewById<MaterialSwitch>(R.id.screen_on).apply {
            isChecked = Store.getBool(Store.KEY_SCREEN_ON, true)
            setOnCheckedChangeListener { _, on -> Store.setBool(Store.KEY_SCREEN_ON, on) }
        }
        findViewById<android.view.View>(R.id.reset_stats).setOnClickListener {
            confirm("Reset statistik?", "Grafik dan hitungan di Monitor dikosongkan.") {
                Store.clearStats(); toast("Statistik direset")
            }
        }
        findViewById<android.view.View>(R.id.close_tabs).setOnClickListener {
            SessionPool.closeAll(); toast("Semua tab hangat ditutup")
        }
        findViewById<android.view.View>(R.id.reset_all).setOnClickListener {
            confirm("Reset login semua akun?", "Cookie dan data login semua akun dihapus. Kamu perlu login ulang di setiap akun.") {
                SessionPool.closeAll()
                Store.accounts().forEach { WebProfiles.clearAccountData(it.id, inUse = false) }
                toast("Login semua akun direset")
            }
        }

        val pkg = WebViewCompat.getCurrentWebViewPackage(this)
        val version = packageManager.getPackageInfo(packageName, 0).versionName
        findViewById<TextView>(R.id.about).text = buildString {
            append("KangMuse $version\n")
            append("Android System WebView ${pkg?.versionName ?: "?"}\n")
            append("Pemisahan akun: ")
            append(if (WebProfiles.multiProfileSupported) "multi-profil (didukung)" else "mode cadangan (WebView lama)")
            append("\nVPN: WireGuard di dalam aplikasi, OpenVPN lewat aplikasi OpenVPN.")
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private fun confirm(title: String, message: String, onYes: () -> Unit) {
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(R.string.ok) { _, _ -> onYes() }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }
}

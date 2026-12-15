package com.kangmuse.app

import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.kangmuse.app.vpn.OpenVpnBridge
import com.kangmuse.app.vpn.VpnGate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch

/**
 * Makes sure "OpenVPN for Android" is installed and allows KangMuse to control it.
 * Create it as a property of the activity (it registers an activity-result launcher).
 */
class OpenVpnSetup(private val activity: ComponentActivity) {
    private var waiting: CompletableDeferred<Boolean>? = null
    private val launcher = activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        waiting?.complete(it.resultCode == android.app.Activity.RESULT_OK)
        waiting = null
    }

    private suspend fun launch(intent: Intent): Boolean {
        val d = CompletableDeferred<Boolean>()
        waiting = d
        launcher.launch(intent)
        return d.await()
    }

    /** Returns true when OpenVPN can be started from KangMuse. */
    suspend fun ensure(): Boolean {
        if (!OpenVpnBridge.isInstalled(activity)) {
            MaterialAlertDialogBuilder(activity)
                .setTitle("Pasang OpenVPN for Android")
                .setMessage(
                    "VPN otomatis dan profil OpenVPN dijalankan lewat aplikasi gratis \"OpenVPN for Android\". " +
                        "Pasang dulu dari Play Store, lalu kembali ke KangMuse."
                )
                .setPositiveButton("Buka Play Store") { _, _ ->
                    try { activity.startActivity(OpenVpnBridge.storeIntent()) } catch (_: ActivityNotFoundException) {}
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
            return false
        }
        return try {
            OpenVpnBridge.controlPermissionIntent(activity)?.let { if (!launch(it)) return false }
            OpenVpnBridge.vpnPermissionIntent(activity)?.let { if (!launch(it)) return false }
            true
        } catch (e: Exception) {
            MaterialAlertDialogBuilder(activity)
                .setTitle("OpenVPN tidak bisa dihubungi")
                .setMessage(e.message ?: e.toString())
                .setPositiveButton(R.string.ok, null)
                .show()
            false
        }
    }
}

/** Bottom sheet listing VPN Gate countries; calls [onPick] with the country code. */
object CountryPicker {
    fun show(activity: ComponentActivity, onPick: (String) -> Unit) {
        val sheet = BottomSheetDialog(activity)
        val content = activity.layoutInflater.inflate(R.layout.sheet_countries, null)
        val rows = content.findViewById<android.widget.LinearLayout>(R.id.rows)
        val status = content.findViewById<android.widget.TextView>(R.id.sheet_status)
        sheet.setContentView(content)
        sheet.show()
        activity.lifecycleScope.launch {
            try {
                val countries = VpnGate.countries()
                status.visibility = android.view.View.GONE
                countries.forEach { c ->
                    val v = activity.layoutInflater.inflate(R.layout.item_row, rows, false)
                    val best = c.best
                    bindRow(v, Row(
                        title = "${c.flag}  ${c.name}",
                        subtitle = "${c.servers.size} server · ping ${best.pingMs} ms · ${"%.1f".format(best.speedBps / 1_000_000.0)} Mbps",
                        leadColor = 0xFF1F242D.toInt(),
                        leadText = c.code,
                    ))
                    v.setOnClickListener {
                        sheet.dismiss()
                        onPick(c.code)
                    }
                    rows.addView(v)
                }
            } catch (e: Exception) {
                status.text = "Gagal memuat daftar server: ${e.message}\nPeriksa koneksi internet lalu coba lagi."
            }
        }
    }
}

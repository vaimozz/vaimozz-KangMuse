package com.kangmuse.app.vpn

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import com.kangmuse.app.data.VpnProfile
import com.kangmuse.app.data.VpnType
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.File
import java.io.StringReader

/**
 * Runs WireGuard tunnels in-process with the official WireGuard userspace backend.
 *
 * Every tunnel is restricted to this app only (IncludedApplications = our package),
 * so the rest of the phone keeps its normal connection.
 *
 * Android allows only one VPN at a time, so switching to an account that uses a
 * different profile tears the previous tunnel down first.
 *
 * OpenVPN profiles cannot be run in-process (there is no embeddable OpenVPN library
 * on Maven), so they are handed to an installed OpenVPN client instead.
 */
object VpnManager {

    sealed interface Status {
        data object Off : Status
        data class Connecting(val profileName: String) : Status
        data class On(val profileName: String) : Status
        data class Error(val profileName: String, val message: String) : Status
    }

    private lateinit var appContext: Context
    private val backend by lazy { GoBackend(appContext) }
    private val lock = Mutex()

    private var current: AppTunnel? = null
    private var currentProfileId: String? = null

    private val _status = MutableStateFlow<Status>(Status.Off)
    val status: StateFlow<Status> = _status

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    val activeProfileId: String? get() = currentProfileId

    private class AppTunnel(private val name: String) : Tunnel {
        override fun getName() = name
        override fun onStateChange(newState: Tunnel.State) {
            if (newState == Tunnel.State.DOWN && current === this) {
                current = null
                currentProfileId = null
                _status.value = Status.Off
            }
        }
    }

    /**
     * Brings up [profile] (WireGuard only). Must be called after the user granted
     * VPN permission (see [android.net.VpnService.prepare]).
     */
    suspend fun connect(profile: VpnProfile) = lock.withLock {
        require(profile.type == VpnType.WIREGUARD) { "Hanya WireGuard yang bisa dijalankan langsung" }
        if (currentProfileId == profile.id && current != null) return@withLock
        withContext(Dispatchers.IO) {
            stopLocked()
            _status.value = Status.Connecting(profile.name)
            try {
                val config = parseForThisApp(profile.config)
                val tunnel = AppTunnel(tunnelName(profile))
                backend.setState(tunnel, Tunnel.State.UP, config)
                current = tunnel
                currentProfileId = profile.id
                _status.value = Status.On(profile.name)
            } catch (e: Exception) {
                _status.value = Status.Error(profile.name, e.message ?: e.javaClass.simpleName)
                throw e
            }
        }
    }

    suspend fun disconnect() = lock.withLock {
        withContext(Dispatchers.IO) { stopLocked() }
    }

    private fun stopLocked() {
        val t = current ?: return
        try {
            backend.setState(t, Tunnel.State.DOWN, null)
        } catch (_: Exception) {
        }
        current = null
        currentProfileId = null
        _status.value = Status.Off
    }

    /** Throws [com.wireguard.config.BadConfigException] / IOException when the config is invalid. */
    fun validateWireGuard(text: String) {
        parseForThisApp(text)
    }

    private fun parseForThisApp(text: String): Config {
        val restricted = restrictToPackage(text, appContext.packageName)
        return Config.parse(BufferedReader(StringReader(restricted)))
    }

    private fun tunnelName(profile: VpnProfile): String {
        // WireGuard tunnel names: [a-zA-Z0-9_=+.-]{1,15}
        return ("km" + profile.id.filter { it.isLetterOrDigit() }).take(15)
    }

    /** Opens an OpenVPN profile in an installed OpenVPN client. Returns false if none is installed. */
    fun openInOpenVpnApp(context: Context, profile: VpnProfile): Boolean {
        val dir = File(context.cacheDir, "ovpn").apply { mkdirs() }
        val safe = profile.name.replace(Regex("[^A-Za-z0-9_.-]"), "_").ifBlank { "profile" }
        val file = File(dir, "$safe.ovpn").apply { writeText(profile.config) }
        val uri = FileProvider.getUriForFile(context, context.packageName + ".files", file)
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/x-openvpn-profile")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(Intent.createChooser(intent, "Buka dengan aplikasi OpenVPN")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        } catch (_: ActivityNotFoundException) {
            false
        }
    }

    fun openVpnStoreIntent(): Intent =
        Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=de.blinkt.openvpn"))

    /**
     * Rewrites the [Interface] section so the tunnel only carries this app's traffic.
     * Any IncludedApplications / ExcludedApplications lines from the original file are dropped.
     */
    internal fun restrictToPackage(text: String, pkg: String): String {
        val out = StringBuilder()
        var inInterface = false
        for (raw in text.lines()) {
            val line = raw.trim()
            if (line.startsWith("[")) {
                inInterface = line.equals("[Interface]", ignoreCase = true)
                out.appendLine(raw)
                if (inInterface) out.appendLine("IncludedApplications = $pkg")
                continue
            }
            val key = line.substringBefore('=').trim().lowercase()
            if (inInterface && (key == "includedapplications" || key == "excludedapplications")) continue
            out.appendLine(raw)
        }
        return out.toString()
    }
}

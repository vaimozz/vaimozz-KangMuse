package com.kangmuse.app.vpn

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import de.blinkt.openvpn.api.IOpenVPNAPIService
import de.blinkt.openvpn.api.IOpenVPNStatusCallback
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withTimeout

/**
 * Talks to the "OpenVPN for Android" app (de.blinkt.openvpn) through its official external API,
 * so OpenVPN configs can be started and stopped from KangMuse without manual steps.
 * The first time, the user confirms once in the OpenVPN app that KangMuse may control it.
 */
object OpenVpnBridge {
    const val PKG = "de.blinkt.openvpn"

    data class State(val state: String, val message: String) {
        val connected get() = state == "CONNECTED"
        val down get() = state in setOf("NOPROCESS", "EXITING", "DISCONNECTED", "NONETWORK", "AUTH_FAILED", "")
    }

    private var service: IOpenVPNAPIService? = null

    /** True while a tunnel started by KangMuse may be running in the OpenVPN app. */
    var startedByUs = false
        private set
    private var pending: CompletableDeferred<IOpenVPNAPIService>? = null
    private val _state = MutableStateFlow(State("", ""))
    val state: StateFlow<State> = _state

    private val callback = object : IOpenVPNStatusCallback.Stub() {
        override fun newStatus(uuid: String?, state: String?, message: String?, level: String?) {
            _state.value = State(state ?: "", message ?: "")
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val s = IOpenVPNAPIService.Stub.asInterface(binder)
            service = s
            pending?.complete(s)
            pending = null
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
        }
    }

    fun isInstalled(context: Context): Boolean = try {
        context.packageManager.getPackageInfo(PKG, 0); true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    fun storeIntent(): Intent =
        Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://play.google.com/store/apps/details?id=$PKG"))

    suspend fun bind(context: Context): IOpenVPNAPIService {
        service?.let { return it }
        val d = pending ?: CompletableDeferred<IOpenVPNAPIService>().also { pending = it }
        val intent = Intent(IOpenVPNAPIService::class.java.name).setPackage(PKG)
        if (!context.applicationContext.bindService(intent, connection, Context.BIND_AUTO_CREATE)) {
            pending = null
            throw IllegalStateException("Aplikasi OpenVPN for Android tidak bisa dihubungi")
        }
        return withTimeout(10_000) { d.await() }
    }

    /** Intent the user must confirm before KangMuse may control OpenVPN, or null when already allowed. */
    suspend fun controlPermissionIntent(context: Context): Intent? = bind(context).prepare(context.packageName)

    /** Intent for Android's VPN permission for the OpenVPN app, or null when already granted. */
    suspend fun vpnPermissionIntent(context: Context): Intent? = bind(context).prepareVPNService()

    suspend fun start(context: Context, inlineConfig: String) {
        val s = bind(context)
        try { s.registerStatusCallback(callback) } catch (_: Exception) {}
        _state.value = State("CONNECTING", "")
        startedByUs = true
        s.startVPN(inlineConfig)
    }

    suspend fun disconnect(context: Context) {
        if (!isInstalled(context)) return
        try { bind(context).disconnect() } catch (_: Exception) {}
        startedByUs = false
        _state.value = State("NOPROCESS", "")
    }
}

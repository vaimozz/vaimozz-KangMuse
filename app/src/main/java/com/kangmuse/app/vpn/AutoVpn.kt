package com.kangmuse.app.vpn

import android.content.Context
import com.kangmuse.app.data.VpnProfile
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * "Automatic VPN": pick a country, KangMuse fetches free VPN Gate servers for it and connects
 * to the best one through OpenVPN for Android, trying the next server if one fails.
 */
object AutoVpn {
    sealed interface Status {
        data object Idle : Status
        data class Loading(val country: String) : Status
        data class Connecting(val country: String, val host: String, val attempt: Int, val total: Int) : Status
        data class Connected(val country: String, val host: String) : Status
        data class Failed(val country: String, val message: String) : Status
    }

    private const val MAX_TRIES = 4
    private val lock = Mutex()
    private val _status = MutableStateFlow<Status>(Status.Idle)
    val status: StateFlow<Status> = _status

    var connectedCountry: String? = null
        private set
    private var connectedProfile: String? = null

    /** Connects to [countryCode]. Assumes OpenVPN permissions were already granted. */
    suspend fun connect(context: Context, countryCode: String) = lock.withLock {
        if (connectedCountry == countryCode && OpenVpnBridge.state.value.connected) return@withLock
        connectedProfile = null
        val name = VpnGate.countryName(countryCode)
        _status.value = Status.Loading(name)
        try {
            val country = VpnGate.countries().firstOrNull { it.code == countryCode }
                ?: throw IllegalStateException("Tidak ada server gratis untuk $name saat ini")
            val candidates = country.servers.take(MAX_TRIES)
            var lastError = "Semua server gagal"
            candidates.forEachIndexed { i, server ->
                _status.value = Status.Connecting(name, server.host, i + 1, candidates.size)
                OpenVpnBridge.start(context, VpnGate.prepareConfig(server))
                delay(1500)
                val ok = withTimeoutOrNull(30_000) {
                    OpenVpnBridge.state.first { it.connected || it.state == "AUTH_FAILED" }
                }
                if (ok?.connected == true) {
                    connectedCountry = countryCode
                    _status.value = Status.Connected(name, server.host)
                    return@withLock
                }
                lastError = ok?.let { "${it.state} ${it.message}".trim() } ?: "Waktu habis"
                OpenVpnBridge.disconnect(context)
            }
            throw IllegalStateException(lastError)
        } catch (e: Exception) {
            connectedCountry = null
            _status.value = Status.Failed(name, e.message ?: e.toString())
            throw e
        }
    }

    /** Starts a user-imported OpenVPN profile through the OpenVPN app and waits until it is up. */
    suspend fun connectProfile(context: Context, profile: VpnProfile) = lock.withLock {
        if (connectedProfile == profile.id && OpenVpnBridge.state.value.connected) return@withLock
        connectedCountry = null
        _status.value = Status.Connecting(profile.name, profile.name, 1, 1)
        try {
            OpenVpnBridge.start(context, profile.config)
            delay(1500)
            val ok = withTimeoutOrNull(30_000) {
                OpenVpnBridge.state.first { it.connected || it.state == "AUTH_FAILED" }
            }
            if (ok?.connected != true) {
                OpenVpnBridge.disconnect(context)
                throw IllegalStateException(ok?.let { "${it.state} ${it.message}".trim() } ?: "Waktu habis")
            }
            connectedProfile = profile.id
            _status.value = Status.Connected(profile.name, profile.name)
        } catch (e: Exception) {
            connectedProfile = null
            _status.value = Status.Failed(profile.name, e.message ?: e.toString())
            throw e
        }
    }

    /** Connects whatever [profile] needs: an automatic country or an imported OpenVPN profile. */
    suspend fun connectAny(context: Context, profile: VpnProfile) {
        val cc = profile.autoCountry
        if (cc != null) connect(context, cc) else connectProfile(context, profile)
    }

    suspend fun disconnect(context: Context) {
        if (!OpenVpnBridge.startedByUs && _status.value is Status.Idle) return
        OpenVpnBridge.disconnect(context)
        connectedCountry = null
        connectedProfile = null
        _status.value = Status.Idle
    }
}

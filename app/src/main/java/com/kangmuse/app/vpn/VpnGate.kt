package com.kangmuse.app.vpn

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/**
 * Free public OpenVPN servers from the VPN Gate academic project (University of Tsukuba).
 * https://www.vpngate.net/ — the list API returns CSV with a base64 OpenVPN config per server.
 */
object VpnGate {
    data class Server(
        val host: String,
        val ip: String,
        val score: Long,
        val pingMs: Int,
        val speedBps: Long,
        val countryName: String,
        val countryCode: String,
        val sessions: Int,
        val config: String,
    )

    data class Country(val code: String, val name: String, val servers: List<Server>) {
        val best get() = servers.first()
        val flag get() = flagOf(code)
    }

    private val URLS = listOf("https://www.vpngate.net/api/iphone/", "http://www.vpngate.net/api/iphone/")
    private const val CACHE_MS = 10 * 60 * 1000L

    private var cache: List<Server> = emptyList()
    private var cachedAt = 0L

    suspend fun servers(force: Boolean = false): List<Server> {
        if (!force && cache.isNotEmpty() && System.currentTimeMillis() - cachedAt < CACHE_MS) return cache
        val text = withContext(Dispatchers.IO) {
            var last: Exception? = null
            for (u in URLS) {
                try {
                    return@withContext download(u)
                } catch (e: Exception) {
                    last = e
                }
            }
            throw last ?: IllegalStateException("Daftar server tidak tersedia")
        }
        val parsed = parse(text)
        if (parsed.isEmpty()) throw IllegalStateException("Daftar server VPN Gate kosong")
        cache = parsed
        cachedAt = System.currentTimeMillis()
        return parsed
    }

    suspend fun countries(force: Boolean = false): List<Country> =
        servers(force).groupBy { it.countryCode }
            .map { (code, list) -> Country(code, countryName(code, list.first().countryName), list.sortedByDescending { it.score }) }
            .sortedWith(compareByDescending<Country> { it.servers.size }.thenBy { it.name })

    private fun download(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000
        c.readTimeout = 30_000
        c.setRequestProperty("User-Agent", "KangMuse")
        try {
            if (c.responseCode != 200) throw IllegalStateException("HTTP ${c.responseCode}")
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            c.disconnect()
        }
    }

    internal fun parse(text: String): List<Server> = text.lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith("*") && !it.startsWith("#") }
        .mapNotNull { line ->
            val f = line.split(',')
            if (f.size < 15) return@mapNotNull null
            try {
                val config = String(Base64.decode(f[14], Base64.DEFAULT), Charsets.UTF_8)
                if (!config.contains("remote")) return@mapNotNull null
                Server(
                    host = f[0], ip = f[1], score = f[2].toLongOrNull() ?: 0, pingMs = f[3].toIntOrNull() ?: 0,
                    speedBps = f[4].toLongOrNull() ?: 0, countryName = f[5], countryCode = f[6].uppercase(),
                    sessions = f[7].toIntOrNull() ?: 0, config = config,
                )
            } catch (_: Exception) {
                null
            }
        }.toList()

    /** VPN Gate configs use older ciphers; allow them as a fallback for OpenVPN 2.6 clients. */
    fun prepareConfig(server: Server): String = server.config.trimEnd() + "\n" +
        "data-ciphers AES-256-GCM:AES-128-GCM:CHACHA20-POLY1305:AES-128-CBC\n" +
        "data-ciphers-fallback AES-128-CBC\n"

    fun countryName(code: String, fallback: String = code): String =
        Locale("", code).getDisplayCountry(Locale("id", "ID")).ifBlank { fallback }

    fun flagOf(code: String): String {
        if (code.length != 2) return "🌐"
        val base = 0x1F1E6 - 'A'.code
        return String(Character.toChars(base + code[0].uppercaseChar().code)) +
            String(Character.toChars(base + code[1].uppercaseChar().code))
    }
}

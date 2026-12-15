package com.kangmuse.app.vpn

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Looks up the public IP this app is seen from (goes through the app's VPN when one is up). */
object IpCheck {
    data class Info(val ip: String, val countryCode: String, val country: String, val city: String, val isp: String) {
        val flag get() = VpnGate.flagOf(countryCode)
    }

    suspend fun check(): Info = withContext(Dispatchers.IO) {
        try {
            val o = JSONObject(get("https://ipwho.is/"))
            if (!o.optBoolean("success", true)) throw IllegalStateException(o.optString("message"))
            val conn = o.optJSONObject("connection")
            Info(
                ip = o.getString("ip"),
                countryCode = o.optString("country_code"),
                country = o.optString("country"),
                city = listOf(o.optString("city"), o.optString("region")).filter { it.isNotBlank() }.distinct().joinToString(", "),
                isp = conn?.optString("isp").orEmpty().ifBlank { conn?.optString("org").orEmpty() },
            )
        } catch (_: Exception) {
            val o = JSONObject(get("https://ipinfo.io/json"))
            val cc = o.optString("country")
            Info(
                ip = o.getString("ip"),
                countryCode = cc,
                country = VpnGate.countryName(cc),
                city = listOf(o.optString("city"), o.optString("region")).filter { it.isNotBlank() }.distinct().joinToString(", "),
                isp = o.optString("org"),
            )
        }
    }

    private fun get(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 10_000
        c.readTimeout = 10_000
        c.setRequestProperty("User-Agent", "KangMuse")
        c.setRequestProperty("Accept", "application/json")
        try {
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            c.disconnect()
        }
    }
}

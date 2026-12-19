package com.kangmuse.app.data

import org.json.JSONObject

/** One muse.ai login. Each account gets its own isolated WebView profile (cookies, storage). */
data class Account(
    val id: String,
    val name: String,
    /** [VPN_GLOBAL] = follow the app-wide VPN, [VPN_NONE] = no VPN, otherwise a [VpnProfile.id]. */
    val vpn: String = VPN_GLOBAL,
    /** Epoch millis of the last time this account was opened, 0 = never. */
    val lastOpened: Long = 0,
    val openCount: Int = 0,
) {
    fun toJson(): JSONObject = JSONObject().put("id", id).put("name", name).put("vpn", vpn)
        .put("lastOpened", lastOpened).put("openCount", openCount)

    companion object {
        const val VPN_GLOBAL = "global"
        const val VPN_NONE = "none"

        fun fromJson(o: JSONObject) = Account(
            id = o.getString("id"),
            name = o.getString("name"),
            vpn = o.optString("vpn", VPN_GLOBAL),
            lastOpened = o.optLong("lastOpened", 0),
            openCount = o.optInt("openCount", 0),
        )
    }
}

enum class VpnType(val label: String) { WIREGUARD("WireGuard"), OPENVPN("OpenVPN"), AUTO("Otomatis") }

/** A user-supplied VPN configuration (WireGuard .conf or OpenVPN .ovpn). */
data class VpnProfile(
    val id: String,
    val name: String,
    val type: VpnType,
    val config: String,
) {
    /** Country code for [VpnType.AUTO] profiles ("auto:JP" -> "JP"). */
    val autoCountry: String? get() = if (type == VpnType.AUTO) id.removePrefix(AUTO_PREFIX) else null

    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("name", name).put("type", type.name).put("config", config)

    companion object {
        const val AUTO_PREFIX = "auto:"

        fun fromJson(o: JSONObject) = VpnProfile(
            id = o.getString("id"),
            name = o.getString("name"),
            type = VpnType.valueOf(o.getString("type")),
            config = o.getString("config"),
        )

        /** Guess the type from the file contents. Returns null if it looks like neither. */
        fun detectType(text: String): VpnType? {
            val t = text.lowercase()
            return when {
                "[interface]" in t && "[peer]" in t -> VpnType.WIREGUARD
                Regex("(?m)^\\s*remote\\s+\\S+").containsMatchIn(t) ||
                    "<ca>" in t || Regex("(?m)^\\s*client\\s*$").containsMatchIn(t) -> VpnType.OPENVPN
                else -> null
            }
        }
    }
}

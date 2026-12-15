package com.kangmuse.app.data

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import java.util.UUID

/**
 * Tiny persistence layer on app-private SharedPreferences.
 * Backups are disabled in the manifest because VPN configs contain private keys.
 */
object Store {
    private const val KEY_ACCOUNTS = "accounts"
    private const val KEY_PROFILES = "vpn_profiles"
    private const val KEY_ACTIVE = "active_account"
    private const val KEY_GLOBAL_VPN = "global_vpn"
    private const val KEY_COOKIES_PREFIX = "cookies_"

    private lateinit var prefs: SharedPreferences

    fun init(context: Context) {
        prefs = context.getSharedPreferences("kangmuse", Context.MODE_PRIVATE)
    }

    fun newId(): String = UUID.randomUUID().toString().replace("-", "").take(12)

    // ---- Accounts ----

    fun accounts(): List<Account> {
        val arr = JSONArray(prefs.getString(KEY_ACCOUNTS, "[]"))
        return (0 until arr.length()).map { Account.fromJson(arr.getJSONObject(it)) }
    }

    private fun saveAccounts(list: List<Account>) {
        val arr = JSONArray().apply { list.forEach { put(it.toJson()) } }
        prefs.edit().putString(KEY_ACCOUNTS, arr.toString()).apply()
    }

    fun upsertAccount(account: Account) {
        val list = accounts().toMutableList()
        val i = list.indexOfFirst { it.id == account.id }
        if (i >= 0) list[i] = account else list.add(account)
        saveAccounts(list)
    }

    fun deleteAccount(id: String) {
        saveAccounts(accounts().filterNot { it.id == id })
        prefs.edit().remove(KEY_COOKIES_PREFIX + id).apply()
        if (activeAccountId() == id) setActiveAccount(accounts().firstOrNull()?.id)
    }

    fun activeAccountId(): String? = prefs.getString(KEY_ACTIVE, null)

    fun setActiveAccount(id: String?) {
        prefs.edit().putString(KEY_ACTIVE, id).apply()
    }

    /** Returns the active account, creating a first one if none exists yet. */
    fun activeAccount(): Account {
        val all = accounts()
        all.firstOrNull { it.id == activeAccountId() }?.let { return it }
        val acc = all.firstOrNull() ?: Account(newId(), "Akun 1").also { upsertAccount(it) }
        setActiveAccount(acc.id)
        return acc
    }

    // Fallback cookie snapshots for old WebView versions without multi-profile support.
    fun savedCookies(accountId: String): String? = prefs.getString(KEY_COOKIES_PREFIX + accountId, null)
    fun saveCookies(accountId: String, cookies: String?) {
        prefs.edit().putString(KEY_COOKIES_PREFIX + accountId, cookies).apply()
    }

    // ---- VPN profiles ----

    fun vpnProfiles(): List<VpnProfile> {
        val arr = JSONArray(prefs.getString(KEY_PROFILES, "[]"))
        return (0 until arr.length()).map { VpnProfile.fromJson(arr.getJSONObject(it)) }
    }

    fun vpnProfile(id: String?): VpnProfile? = id?.let { pid -> vpnProfiles().firstOrNull { it.id == pid } }

    fun addVpnProfile(profile: VpnProfile) {
        val arr = JSONArray().apply {
            vpnProfiles().forEach { put(it.toJson()) }
            put(profile.toJson())
        }
        prefs.edit().putString(KEY_PROFILES, arr.toString()).apply()
    }

    fun deleteVpnProfile(id: String) {
        val arr = JSONArray().apply { vpnProfiles().filterNot { it.id == id }.forEach { put(it.toJson()) } }
        prefs.edit().putString(KEY_PROFILES, arr.toString()).apply()
        if (globalVpnId() == id) setGlobalVpn(null)
        // Accounts pinned to this profile fall back to the global VPN.
        accounts().filter { it.vpn == id }.forEach { upsertAccount(it.copy(vpn = Account.VPN_GLOBAL)) }
    }

    fun globalVpnId(): String? = prefs.getString(KEY_GLOBAL_VPN, null)

    fun setGlobalVpn(id: String?) {
        prefs.edit().putString(KEY_GLOBAL_VPN, id).apply()
    }

    /** The VPN profile that should be active while [account] is in use, or null for a direct connection. */
    fun effectiveVpn(account: Account): VpnProfile? = when (account.vpn) {
        Account.VPN_NONE -> null
        Account.VPN_GLOBAL -> vpnProfile(globalVpnId())
        else -> vpnProfile(account.vpn) ?: vpnProfile(globalVpnId())
    }
}

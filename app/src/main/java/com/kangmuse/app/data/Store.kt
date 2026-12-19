package com.kangmuse.app.data

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.util.UUID
import com.kangmuse.app.vpn.VpnGate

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
    private const val KEY_DAILY = "daily_opens"
    private const val KEY_DAILY_ACC = "daily_opens_acc"
    const val KEY_MAX_WARM = "max_warm_tabs"
    const val KEY_DESKTOP = "desktop_mode"
    const val KEY_SCREEN_ON = "keep_screen_on"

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

    fun vpnProfile(id: String?): VpnProfile? {
        if (id == null) return null
        if (id.startsWith(VpnProfile.AUTO_PREFIX)) {
            val cc = id.removePrefix(VpnProfile.AUTO_PREFIX)
            return VpnProfile(id, "${VpnGate.flagOf(cc)} ${VpnGate.countryName(cc)}", VpnType.AUTO, "")
        }
        return vpnProfiles().firstOrNull { it.id == id }
    }

    fun autoId(countryCode: String) = VpnProfile.AUTO_PREFIX + countryCode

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

    // ---- Settings ----

    fun getBool(key: String, def: Boolean = false) = prefs.getBoolean(key, def)
    fun setBool(key: String, v: Boolean) = prefs.edit().putBoolean(key, v).apply()
    fun getInt(key: String, def: Int) = prefs.getInt(key, def)
    fun setInt(key: String, v: Int) = prefs.edit().putInt(key, v).apply()

    var maxWarmTabs: Int
        get() = getInt(KEY_MAX_WARM, 2)
        set(v) = setInt(KEY_MAX_WARM, v)

    // ---- Activity stats (kept on this device only) ----

    /** Records that [accountId] was opened now. */
    fun recordOpen(accountId: String) {
        val acc = accounts().firstOrNull { it.id == accountId } ?: return
        upsertAccount(acc.copy(lastOpened = System.currentTimeMillis(), openCount = acc.openCount + 1))
        val today = LocalDate.now().toString()
        val daily = JSONObject(prefs.getString(KEY_DAILY, "{}")!!)
        daily.put(today, daily.optInt(today) + 1)
        // keep ~5 weeks
        val cutoff = LocalDate.now().minusDays(35).toString()
        daily.keys().asSequence().toList().filter { it < cutoff }.forEach { daily.remove(it) }
        val perAcc = JSONObject(prefs.getString(KEY_DAILY_ACC, "{}")!!)
        val accDays = perAcc.optJSONObject(accountId) ?: JSONObject()
        accDays.put(today, accDays.optInt(today) + 1)
        accDays.keys().asSequence().toList().filter { it < cutoff }.forEach { accDays.remove(it) }
        perAcc.put(accountId, accDays)
        prefs.edit().putString(KEY_DAILY, daily.toString()).putString(KEY_DAILY_ACC, perAcc.toString()).apply()
    }

    /** Opens per day for the last 7 days, oldest first. */
    fun last7Days(): List<Pair<LocalDate, Int>> {
        val daily = JSONObject(prefs.getString(KEY_DAILY, "{}")!!)
        return (6 downTo 0).map { LocalDate.now().minusDays(it.toLong()) }.map { it to daily.optInt(it.toString()) }
    }

    fun opensThisWeek(accountId: String): Int {
        val acc = JSONObject(prefs.getString(KEY_DAILY_ACC, "{}")!!).optJSONObject(accountId) ?: return 0
        return (0..6).sumOf { acc.optInt(LocalDate.now().minusDays(it.toLong()).toString()) }
    }

    fun clearStats() {
        prefs.edit().remove(KEY_DAILY).remove(KEY_DAILY_ACC).apply()
        accounts().forEach { upsertAccount(it.copy(openCount = 0)) }
    }

    // ---- Muse Talk ----

    fun talkConfig(): com.kangmuse.app.talk.TalkClient.Config? {
        val name = prefs.getString("talk_name", null) ?: return null
        val url = prefs.getString("talk_url", null) ?: return null
        val key = prefs.getString("talk_key", null) ?: return null
        val server = prefs.getString("talk_server", null) ?: com.kangmuse.app.talk.TalkClient.SUPABASE
        return com.kangmuse.app.talk.TalkClient.Config(name, url, key, server)
    }

    fun saveTalkConfig(c: com.kangmuse.app.talk.TalkClient.Config?) {
        val e = prefs.edit()
        if (c == null) e.remove("talk_name").remove("talk_url").remove("talk_key").remove("talk_server")
        else e.putString("talk_name", c.name).putString("talk_url", c.url).putString("talk_key", c.key).putString("talk_server", c.server)
        e.remove("talk_last_read").remove("talk_last_notified").remove("talk_tg_offset").putInt("talk_unread", 0).apply()
    }

    /** Remembers the Telegram group the bot detected, so detection runs only once. */
    fun setTalkChatId(id: String) {
        if (prefs.getString("talk_server", null) == com.kangmuse.app.talk.TalkClient.TELEGRAM) prefs.edit().putString("talk_url", id).apply()
    }

    /** getUpdates offset for Telegram mode: updates below it are already mirrored into the mailbox. */
    var talkTgOffset: Long
        get() = prefs.getLong("talk_tg_offset", 0)
        set(v) = prefs.edit().putLong("talk_tg_offset", v).apply()

    var talkLastRead: Long
        get() = prefs.getLong("talk_last_read", 0)
        set(v) = prefs.edit().putLong("talk_last_read", v).apply()

    var talkLastNotified: Long
        get() = prefs.getLong("talk_last_notified", 0)
        set(v) = prefs.edit().putLong("talk_last_notified", v).apply()

    var talkUnread: Int
        get() = prefs.getInt("talk_unread", 0)
        set(v) = prefs.edit().putInt("talk_unread", v).apply()

    var talkNotify: Boolean
        get() = prefs.getBoolean("talk_notify", false)
        set(v) = prefs.edit().putBoolean("talk_notify", v).apply()
}

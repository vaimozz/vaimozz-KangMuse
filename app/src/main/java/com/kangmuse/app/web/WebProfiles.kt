package com.kangmuse.app.web

import android.webkit.CookieManager
import android.webkit.WebView
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.kangmuse.app.data.Store

/**
 * Keeps each muse.ai account's login separate.
 *
 * On current Android System WebView versions we use WebView multi-profile support: every
 * account gets its own profile with its own cookies, localStorage and cache, so several
 * accounts stay signed in at once.
 *
 * On older WebViews we fall back to swapping a snapshot of the muse.ai cookies when the
 * account changes. That may occasionally require logging in again.
 */
object WebProfiles {
    const val HOME = "https://muse.ai/"
    private val COOKIE_URLS = listOf("https://muse.ai", "https://www.muse.ai")

    val multiProfileSupported: Boolean
        get() = WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)

    private fun profileName(accountId: String) = "account_$accountId"

    /** Must be called on a freshly created WebView, before anything is loaded into it. */
    fun attach(webView: WebView, accountId: String) {
        if (multiProfileSupported) {
            ProfileStore.getInstance().getOrCreateProfile(profileName(accountId))
            WebViewCompat.setProfile(webView, profileName(accountId))
        } else {
            restoreCookies(accountId)
        }
    }

    fun cookieManagerFor(webView: WebView): CookieManager =
        if (multiProfileSupported) WebViewCompat.getProfile(webView).cookieManager
        else CookieManager.getInstance()

    /** Called before leaving an account (fallback mode only). */
    fun detach(accountId: String) {
        if (multiProfileSupported) return
        val cm = CookieManager.getInstance()
        val snapshot = COOKIE_URLS.mapNotNull { url -> cm.getCookie(url)?.let { "$url\t$it" } }
            .joinToString("\n")
        Store.saveCookies(accountId, snapshot)
        cm.flush()
    }

    private fun restoreCookies(accountId: String) {
        val cm = CookieManager.getInstance()
        cm.removeAllCookies(null)
        Store.savedCookies(accountId)?.lines()?.forEach { line ->
            val url = line.substringBefore('\t', "")
            if (url.isEmpty()) return@forEach
            line.substringAfter('\t').split(';').map { it.trim() }.filter { it.isNotEmpty() }.forEach {
                cm.setCookie(url, "$it; path=/; secure")
            }
        }
        cm.flush()
    }

    /** True if this account has muse.ai cookies stored (it has logged in at some point). */
    fun hasSession(accountId: String): Boolean = try {
        if (multiProfileSupported) {
            ProfileStore.getInstance().getProfile(profileName(accountId))
                ?.cookieManager?.getCookie(HOME)?.isNotBlank() == true
        } else {
            !Store.savedCookies(accountId).isNullOrBlank() ||
                (Store.activeAccountId() == accountId && !CookieManager.getInstance().getCookie(HOME).isNullOrBlank())
        }
    } catch (_: Exception) {
        false
    }

    /** Logs an account out by wiping its stored web data. */
    fun clearAccountData(accountId: String, inUse: Boolean) {
        if (multiProfileSupported) {
            if (inUse) return
            try {
                ProfileStore.getInstance().deleteProfile(profileName(accountId))
            } catch (_: Exception) {
                // Profile still bound to a live WebView, or never created.
            }
        } else {
            Store.saveCookies(accountId, null)
            if (inUse) CookieManager.getInstance().removeAllCookies(null)
        }
    }
}

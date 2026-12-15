package com.kangmuse.app.web

import android.content.Context
import android.content.MutableContextWrapper
import android.view.ViewGroup
import android.webkit.WebView
import android.webkit.WebViewClient
import com.kangmuse.app.data.Store

/**
 * Keeps "warm" WebViews alive per account so switching between accounts is instant
 * and the page state is preserved.
 *
 * Only tabs that use the same VPN as the active account may stay alive: Android has one
 * VPN at a time, so a tab created behind VPN A must not keep running behind VPN B.
 * Warm tabs need WebView multi-profile support (separate cookies per account).
 */
object SessionPool {
    class Tab(val accountId: String, val webView: WebView, val vpnId: String?, val createdAt: Long)

    private val tabs = LinkedHashMap<String, Tab>(8, 0.75f, true) // access order = LRU

    val enabled: Boolean get() = WebProfiles.multiProfileSupported && Store.maxWarmTabs > 0

    fun all(): List<Tab> = tabs.values.toList().asReversed() // most recent first
    fun get(accountId: String): Tab? = tabs[accountId]
    fun contains(accountId: String) = tabs.containsKey(accountId)
    val size get() = tabs.size

    fun newWebView(context: Context): WebView = WebView(MutableContextWrapper(context))

    fun put(tab: Tab) {
        tabs[tab.accountId] = tab
    }

    /** Re-homes a tab's context, e.g. to the application when its activity goes away. */
    fun rebase(webView: WebView, context: Context) {
        (webView.context as? MutableContextWrapper)?.baseContext = context
    }

    /** Keeps at most [Store.maxWarmTabs] tabs besides [keep]; closes the least recently used. */
    fun trim(keep: String?) {
        val limit = if (enabled) Store.maxWarmTabs else 0
        val others = tabs.keys.filter { it != keep }
        val excess = others.size - limit
        if (excess > 0) others.take(excess).forEach { close(it) }
    }

    /** Closes every tab whose VPN differs from [vpnId]. Returns the closed account ids. */
    fun closeIncompatible(vpnId: String?): List<String> {
        val ids = tabs.values.filter { it.vpnId != vpnId }.map { it.accountId }
        ids.forEach { close(it) }
        return ids
    }

    fun close(accountId: String) {
        val tab = tabs.remove(accountId) ?: return
        val wv = tab.webView
        (wv.parent as? ViewGroup)?.removeView(wv)
        wv.stopLoading()
        wv.webChromeClient = null
        wv.webViewClient = WebViewClient()
        wv.destroy()
    }

    fun closeAll() {
        tabs.keys.toList().forEach { close(it) }
    }
}

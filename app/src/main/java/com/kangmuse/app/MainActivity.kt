package com.kangmuse.app

import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.net.VpnService
import android.os.Bundle
import android.os.Environment
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.kangmuse.app.data.Account
import com.kangmuse.app.data.Store
import com.kangmuse.app.data.VpnProfile
import com.kangmuse.app.data.VpnType
import com.kangmuse.app.vpn.VpnManager
import com.kangmuse.app.web.WebProfiles
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var toolbar: MaterialToolbar
    private lateinit var progress: LinearProgressIndicator
    private lateinit var container: FrameLayout
    private lateinit var statusText: TextView

    private var webView: WebView? = null
    private var sessionAccountId: String? = null
    private var sessionVpnId: String? = null

    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null

    /** Runs after the user answers the system "allow VPN connection" dialog. */
    private var afterVpnPermission: ((Boolean) -> Unit)? = null

    private val vpnPermission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val granted = it.resultCode == RESULT_OK
        afterVpnPermission?.invoke(granted)
        afterVpnPermission = null
    }

    private val pickFiles = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        fileCallback?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(res.resultCode, res.data))
        fileCallback = null
    }

    private val accountsScreen = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val data = res.data
        data?.getStringExtra(AccountsActivity.EXTRA_WIPE)?.let { wipeActiveAccount(it) }
        data?.getStringExtra(AccountsActivity.EXTRA_SWITCH_TO)?.let { switchAccount(it) }
        pendingProfileDelete?.let {
            // The deleted account's WebView is gone now, so its profile can be removed.
            WebProfiles.clearAccountData(it, inUse = false)
            pendingProfileDelete = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        toolbar = findViewById(R.id.toolbar)
        progress = findViewById(R.id.progress)
        container = findViewById(R.id.web_container)
        statusText = findViewById(R.id.status)

        toolbar.inflateMenu(R.menu.main)
        toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_switch -> showAccountSwitcher()
                R.id.action_accounts -> accountsScreen.launch(Intent(this, AccountsActivity::class.java))
                R.id.action_vpn -> startActivity(Intent(this, VpnActivity::class.java))
                R.id.action_home -> webView?.loadUrl(WebProfiles.HOME)
                R.id.action_reload -> if (webView == null) startSession() else webView?.reload()
            }
            true
        }
        toolbar.setOnClickListener { showAccountSwitcher() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val wv = webView
                when {
                    customView != null -> hideCustomView()
                    wv != null && wv.canGoBack() -> wv.goBack()
                    else -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
        })

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                VpnManager.status.collect { updateSubtitle() }
            }
        }

        startSession()
    }

    override fun onResume() {
        super.onResume()
        // The VPN screen may have changed the global profile or the account's assignment.
        val acc = Store.activeAccount()
        val wanted = Store.effectiveVpn(acc)?.id
        if (sessionAccountId != null && (acc.id != sessionAccountId || wanted != sessionVpnId)) {
            startSession()
        } else {
            updateSubtitle()
        }
    }

    // ---------------------------------------------------------------- session

    /** (Re)starts the WebView for the active account, bringing its VPN up first. */
    private fun startSession() {
        val account = Store.activeAccount()
        val vpn = Store.effectiveVpn(account)
        toolbar.title = account.name
        updateSubtitle()

        when {
            vpn == null -> lifecycleScope.launch {
                VpnManager.disconnect()
                openWeb(account, null)
            }
            vpn.type == VpnType.OPENVPN -> lifecycleScope.launch {
                VpnManager.disconnect()
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("OpenVPN: ${vpn.name}")
                    .setMessage(
                        "Profil OpenVPN dijalankan oleh aplikasi OpenVPN terpisah. " +
                            "Pastikan profil ini sudah terhubung di sana, lalu lanjutkan."
                    )
                    .setPositiveButton("Lanjutkan") { _, _ -> openWeb(account, vpn) }
                    .setNeutralButton("Buka OpenVPN") { _, _ ->
                        if (!VpnManager.openInOpenVpnApp(this@MainActivity, vpn)) offerOpenVpnInstall()
                        showStatus("Hubungkan OpenVPN, lalu tekan Muat ulang.")
                        sessionAccountId = account.id
                        sessionVpnId = vpn.id
                    }
                    .setCancelable(false)
                    .show()
            }
            else -> withVpnPermission { granted ->
                if (!granted) {
                    showStatus("Izin VPN ditolak. Akun ini disetel memakai VPN \"${vpn.name}\", jadi halaman tidak dibuka tanpa VPN.\n\nTekan Muat ulang untuk mencoba lagi.")
                    sessionAccountId = account.id
                    sessionVpnId = vpn.id
                    return@withVpnPermission
                }
                lifecycleScope.launch {
                    showStatus("Menghubungkan VPN \"${vpn.name}\"…")
                    try {
                        VpnManager.connect(vpn)
                        openWeb(account, vpn)
                    } catch (e: Exception) {
                        // Do not silently fall back to a direct connection.
                        destroyWebView(saveCookies = true)
                        showStatus("VPN \"${vpn.name}\" gagal terhubung:\n${e.message}\n\nPeriksa konfigurasi di menu VPN, lalu tekan Muat ulang.")
                        sessionAccountId = account.id
                        sessionVpnId = vpn.id
                    }
                }
            }
        }
    }

    private fun withVpnPermission(block: (Boolean) -> Unit) {
        val intent = VpnService.prepare(this)
        if (intent == null) {
            block(true)
        } else {
            afterVpnPermission = block
            vpnPermission.launch(intent)
        }
    }

    private fun openWeb(account: Account, vpn: VpnProfile?) {
        val sameAccount = webView != null && sessionAccountId == account.id
        sessionAccountId = account.id
        sessionVpnId = vpn?.id
        statusText.visibility = View.GONE
        if (sameAccount) {
            webView?.reload()
            return
        }
        destroyWebView(saveCookies = true)
        val wv = createWebView(account)
        webView = wv
        container.addView(wv, 0, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        wv.loadUrl(WebProfiles.HOME)
        if (!WebProfiles.multiProfileSupported) {
            Toast.makeText(this, "WebView lama: pemisahan akun memakai mode cadangan. Perbarui Android System WebView untuk hasil terbaik.", Toast.LENGTH_LONG).show()
        }
    }

    private fun destroyWebView(saveCookies: Boolean) {
        val wv = webView ?: return
        val id = sessionAccountId
        if (saveCookies && id != null) WebProfiles.detach(id)
        container.removeView(wv)
        wv.stopLoading()
        wv.destroy()
        webView = null
    }

    private fun switchAccount(id: String) {
        if (Store.accounts().none { it.id == id }) return
        destroyWebView(saveCookies = true)
        Store.setActiveAccount(id)
        startSession()
    }

    private fun wipeActiveAccount(id: String) {
        if (sessionAccountId == id) destroyWebView(saveCookies = false)
        WebProfiles.clearAccountData(id, inUse = false)
        Toast.makeText(this, "Data login akun dihapus", Toast.LENGTH_SHORT).show()
        startSession()
    }

    private fun showStatus(text: String) {
        statusText.text = text
        statusText.visibility = View.VISIBLE
        statusText.bringToFront()
    }

    private fun updateSubtitle() {
        val acc = Store.activeAccount()
        val wanted = Store.effectiveVpn(acc)
        toolbar.subtitle = when (val s = VpnManager.status.value) {
            is VpnManager.Status.On -> "VPN: ${s.profileName} (aktif)"
            is VpnManager.Status.Connecting -> "VPN: menghubungkan ${s.profileName}…"
            is VpnManager.Status.Error -> "VPN gagal: ${s.profileName}"
            VpnManager.Status.Off -> when {
                wanted == null -> "Tanpa VPN"
                wanted.type == VpnType.OPENVPN -> "VPN: ${wanted.name} (OpenVPN eksternal)"
                else -> "VPN: ${wanted.name} (mati)"
            }
        }
    }

    private fun showAccountSwitcher() {
        val accounts = Store.accounts()
        val activeId = Store.activeAccount().id
        val labels = accounts.map { a ->
            val vpn = when (a.vpn) {
                Account.VPN_NONE -> "tanpa VPN"
                Account.VPN_GLOBAL -> Store.vpnProfile(Store.globalVpnId())?.let { "VPN global: ${it.name}" } ?: "tanpa VPN"
                else -> Store.vpnProfile(a.vpn)?.let { "VPN: ${it.name}" } ?: "VPN global"
            }
            (if (a.id == activeId) "✓ " else "   ") + a.name + "  ·  " + vpn
        } + "+ Tambah / kelola akun"
        AlertDialog.Builder(this)
            .setTitle("Pilih akun muse.ai")
            .setItems(labels.toTypedArray()) { _, which ->
                if (which == accounts.size) {
                    accountsScreen.launch(Intent(this, AccountsActivity::class.java))
                } else if (accounts[which].id != activeId) {
                    switchAccount(accounts[which].id)
                }
            }
            .show()
    }

    private fun offerOpenVpnInstall() {
        AlertDialog.Builder(this)
            .setMessage("Aplikasi OpenVPN belum terpasang. Pasang \"OpenVPN for Android\" dari Play Store?")
            .setPositiveButton("Buka Play Store") { _, _ ->
                try { startActivity(VpnManager.openVpnStoreIntent()) } catch (_: ActivityNotFoundException) {}
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    // ---------------------------------------------------------------- WebView

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(account: Account): WebView {
        val wv = WebView(this)
        WebProfiles.attach(wv, account.id) // must happen before any load
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            loadWithOverviewMode = true
            useWideViewPort = true
            builtInZoomControls = true
            displayZoomControls = false
            allowFileAccess = false
            allowContentAccess = true
            setSupportMultipleWindows(false)
        }
        WebProfiles.cookieManagerFor(wv).setAcceptThirdPartyCookies(wv, true)

        wv.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val uri = request.url
                return when (uri.scheme) {
                    "http", "https" -> false
                    else -> {
                        // mailto:, intent:, market: … go to other apps.
                        try {
                            startActivity(Intent(Intent.ACTION_VIEW, uri))
                        } catch (_: Exception) {
                        }
                        true
                    }
                }
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                progress.visibility = View.VISIBLE
            }

            override fun onPageFinished(view: WebView, url: String?) {
                progress.visibility = View.GONE
                WebProfiles.cookieManagerFor(view).flush()
            }
        }

        wv.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                progress.setProgressCompat(newProgress, true)
                progress.visibility = if (newProgress < 100) View.VISIBLE else View.GONE
            }

            override fun onShowFileChooser(
                view: WebView,
                callback: ValueCallback<Array<Uri>>,
                params: FileChooserParams,
            ): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = callback
                return try {
                    val intent = params.createIntent().apply {
                        if (params.mode == FileChooserParams.MODE_OPEN_MULTIPLE) {
                            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                        }
                    }
                    pickFiles.launch(intent)
                    true
                } catch (_: ActivityNotFoundException) {
                    fileCallback = null
                    false
                }
            }

            override fun onShowCustomView(view: View, callback: CustomViewCallback) {
                if (customView != null) {
                    callback.onCustomViewHidden(); return
                }
                customView = view
                customViewCallback = callback
                (window.decorView as FrameLayout).addView(
                    view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                )
                window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
            }

            override fun onHideCustomView() = hideCustomView()
        }

        wv.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            try {
                val name = URLUtil.guessFileName(url, contentDisposition, mimeType)
                val req = DownloadManager.Request(Uri.parse(url))
                    .setMimeType(mimeType)
                    .addRequestHeader("User-Agent", userAgent)
                    .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                    .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
                WebProfiles.cookieManagerFor(wv).getCookie(url)?.let { req.addRequestHeader("Cookie", it) }
                getSystemService(DownloadManager::class.java).enqueue(req)
                Toast.makeText(this, "Mengunduh $name", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Toast.makeText(this, "Gagal mengunduh: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
        return wv
    }

    private fun hideCustomView() {
        val v = customView ?: return
        (window.decorView as FrameLayout).removeView(v)
        customView = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        customViewCallback?.onCustomViewHidden()
        customViewCallback = null
    }

    override fun onPause() {
        super.onPause()
        sessionAccountId?.let { WebProfiles.detach(it) }
    }

    override fun onDestroy() {
        destroyWebView(saveCookies = true)
        super.onDestroy()
    }
}

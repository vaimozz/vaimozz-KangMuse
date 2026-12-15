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
import android.widget.ImageView
import android.widget.LinearLayout
import android.content.res.ColorStateList
import com.google.android.material.bottomsheet.BottomSheetDialog
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import com.google.android.material.dialog.MaterialAlertDialogBuilder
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
    private lateinit var statusView: View
    private lateinit var avatar: TextView
    private lateinit var accountName: TextView
    private lateinit var vpnDot: View
    private lateinit var vpnText: TextView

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
        statusView = findViewById(R.id.status)
        avatar = findViewById(R.id.avatar)
        accountName = findViewById(R.id.account_name)
        vpnDot = findViewById(R.id.vpn_dot)
        vpnText = findViewById(R.id.vpn_text)
        findViewById<View>(R.id.status_primary).setOnClickListener { startSession() }
        findViewById<View>(R.id.status_secondary).setOnClickListener {
            startActivity(Intent(this, VpnActivity::class.java))
        }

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
        findViewById<View>(R.id.account_button).setOnClickListener { showAccountSwitcher() }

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
        bindAccountHeader(account)
        updateSubtitle()

        when {
            vpn == null -> lifecycleScope.launch {
                VpnManager.disconnect()
                openWeb(account, null)
            }
            vpn.type == VpnType.OPENVPN -> lifecycleScope.launch {
                VpnManager.disconnect()
                MaterialAlertDialogBuilder(this@MainActivity)
                    .setTitle("OpenVPN: ${vpn.name}")
                    .setMessage(
                        "Profil OpenVPN dijalankan oleh aplikasi OpenVPN terpisah. " +
                            "Pastikan profil ini sudah terhubung di sana, lalu lanjutkan."
                    )
                    .setPositiveButton("Lanjutkan") { _, _ -> openWeb(account, vpn) }
                    .setNeutralButton("Buka OpenVPN") { _, _ ->
                        if (!VpnManager.openInOpenVpnApp(this@MainActivity, vpn)) offerOpenVpnInstall()
                        showStatus(StatusKind.INFO, "Sambungkan OpenVPN", "Hubungkan profil \"${vpn.name}\" di aplikasi OpenVPN, lalu tekan Coba lagi.")
                        sessionAccountId = account.id
                        sessionVpnId = vpn.id
                    }
                    .setCancelable(false)
                    .show()
            }
            else -> withVpnPermission { granted ->
                if (!granted) {
                    showStatus(StatusKind.ERROR, "Izin VPN ditolak", "Akun ini memakai VPN \"${vpn.name}\", jadi muse.ai tidak dibuka tanpa VPN. Izinkan koneksi VPN untuk melanjutkan.")
                    sessionAccountId = account.id
                    sessionVpnId = vpn.id
                    return@withVpnPermission
                }
                lifecycleScope.launch {
                    showStatus(StatusKind.LOADING, "Menghubungkan VPN", "Menyambungkan \"${vpn.name}\" untuk ${account.name}…")
                    try {
                        VpnManager.connect(vpn)
                        openWeb(account, vpn)
                    } catch (e: Exception) {
                        // Do not silently fall back to a direct connection.
                        destroyWebView(saveCookies = true)
                        showStatus(StatusKind.ERROR, "VPN gagal tersambung", "\"${vpn.name}\": ${e.message ?: "kesalahan tidak diketahui"}\n\nPeriksa konfigurasi di menu VPN, lalu coba lagi.")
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
        statusView.visibility = View.GONE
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

    private enum class StatusKind { LOADING, INFO, ERROR }

    private fun showStatus(kind: StatusKind, title: String, message: String) {
        val icon = findViewById<ImageView>(R.id.status_icon)
        val spinner = findViewById<View>(R.id.status_spinner)
        icon.setImageResource(if (kind == StatusKind.ERROR) R.drawable.ic_wifi_off else R.drawable.ic_shield)
        icon.imageTintList = ColorStateList.valueOf(
            Ui.color(this, if (kind == StatusKind.ERROR) R.color.err else R.color.brand)
        )
        spinner.visibility = if (kind == StatusKind.LOADING) View.VISIBLE else View.GONE
        findViewById<View>(R.id.status_buttons).visibility = if (kind == StatusKind.LOADING) View.GONE else View.VISIBLE
        findViewById<TextView>(R.id.status_title).text = title
        findViewById<TextView>(R.id.status_message).text = message
        statusView.visibility = View.VISIBLE
        statusView.bringToFront()
    }

    private fun bindAccountHeader(account: Account) {
        accountName.text = account.name
        avatar.text = Ui.initials(account.name)
        avatar.backgroundTintList = ColorStateList.valueOf(Ui.avatarColor(account.id))
    }

    private fun updateSubtitle() {
        val acc = Store.activeAccount()
        bindAccountHeader(acc)
        val wanted = Store.effectiveVpn(acc)
        val (text, colorRes) = when (val s = VpnManager.status.value) {
            is VpnManager.Status.On -> "VPN ${s.profileName}" to R.color.ok
            is VpnManager.Status.Connecting -> "Menghubungkan ${s.profileName}…" to R.color.warn
            is VpnManager.Status.Error -> "VPN gagal · ${s.profileName}" to R.color.err
            VpnManager.Status.Off -> when {
                wanted == null -> "Tanpa VPN" to R.color.text_muted
                wanted.type == VpnType.OPENVPN -> "OpenVPN · ${wanted.name}" to R.color.accent
                else -> "VPN mati · ${wanted.name}" to R.color.err
            }
        }
        vpnText.text = text
        vpnDot.backgroundTintList = ColorStateList.valueOf(Ui.color(this, colorRes))
        toolbar.menu.findItem(R.id.action_vpn)?.iconTintList =
            ColorStateList.valueOf(Ui.color(this, if (VpnManager.status.value is VpnManager.Status.On) R.color.ok else R.color.text))
    }

    private fun showAccountSwitcher() {
        val sheet = BottomSheetDialog(this)
        val content = layoutInflater.inflate(R.layout.sheet_accounts, null)
        val rows = content.findViewById<LinearLayout>(R.id.rows)
        val activeId = Store.activeAccount().id
        Store.accounts().forEach { a ->
            val vpn = Store.effectiveVpn(a)
            val v = layoutInflater.inflate(R.layout.item_row, rows, false)
            bindRow(v, Row(
                title = a.name,
                subtitle = vpn?.let { "VPN: ${it.name} · ${it.type.label}" } ?: "Tanpa VPN",
                leadColor = Ui.avatarColor(a.id),
                leadText = Ui.initials(a.name),
                selected = a.id == activeId,
            ))
            v.setOnClickListener {
                sheet.dismiss()
                if (a.id != activeId) switchAccount(a.id)
            }
            rows.addView(v)
        }
        content.findViewById<View>(R.id.manage).setOnClickListener {
            sheet.dismiss()
            accountsScreen.launch(Intent(this, AccountsActivity::class.java))
        }
        content.findViewById<View>(R.id.add).setOnClickListener {
            sheet.dismiss()
            accountsScreen.launch(Intent(this, AccountsActivity::class.java).putExtra(AccountsActivity.EXTRA_ADD, true))
        }
        sheet.setContentView(content)
        sheet.show()
    }

    private fun offerOpenVpnInstall() {
        MaterialAlertDialogBuilder(this)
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

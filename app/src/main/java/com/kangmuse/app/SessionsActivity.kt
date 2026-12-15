package com.kangmuse.app

import android.content.Intent
import android.os.Bundle
import android.text.format.DateUtils
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.button.MaterialButtonToggleGroup
import com.kangmuse.app.data.Store
import com.kangmuse.app.web.SessionPool
import com.kangmuse.app.web.WebProfiles

/** Warm tabs: accounts whose page stays loaded in the background for instant switching. */
class SessionsActivity : TabActivity() {
    override val tab = Tab.SESSIONS

    private val buttonIds = intArrayOf(R.id.warm_0, R.id.warm_1, R.id.warm_2, R.id.warm_3)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_sessions)
        val group = findViewById<MaterialButtonToggleGroup>(R.id.warm_group)
        group.check(buttonIds[Store.maxWarmTabs.coerceIn(0, 3)])
        group.addOnButtonCheckedListener { _, id, checked ->
            if (!checked) return@addOnButtonCheckedListener
            Store.maxWarmTabs = buttonIds.indexOf(id)
            SessionPool.trim(keep = Store.activeAccountId())
            refresh()
        }
        group.isEnabled = WebProfiles.multiProfileSupported
        findViewById<View>(R.id.close_all).setOnClickListener {
            SessionPool.closeAll()
            refresh()
        }
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        findViewById<TextView>(R.id.warm_desc).text = if (WebProfiles.multiProfileSupported)
            "Berapa akun lain yang tetap terbuka di latar belakang supaya pindah akun langsung tanpa memuat ulang. " +
                "Makin banyak, makin cepat, tapi memakai lebih banyak RAM. Tab hanya tetap hangat selama VPN-nya sama."
        else
            "Tidak tersedia: Android System WebView di HP ini belum mendukung multi-profil. Perbarui dari Play Store."

        val list = findViewById<LinearLayout>(R.id.list)
        list.removeAllViews()
        val accounts = Store.accounts().associateBy { it.id }
        val activeId = Store.activeAccountId()
        val tabs = SessionPool.all()
        tabs.forEach { t ->
            val a = accounts[t.accountId] ?: return@forEach
            val v = layoutInflater.inflate(R.layout.item_row, list, false)
            val title = t.webView.title?.takeIf { it.isNotBlank() } ?: "muse.ai"
            bindRow(v, Row(
                title = a.name,
                subtitle = title + "\n" + (t.webView.url ?: "") ,
                leadColor = Ui.avatarColor(a.id),
                leadText = Ui.initials(a.name),
                badges = buildList {
                    add(Badge(if (t.accountId == activeId) "Terakhir dipakai" else "Hangat", Ui.color(this@SessionsActivity, R.color.ok)))
                    add(Badge(Store.vpnProfile(t.vpnId)?.let { "VPN ${it.name}" } ?: "Tanpa VPN", Ui.color(this@SessionsActivity, R.color.accent)))
                    add(Badge("Dibuka " + DateUtils.getRelativeTimeSpanString(t.createdAt), Ui.color(this@SessionsActivity, R.color.text_muted)))
                },
            ))
            v.setOnClickListener {
                Store.setActiveAccount(a.id)
                startActivity(Intent(this, MainActivity::class.java))
            }
            v.setOnLongClickListener {
                SessionPool.close(a.id); refresh(); true
            }
            list.addView(v)
        }
        findViewById<TextView>(R.id.empty).apply {
            visibility = if (tabs.isEmpty()) View.VISIBLE else View.GONE
            text = "Belum ada tab terbuka.\nBuka akun dari halaman Akun; tab-nya akan muncul di sini. Tekan lama sebuah tab untuk menutupnya."
        }
        findViewById<View>(R.id.close_all).isEnabled = tabs.isNotEmpty()
    }
}

package com.kangmuse.app

import android.app.Activity
import android.content.Intent
import android.content.res.ColorStateList
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

enum class Tab(val navId: Int, val target: Class<out Activity>) {
    ACCOUNTS(R.id.nav_accounts, AccountsActivity::class.java),
    MONITOR(R.id.nav_monitor, MonitorActivity::class.java),
    SESSIONS(R.id.nav_sessions, SessionsActivity::class.java),
    VPN(R.id.nav_vpn, VpnActivity::class.java),
    SETTINGS(R.id.nav_settings, SettingsActivity::class.java),
}

/** Bottom navigation shared by the tab screens. The Accounts screen is the root. */
abstract class TabActivity : AppCompatActivity() {
    abstract val tab: Tab

    override fun onContentChanged() {
        super.onContentChanged()
        val nav = findViewById<ViewGroup>(R.id.nav) ?: return
        val coral = Ui.color(this, R.color.brand)
        val idle = 0xFF8B95A5.toInt()
        Tab.entries.forEach { t ->
            val item = nav.findViewById<ViewGroup>(t.navId)
            val selected = t == tab
            item.background = if (selected) getDrawable(R.drawable.bg_nav_selected) else null
            (item.getChildAt(0) as ImageView).imageTintList = ColorStateList.valueOf(if (selected) coral else idle)
            (item.getChildAt(1) as TextView).apply {
                setTextColor(if (selected) coral else idle)
                paint.isFakeBoldText = selected
            }
            item.setOnClickListener { if (!selected) go(t) }
        }
    }

    protected fun go(t: Tab) {
        if (t == Tab.ACCOUNTS) {
            startActivity(Intent(this, AccountsActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        } else {
            startActivity(Intent(this, t.target))
            if (tab != Tab.ACCOUNTS) finish()
        }
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }
}

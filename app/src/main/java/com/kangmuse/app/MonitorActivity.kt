package com.kangmuse.app

import android.content.Intent
import android.os.Bundle
import android.widget.LinearLayout
import android.widget.TextView
import com.kangmuse.app.data.Store
import com.kangmuse.app.web.SessionPool
import com.kangmuse.app.web.WebProfiles
import java.time.format.TextStyle
import java.util.Locale

/** Usage overview: totals, a 7-day chart and per-account activity. Stats stay on the device. */
class MonitorActivity : TabActivity() {
    override val tab = Tab.MONITOR

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_monitor)
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        val accounts = Store.accounts()
        val days = Store.last7Days()
        val week = days.sumOf { it.second }
        findViewById<TextView>(R.id.week_pill).text = "$week sesi minggu ini"
        Ui.fillTiles(findViewById(R.id.tiles), listOf(
            "Profil" to "${accounts.size} Akun",
            "Login" to "${accounts.count { WebProfiles.hasSession(it.id) }}/${accounts.size}",
            "Tab hangat" to "${SessionPool.size} aktif",
            "Total dibuka" to "${accounts.sumOf { it.openCount }}x",
        ))
        val locale = Locale("id", "ID")
        findViewById<BarChartView>(R.id.chart).setData(days.map { (date, n) ->
            date.dayOfWeek.getDisplayName(TextStyle.SHORT, locale).take(3) to n
        })

        val list = findViewById<LinearLayout>(R.id.per_account)
        list.removeAllViews()
        val maxWeek = accounts.maxOfOrNull { Store.opensThisWeek(it.id) }?.coerceAtLeast(1) ?: 1
        accounts.sortedByDescending { Store.opensThisWeek(it.id) }.forEach { a ->
            val n = Store.opensThisWeek(a.id)
            val v = layoutInflater.inflate(R.layout.item_row, list, false)
            val share = n * 100 / maxWeek
            bindRow(v, Row(
                title = a.name,
                subtitle = "$n kali minggu ini · total ${a.openCount}x",
                leadColor = Ui.avatarColor(a.id),
                leadText = Ui.initials(a.name),
                badges = buildList {
                    if (SessionPool.contains(a.id)) add(Badge("Tab hangat", Ui.color(this@MonitorActivity, R.color.ok)))
                    if (WebProfiles.hasSession(a.id)) add(Badge("Login", Ui.color(this@MonitorActivity, R.color.accent)))
                    else add(Badge("Belum login", Ui.color(this@MonitorActivity, R.color.text_muted)))
                    if (share > 0) add(Badge("$share%", Ui.color(this@MonitorActivity, R.color.brand)))
                },
            ))
            v.setOnClickListener {
                Store.setActiveAccount(a.id)
                startActivity(Intent(this, MainActivity::class.java))
            }
            list.addView(v)
        }
    }
}

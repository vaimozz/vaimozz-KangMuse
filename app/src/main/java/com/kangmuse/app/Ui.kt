package com.kangmuse.app

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import com.google.android.material.card.MaterialCardView

/** Shared look for list rows, avatars and status badges. */
object Ui {
    private val AVATAR_COLORS = intArrayOf(
        0xFF7C5CFF.toInt(), 0xFF06B6D4.toInt(), 0xFFEC4899.toInt(), 0xFFF59E0B.toInt(),
        0xFF10B981.toInt(), 0xFF3B82F6.toInt(), 0xFFEF4444.toInt(), 0xFF8B5CF6.toInt(),
    )

    fun avatarColor(key: String): Int = AVATAR_COLORS[Math.floorMod(key.hashCode(), AVATAR_COLORS.size)]

    fun initials(name: String): String {
        val parts = name.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        return when {
            parts.isEmpty() -> "?"
            parts.size == 1 -> parts[0].take(2).uppercase()
            else -> (parts[0].take(1) + parts[1].take(1)).uppercase()
        }
    }

    fun dp(context: Context, v: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, context.resources.displayMetrics).toInt()

    fun color(context: Context, res: Int) = ContextCompat.getColor(context, res)

    /** Fills [container] with 2-column stat tiles (label to value). */
    fun fillTiles(container: LinearLayout, items: List<Pair<String, String>>) {
        container.removeAllViews()
        val ctx = container.context
        items.chunked(2).forEachIndexed { i, pair ->
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { if (i > 0) topMargin = dp(ctx, 10f) }
            }
            pair.forEachIndexed { j, (label, value) ->
                val t = LayoutInflater.from(ctx).inflate(R.layout.item_tile, row, false)
                t.findViewById<TextView>(R.id.tile_label).text = label
                t.findViewById<TextView>(R.id.tile_value).text = value
                if (j == 1) (t.layoutParams as LinearLayout.LayoutParams).marginStart = dp(ctx, 10f)
                row.addView(t)
            }
            container.addView(row)
        }
    }

    /** A small rounded pill, e.g. "Aktif" in green. */
    fun badge(context: Context, text: String, color: Int): TextView = TextView(context).apply {
        this.text = text
        textSize = 11f
        setTextColor(color)
        setBackgroundResource(R.drawable.bg_chip)
        backgroundTintList = ColorStateList.valueOf(Color.argb(46, Color.red(color), Color.green(color), Color.blue(color)))
        val h = dp(context, 9f); val v = dp(context, 3f)
        setPadding(h, v, h, v)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = dp(context, 6f) }
    }
}

data class Badge(val text: String, val color: Int)

/** One card row: either an avatar with initials or an icon in a colored circle. */
data class Row(
    val title: String,
    val subtitle: String,
    val leadColor: Int,
    val leadText: String? = null,
    @DrawableRes val leadIcon: Int? = null,
    val badges: List<Badge> = emptyList(),
    val selected: Boolean = false,
)

fun bindRow(view: View, row: Row) {
    val ctx = view.context
    view.findViewById<TextView>(R.id.title).text = row.title
    view.findViewById<TextView>(R.id.subtitle).apply {
        text = row.subtitle
        visibility = if (row.subtitle.isEmpty()) View.GONE else View.VISIBLE
    }
    view.findViewById<FrameLayout>(R.id.lead).backgroundTintList = ColorStateList.valueOf(row.leadColor)
    view.findViewById<TextView>(R.id.lead_text).apply {
        text = row.leadText ?: ""
        visibility = if (row.leadText != null) View.VISIBLE else View.GONE
    }
    view.findViewById<ImageView>(R.id.lead_icon).apply {
        if (row.leadIcon != null) setImageResource(row.leadIcon)
        visibility = if (row.leadIcon != null) View.VISIBLE else View.GONE
    }
    view.findViewById<LinearLayout>(R.id.badges).apply {
        removeAllViews()
        row.badges.forEach { addView(Ui.badge(ctx, it.text, it.color)) }
        visibility = if (row.badges.isEmpty()) View.GONE else View.VISIBLE
    }
    view.findViewById<ImageView>(R.id.trail).visibility = if (row.selected) View.VISIBLE else View.GONE
    (view as? MaterialCardView)?.strokeColor =
        if (row.selected) Ui.color(ctx, R.color.brand) else 0xFF262C36.toInt()
}


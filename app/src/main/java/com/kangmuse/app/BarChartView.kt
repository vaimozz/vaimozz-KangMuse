package com.kangmuse.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View

/** Minimal 7-day bar chart: value above each bar, day label below, today highlighted. */
class BarChartView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    private var data: List<Pair<String, Int>> = emptyList()
    private val d = resources.displayMetrics.density

    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val emptyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF2E3542.toInt() }
    private val axisPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF2E3542.toInt(); strokeWidth = 1 * d }
    private val valuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFC9D1DC.toInt(); textSize = 12 * d; textAlign = Paint.Align.CENTER
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF8B95A5.toInt(); textSize = 12 * d; textAlign = Paint.Align.CENTER
    }
    private val todayLabelPaint = Paint(labelPaint).apply { color = 0xFFFFB547.toInt(); isFakeBoldText = true }
    private val rect = RectF()

    fun setData(values: List<Pair<String, Int>>) {
        data = values
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val h = resolveSize((170 * d).toInt(), heightMeasureSpec)
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), h)
    }

    override fun onDraw(canvas: Canvas) {
        if (data.isEmpty()) return
        val top = 22 * d
        val bottomLabel = 22 * d
        val baseY = height - bottomLabel - 6 * d
        val maxV = (data.maxOf { it.second }).coerceAtLeast(1)
        val slot = width.toFloat() / data.size
        val barW = (slot * 0.36f).coerceAtMost(30 * d)
        barPaint.shader = LinearGradient(0f, top, 0f, baseY, 0xFFFFB547.toInt(), 0xFFFF6B4A.toInt(), Shader.TileMode.CLAMP)

        canvas.drawLine(0f, baseY, width.toFloat(), baseY, axisPaint)
        data.forEachIndexed { i, (label, v) ->
            val cx = slot * i + slot / 2
            val h = if (v == 0) 4 * d else (baseY - top - 4 * d) * v / maxV
            rect.set(cx - barW / 2, baseY - h, cx + barW / 2, baseY)
            canvas.drawRoundRect(rect, 7 * d, 7 * d, if (v == 0) emptyPaint else barPaint)
            canvas.drawText(v.toString(), cx, rect.top - 6 * d, valuePaint)
            val isToday = i == data.lastIndex
            canvas.drawText(label, cx, height - 6 * d, if (isToday) todayLabelPaint else labelPaint)
        }
    }
}

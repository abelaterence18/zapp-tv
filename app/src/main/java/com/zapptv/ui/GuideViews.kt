package com.zapptv.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import com.zapptv.data.EpgProgramme

/** Shared horizontal position of the guide grid. */
class GuideState {
    var start: Long = 0          // left edge (ms)
    var pxPerMin: Float = 6f
    var focusTime: Long = 0
    var accent = 0xFF1E88E5.toInt()
    var block = 0xFF1A2C4A.toInt()
    var blockNow = 0xFF22406A.toInt()
    var text = 0xFFFFFFFF.toInt()
    var textDim = 0xFF9FB3C8.toInt()
    fun xOf(t: Long): Float = ((t - start) / 60000f) * pxPerMin
}

/** One channel row of the EPG grid, drawn directly on a canvas (fast on low-end boxes). */
class EpgRowView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {
    var state: GuideState? = null
    var programmes: List<EpgProgramme> = emptyList()
        set(v) { field = v; invalidate() }
    var rowFocused = false
        set(v) { field = v; invalidate() }
    var emptyText = "No information"

    private val density = ctx.resources.displayMetrics.density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val title = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 14 * density; isFakeBoldText = true }
    private val sub = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 11 * density }
    private val nowLine = Paint().apply { color = 0xFFE53935.toInt(); strokeWidth = 2 * density }
    private val r = RectF()

    fun programmeAt(t: Long): EpgProgramme? = programmes.firstOrNull { it.start <= t && it.stop > t }

    override fun onDraw(c: Canvas) {
        val st = state ?: return
        val h = height.toFloat(); val w = width.toFloat()
        val pad = 2 * density
        val radius = 6 * density
        val now = System.currentTimeMillis()
        if (programmes.isEmpty()) {
            fill.color = if (rowFocused) st.accent else st.block
            r.set(pad, pad, w - pad, h - pad)
            c.drawRoundRect(r, radius, radius, fill)
            title.color = st.textDim
            c.drawText(emptyText, 12 * density, h / 2 + title.textSize / 3, title)
        } else {
            for (p in programmes) {
                var x1 = st.xOf(p.start); val x2 = st.xOf(p.stop)
                if (x2 < 0 || x1 > w) continue
                if (x1 < 0) x1 = 0f
                val focused = rowFocused && st.focusTime >= p.start && st.focusTime < p.stop
                fill.color = when {
                    focused -> st.accent
                    now >= p.start && now < p.stop -> st.blockNow
                    else -> st.block
                }
                r.set(x1 + pad, pad, x2 - pad, h - pad)
                if (r.width() <= 0) continue
                c.drawRoundRect(r, radius, radius, fill)
                val avail = r.width() - 16 * density
                if (avail > 10 * density) {
                    title.color = st.text
                    val tLen = title.breakText(p.title, true, avail, null)
                    val t = if (tLen < p.title.length) p.title.substring(0, maxOf(0, tLen - 1)) + "…" else p.title
                    c.drawText(t, r.left + 8 * density, r.top + h * 0.42f, title)
                    sub.color = if (focused) st.text else st.textDim
                    val tm = Fmt.time(p.start) + " - " + Fmt.time(p.stop)
                    val sLen = sub.breakText(tm, true, avail, null)
                    c.drawText(tm.substring(0, sLen), r.left + 8 * density, r.top + h * 0.78f, sub)
                }
            }
        }
        val nx = st.xOf(now)
        if (nx in 0f..w) c.drawLine(nx, 0f, nx, h, nowLine)
    }
}

/** Time labels above the grid. */
class TimeRulerView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {
    var state: GuideState? = null
    private val density = ctx.resources.displayMetrics.density
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 13 * density; color = 0xFFB0BEC5.toInt() }
    private val tick = Paint().apply { color = 0x55FFFFFF; strokeWidth = density }

    override fun onDraw(c: Canvas) {
        val st = state ?: return
        val step = 30 * 60_000L
        var t = (st.start / step) * step
        val w = width.toFloat()
        while (true) {
            val x = st.xOf(t)
            if (x > w) break
            if (x >= 0) {
                c.drawLine(x, height * 0.6f, x, height.toFloat(), tick)
                c.drawText(Fmt.time(t), x + 4 * density, height * 0.55f, p)
            }
            t += step
        }
    }
}

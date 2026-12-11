package com.zapptv.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.View

/**
 * Catch-up timeline for the playing channel. LEFT / RIGHT moves the cursor back in time
 * (1 min per press, faster when the key is held), OK starts the replay from the cursor.
 * Drawn with a handful of primitives so it is cheap even on slow boxes.
 */
class TimelineBar @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {
    data class Prog(val start: Long, val stop: Long, val title: String)

    /** programmes around now (sorted); may be empty */
    var progs: List<Prog> = emptyList()
    /** how far back the provider keeps recordings */
    var earliest = 0L
    var cursor = 0L
        private set
    var onPick: ((Long) -> Unit)? = null
    var onMove: (() -> Unit)? = null
    var accent = 0xFF1E88E5.toInt()

    private val d = ctx.resources.displayMetrics.density
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x40FFFFFF }
    private val played = Paint(Paint.ANTI_ALIAS_FLAG)
    private val knob = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt() }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3 * d }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt(); textSize = 14 * d; typeface = Typeface.DEFAULT_BOLD }
    private val dim = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xB3FFFFFF.toInt(); textSize = 12 * d }
    private val chip = Paint(Paint.ANTI_ALIAS_FLAG)
    private val r = RectF()

    init { isFocusable = true }

    fun reset(now: Long = System.currentTimeMillis()) { cursor = now; invalidate() }

    private fun now() = System.currentTimeMillis()
    val atLive get() = now() - cursor < 45_000

    /** programme shown on the bar = the one under the cursor (or a 2 hour window when there is no guide) */
    fun shown(): Prog {
        val c = cursor
        progs.firstOrNull { it.start <= c && it.stop > c }?.let { return it }
        val n = now()
        return Prog(minOf(c, n) - 90 * 60_000L, maxOf(c, n) + 30 * 60_000L, "")
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val step = when { event.repeatCount > 20 -> 10; event.repeatCount > 6 -> 5; else -> 1 } * 60_000L
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> { move(-step); return true }
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { move(step); return true }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> { onPick?.invoke(cursor); return true }
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun move(delta: Long) {
        val n = now()
        cursor = (cursor + delta).coerceIn(minOf(n, maxOf(earliest, n - 7 * 86400_000L)), n)
        invalidate(); onMove?.invoke()
    }

    override fun onDraw(c: Canvas) {
        val n = now()
        val p = shown()
        val span = (p.stop - p.start).coerceAtLeast(60_000L).toFloat()
        val left = 4 * d; val right = width - 4 * d
        val cy = height - 18 * d
        val w = right - left
        fun x(t: Long) = left + (((t - p.start) / span).coerceIn(0f, 1f)) * w
        val h = 6 * d
        // track, recorded part (up to now) and the live edge
        r.set(left, cy - h / 2, right, cy + h / 2); c.drawRoundRect(r, h, h, track)
        played.color = accent and 0x00FFFFFF or 0x99000000.toInt()
        r.set(left, cy - h / 2, x(n), cy + h / 2); c.drawRoundRect(r, h, h, played)
        played.color = accent
        r.set(left, cy - h / 2, x(cursor), cy + h / 2); c.drawRoundRect(r, h, h, played)
        // start / end labels
        c.drawText(Fmt.time(p.start), left, cy + 17 * d, dim)
        val endL = Fmt.time(p.stop); c.drawText(endL, right - dim.measureText(endL), cy + 17 * d, dim)
        // cursor knob
        val kx = x(cursor)
        ring.color = if (isFocused) accent else 0x80FFFFFF.toInt()
        c.drawCircle(kx, cy, (if (isFocused) 11 else 8) * d, knob)
        if (isFocused) c.drawCircle(kx, cy, 13 * d, ring)
        // label above the knob: LIVE or "−12 min · 20:35"
        val back = (n - cursor) / 60_000L
        val label = if (atLive) "LIVE  •  ◀ to rewind" else "−${if (back >= 60) "${back / 60}h ${back % 60}m" else "$back min"}  •  ${Fmt.time(cursor)}  •  OK to play"
        val tw = text.measureText(label)
        // a label wider than the bar (or a bar not laid out yet) simply starts at the left edge
        val lx = if (right - tw <= left) left else (kx - tw / 2).coerceIn(left, right - tw)
        val ty = cy - 20 * d
        chip.color = if (atLive) 0xFFE53935.toInt() else accent
        r.set(lx - 10 * d, ty - 17 * d, lx + tw + 10 * d, ty + 6 * d)
        if (isFocused) c.drawRoundRect(r, 11 * d, 11 * d, chip)
        c.drawText(label, lx, ty, text)
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: android.graphics.Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect); invalidate()
    }
}

package com.zapptv.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.view.animation.DecelerateInterpolator
import android.widget.ImageButton
import com.zapptv.sync.PlanState

/** Progress ring with the percentage in the middle (drawn only when the value changes). */
class RingDrawable(ctx: Context, private val accent: Int) : Drawable() {
    private val dp = ctx.resources.displayMetrics.density
    private val sp = ctx.resources.displayMetrics.scaledDensity
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3 * dp; color = 0x33FFFFFF }
    private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3 * dp; strokeCap = Paint.Cap.ROUND; color = accent }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt(); textAlign = Paint.Align.CENTER; typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
    }
    private val oval = RectF()
    private var shown = 0f
    private var anim: ValueAnimator? = null
    var problem = false
        set(v) { field = v; paintColors(); invalidateSelf() }

    fun reset() { anim?.cancel(); shown = 0f; problem = false; invalidateSelf() }

    // on the highlighted (selected) button the ring turns white on a dark track, so it always stands out – the same
    // look whichever button the highlight is on when you come back to Home
    private var focused = false
    override fun isStateful() = true
    override fun onStateChange(state: IntArray): Boolean {
        val f = state.contains(android.R.attr.state_focused) || state.contains(android.R.attr.state_selected)
        if (f == focused) return false
        focused = f
        paintColors(); invalidateSelf()
        return true
    }
    private fun paintColors() {
        arc.color = when { problem -> 0xFFFFA726.toInt(); focused -> 0xFFFFFFFF.toInt(); else -> accent }
        track.color = if (focused) 0x40000000 else 0x33FFFFFF
    }

    /** glides to the new value (0..1) */
    fun to(v: Float) {
        val t = v.coerceIn(0f, 1f)
        if (t <= shown + 0.001f && t < 1f) return
        anim?.cancel()
        anim = ValueAnimator.ofFloat(shown, t).apply {
            duration = if (t >= 1f) 500 else 900
            interpolator = DecelerateInterpolator()
            addUpdateListener { shown = it.animatedValue as Float; invalidateSelf() }
            start()
        }
    }

    override fun draw(c: Canvas) {
        val b = bounds
        val r = minOf(b.width(), b.height()) / 2f - track.strokeWidth
        val cx = b.exactCenterX(); val cy = b.exactCenterY()
        oval.set(cx - r, cy - r, cx + r, cy + r)
        c.drawOval(oval, track)
        if (shown > 0f) c.drawArc(oval, -90f, 360f * shown, false, arc)
        val pct = (shown * 100).toInt()
        text.textSize = if (pct >= 100) 9.5f * sp else 11f * sp
        c.drawText("$pct%", cx, cy - (text.descent() + text.ascent()) / 2f, text)
    }

    override fun getIntrinsicWidth() = (36 * dp).toInt()
    override fun getIntrinsicHeight() = (36 * dp).toInt()
    override fun setAlpha(a: Int) { text.alpha = a; arc.alpha = a }
    override fun setColorFilter(cf: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}

/**
 * The refresh button turns into a percentage ring while an update (playlists, TV Guide or both) runs,
 * stays at 100 % for 10 seconds when it is done, then becomes the refresh button again by itself.
 */
class UpdateRing(private val btn: ImageButton, accent: Int, private val icon: Int) {
    private val ring = RingDrawable(btn.context, accent)
    private val padIdle = btn.paddingLeft
    private val padRing = (5 * btn.resources.displayMetrics.density).toInt()
    private var showing = false
    private var running = false
    private val restore = Runnable {
        if (running) return@Runnable
        showing = false
        btn.setPadding(padIdle, padIdle, padIdle, padIdle)
        btn.setImageResource(icon)
        btn.contentDescription = "Update now"
    }

    private var runStart = -1L

    fun update(s: PlanState) {
        if (s.running) {
            running = true
            btn.removeCallbacks(restore)
            // a new update (also one starting during the 10 s at 100 %) begins from 0; joining one that runs glides up to where it is
            if (!showing || s.startedAt != runStart) {
                runStart = s.startedAt
                ring.reset()
                if (!showing) {
                    showing = true
                    btn.setPadding(padRing, padRing, padRing, padRing)
                    btn.setImageDrawable(ring)
                }
            }
            ring.to(maxOf(0f, s.progress))
            btn.contentDescription = "Updating ${(maxOf(0f, s.progress) * 100).toInt()}%"
        } else if (running) {
            running = false
            btn.removeCallbacks(restore)
            val completed = s.finishedAt > 0 && s.finishedAt >= s.startedAt
            if (completed) {
                ring.problem = s.error.isNotEmpty()
                ring.to(1f)
                btn.contentDescription = "Update complete"
                btn.postDelayed(restore, 10_000)
            } else {
                // the updater was stopped (box going to sleep, app closed): no false 100 % – it continues next time
                btn.post(restore)
            }
        }
    }

    fun release() { btn.removeCallbacks(restore) }
}

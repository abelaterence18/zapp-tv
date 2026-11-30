package com.zapptv.ui

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout

/**
 * Progress bar animated by the render thread (scale / slide of a ready-made view), so it glides at the
 * screen's full frame rate even while the box is busy. Real percentage when known, a sliding segment otherwise.
 */
class SmoothBar(ctx: Context, color: Int) : FrameLayout(ctx) {
    private val d = ctx.resources.displayMetrics.density
    private fun pill(c: Int) = GradientDrawable().apply { setColor(c); cornerRadius = 4 * d }
    private val fill = View(ctx).apply { background = pill(color); pivotX = 0f; scaleX = 0f; visibility = GONE }
    private val seg = View(ctx).apply { background = pill(color) }
    private var indeterminate = true
    private var target = 0f

    init {
        background = pill(0x33FFFFFF)
        addView(fill, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(seg, LayoutParams(0, LayoutParams.MATCH_PARENT))
        clipChildren = true
        post { startSlide() }
    }

    private fun startSlide() {
        if (!indeterminate || width == 0) return
        val w = (width * 0.3f).toInt()
        seg.layoutParams = (seg.layoutParams as LayoutParams).apply { width = w }
        seg.translationX = -w.toFloat()
        seg.animate().translationX(width.toFloat()).setDuration(1300).setInterpolator(AccelerateDecelerateInterpolator())
            .withLayer().withEndAction { startSlide() }.start()
    }

    /** f = 0..1, or < 0 for "working, amount unknown" */
    fun set(f: Float) {
        if (f < 0f) {
            if (!indeterminate) { indeterminate = true; fill.visibility = GONE; seg.visibility = VISIBLE; startSlide() }
            return
        }
        if (indeterminate) {
            indeterminate = false
            seg.animate().cancel(); seg.visibility = GONE
            fill.visibility = VISIBLE; fill.scaleX = 0f
        }
        if (kotlin.math.abs(f - target) < 0.001f) return
        target = f
        // glides to the new value over about the time until the next update arrives
        fill.animate().scaleX(f.coerceIn(0f, 1f)).setDuration(900).setInterpolator(LinearInterpolator()).start()
    }
}

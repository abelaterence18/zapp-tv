package com.zapptv.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

/**
 * Keeps the focused row in the middle of the list while you scroll with the remote,
 * so you always see the next channels below (and above) the one you are on.
 */
/** Offset from the top for the selected row: as close to the middle as possible, on a whole-row boundary. */
fun alignedTop(listH: Int, rowH: Int): Int = if (rowH <= 0) maxOf(0, listH / 2) else ((listH / 2 - rowH / 2).coerceAtLeast(0) / rowH) * rowH

class CenterLayoutManager(ctx: Context) : LinearLayoutManager(ctx) {
    /** while set, focus placed by the app snaps into place instead of gliding (no up/down wobble when a menu opens) */
    var snapUntil = 0L
    var holdUntil = 0L
    private var lastMove = 0L
    private val decel = android.view.animation.DecelerateInterpolator(1.6f)
    private val linear = android.view.animation.LinearInterpolator()
    override fun requestChildRectangleOnScreen(parent: RecyclerView, child: View, rect: Rect, immediate: Boolean, focusedChildVisible: Boolean): Boolean {
        // rows line up with the top edge: the selected row sits near the middle and the top row is never cut in half
        val dy = child.top - alignedTop(parent.height - parent.paddingTop - parent.paddingBottom, child.height) - parent.paddingTop
        if (dy == 0) return false
        val now = System.currentTimeMillis()
        // focus placed by the app on a row that is already fully visible: the list stays still
        if (now < holdUntil && child.top >= 0 && child.bottom <= parent.height) return false
        when {
            // never scroll in the middle of a layout pass (RecyclerView restoring focus): do it right after
            parent.isComputingLayout -> parent.post { parent.scrollBy(0, child.top - alignedTop(parent.height - parent.paddingTop - parent.paddingBottom, child.height) - parent.paddingTop) }
            immediate || now < snapUntil -> parent.scrollBy(0, dy)
            // key held down / pressed quickly: one continuous glide at even speed, each step blending into the next
            // (a new smooth scroll starts from where the running one is, so the motion never stops or jumps)
            now - lastMove < 220 -> {
                val gap = (now - lastMove).coerceIn(50, 160).toInt()
                parent.smoothScrollBy(0, dy, linear, (gap * 1.15f).toInt())
            }
            else -> parent.smoothScrollBy(0, dy, decel, 170)
        }
        lastMove = now
        return true
    }
}

/** Paints the four corners in [color] so a square video looks rounded (SurfaceView cannot be clipped cheaply). */
class CornerMaskView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {
    var radius = 18f * ctx.resources.displayMetrics.density
    var color = 0xFF0B1424.toInt()
        set(v) { field = v; paint.color = v; invalidate() }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = this@CornerMaskView.color }
    private val path = Path()
    private val r = RectF()

    override fun onDraw(c: Canvas) {
        path.reset()
        path.fillType = Path.FillType.EVEN_ODD
        r.set(0f, 0f, width.toFloat(), height.toFloat())
        path.addRect(r, Path.Direction.CW)
        path.addRoundRect(r, radius, radius, Path.Direction.CW)
        c.drawPath(path, paint)
    }
}

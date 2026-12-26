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

class CenterLayoutManager(ctx: Context, private val steady: Boolean = false) : LinearLayoutManager(ctx) {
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
            immediate || now < snapUntil -> { stopGlide(); parent.scrollBy(0, dy) }
            steady && (gliding || now - lastMove < 220) -> glide(parent, child)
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

    // ---- folder and channel lists, key held down: boxes hand over a held key in bursts (two steps at once, then a pause of a tenth of
    // a second). Moving step by step copies that rhythm and looks jerky. Here the list follows the selected row at a speed
    // that only changes gradually, worked out anew for every picture on screen, so bursts and pauses even out.
    private var gliding = false
    private var goal: View? = null
    private var list: RecyclerView? = null
    private var speed = 0f          // pixels per second
    private var carry = 0f
    private var frameAt = 0L
    private val frame = android.view.Choreographer.FrameCallback { t -> onGlideFrame(t) }

    private fun glide(parent: RecyclerView, child: View) {
        goal = child; list = parent
        if (gliding) return
        parent.stopScroll()
        gliding = true; speed = 0f; carry = 0f; frameAt = 0L
        android.view.Choreographer.getInstance().postFrameCallback(frame)
    }

    /** before a step of 3 rows: the list catches up just enough for the whole step to fit on screen (full speed) */
    fun makeRoom(down: Boolean) {
        val rv = list ?: return
        val row = rv.focusedChild ?: return
        if (!gliding || rv.isComputingLayout || row.height <= 0) return
        val high = rv.height - rv.paddingTop - rv.paddingBottom
        val slot = alignedTop(high, row.height)
        val away = row.top - slot - rv.paddingTop
        // rows there are beside the selected row's place, less the 3 of the step
        val keep = ((if (down) high / row.height - 1 - slot / row.height else slot / row.height) - 3).coerceAtLeast(0) * row.height
        if (down && away > keep) rv.scrollBy(0, away - keep) else if (!down && away < -keep) rv.scrollBy(0, away + keep)
    }

    private fun stopGlide() {
        if (!gliding) return
        gliding = false; goal = null; list = null
        android.view.Choreographer.getInstance().removeFrameCallback(frame)
    }

    private fun onGlideFrame(t: Long) {
        val rv = list ?: return stopGlide()
        // always measured from where the selected row really is, so the end position is exact
        val row = rv.focusedChild ?: goal ?: return stopGlide()
        if (!rv.isAttachedToWindow || row.parent !== rv || row.height <= 0) return stopGlide()
        if (rv.isComputingLayout) { android.view.Choreographer.getInstance().postFrameCallback(frame); return }
        val dt = if (frameAt == 0L) 1f / 60 else ((t - frameAt) / 1e9f).coerceIn(0.001f, 0.05f)
        frameAt = t
        val slot = alignedTop(rv.height - rv.paddingTop - rv.paddingBottom, row.height)
        val away = (row.top - slot - rv.paddingTop).toFloat()
        if (away == 0f) return stopGlide()
        // the selected row never gets out of view: what is too far away is made up at once
        val beside = if (away > 0) (rv.height - rv.paddingTop - rv.paddingBottom) / row.height - 1 - slot / row.height else slot / row.height
        val most = (beside.coerceIn(1, 5) * row.height).toFloat()
        val rest = away.coerceIn(-most, most)
        // a spring without any overshoot
        val time = if (kotlin.math.abs(away) > 4 * row.height) 0.08f else 0.11f
        val w = 2f / time; val x = w * dt
        val e = 1f / (1f + x + 0.48f * x * x + 0.235f * x * x * x)
        val k = (speed + w * rest) * dt
        speed = (speed - w * k) * e
        carry += away - (rest + k) * e
        var px = carry.toInt()
        if (kotlin.math.abs(rest) < 2f) px = away.toInt()
        // never past the goal
        px = if (away > 0) px.coerceIn(0, away.toInt()) else px.coerceIn(away.toInt(), 0)
        if (px != 0) {
            carry -= px
            val before = row.top
            rv.scrollBy(0, px)
            if (row.top == before) return stopGlide()       // the list's own end
        }
        android.view.Choreographer.getInstance().postFrameCallback(frame)
    }

    override fun onDetachedFromWindow(view: RecyclerView, recycler: RecyclerView.Recycler) {
        stopGlide()
        super.onDetachedFromWindow(view, recycler)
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

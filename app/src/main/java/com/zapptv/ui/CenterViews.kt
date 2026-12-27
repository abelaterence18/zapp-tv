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
            immediate || now < snapUntil -> parent.scrollBy(0, dy)
            // pressed quickly: the highlight stays in its place and the names change under it, always whole rows
            steady && now - lastMove < 220 -> { parent.stopScroll(); parent.scrollBy(0, child.top - alignedTop(parent.height - parent.paddingTop - parent.paddingBottom, child.height) - parent.paddingTop) }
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

    // ---- UP / DOWN held in the folder and channel lists. Boxes hand over a held key in bursts (two steps at once, then a
    // pause), so the list keeps its own even beat instead: the highlight stays in its place, the names change under it in
    // whole rows and are always sharp. Slow at first, faster after 2 s, fastest after 4 s.
    private var list: RecyclerView? = null
    private var dir = 0
    private var downAt = 0L         // when the key went down
    private var heardAt = 0L        // the box's last word that it is still held
    private var beatAt = 0L
    private val beat = android.view.Choreographer.FrameCallback { t -> onBeat(t) }

    /** true while the list runs by itself under a held key */
    val holding: Boolean get() = dir != 0
    /** the key was let go: the highlight has come to rest */
    var onRest: (() -> Unit)? = null

    /** every key of a row comes by here first; true = the list takes care of it */
    fun held(e: android.view.KeyEvent): Boolean {
        val d = when (e.keyCode) { android.view.KeyEvent.KEYCODE_DPAD_DOWN -> 1; android.view.KeyEvent.KEYCODE_DPAD_UP -> -1; else -> 0 }
        if (!steady || d == 0 || e.action != android.view.KeyEvent.ACTION_DOWN || e.repeatCount == 0) { rest(); return false }
        heardAt = android.os.SystemClock.uptimeMillis(); downAt = e.downTime
        if (dir == 0) { list?.stopScroll(); beatAt = 0L; android.view.Choreographer.getInstance().postFrameCallback(beat) }
        dir = d
        return true
    }

    private fun rest() {
        if (dir == 0) return
        dir = 0
        android.view.Choreographer.getInstance().removeFrameCallback(beat)
        onRest?.invoke()
    }

    private fun onBeat(t: Long) {
        val rv = list
        val now = android.os.SystemClock.uptimeMillis()
        // let go (also when the box forgets to say so), or the highlight went somewhere else
        if (dir == 0 || rv == null || !rv.isAttachedToWindow || now - heardAt > 300 || rv.focusedChild == null) return rest()
        android.view.Choreographer.getInstance().postFrameCallback(beat)
        val time = now - downAt
        val lite = com.zapptv.core.Prefs.liteMode
        // low-end boxes: fewer, bigger steps
        val every = if (time <= 2000 || lite) 50 else 33
        val rows = when { time > 4000 -> if (lite) 6 else 4; time > 2000 -> if (lite) 3 else 2; else -> 1 }
        if (beatAt != 0L && (t - beatAt) / 1_000_000 < every - 8) return
        beatAt = t
        var left = rows
        while (left > 0) { val n = step(rv, left); if (n == 0) break; left -= n }
    }

    /** moves up to [want] rows at once and says how many (0 = the end of the list) */
    private fun step(rv: RecyclerView, want: Int): Int {
        if (rv.isComputingLayout) return 0
        val row = rv.focusedChild ?: return 0
        val from = rv.getChildAdapterPosition(row)
        if (from == RecyclerView.NO_POSITION || row.height <= 0) return 0
        val slot = alignedTop(rv.height - rv.paddingTop - rv.paddingBottom, row.height)
        // the row that has the highlight must stay on screen until the next one has it
        val n = minOf(want, (slot / row.height).coerceAtLeast(1))
        val to = (from + dir * n).coerceIn(0, maxOf(0, (rv.adapter?.itemCount ?: 0) - 1))
        if (to == from) return 0
        val away = row.top + (to - from) * row.height - slot - rv.paddingTop
        if (away * dir > 0) rv.scrollBy(0, away)
        val next = rv.findViewHolderForAdapterPosition(to)?.itemView ?: return 0
        snapUntil = maxOf(snapUntil, System.currentTimeMillis() + 60)
        next.requestFocus()
        return kotlin.math.abs(to - from)
    }

    override fun onAttachedToWindow(view: RecyclerView) { super.onAttachedToWindow(view); list = view }

    override fun onDetachedFromWindow(view: RecyclerView, recycler: RecyclerView.Recycler) {
        rest(); list = null
        super.onDetachedFromWindow(view, recycler)
    }
}

/**
 * The poster pages of Movies and Series. UP / DOWN always go to the poster right above / below, and the page is there before
 * the highlight moves. (Left to Android, a quick second press could take the highlighted poster off the page while it was
 * still sliding, and the highlight ended up on the Search button.)
 */
class PosterGridManager(ctx: Context, span: Int) : androidx.recyclerview.widget.GridLayoutManager(ctx, span) {
    private var movedAt = 0L

    /** true = the key is dealt with */
    fun move(rv: RecyclerView, e: android.view.KeyEvent): Boolean {
        val d = when (e.keyCode) { android.view.KeyEvent.KEYCODE_DPAD_DOWN -> 1; android.view.KeyEvent.KEYCODE_DPAD_UP -> -1; else -> return false }
        if (e.action != android.view.KeyEvent.ACTION_DOWN) return false
        val row = rv.focusedChild ?: return false
        val from = rv.getChildAdapterPosition(row)
        val count = rv.adapter?.itemCount ?: 0
        if (from == RecyclerView.NO_POSITION || count == 0 || rv.isComputingLayout) return true
        val held = e.repeatCount > 0
        // top row: a press goes up to the Search button as always, a held key stops here
        if (d < 0 && from < spanCount) return held
        if (d > 0 && from / spanCount >= (count - 1) / spanCount) return true
        val now = android.os.SystemClock.uptimeMillis()
        // held: an even pace the pictures can follow
        if (held && now - movedAt < (if (com.zapptv.core.Prefs.liteMode) 140 else 95)) return true
        val quick = held || now - movedAt < 350
        movedAt = now
        val to = minOf(from + d * spanCount, count - 1)
        val next = rv.findViewHolderForAdapterPosition(to)?.itemView
        // one calm press: the page slides as before
        if (!quick && next != null) { next.requestFocus(); return true }
        rv.stopScroll()
        val m = row.layoutParams as android.view.ViewGroup.MarginLayoutParams
        val top = row.top + d * (row.height + m.topMargin + m.bottomMargin)
        val low = top + row.height - (rv.height - rv.paddingBottom)
        val dy = if (top < rv.paddingTop) top - rv.paddingTop else if (low > 0) low else 0
        if (dy != 0) rv.scrollBy(0, dy)
        rv.findViewHolderForAdapterPosition(to)?.itemView?.requestFocus()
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

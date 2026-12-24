package com.zapptv.ui

import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import coil.load
import com.zapptv.R

/**
 * What you see between two channels: the last picture dims softly, the new channel's logo stands on it, and the first
 * real picture takes it away again. It lies inside the player's own overlay, so it follows the picture everywhere
 * (full screen, the Live TV menu, the guide).
 *
 *  SOFT: a normal switch – the old picture is still there, dimmed, with the logo.
 *  FULL: the channel takes long or fails – the old picture is covered, with name and state.
 *
 * calm (low-end mode, or animations off): nothing is animated, and a channel that starts quickly shows no curtain at all.
 * Two small separate views instead of one big fading layer: the box only blends one plain colour over the video.
 */
class ZapCurtain(host: FrameLayout, private val calm: Boolean, private val dp: (Int) -> Int) {
    private enum class Level { NONE, SOFT, FULL }
    private var level = Level.NONE

    private val veil = View(host.context).apply { setBackgroundColor(0xFF070B14.toInt()); alpha = 0f; visibility = View.GONE; isClickable = false; isFocusable = false }
    private val box = LinearLayout(host.context).apply {
        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
        alpha = 0f; visibility = View.GONE; isClickable = false; isFocusable = false
    }
    private val logo = ImageView(host.context).apply { id = R.id.zapLogo; scaleType = ImageView.ScaleType.FIT_CENTER }
    private val name = TextView(host.context).apply {
        id = R.id.zapName; setTextColor(0xFFFFFFFF.toInt()); textSize = 18f; setTypeface(null, Typeface.BOLD); gravity = Gravity.CENTER; maxLines = 2
    }
    private val state = TextView(host.context).apply { id = R.id.zapState; setTextColor(QUIET); textSize = 14f; gravity = Gravity.CENTER; visibility = View.GONE }

    init {
        box.addView(logo, LinearLayout.LayoutParams(dp(132), dp(78)))
        box.addView(name, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(12) })
        box.addView(state, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(6) })
        host.addView(veil, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        host.addView(box, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER).apply { marginStart = dp(16); marginEnd = dp(16) })
    }

    /** calm boxes: the curtain comes only when the channel is not there after a moment */
    private val calmBegin = Runnable { if (level == Level.SOFT) { set(veil, SOFT); set(box, 1f) } }

    fun begin(logoUrl: String, channel: String, withName: Boolean) {
        // the previous channel's logo never stands for this one while its own is loading
        logo.load(logoUrl.ifEmpty { null }) { crossfade(false); error(R.drawable.ic_tv) }
        name.text = channel; showName(withName)
        state.text = "Connecting…"; state.setTextColor(QUIET); state.visibility = View.GONE
        val shown = level != Level.NONE
        level = Level.SOFT
        if (calm) {
            veil.removeCallbacks(calmBegin)
            // zapping on while it is up: it simply stays, with the new logo
            if (shown && veil.visibility == View.VISIBLE) calmBegin.run() else veil.postDelayed(calmBegin, 220)
            return
        }
        fade(veil, SOFT, 180, 0)
        fade(box, 1f, 180, if (shown) 0 else 110)
    }

    /** the picture is not coming quickly: nothing of the old channel may stay in view */
    fun full() {
        veil.removeCallbacks(calmBegin)
        if (level == Level.FULL) return
        level = Level.FULL
        name.visibility = View.VISIBLE; state.visibility = View.VISIBLE
        if (calm) { set(veil, FULL); set(box, 1f) } else { fade(veil, FULL, 260, 0); fade(box, 1f, 160, 0) }
    }

    fun state(text: String, color: Int) { state.text = text; state.setTextColor(color) }

    /** the name is left out where the info bar already shows it */
    fun showName(on: Boolean) { if (level != Level.FULL) name.visibility = if (on) View.VISIBLE else View.GONE }

    fun clear() {
        veil.removeCallbacks(calmBegin)
        if (level == Level.NONE) return
        level = Level.NONE
        if (calm) { set(veil, 0f); set(box, 0f) } else { fade(veil, 0f, 200, 0); fade(box, 0f, 140, 0) }
    }

    private fun set(v: View, a: Float) { v.animate().cancel(); v.alpha = a; v.visibility = if (a > 0f) View.VISIBLE else View.GONE }

    private fun fade(v: View, to: Float, ms: Long, after: Long) {
        v.animate().cancel()
        if (to > 0f) v.visibility = View.VISIBLE else if (v.visibility != View.VISIBLE) { v.alpha = 0f; return }
        v.animate().alpha(to).setStartDelay(after).setDuration(ms).withEndAction { if (to == 0f) v.visibility = View.GONE }.start()
    }

    companion object {
        private const val SOFT = 0.62f
        private const val FULL = 0.95f
        val QUIET = 0xB3FFFFFF.toInt()
    }
}

package com.zapptv.player

import android.app.Activity
import android.os.Build
import android.view.Display
import com.zapptv.core.Prefs

/**
 * Match Frame Rate: European channels run at 25/50 fps, but most boxes send 60 Hz to the TV.
 * 50 frames shown on 60 refreshes = a small judder every second (looks "laggy" even when nothing is wrong).
 * When the stream's real frame rate is known, the TV output is switched to a matching refresh rate
 * (same resolution), so motion is perfectly even. Only changes when needed, never while zapping between equal rates.
 */
object FrameRate {
    private var appliedFor = 0

    fun apply(a: Activity, fps: Int) {
        if (!Prefs.matchFrameRate || Prefs.steadyScreen || fps <= 0 || Build.VERSION.SDK_INT < 23) return
        if (fps == appliedFor) return
        val win = a.window ?: return
        val d: Display = try { if (Build.VERSION.SDK_INT >= 30) a.display ?: return else @Suppress("DEPRECATION") a.windowManager.defaultDisplay } catch (_: Throwable) { return }
        val cur = d.mode
        val same = d.supportedModes.filter { it.physicalWidth == cur.physicalWidth && it.physicalHeight == cur.physicalHeight }
        // best refresh: equal to the frame rate, else a whole multiple (25 -> 50, 24 -> 48 / 72, 30 -> 60)
        fun score(r: Float): Int {
            for (m in 1..5) if (kotlin.math.abs(r - fps * m) < 0.6f) return m
            return 99
        }
        val best = same.minByOrNull { val s = score(it.refreshRate); if (s == 99) 99 else (if (it.refreshRate >= 49f) 0 else 10) + s } ?: return
        if (score(best.refreshRate) == 99) return
        appliedFor = fps
        if (score(cur.refreshRate) != 99 && kotlin.math.abs(cur.refreshRate - best.refreshRate) < 0.6f) return   // already right
        val lp = win.attributes
        if (lp.preferredDisplayModeId != best.modeId) { lp.preferredDisplayModeId = best.modeId; win.attributes = lp }
    }

    /** back to the box's normal output when leaving the video screens */
    fun reset(a: Activity) {
        appliedFor = 0
        if (Build.VERSION.SDK_INT < 23) return
        val win = a.window ?: return
        val lp = win.attributes
        if (lp.preferredDisplayModeId != 0) { lp.preferredDisplayModeId = 0; win.attributes = lp }
    }
}

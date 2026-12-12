package com.zapptv.core

import android.os.SystemClock

/**
 * A clock for "how long did it take" that leaves out the time the box was asleep. While the TV is off, Android freezes
 * Zapp (or the whole box sleeps); the normal clock keeps running, so an update that started before the TV went off
 * looked like it took 52 minutes. A small heartbeat (one tick a second) notices every such gap and takes it out.
 */
object Awake {
    @Volatile private var paused = 0L
    @Volatile private var started = false

    private fun start() {
        if (started) return
        synchronized(this) {
            if (started) return
            started = true
            Thread({
                var last = SystemClock.elapsedRealtime()
                while (true) {
                    try { Thread.sleep(1000) } catch (_: InterruptedException) {}
                    val t = SystemClock.elapsedRealtime()
                    val gap = t - last
                    if (gap > 3000) paused += gap - 1000        // asleep / frozen: not working time
                    last = t
                }
            }, "zapp-awake").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }.start()
        }
    }

    /** milliseconds of awake time (only differences of it mean anything) */
    fun now(): Long { start(); return SystemClock.elapsedRealtime() - paused }
}

package com.zapptv.core

import android.os.Process
import kotlinx.coroutines.asCoroutineDispatcher
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicInteger

/**
 * Low-priority worker threads for heavy jobs (playlist / TV Guide import).
 * The Linux scheduler gives the screen and the video player precedence, so menus, spinners and
 * playback stay smooth on slow boxes even while a big guide is being parsed.
 */
object Bg {
    private val n = AtomicInteger()
    private fun factory(name: String) = ThreadFactory { r ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND + Process.THREAD_PRIORITY_LESS_FAVORABLE)
            r.run()
        }, "$name-${n.incrementAndGet()}").apply { isDaemon = true }
    }
    private val cores = Runtime.getRuntime().availableProcessors()
    /** parsing / downloads: leave at least one core free for the UI and decoder */
    val executor = Executors.newFixedThreadPool(if (cores <= 4) 2 else 3, factory("zapp-bg"))
    val io = executor.asCoroutineDispatcher()
    /** Room writes (single serial lane is enough) */
    val dbWrites = Executors.newFixedThreadPool(1, factory("zapp-db"))
}

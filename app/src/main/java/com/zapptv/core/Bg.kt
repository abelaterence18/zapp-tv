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
    val executor = Executors.newFixedThreadPool(if (Prefs.liteMode) 1 else if (cores <= 4) 2 else 3, factory("zapp-bg"))
    /** pause between saved batches, depending on what is on screen:
     *  Home with its live picture → long pauses; other menus → short; full-screen video or app hidden → none. */
    val breather: Long get() {
        val ctx = try { com.zapptv.data.Repo.appCtx } catch (_: Throwable) { return 8L }
        return when (com.zapptv.sync.UiState.read(ctx)) {
            // long enough for the app to get its turn on the database between two saved batches
            com.zapptv.sync.UiState.HOME -> if (Prefs.liteMode) 220L else 140L
            com.zapptv.sync.UiState.MENU -> if (Prefs.liteMode) 160L else 100L
            // watching full screen: short pauses too, so LEFT / BACK open the channel list at once
            com.zapptv.sync.UiState.FULL -> if (Prefs.liteMode) 100L else 60L
            else -> 0L   // Zapp closed / box idle (timed updates): full speed
        }
    }

    /** network threads of the background updater run at low priority too (downloads decrypt a lot of data) */
    /** the short, bounded job of saving the Cloud Guide runs at normal priority: at background priority Android gives
     *  it only a sliver of the processor while you use Zapp, and a 30-second save stretched to 7 minutes */
    fun normalPriority() {
        try { Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT) } catch (_: Throwable) {}
    }
    @Volatile var boostWrites = false

    fun lowPriority() {
        if (com.zapptv.sync.SyncProc.isUpdater) try { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) } catch (_: Throwable) {}
    }

    /** rows saved per step: small steps while you use the app, big ones when it is hidden / full-screen */
    val batchRows: Int get() {
        val ctx = try { com.zapptv.data.Repo.appCtx } catch (_: Throwable) { return 3000 }
        return when (com.zapptv.sync.UiState.read(ctx)) { com.zapptv.sync.UiState.HOME, com.zapptv.sync.UiState.MENU, com.zapptv.sync.UiState.FULL -> 2500; else -> 8000 }
    }
    val io = executor.asCoroutineDispatcher()
    /** Room writes (single serial lane is enough) */
    val dbWrites = Executors.newFixedThreadPool(1, factory("zapp-db"))
    /**
     * The app's database reads, beside the one lane for saves. (They used to share it: one save that had to wait for the
     * background updater held up every screen behind it – even opening Zapp.) A read still comes after the saves asked for
     * before it, so what you just watched or marked is always in the list; only a save that is held up is not waited for.
     */
    val dbReads: java.util.concurrent.Executor = object : java.util.concurrent.Executor {
        private val pool = Executors.newFixedThreadPool(3) { r ->
            Thread({ try { Process.setThreadPriority(4) } catch (_: Throwable) {}; r.run() }, "zapp-read-${n.incrementAndGet()}").apply { isDaemon = true }
        }
        @Volatile private var heldUp: java.util.concurrent.Future<*>? = null
        override fun execute(r: Runnable) {
            // booked at once, so it stands behind exactly the saves that were asked for before this read
            val behind = if (heldUp?.isDone == false) null else dbWrites.submit {}
            pool.execute {
                if (behind != null && !behind.isDone && heldUp?.isDone != false)
                    try { behind.get(400, java.util.concurrent.TimeUnit.MILLISECONDS) } catch (_: java.util.concurrent.TimeoutException) { heldUp = behind } catch (_: Exception) {}
                r.run()
            }
        }
    }
    /** the Cloud Guide save: one thread at normal priority for its whole run (a pool thread switches back to
     *  background priority after every saved step, and then gets only a sliver of the processor while Zapp is open) */
    val cloudLane = Executors.newFixedThreadPool(1) { r ->
        Thread({ try { Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT) } catch (_: Throwable) {}; r.run() }, "zapp-cloud").apply { isDaemon = true }
    }.asCoroutineDispatcher()
    /** reading your own / your provider's guide files during an update: normal priority while it runs (like the
     *  Cloud Guide save), 2 files at a time (1 on a low-end box) */
    val guideLane = Executors.newFixedThreadPool(if (Prefs.liteMode) 1 else 2) { r ->
        Thread({ try { Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT) } catch (_: Throwable) {}; r.run() }, "zapp-guide").apply { isDaemon = true }
    }.asCoroutineDispatcher()
    /** after the Cloud Guide save the database thread goes back to background priority (as before the save) */
    fun dbWritesLow() {
        if (com.zapptv.sync.SyncProc.isUpdater) dbWrites.execute { try { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND + Process.THREAD_PRIORITY_LESS_FAVORABLE) } catch (_: Throwable) {} }
    }
}

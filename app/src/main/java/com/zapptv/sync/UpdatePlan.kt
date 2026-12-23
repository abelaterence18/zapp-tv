package com.zapptv.sync

import android.content.Context
import com.zapptv.core.Prefs
import com.zapptv.data.Importer
import com.zapptv.data.Repo
import com.zapptv.epg.EpgImporter
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** One overall view of an update (playlists and/or TV Guide) for the screens: running, 0..1 progress, when it ended. */
data class PlanState(val running: Boolean = false, val progress: Float = -1f, val finishedAt: Long = 0L, val error: String = "", val startedAt: Long = 0L, val report: String = "")

/**
 * The whole update runs here, in the background updater (or inside the app on boxes that refuse the updater):
 *  - every playlist downloads and loads at the same time (the database is written by one at a time),
 *  - the TV Guide downloads while the playlists load, then is read,
 *  - progress is one honest percentage over all of it, and it never goes backwards.
 * A second request while an update runs waits for it (a "resume" just follows it) – never two updates at once.
 */
object UpdatePlan {
    const val ALL = -1L
    private val mutex = Mutex()
    private val _state = MutableStateFlow(PlanState())
    val state: StateFlow<PlanState> = _state

    @Volatile private var pids: List<Long> = emptyList()
    @Volatile private var withGuide = false
    @Volatile private var best = 0f

    private fun compute(): Float {
        var sum = 0f; var w = 0f
        for (id in pids) { sum += Importer.progressOf(id); w += 1f }
        if (withGuide) {
            // the guide is usually about as much work as all playlists together
            val gw = if (pids.isEmpty()) 1f else pids.size.toFloat()
            sum += gw * EpgImporter.overall.coerceIn(0f, 1f); w += gw
        }
        val f = if (w > 0f) sum / w else 0f
        best = maxOf(best, f.coerceIn(0f, 0.99f))
        return best
    }

    /** app side: progress reported by the updater */
    fun mirror(s: PlanState) { if (_state.value != s) _state.value = s }

    /**
     * playlist: ALL, 0 (none) or one playlist id. followIfBusy: when an update already runs, only wait for it.
     * scope: the TV Guide of this playlist only (0 = of every playlist).
     * Returns "" or the problems, one per line.
     */
    suspend fun run(ctx: Context, playlist: Long, guide: Boolean, force: Boolean, followIfBusy: Boolean = false, scope: Long = 0L): String {
        if (mutex.isLocked && followIfBusy) { mutex.withLock { }; return _state.value.error }
        return mutex.withLock {
            kotlinx.coroutines.coroutineScope {
                runJob = coroutineContext[kotlinx.coroutines.Job]
                try { runLocked(ctx, playlist, guide, force, scope) } finally { runJob = null }
            }
        }
    }

    @Volatile private var runJob: kotlinx.coroutines.Job? = null
    private val tuneScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)

    /**
     * The TV Guide source was changed (own links, provider, Cloud Guide, a new key): whatever update runs now is
     * stopped at once (everything it saved so far stays consistent – each saved step is complete) and the guide is
     * fetched straight away from the new source. Playlists that were being updated are updated again with it.
     */
    suspend fun restart(ctx: Context, scope: Long = 0L): String {
        val withPlaylists = mutex.isLocked && pids.isNotEmpty()
        runJob?.cancel()
        mutex.withLock { }
        return run(ctx, if (withPlaylists) ALL else 0L, guide = true, force = false, scope = if (withPlaylists) 0L else scope)
    }

    /** continues an update that was stopped half-way (box switched off, app closed); follows one that still runs */
    suspend fun resume(ctx: Context): String {
        if (mutex.isLocked) { mutex.withLock { }; return _state.value.error }
        val p = Prefs.resumePlaylist; val g = Prefs.resumeEpg
        if (!p && !g) return ""
        return run(ctx, if (p) ALL else 0L, g || (p && Prefs.updateEpgToo), false, followIfBusy = true)
    }

    private suspend fun runLocked(ctx: Context, playlist: Long, guide: Boolean, force: Boolean, scope: Long): String {
        val list = when (playlist) {
            ALL -> Repo.db.playlists().all()
            0L -> emptyList()
            else -> listOfNotNull(Repo.db.playlists().get(playlist))
        }
        pids = list.map { it.id }; withGuide = guide; best = 0f
        Importer.resetProgress(pids); EpgImporter.overall = 0f
        // why it started by itself when Zapp was opened (Error Report only)
        val why = Prefs.sig(0, "why")
        if (why.isNotEmpty()) Prefs.setSig(0, "why", "")
        val t0 = System.currentTimeMillis()
        EpgImporter.reuseFrom = if (scope != 0L) t0 else 0L
        val a0 = com.zapptv.core.Awake.now()          // durations: awake time only (a sleeping box does not count)
        _state.value = PlanState(true, 0f, _state.value.finishedAt, "", t0)
        val errs = StringBuffer()
        var tPl = 0L
        EpgImporter.report = ""
        com.zapptv.data.Importer.resetReport()
        try {
            coroutineScope {
                val ticker = launch { while (true) { _state.value = PlanState(true, compute(), 0L, "", t0); delay(250) } }
                try {
                    // the guide downloads while the playlists load (it is read once they are in)
                    val g = if (guide && list.isNotEmpty()) async { EpgImporter.prefetchLocal(ctx, scope) } else null
                    val tp = com.zapptv.core.Awake.now()
                    list.map { p ->
                        async { Importer.refreshLocal(ctx, p.id).exceptionOrNull()?.let { errs.append(p.name).append(": ").append(it.message).append('\n') } }
                    }.awaitAll()
                    tPl = com.zapptv.core.Awake.now() - tp
                    g?.await()
                    if (guide) EpgImporter.importAllLocal(ctx, force, scope).exceptionOrNull()?.let { errs.append("TV Guide: ").append(it.message).append('\n') }
                } finally { ticker.cancel() }
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            errs.append(e.message ?: "Update failed")
        } finally {
            val end = System.currentTimeMillis()
            val work = com.zapptv.core.Awake.now() - a0
            val asleep = (end - t0) - work
            val rep = buildString {
                append("Total ").append(EpgImporter.secs(work))
                if (asleep > 60_000) append(" (box asleep ").append(EpgImporter.secs(asleep)).append(", not counted)")
                if (why.isNotEmpty()) append(" • Started on opening: ").append(why)
                if (list.isNotEmpty()) append(" • Playlists ").append(EpgImporter.secs(tPl)).append(com.zapptv.data.Importer.report())
                if (guide && EpgImporter.report.isNotEmpty()) append("\n").append(EpgImporter.report)
            }
            _state.value = PlanState(false, 1f, end, errs.toString().trim(), t0, rep)
            // kept for diagnosis only (Settings → About → Error Report), never shown after an update
            try { java.io.File(ctx.filesDir, "last_update.txt").writeText(java.util.Date(end).toString() + "\n" + rep) } catch (_: Throwable) {}
            // a minute later, in the background: the database tune-up (keeps folders, guide and lists quick)
            tuneScope.launch { kotlinx.coroutines.delay(60_000); com.zapptv.data.AppDb.tuneUp() }
        }
        return errs.toString().trim()
    }
}

/** App entry point for every update: hands it to the background updater (or runs it here if the box refuses that). */
object Updates {
    private fun local(ctx: Context) = SyncProc.isUpdater || !SyncClient.available(ctx)

    /** follow = automatic updates: if one already runs, just wait for it instead of starting another afterwards */
    suspend fun run(ctx: Context, playlist: Long = UpdatePlan.ALL, guide: Boolean = Prefs.updateEpgToo, force: Boolean = false, follow: Boolean = false, scope: Long = 0L): String =
        if (local(ctx)) UpdatePlan.run(ctx, playlist, guide, force, follow, scope)
        else SyncClient.call(ctx, if (follow) "auto" else "update", playlist, force, guide, scope)

    /** refreshes the screens' copy of the updater's progress (cheap: one file date check) */
    fun poll(ctx: Context) { if (!local(ctx)) SyncState.mirror(ctx.applicationContext) }

    /** waits until no update runs */
    suspend fun awaitIdle(ctx: Context) {
        while (true) { poll(ctx); if (!running) return; delay(500) }
    }

    suspend fun resume(ctx: Context): String =
        if (local(ctx)) UpdatePlan.resume(ctx) else SyncClient.call(ctx, "resume")

    /** guide source changed: stop the running update and get the guide from the new source now */
    suspend fun restartGuide(ctx: Context, scope: Long = 0L): String =
        if (local(ctx)) UpdatePlan.restart(ctx, scope) else SyncClient.call(ctx, "restart", scope = scope)

    val running: Boolean get() = UpdatePlan.state.value.running || Importer.state.value.running || EpgImporter.state.value.running
}

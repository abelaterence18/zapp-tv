package com.zapptv.sync

import android.content.Context
import com.zapptv.data.ImportState
import com.zapptv.data.Importer
import com.zapptv.epg.EpgImporter
import com.zapptv.epg.EpgRepo
import com.zapptv.epg.EpgState
import org.json.JSONObject
import java.io.File

/**
 * Progress of the background updater, shared through a tiny file (written there, mirrored in the app).
 * While work runs the file is rewritten at least every second; if it goes quiet for longer the updater
 * has stopped, and the app stops showing "updating" instead of a progress that never moves.
 */
object SyncState {
    private fun file(ctx: Context) = File(ctx.filesDir, "sync_state.json")
    private const val STALE_MS = 20_000L

    // ---- updater side
    private var lastJson = ""
    private var lastWrite = 0L
    fun write(ctx: Context) {
        val p = Importer.state.value; val g = EpgImporter.state.value; val u = UpdatePlan.state.value
        val j = JSONObject()
            .put("pr", p.running).put("pid", p.playlistId).put("ps", p.stage).put("pe", p.error).put("pf", p.finishedAt).put("psn", Importer.runningSince)
            .put("gr", g.running).put("gs", g.stage).put("ge", g.error).put("gf", g.finishedAt).put("gsn", EpgImporter.runningSince)
            .put("gp", EpgImporter.progress.toDouble())
            .put("or", u.running).put("op", u.progress.toDouble()).put("of", u.finishedAt).put("oe", u.error).put("os", u.startedAt).put("ot", u.report)
            .toString()
        val now = System.currentTimeMillis()
        val busy = p.running || g.running || u.running
        // unchanged: rewrite only as a heartbeat while busy
        if (j == lastJson && !(busy && now - lastWrite > 1000)) return
        lastJson = j; lastWrite = now
        try {
            val f = file(ctx); val tmp = File(f.path + ".tmp")
            tmp.writeText(j); tmp.renameTo(f)
        } catch (_: Throwable) {}
    }

    // ---- app side
    private var lastMod = 0L
    private var lastEpgDone = 0L
    private fun anyRunning() = Importer.state.value.running || EpgImporter.state.value.running || UpdatePlan.state.value.running

    /** returns true while the updater reports work in progress */
    fun mirror(ctx: Context): Boolean {
        if (SyncProc.isUpdater) return anyRunning()
        val f = file(ctx)
        val mod = f.lastModified()
        if (mod == 0L) return false
        val stale = System.currentTimeMillis() - mod > STALE_MS
        // file dates are only exact to the second on many boxes: while work runs the (tiny) file is always read,
        // so the final "done" is never missed
        if (mod == lastMod && (!anyRunning() || stale)) {
            if (stale && anyRunning()) {
                // the updater went quiet (stopped by the system): show it as stopped, the next start continues it
                Importer.mirror(Importer.state.value.copy(running = false), 0L)
                EpgImporter.mirror(EpgImporter.state.value.copy(running = false), 0L, -1f)
                UpdatePlan.mirror(UpdatePlan.state.value.copy(running = false))
            }
            return anyRunning()
        }
        lastMod = mod
        val j = try { JSONObject(f.readText()) } catch (_: Throwable) { return false }
        val alive = !stale
        Importer.mirror(ImportState(alive && j.optBoolean("pr"), j.optLong("pid"), j.optString("ps"), j.optString("pe"), j.optLong("pf")), j.optLong("psn"))
        val gf = j.optLong("gf")
        EpgImporter.mirror(EpgState(alive && j.optBoolean("gr"), j.optString("gs"), j.optString("ge"), gf), j.optLong("gsn"), j.optDouble("gp", -1.0).toFloat())
        UpdatePlan.mirror(PlanState(alive && j.optBoolean("or"), j.optDouble("op", -1.0).toFloat(), j.optLong("of"), j.optString("oe"), j.optLong("os"), j.optString("ot")))
        if (gf > lastEpgDone) { if (lastEpgDone != 0L) EpgRepo.clearCache(); lastEpgDone = gf }
        return anyRunning()
    }
}

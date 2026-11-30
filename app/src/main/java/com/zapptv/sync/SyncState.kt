package com.zapptv.sync

import android.content.Context
import com.zapptv.data.ImportState
import com.zapptv.data.Importer
import com.zapptv.epg.EpgImporter
import com.zapptv.epg.EpgRepo
import com.zapptv.epg.EpgState
import org.json.JSONObject
import java.io.File

/** Progress of the background updater, shared through a tiny file (written there, mirrored in the app). */
object SyncState {
    private fun file(ctx: Context) = File(ctx.filesDir, "sync_state.json")

    // ---- updater side
    private var lastJson = ""
    fun write(ctx: Context) {
        val p = Importer.state.value; val g = EpgImporter.state.value
        val j = JSONObject()
            .put("pr", p.running).put("pid", p.playlistId).put("ps", p.stage).put("pe", p.error).put("pf", p.finishedAt).put("psn", Importer.runningSince)
            .put("gr", g.running).put("gs", g.stage).put("ge", g.error).put("gf", g.finishedAt).put("gsn", EpgImporter.runningSince)
            .put("gp", EpgImporter.progress.toDouble())
            .toString()
        if (j == lastJson) return
        lastJson = j
        try {
            val f = file(ctx); val tmp = File(f.path + ".tmp")
            tmp.writeText(j); tmp.renameTo(f)
        } catch (_: Throwable) {}
    }

    // ---- app side
    private var lastMod = 0L
    private var lastEpgDone = 0L
    /** returns true while the updater reports work in progress */
    fun mirror(ctx: Context): Boolean {
        val f = file(ctx)
        val mod = f.lastModified()
        if (mod == 0L) return false
        if (mod == lastMod) return Importer.state.value.running || EpgImporter.state.value.running
        lastMod = mod
        val j = try { JSONObject(f.readText()) } catch (_: Throwable) { return false }
        Importer.mirror(ImportState(j.optBoolean("pr"), j.optLong("pid"), j.optString("ps"), j.optString("pe"), j.optLong("pf")), j.optLong("psn"))
        val gf = j.optLong("gf")
        EpgImporter.mirror(EpgState(j.optBoolean("gr"), j.optString("gs"), j.optString("ge"), gf), j.optLong("gsn"), j.optDouble("gp", -1.0).toFloat())
        if (gf > lastEpgDone) { if (lastEpgDone != 0L) EpgRepo.clearCache(); lastEpgDone = gf }
        return j.optBoolean("pr") || j.optBoolean("gr")
    }
}

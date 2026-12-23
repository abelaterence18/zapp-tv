package com.zapptv.epg

import android.content.Context
import android.util.Xml
import androidx.room.withTransaction
import com.zapptv.core.Norm
import com.zapptv.core.Prefs
import com.zapptv.data.EpgChannel
import com.zapptv.data.EpgProgramme
import com.zapptv.data.Repo
import com.zapptv.core.Net
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.util.zip.GZIPInputStream

data class EpgState(val running: Boolean = false, val stage: String = "", val error: String = "", val finishedAt: Long = 0)

/**
 * XMLTV importer.
 *  1. downloads every source (provider xmltv.php, custom URLs, country presets)
 *  2. reads only the <channel> section of each and stores channel names
 *  3. auto-matches every playlist channel to an EPG channel (name + country aware)
 *  4. reads <programme> entries, keeping only matched channels in a rolling time window
 * Step 4's filter keeps the database small even with "all countries" guides.
 */
object EpgImporter {
    private val _state = MutableStateFlow(EpgState())
    val state: StateFlow<EpgState> = _state
    private val lock = Mutex()

    /** Kept for older settings screens / migration. */
    fun customSources(): MutableList<String> =
        EpgSources.list().filter { it.type == EpgSources.URL }.map { it.value }.toMutableList()

    /** 0..1 while programmes are read (for a real progress bar), -1 when unknown. Polled by the UI, never pushed. */
    @Volatile var runningSince = 0L
    @Volatile var progress = -1f
    @Volatile private var readBytes = 0L
    /** 0..1 over the whole guide update (download, channels, programmes, finish); only ever grows */
    @Volatile var overall = 0f
    internal fun bump(v: Float) { if (v > overall) overall = v.coerceAtMost(1f) }

    private class Counting(i: InputStream, val onRead: (Int) -> Unit) : java.io.FilterInputStream(i) {
        override fun read(): Int = super.read().also { if (it >= 0) onRead(1) }
        override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) onRead(it) }
    }

    private fun open(f: File, counter: ((Int) -> Unit)? = null): InputStream {
        val raw: InputStream = if (counter != null) Counting(FileInputStream(f), counter) else FileInputStream(f)
        val bis = BufferedInputStream(raw, 128 * 1024)
        bis.mark(4)
        val b1 = bis.read(); val b2 = bis.read()
        bis.reset()
        return if (b1 == 0x1f && b2 == 0x8b) BufferedInputStream(GZIPInputStream(bis, 64 * 1024), 128 * 1024) else bis
    }

    private fun metaFile(dir: File) = File(dir, "meta.json")
    private fun loadMeta(dir: File): JSONObject = try { JSONObject(metaFile(dir).readText()) } catch (_: Exception) { JSONObject() }

    /**
     * Downloads all sources in parallel (only what changed since last time), then rebuilds the guide.
     * When nothing changed and the guide is recent, only the fast matching step runs.
     */
    /** App: runs in the background updater process. Updater: does the work. force = full reload instead of the quick refresh. */
    suspend fun importAll(ctx: Context, force: Boolean = false): Result<Int> =
        com.zapptv.sync.Updates.run(ctx, 0L, guide = true, force = force).let { if (it.isEmpty()) Result.success(0) else Result.failure(java.io.IOException(it)) }

    fun mirror(s: EpgState, since: Long, prog: Float) { if (_state.value != s) _state.value = s; runningSince = since; progress = prog }

    suspend fun importAllLocal(ctx: Context, force: Boolean = false, only: Long = 0L): Result<Int> = withContext(com.zapptv.core.Bg.io) {
        Prefs.resumeEpg = true
        runningSince = System.currentTimeMillis()
        try {
            val r = if (only != 0L && ownGuideAlone(ctx, only)) importOwn(ctx, force) else importWithCloud(ctx, force, only)
            overall = 1f
            Prefs.resumeEpg = false   // not reached when the updater is stopped mid-way: the next start continues
            r
        } finally { runningSince = 0L }
    }

    /** true while the Zapp Cloud Guide covers every playlist: the normal guide sources are not downloaded at all */
    private suspend fun cloudCoversAll(ctx: Context): Boolean {
        if (!CloudGuide.enabled || !CloudGuide.hasRecent(ctx)) return false
        val c = CloudGuide.pids()
        return c.isNotEmpty() && Repo.db.playlists().all().all { it.id in c }
    }

    /**
     * Zapp Cloud Guide first (seconds); the normal update only for playlists it does not cover, or when the cloud guide
     * cannot be used and the one saved is more than 36 hours old (so a short outage never costs a slow update).
     */
    private suspend fun importWithCloud(ctx: Context, force: Boolean, only: Long = 0L): Result<Int> {
        // another guide source was chosen: once it is loaded, the cloud's guide file is no longer needed
        if (!CloudGuide.enabled) return importAllInner(ctx, force).also { if (it.isSuccess) GuideFile.clear(ctx) }
        // every playlist has a guide of its own: the Cloud Guide has nothing to do
        if (Repo.db.playlists().all().none { PlaylistGuide.followsBox(it.id) }) {
            Prefs.setSig(0, "cloudpids", "")
            return importAllInner(ctx, force)
        }
        val t0 = com.zapptv.core.Awake.now()
        var covered: Set<Long> = emptySet()
        var kept: String? = null
        try {
            lock.withLock {
                covered = CloudGuide.update(ctx, force) { f, msg -> bump(0.9f * f); _state.value = EpgState(true, msg) }
            }
            EpgRepo.clearCache()
            Prefs.epgLastUpdated = System.currentTimeMillis()
            val st = CloudGuide.status(ctx)
            report = "Cloud Guide ${st?.mode ?: ""} ${st?.version ?: ""} • ${secs(com.zapptv.core.Awake.now() - t0)}" +
                (if ((st?.bytes ?: 0) > 0) " • ${"%.1f".format(st!!.bytes / 1e6)} MB" else "") +
                (if (CloudGuide.lastSteps.isNotEmpty()) " (${CloudGuide.lastSteps})" else "")
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            // Cloud was chosen: the playlists that follow the box stay on it. The guide on the box is kept and the next
            // update tries the cloud again – never a switch to the slow guide update behind your back.
            kept = "TV Guide kept (Cloud Guide: ${e.message})"
            covered = Repo.db.playlists().all().filter { PlaylistGuide.followsBox(it.id) }.map { it.id }.toSet()
            Prefs.setSig(0, "cloudpids", covered.joinToString(","))
        }
        val all = Repo.db.playlists().all()
        val rest = all.filter { it.id !in covered }
        if (rest.isEmpty() || (only != 0L && only in covered) || EpgSources.resolve().isEmpty()) {
            _state.value = EpgState(false, kept ?: "TV Guide is up to date (Cloud)", "", System.currentTimeMillis())
            purgeInBackground()
            return Result.success(0)
        }
        // other playlists (another provider): their guide comes from your normal sources, the cloud playlists are left alone
        val cloudReport = report
        report = ""
        return importAllInner(ctx, force).also { if (cloudReport.isNotEmpty()) report = (cloudReport + "\n" + report).trim(); purgeInBackground() }
    }

    /** this playlist has a guide of its own, and every other one is on the Cloud Guide (which then has nothing to do here) */
    private suspend fun ownGuideAlone(ctx: Context, pid: Long): Boolean {
        if (!CloudGuide.enabled || !CloudGuide.hasRecent(ctx) || PlaylistGuide.followsBox(pid)) return false
        val c = CloudGuide.pids()
        return Repo.db.playlists().all().all { !PlaylistGuide.followsBox(it.id) || it.id in c }
    }

    /** only the playlists' own guides; the time of the Cloud Guide's last update is not touched */
    private suspend fun importOwn(ctx: Context, force: Boolean): Result<Int> {
        val before = Prefs.epgLastUpdated
        report = ""
        return try { importAllInner(ctx, force) } finally { if (before > 0L) Prefs.epgLastUpdated = before }
    }

    private suspend fun importAllInner(ctx: Context, force: Boolean): Result<Int> = importSources(ctx, force).also { r ->
        // when the playlists with a guide of their own got it (shown while you watch them)
        if (r.isSuccess) for (p in Repo.db.playlists().all()) if (!PlaylistGuide.followsBox(p.id)) PlaylistGuide.setUpdated(p.id)
    }

    private suspend fun importSources(ctx: Context, force: Boolean): Result<Int> = withContext(com.zapptv.core.Bg.io) {
        lock.withLock {
            val db = Repo.db
            val dir = File(ctx.filesDir, "epgcache").apply { mkdirs() }
            val errors = java.util.Collections.synchronizedList(ArrayList<String>())
            try {
                val srcs = EpgSources.resolve()
                if (srcs.isEmpty()) {
                    _state.value = EpgState(false, "No TV Guide sources", "Add a guide in Settings → TV Guide", System.currentTimeMillis())
                    return@withLock Result.failure(IllegalStateException("No sources"))
                }
                // 1. parallel conditional downloads (may already have been done by prefetch())
                val meta = loadMeta(dir)
                _state.value = EpgState(true, "Downloading ${srcs.size} guide source(s)…")
                val results = dlLock.withLock { downloadAll(srcs, dir, meta, errors) }
                metaFile(dir).writeText(meta.toString())
                // forget files of removed sources
                val keys = srcs.map { "${it.key}.xml" }.toSet()
                dir.listFiles()?.forEach { if (it.name.endsWith(".xml") && it.name !in keys) it.delete() }
                if (results.isEmpty()) throw IllegalStateException("All guide downloads failed. " + errors.joinToString("; "))

                bump(0.25f)
                tDl = dlMs
                fun dirty(key: String) = results.any { it.first.key == key && (it.third || meta.optJSONObject(key)?.optBoolean("pending") == true) }
                val anyChanged = results.any { dirty(it.first.key) }
                // the same sources with the same days / time shift as last time
                val setKey = srcs.joinToString(",") { it.key } + "|d" + Prefs.epgDays + "|o" + Prefs.epgOffsetMin
                val sameSet = Prefs.epgLastSources == setKey
                val offsetChanged = Prefs.epgLastSources.substringAfterLast("|o", "0") != Prefs.epgOffsetMin.toString()
                val now = System.currentTimeMillis()
                // once a day: guide channels no longer linked and history older than 3 days are removed (quick)
                val tidyDue = now - Prefs.epgLastFull > 86400_000L
                val listsRead = results.all { meta.optJSONObject(it.first.key)?.optInt("chv") == CH_READ }
                if (!force && !anyChanged && listsRead && sameSet && db.epg().hasProgrammes() && matchKey(results, meta) == Prefs.sig(0, "epgmatch")) {
                    // every guide file and every channel link is as before: nothing to do (a few seconds)
                    if (tidyDue) { purgeWanted = true; purgeInBackground(); Prefs.epgLastFull = now }
                    bump(0.9f)
                    EpgRepo.clearCache()
                    report = "Guide unchanged • download ${secs(tDl)}"
                    _state.value = EpgState(false, "TV Guide is up to date", errors.joinToString("\n"), System.currentTimeMillis())
                    return@withLock Result.success(0)
                }

                // 2. channels: read again only from guide files whose channel list really changed
                _state.value = EpgState(true, "Reading guide channels…")
                var t = System.currentTimeMillis()
                val haveChannels = db.epg().channelCount() > 0
                for ((s, f, _) in results) {
                    val ch = try { channelSectionHash(f) } catch (_: Exception) { "" }
                    val m = meta.optJSONObject(s.key)
                    // only a list that was really read counts (older versions could note a new list without reading it)
                    if (sameSet && haveChannels && ch.isNotEmpty() && m?.optString("ch") == ch && m.optInt("chv") == CH_READ && !force) continue
                    try {
                        readChannels(f, s)
                        // a really different channel list: remembered matches are checked again
                        if (m?.optString("ch") != ch) Prefs.setSig(0, "guidever", System.currentTimeMillis().toString())
                        m?.put("ch", ch); m?.put("chv", CH_READ)
                    } catch (e: Exception) { errors.add("${s.label}: ${e.message}") }
                }
                tChannels = System.currentTimeMillis() - t
                bump(0.3f)

                // 3. links between your channels and the guide: only worked out again when something they depend on changed
                // everything is read again only when asked, when the guide settings changed, or when there is no guide yet
                val full = force || !sameSet || !db.epg().hasProgrammes()
                _state.value = EpgState(true, "Linking channels…")
                t = System.currentTimeMillis()
                val key = matchKey(results, meta)
                val neededFile = File(dir, "needed.txt")
                var matched = false
                val oldNeeded: Set<String> = if (neededFile.exists()) neededFile.readLines().filter { it.isNotEmpty() }.toHashSet() else emptySet()
                val needed: Set<String> = if (!full && key == Prefs.sig(0, "epgmatch") && neededFile.exists()) oldNeeded
                else EpgMatcher.matchAll { f -> bump(0.30f + 0.05f * f) }.also { matched = true; neededFile.writeText(it.joinToString("\n")) }
                // guide channels linked for the first time: their files are read even if unchanged
                val added = needed.filter { it !in oldNeeded }
                tMatch = System.currentTimeMillis() - t
                bump(0.35f)

                // 4. programmes – only channels whose programmes changed are written (fingerprint per channel)
                val to = now + Prefs.epgDays.coerceIn(1, 7) * 86400_000L
                if (offsetChanged && Prefs.epgLastSources.isNotEmpty()) db.epg().clearProgrammes()   // all times moved: start clean
                val oldHash: Map<String, LongArray> = if (full) emptyMap() else loadHashes(dir)
                val newHash = java.util.concurrent.ConcurrentHashMap<String, LongArray>()
                // files that did not change keep their channels' fingerprints (nothing to read there)
                val toRead = if (full) results else results.filter { r -> dirty(r.first.key) || added.any { it.startsWith(r.first.key + "|") } }
                val readKeys = toRead.map { it.first.key + "|" }
                for ((c, h) in oldHash) if (readKeys.none { c.startsWith(it) }) newHash[c] = h
                // the index of stored programmes is valid as long as the stored programmes were not cleared
                val progIdx: Map<String, LongArray> = if (offsetChanged && Prefs.epgLastSources.isNotEmpty()) emptyMap() else loadProgIdx(dir)
                val newProgIdx = java.util.concurrent.ConcurrentHashMap<String, LongArray>()
                for ((c, a) in progIdx) if (readKeys.none { c.startsWith(it) }) newProgIdx[c] = a
                val allBytes = toRead.sumOf { it.second.length() }.coerceAtLeast(1L)
                val read = java.util.concurrent.atomic.AtomicLong(0)
                readBytes = 0L; progress = 0f
                val stats = Stats()
                // the same fast lane as the Cloud Guide: normal priority for the reading and saving (only while it runs),
                // big steps when Zapp is not on screen, many programmes per statement (BulkProgrammes)
                val ui = try { com.zapptv.sync.UiState.read(Repo.appCtx) != com.zapptv.sync.UiState.BG } catch (_: Throwable) { false }
                val writer = Writer(stats, progIdx, newProgIdx, batch = if (ui) 6000 else 20_000,
                    pause = if (ui) maxOf(com.zapptv.core.Bg.breather, 40L) else 0L)
                t = System.currentTimeMillis()
                fastWrites(true)
                com.zapptv.core.Bg.boostWrites = true
                try {
                    _state.value = EpgState(true, (if (full) "Loading programmes" else "Refreshing programmes") + " (${toRead.size} guide${if (toRead.size == 1) "" else "s"})…")
                    // every guide file is read at the same time; one writer saves for all of them
                    coroutineScope {
                        toRead.map { (s, f, _) ->
                            async(com.zapptv.core.Bg.guideLane) {
                                val cnt: (Int) -> Unit = { n -> val r = read.addAndGet(n.toLong()); progress = (r.toFloat() / allBytes).coerceAtMost(1f); bump(0.35f + 0.55f * progress) }
                                val sink = Sink(s.key + "|", needed, oldHash, newHash, progIdx, newProgIdx, now - 72 * 3600_000L, to, writer, stats)
                                try {
                                    try { readProgrammesFast(f, s, sink, cnt) } catch (e: Exception) {
                                        if (e is kotlinx.coroutines.CancellationException) throw e
                                        sink.reset(); readProgrammes(f, s, sink)
                                    }
                                } catch (e: Exception) {
                                    if (e is kotlinx.coroutines.CancellationException) throw e
                                    errors.add("${s.label}: ${e.message}")
                                }
                            }
                        }.awaitAll()
                    }
                    writer.commit()
                } finally { fastWrites(false); com.zapptv.core.Bg.boostWrites = false; com.zapptv.core.Bg.dbWritesLow() }
                tProgs = System.currentTimeMillis() - t
                progress = -1f
                bump(0.92f)

                // 5. tidy up (only on a full refresh): guide channels no longer linked, and history older than 3 days
                t = System.currentTimeMillis()
                if (full || tidyDue) {
                    _state.value = EpgState(true, "Tidying up the guide…")
                    val stale = db.epg().channelsWithProgrammes().filter { it !in needed && !it.startsWith(CloudGuide.PREFIX) }
                    for (part in stale.chunked(300)) {
                        db.withTransaction { for (c in part) { db.epg().deleteChannel(c); newProgIdx.remove(c) } }
                        kotlinx.coroutines.delay(com.zapptv.core.Bg.breather)
                    }
                    purgeWanted = true      // history older than 3 days: cleared after the update, in the background
                }
                bump(0.95f)
                // channels with no programmes in the primary guide use the next source (only needed when the links were worked out again)
                if (matched) {
                    _state.value = EpgState(true, "Applying primary / secondary guides…")
                    EpgMatcher.finalizeWithProgrammes()
                }
                tTidy = System.currentTimeMillis() - t
                bump(0.99f)
                // fingerprints of channels that are no longer linked are dropped
                saveHashes(dir, newHash.filterKeys { it in needed })
                // index entries of the last ~30 hours and the coming days are enough to compare the next update
                saveProgIdx(dir, newProgIdx.filterKeys { it in needed }, (now - 30 * 3600_000L) / 1000)
                Prefs.setSig(0, "epgmatch", key)
                if (full || tidyDue) Prefs.epgLastFull = now
                EpgRepo.clearCache()
                Prefs.epgLastUpdated = System.currentTimeMillis()
                Prefs.epgLastSources = setKey
                for (s in srcs) meta.optJSONObject(s.key)?.put("pending", false)
                metaFile(dir).writeText(meta.toString())
                val err = errors.joinToString("\n")
                val total = stats.rows.get()
                report = "Guide: download ${secs(tDl)} • channels ${secs(tChannels)} • links ${secs(tMatch)} • programmes ${secs(tProgs)} " +
                    "(${"%,d".format(stats.changed.get())} of ${"%,d".format(stats.channels.get())} channels changed, ${"%,d".format(stats.written.get())} programmes written) • tidy ${secs(tTidy)}"
                _state.value = EpgState(false, if (stats.changed.get() == 0) "TV Guide is up to date" else "Guide updated: ${"%,d".format(stats.changed.get())} channels refreshed", err, System.currentTimeMillis())
                // the guide table left from before the storage upgrade is cleared afterwards, in small steps (one time only)
                com.zapptv.data.AppDb.dropOldGuideTables()
                purgeInBackground()
                Result.success(total)
            } catch (e: Exception) {
                progress = -1f
                if (e is kotlinx.coroutines.CancellationException) {
                    // stopped on purpose (the guide source was changed): a new update starts right away
                    _state.value = EpgState(false, "Stopped – switching TV Guide source", "", System.currentTimeMillis())
                    throw e
                }
                _state.value = EpgState(false, "Guide update failed", e.message ?: "error", System.currentTimeMillis())
                Result.failure(e)
            }
        }
    }

    // ---- time report (shown when an update finishes)
    @Volatile var report = ""
    @Volatile private var dlMs = 0L
    private var tDl = 0L; private var tChannels = 0L; private var tMatch = 0L; private var tProgs = 0L; private var tTidy = 0L
    fun secs(ms: Long): String { val s = (ms + 500) / 1000; return if (s >= 60) "${s / 60} min ${s % 60} s" else "$s s" }

    internal fun loadProgIdxIn(dir: File) = loadProgIdx(dir)
    internal fun saveProgIdxIn(dir: File, m: Map<String, LongArray>, keepFromSec: Long) = saveProgIdx(dir, m, keepFromSec)
    internal suspend fun purgeHistory(t: Long, pause: Long = -1) = purgeChunked(t, pause)

    /** History older than 3 days goes, in 2-hour slices (each one quick, so the app can read in between). */
    // ------------------------------------------------------------------ old programmes, cleared after the update
    @Volatile var purgeWanted = false
    private var purgeJob: kotlinx.coroutines.Job? = null
    fun purgeOverdue() = System.currentTimeMillis() - (Prefs.sig(0, "purgedAt").toLongOrNull() ?: 0L) > 72 * 3600_000L
    fun purgeDone() = Prefs.setSig(0, "purgedAt", System.currentTimeMillis().toString())

    /**
     * Runs after the update has finished (the guide is already complete and shown): small slices, each one under the
     * guide lock, so a new update always gets its turn between two slices. Stopped half-way: the next one goes on.
     */
    private fun purgeInBackground() {
        if (!purgeWanted || purgeJob?.isActive == true) return
        purgeWanted = false
        purgeJob = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + com.zapptv.core.Bg.io).launch {
            try {
                kotlinx.coroutines.delay(15_000)
                val t = System.currentTimeMillis() - 72 * 3600_000L
                // a few hundred programmes per step: each step is over in a moment, so Zapp's own screens (which wait for
                // the database while a step runs) never notice it – opening a folder stays instant
                while (true) {
                    val n = lock.withLock { com.zapptv.core.Bg.lowPriority(); Repo.db.epg().deleteOlderThan(t, 800) }
                    if (n < 800) break
                    val ui = try { com.zapptv.sync.UiState.read(Repo.appCtx) != com.zapptv.sync.UiState.BG } catch (_: Throwable) { false }
                    kotlinx.coroutines.delay(if (ui) 350L else 20L)
                }
                purgeDone()
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                purgeWanted = true
            }
        }
    }

    private suspend fun purgeChunked(t: Long, pause: Long = -1) {
        var a = Repo.db.epg().minStart() ?: return
        // anything far older (or with a broken date) goes in one step; the last week in small slices
        if (a < t - 7 * 86400_000L) { Repo.db.epg().deleteStartBetween(Long.MIN_VALUE, t - 7 * 86400_000L); a = t - 7 * 86400_000L }
        while (a < t) {
            val b = minOf(t, a + 2 * 3600_000L)
            Repo.db.epg().deleteStartBetween(a, b)
            a = b
            kotlinx.coroutines.delay(if (pause >= 0) minOf(pause, com.zapptv.core.Bg.breather) else com.zapptv.core.Bg.breather)
        }
    }

    /** Everything the channel links depend on: playlists' channel lists, the guides' channel lists, countries, your manual links. */
    private suspend fun matchKey(results: List<Triple<EpgSources.Source, File, Boolean>>, meta: JSONObject): String {
        val db = Repo.db
        val sb = StringBuilder("v2|").append(Prefs.epgCountries).append('|')
        for (p in db.playlists().all()) {
            sb.append(p.id).append(':').append(Prefs.sig(p.id, "live")).append(Prefs.sig(p.id, "m3u")).append(':').append(p.liveCount).append(':')
            sb.append(db.user().overrides(p.id).joinToString(",") { it.streamId + "=" + it.epgId }.hashCode()).append(';')
            PlaylistGuide.get(p.id).let { if (it.isNotEmpty()) sb.append("own2:").append(it).append(';') }
        }
        for ((s, _, _) in results) sb.append(s.key).append('=').append(meta.optJSONObject(s.key)?.optString("ch").orEmpty()).append(',')
        return sb.toString().hashCode().toString() + "_" + sb.length
    }

    /**
     * Fingerprint of a guide file's channel list: only the <channel> entries, from the first one up to the first
     * programme. The file's header is left out – most providers put the time of the download there, which made
     * every download look like a new channel list (and every channel get matched again).
     */
    private fun channelSectionHash(f: File): String {
        val endPat = "<programme".toByteArray(); val startPat = "<channel".toByteArray()
        val crc = java.util.zip.CRC32()
        var total = 0L
        var started = false
        open(f).use { input ->
            val buf = ByteArray(1 shl 20)
            var keep = 0
            while (total < 256L * 1024 * 1024) {
                val n = input.read(buf, keep, buf.size - keep)
                val len = if (n < 0) keep else keep + n
                var from = 0
                if (!started) {
                    val c = indexOf(buf, 0, len, startPat)
                    val p = indexOf(buf, 0, len, endPat)
                    if (p >= 0 && (c < 0 || p < c)) break          // no channel list at all
                    if (c >= 0) { started = true; from = c }
                }
                if (started) {
                    val e = indexOf(buf, from, len, endPat)
                    if (e >= 0 || n < 0) { val end = if (e >= 0) e else len; crc.update(buf, from, end - from); total += end - from; break }
                }
                if (n < 0) break
                // keep a short tail in case a tag is cut between two reads
                val cut = maxOf(from, len - 16)
                if (started) { crc.update(buf, from, cut - from); total += cut - from }
                System.arraycopy(buf, cut, buf, 0, len - cut); keep = len - cut
            }
        }
        return java.lang.Long.toHexString(crc.value) + ":" + total
    }

    // ---- per-channel fingerprints: [hash, the guide's end date when it was saved]
    private fun hashFile(dir: File) = File(dir, "chanhash.bin")
    private fun loadHashes(dir: File): Map<String, LongArray> = try {
        java.io.DataInputStream(java.io.BufferedInputStream(FileInputStream(hashFile(dir)), 128 * 1024)).use { i ->
            val n = i.readInt(); val m = HashMap<String, LongArray>(n * 2)
            repeat(n) { m[i.readUTF()] = longArrayOf(i.readLong(), i.readLong()) }
            m
        }
    } catch (_: Exception) { emptyMap() }
    private fun saveHashes(dir: File, m: Map<String, LongArray>) {
        try {
            val f = hashFile(dir); val tmp = File(f.path + ".tmp")
            java.io.DataOutputStream(java.io.BufferedOutputStream(tmp.outputStream(), 128 * 1024)).use { o ->
                o.writeInt(m.size); for ((k, v) in m) { o.writeUTF(k); o.writeLong(v[0]); o.writeLong(v[1]) }
            }
            tmp.renameTo(f)
        } catch (_: Exception) {}
    }

    // ---- index of stored programmes: per channel, [start in seconds << 32 | fingerprint] for each programme.
    // Comparing a new guide against it replaces reading ~1.5 million programmes back from the database.
    private fun progFile(dir: File) = File(dir, "progidx.bin")
    private fun loadProgIdx(dir: File): HashMap<String, LongArray> = try {
        java.io.DataInputStream(java.io.BufferedInputStream(FileInputStream(progFile(dir)), 256 * 1024)).use { i ->
            if (i.readInt() != 1) return HashMap()
            val n = i.readInt(); val m = HashMap<String, LongArray>(n * 2)
            repeat(n) { val id = i.readUTF(); val k = i.readInt(); m[id] = LongArray(k) { i.readLong() } }
            m
        }
    } catch (_: Exception) { HashMap() }
    private fun saveProgIdx(dir: File, m: Map<String, LongArray>, keepFromSec: Long) {
        try {
            val f = progFile(dir); val tmp = File(f.path + ".tmp")
            java.io.DataOutputStream(java.io.BufferedOutputStream(tmp.outputStream(), 256 * 1024)).use { o ->
                o.writeInt(1); o.writeInt(m.size)
                for ((id, a) in m) {
                    val keep = a.filter { (it ushr 32) >= keepFromSec }
                    o.writeUTF(id); o.writeInt(keep.size); for (x in keep) o.writeLong(x)
                }
            }
            tmp.renameTo(f)
        } catch (_: Exception) {}
    }
    private fun progKey(r: EpgProgramme): Long {
        val h = ((r.stop / 1000).toInt() * 31 + r.title.hashCode()) * 31 + r.descr.hashCode()
        return ((r.start / 1000) shl 32) or (h.toLong() and 0xffffffffL)
    }

    internal class Stats {
        val channels = java.util.concurrent.atomic.AtomicInteger(); val changed = java.util.concurrent.atomic.AtomicInteger()
        val rows = java.util.concurrent.atomic.AtomicInteger(); val written = java.util.concurrent.atomic.AtomicInteger()
    }

    /**
     * One writer for all guide files. A channel whose listing changed is compared programme by programme with what
     * is stored: only new or changed programmes are written and only those that disappeared from the coming
     * schedule are removed. Programmes that simply ended (providers drop them from the file) cost nothing –
     * the stored history stays for catch-up. That is most of the "changes" of a normal update.
     */
    internal class Writer(val stats: Stats, val oldIdx: Map<String, LongArray>, val newIdx: MutableMap<String, LongArray>, val batch: Int = 0, val pause: Long = -1) {
        private val m = Mutex()
        private val pend = ArrayList<Triple<String, Long, List<EpgProgramme>>>()
        private var n = 0
        /** from = first programme time in the file; Long.MAX_VALUE = only add (a channel listed twice in a file) */
        suspend fun put(ch: String, from: Long, rows: List<EpgProgramme>) = m.withLock {
            pend.add(Triple(ch, from, rows)); n += rows.size + 1
            if (n >= (if (batch > 0) batch else com.zapptv.core.Bg.batchRows)) commitLocked()
        }
        suspend fun commit() = m.withLock { commitLocked() }
        private suspend fun commitLocked() {
            if (pend.isEmpty()) return
            val db = Repo.db
            db.withTransaction {
                if (com.zapptv.core.Bg.boostWrites) com.zapptv.core.Bg.normalPriority()
                // the new and changed programmes of all channels of this step are saved together at the end (many per statement)
                val allAdd = ArrayList<EpgProgramme>()
                for ((c, from, rows) in pend) {
                    if (from == Long.MAX_VALUE) {
                        // a channel listed twice in a file: only added; its index is rebuilt from the database next time
                        if (rows.isNotEmpty()) { allAdd.addAll(rows); stats.written.addAndGet(rows.size) }
                        newIdx.remove(c); continue
                    }
                    val fresh = HashMap<Long, EpgProgramme>(rows.size * 2)
                    for (r in rows) fresh[r.start] = r
                    val idx = oldIdx[c]
                    val add: List<EpgProgramme>
                    val gone: List<Long>
                    if (idx != null) {
                        // compared with the index: no database reads
                        val fromSec = from / 1000
                        val stored = HashMap<Long, Int>(idx.size * 2)
                        for (x in idx) { val st = x ushr 32; if (st >= fromSec) stored[st * 1000] = x.toInt() }
                        add = fresh.values.filter { r -> stored[r.start] != progKey(r).toInt() }
                        gone = stored.keys.filter { it !in fresh }
                    } else {
                        // no index yet for this channel (first time): compare with what is stored
                        val stored = db.epg().rowsFrom(c, from)
                        val byStart = HashMap<Long, EpgProgramme>(stored.size * 2)
                        for (r in stored) byStart[r.start] = r
                        add = fresh.values.filter { r -> val o = byStart[r.start]; o == null || o.stop != r.stop || o.title != r.title || o.descr != r.descr }
                        gone = stored.filter { it.start !in fresh }.map { it.start }
                    }
                    for (part in gone.chunked(400)) db.epg().deleteStarts(c, part)
                    allAdd.addAll(add)
                    stats.written.addAndGet(add.size + gone.size)
                    // new index: what is stored before the file's first programme (history) + the programmes just saved
                    val fromSec = from / 1000
                    val keep = idx?.filter { (it ushr 32) < fromSec } ?: emptyList()
                    newIdx[c] = (keep + fresh.values.map { progKey(it) }).toLongArray()
                }
                com.zapptv.data.BulkProgrammes.insert(allAdd)
            }
            pend.clear(); n = 0
            kotlinx.coroutines.delay(if (pause >= 0) minOf(pause, com.zapptv.core.Bg.breather) else com.zapptv.core.Bg.breather)
        }
    }

    private class Raw(val start: Long, val stop: Long, val bytes: ByteArray?, val gt: Int, val selfClosed: Boolean, val title: String, val desc: String)

    /**
     * Collects one channel's programmes as the file is read (guide files list each channel's programmes together).
     * When the channel ends, its fingerprint is compared with last time: unchanged = nothing written at all.
     */
    private class Sink(
        val prefix: String, val needed: Set<String>, val oldHash: Map<String, LongArray>, val newHash: MutableMap<String, LongArray>,
        val oldIdx: Map<String, LongArray>, val newIdx: MutableMap<String, LongArray>,
        val keepFrom: Long, val to: Long, val writer: Writer, val stats: Stats
    ) {
        private var cur: String? = null
        private val crc = java.util.zip.CRC32()
        private var len = 0L
        private var minStart = Long.MAX_VALUE
        private var maxStart = Long.MIN_VALUE
        private val rows = ArrayList<Raw>()
        private val done = HashSet<String>()

        fun reset() { cur = null; crc.reset(); len = 0; minStart = Long.MAX_VALUE; rows.clear(); done.clear() }

        suspend fun begin(ch: String) {
            if (ch == cur) return
            flush()
            cur = ch; crc.reset(); len = 0; minStart = Long.MAX_VALUE; maxStart = Long.MIN_VALUE; rows.clear()
        }

        fun addRaw(buf: ByteArray, s0: Int, e0: Int, gtAbs: Int, selfClosed: Boolean, start: Long, stop: Long) {
            crc.update(buf, s0, e0 - s0); len += (e0 - s0)
            if (start < minStart) minStart = start
            if (start > maxStart) maxStart = start
            if (start < to && stop > keepFrom) rows.add(Raw(start, stop, buf.copyOfRange(s0, e0), gtAbs - s0, selfClosed, "", ""))
        }

        fun addParsed(start: Long, stop: Long, title: String, desc: String) {
            val b = "$start|$stop|$title|$desc".toByteArray()
            crc.update(b); len += b.size
            if (start < minStart) minStart = start
            if (start > maxStart) maxStart = start
            if (start < to && stop > keepFrom) rows.add(Raw(start, stop, null, 0, true, title, desc))
        }

        suspend fun flush() {
            val ch = cur ?: return
            cur = null
            val h = (crc.value shl 24) xor len
            val again = !done.add(ch)
            if (!again) stats.channels.incrementAndGet()
            val old = oldHash[ch]
            // unchanged, and either still covering the days you load or the file has nothing beyond what is stored
            if (!again && old != null && old[0] == h && (old[1] >= to - 12 * 3600_000L || maxStart < old[1])) { rows.clear(); newHash[ch] = old; oldIdx[ch]?.let { newIdx[ch] = it }; return }
            val list = rows.map { r ->
                if (r.bytes == null) EpgProgramme(ch, r.start, r.stop, r.title, r.desc)
                else {
                    val body = if (r.selfClosed) "" else String(r.bytes, r.gt + 1, r.bytes.size - r.gt - 1, Charsets.UTF_8)
                    EpgProgramme(ch, r.start, r.stop, child(body, "title"), child(body, "desc").take(400))
                }
            }
            rows.clear()
            // the channel's programmes appear twice in the file (rare): the second part is only added
            writer.put(ch, if (again) Long.MAX_VALUE else minStart, list)
            newHash[ch] = if (again) longArrayOf(0, 0) else longArrayOf(h, to)
            if (!again) stats.changed.incrementAndGet()
            stats.rows.addAndGet(list.size)
        }
    }

    /** Fewer disk syncs while saving many programmes (checkpoint the write log rarely), normal again afterwards. */
    internal fun fastWritesIn(on: Boolean) = fastWrites(on)
    private fun fastWrites(on: Boolean) {
        try {
            Repo.db.runInTransaction {
                Repo.db.openHelper.writableDatabase.query("PRAGMA wal_autocheckpoint=" + if (on) 20000 else 1000).use { it.moveToFirst() }
                // a bigger page cache while saving a guide: index pages stay in memory instead of being re-read from flash
                Repo.db.openHelper.writableDatabase.query("PRAGMA cache_size=" + if (on) -24000 else -2000).use { it.moveToFirst() }
            }
            if (!on) Repo.db.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(PASSIVE)").use { it.moveToFirst() }
        } catch (_: Throwable) {}
    }

    /** mark of a guide whose channel list has really been read */
    private const val CH_READ = 3
    private val dlLock = Mutex()
    /** an update you start by hand asks for the guide again, even if it was fetched a few minutes ago (0 = automatic ones do not) */
    @Volatile var reuseFrom = 0L

    /**
     * Parallel conditional downloads. Triple(source, file, changedNow). Marks changed files as "pending" import.
     * "Changed" means the content really differs (fingerprint), not just that the server sent the file again.
     * A file fetched in the last minutes (e.g. while the playlists loaded) is not fetched twice.
     */
    private suspend fun downloadAll(srcs: List<EpgSources.Source>, dir: File, meta: JSONObject, errors: MutableList<String>): List<Triple<EpgSources.Source, File, Boolean>> {
        val done = java.util.concurrent.atomic.AtomicInteger(0)
        val fr = FloatArray(srcs.size)
        val t0 = System.currentTimeMillis(); var fetched = false
        fun rep() { bump(0.25f * fr.sum() / srcs.size.coerceAtLeast(1)) }
        return coroutineScope {
            srcs.mapIndexed { idx, s ->
                async(kotlinx.coroutines.Dispatchers.IO) {   // network: side by side on every box
                    com.zapptv.core.Bg.lowPriority()
                    val f = File(dir, "${s.key}.xml")
                    val m = synchronized(meta) { meta.optJSONObject(s.key) }
                    val now = System.currentTimeMillis()
                    if (m != null && f.exists() && f.length() > 0 && m.optString("url") == s.url && now - m.optLong("at") < 15 * 60_000L && m.optLong("at") >= reuseFrom) {
                        fr[idx] = 1f; rep()
                        return@async Triple(s, f, m.optBoolean("pending"))
                    }
                    try {
                        fetched = true
                        val expect = maxOf(256 * 1024L, f.length()).toFloat()
                        val r = Net.downloadIfChanged(s.url, f, m?.optString("etag").orEmpty(), m?.optString("lm").orEmpty()) { d, _ -> fr[idx] = minOf(1f, d / expect); rep() }
                        val oldSum = m?.optString("md5").orEmpty()
                        val changed = r.changed && (r.md5.isEmpty() || r.md5 != oldSum || m?.optString("url") != s.url)
                        val pending = changed || (m?.optBoolean("pending") == true)
                        synchronized(meta) {
                            meta.put(s.key, JSONObject().put("etag", r.etag).put("lm", r.lastModified).put("url", s.url).put("pending", pending)
                                .put("md5", if (r.changed) r.md5 else oldSum).put("at", now)
                                // which channel list of this guide was read last: kept, so a new list is noticed
                                .put("ch", m?.optString("ch").orEmpty()).put("chv", m?.optInt("chv") ?: 0))
                        }
                        fr[idx] = 1f; rep()
                        if (_state.value.running) _state.value = EpgState(true, "Downloaded ${done.incrementAndGet()}/${srcs.size} guide source(s)…")
                        Triple(s, f, changed)
                    } catch (e: Exception) {
                        errors.add("${s.label}: ${e.message}")
                        fr[idx] = 1f; rep()
                        if (f.exists() && f.length() > 0) Triple(s, f, false) else null
                    }
                }
            }.awaitAll().filterNotNull()
        }.also { synchronized(meta) { metaFile(dir).writeText(meta.toString()) }; if (fetched) dlMs = System.currentTimeMillis() - t0 }
    }

    /** Downloads the guide files in the background (e.g. while the playlist is loading) so the import is quicker. */
    suspend fun prefetch(ctx: Context) {
        if (com.zapptv.sync.SyncProc.isUpdater || !com.zapptv.sync.SyncClient.available(ctx)) prefetchLocal(ctx) else com.zapptv.sync.SyncClient.call(ctx, "prefetch")
    }

    suspend fun prefetchLocal(ctx: Context, only: Long = 0L) = withContext(com.zapptv.core.Bg.io) {
        try {
            if (only != 0L && CloudGuide.enabled && PlaylistGuide.followsBox(only)) return@withContext
            if (cloudCoversAll(ctx)) return@withContext
            val dir = File(ctx.filesDir, "epgcache").apply { mkdirs() }
            val srcs = EpgSources.resolve()
            if (srcs.isEmpty()) return@withContext
            val meta = loadMeta(dir)
            dlLock.withLock { downloadAll(srcs, dir, meta, java.util.Collections.synchronizedList(ArrayList())) }
        } catch (_: Exception) {}
    }

    /** Re-run only the matching step (after editing sources/overrides). */
    suspend fun rematch() {
        if (com.zapptv.sync.SyncProc.isUpdater || !com.zapptv.sync.SyncClient.available(Repo.appCtx)) rematchLocal()
        else { com.zapptv.sync.SyncClient.call(Repo.appCtx, "rematch"); EpgRepo.clearCache() }
    }
    suspend fun rematchLocal() = withContext(com.zapptv.core.Bg.io) {
        EpgMatcher.forgetRemembered(); EpgMatcher.rematchAll(); EpgRepo.clearCache()
        Prefs.setSig(0, "epgmatch", "")   // the next guide update works the links out again and loads newly linked channels
    }

    private suspend fun readChannels(f: File, src: EpgSources.Source) {
        val db = Repo.db
        val batch = ArrayList<EpgChannel>(1000)
        open(f).use { input ->
            val p = Xml.newPullParser()
            p.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            p.setInput(input, null)
            var ev = p.eventType
            var id = ""; val names = ArrayList<String>(3); var icon = ""
            var inChannel = false
            loop@ while (ev != XmlPullParser.END_DOCUMENT) {
                when (ev) {
                    XmlPullParser.START_TAG -> when (p.name) {
                        "channel" -> { inChannel = true; id = p.getAttributeValue(null, "id").orEmpty(); names.clear(); icon = "" }
                        "display-name" -> if (inChannel) { val t = p.nextText().trim(); if (t.isNotEmpty()) names.add(t) }
                        "icon" -> if (inChannel) icon = p.getAttributeValue(null, "src").orEmpty()
                        "programme" -> break@loop
                    }
                    XmlPullParser.END_TAG -> if (p.name == "channel" && inChannel) {
                        inChannel = false
                        if (id.isNotEmpty()) {
                            val fullId = src.key + "|" + id
                            val first = names.firstOrNull() ?: id
                            val parsed = Norm.parse(first)
                            val idCountry = Norm.splitCountry(id).first
                            val country = parsed.country.ifEmpty { idCountry.ifEmpty { src.country } }
                            val alt = names.drop(1).map { Norm.parse(it).key }.filter { it.isNotEmpty() && it != parsed.key }.distinct().joinToString("|")
                            batch.add(EpgChannel(fullId, first, parsed.key, alt, country, icon, src.priority))
                            if (batch.size >= 1000) { db.epg().insertChannels(batch); batch.clear() }
                        }
                    }
                }
                ev = p.next()
            }
        }
        if (batch.isNotEmpty()) db.epg().insertChannels(batch)
    }

    // ------------------------------------------------------------------ fast programme reader
    // Most guide files hold thousands of channels you do not have. Instead of a full XML parse of every
    // programme, the raw bytes are scanned: a programme of an unwanted channel is skipped in one jump,
    // only the wanted ones are decoded. Typically 5-10x faster than the XML parser on big files.
    private fun indexOf(b: ByteArray, from: Int, to: Int, pat: ByteArray): Int {
        val first = pat[0]; val last = to - pat.size
        var i = from
        while (i <= last) {
            if (b[i] == first) {
                var k = 1
                while (k < pat.size && b[i + k] == pat[k]) k++
                if (k == pat.size) return i
            }
            i++
        }
        return -1
    }

    private fun attr(tag: String, name: String): String {
        var i = tag.indexOf(" $name=")
        if (i < 0) i = tag.indexOf("\t$name=")
        if (i < 0) return ""
        i += name.length + 2
        if (i >= tag.length) return ""
        val q = tag[i]
        if (q != '"' && q != '\'') return ""
        val e = tag.indexOf(q, i + 1)
        return if (e < 0) "" else unescape(tag.substring(i + 1, e))
    }

    private fun unescape(t: String): String {
        if (t.indexOf('&') < 0) return t
        val sb = StringBuilder(t.length)
        var i = 0
        while (i < t.length) {
            val c = t[i]
            if (c == '&') {
                val e = t.indexOf(';', i)
                if (e > i && e - i < 10) {
                    val ent = t.substring(i + 1, e)
                    val r: String? = when {
                        ent == "amp" -> "&"; ent == "lt" -> "<"; ent == "gt" -> ">"; ent == "quot" -> "\""; ent == "apos" -> "'"
                        ent.startsWith("#x") -> ent.substring(2).toIntOrNull(16)?.let { String(Character.toChars(it)) }
                        ent.startsWith("#") -> ent.substring(1).toIntOrNull()?.let { String(Character.toChars(it)) }
                        else -> null
                    }
                    if (r != null) { sb.append(r); i = e + 1; continue }
                }
            }
            sb.append(c); i++
        }
        return sb.toString()
    }

    /** first <name ...>text</name> inside an element */
    private fun child(body: String, name: String): String {
        var i = body.indexOf("<$name")
        while (i >= 0) {
            val after = body.getOrNull(i + name.length + 1)
            if (after == '>' || after == ' ' || after == '\t' || after == '/') break
            i = body.indexOf("<$name", i + 1)
        }
        if (i < 0) return ""
        val gt = body.indexOf('>', i); if (gt < 0 || body[gt - 1] == '/') return ""
        val end = body.indexOf("</$name>", gt); if (end < 0) return ""
        var t = body.substring(gt + 1, end).trim()
        if (t.startsWith("<![CDATA[")) t = t.removePrefix("<![CDATA[").removeSuffix("]]>")
        return unescape(t).trim()
    }

    private suspend fun readProgrammesFast(f: File, src: EpgSources.Source, sink: Sink, counter: (Int) -> Unit) {
        val offset = Prefs.epgOffsetMin * 60_000L
        val prefix = src.key + "|"
        val needed = sink.needed
        val open = "<programme".toByteArray(); val close = "</programme>".toByteArray()
        val chPat = " channel=\"".toByteArray()
        // programmes come grouped by channel: the decision for the last channel is reused without decoding the tag
        var lastRaw = ByteArray(0); var lastCh = ""; var lastNeeded = false
        var buf = ByteArray(1 shl 20); var len = 0
        open(f, counter).use { input ->
            var eof = false
            var pos = 0
            while (true) {
                // keep the unread tail and fill the buffer
                if (!eof && len - pos < (1 shl 19)) {
                    if (pos > 0) { System.arraycopy(buf, pos, buf, 0, len - pos); len -= pos; pos = 0 }
                    if (len == buf.size) buf = buf.copyOf(buf.size * 2)
                    val n = input.read(buf, len, buf.size - len)
                    if (n < 0) eof = true else len += n
                    continue
                }
                val s0 = indexOf(buf, pos, len, open)
                if (s0 < 0) { if (eof) break; pos = maxOf(pos, len - open.size); continue }
                val gt = run { var i = s0 + open.size; while (i < len && buf[i] != '>'.code.toByte()) i++; if (i < len) i else -1 }
                if (gt < 0) { if (eof) break; pos = s0; if (len - pos >= buf.size / 2) buf = buf.copyOf(buf.size * 2); val n = input.read(buf, len, buf.size - len); if (n < 0) eof = true else len += n; continue }
                val ci = indexOf(buf, s0, gt, chPat)
                if (ci >= 0) {
                    val vs = ci + chPat.size
                    var ve = vs; while (ve < gt && buf[ve] != '"'.code.toByte()) ve++
                    val l = ve - vs
                    var same = l == lastRaw.size
                    if (same) { var k = 0; while (k < l) { if (buf[vs + k] != lastRaw[k]) { same = false; break }; k++ } }
                    if (!same) { lastRaw = buf.copyOfRange(vs, ve); lastCh = prefix + unescape(String(lastRaw, Charsets.UTF_8)); lastNeeded = lastCh in needed }
                } else {
                    lastRaw = ByteArray(0); lastCh = prefix + attr(String(buf, s0, gt - s0 + 1, Charsets.UTF_8), "channel"); lastNeeded = lastCh in needed
                }
                val selfClosed = buf[gt - 1] == '/'.code.toByte()
                val e0 = if (selfClosed) gt + 1 else indexOf(buf, gt + 1, len, close)
                if (e0 < 0) {
                    if (eof) break
                    // element continues past the buffer: read more and try again from its start
                    pos = s0
                    if (pos > 0) { System.arraycopy(buf, pos, buf, 0, len - pos); len -= pos; pos = 0 }
                    if (len == buf.size) buf = buf.copyOf(buf.size * 2)
                    val n = input.read(buf, len, buf.size - len)
                    if (n < 0) eof = true else len += n
                    continue
                }
                pos = if (selfClosed) e0 else e0 + close.size
                if (!lastNeeded) continue
                val tag = String(buf, s0, gt - s0 + 1, Charsets.UTF_8)
                val start = parseTime(attr(tag, "start")) + offset
                var stop = parseTime(attr(tag, "stop")) + offset
                if (start <= offset) continue
                if (stop <= start) stop = start + 30 * 60_000L
                sink.begin(lastCh)
                sink.addRaw(buf, s0, e0, gt, selfClosed, start, stop)
            }
        }
        sink.flush()
    }

    /** Slower fallback with the XML parser, for files the fast reader cannot handle. */
    private suspend fun readProgrammes(f: File, src: EpgSources.Source, sink: Sink) {
        val offset = Prefs.epgOffsetMin * 60_000L
        val prefix = src.key + "|"
        open(f).use { input ->
            val p = Xml.newPullParser()
            p.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            p.setInput(input, null)
            var ev = p.eventType
            var ch = ""; var start = 0L; var stop = 0L; var title = ""; var desc = ""; var keep = false
            while (ev != XmlPullParser.END_DOCUMENT) {
                if (ev == XmlPullParser.START_TAG) {
                    when (p.name) {
                        "programme" -> {
                            ch = prefix + p.getAttributeValue(null, "channel").orEmpty()
                            keep = ch in sink.needed
                            if (keep) {
                                start = parseTime(p.getAttributeValue(null, "start").orEmpty()) + offset
                                stop = parseTime(p.getAttributeValue(null, "stop").orEmpty()) + offset
                                if (stop <= start) stop = start + 30 * 60_000L
                                keep = start > offset
                            }
                            title = ""; desc = ""
                        }
                        "title" -> if (keep && title.isEmpty()) title = p.nextText().trim()
                        "desc" -> if (keep && desc.isEmpty()) desc = p.nextText().trim().take(400)
                    }
                } else if (ev == XmlPullParser.END_TAG && keep && p.name == "programme") {
                    sink.begin(ch)
                    sink.addParsed(start, stop, title, desc)
                    keep = false
                }
                ev = p.next()
            }
        }
        sink.flush()
    }

    /** XMLTV time "20261128200000 +0100" -> epoch millis (fast, allocation-light). */
    fun parseTime(s: String): Long {
        if (s.length < 12) return 0
        return try {
            val y = s.substring(0, 4).toInt(); val mo = s.substring(4, 6).toInt(); val d = s.substring(6, 8).toInt()
            val h = s.substring(8, 10).toInt(); val mi = s.substring(10, 12).toInt()
            val se = if (s.length >= 14 && s[12].isDigit()) s.substring(12, 14).toInt() else 0
            var epoch = daysFromCivil(y, mo, d) * 86400L + h * 3600L + mi * 60L + se
            val rest = s.substring(minOf(s.length, 14)).trim()
            if (rest.length >= 5 && (rest[0] == '+' || rest[0] == '-')) {
                val oh = rest.substring(1, 3).toInt(); val om = rest.substring(3, 5).toInt()
                val off = (oh * 3600L + om * 60L) * (if (rest[0] == '-') -1 else 1)
                epoch -= off
            }
            epoch * 1000L
        } catch (e: Exception) { 0 }
    }

    private fun daysFromCivil(y0: Int, m: Int, d: Int): Long {
        val y = if (m <= 2) y0 - 1 else y0
        val era = (if (y >= 0) y else y - 399) / 400
        val yoe = y - era * 400
        val mp = if (m > 2) m - 3 else m + 9
        val doy = (153 * mp + 2) / 5 + d - 1
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        return era * 146097L + doe - 719468L
    }
}

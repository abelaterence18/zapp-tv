package com.zapptv.epg

import android.content.Context
import androidx.room.withTransaction
import kotlinx.coroutines.async
import com.zapptv.core.Net
import com.zapptv.core.Prefs
import com.zapptv.data.EpgProgramme
import com.zapptv.data.PType
import com.zapptv.data.Repo
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Zapp Cloud Guide: the whole guide is prepared in the cloud a few times a day (paid + free guides, already linked to
 * the playlist's channels) and published encrypted. The box only downloads it – usually just the changes – and saves it.
 *
 *  - one key opens it (Settings → TV Guide → Zapp Cloud Guide, or it arrives with an "Export Everything" file)
 *  - every file is checked (size + SHA-256) and authenticated chunk by chunk before anything is saved
 *  - "changes" are only applied on top of exactly the version they were made from, otherwise the full file is used
 *  - if the cloud cannot be reached, the guide already saved stays and the next update tries again; a box set to the
 *    Cloud Guide never switches to the slow guide update by itself
 */
object CloudGuide {
    private const val FEED = com.zapptv.BuildConfig.GUIDE_FEED
    const val PREFIX = "z|"
    private const val STALE_MS = 36 * 3600_000L

    /** "zapp-abcde…" / "ZAPP ABCDE …" -> "ZAPPABCDE…" (O→0, I/L→1: what people mistype on a remote) */
    fun normKey(k: String): String = k.uppercase().filter { it in 'A'..'Z' || it in '0'..'9' }.replace('O', '0').replace('I', '1').replace('L', '1')
    fun validKey(k: String) = normKey(k).length in 20..40
    val enabled: Boolean get() = Prefs.epgMode == Prefs.GUIDE_CLOUD && validKey(Prefs.cloudKey)

    private fun sha256(b: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(b)
    private fun hex(b: ByteArray) = b.joinToString("") { String.format("%02x", it) }
    private fun material(code: String): Pair<ByteArray, String> {
        val c = normKey(code).toByteArray()
        return sha256("zapp-guide-key-v1|".toByteArray() + c) to hex(sha256("zapp-guide-feed-v1|".toByteArray() + c)).take(16)
    }

    // ------------------------------------------------------------------ status (a small file both processes read)
    data class Status(
        val ok: Boolean, val version: String, val at: Long, val coverage: Double, val channels: Int, val covered: Int,
        val error: String, val errorAt: Long, val mode: String, val bytes: Long
    )
    private fun dir(ctx: Context) = File(ctx.filesDir, "epgcloud").apply { mkdirs() }
    private fun stateFile(ctx: Context) = File(dir(ctx), "state.json")
    private fun loadState(ctx: Context): JSONObject = try { JSONObject(stateFile(ctx).readText()) } catch (_: Exception) { JSONObject() }
    private fun saveState(ctx: Context, o: JSONObject) {
        val f = stateFile(ctx); val tmp = File(f.path + ".tmp")
        tmp.writeText(o.toString()); tmp.renameTo(f)
    }

    fun status(ctx: Context): Status? {
        if (!stateFile(ctx).exists()) return null
        val o = loadState(ctx)
        if (o.optString("key") != hex(sha256(normKey(Prefs.cloudKey).toByteArray())).take(12)) return null
        return Status(o.optLong("at") > 0 && o.optLong("at") >= o.optLong("errAt"), o.optString("version"), o.optLong("at"),
            o.optDouble("coverage", 0.0), o.optInt("channels"), o.optInt("covered"), o.optString("err"), o.optLong("errAt"),
            o.optString("mode"), o.optLong("bytes"))
    }

    /** one line for Settings */
    fun statusLine(ctx: Context): String {
        if (!enabled) return "Off"
        val s = status(ctx) ?: return "Connecting at the next update"
        val fresh = s.at > 0 && System.currentTimeMillis() - s.at < STALE_MS
        val line = "Connected ✓ · guide made ${com.zapptv.ui.Fmt.whenAt(versionTime(s.version))} · ${fmtPct(s.coverage)} of channels"
        return when {
            s.at > 0 && s.errorAt <= s.at -> line
            s.at > 0 && fresh -> "$line · last check: ${s.error}"
            s.error.isNotEmpty() -> s.error + " · guide kept, tries again at the next update"
            else -> "Connecting at the next update"
        }
    }
    private fun fmtPct(d: Double) = if (d >= 99.95) "100%" else String.format("%.0f%%", d)
    private fun versionTime(v: String): Long = try {
        java.text.SimpleDateFormat("yyyyMMddHHmm", java.util.Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }.parse(v)?.time ?: 0L
    } catch (_: Exception) { 0L }

    /** the box has a cloud guide that is recent enough to keep when the cloud cannot be reached */
    fun hasRecent(ctx: Context): Boolean { val s = status(ctx) ?: return false; return s.at > 0 && System.currentTimeMillis() - s.at < STALE_MS }

    /** playlists this guide is made for (same server); the normal guide matching leaves them alone */
    fun pids(): Set<Long> = Prefs.sig(0, "cloudpids").split(',').mapNotNull { it.toLongOrNull() }.toSet()

    private fun hostHash(host: String) = hex(sha256(host.lowercase().toByteArray())).take(16)
    private fun hostOf(p: com.zapptv.data.Playlist): String = try {
        val c = Repo.creds(p)
        java.net.URI(if (p.type == PType.XTREAM) c.server else c.m3uUrl.ifEmpty { c.server }).host.orEmpty().lowercase()
    } catch (_: Exception) { "" }

    // ------------------------------------------------------------------ update
    class CloudError(msg: String) : Exception(msg)

    /** removes up to 20,000 programmes of the normal (non-cloud) guide; returns how many went */
    private suspend fun deleteNonCloudStep(db: com.zapptv.data.AppDb): Int {
        val a = db.epg().deleteNonCloudLow(20_000)
        return if (a > 0) a else db.epg().deleteNonCloudHigh(20_000)
    }

    /** while you use Zapp (menus, Live TV) the guide is saved in smaller steps with pauses, so channel lists and folders
     *  stay instant; with Zapp in the background it goes at full speed */
    private fun uiActive(): Boolean = try { com.zapptv.sync.UiState.read(Repo.appCtx) != com.zapptv.sync.UiState.BG } catch (_: Throwable) { false }
    private fun bigStep() = if (uiActive()) 6000 else 20_000
    private fun shortPause() = if (uiActive()) maxOf(com.zapptv.core.Bg.breather, 40L) else 0L

    /** how long each step of the last update took (Error Report), e.g. "download 4 s, save 38 s, links 3 s" */
    @Volatile var lastSteps = ""

    /**
     * Brings the cloud guide up to date. Returns the playlists it covers.
     * Throws CloudError with a short, readable reason when the cloud guide cannot be used.
     */
    suspend fun update(ctx: Context, force: Boolean, onProgress: (Float, String) -> Unit): Set<Long> {
        val code = Prefs.cloudKey
        val t0 = com.zapptv.core.Awake.now()
        val (aes, feed) = material(code)
        val st = loadState(ctx)
        val keyTag = hex(sha256(normKey(code).toByteArray())).take(12)
        if (st.optString("key") != keyTag) { st.keys().asSequence().toList().forEach { st.remove(it) }; st.put("key", keyTag) }
        try {
            onProgress(0.02f, "Checking the Zapp Cloud Guide…")
            val man = fetchManifest(feed)
            // which of your playlists this guide belongs to (the same server)
            val want = man.optString("host")
            // a playlist that was given a guide of its own is left to it
            val allPls = Repo.db.playlists().all()
            val pls = allPls.filter { PlaylistGuide.followsBox(it.id) }
            val sameServer = pls.filter { hostHash(hostOf(it)) == want }.map { it.id }.toSet()
            val wipeOld = pls.isNotEmpty() && pls.size == allPls.size
            var mine: Set<Long>
            lastSteps = ""
            val version = man.optString("version")
            var mode = "same"; var bytes = 0L
            // 1. the finished guide file: download, check, switch over. Anything wrong with it: the way below, at once
            var done: Set<Long>? = null
            val spec0 = man.optJSONObject("file")?.takeIf { it.optInt("fmt") == GuideFile.FORMAT }
            if (spec0 != null) {
                val target = "$feed-$version.db"
                val ids = pls.map { it.id }.toSet()
                if (!force && GuideFile.current(ctx) == target) {
                    done = linkAll(ctx, ids, sameServer)            // same version: only channels a playlist refresh added
                } else if (!force && st.optString("fileBad") == version) {
                    lastSteps = ""                                  // this one failed on this box before: not tried again
                } else if (!GuideFile.hasRoom(ctx, spec0.getLong("size") + spec0.getLong("plain"))) {
                    lastSteps = "no room for the guide file, "
                } else {
                    val name = spec0.getString("f")
                    val tmp = File(dir(ctx), "dl.zge")
                    onProgress(0.05f, "Downloading the guide…")
                    download(feed, name, spec0.getLong("size"), spec0.getString("sha256"), tmp) { f -> onProgress(0.05f + 0.6f * f, "Downloading the guide…") }
                    val tDl = com.zapptv.core.Awake.now()
                    try {
                        // on the lane that keeps normal priority, so it stays quick while you use Zapp
                        done = kotlinx.coroutines.withContext(com.zapptv.core.Bg.cloudLane) {
                            com.zapptv.core.Bg.normalPriority()
                            GZIPInputStream(Decrypt(tmp.inputStream(), aes, feed, name), 128 * 1024).use { z ->
                                GuideFile.prepare(ctx, target, z, spec0.getLong("plain"), mapFile(ctx)) { f -> onProgress(0.65f + 0.2f * f, "Opening the guide…") }
                            }
                            GuideFile.use(ctx, target)
                            val tUse = com.zapptv.core.Awake.now()
                            onProgress(0.87f, "Linking your channels…")
                            val linked = linkAll(ctx, ids, sameServer)
                            lastSteps = "download ${EpgImporter.secs(tDl - t0)}, open ${EpgImporter.secs(tUse - tDl)}, links ${EpgImporter.secs(com.zapptv.core.Awake.now() - tUse)}"
                            linked
                        }
                        mode = "file"; bytes = spec0.getLong("size")
                        File(dir(ctx), "progidx.bin").delete()
                        // (a playlist with a guide of its own keeps it in the database: it stays a quick refresh)
                        if (wipeOld) Prefs.epgLastSources = "cloud"
                        // what the database still holds from before is only history now: it goes in the background
                        EpgImporter.purgeWanted = true
                    } catch (e: Exception) {
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        done = null
                        st.put("fileBad", version); saveState(ctx, st)
                        lastSteps = "guide file not used (${(e.message ?: e.javaClass.simpleName).take(80)}), "
                    } finally { tmp.delete() }
                }
            }
            // 2. the guide in the app's database, saved programme by programme
            // (while a guide file was in use the database was not kept up to date: the full guide is needed then)
            val have = if (st.optBoolean("file")) "" else st.optString("version")
            val db = Repo.db
            val hasData = db.epg().hasProgrammes()
            val noFile = lastSteps
            val byFile = done
            if (byFile != null) mine = byFile
            else if (force || version != have || !hasData) {
                // the changes file made from exactly the version this box has (the cloud keeps them for the last 8 versions)
                var delta = man.optJSONObject("delta")?.takeIf { it.optString("base") == have }
                man.optJSONArray("deltas")?.let { arr -> for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { if (it.optString("base") == have) delta = it } }
                val useDelta = !force && hasData && delta != null && have.isNotEmpty()
                val spec = if (useDelta) delta!! else man.getJSONObject("full")
                mode = if (useDelta) "changes" else "full"
                val name = spec.getString("f")
                val tmp = File(dir(ctx), "dl.zge")
                onProgress(0.05f, if (useDelta) "Downloading the guide changes…" else "Downloading the guide…")
                download(feed, name, spec.getLong("size"), spec.getString("sha256"), tmp) { f -> onProgress(0.05f + 0.25f * f, if (useDelta) "Downloading the guide changes…" else "Downloading the guide…") }
                bytes = tmp.length()
                val tDl = com.zapptv.core.Awake.now()
                onProgress(0.3f, "Saving the guide…")
                try { mine = apply(ctx, tmp, aes, feed, name, useDelta, have, pls.map { it.id }.toSet(), sameServer, wipeOld) { f -> onProgress(0.3f + 0.65f * f, "Saving the guide…") } }
                finally { tmp.delete() }
                lastSteps = noFile + "download ${EpgImporter.secs(tDl - t0)}, " + lastSteps
                GuideFile.clear(ctx)     // the database has the newer guide now
            } else {
                // same version: only the links (a playlist refresh may have added channels)
                mine = linkAll(ctx, pls.map { it.id }.toSet(), sameServer)
            }
            if (mine.isEmpty()) throw CloudError("This key's guide does not fit your playlist")
            Prefs.setSig(0, "cloudpids", mine.joinToString(","))
            st.put("file", byFile != null)
            st.put("version", version); st.put("at", System.currentTimeMillis())
            st.put("coverage", man.optDouble("coverage", 0.0)); st.put("channels", man.optInt("channels")); st.put("covered", man.optInt("covered"))
            st.put("mode", mode); st.put("bytes", bytes); st.put("err", ""); st.put("errAt", 0)
            saveState(ctx, st)
            onProgress(1f, "TV Guide is up to date")
            return mine
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            val msg = when (e) {
                is CloudError -> e.message ?: "Cloud Guide error"
                is java.net.UnknownHostException, is java.net.SocketTimeoutException, is java.net.ConnectException -> "Cloud Guide not reachable (no internet?)"
                is javax.crypto.AEADBadTagException -> "Cloud Guide file could not be opened (key changed?)"
                else -> "Cloud Guide: " + (e.message ?: e.javaClass.simpleName).take(120)
            }
            st.put("err", msg); st.put("errAt", System.currentTimeMillis()); saveState(ctx, st)
            throw CloudError(msg)
        }
    }

    private fun fetchManifest(feed: String): JSONObject {
        // the minute in the address skips the download servers' 5-minute cache: the newest version is seen at once
        val url = "$FEED$feed/latest.json?t=${System.currentTimeMillis() / 60_000}"
        Net.client.newCall(okhttp3.Request.Builder().url(url).header("Cache-Control", "no-cache").build()).execute().use { r ->
            if (r.code == 404) throw CloudError("No Cloud Guide for this key – check the key")
            if (!r.isSuccessful) throw CloudError("Cloud Guide not reachable (HTTP ${r.code})")
            val o = JSONObject(r.body?.string() ?: throw CloudError("Cloud Guide: empty answer"))
            if (o.optInt("v") != 1) throw CloudError("Cloud Guide needs a newer Zapp version")
            return o
        }
    }

    private fun download(feed: String, name: String, size: Long, sha: String, dest: File, onFrac: (Float) -> Unit) {
        var lastErr: Exception? = null
        repeat(3) { attempt ->
            try {
                Net.client.newCall(okhttp3.Request.Builder().url("$FEED$feed/$name").build()).execute().use { r ->
                    if (!r.isSuccessful) throw CloudError("Cloud Guide download failed (HTTP ${r.code})")
                    val md = MessageDigest.getInstance("SHA-256")
                    var got = 0L
                    r.body!!.byteStream().use { input ->
                        dest.outputStream().buffered(128 * 1024).use { out ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = input.read(buf); if (n < 0) break
                                out.write(buf, 0, n); md.update(buf, 0, n); got += n
                                if (size > 0) onFrac((got.toFloat() / size).coerceAtMost(1f))
                            }
                        }
                    }
                    if (got != size || hex(md.digest()) != sha) throw CloudError("Cloud Guide download was incomplete")
                }
                return
            } catch (e: Exception) {
                lastErr = e
                dest.delete()
                if (attempt < 2) Thread.sleep(2000L * (attempt + 1))
            }
        }
        throw lastErr ?: CloudError("Cloud Guide download failed")
    }

    /** decrypts the chunked file on the fly ('ZGE1' + [u32 len][12 nonce][ciphertext+tag]…); a cut or altered file throws */
    private class Decrypt(private val input: InputStream, private val key: ByteArray, private val feed: String, private val name: String) : InputStream() {
        private val din = java.io.DataInputStream(java.io.BufferedInputStream(input, 256 * 1024))
        private var buf = ByteArray(0); private var pos = 0; private var idx = 0; private var done = false
        init {
            val m = ByteArray(4); din.readFully(m)
            if (String(m, Charsets.US_ASCII) != "ZGE1") throw CloudError("Cloud Guide file is not valid")
        }
        private fun next(): Boolean {
            if (done) return false
            val n = try { din.readInt() } catch (_: java.io.EOFException) { throw CloudError("Cloud Guide file was cut short") }
            if (n <= 16 || n > (4 shl 20)) throw CloudError("Cloud Guide file is not valid")
            val nonce = ByteArray(12); din.readFully(nonce)
            val ct = ByteArray(n); din.readFully(ct)
            var out: ByteArray? = null
            for (last in 0..1) {
                try {
                    val c = Cipher.getInstance("AES/GCM/NoPadding")
                    c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
                    c.updateAAD("$feed|$name|$idx|$last".toByteArray())
                    out = c.doFinal(ct); done = last == 1; break
                } catch (e: javax.crypto.AEADBadTagException) { if (last == 1) throw e }
            }
            idx++; buf = out!!; pos = 0
            return true
        }
        override fun read(): Int { while (pos >= buf.size) if (!next()) return -1; return buf[pos++].toInt() and 0xff }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            while (pos >= buf.size) if (!next()) return -1
            val n = minOf(len, buf.size - pos); System.arraycopy(buf, pos, b, off, n); pos += n; return n
        }
        override fun close() = din.close()
    }

    // ------------------------------------------------------------------ saving
    private fun mapFile(ctx: Context) = File(dir(ctx), "mapping.txt")

    private suspend fun apply(ctx: Context, f: File, aes: ByteArray, feed: String, name: String, delta: Boolean, base: String,
                              pids: Set<Long>, sameServer: Set<Long>, wipeOld: Boolean, onFrac: (Float) -> Unit): Set<Long> {
        EpgImporter.fastWritesIn(true)
        com.zapptv.core.Bg.boostWrites = true
        com.zapptv.core.Bg.normalPriority()
        try { return kotlinx.coroutines.withContext(com.zapptv.core.Bg.cloudLane) { applyInner(ctx, f, aes, feed, name, delta, base, pids, sameServer, wipeOld, onFrac) } }
        finally { EpgImporter.fastWritesIn(false); com.zapptv.core.Bg.boostWrites = false; com.zapptv.core.Bg.lowPriority(); com.zapptv.core.Bg.dbWritesLow() }
    }

    /** the guide's channels link to your playlists. Cloud was chosen for these playlists, so they stay on the Cloud Guide
     *  whatever share of their channels it has (no silent switch to the slow guide update, ever) */
    private suspend fun linkAll(ctx: Context, pids: Set<Long>, sameServer: Set<Long>): Set<Long> {
        for (pid in pids) applyMapping(ctx, pid)
        return pids
    }

    private suspend fun applyInner(ctx: Context, f: File, aes: ByteArray, feed: String, name: String, delta: Boolean, base: String,
                              pids: Set<Long>, sameServer: Set<Long>, wipeOld: Boolean, onFrac: (Float) -> Unit): Set<Long> {
        val db = Repo.db
        val tStart = com.zapptv.core.Awake.now()
        // first full guide on this box: the old guide is removed BEFORE saving (writing into a smaller table is much faster)
        var tOld = 0L
        if (!delta && wipeOld) {
            val t = com.zapptv.core.Awake.now()
            var gone = 0
            while (true) {
                val n = deleteNonCloudStep(db)
                gone += n
                if (n < 20_000) break
                kotlinx.coroutines.delay(minOf(com.zapptv.core.Bg.breather, 30L))
            }
            if (gone > 0) File(ctx.filesDir, "epgcache").listFiles()?.forEach { if (it.name == "progidx.bin" || it.name == "chanhash.bin") it.delete() }
            tOld = com.zapptv.core.Awake.now() - t
        }
        val now = System.currentTimeMillis()
        // everything in the file is saved (the cloud keeps it to a few days): "changes" files build on exactly that
        val to = Long.MAX_VALUE
        val total = f.length().coerceAtLeast(1L)
        var readBytes = 0L
        val counting = object : java.io.FilterInputStream(f.inputStream()) {
            override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) readBytes += it }
        }
        val dirF = dir(ctx)
        val oldIdx: Map<String, LongArray> = if (delta) emptyMap() else EpgImporter.loadProgIdxIn(dirF)
        val newIdx = java.util.concurrent.ConcurrentHashMap<String, LongArray>()
        val keys = HashSet<String>()
        val mapTmp = File(mapFile(ctx).path + ".tmp")
        val stats = EpgImporter.Stats()
        // big steps with very short pauses: the guide is saved in about a minute instead of several
        val writer = EpgImporter.Writer(stats, oldIdx, newIdx, batch = bigStep(), pause = shortPause())
        val reader = BufferedReader(InputStreamReader(GZIPInputStream(Decrypt(counting, aes, feed, name), 64 * 1024), Charsets.UTF_8), 256 * 1024)
        var tDb = 0L; var nRows = 0
        kotlinx.coroutines.coroutineScope { reader.use { r ->
            val head = (r.readLine() ?: throw CloudError("Cloud Guide file is empty")).split('\t')
            if (delta) { if (head.getOrNull(0) != "ZAPPDELTA" || head.getOrNull(3) != base) throw CloudError("Cloud Guide changes do not fit – full guide next time") }
            else if (head.getOrNull(0) != "ZAPPGUIDE") throw CloudError("Cloud Guide file is not valid")
            // delta: changes are written straight away, in batches
            val ups = ArrayList<EpgProgramme>(4096); val dels = HashMap<String, MutableList<Long>>()
            var cur: String? = null; var rows = ArrayList<EpgProgramme>(256); var curMin = Long.MAX_VALUE
            suspend fun flushChannel() {
                val c = cur ?: return
                writer.put(c, if (curMin == Long.MAX_VALUE) now else curMin, rows)
                rows = ArrayList(256); curMin = Long.MAX_VALUE; cur = null
            }
            var pendingDels = 0
            val step = bigStep()
            // the file is read while the previous step is being saved (one step in flight, saved strictly in order)
            var inflight: kotlinx.coroutines.Deferred<Unit>? = null
            suspend fun awaitSaved() { inflight?.await(); inflight = null }
            suspend fun flushDelta(force: Boolean) {
                // (a counter, not a sum over every channel's list on every line: that alone made a day's changes take minutes)
                if (!force && ups.size + pendingDels < step) return
                awaitSaved()
                if (ups.isEmpty() && dels.isEmpty()) return
                val u = ArrayList(ups); val d = HashMap(dels)
                ups.clear(); dels.clear(); pendingDels = 0
                nRows += u.size + d.values.sumOf { it.size }
                inflight = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                    val t0 = com.zapptv.core.Awake.now()
                    db.withTransaction {
                        com.zapptv.core.Bg.normalPriority()
                        for ((c, l) in d) for (part in l.chunked(400)) db.epg().deleteStarts(c, part)
                        if (u.isNotEmpty()) com.zapptv.data.BulkProgrammes.insert(u)
                    }
                    tDb += com.zapptv.core.Awake.now() - t0
                    kotlinx.coroutines.delay(shortPause())
                }
            }
            mapTmp.bufferedWriter().use { mw ->
                var n = 0
                while (true) {
                    val line = r.readLine() ?: break
                    if (++n % 5000 == 0) { onFrac((readBytes.toFloat() / total).coerceAtMost(0.98f)); kotlinx.coroutines.yield(); com.zapptv.core.Bg.normalPriority() }
                    val t = line.split('\t')
                    when (t[0]) {
                        "M" -> if (t.size >= 4) mw.write(line.substring(2) + "\n")
                        "C" -> if (t.size >= 2) keys.add(PREFIX + t[1])
                        "P" -> if (t.size >= 5) {
                            val ch = PREFIX + t[1]
                            val a = (t[2].toLongOrNull() ?: continue) * 1000; val b = (t[3].toLongOrNull() ?: continue) * 1000
                            if (a >= to || b <= now - 72 * 3600_000L) continue
                            val p = EpgProgramme(ch, a, b, t[4], t.getOrNull(5).orEmpty())
                            if (delta) { ups.add(p); flushDelta(false) }
                            else {
                                if (ch != cur) { flushChannel(); cur = ch }
                                rows.add(p); if (a < curMin) curMin = a
                            }
                        }
                        "D" -> if (delta && t.size >= 3) { t[2].toLongOrNull()?.let { dels.getOrPut(PREFIX + t[1]) { ArrayList() }.add(it * 1000); pendingDels++ }; flushDelta(false) }
                        "X" -> if (delta && t.size >= 2) { flushDelta(true); awaitSaved(); db.epg().deleteChannel(PREFIX + t[1]) }
                    }
                }
            }
            if (delta) { flushDelta(true); awaitSaved() } else { flushChannel(); writer.commit() }
        } }
        mapTmp.renameTo(mapFile(ctx))
        val tSave = com.zapptv.core.Awake.now()
        onFrac(0.98f)
        // the channel links
        val covered = linkAll(ctx, pids, sameServer)
        val tLink = com.zapptv.core.Awake.now()
        // guide channels no longer in the cloud guide go (a full file lists all of them)
        if (!delta && !wipeOld && covered.size == db.playlists().all().size) {
            // the cloud guide turned out to cover everything: the old guide still stored is removed now (one time only)
            var gone = 0
            while (true) {
                val n = deleteNonCloudStep(db); gone += n
                if (n < 20_000) break
                kotlinx.coroutines.delay(shortPause())
            }
            if (gone > 0) File(ctx.filesDir, "epgcache").listFiles()?.forEach { if (it.name == "progidx.bin" || it.name == "chanhash.bin") it.delete() }
        }
        if (!delta) {
            val stale = db.epg().channelsWithProgrammes().filter { it.startsWith(PREFIX) && it !in keys }
            for (part in stale.chunked(300)) {
                db.withTransaction { for (c in part) db.epg().deleteChannel(c) }
                kotlinx.coroutines.delay(com.zapptv.core.Bg.breather)
            }
            EpgImporter.saveProgIdxIn(dirF, newIdx.filterKeys { it in keys }, (now - 30 * 3600_000L) / 1000)
        } else {
            // the comparison data is only kept for full files: changed channels compare with the database next time
            File(dirF, "progidx.bin").delete()
        }
        // programmes older than 3 days are cleared after the update, in the background (a day of them is ~450,000 rows:
        // minutes on a slow box that you no longer wait for – and days of them on a box that was off for a while)
        EpgImporter.purgeWanted = true
        Prefs.epgLastSources = "cloud"
        val end = com.zapptv.core.Awake.now()
        lastSteps = (if (tOld > 500) "old guide removed ${EpgImporter.secs(tOld)}, " else "") +
            "save ${EpgImporter.secs(tSave - tStart - tOld)}" +
            (if (delta && nRows > 0) " (${"%,d".format(nRows)} changes, writing ${EpgImporter.secs(tDb)})" else "") + ", links ${EpgImporter.secs(tLink - tSave)}, tidy ${EpgImporter.secs(end - tLink)}"
        return covered
    }

    /** links your channels to the cloud guide (by channel number, checked against the name; by name if the numbers differ) */
    suspend fun applyMapping(ctx: Context, pid: Long): Pair<Int, Int> {
        val f = mapFile(ctx)
        if (!f.exists()) return 0 to 0
        val bySid = HashMap<String, Pair<String, String>>()
        val byName = HashMap<String, String?>()
        f.forEachLine { line ->
            val t = line.split('\t')
            if (t.size >= 3) {
                bySid[t[0]] = t[1] to t[2]
                val k = com.zapptv.core.Norm.searchKey(t[2])
                byName[k] = if (byName.containsKey(k) && byName[k] != t[1]) null else t[1]
            }
        }
        val db = Repo.db
        var offset = 0
        var linked = 0
        val changes = ArrayList<Pair<String, String>>()
        while (true) {
            val rows = db.live().lite(pid, 4000, offset)
            if (rows.isEmpty()) break
            for (r in rows) {
                val m = bySid[r.streamId]
                val key = when {
                    m != null && com.zapptv.core.Norm.searchKey(m.second) == com.zapptv.core.Norm.searchKey(r.name) -> m.first
                    else -> byName[com.zapptv.core.Norm.searchKey(r.name)]
                }
                val want = if (key != null) PREFIX + key else ""
                if (key != null) linked++
                if (want != r.epgId) changes.add(r.streamId to want)
            }
            offset += rows.size
        }
        for (part in changes.chunked(4000)) {
            db.withTransaction { for ((s, e) in part) db.live().setEpg(pid, s, e) }
            kotlinx.coroutines.delay(minOf(com.zapptv.core.Bg.breather, 30L))
        }
        return linked to offset
    }
}

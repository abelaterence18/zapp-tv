package com.zapptv.data

import android.content.Context
import android.util.JsonReader
import android.util.JsonToken
import androidx.room.withTransaction
import com.zapptv.core.CryptoBox
import com.zapptv.core.Net
import com.zapptv.core.Norm
import com.zapptv.core.Prefs
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import com.zapptv.epg.EpgMatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStreamReader
import java.security.MessageDigest

data class ImportState(
    val running: Boolean = false,
    val playlistId: Long = 0,
    val stage: String = "",
    val error: String = "",
    val finishedAt: Long = 0
)

/**
 * Downloads and indexes playlists. Huge lists (100k+ entries per type) are streamed:
 * the response goes to disk first, then is parsed token-by-token and inserted in batches
 * inside a single transaction, so memory stays flat and the old data stays visible
 * until the new data is committed.
 */
object Importer {
    private val _state = MutableStateFlow(ImportState())
    val state: StateFlow<ImportState> = _state
    private val lock = Mutex()
    private const val BATCH = 1500
    /** false when the channel list was identical to last time (TV Guide links are still valid) */
    @Volatile private var liveChanged = true

    /** when the running update started (0 = idle) – the refresh window counts from here */
    @Volatile var runningSince = 0L

    private val active = java.util.concurrent.atomic.AtomicInteger(0)
    private fun stage(pid: Long, s: String) { _state.value = ImportState(true, pid, s) }

    // ---- progress per playlist (0..1), read by the update plan for the one overall percentage
    private val prog = java.util.concurrent.ConcurrentHashMap<Long, Float>()
    fun progressOf(pid: Long): Float = prog[pid] ?: 0f
    fun resetProgress(pids: List<Long>) { prog.clear(); for (id in pids) prog[id] = 0f }
    private fun setProg(pid: Long, f: Float) { val v = f.coerceIn(0f, 1f); if (v > (prog[pid] ?: 0f)) prog[pid] = v }

    /** one playlist at a time per playlist; different playlists run together */
    private val locks = java.util.concurrent.ConcurrentHashMap<Long, Mutex>()
    /** the database is written by one list at a time (downloads still run side by side) */
    private val writeLock = Mutex()

    /** App: runs in the background updater process. Updater: does the work. */
    suspend fun refresh(ctx: Context, playlistId: Long): Result<Unit> =
        com.zapptv.sync.Updates.run(ctx, playlistId, guide = false).let { if (it.isEmpty()) Result.success(Unit) else Result.failure(IOException(it)) }

    /** progress reported by the updater process, shown by the app's screens */
    fun mirror(s: ImportState, since: Long) { if (_state.value != s) _state.value = s; runningSince = since }

    suspend fun refreshLocal(ctx: Context, playlistId: Long): Result<Unit> = withContext(com.zapptv.core.Bg.io) {
        Prefs.resumePlaylist = true
        if (active.getAndIncrement() == 0) runningSince = System.currentTimeMillis()
        try {
            val r = refreshInner(ctx, playlistId)
            if (active.get() == 1) Prefs.resumePlaylist = false   // not reached when the updater is stopped mid-way: the next start continues
            r
        } finally {
            setProg(playlistId, 1f)
            if (active.decrementAndGet() == 0) runningSince = 0L
        }
    }

    private suspend fun refreshInner(ctx: Context, playlistId: Long): Result<Unit> = withContext(com.zapptv.core.Bg.io) {
        locks.getOrPut(playlistId) { Mutex() }.withLock {
            val db = Repo.db
            val p = db.playlists().get(playlistId) ?: return@withLock Result.failure(IOException("Playlist not found"))
            val dir = File(ctx.cacheDir, "import/${p.id}")
            try {
                stage(p.id, "Connecting…")
                val (updated, liveChanged) = if (p.type == PType.XTREAM) importXtream(ctx, p, dir) else importM3u(ctx, p, dir)
                if (liveChanged) {
                    stage(p.id, "Matching TV Guide…")
                    try { writeLock.withLock { EpgMatcher.matchPlaylist(p.id) } } catch (_: Exception) {}
                }
                db.playlists().upsert(updated.copy(lastUpdated = System.currentTimeMillis(), lastError = ""))
                _state.value = ImportState(active.get() > 1, p.id, "Done", "", System.currentTimeMillis())
                Result.success(Unit)
            } catch (e: Exception) {
                val msg = e.message ?: e.javaClass.simpleName
                db.playlists().upsert(p.copy(lastError = msg))
                _state.value = ImportState(active.get() > 1, p.id, "Failed", msg, System.currentTimeMillis())
                Result.failure(e)
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    suspend fun refreshAll(ctx: Context) { com.zapptv.sync.Updates.run(ctx, com.zapptv.sync.UpdatePlan.ALL, guide = false) }

    // ------------------------------------------------------------------ account
    data class Account(val status: String, val expiry: Long, val maxConn: Int)

    fun account(p: Playlist): Account? {
        if (!Repo.hasXtreamApi(p)) return null
        val txt = Net.getString(Repo.api(p))
        val o = JSONObject(txt)
        val ui = o.optJSONObject("user_info") ?: return null
        if (ui.optString("auth") == "0") throw IOException("Login failed – check username and password")
        val exp = ui.optString("exp_date").toLongOrNull()?.let { it * 1000 } ?: 0L
        o.optJSONObject("server_info")?.optString("timezone")?.takeIf { it.isNotEmpty() }?.let { Prefs.setServerTz(p.id, it) }
        return Account(ui.optString("status"), exp, ui.optString("max_connections").toIntOrNull() ?: 0)
    }

    // ------------------------------------------------------------------ xtream
    /** How one kind of list (live / movies / series) is stored. */
    private class Store<T>(
        val key: String,
        val idOf: (T) -> String,
        val catOf: (T) -> String,
        /** fingerprint of a row, without the playlist id and without our own TV Guide link */
        val hashOf: (T) -> Int,
        val insert: suspend (List<T>) -> Unit,
        val clear: suspend (Long) -> Unit,
        val promote: suspend (Long, Long) -> Unit,
        val count: suspend (Long) -> Int,
        val delete: suspend (Long, List<String>) -> Unit,
    )

    private val liveStore get() = Store<LiveChannel>("live", { it.streamId }, { it.categoryId }, { it.copy(playlistId = 0, epgId = "").hashCode() },
        { Repo.db.live().insertAll(it) }, { Repo.db.live().clear(it) }, { a, b -> Repo.db.live().promote(a, b) }, { Repo.db.live().count(it) }, { p, ids -> Repo.db.live().deleteIds(p, ids) })
    private val movieStore get() = Store<Movie>("vod", { it.streamId }, { it.categoryId }, { it.copy(playlistId = 0).hashCode() },
        { Repo.db.movies().insertAll(it) }, { Repo.db.movies().clear(it) }, { a, b -> Repo.db.movies().promote(a, b) }, { Repo.db.movies().count(it) }, { p, ids -> Repo.db.movies().deleteIds(p, ids) })
    private val seriesStore get() = Store<Series>("series", { it.seriesId }, { it.categoryId }, { it.copy(playlistId = 0).hashCode() },
        { Repo.db.series().insertAll(it) }, { Repo.db.series().clear(it) }, { a, b -> Repo.db.series().promote(a, b) }, { Repo.db.series().count(it) }, { p, ids -> Repo.db.series().deleteIds(p, ids) })

    /** Row fingerprints of the last update, so the next one saves only what changed. */
    private object RowHashes {
        private fun file(ctx: Context, pid: Long, key: String) = File(File(ctx.filesDir, "rowhash").apply { mkdirs() }, "${pid}_$key.bin")
        fun load(ctx: Context, pid: Long, key: String): HashMap<String, Int>? = try {
            java.io.DataInputStream(java.io.BufferedInputStream(FileInputStream(file(ctx, pid, key)), 256 * 1024)).use { i ->
                val n = i.readInt(); val m = HashMap<String, Int>(n * 2)
                repeat(n) { m[i.readUTF()] = i.readInt() }
                m
            }
        } catch (_: Exception) { null }
        fun save(ctx: Context, pid: Long, key: String, m: Map<String, Int>) {
            try {
                val f = file(ctx, pid, key); val tmp = File(f.path + ".tmp")
                java.io.DataOutputStream(java.io.BufferedOutputStream(tmp.outputStream(), 256 * 1024)).use { o ->
                    o.writeInt(m.size); for ((k, v) in m) { o.writeUTF(k); o.writeInt(v) }
                }
                tmp.renameTo(f)
            } catch (_: Exception) {}
        }
        fun drop(ctx: Context, pid: Long) { File(ctx.filesDir, "rowhash").listFiles()?.forEach { if (it.name.startsWith("${pid}_")) it.delete() } }
    }

    fun forget(ctx: Context, pid: Long) = RowHashes.drop(ctx, pid)

    private class Saved(val count: Int, val changed: Boolean, val kept: Boolean = false)

    /**
     * A server that has a bad moment can answer with an error or an empty / cut-off list instead of the real one.
     * Saving that would wipe your movies (or channels, series) until the next update. So a list that suddenly lost more
     * than half of its items is not saved: the old one stays. Only when the server sends the same smaller list again
     * on the next update (twice more for an empty list) is it really smaller, and then it is saved.
     */
    private fun shrinkOk(pid: Long, key: String, now: Int, before: Int): Boolean {
        val name = "shrink_$key"
        if (before < 50 || (now > 0 && now >= before / 2)) { Prefs.setSig(pid, name, ""); return true }
        val prev = Prefs.sig(pid, name).split(':')
        val pc = prev.getOrNull(0)?.toIntOrNull(); val pt = prev.getOrNull(1)?.toIntOrNull() ?: 0
        val times = if (pc != null && kotlin.math.abs(now - pc) <= maxOf(20, now / 50)) pt + 1 else 1
        if (times >= (if (now == 0) 3 else 2)) { Prefs.setSig(pid, name, ""); return true }
        Prefs.setSig(pid, name, "$now:$times")
        android.util.Log.w("Importer", "list $key of playlist $pid: $now items instead of $before – old list kept")
        return false
    }

    /**
     * Saves one list. Three ways, fastest first:
     *  - update: only new, changed and removed rows are written (a normal daily update touches a few hundred rows),
     *  - first load: rows go straight in,
     *  - rebuild: the new list is saved beside the old one (which stays on screen), then swapped in one go.
     * Every step is short, so the app can always read its lists in between.
     */
    private suspend fun <T> save(
        ctx: Context, p: Playlist, st: Store<T>, file: File, catKind: Int, cats: List<Pair<String, String>>,
        onFrac: (Float) -> Unit, parse: (Map<String, String>, Int, Long) -> T?
    ): Saved {
        val db = Repo.db
        val old = RowHashes.load(ctx, p.id, st.key)
        val have = st.count(p.id)
        val update = old != null && have > 0 && old.size == have
        val direct = have == 0
        val target = if (update || direct) p.id else -p.id
        if (!update && !direct) st.clear(-p.id)
        val counts = HashMap<String, Int>()
        val fresh = HashMap<String, Int>(maxOf(1024, (old?.size ?: 0) * 2))
        val batch = ArrayList<T>(BATCH)
        var idx = 0; var written = 0
        val total = file.length().coerceAtLeast(1L)
        readArray(file, { read -> onFrac(read.toFloat() / total) }) { o ->
            val row = parse(o, idx, target) ?: return@readArray
            idx++
            val id = st.idOf(row)
            val c = st.catOf(row); counts[c] = (counts[c] ?: 0) + 1
            val h = st.hashOf(row)
            fresh[id] = h
            if (update && old!![id] == h) return@readArray
            batch.add(row); written++
            if (batch.size >= BATCH) { st.insert(batch); batch.clear(); kotlinx.coroutines.delay(com.zapptv.core.Bg.breather) }
        }
        if (batch.isNotEmpty()) st.insert(batch)
        // the server sent far fewer items than you have (an error or a cut-off list): your list stays as it is
        if (have > 0 && !shrinkOk(p.id, st.key, idx, have)) {
            if (!update && !direct) st.clear(-p.id)
            return Saved(st.count(p.id), false, kept = true)
        }
        var removed = 0
        when {
            update -> {
                val gone = old!!.keys.filter { it !in fresh }
                removed = gone.size
                for (part in gone.chunked(500)) { st.delete(p.id, part); kotlinx.coroutines.delay(com.zapptv.core.Bg.breather) }
                db.withTransaction { writeCats(p.id, catKind, cats, counts) }
            }
            direct -> db.withTransaction { writeCats(p.id, catKind, cats, counts) }
            else -> db.withTransaction { st.clear(p.id); st.promote(p.id, -p.id); writeCats(p.id, catKind, cats, counts) }
        }
        RowHashes.save(ctx, p.id, st.key, fresh)
        return Saved(idx, !update || written > 0 || removed > 0)
    }

    /** returns the updated playlist and whether the channel list changed (TV Guide links then need checking) */
    private suspend fun importXtream(ctx: Context, p: Playlist, dir: File): Pair<Playlist, Boolean> {
        val acc = account(p) ?: throw IOException("Server did not respond like an Xtream Codes server")
        dir.deleteRecursively(); dir.mkdirs()
        val names = listOf("live", "vod", "series")
        val files = names.map { File(dir, "$it.json") }
        // expected sizes from the last update (most servers do not say how big the list is)
        val expect = LongArray(3) { maxOf(256 * 1024L, Prefs.sig(p.id, "sz_" + names[it]).toLongOrNull() ?: 0L) }
        val got = LongArray(3); val saved = FloatArray(3)
        fun report() {
            var d = 0f
            for (i in 0..2) d += minOf(1f, got[i].toFloat() / expect[i])
            // downloading ≈ 55 %, saving ≈ 45 % (most updates save only what changed)
            setProg(p.id, 0.55f * d / 3f + 0.45f * saved.sum() / 3f)
        }
        var live = p.liveCount; var movies = p.movieCount; var series = p.seriesCount
        var liveChanged = false
        stage(p.id, "Downloading channels, movies and series…")
        kotlinx.coroutines.coroutineScope {
            val catsJobs = listOf("get_live_categories", "get_vod_categories", "get_series_categories").map { a -> async(kotlinx.coroutines.Dispatchers.IO) { cats(Net.getString(Repo.api(p, a))) } }
            // each list is saved as soon as it has arrived, while the others are still downloading
            listOf("get_live_streams", "get_vod_streams", "get_series").mapIndexed { i, act ->
                async {
                    // downloads wait on the network, not the processor: they run side by side on every box
                    withContext(kotlinx.coroutines.Dispatchers.IO) { com.zapptv.core.Bg.lowPriority(); Net.download(Repo.api(p, act), files[i]) { d, _ -> got[i] = d; report() } }
                    val f = files[i]
                    got[i] = f.length(); expect[i] = maxOf(1L, f.length()); report()
                    Prefs.setSig(p.id, "sz_" + names[i], f.length().toString())
                    val cats = catsJobs[i].await()
                    val sig = signature(f, cats)
                    val count = when (i) { 0 -> p.liveCount; 1 -> p.movieCount; else -> p.seriesCount }
                    if (sig == Prefs.sig(p.id, names[i]) && count > 0) { saved[i] = 1f; report(); return@async }
                    var kept = false
                    writeLock.withLock {
                        stage(p.id, when (i) { 0 -> "Saving live channels…"; 1 -> "Saving movies…"; else -> "Saving series…" })
                        val onFrac: (Float) -> Unit = { fr -> saved[i] = fr; report() }
                        when (i) {
                            0 -> {
                                val links: Map<String, String> = try { Repo.db.live().epgLinks(p.id).associate { it.streamId to it.epgId } } catch (_: Exception) { emptyMap() }
                                val r = save(ctx, p, liveStore, f, Kind.LIVE, cats, onFrac) { o, idx, pid ->
                                    val id = o["stream_id"].orEmpty()
                                    if (id.isEmpty()) null else {
                                        val name = o["name"].orEmpty().trim()
                                        LiveChannel(pid, id, o["num"]?.toIntOrNull() ?: (idx + 1), name, Norm.searchKey(name),
                                            o["stream_icon"].orEmpty(), o["category_id"].orEmpty(), o["epg_channel_id"].orEmpty().trim(), links[id] ?: "",
                                            o["tv_archive"]?.toIntOrNull() ?: 0, "", idx)
                                    }
                                }
                                live = r.count; liveChanged = r.changed; kept = r.kept
                            }
                            1 -> movies = save(ctx, p, movieStore, f, Kind.MOVIE, cats, onFrac) { o, idx, pid ->
                                val id = o["stream_id"].orEmpty()
                                if (id.isEmpty()) null else {
                                    val name = (o["name"] ?: o["title"]).orEmpty().trim()
                                    Movie(pid, id, name, Norm.searchKey(name), o["stream_icon"].orEmpty(), o["category_id"].orEmpty(),
                                        ratingOf(o), o["added"]?.toLongOrNull() ?: 0L, o["container_extension"].orEmpty(),
                                        o["tmdb"].orEmpty().ifEmpty { o["tmdb_id"].orEmpty() }, o["year"].orEmpty(), "", idx)
                                }
                            }.also { kept = it.kept }.count
                            else -> series = save(ctx, p, seriesStore, f, Kind.SERIES, cats, onFrac) { o, idx, pid ->
                                val id = o["series_id"].orEmpty()
                                if (id.isEmpty()) null else {
                                    val name = o["name"].orEmpty().trim()
                                    val year = o["year"].orEmpty().ifEmpty { o["releaseDate"].orEmpty().take(4) }
                                    Series(pid, id, name, Norm.searchKey(name), o["cover"].orEmpty(), o["category_id"].orEmpty(), ratingOf(o),
                                        o["plot"].orEmpty().take(600), year, o["last_modified"]?.toLongOrNull() ?: 0L, idx)
                                }
                            }.also { kept = it.kept }.count
                        }
                        if (!kept) Prefs.setSig(p.id, names[i], sig)
                    }
                    saved[i] = 1f; report()
                    f.delete()
                }
            }.awaitAll()
        }
        return p.copy(
            expiry = acc.expiry, maxConn = acc.maxConn, status = acc.status,
            liveCount = live, movieCount = movies, seriesCount = series
        ) to liveChanged
    }

    /** Fingerprint of a downloaded list + its categories: identical lists are not re-indexed. */
    private fun signature(f: File, cats: List<Pair<String, String>>): String {
        val md = MessageDigest.getInstance("MD5")
        f.inputStream().buffered(256 * 1024).use { input ->
            val buf = ByteArray(256 * 1024)
            while (true) { val n = input.read(buf); if (n < 0) break; md.update(buf, 0, n) }
        }
        for ((a, b) in cats) { md.update(a.toByteArray()); md.update(b.toByteArray()) }
        return md.digest().joinToString("") { String.format("%02x", it) }
    }

    private fun ratingOf(o: Map<String, String>): String {
        val r = o["rating"].orEmpty()
        val d = r.toDoubleOrNull()
        return if (d != null && d > 0) String.format("%.1f", d) else ""
    }

    private fun cats(json: String): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        try {
            val a = JSONArray(json)
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                out.add(o.optString("category_id") to o.optString("category_name").trim())
            }
        } catch (_: Exception) {}
        return out
    }

    private suspend fun writeCats(pid: Long, kind: Int, list: List<Pair<String, String>>, counts: Map<String, Int>) {
        val db = Repo.db
        db.categories().clear(pid, kind)
        val known = HashSet<String>()
        val rows = ArrayList<Category>()
        list.forEachIndexed { i, (id, name) ->
            known.add(id)
            val n = counts[id] ?: 0
            if (n > 0) rows.add(Category(pid, kind, id, name, i, n))
        }
        var extra = list.size
        for ((id, n) in counts) if (id !in known && n > 0) rows.add(Category(pid, kind, id, if (id.isEmpty()) "Other" else "Category $id", extra++, n))
        db.categories().insertAll(rows)
    }

    /** Streams a JSON array of flat objects; nested values are skipped. */
    private class CountingIn(i: java.io.InputStream, val onRead: (Long) -> Unit) : java.io.FilterInputStream(i) {
        private var n = 0L; private var last = 0L
        private fun add(k: Int) { if (k > 0) { n += k; if (n - last > 256 * 1024) { last = n; onRead(n) } } }
        override fun read(): Int = super.read().also { if (it >= 0) add(1) }
        override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { add(it) }
    }

    private suspend fun readArray(f: File, onRead: (Long) -> Unit, each: suspend (Map<String, String>) -> Unit) {
        JsonReader(InputStreamReader(BufferedInputStream(CountingIn(FileInputStream(f), onRead), 128 * 1024), Charsets.UTF_8)).use { r ->
            r.isLenient = true
            if (r.peek() != JsonToken.BEGIN_ARRAY) {
                // some servers answer with an object (error / empty)
                if (r.peek() == JsonToken.BEGIN_OBJECT) {
                    r.beginObject()
                    // a few panels wrap the list: {"0":{...},"1":{...}}
                    while (r.hasNext()) {
                        r.nextName()
                        if (r.peek() == JsonToken.BEGIN_OBJECT) each(readObj(r)) else r.skipValue()
                    }
                    r.endObject()
                }
                return
            }
            r.beginArray()
            val m = HashMap<String, String>(24)
            while (r.hasNext()) {
                if (r.peek() != JsonToken.BEGIN_OBJECT) { r.skipValue(); continue }
                m.clear()
                r.beginObject()
                while (r.hasNext()) {
                    val k = r.nextName()
                    m[k] = anyStr(r)
                }
                r.endObject()
                each(m)
            }
            r.endArray()
        }
    }

    private fun readObj(r: JsonReader): Map<String, String> {
        val m = HashMap<String, String>()
        r.beginObject()
        while (r.hasNext()) { val k = r.nextName(); m[k] = anyStr(r) }
        r.endObject()
        return m
    }

    private fun anyStr(r: JsonReader): String = when (r.peek()) {
        JsonToken.STRING, JsonToken.NUMBER -> r.nextString()
        JsonToken.BOOLEAN -> r.nextBoolean().toString()
        JsonToken.NULL -> { r.nextNull(); "" }
        else -> { r.skipValue(); "" }
    }

    // ------------------------------------------------------------------ m3u
    private val ATTR = Regex("""([\w-]+)="([^"]*)"""")
    private val SXXEXX = Regex("""^(.*?)[\s._\-|]*[Ss](\d{1,2})[\s._\-]*[EeXx](\d{1,3})""")
    private val TRAIL_ID = Regex("""/(\d+)(\.[A-Za-z0-9]{2,5})?$""")
    private val VOD_EXT = setOf("mp4", "mkv", "avi", "mov", "m4v", "wmv", "flv", "webm", "mpg", "mpeg")

    private fun md5(s: String): String {
        val d = MessageDigest.getInstance("MD5").digest(s.toByteArray())
        val sb = StringBuilder()
        for (i in 0 until 8) sb.append(String.format("%02x", d[i]))
        return sb.toString()
    }

    private suspend fun importM3u(ctx: Context, p: Playlist, dir: File): Pair<Playlist, Boolean> {
        val db = Repo.db
        val c = Repo.creds(p)
        if (c.m3uUrl.isEmpty()) throw IOException("No playlist URL")
        dir.deleteRecursively(); dir.mkdirs()
        val f = File(dir, "list.m3u")
        stage(p.id, "Downloading playlist…")
        val expect = maxOf(256 * 1024L, Prefs.sig(p.id, "sz_m3u").toLongOrNull() ?: 0L)
        withContext(kotlinx.coroutines.Dispatchers.IO) { com.zapptv.core.Bg.lowPriority(); Net.download(c.m3uUrl, f) { d, _ -> setProg(p.id, 0.55f * minOf(1f, d.toFloat() / expect)) } }
        Prefs.setSig(p.id, "sz_m3u", f.length().toString())
        setProg(p.id, 0.55f)
        val fileLen = f.length().coerceAtLeast(1L)
        // identical list to last time: nothing to save
        val sig = signature(f, emptyList())
        if (sig == Prefs.sig(p.id, "m3u") && p.liveCount + p.movieCount + p.seriesCount > 0) return p to false

        val acc = try { account(p) } catch (_: Exception) { null }

        var headerEpg = ""
        val catIds = arrayOf(LinkedHashMap<String, String>(), LinkedHashMap<String, String>(), LinkedHashMap<String, String>())
        val counts = arrayOf(HashMap<String, Int>(), HashMap<String, Int>(), HashMap<String, Int>())
        val seenSeries = HashSet<String>()
        var liveIdx = 0; var movieIdx = 0; var seriesIdx = 0

        fun template(url: String): String {
            if (c.user.isEmpty() || c.pass.isEmpty()) return url
            return url.replace("/${c.user}/${c.pass}/", "/{U}/{P}/")
                .replace("username=${c.user}", "username={U}")
                .replace("password=${c.pass}", "password={P}")
        }
        fun catFor(kind: Int, group: String): String {
            val g = group.ifEmpty { "Other" }
            val map = catIds[kind]
            val id = map.getOrPut(g) { map.size.toString() }
            counts[kind][id] = (counts[kind][id] ?: 0) + 1
            return id
        }

        writeLock.lock()
        try {
        stage(p.id, "Saving playlist…")
        val m3uLinks: Map<String, String> = try { db.live().epgLinks(p.id).associate { it.streamId to it.epgId } } catch (_: Exception) { emptyMap() }
        // the new lists are saved beside the old ones in short steps (the old lists stay usable), then swapped in one go
        val tmp = -p.id
        db.withTransaction { db.live().clear(tmp); db.movies().clear(tmp); db.series().clear(tmp); db.series().clearEpisodes(tmp) }
        run {
            val lb = ArrayList<LiveChannel>(BATCH); val mb = ArrayList<Movie>(BATCH)
            val sb = ArrayList<Series>(BATCH); val eb = ArrayList<M3uEpisode>(BATCH)
            var attrs: Map<String, String> = emptyMap()
            var title = ""
            var grp = ""
            var pending = false

            CountingIn(FileInputStream(f)) { n -> setProg(p.id, 0.55f + 0.42f * n / fileLen) }.bufferedReader(Charsets.UTF_8).useLines { seq ->
                for (raw in seq) {
                    val line = raw.trim()
                    if (line.isEmpty()) continue
                    if (line.startsWith("#EXTM3U")) {
                        val m = ATTR.findAll(line).associate { it.groupValues[1].lowercase() to it.groupValues[2] }
                        headerEpg = m["x-tvg-url"] ?: m["url-tvg"] ?: m["tvg-url"] ?: ""
                        headerEpg = headerEpg.split(',').firstOrNull()?.trim().orEmpty()
                        continue
                    }
                    if (line.startsWith("#EXTINF")) {
                        // attributes are before the first comma that is outside quotes
                        var inQ = false; var cut = -1
                        for (i in line.indices) {
                            val ch = line[i]
                            if (ch == '"') inQ = !inQ
                            else if (ch == ',' && !inQ) { cut = i; break }
                        }
                        val head = if (cut > 0) line.substring(0, cut) else line
                        title = if (cut > 0) line.substring(cut + 1).trim() else ""
                        attrs = ATTR.findAll(head).associate { it.groupValues[1].lowercase() to it.groupValues[2] }
                        if (title.isEmpty()) title = attrs["tvg-name"].orEmpty()
                        grp = attrs["group-title"].orEmpty()
                        pending = true
                        continue
                    }
                    if (line.startsWith("#EXTGRP:")) { if (grp.isEmpty()) grp = line.substring(8).trim(); continue }
                    if (line.startsWith("#")) continue
                    if (!pending) continue
                    pending = false
                    val url = line
                    val lower = url.lowercase()
                    val ext = lower.substringAfterLast('.', "").substringBefore('?')
                    val idMatch = TRAIL_ID.find(url.substringBefore('?'))
                    val sid = idMatch?.groupValues?.get(1) ?: md5(url)
                    val tUrl = template(url)
                    val logo = attrs["tvg-logo"].orEmpty()
                    when {
                        lower.contains("/series/") || (ext in VOD_EXT && SXXEXX.containsMatchIn(title)) -> {
                            val m = SXXEXX.find(title)
                            val sName = (m?.groupValues?.get(1) ?: title).trim().trimEnd('-', ':', '|').trim()
                            val season = m?.groupValues?.get(2)?.toIntOrNull() ?: 1
                            val epNo = m?.groupValues?.get(3)?.toIntOrNull() ?: (eb.size + 1)
                            val serId = md5(grp + "|" + sName)
                            if (seenSeries.add(serId)) {
                                val cat = catFor(Kind.SERIES, grp)
                                sb.add(Series(tmp, serId, sName, Norm.searchKey(sName), logo, cat, "", "", "", 0L, seriesIdx++))
                            }
                            eb.add(M3uEpisode(tmp, serId, season, epNo, title, tUrl))
                        }
                        lower.contains("/movie/") || ext in VOD_EXT -> {
                            val cat = catFor(Kind.MOVIE, grp)
                            mb.add(Movie(tmp, sid, title, Norm.searchKey(title), logo, cat, "", 0L, ext, "", "", tUrl, movieIdx++))
                        }
                        else -> {
                            val cat = catFor(Kind.LIVE, grp)
                            val num = attrs["tvg-chno"]?.toIntOrNull() ?: (liveIdx + 1)
                            val lid = if (idMatch != null) sid else md5(url)
                            lb.add(
                                LiveChannel(
                                    tmp, lid, num, title, Norm.searchKey(title), logo, cat,
                                    attrs["tvg-id"].orEmpty().trim(), m3uLinks[lid] ?: "", if (attrs.containsKey("catchup")) 1 else 0, tUrl, liveIdx++
                                )
                            )
                        }
                    }
                    var saved = false
                    if (lb.size >= BATCH) { db.live().insertAll(lb); lb.clear(); saved = true }
                    if (mb.size >= BATCH) { db.movies().insertAll(mb); mb.clear(); saved = true }
                    if (sb.size >= BATCH) { db.series().insertAll(sb); sb.clear(); saved = true }
                    if (eb.size >= BATCH) { db.series().insertEpisodes(eb); eb.clear(); saved = true }
                    if (saved) kotlinx.coroutines.delay(com.zapptv.core.Bg.breather)
                }
            }
            if (lb.isNotEmpty()) db.live().insertAll(lb)
            if (mb.isNotEmpty()) db.movies().insertAll(mb)
            if (sb.isNotEmpty()) db.series().insertAll(sb)
            if (eb.isNotEmpty()) db.series().insertEpisodes(eb)
        }
        if (p.liveCount + p.movieCount + p.seriesCount > 0 &&
            !shrinkOk(p.id, "m3u", liveIdx + movieIdx + seriesIdx, p.liveCount + p.movieCount + p.seriesCount)) {
            // the server sent an error or a cut-off playlist: the one you have stays
            db.withTransaction { db.live().clear(tmp); db.movies().clear(tmp); db.series().clear(tmp); db.series().clearEpisodes(tmp) }
            return p to false
        }
        db.withTransaction {
            db.live().clear(p.id); db.movies().clear(p.id); db.series().clear(p.id); db.series().clearEpisodes(p.id)
            db.live().promote(p.id, tmp); db.movies().promote(p.id, tmp); db.series().promote(p.id, tmp); db.series().promoteEpisodes(p.id, tmp)
            for (k in 0..2) {
                val list = catIds[k].entries.map { it.value to it.key }
                writeCats(p.id, k, list, counts[k])
            }
        }
        Prefs.setSig(p.id, "m3u", sig)
        } finally { writeLock.unlock() }

        val epgEnc = if (c.epgUrl.isEmpty() && headerEpg.isNotEmpty()) CryptoBox.encrypt(headerEpg) else p.epgUrlEnc
        Repo.invalidate(p.id)
        return p.copy(
            epgUrlEnc = epgEnc,
            expiry = acc?.expiry ?: p.expiry, maxConn = acc?.maxConn ?: p.maxConn, status = acc?.status ?: p.status,
            liveCount = liveIdx, movieCount = movieIdx, seriesCount = seriesIdx
        ) to true
    }
}

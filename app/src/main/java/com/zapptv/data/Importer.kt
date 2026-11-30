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

    private fun stage(pid: Long, s: String) { _state.value = ImportState(true, pid, s) }

    /** App: runs in the background updater process. Updater: does the work. */
    suspend fun refresh(ctx: Context, playlistId: Long): Result<Unit> =
        if (com.zapptv.sync.SyncProc.isUpdater || !com.zapptv.sync.SyncClient.available(ctx)) refreshLocal(ctx, playlistId)
        else com.zapptv.sync.SyncClient.call(ctx, "playlist", playlistId).let { if (it.isEmpty()) Result.success(Unit) else Result.failure(IOException(it)) }

    /** progress reported by the updater process, shown by the app's screens */
    fun mirror(s: ImportState, since: Long) { if (_state.value != s) _state.value = s; runningSince = since }

    suspend fun refreshLocal(ctx: Context, playlistId: Long): Result<Unit> = withContext(com.zapptv.core.Bg.io) {
        Prefs.resumePlaylist = true
        if (runningSince == 0L) runningSince = System.currentTimeMillis()
        try {
            val r = refreshInner(ctx, playlistId)
            Prefs.resumePlaylist = false   // not reached when the updater is stopped mid-way: the next start continues
            r
        } finally { runningSince = 0L }
    }

    private suspend fun refreshInner(ctx: Context, playlistId: Long): Result<Unit> = withContext(com.zapptv.core.Bg.io) {
        lock.withLock {
            val db = Repo.db
            val p = db.playlists().get(playlistId) ?: return@withLock Result.failure(IOException("Playlist not found"))
            try {
                stage(p.id, "Connecting…")
                liveChanged = true
                val updated = if (p.type == PType.XTREAM) importXtream(ctx, p) else importM3u(ctx, p)
                if (liveChanged) {
                    stage(p.id, "Matching TV Guide…")
                    try { EpgMatcher.matchPlaylist(p.id) } catch (_: Exception) {}
                }
                db.playlists().upsert(updated.copy(lastUpdated = System.currentTimeMillis(), lastError = ""))
                _state.value = ImportState(false, p.id, "Done", "", System.currentTimeMillis())
                Result.success(Unit)
            } catch (e: Exception) {
                val msg = e.message ?: e.javaClass.simpleName
                db.playlists().upsert(p.copy(lastError = msg))
                _state.value = ImportState(false, p.id, "Failed", msg, System.currentTimeMillis())
                Result.failure(e)
            } finally {
                File(ctx.cacheDir, "import").deleteRecursively()
            }
        }
    }

    suspend fun refreshAll(ctx: Context) {
        if (com.zapptv.sync.SyncProc.isUpdater || !com.zapptv.sync.SyncClient.available(ctx)) for (p in Repo.db.playlists().all()) refreshLocal(ctx, p.id)
        else com.zapptv.sync.SyncClient.call(ctx, "playlists")
    }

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
    private suspend fun importXtream(ctx: Context, p: Playlist): Playlist {
        val db = Repo.db
        val acc = account(p) ?: throw IOException("Server did not respond like an Xtream Codes server")
        val dir = File(ctx.cacheDir, "import").apply { mkdirs() }
        val liveFile = File(dir, "live.json"); val vodFile = File(dir, "vod.json"); val serFile = File(dir, "series.json")

        // ---- download everything at the same time (much faster than one after another)
        stage(p.id, "Downloading channels, movies and series…")
        val mb = java.util.concurrent.atomic.AtomicLong(0)
        val report: (Long, Long) -> Unit = { _, _ -> }
        val (catsTriple, _) = kotlinx.coroutines.coroutineScope {
            val lc = async { cats(Net.getString(Repo.api(p, "get_live_categories"))) }
            val vc = async { cats(Net.getString(Repo.api(p, "get_vod_categories"))) }
            val sc = async { cats(Net.getString(Repo.api(p, "get_series_categories"))) }
            val sizes = LongArray(3)
            val files = listOf(Triple("get_live_streams", liveFile, 0), Triple("get_vod_streams", vodFile, 1), Triple("get_series", serFile, 2)).map { (act, f, i) ->
                async {
                    Net.download(Repo.api(p, act), f) { d, _ ->
                        sizes[i] = d
                        stage(p.id, "Downloading channels, movies and series… ${(sizes.sum()) / 1048576} MB")
                    }
                }
            }
            files.awaitAll()
            Triple(lc.await(), vc.await(), sc.await()) to mb
        }
        val (liveCats, vodCats, serCats) = catsTriple

        // ---- LIVE (skipped when nothing changed since the last update)
        var liveCount = p.liveCount
        val liveSig = signature(liveFile, liveCats)
        liveChanged = liveSig != Prefs.sig(p.id, "live") || p.liveCount == 0
        if (liveChanged) {
        stage(p.id, "Indexing live channels…")
        val oldLinks: Map<String, String> = try { db.live().epgLinks(p.id).associate { it.streamId to it.epgId } } catch (_: Exception) { emptyMap() }
        // new list saved beside the old one in short steps (the old list stays usable), then swapped in one go
        run {
            db.live().clear(-p.id)
            val counts = HashMap<String, Int>()
            val batch = ArrayList<LiveChannel>(BATCH)
            var idx = 0
            readArray(liveFile) { o ->
                val name = o["name"].orEmpty().trim()
                val id = o["stream_id"].orEmpty()
                if (id.isEmpty()) return@readArray
                val cat = o["category_id"].orEmpty()
                counts[cat] = (counts[cat] ?: 0) + 1
                batch.add(
                    LiveChannel(
                        -p.id, id, o["num"]?.toIntOrNull() ?: (idx + 1), name, Norm.searchKey(name),
                        o["stream_icon"].orEmpty(), cat, o["epg_channel_id"].orEmpty().trim(), oldLinks[id] ?: "",
                        o["tv_archive"]?.toIntOrNull() ?: 0, "", idx
                    )
                )
                idx++
                if (batch.size >= BATCH) { db.live().insertAll(batch); batch.clear(); kotlinx.coroutines.delay(com.zapptv.core.Bg.breather) }
            }
            if (batch.isNotEmpty()) db.live().insertAll(batch)
            liveCount = idx
            db.withTransaction { db.live().clear(p.id); db.live().promote(p.id, -p.id); writeCats(p.id, Kind.LIVE, liveCats, counts) }
        }
        Prefs.setSig(p.id, "live", liveSig)
        }

        // ---- MOVIES
        var movieCount = p.movieCount
        val vodSig = signature(vodFile, vodCats)
        if (vodSig != Prefs.sig(p.id, "vod") || p.movieCount == 0) {
        stage(p.id, "Indexing movies…")
        // new list saved beside the old one in short steps (the old list stays usable), then swapped in one go
        run {
            db.movies().clear(-p.id)
            val counts = HashMap<String, Int>()
            val batch = ArrayList<Movie>(BATCH)
            var idx = 0
            readArray(vodFile) { o ->
                val id = o["stream_id"].orEmpty()
                if (id.isEmpty()) return@readArray
                val name = (o["name"] ?: o["title"]).orEmpty().trim()
                val cat = o["category_id"].orEmpty()
                counts[cat] = (counts[cat] ?: 0) + 1
                batch.add(
                    Movie(
                        -p.id, id, name, Norm.searchKey(name), o["stream_icon"].orEmpty(), cat,
                        ratingOf(o), o["added"]?.toLongOrNull() ?: 0L, o["container_extension"].orEmpty(),
                        o["tmdb"].orEmpty().ifEmpty { o["tmdb_id"].orEmpty() }, o["year"].orEmpty(), "", idx
                    )
                )
                idx++
                if (batch.size >= BATCH) { db.movies().insertAll(batch); batch.clear(); kotlinx.coroutines.delay(com.zapptv.core.Bg.breather) }
            }
            if (batch.isNotEmpty()) db.movies().insertAll(batch)
            movieCount = idx
            db.withTransaction { db.movies().clear(p.id); db.movies().promote(p.id, -p.id); writeCats(p.id, Kind.MOVIE, vodCats, counts) }
        }
        Prefs.setSig(p.id, "vod", vodSig)
        }

        // ---- SERIES
        var seriesCount = p.seriesCount
        val serSig = signature(serFile, serCats)
        if (serSig != Prefs.sig(p.id, "series") || p.seriesCount == 0) {
        stage(p.id, "Indexing series…")
        // new list saved beside the old one in short steps (the old list stays usable), then swapped in one go
        run {
            db.series().clear(-p.id)
            val counts = HashMap<String, Int>()
            val batch = ArrayList<Series>(BATCH)
            var idx = 0
            readArray(serFile) { o ->
                val id = o["series_id"].orEmpty()
                if (id.isEmpty()) return@readArray
                val name = o["name"].orEmpty().trim()
                val cat = o["category_id"].orEmpty()
                counts[cat] = (counts[cat] ?: 0) + 1
                val year = o["year"].orEmpty().ifEmpty { o["releaseDate"].orEmpty().take(4) }
                batch.add(
                    Series(
                        -p.id, id, name, Norm.searchKey(name), o["cover"].orEmpty(), cat, ratingOf(o),
                        o["plot"].orEmpty().take(600), year, o["last_modified"]?.toLongOrNull() ?: 0L, idx
                    )
                )
                idx++
                if (batch.size >= BATCH) { db.series().insertAll(batch); batch.clear(); kotlinx.coroutines.delay(com.zapptv.core.Bg.breather) }
            }
            if (batch.isNotEmpty()) db.series().insertAll(batch)
            seriesCount = idx
            db.withTransaction { db.series().clear(p.id); db.series().promote(p.id, -p.id); writeCats(p.id, Kind.SERIES, serCats, counts) }
        }
        Prefs.setSig(p.id, "series", serSig)
        }

        return p.copy(
            expiry = acc.expiry, maxConn = acc.maxConn, status = acc.status,
            liveCount = liveCount, movieCount = movieCount, seriesCount = seriesCount
        )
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
    private suspend fun readArray(f: File, each: suspend (Map<String, String>) -> Unit) {
        JsonReader(InputStreamReader(BufferedInputStream(FileInputStream(f), 128 * 1024), Charsets.UTF_8)).use { r ->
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

    private suspend fun importM3u(ctx: Context, p: Playlist): Playlist {
        val db = Repo.db
        val c = Repo.creds(p)
        if (c.m3uUrl.isEmpty()) throw IOException("No playlist URL")
        val dir = File(ctx.cacheDir, "import").apply { mkdirs() }
        val f = File(dir, "list.m3u")
        stage(p.id, "Downloading playlist…")
        Net.download(c.m3uUrl, f) { d, _ -> stage(p.id, "Downloading playlist… ${d / 1048576} MB") }
        stage(p.id, "Indexing playlist…")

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

            f.bufferedReader(Charsets.UTF_8).useLines { seq ->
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
        db.withTransaction {
            db.live().clear(p.id); db.movies().clear(p.id); db.series().clear(p.id); db.series().clearEpisodes(p.id)
            db.live().promote(p.id, tmp); db.movies().promote(p.id, tmp); db.series().promote(p.id, tmp); db.series().promoteEpisodes(p.id, tmp)
            for (k in 0..2) {
                val list = catIds[k].entries.map { it.value to it.key }
                writeCats(p.id, k, list, counts[k])
            }
        }

        val epgEnc = if (c.epgUrl.isEmpty() && headerEpg.isNotEmpty()) CryptoBox.encrypt(headerEpg) else p.epgUrlEnc
        Repo.invalidate(p.id)
        return p.copy(
            epgUrlEnc = epgEnc,
            expiry = acc?.expiry ?: p.expiry, maxConn = acc?.maxConn ?: p.maxConn, status = acc?.status ?: p.status,
            liveCount = liveIdx, movieCount = movieIdx, seriesCount = seriesIdx
        )
    }
}

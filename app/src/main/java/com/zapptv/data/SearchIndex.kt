package com.zapptv.data

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withContext

/**
 * Instant search.
 *
 * The database search looked at every channel, film and series row on every letter (about 117,000 rows, each read
 * in full): on a slow box a noticeable pause. Here the name keys of the active playlist are kept in memory as one
 * long text, in list order, built once (~0.3 s, in the background) and again only after the playlist changed.
 * A search is then a few fast text scans – a millisecond or two even on a low-end box – and only the rows found
 * are read from the database.
 *
 * The results are exactly the database search's: the same words, in the same order, matched the same way
 * (each typed word somewhere in the name, in that order – the old LIKE '%w1%w2%'), the same list order.
 * Anything not ready or not right yet falls back to the database search, so search can never get worse.
 */
object SearchIndex {
    private const val LIVE = 0; private const val MOVIE = 1; private const val SERIES = 2

    /** all name keys joined by '\n' (never inside a key: keys hold only letters, digits and single spaces) */
    private class Table(val token: String, val text: String, val starts: IntArray, val rids: LongArray)

    private val tables = arrayOfNulls<Table>(3)
    private val building = arrayOfNulls<Deferred<Table?>>(3)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** what the index of a playlist depends on: a refreshed or changed playlist gets a new one */
    private suspend fun token(pid: Long): String {
        val p = Repo.db.playlists().get(pid) ?: return ""
        return "$pid|${p.lastUpdated}|${p.liveCount}|${p.movieCount}|${p.seriesCount}"
    }

    /** start building in the background (opening a search screen calls this: by the first letter it is there) */
    fun prepare(pid: Long, live: Boolean = true, movies: Boolean = true, series: Boolean = true) {
        scope.async {
            val t = token(pid)
            if (live) table(LIVE, pid, t)
            if (movies) table(MOVIE, pid, t)
            if (series) table(SERIES, pid, t)
        }
    }

    /** frees the memory (the box is short of memory, or the app is in the background for long) */
    @Synchronized fun clear() { for (i in 0..2) { tables[i] = null } }

    private suspend fun table(kind: Int, pid: Long, token: String): Table? {
        if (token.isEmpty()) return null
        tables[kind]?.let { if (it.token == token) return it }
        val job = synchronized(this) {
            building[kind]?.takeIf { it.isActive } ?: scope.async { build(kind, pid, token) }.also { building[kind] = it }
        }
        return try { job.await()?.takeIf { it.token == token } } catch (_: Exception) { null }
    }

    private suspend fun build(kind: Int, pid: Long, token: String): Table? = withContext(Dispatchers.IO) {
        val rows = when (kind) {
            LIVE -> Repo.db.live().searchKeys(pid)
            MOVIE -> Repo.db.movies().searchKeys(pid)
            else -> Repo.db.series().searchKeys(pid)
        }
        if (rows.isEmpty()) return@withContext null
        val sb = StringBuilder(rows.sumOf { it.s.length + 1 })
        val starts = IntArray(rows.size)
        val rids = LongArray(rows.size)
        rows.forEachIndexed { i, r ->
            starts[i] = sb.length; rids[i] = r.rid
            sb.append(r.s.lowercase().replace('\n', ' ')).append('\n')
        }
        Table(token, sb.toString(), starts, rids).also { synchronized(this@SearchIndex) { tables[kind] = it } }
    }

    /**
     * The row numbers of up to [limit] names that contain the words of [key] in order (list order), or null when
     * the index is not there (then the caller uses the database).
     */
    private fun find(t: Table, key: String, limit: Int): List<Long> {
        val words = key.lowercase().split(' ').filter { it.isNotEmpty() }
        if (words.isEmpty()) return emptyList()
        val text = t.text
        val out = ArrayList<Long>(minOf(limit, 64))
        // where each further word is next found: the search only moves forward, so every word's place is found once
        // and reused (no scan to the end of the list for every name – that made a search with no results freeze)
        val nxt = IntArray(words.size) { -2 }
        var pos = 0
        while (out.size < limit) {
            val hit = text.indexOf(words[0], pos)
            if (hit < 0) break
            // whose name is it
            var i = java.util.Arrays.binarySearch(t.starts, hit)
            if (i < 0) i = -i - 2
            val end = text.indexOf('\n', hit).let { if (it < 0) text.length else it }
            // the other words after it, in order, inside the same name
            var at = hit + words[0].length
            var ok = true
            var stop = false
            for (w in 1 until words.size) {
                if (nxt[w] != -1 && nxt[w] < at) nxt[w] = text.indexOf(words[w], at)
                val f = nxt[w]
                if (f < 0) { ok = false; stop = true; break }      // not anywhere further on: no more results
                if (f + words[w].length > end) { ok = false; break }
                at = f + words[w].length
            }
            if (ok) out.add(t.rids[i])
            if (stop) break
            // the first place a name has the first word leaves the most room for the others: nothing more to try in it
            pos = end + 1
        }
        return out
    }

    private suspend fun <T> run(kind: Int, pid: Long, key: String, limit: Int,
                                fetch: suspend (List<Long>) -> List<T>, keyOf: (T) -> String, orderOf: (T) -> Int,
                                fallback: suspend () -> List<T>): List<T> {
        val t = try { table(kind, pid, token(pid)) } catch (_: Exception) { null } ?: return fallback()
        val ids = withContext(Dispatchers.Default) { find(t, key, limit) }   // never on the screen's thread
        if (ids.isEmpty()) return emptyList()
        val rows = try { fetch(ids) } catch (_: Exception) { return fallback() }
        // list order, exactly like the database search (ORDER BY sortIdx)
        val sorted = rows.sortedBy(orderOf)
        // a row that changed since the index was made (a playlist update running right now) is checked again here;
        // if anything is off, the database answers this time and the index is made again for the next search
        val words = key.lowercase().split(' ').filter { it.isNotEmpty() }
        val good = sorted.filter { r -> containsInOrder(keyOf(r).lowercase(), words) }
        if (good.size < ids.size) { synchronized(this) { tables[kind] = null }; return fallback() }
        return good
    }

    private fun containsInOrder(s: String, words: List<String>): Boolean {
        var at = 0
        for (w in words) { val f = s.indexOf(w, at); if (f < 0) return false; at = f + w.length }
        return true
    }

    // ------------------------------------------------------------------ the three searches (same results as the database's)
    suspend fun live(pid: Long, key: String, limit: Int): List<LiveChannel> =
        run(LIVE, pid, key, limit, { Repo.db.live().byRowids(it) }, { it.search }, { it.sortIdx }) { Repo.db.live().search(pid, like(key), limit) }

    suspend fun movies(pid: Long, key: String, limit: Int): List<Movie> =
        run(MOVIE, pid, key, limit, { Repo.db.movies().byRowids(it) }, { it.search }, { it.sortIdx }) { Repo.db.movies().search(pid, like(key), limit) }

    suspend fun series(pid: Long, key: String, limit: Int): List<Series> =
        run(SERIES, pid, key, limit, { Repo.db.series().byRowids(it) }, { it.search }, { it.sortIdx }) { Repo.db.series().search(pid, like(key), limit) }

    fun like(key: String) = "%" + key.replace(" ", "%") + "%"
}

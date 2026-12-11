package com.zapptv.ui

import com.zapptv.data.History
import com.zapptv.data.Kind
import com.zapptv.data.Repo

/**
 * Watched marks for movies and series.
 * A finished title is a history row with position -1 (the same mark the player writes at the end), so
 * Continue Watching, Resume and the episode ticks all agree with what you mark by hand.
 * Episode history rows carry extra = "seriesId|season|episode|ext|direct".
 */
object Watched {
    /** movies: ✓ when seen, a bar when started */
    suspend fun movieMarks(pid: Long): Map<String, WatchMark> =
        Repo.db.user().historyOfKind(pid, Kind.MOVIE).mapNotNull { h ->
            val m = mark(h) ?: return@mapNotNull null
            h.itemId to m
        }.toMap()

    /** series: the episode you are on ("S2 E4", with ✓ when that one is finished) and how far into it you are */
    suspend fun seriesMarks(pid: Long): Map<String, WatchMark> {
        val out = HashMap<String, WatchMark>()
        Repo.db.user().historyOfKind(pid, Kind.EPISODE)
            .groupBy { it.extra.substringBefore('|') }
            .forEach { (sid, l) ->
                if (sid.isEmpty()) return@forEach
                val h = l.maxByOrNull { it.updatedAt } ?: return@forEach
                val p = h.extra.split('|')
                val se = p.getOrNull(1)?.toIntOrNull(); val ep = p.getOrNull(2)?.toIntOrNull()
                val label = if (se != null && ep != null) "S$se E$ep" else ""
                out[sid] = WatchMark(mark(h)?.pct ?: 0, label)
            }
        return out
    }

    private fun mark(h: History): WatchMark? = when {
        h.positionMs < 0 -> WatchMark(-1)
        h.positionMs > 0 && h.durationMs > 0 -> WatchMark(((h.positionMs * 100) / h.durationMs).toInt().coerceIn(1, 99))
        else -> null
    }

    suspend fun isMovieWatched(pid: Long, id: String) = (Repo.db.user().history(pid, Kind.MOVIE, id)?.positionMs ?: 0) < 0

    suspend fun setMovie(pid: Long, id: String, name: String, cover: String, watched: Boolean) {
        if (watched) {
            val dur = Repo.db.user().history(pid, Kind.MOVIE, id)?.durationMs ?: 0L
            Repo.db.user().putHistory(History(pid, Kind.MOVIE, id, name, cover, -1, dur, System.currentTimeMillis(), ""))
        } else Repo.db.user().removeHistory(pid, Kind.MOVIE, id)
    }

    /** one episode to mark: its id and the extra the player uses for it */
    data class Ep(val id: String, val season: Int, val num: Int, val extra: String)

    /**
     * Marks episodes watched or not watched. When marking watched, the series remembers the last of them,
     * so "Continue" goes on with the episode after it.
     */
    suspend fun setEpisodes(pid: Long, seriesId: String, seriesName: String, cover: String, eps: List<Ep>, watched: Boolean) {
        if (eps.isEmpty()) return
        val d = Repo.db.user()
        val now = System.currentTimeMillis()
        if (watched) {
            val rows = eps.mapIndexed { i, e ->
                val dur = d.history(pid, Kind.EPISODE, e.id)?.durationMs ?: 0L
                // a millisecond apart, in order: the newest mark is the last episode of the list
                History(pid, Kind.EPISODE, e.id, "$seriesName S${e.season}E${e.num}", cover, -1, dur, now - eps.size + i, e.extra)
            }
            d.insertHistory(rows)
            val last = eps.maxWith(compareBy<Ep>({ it.season }, { it.num }))
            d.putHistory(History(pid, Kind.SERIES, seriesId, seriesName, cover, 0, 0, now, last.id))
        } else {
            for (e in eps) d.removeHistory(pid, Kind.EPISODE, e.id)
        }
    }
}

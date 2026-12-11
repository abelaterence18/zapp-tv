package com.zapptv.epg

import android.util.LruCache
import com.zapptv.data.EpgProgramme
import com.zapptv.data.Repo

/** Small in-memory cache for "now / next" lookups so scrolling 100k channels stays smooth. */
object EpgRepo {
    private class Entry(val at: Long, val list: List<EpgProgramme>)
    private val cache = LruCache<String, Entry>(800)

    fun clearCache() = cache.evictAll()

    suspend fun upcoming(epgId: String, n: Int = 4): List<EpgProgramme> {
        if (epgId.isEmpty()) return emptyList()
        val now = System.currentTimeMillis()
        cache.get(epgId)?.let { e ->
            val first = e.list.firstOrNull()
            if (now - e.at < 120_000 && (first == null || first.stop > now)) return e.list
        }
        val list = Repo.db.epg().upcoming(epgId, now, n)
        cache.put(epgId, Entry(now, list))
        return list
    }

    fun cachedNow(epgId: String): EpgProgramme? {
        val e = cache.get(epgId) ?: return null
        val now = System.currentTimeMillis()
        return e.list.firstOrNull { it.start <= now && it.stop > now }
    }

    fun progress(p: EpgProgramme, now: Long = System.currentTimeMillis()): Int {
        val d = p.stop - p.start
        if (d <= 0) return 0
        return (((now - p.start) * 100) / d).toInt().coerceIn(0, 100)
    }
}

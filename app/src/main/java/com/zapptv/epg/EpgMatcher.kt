package com.zapptv.epg

import androidx.room.withTransaction
import com.zapptv.core.Norm
import com.zapptv.core.Prefs
import com.zapptv.data.EpgChannel
import com.zapptv.data.Kind
import com.zapptv.data.LiveLite
import com.zapptv.data.Repo

/**
 * Connects playlist channels to guide channels, respecting source priority.
 *
 * For every channel a short list of candidates is built: the best match in the primary source,
 * then in the secondary, and so on. After programmes are loaded the first candidate that really
 * has programmes wins, so a channel missing from the primary guide falls back automatically.
 *
 * Inside one source: manual override → provider tvg-id → exact name (same country)
 *   → exact name (preferred countries) → fuzzy tokens (numbers must agree: "Sky Sports 1" ≠ "Sky Sports 2").
 */
object EpgMatcher {

    private class Entry(val id: String, val country: String, val tokens: Set<String>, val nums: Set<String>)

    private class SrcIndex(
        val byRaw: HashMap<String, String>,
        val exact: HashMap<String, String>,
        val anyKey: HashMap<String, String>,
        val tokenIdx: HashMap<String, MutableList<Int>>,
        val entries: ArrayList<Entry>
    )

    /** playlistId -> streamId -> candidates in priority order (kept between the two import phases) */
    private val candidates = HashMap<Long, HashMap<String, Array<String>>>()

    private suspend fun buildIndexes(): List<SrcIndex> {
        val chans = Repo.db.epg().allChannels()
        if (chans.isEmpty()) return emptyList()
        val pref = Prefs.epgCountries.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        val bySource = chans.groupBy { it.source }.toSortedMap()
        val out = ArrayList<SrcIndex>()
        for ((_, list) in bySource) out.add(index(list, pref))
        return out
    }

    private fun index(list: List<EpgChannel>, pref: List<String>): SrcIndex {
        val sorted = list.sortedBy { val i = pref.indexOf(it.country); if (i < 0) 99 else i }
        val byRaw = HashMap<String, String>(sorted.size * 2)
        val exact = HashMap<String, String>(sorted.size * 2)
        val anyKey = HashMap<String, String>(sorted.size * 2)
        val tokenIdx = HashMap<String, MutableList<Int>>()
        val entries = ArrayList<Entry>(sorted.size)
        for (c in sorted) {
            byRaw.putIfAbsent(c.id.substringAfter('|').lowercase(), c.id)
            val keys = ArrayList<String>(3)
            if (c.nkey.isNotEmpty()) keys.add(c.nkey)
            if (c.alt.isNotEmpty()) keys.addAll(c.alt.split('|'))
            for (k in keys) {
                exact.putIfAbsent(c.country + "|" + k, c.id)
                anyKey.putIfAbsent(k, c.id)
            }
            val toks = Norm.parse(c.name).tokens.toSet()
            if (toks.isEmpty()) continue
            val idx = entries.size
            entries.add(Entry(c.id, c.country, toks, toks.filter { t -> t.all { it.isDigit() } }.toSet()))
            for (t in toks) tokenIdx.getOrPut(t) { ArrayList(2) }.add(idx)
        }
        return SrcIndex(byRaw, exact, anyKey, tokenIdx, entries)
    }

    /** Phase 1: build candidates for all playlists; links each channel to its first candidate. Returns every candidate id. */
    suspend fun matchAll(): Set<String> {
        val idx = buildIndexes()
        val needed = HashSet<String>()
        candidates.clear()
        if (idx.isEmpty()) return needed
        for (p in Repo.db.playlists().all()) needed.addAll(match(p.id, idx, null))
        return needed
    }

    /** Phase 2: pick, per channel, the first candidate that actually has programmes. */
    suspend fun finalizeWithProgrammes() {
        val withProgs = Repo.db.epg().channelsWithProgrammes().toHashSet()
        val db = Repo.db
        for ((pid, map) in candidates) {
            val overrides = db.user().overrides(pid).associate { it.streamId to it.epgId }
            val changes = ArrayList<Pair<String, String>>()
            var offset = 0
            while (true) {
                val rows = db.live().lite(pid, 4000, offset)
                if (rows.isEmpty()) break
                for (r in rows) {
                    if (overrides.containsKey(r.streamId)) continue
                    val c = map[r.streamId] ?: continue
                    val pick = c.firstOrNull { it in withProgs } ?: c.firstOrNull() ?: ""
                    if (pick != r.epgId) changes.add(r.streamId to pick)
                }
                offset += rows.size
            }
            if (changes.isNotEmpty()) db.withTransaction { for ((s, e) in changes) db.live().setEpg(pid, s, e) }
        }
        candidates.clear()
    }

    /** After a playlist refresh, or when settings change: match using the programmes already stored. */
    suspend fun matchPlaylist(pid: Long) {
        val idx = buildIndexes()
        if (idx.isEmpty()) return
        candidates.clear()
        match(pid, idx, null)
        finalizeWithProgrammes()
    }

    suspend fun rematchAll() {
        matchAll()
        finalizeWithProgrammes()
    }

    private suspend fun match(pid: Long, idx: List<SrcIndex>, unused: Set<String>?): Set<String> {
        val db = Repo.db
        val overrides = db.user().overrides(pid).associate { it.streamId to it.epgId }
        val catNames = db.categories().list(pid, Kind.LIVE).associate { it.catId to it.name }
        val map = HashMap<String, Array<String>>()
        val all = HashSet<String>()
        var offset = 0
        while (true) {
            val rows = db.live().lite(pid, 4000, offset)
            if (rows.isEmpty()) break
            val changes = ArrayList<Pair<String, String>>()
            for (r in rows) {
                val ov = overrides[r.streamId]
                if (ov != null) {
                    if (ov.isNotEmpty()) all.add(ov)
                    if (ov != r.epgId) changes.add(r.streamId to ov)
                    continue
                }
                val parsed = Norm.parse(r.name, catNames[r.categoryId].orEmpty())
                val cands = ArrayList<String>(3)
                for (si in idx) {
                    val id = resolveIn(si, r, parsed) ?: continue
                    if (id !in cands) cands.add(id)
                    if (cands.size >= 3) break
                }
                if (cands.isNotEmpty()) { map[r.streamId] = cands.toTypedArray(); all.addAll(cands) }
                val first = cands.firstOrNull() ?: ""
                if (first != r.epgId) changes.add(r.streamId to first)
            }
            if (changes.isNotEmpty()) { db.withTransaction { for ((s, e) in changes) db.live().setEpg(pid, s, e) }; kotlinx.coroutines.delay(com.zapptv.core.Bg.breather) }
            offset += rows.size
        }
        candidates[pid] = map
        return all
    }

    private fun resolveIn(si: SrcIndex, r: LiveLite, p: Norm.Parsed): String? {
        if (r.epgChannelId.isNotEmpty()) si.byRaw[r.epgChannelId.lowercase()]?.let { return it }
        if (p.key.isEmpty()) return null
        if (p.country.isNotEmpty()) si.exact[p.country + "|" + p.key]?.let { return it }
        si.exact["|" + p.key]?.let { return it }
        if (p.country.isEmpty()) si.anyKey[p.key]?.let { return it }
        return fuzzy(p, si)
    }

    private fun fuzzy(p: Norm.Parsed, si: SrcIndex): String? {
        val toks = p.tokens.toSet()
        if (toks.isEmpty()) return null
        val nums = toks.filter { t -> t.all { it.isDigit() } }.toSet()
        val hits = HashMap<Int, Int>()
        for (t in toks) {
            val list = si.tokenIdx[t] ?: continue
            if (list.size > 3000) continue
            for (i in list) hits[i] = (hits[i] ?: 0) + 1
        }
        var best: String? = null; var bestScore = 0.0
        for ((i, inter) in hits) {
            val e = si.entries[i]
            if (e.nums != nums) continue
            if (p.country.isNotEmpty() && e.country.isNotEmpty() && e.country != p.country) continue
            var score = 2.0 * inter / (toks.size + e.tokens.size)
            if (p.country.isNotEmpty() && e.country == p.country) score += 0.05
            if (score > bestScore) { bestScore = score; best = e.id }
        }
        return if (bestScore >= 0.8) best else null
    }
}

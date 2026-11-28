package com.zapptv.epg

import androidx.room.withTransaction
import com.zapptv.core.Norm
import com.zapptv.core.Prefs
import com.zapptv.data.Kind
import com.zapptv.data.LiveLite
import com.zapptv.data.Repo

/**
 * Connects playlist channels to EPG channels.
 * Order: manual override → provider tvg-id → exact name (same country) → exact name (preferred countries)
 *        → fuzzy token match (numbers must agree: "Sky Sports 1" never matches "Sky Sports 2").
 */
object EpgMatcher {

    private class Entry(val id: String, val country: String, val tokens: Set<String>, val nums: Set<String>)

    private class Index(
        val byIdLower: HashMap<String, String>,
        val exact: HashMap<String, String>,
        val anyKey: HashMap<String, String>,
        val tokenIdx: HashMap<String, MutableList<Int>>,
        val entries: ArrayList<Entry>
    )

    private suspend fun buildIndex(): Index? {
        val chans = Repo.db.epg().allChannels()
        if (chans.isEmpty()) return null
        val pref = Prefs.epgCountries.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        // preferred countries first so that ambiguous names resolve to the user's countries
        val sorted = chans.sortedWith(compareBy<com.zapptv.data.EpgChannel>({ val i = pref.indexOf(it.country); if (i < 0) 99 else i }, { -it.source }))
        val byId = HashMap<String, String>(sorted.size * 2)
        val exact = HashMap<String, String>(sorted.size * 2)
        val anyKey = HashMap<String, String>(sorted.size * 2)
        val tokenIdx = HashMap<String, MutableList<Int>>()
        val entries = ArrayList<Entry>(sorted.size)
        for (c in sorted) {
            byId.putIfAbsent(c.id.lowercase(), c.id)
            val keys = ArrayList<String>(3)
            if (c.nkey.isNotEmpty()) keys.add(c.nkey)
            if (c.alt.isNotEmpty()) keys.addAll(c.alt.split('|'))
            for (k in keys) {
                exact.putIfAbsent(c.country + "|" + k, c.id)
                anyKey.putIfAbsent(k, c.id)
            }
            val toks = Norm.parse(c.name).tokens.toSet()
            if (toks.isEmpty()) continue
            val e = Entry(c.id, c.country, toks, toks.filter { t -> t.all { it.isDigit() } }.toSet())
            val idx = entries.size
            entries.add(e)
            for (t in toks) tokenIdx.getOrPut(t) { ArrayList(2) }.add(idx)
        }
        return Index(byId, exact, anyKey, tokenIdx, entries)
    }

    suspend fun matchAll() {
        val idx = buildIndex() ?: return
        for (p in Repo.db.playlists().all()) match(p.id, idx)
    }

    suspend fun matchPlaylist(pid: Long) {
        val idx = buildIndex() ?: return
        match(pid, idx)
    }

    private suspend fun match(pid: Long, idx: Index) {
        val db = Repo.db
        val overrides = db.user().overrides(pid).associate { it.streamId to it.epgId }
        val catNames = db.categories().list(pid, Kind.LIVE).associate { it.catId to it.name }
        var offset = 0
        val chunk = 4000
        while (true) {
            val rows = db.live().lite(pid, chunk, offset)
            if (rows.isEmpty()) break
            val changes = ArrayList<Pair<String, String>>()
            for (r in rows) {
                val id = overrides[r.streamId] ?: resolve(r, catNames[r.categoryId].orEmpty(), idx)
                if (id != r.epgId) changes.add(r.streamId to id)
            }
            if (changes.isNotEmpty()) db.withTransaction { for ((s, e) in changes) db.live().setEpg(pid, s, e) }
            offset += rows.size
        }
    }

    private fun resolve(r: LiveLite, catName: String, idx: Index): String {
        if (r.epgChannelId.isNotEmpty()) idx.byIdLower[r.epgChannelId.lowercase()]?.let { return it }
        val p = Norm.parse(r.name, catName)
        if (p.key.isEmpty()) return ""
        if (p.country.isNotEmpty()) idx.exact[p.country + "|" + p.key]?.let { return it }
        idx.exact["|" + p.key]?.let { return it }
        // exact name in some other country only if the channel has no explicit country
        if (p.country.isEmpty()) idx.anyKey[p.key]?.let { return it }
        return fuzzy(p, idx)
    }

    private fun fuzzy(p: Norm.Parsed, idx: Index): String {
        val toks = p.tokens.toSet()
        if (toks.isEmpty()) return ""
        val nums = toks.filter { t -> t.all { it.isDigit() } }.toSet()
        val hits = HashMap<Int, Int>()
        for (t in toks) {
            val list = idx.tokenIdx[t] ?: continue
            if (list.size > 3000) continue // too common to be useful ("sport", "1"...)
            for (i in list) hits[i] = (hits[i] ?: 0) + 1
        }
        var best = ""; var bestScore = 0.0
        for ((i, inter) in hits) {
            val e = idx.entries[i]
            if (e.nums != nums) continue
            if (p.country.isNotEmpty() && e.country.isNotEmpty() && e.country != p.country) continue
            var score = 2.0 * inter / (toks.size + e.tokens.size)
            if (p.country.isNotEmpty() && e.country == p.country) score += 0.05
            if (score > bestScore) { bestScore = score; best = e.id }
        }
        return if (bestScore >= 0.8) best else ""
    }
}

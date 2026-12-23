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
        val key: String,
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
        // by the source itself, in today's order. (The number stored with a guide channel is its source's place on the day it
        // was read: channels of guides you no longer use may carry the same number, and hid a playlist's own guide.)
        val place = EpgSources.resolve().associate { it.key to it.priority }
        val bySource = chans.groupBy { it.id.substringBefore('|') }
        val used = if (place.isEmpty()) bySource.keys.sortedBy { k -> bySource.getValue(k).minOf { it.source } }
            else bySource.keys.filter { it in place }.sortedBy { place.getValue(it) }
        val out = ArrayList<SrcIndex>()
        for (k in used) out.add(index(k, bySource.getValue(k), pref))
        return out
    }

    private fun index(key: String, list: List<EpgChannel>, pref: List<String>): SrcIndex {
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
        return SrcIndex(key, byRaw, exact, anyKey, tokenIdx, entries)
    }

    // ---- remembered matches: a channel whose name / group / provider id did not change keeps its candidates,
    // as long as the guides' channel lists and your guide settings are the same. Only new or renamed channels are matched.
    /** your guide settings: when they change, every channel is matched again */
    private fun guideSettings(): String = Prefs.epgCountries + "|" + Prefs.epgSourceList.hashCode()

    private fun cacheFile(pid: Long) = java.io.File(java.io.File(Repo.appCtx.filesDir, "epgcache").apply { mkdirs() }, "match_$pid.bin")
    private class Cached(val fp: Int, val cands: Array<String>)
    /** remembered matches + the guide channel set they were made with ("" = unknown) */
    private fun loadCache(pid: Long, settings: String, idsOut: Array<String>): HashMap<String, Cached> = try {
        java.io.DataInputStream(java.io.BufferedInputStream(java.io.FileInputStream(cacheFile(pid)), 128 * 1024)).use { i ->
            val head = i.readUTF()
            // "v2|<ids>|<settings>"; older files were "<stamp>|<settings>"
            if (head.startsWith("v2|")) {
                val rest = head.removePrefix("v2|")
                idsOut[0] = rest.substringBefore('|')
                if (rest.substringAfter('|') != settings) return HashMap()
            } else if (!head.endsWith("|$settings")) return HashMap()
            val n = i.readInt(); val m = HashMap<String, Cached>(n * 2)
            repeat(n) {
                val id = i.readUTF(); val fp = i.readInt(); val k = i.readUnsignedByte()
                m[id] = Cached(fp, Array(k) { i.readUTF() })
            }
            m
        }
    } catch (_: Exception) { HashMap() }
    private fun saveCache(pid: Long, header: String, m: Map<String, Cached>) {
        try {
            val f = cacheFile(pid); val tmp = java.io.File(f.path + ".tmp")
            java.io.DataOutputStream(java.io.BufferedOutputStream(tmp.outputStream(), 128 * 1024)).use { o ->
                o.writeUTF(header); o.writeInt(m.size)
                for ((id, c) in m) { o.writeUTF(id); o.writeInt(c.fp); o.writeByte(c.cands.size); for (x in c.cands) o.writeUTF(x) }
            }
            tmp.renameTo(f)
        } catch (_: Exception) {}
    }
    private fun fingerprint(r: LiveLite, catName: String) = (r.name + "\u0001" + catName + "\u0001" + r.epgChannelId).hashCode()

    /** guide indexes are built only when at least one channel really needs matching (they are the slow part) */
    private class LazyIdx(private val build: suspend () -> List<SrcIndex>) {
        private var v: List<SrcIndex>? = null
        suspend fun get(): List<SrcIndex> = v ?: build().also { v = it }
    }

    /** Phase 1: candidates for all playlists. Each channel is linked to the first candidate that already has programmes
     *  (so the guide never disappears while an update runs). Returns every candidate id. */
    suspend fun matchAll(onProgress: ((Float) -> Unit)? = null): Set<String> {
        val idx = LazyIdx { buildIndexes() }
        val needed = HashSet<String>()
        candidates.clear()
        if (Repo.db.epg().channelCount() == 0) return needed
        val withProgs = Repo.db.epg().channelsWithProgrammes().toHashSet()
        val ids = GuideIds()
        val pls = Repo.db.playlists().all()
        val total = pls.sumOf { it.liveCount }.coerceAtLeast(1)
        var done = 0
        for (p in pls) {
            needed.addAll(match(p.id, idx, withProgs, ids) { n -> onProgress?.invoke(((done + n).toFloat() / total).coerceAtMost(1f)) })
            done += p.liveCount
        }
        return needed
    }

    /** ids of all guide channels (loaded once, only if needed) and a short fingerprint of the set */
    private class GuideIds {
        private var set: HashSet<String>? = null
        private var fp: String? = null
        suspend fun get(): HashSet<String> = set ?: Repo.db.epg().allChannelIds().toHashSet().also { set = it }
        suspend fun fingerprint(): String = fp ?: get().let { s -> var h = 0L; for (x in s) h += x.hashCode().toLong(); (s.size.toString() + "-" + java.lang.Long.toHexString(h)) }.also { fp = it }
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
            for (part in changes.chunked(1000)) {
                db.withTransaction { for ((s, e) in part) db.live().setEpg(pid, s, e) }
                kotlinx.coroutines.delay(com.zapptv.core.Bg.breather)
            }
        }
        candidates.clear()
    }

    /** After a playlist refresh, or when settings change: match using the programmes already stored. */
    suspend fun matchPlaylist(pid: Long) {
        if (CloudGuide.enabled && pid in CloudGuide.pids()) { CloudGuide.applyMapping(Repo.appCtx, pid); return }
        if (Repo.db.epg().channelCount() == 0) return
        candidates.clear()
        // the pick already prefers guides that have programmes, so no second pass is needed here
        match(pid, LazyIdx { buildIndexes() }, Repo.db.epg().channelsWithProgrammes().toHashSet(), GuideIds())
        candidates.clear()
    }

    /** "Re-Link Channels": every channel is matched from scratch next time */
    fun forgetRemembered() { java.io.File(Repo.appCtx.filesDir, "epgcache").listFiles()?.forEach { if (it.name.startsWith("match_")) it.delete() } }

    suspend fun rematchAll() {
        matchAll()
        finalizeWithProgrammes()
    }

    private suspend fun match(pid: Long, lazyIdx: LazyIdx, withProgs: Set<String>, guideIds: GuideIds, onRows: ((Int) -> Unit)? = null): Set<String> {
        // a playlist covered by the Zapp Cloud Guide is already linked by it (re-applied here after a playlist refresh)
        if (CloudGuide.enabled && pid in CloudGuide.pids()) { CloudGuide.applyMapping(Repo.appCtx, pid); return emptySet() }
        val db = Repo.db
        val overrides = db.user().overrides(pid).associate { it.streamId to it.epgId }
        val catNames = db.categories().list(pid, Kind.LIVE).associate { it.catId to it.name }
        val map = HashMap<String, Array<String>>()
        val all = HashSet<String>()
        // a playlist with a guide of its own is matched only against that guide
        val allowed = PlaylistGuide.allowedKeys(pid)
        // ("own2": matches of playlists with their own guide, remembered by an older version, are made again once)
        val settings = guideSettings() + "|" + PlaylistGuide.get(pid) + (if (allowed != null) "|own2" else "")
        val oldIds = arrayOf("")
        val cache = loadCache(pid, settings, oldIds)
        val idsNow = guideIds.fingerprint()
        // same guide channels as when the matches were made (or unknown from an older version): every remembered match holds
        val sameGuide = oldIds[0].isEmpty() || oldIds[0] == idsNow
        val present = if (sameGuide) null else guideIds.get()
        val fresh = HashMap<String, Cached>(maxOf(1024, cache.size * 2))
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
                val catName = catNames[r.categoryId].orEmpty()
                val fp = fingerprint(r, catName)
                val known = cache[r.streamId]
                // a remembered match holds while the channel is unchanged and its guide channels still exist; channels without
                // a match are only tried again when the guide got new channels
                val keep = known != null && known.fp == fp && (sameGuide || (known.cands.isNotEmpty() && known.cands.all { it in present!! }))
                val cands: Array<String> = if (keep) known!!.cands else {
                    val parsed = Norm.parse(r.name, catName)
                    val l = ArrayList<String>(3)
                    for (si in lazyIdx.get()) {
                        if (allowed != null && si.key !in allowed) continue
                        val id = resolveIn(si, r, parsed) ?: continue
                        if (id !in l) l.add(id)
                        if (l.size >= 3) break
                    }
                    l.toTypedArray()
                }
                fresh[r.streamId] = Cached(fp, cands)
                if (cands.isNotEmpty()) { map[r.streamId] = cands; all.addAll(cands) }
                // the guide that already has programmes wins right away – no channel loses its guide during an update
                val pick = cands.firstOrNull { it in withProgs } ?: cands.firstOrNull() ?: ""
                if (pick != r.epgId) changes.add(r.streamId to pick)
            }
            if (changes.isNotEmpty()) { db.withTransaction { for ((s, e) in changes) db.live().setEpg(pid, s, e) }; kotlinx.coroutines.delay(com.zapptv.core.Bg.breather) }
            offset += rows.size
            onRows?.invoke(offset)
        }
        candidates[pid] = map
        saveCache(pid, "v2|$idsNow|$settings", fresh)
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
            if (list.size > 400) continue   // words most guide channels share ("hd", "tv") say nothing and cost the most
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

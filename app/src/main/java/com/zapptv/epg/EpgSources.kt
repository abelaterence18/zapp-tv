package com.zapptv.epg

import com.zapptv.core.Prefs
import com.zapptv.data.Repo
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/**
 * Ordered list of TV Guide sources. Position 1 is the PRIMARY source, position 2 the secondary,
 * and so on: every channel takes its guide from the first source that has data for it.
 */
object EpgSources {
    const val PROVIDER = "provider"; const val PRESET = "preset"; const val URL = "url"

    data class Entry(val type: String, val value: String, val enabled: Boolean = true, val name: String = "")

    /** A concrete downloadable source. key is stable and prefixes every guide channel id. */
    data class Source(val key: String, val url: String, val country: String, val label: String, val priority: Int)

    fun list(): MutableList<Entry> {
        val raw = Prefs.epgSourceList
        if (raw.isNotEmpty()) {
            try {
                val a = JSONArray(raw)
                return MutableList(a.length()) { i ->
                    val o = a.getJSONObject(i)
                    Entry(o.optString("t"), o.optString("v"), o.optBoolean("e", true), o.optString("n"))
                }
            } catch (_: Exception) {}
        }
        // first run: migrate older settings (provider guide first, then countries, then links)
        val out = ArrayList<Entry>()
        out.add(Entry(PROVIDER, "", Prefs.epgUseProvider))
        Prefs.epgCountries.split(',').map { it.trim() }.filter { it.isNotEmpty() }.forEach { out.add(Entry(PRESET, it)) }
        try { val a = JSONArray(Prefs.epgSources); for (i in 0 until a.length()) out.add(Entry(URL, a.getString(i))) } catch (_: Exception) {}
        save(out)
        return out
    }

    fun save(list: List<Entry>) {
        val a = JSONArray()
        list.forEach { a.put(JSONObject().put("t", it.type).put("v", it.value).put("e", it.enabled).put("n", it.name)) }
        Prefs.epgSourceList = a.toString()
        // keep the country preference used by the matcher in sync
        Prefs.epgCountries = list.filter { it.type == PRESET && it.enabled && it.value.length == 2 }.joinToString(",") { it.value }
    }

    fun label(e: Entry): String = when (e.type) {
        PROVIDER -> "My provider's guide"
        PRESET -> "Free guide: " + (EpgPresets.byCode(e.value)?.name ?: e.value)
        else -> e.value.removePrefix("https://").removePrefix("http://").let { if (it.length > 48) it.take(45) + "…" else it }
    }

    /** Friendly name + detail line for lists, e.g. "Myepg guide 2" / "myepg.top  ·  …/gRUwNb4rk". */
    fun nice(e: Entry, all: List<Entry> = list()): Pair<String, String> = when (e.type) {
        PROVIDER -> (e.name.ifEmpty { "My provider's guide" }) to "Included with your playlist login"
        PRESET -> (e.name.ifEmpty { EpgPresets.byCode(e.value)?.name ?: e.value }) to "Free country guide"
        else -> {
            val host = hostOf(e.value)
            val tail = e.value.substringBefore('?').trimEnd('/').substringAfterLast('/')
            val sub = host.ifEmpty { "link" } + if (tail.isNotEmpty() && tail != host) "  ·  …/$tail" else ""
            if (e.name.isNotEmpty()) e.name to sub
            else {
                val base = host.substringBeforeLast('.').substringAfterLast('.').replaceFirstChar { it.uppercase() }.ifEmpty { "Custom" } + " guide"
                val same = all.filter { it.type == URL && it.name.isEmpty() && hostOf(it.value) == host }
                (if (same.size > 1) "$base ${same.indexOfFirst { it.value == e.value } + 1}" else base) to sub
            }
        }
    }

    private fun hostOf(u: String) = try { java.net.URI(u).host.orEmpty().removePrefix("www.") } catch (_: Exception) { "" }

    private fun short(s: String): String {
        val d = MessageDigest.getInstance("MD5").digest(s.toByteArray())
        return d.take(4).joinToString("") { String.format("%02x", it) }
    }

    /** the stable source key of a guide link (also used by playlists that have a guide link of their own) */
    fun keyForUrl(url: String) = "u" + short(url)

    /**
     * Expands the ordered list into downloadable sources: the box's TV Guide setting for the playlists that follow it,
     * plus the own guide of every playlist that has one (PlaylistGuide).
     */
    suspend fun resolve(): List<Source> {
        val out = ArrayList<Source>()
        var prio = 0
        val all = Repo.db.playlists().all()
        // playlists that follow the box's setting (in Cloud mode: those the Cloud Guide does not cover)
        val follow = all.filter { PlaylistGuide.followsBox(it.id) && !(Prefs.epgMode == Prefs.GUIDE_CLOUD && it.id in CloudGuide.pids()) }
        if (follow.isNotEmpty()) prio = boxSources(out, follow)
        out.addAll(PlaylistGuide.ownSources(prio))
        return out.distinctBy { it.url }
    }

    private fun boxSources(out: ArrayList<Source>, follow: List<com.zapptv.data.Playlist>): Int {
        var prio = 0
        // "My provider": only the guide that comes with each playlist's login
        if (Prefs.epgMode == Prefs.GUIDE_PROVIDER) {
            for (p in follow) {
                val u = Repo.providerEpgUrl(p)
                if (u.isNotEmpty()) out.add(Source("pv${p.id}", u, "", "Provider (${p.name})", prio++))
            }
            return prio
        }
        return listSources(out, follow, prio)
    }

    /** your own list of links and country guides, in your order */
    fun listSources(out: ArrayList<Source>, follow: List<com.zapptv.data.Playlist>, first: Int): Int {
        var prio = first
        for (e in list()) {
            if (!e.enabled) continue
            when (e.type) {
                PROVIDER -> for (p in follow) {
                    val u = Repo.providerEpgUrl(p)
                    if (u.isNotEmpty()) out.add(Source("pv${p.id}", u, "", "Provider (${p.name})", prio++))
                }
                PRESET -> EpgPresets.byCode(e.value)?.let { ps ->
                    ps.urls.forEachIndexed { i, u -> out.add(Source("ps${ps.code}$i", u, if (ps.code.length == 2) ps.code else "", ps.name, prio++)) }
                }
                URL -> if (e.value.startsWith("http")) out.add(Source(keyForUrl(e.value), e.value, "", label(e), prio++))
            }
        }
        return prio
    }
}

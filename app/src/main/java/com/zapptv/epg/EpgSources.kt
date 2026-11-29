package com.zapptv.epg

import com.zapptv.core.Prefs
import com.zapptv.data.Repo
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/**
 * Ordered list of TV guide sources. Position 1 is the PRIMARY source, position 2 the secondary,
 * and so on: every channel takes its guide from the first source that has data for it.
 */
object EpgSources {
    const val PROVIDER = "provider"; const val PRESET = "preset"; const val URL = "url"

    data class Entry(val type: String, val value: String, val enabled: Boolean = true)

    /** A concrete downloadable source. key is stable and prefixes every guide channel id. */
    data class Source(val key: String, val url: String, val country: String, val label: String, val priority: Int)

    fun list(): MutableList<Entry> {
        val raw = Prefs.epgSourceList
        if (raw.isNotEmpty()) {
            try {
                val a = JSONArray(raw)
                return MutableList(a.length()) { i ->
                    val o = a.getJSONObject(i)
                    Entry(o.optString("t"), o.optString("v"), o.optBoolean("e", true))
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
        list.forEach { a.put(JSONObject().put("t", it.type).put("v", it.value).put("e", it.enabled)) }
        Prefs.epgSourceList = a.toString()
        // keep the country preference used by the matcher in sync
        Prefs.epgCountries = list.filter { it.type == PRESET && it.enabled && it.value.length == 2 }.joinToString(",") { it.value }
    }

    fun label(e: Entry): String = when (e.type) {
        PROVIDER -> "My provider's guide"
        PRESET -> "Free guide: " + (EpgPresets.byCode(e.value)?.name ?: e.value)
        else -> e.value.removePrefix("https://").removePrefix("http://").let { if (it.length > 48) it.take(45) + "…" else it }
    }

    /** Friendly name + detail line for lists: "myepg.app" / "https://myepg.app/…/guide.xml.gz". */
    fun nice(e: Entry): Pair<String, String> = when (e.type) {
        PROVIDER -> "My provider's guide" to "Included with your playlist login"
        PRESET -> (EpgPresets.byCode(e.value)?.name ?: e.value) to "Free country guide (epgshare01)"
        else -> {
            val host = try { java.net.URI(e.value).host.orEmpty().removePrefix("www.") } catch (_: Exception) { "" }
            val file = e.value.substringBefore('?').substringAfterLast('/')
            (host.ifEmpty { "Custom guide" } + if (file.isNotEmpty() && file.length < 40) "  ·  $file" else "") to e.value
        }
    }

    private fun short(s: String): String {
        val d = MessageDigest.getInstance("MD5").digest(s.toByteArray())
        return d.take(4).joinToString("") { String.format("%02x", it) }
    }

    /** Expands the ordered list into downloadable sources. */
    suspend fun resolve(): List<Source> {
        val out = ArrayList<Source>()
        var prio = 0
        for (e in list()) {
            if (!e.enabled) continue
            when (e.type) {
                PROVIDER -> for (p in Repo.db.playlists().all()) {
                    val u = Repo.providerEpgUrl(p)
                    if (u.isNotEmpty()) out.add(Source("pv${p.id}", u, "", "Provider (${p.name})", prio++))
                }
                PRESET -> EpgPresets.byCode(e.value)?.let { ps ->
                    ps.urls.forEachIndexed { i, u -> out.add(Source("ps${ps.code}$i", u, if (ps.code.length == 2) ps.code else "", ps.name, prio++)) }
                }
                URL -> if (e.value.startsWith("http")) out.add(Source("u" + short(e.value), e.value, "", label(e), prio++))
            }
        }
        return out.distinctBy { it.url }
    }
}

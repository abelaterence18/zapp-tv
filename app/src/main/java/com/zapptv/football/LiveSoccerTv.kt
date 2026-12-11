package com.zapptv.football

import android.content.Context
import com.zapptv.core.Net
import com.zapptv.core.Norm
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Broadcast listings from livesoccertv.com, read on the box itself:
 *  1. the competition page gives the links of upcoming matches (/match/home-vs-away/id)
 *  2. each match page has an "International Coverage" table: one row per country with its channels
 * Results are cached for 6 hours so the site is only contacted a few times a day.
 */
object LiveSoccerTv {
    private const val BASE = "https://www.livesoccertv.com"
    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0 Safari/537.36"
    private const val TTL = 6 * 3600_000L

    private val COMP = mapOf(
        "eng.1" to "england/premier-league", "ita.1" to "italy/serie-a", "esp.1" to "spain/primera-division",
        "ger.1" to "germany/bundesliga", "fra.1" to "france/ligue-1",
        "uefa.champions" to "international/uefa-champions-league", "uefa.europa" to "international/uefa-europa-league",
        "uefa.europa.conf" to "international/uefa-europa-conference-league", "uefa.nations" to "international/uefa-nations-league",
        "fifa.world" to "international/world-cup", "uefa.euro" to "international/european-championship"
    )

    /** livesoccertv country slug -> ISO code, plus words to strip from channel names ("DAZN1 Spain" -> "DAZN1") */
    private val COUNTRY = mapOf(
        "united-kingdom" to ("GB" to listOf("uk", "united kingdom")), "england" to ("GB" to listOf("uk")),
        "scotland" to ("GB" to listOf("scotland")), "ireland-republic" to ("IE" to listOf("roi", "ireland", "irl")),
        "usa" to ("US" to listOf("usa", "us")), "canada" to ("CA" to listOf("canada")),
        "italy" to ("IT" to listOf("italia", "italy")), "spain" to ("ES" to listOf("spain", "espana", "españa")),
        "germany" to ("DE" to listOf("germany", "deutschland")), "austria" to ("AT" to listOf("austria", "osterreich")),
        "switzerland" to ("CH" to listOf("switzerland", "schweiz", "suisse")), "france" to ("FR" to listOf("france")),
        "malta" to ("MT" to listOf("malta")), "portugal" to ("PT" to listOf("portugal")),
        "netherlands" to ("NL" to listOf("netherlands", "nl")), "belgium" to ("BE" to listOf("belgium", "belgique"))
    )

    data class Listing(val country: String, val channel: String, val key: String)

    private val mem = HashMap<String, Pair<Long, String>>()
    private val gate = Semaphore(3)

    private suspend fun get(url: String): String? = withContext(Dispatchers.IO) {
        synchronized(mem) { mem[url]?.let { if (System.currentTimeMillis() - it.first < TTL) return@withContext it.second } }
        gate.withPermit {
            try {
                val req = Request.Builder().url(url).header("User-Agent", UA)
                    .header("Accept", "text/html,application/xhtml+xml").header("Accept-Language", "en-GB,en;q=0.8").build()
                Net.client.newCall(req).execute().use { r ->
                    if (!r.isSuccessful) return@withPermit null
                    val html = r.body?.string() ?: return@withPermit null
                    synchronized(mem) { mem[url] = System.currentTimeMillis() to html }
                    html
                }
            } catch (_: Exception) { null }
        }
    }

    private fun slugWords(s: String) = s.replace('-', ' ').trim()

    fun sideMatches(slug: String, aliases: List<String>): Boolean {
        val w = Norm.searchKey(slugWords(slug))
        for (a in aliases) {
            if (a == w || (a.length >= 4 && w.contains(a)) || (w.length >= 4 && a.contains(w))) return true
        }
        // token overlap on meaningful words ("bayern munchen" vs "bayern munich")
        val st = w.split(' ').filter { it.length >= 4 && it !in COMMON }.toSet()
        return aliases.any { a -> a.split(' ').any { it.length >= 4 && it !in COMMON && it in st } }
    }
    private val COMMON = setOf("united", "city", "real", "club", "sporting", "athletic", "olympique", "borussia", "inter", "racing", "town", "rovers", "wanderers", "hotspur", "albion")

    /** Finds the livesoccertv match URL for a fixture via its competition page. */
    private suspend fun matchUrl(m: Football.Match): String? {
        val comp = COMP[m.league.slug] ?: return null
        val html = get("$BASE/competitions/$comp/") ?: return null
        val re = Regex("""/match/([a-z0-9-]+?)-vs-([a-z0-9-]+)/([a-z0-9]+)""")
        for (mm in re.findAll(html)) {
            val (h, a, id) = mm.destructured
            if (sideMatches(h, m.homeAliases) && sideMatches(a, m.awayAliases)) return "$BASE/match/$h-vs-$a/$id"
        }
        return null
    }

    private val ROW = Regex("""<span class="flag ([a-z0-9-]+)">[^<]*</span></td>\s*<td[^>]*>(.*?)</td>\s*</tr>""", RegexOption.DOT_MATCHES_ALL)
    private val LINK = Regex("""<a [^>]*href="[^"]*/channels/[^"]*"[^>]*>([^<]+)</a>""")

    fun parseCoverage(html: String): List<Listing> {
        val start = html.indexOf("ichannels").takeIf { it >= 0 } ?: return emptyList()
        val end = html.indexOf("</table>", start).takeIf { it > 0 } ?: html.length
        val out = ArrayList<Listing>()
        for (row in ROW.findAll(html.substring(start, end))) {
            val (code, strip) = COUNTRY[row.groupValues[1]] ?: continue
            for (l in LINK.findAll(row.groupValues[2])) {
                listing(code, l.groupValues[1].replace("&amp;", "&").trim(), strip)?.let { out.add(it) }
            }
        }
        return out
    }

    /** Cleans a broadcaster name ("DAZN1 Spain" -> key "dazn1"); null for radio / unusable names. */
    fun listing(code: String, name: String, strip: List<String>): Listing? {
        var words = Norm.searchKey(name)
        for (s in strip) words = (" $words ").replace(" ${Norm.searchKey(s)} ", " ").trim()
        if (words.contains("radio") || words.contains("siriusxm")) return null
        val key = Norm.parse(words).key
        // very short names ("NOW") would match random channels
        return if (key.length >= 4 || key.any { it.isDigit() }) Listing(code, name, key) else null
    }

    // ---------------------------------------------------------------- disk cache per match
    private fun cacheFile(ctx: Context) = File(ctx.filesDir, "lstv.json")

    private fun loadCache(ctx: Context): JSONObject = try { JSONObject(cacheFile(ctx).readText()) } catch (_: Exception) { JSONObject() }

    /** Listings for many matches at once (parallel, cached). Map key = ESPN match id. */
    suspend fun listings(ctx: Context, matches: List<Football.Match>): Map<String, List<Listing>> = withContext(Dispatchers.IO) {
        val cache = loadCache(ctx)
        val now = System.currentTimeMillis()
        val out = HashMap<String, List<Listing>>()
        val todo = ArrayList<Football.Match>()
        for (m in matches) {
            val c = cache.optJSONObject(m.id)
            if (c != null && now - c.optLong("t") < TTL) {
                val a = c.optJSONArray("l") ?: JSONArray()
                out[m.id] = List(a.length()) { i -> a.getJSONArray(i).let { Listing(it.getString(0), it.getString(1), it.getString(2)) } }
            } else if (COMP.containsKey(m.league.slug) && m.state != "post") todo.add(m)
        }
        val fetched = coroutineScope {
            todo.map { m ->
                async {
                    val url = matchUrl(m) ?: return@async m.id to emptyList<Listing>()
                    val html = get(url) ?: return@async m.id to emptyList<Listing>()
                    m.id to parseCoverage(html)
                }
            }.awaitAll()
        }
        for ((id, l) in fetched) {
            out[id] = l
            val a = JSONArray(); l.forEach { a.put(JSONArray().put(it.country).put(it.channel).put(it.key)) }
            cache.put(id, JSONObject().put("t", now).put("l", a))
        }
        // drop stale entries
        val it = cache.keys(); val old = ArrayList<String>()
        while (it.hasNext()) { val k = it.next(); if (now - (cache.optJSONObject(k)?.optLong("t") ?: 0) > 3 * 86400_000L) old.add(k) }
        old.forEach { cache.remove(it) }
        try { cacheFile(ctx).writeText(cache.toString()) } catch (_: Exception) {}
        out
    }
}

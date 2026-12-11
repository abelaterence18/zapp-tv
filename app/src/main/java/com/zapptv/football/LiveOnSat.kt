package com.zapptv.football

import com.zapptv.core.Net
import com.zapptv.core.Norm
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.util.Calendar

/**
 * Broadcast listings from liveonsat.com league pages. Each page lists, in order:
 *   date heading → competition line → "Home v Away" → "ST: hh:mm" → one line per channel.
 * The page is turned into plain text lines (robust against layout changes) and read in that order.
 * Channel names carry their country ("DAZN 1 Italia HD", "TSN Malta 3 HD"), which gives the language order.
 */
object LiveOnSat {
    private const val BASE = "https://www.liveonsat.com/"
    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0 Safari/537.36"
    private const val TTL = 3 * 3600_000L

    val PAGES = mapOf(
        "ita.1" to "europe-italy-serie-a.php",
        "eng.1" to "uk-england-premier-league.php",
        "ger.1" to "europe-germany-bundesliga1.php",
        "esp.1" to "europe-spain-laliga.php",
        "fra.1" to "europe-france-ligue-1.php",
        "uefa.champions" to "club-uefa-champions-league.php",
        "uefa.europa" to "club-uefa-europa-league.php",
        "uefa.europa.conf" to "club-uefa-europa-conference-league.php"
    )

    /** country words that appear inside liveonsat channel names */
    private val WORDS: Map<String, String> = mapOf(
        "italia" to "IT", "italy" to "IT", "malta" to "MT", "great britain" to "GB", "uk" to "GB", "united kingdom" to "GB",
        "england" to "GB", "scotland" to "GB", "ireland" to "IE", "eire" to "IE", "usa" to "US", "canada" to "CA",
        "deutsch" to "DE", "deutschland" to "DE", "germany" to "DE", "austria" to "AT", "osterreich" to "AT",
        "schweiz" to "CH", "suisse" to "CH", "switzerland" to "CH", "espana" to "ES", "spain" to "ES", "france" to "FR",
        "portugal" to "PT", "belgium" to "BE", "belgique" to "BE", "netherlands" to "NL", "nederland" to "NL", "holland" to "NL",
        "polska" to "PL", "hrvatska" to "HR", "srbija" to "RS", "slovenija" to "SI", "bih" to "BA", "romania" to "RO", "ro" to "RO",
        "hungary" to "HU", "bulgaria" to "BG", "hellas" to "GR", "greece" to "GR", "turkiye" to "TR", "suomi" to "FI",
        "danmark" to "DK", "sverige" to "SE", "norge" to "NO", "czechia" to "CZ", "israel" to "IL", "australia" to "AU",
        "albania" to "AL", "mkd" to "MK", "ukraine" to "UA", "belarus" to "BY", "cyprus" to "CY", "arabia" to "ARB", "mena" to "ARB"
    )

    private val mem = HashMap<String, Pair<Long, List<Block>>>()

    data class Block(val home: String, val away: String, val day: Int, val month: Int, val channels: List<LiveSoccerTv.Listing>, val startMs: Long = 0)

    private val MONTHS = listOf("january", "february", "march", "april", "may", "june", "july", "august", "september", "october", "november", "december")
    private val DATE = Regex("""(?i)^(monday|tuesday|wednesday|thursday|friday|saturday|sunday),?\s+(\d{1,2})(?:st|nd|rd|th)?\s+([a-z]+)""")
    private val TITLE = Regex("""^(.{2,60}?)\s+v\s+(.{2,60})$""")
    private val ST = Regex("""^ST:\s*\d{1,2}:\d{2}""")
    private val HEADER = Regex("""(?i)\s-\s.*(week|round|matchday|group|phase|final|leg|day)""")

    private fun toLines(html: String): List<String> {
        val noScript = html.replace(Regex("""(?is)<(script|style)[^>]*>.*?</\1>"""), "\n")
        val text = noScript.replace(Regex("""<[^>]+>"""), "\n")
            .replace("&nbsp;", " ").replace("&amp;", "&").replace("&#39;", "'").replace("&quot;", "\"")
        return text.lines().map { it.replace(Regex("""\s+"""), " ").trim() }.filter { it.isNotEmpty() }
    }

    // Real page structure (checked on the live site): the fixture is <div class = fLeft ...>Home v Away</div>,
    // the kick-off is data-timestamp="epoch seconds", each channel is <a class = chan_live_xxx ...>Name</a>.
    // Their onmouseover attributes contain raw '<' and '>' so they are removed first.
    private val ON_ATTR = Regex("""\son\w+\s*=\s*"[^"]*"""")
    private val FIX = Regex("""<div class\s*=\s*"?fLeft"?[^>]*>([^<]{2,80}?\s+v\s+[^<]{2,80})</div>""")
    private val TS = Regex("""data-timestamp="(\d+)"""")
    private val CHAN = Regex("""<a [^>]*class\s*=\s*"?chan_live[^\s">]*"?[^>]*>([^<]+)</a>""")

    fun parse(html: String): List<Block> {
        val h = html.replace(ON_ATTR, "")
        val fixes = FIX.findAll(h).toList()
        if (fixes.isEmpty()) return parseText(html)
        val out = ArrayList<Block>()
        val cal = Calendar.getInstance()
        for ((i, f) in fixes.withIndex()) {
            val end = if (i + 1 < fixes.size) fixes[i + 1].range.first else minOf(h.length, f.range.last + 200_000)
            val seg = h.substring(f.range.first, end)
            val tm = TITLE.find(f.groupValues[1].replace("&amp;", "&").replace(Regex("""\s+"""), " ").trim()) ?: continue
            val ts = TS.find(seg)?.groupValues?.get(1)?.toLongOrNull()?.let { it * 1000 } ?: 0L
            val chans = CHAN.findAll(seg).mapNotNull { listing(it.groupValues[1].replace("&nbsp;", " ").replace("&amp;", "&").trim()) }
                .distinctBy { it.country + it.key }.toList()
            if (ts > 0) cal.timeInMillis = ts
            out.add(Block(tm.groupValues[1].trim(), tm.groupValues[2].trim(), if (ts > 0) cal.get(Calendar.DAY_OF_MONTH) else 0,
                if (ts > 0) cal.get(Calendar.MONTH) + 1 else 0, chans, ts))
        }
        return out
    }

    /** Fallback when the markup changes: read the page as plain text lines. */
    fun parseText(html: String): List<Block> {
        val lines = toLines(html)
        val out = ArrayList<Block>()
        var day = 0; var month = 0
        val stIdx = lines.indices.filter { ST.containsMatchIn(lines[it]) }
        // remember the date heading in force at every line
        val dayAt = IntArray(lines.size); val monAt = IntArray(lines.size)
        for (i in lines.indices) {
            DATE.find(lines[i])?.let { m -> day = m.groupValues[2].toInt(); month = MONTHS.indexOf(m.groupValues[3].lowercase()) + 1 }
            dayAt[i] = day; monAt[i] = month
        }
        for ((n, si) in stIdx.withIndex()) {
            // the team line is the nearest "X v Y" line above the start time
            var ti = si - 1
            while (ti >= 0 && si - ti <= 4 && !TITLE.matches(lines[ti])) ti--
            if (ti < 0 || si - ti > 4) continue
            val tm = TITLE.find(lines[ti]) ?: continue
            // channels run until the next block's team line
            var end = if (n + 1 < stIdx.size) stIdx[n + 1] - 1 else minOf(lines.size, si + 120)
            while (end > si && n + 1 < stIdx.size && !TITLE.matches(lines[end])) end--
            if (n + 1 < stIdx.size && end <= si) end = stIdx[n + 1] - 1
            val chans = ArrayList<LiveSoccerTv.Listing>()
            for (k in si + 1 until minOf(end, si + 120)) {
                val l = lines[k]
                if (DATE.containsMatchIn(l) || HEADER.containsMatchIn(l) || l.length > 70 || l.contains("liveonsat", true) || l.contains("©")) continue
                listing(l)?.let { chans.add(it) }
            }
            out.add(Block(tm.groupValues[1].trim(), tm.groupValues[2].trim(), dayAt[si], monAt[si], chans.distinctBy { it.country + it.key }))
        }
        return out
    }

    /** "DAZN 1 Italia HD" -> (IT, dazn1); "TSN Malta 3 HD" -> (MT, tsn3); null when unusable. */
    fun listing(raw: String): LiveSoccerTv.Listing? {
        val name = raw.replace(Regex("""\(.*?\)|\[.*?]"""), " ").replace(Regex("""[^\p{L}\p{N}+&!'. -]"""), " ").replace(Regex("""\s+"""), " ").trim()
        if (name.length < 2) return null
        val words = " " + Norm.searchKey(name) + " "
        if (words.contains(" radio ") || words.contains(" streaming ")) return null
        var code = ""; var found = ""
        for ((w, c) in WORDS) {
            if (words.contains(" $w ") && w.length > found.length) { code = c; found = w }
        }
        val listing = LiveSoccerTv.listing(code, name, if (found.isNotEmpty()) listOf(found) else emptyList()) ?: return null
        // names without a country must be specific enough to avoid false matches
        if (code.isEmpty() && listing.key.length < 6) return null
        return listing
    }

    private suspend fun page(file: String): List<Block> = withContext(Dispatchers.IO) {
        synchronized(mem) { mem[file]?.let { if (System.currentTimeMillis() - it.first < TTL) return@withContext it.second } }
        try {
            val req = Request.Builder().url(BASE + file).header("User-Agent", UA).header("Accept-Language", "en-GB,en;q=0.8").build()
            val html = Net.client.newCall(req).execute().use { r -> if (r.isSuccessful) r.body?.string() else null } ?: return@withContext emptyList()
            val blocks = parse(html)
            synchronized(mem) { mem[file] = System.currentTimeMillis() to blocks }
            blocks
        } catch (_: Exception) { emptyList() }
    }

    suspend fun listings(matches: List<Football.Match>): Map<String, List<LiveSoccerTv.Listing>> {
        val files = matches.mapNotNull { PAGES[it.league.slug] }.distinct()
        val pages = coroutineScope { files.map { f -> async { f to page(f) } }.awaitAll() }.toMap()
        val out = HashMap<String, List<LiveSoccerTv.Listing>>()
        for (m in matches) {
            val blocks = pages[PAGES[m.league.slug] ?: continue] ?: continue
            val cal = Calendar.getInstance().apply { timeInMillis = m.kickoff }
            val b = blocks.firstOrNull { b ->
                LiveSoccerTv.sideMatches(b.home, m.homeAliases) && LiveSoccerTv.sideMatches(b.away, m.awayAliases) &&
                    (if (b.startMs > 0) Math.abs(b.startMs - m.kickoff) < 6 * 3600_000L
                     else b.day == 0 || Math.abs(b.day - cal.get(Calendar.DAY_OF_MONTH)) <= 1 || b.month != cal.get(Calendar.MONTH) + 1)
            } ?: continue
            if (b.channels.isNotEmpty()) out[m.id] = b.channels
        }
        return out
    }
}

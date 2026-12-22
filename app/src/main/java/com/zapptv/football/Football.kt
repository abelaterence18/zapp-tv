package com.zapptv.football

import android.content.Context
import com.zapptv.BuildConfig
import com.zapptv.core.Net
import com.zapptv.core.Norm
import com.zapptv.core.Prefs
import com.zapptv.data.FootballPin
import com.zapptv.data.Kind
import com.zapptv.data.LiveChannel
import com.zapptv.data.Playlist
import com.zapptv.data.Repo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/**
 * Football fixtures (ESPN public scoreboard feed, no key needed) + automatic channel finding:
 *   1. a channel you pinned for that match
 *   2. TV Guide confirmation: a programme on one of your channels at kick-off mentioning the teams
 *   3. known rights holders for your countries (assets/rights.json, auto-updated from GitHub)
 *   4. broadcaster names reported by the feed
 */
object Football {

    data class League(val slug: String, val name: String, val short: String)

    val LEAGUES = listOf(
        League("eng.1", "Premier League", "EPL"),
        League("ita.1", "Serie A", "Serie A"),
        League("esp.1", "LaLiga", "LaLiga"),
        League("ger.1", "Bundesliga", "Bundesliga"),
        League("fra.1", "Ligue 1", "Ligue 1"),
        League("uefa.champions", "UEFA Champions League", "UCL"),
        League("uefa.europa", "UEFA Europa League", "UEL"),
        League("uefa.europa.conf", "UEFA Conference League", "UECL"),
        League("fifa.world", "FIFA World Cup", "World Cup"),
        League("uefa.euro", "UEFA EURO", "EURO"),
        League("uefa.nations", "UEFA Nations League", "Nations L."),
        League("fifa.worldq.uefa", "World Cup Qualifiers (UEFA)", "WC Qual."),
        League("uefa.euroq", "EURO Qualifiers", "EURO Qual."),
        League("fifa.friendly", "International Friendlies", "Friendlies"),
        League("caf.nations", "Africa Cup of Nations", "AFCON"),
        League("conmebol.america", "Copa América", "Copa Am."),
        League("fifa.cwc", "FIFA Club World Cup", "Club WC")
    )

    data class Match(
        val id: String, val league: League, val kickoff: Long,
        val home: String, val away: String, val homeLogo: String, val awayLogo: String,
        val homeAliases: List<String>, val awayAliases: List<String>,
        val state: String, val detail: String, val homeScore: String, val awayScore: String,
        val broadcasters: List<String>
    )

    data class Hit(val ch: LiveChannel, val kind: Int, val label: String) {
        companion object { const val PINNED = 0; const val EPG_BOTH = 1; const val LSTV = 2; const val EPG_ONE = 3; const val RIGHTS = 4; const val FEED = 5 }
    }

    private var cache: Pair<Long, List<Match>>? = null
    private var cacheKey = ""

    // ------------------------------------------------------------------ fixtures
    suspend fun fixtures(fromMs: Long, days: Int, force: Boolean = false): List<Match> = withContext(Dispatchers.IO) {
        val key = "$fromMs-$days"
        val c = cache
        if (!force && c != null && cacheKey == key && System.currentTimeMillis() - c.first < 5 * 60_000) return@withContext c.second
        val fmt = SimpleDateFormat("yyyyMMdd", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        // ESPN rejects date ranges ("Failed to get events endpoint"): ask one UTC day at a time
        val dates = (0..days).map { fmt.format(fromMs + it * 86400_000L) }.distinct()
        val enabled = enabledLeagues()
        val gate = kotlinx.coroutines.sync.Semaphore(6)
        val all = coroutineScope {
            enabled.flatMap { lg -> dates.map { d -> lg to d } }.map { (lg, d) ->
                async {
                    gate.acquire()
                    try { parse(lg, Net.getString("https://site.api.espn.com/apis/site/v2/sports/soccer/${lg.slug}/scoreboard?dates=$d")) }
                    catch (e: Exception) { emptyList() }
                    finally { gate.release() }
                }
            }.awaitAll().flatten()
        }
        val to = fromMs + days * 86400_000L
        val list = all.filter { it.kickoff in fromMs until to }.distinctBy { it.id }.sortedWith(compareBy<Match>({ it.kickoff }, { LEAGUES.indexOf(it.league) }))
        cache = System.currentTimeMillis() to list
        cacheKey = key
        list
    }

    fun enabledLeagues(): List<League> {
        val off = Prefs.footballLeagues.split(',').filter { it.isNotEmpty() }.toSet()
        return LEAGUES.filter { it.slug !in off }
    }

    private fun parseIso(s: String): Long {
        val patterns = listOf("yyyy-MM-dd'T'HH:mm'Z'", "yyyy-MM-dd'T'HH:mm:ss'Z'", "yyyy-MM-dd'T'HH:mmXXX")
        for (p in patterns) {
            try {
                val f = SimpleDateFormat(p, Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
                return f.parse(s)?.time ?: continue
            } catch (_: Exception) {}
        }
        return 0
    }

    private fun parse(lg: League, json: String): List<Match> {
        val out = ArrayList<Match>()
        val events = JSONObject(json).optJSONArray("events") ?: return out
        for (i in 0 until events.length()) {
            val e = events.getJSONObject(i)
            val comp = e.optJSONArray("competitions")?.optJSONObject(0) ?: continue
            val teams = comp.optJSONArray("competitors") ?: continue
            var home: JSONObject? = null; var away: JSONObject? = null
            for (t in 0 until teams.length()) {
                val o = teams.getJSONObject(t)
                if (o.optString("homeAway") == "home") home = o else away = o
            }
            if (home == null || away == null) continue
            val ht = home.optJSONObject("team") ?: continue
            val at = away.optJSONObject("team") ?: continue
            val st = (comp.optJSONObject("status") ?: e.optJSONObject("status"))?.optJSONObject("type")
            val bc = LinkedHashSet<String>()
            comp.optJSONArray("broadcasts")?.let { a ->
                for (b in 0 until a.length()) a.getJSONObject(b).optJSONArray("names")?.let { n -> for (k in 0 until n.length()) bc.add(n.getString(k)) }
            }
            comp.optJSONArray("geoBroadcasts")?.let { a ->
                for (b in 0 until a.length()) a.getJSONObject(b).optJSONObject("media")?.optString("shortName")?.takeIf { it.isNotEmpty() }?.let { bc.add(it) }
            }
            out.add(
                Match(
                    e.optString("id"), lg, parseIso(e.optString("date")),
                    ht.optString("displayName"), at.optString("displayName"), ht.optString("logo"), at.optString("logo"),
                    aliases(ht), aliases(at),
                    st?.optString("state") ?: "pre", st?.optString("shortDetail") ?: "",
                    home.optString("score"), away.optString("score"), bc.toList()
                )
            )
        }
        return out
    }

    // ------------------------------------------------------------------ team aliases (multi-language EPG titles)
    private val STOP = setOf("fc", "afc", "cf", "ac", "as", "ss", "sc", "ssc", "us", "calcio", "club", "the", "de", "cd", "rc", "sv", "vfb", "vfl", "tsg", "fk", "sk", "osc", "ogc", "1", "04", "05", "1899", "1909", "1913", "1846")
    private val EXTRA = mapOf(
        "internazionale" to listOf("inter"), "inter milan" to listOf("inter"), "ac milan" to listOf("milan"),
        "manchester united" to listOf("man utd", "man united", "manchester utd"), "manchester city" to listOf("man city"),
        "tottenham hotspur" to listOf("tottenham", "spurs"), "wolverhampton wanderers" to listOf("wolves", "wolverhampton"),
        "brighton and hove albion" to listOf("brighton"), "nottingham forest" to listOf("nottm forest", "forest", "nottingham"),
        "west ham united" to listOf("west ham"), "newcastle united" to listOf("newcastle"), "leeds united" to listOf("leeds"),
        "afc bournemouth" to listOf("bournemouth"), "crystal palace" to listOf("palace"), "sheffield united" to listOf("sheff utd"),
        "paris saint germain" to listOf("psg", "paris sg", "paris"), "bayern munich" to listOf("bayern", "bayern monaco", "bayern munchen"),
        "borussia dortmund" to listOf("dortmund", "bvb"), "borussia monchengladbach" to listOf("gladbach", "monchengladbach"),
        "bayer leverkusen" to listOf("leverkusen"), "rb leipzig" to listOf("leipzig", "lipsia"), "eintracht frankfurt" to listOf("frankfurt", "francoforte"),
        "atletico madrid" to listOf("atletico", "atletico de madrid"), "athletic club" to listOf("athletic bilbao", "athletic"),
        "barcelona" to listOf("barca", "barcellona"), "sevilla" to listOf("siviglia"), "real sociedad" to listOf("sociedad"),
        "juventus" to listOf("juve"), "as roma" to listOf("roma"), "lazio" to listOf("lazio"), "napoli" to listOf("napoli"),
        "olympique de marseille" to listOf("marseille", "marsiglia", "om"), "marseille" to listOf("marsiglia"),
        "olympique lyonnais" to listOf("lyon", "lione", "ol"), "lyon" to listOf("lione"), "monaco" to listOf("as monaco"),
        "sporting cp" to listOf("sporting", "sporting lisbon", "sporting lisbona"), "fc porto" to listOf("porto"), "benfica" to listOf("benfica"),
        "psv eindhoven" to listOf("psv"), "ajax amsterdam" to listOf("ajax"), "club brugge" to listOf("bruges", "brugge"),
        "england" to listOf("inghilterra", "inglaterra"), "france" to listOf("francia", "frankreich"), "germany" to listOf("germania", "alemania", "deutschland", "allemagne"),
        "spain" to listOf("spagna", "espana", "spanien", "espagne"), "italy" to listOf("italia", "italien", "italie"),
        "netherlands" to listOf("olanda", "holland", "paesi bassi", "niederlande", "pays bas"), "portugal" to listOf("portogallo"),
        "belgium" to listOf("belgio", "belgica", "belgien", "belgique"), "croatia" to listOf("croazia", "croacia", "kroatien"),
        "switzerland" to listOf("svizzera", "suiza", "schweiz", "suisse"), "scotland" to listOf("scozia", "escocia", "schottland"),
        "wales" to listOf("galles", "gales"), "republic of ireland" to listOf("ireland", "irlanda", "irland"),
        "northern ireland" to listOf("irlanda del nord", "nordirland"), "norway" to listOf("norvegia", "noruega", "norwegen"),
        "sweden" to listOf("svezia", "suecia", "schweden"), "denmark" to listOf("danimarca", "dinamarca", "danemark"),
        "poland" to listOf("polonia", "polen", "pologne"), "turkey" to listOf("turchia", "turquia", "turkei", "turkiye"),
        "greece" to listOf("grecia", "griechenland"), "austria" to listOf("osterreich", "autriche"), "czechia" to listOf("repubblica ceca", "czech republic"),
        "serbia" to listOf("serbien"), "hungary" to listOf("ungheria", "hungria", "ungarn"), "ukraine" to listOf("ucraina", "ucrania"),
        "brazil" to listOf("brasile", "brasil", "bresil"), "argentina" to listOf("argentinien"), "united states" to listOf("usa", "stati uniti"),
        "mexico" to listOf("messico"), "morocco" to listOf("marocco", "marruecos", "maroc"), "japan" to listOf("giappone")
    )

    private fun aliases(team: JSONObject): List<String> {
        val raw = listOf(team.optString("displayName"), team.optString("shortDisplayName"), team.optString("name"), team.optString("location"))
        val out = LinkedHashSet<String>()
        for (r in raw) {
            if (r.isBlank()) continue
            val k = Norm.searchKey(r)
            out.add(k)
            val stripped = k.split(' ').filter { it !in STOP }.joinToString(" ")
            if (stripped.length >= 3) out.add(stripped)
            EXTRA[k]?.let { out.addAll(it) }
            EXTRA[stripped]?.let { out.addAll(it) }
        }
        return out.filter { it.length >= 3 }
    }

    // ------------------------------------------------------------------ rights table
    private var rights: JSONObject? = null

    fun loadRights(ctx: Context): JSONObject {
        rights?.let { return it }
        val bundled = ctx.assets.open("rights.json").bufferedReader().use { it.readText() }
        var o = JSONObject(bundled)
        val remote = Prefs.rightsJson
        if (remote.isNotEmpty()) try {
            val r = JSONObject(remote)
            if (r.optInt("version") >= o.optInt("version")) o = r
        } catch (_: Exception) {}
        rights = o
        return o
    }

    /** Pull the latest rights table from your GitHub repo (at most once a day). */
    suspend fun refreshRights() = withContext(Dispatchers.IO) {
        if (System.currentTimeMillis() - Prefs.rightsChecked < 86400_000L) return@withContext
        try {
            val txt = Net.getString("https://raw.githubusercontent.com/${BuildConfig.REPO_SLUG}/main/app/src/main/assets/rights.json")
            JSONObject(txt) // validate
            Prefs.rightsJson = txt
            rights = null
        } catch (_: Exception) {}
        Prefs.rightsChecked = System.currentTimeMillis()
    }

    private fun rightsKey(r: JSONObject, slug: String): String {
        val groups = r.optJSONObject("groups") ?: return slug
        val it = groups.keys()
        while (it.hasNext()) {
            val g = it.next()
            val arr = groups.optJSONArray(g) ?: continue
            for (i in 0 until arr.length()) if (arr.getString(i) == slug) return g
        }
        return slug
    }

    private fun likePattern(p: String): String = "%" + Norm.searchKey(p).replace("sport", "sport%") + "%"

    // ------------------------------------------------------------------ channel finding
    suspend fun findChannels(ctx: Context, pl: Playlist, matches: List<Match>): Map<String, List<Hit>> = withContext(Dispatchers.IO) {
        val db = Repo.db
        val result = HashMap<String, MutableList<Hit>>()
        val pins = db.user().pins().filter { it.playlistId == pl.id }.associateBy { it.matchKey }
        val catNames = db.categories().list(pl.id, Kind.LIVE).associate { it.catId to it.name }
        val userCountries = Prefs.footballCountries.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        val r = loadRights(ctx)
        val rightsObj = r.optJSONObject("rights")
        val epgByKickoff = HashMap<Long, List<com.zapptv.data.EpgProgramme>>()
        val chCache = HashMap<String, List<LiveChannel>>()
        val site: Map<String, List<LiveSoccerTv.Listing>> = if (Prefs.useLstv) try { LiveSoccerTv.listings(ctx, matches) } catch (_: Exception) { emptyMap() } else emptyMap()
        val api: Map<String, List<LiveSoccerTv.Listing>> = try { SportsDbTv.listings(matches) } catch (_: Exception) { emptyMap() }
        val los: Map<String, List<LiveSoccerTv.Listing>> = if (Prefs.useLiveOnSat) try { LiveOnSat.listings(matches) } catch (_: Exception) { emptyMap() } else emptyMap()
        // LiveOnSat first (free, complete), then the paid API, then LiveSoccerTV
        val lstv: Map<String, List<LiveSoccerTv.Listing>> = (los.keys + site.keys + api.keys).associateWith { k ->
            (los[k].orEmpty() + api[k].orEmpty() + site[k].orEmpty()).distinctBy { it.country + it.key }
        }
        val keyIdx = if (lstv.values.any { it.isNotEmpty() }) keyIndex(pl, catNames) else HashMap()
        val patternCache = HashMap<String, List<LiveChannel>>()

        for (m in matches) {
            val countries = languageOrder(m.league.slug, userCountries)
            val hits = ArrayList<Hit>()
            val seen = HashSet<String>()
            fun add(ch: LiveChannel, kind: Int, label: String) { if (seen.add(ch.streamId)) hits.add(Hit(ch, kind, label)) }

            pins[m.id]?.let { pin -> db.live().get(pl.id, pin.streamId)?.let { add(it, Hit.PINNED, "Pinned") } }

            // --- TV Guide confirmation
            val progs = epgByKickoff.getOrPut(m.kickoff) {
                com.zapptv.epg.GuideStore.startingBetween(m.kickoff - 40 * 60_000L, m.kickoff + 20 * 60_000L, m.kickoff + 30 * 60_000L)
            }
            val both = ArrayList<String>(); val one = ArrayList<String>()
            for (p in progs) {
                val t = " " + Norm.searchKey(p.title + " " + p.descr.take(160)) + " "
                val h = m.homeAliases.any { t.contains(" $it ") }
                val a = m.awayAliases.any { t.contains(" $it ") }
                if (h && a) both.add(p.channelId)
                else if ((h || a) && Norm.searchKey(p.title).let { tt -> m.homeAliases.any { tt.contains(it) } || m.awayAliases.any { tt.contains(it) } }) one.add(p.channelId)
            }
            if (both.isNotEmpty()) {
                val key = both.distinct().sorted().joinToString(",")
                val chans = chCache.getOrPut(key) { db.live().byEpgIds(pl.id, both.distinct()) }
                sortByCountry(chans, catNames, countries).forEach { add(it, Hit.EPG_BOTH, "TV Guide ✓") }
            }
            if (one.isNotEmpty() && hits.size < 6) {
                val key = one.distinct().sorted().joinToString(",")
                val chans = chCache.getOrPut(key) { db.live().byEpgIds(pl.id, one.distinct()) }
                sortByCountry(chans, catNames, countries).take(4).forEach { add(it, Hit.EPG_ONE, "TV Guide") }
            }

            // --- LiveSoccerTV listings (per country, in language order)
            var lstvFound = false
            lstv[m.id]?.let { ls ->
                // listings without a country in the name (e.g. "Ziggo Sport 5") come last
                for (cc in countries + "") {
                    for (l in ls) {
                        if (l.country != cc) continue
                        val cands = keyIdx[l.key]?.filter { cc.isEmpty() || it.second == cc || it.second.isEmpty() }?.take(2) ?: continue
                        for ((sid, _) in cands) db.live().get(pl.id, sid)?.let { add(it, Hit.LSTV, "${l.channel} ($cc)"); lstvFound = true }
                    }
                }
            }

            // --- rights holders (only when the listings found nothing)
            if (!lstvFound && rightsObj != null && hits.size < 8) {
                val comp = rightsObj.optJSONObject(rightsKey(r, m.league.slug))
                if (comp != null) {
                    for (cc in countries) {
                        val pats = comp.optJSONArray(cc) ?: continue
                        var perCountry = 0
                        for (i in 0 until pats.length()) {
                            if (perCountry >= 3) break
                            val pat = pats.getString(i)
                            val found = patternCache.getOrPut("$cc|$pat") {
                                db.live().search(pl.id, likePattern(pat), 25).filter { ch ->
                                    val c = Norm.splitCountry(ch.name, catNames[ch.categoryId].orEmpty()).first
                                    c.isEmpty() || c == cc || (cc == "GB" && c == "IE")
                                }
                            }
                            for (ch in found.take(2)) { add(ch, Hit.RIGHTS, cc); perCountry++ }
                        }
                    }
                }
            }

            // --- broadcaster names from the feed
            if (hits.size < 8) {
                for (b in m.broadcasters.take(3)) {
                    val found = patternCache.getOrPut("feed|$b") { db.live().search(pl.id, likePattern(b), 3) }
                    found.take(1).forEach { add(it, Hit.FEED, b) }
                }
            }
            // English-language channels first, then the native language (Serie A: Italian first, then English)
            val pinned = hits.filter { it.kind == Hit.PINNED }
            val rest = hits.filter { it.kind != Hit.PINNED }.sortedWith(compareBy<Hit>({ rankOf(it.ch, catNames, countries) }, { it.kind }))
            result[m.id] = (pinned + rest).take(10).toMutableList()
        }
        result
    }

    private var keyIdxCache: Pair<String, HashMap<String, MutableList<Pair<String, String>>>>? = null

    /** normalised channel name -> (streamId, country) for the whole playlist, built once per playlist update */
    private suspend fun keyIndex(pl: Playlist, catNames: Map<String, String>): HashMap<String, MutableList<Pair<String, String>>> {
        val stamp = "${pl.id}:${pl.lastUpdated}"
        keyIdxCache?.let { if (it.first == stamp) return it.second }
        val map = HashMap<String, MutableList<Pair<String, String>>>()
        var offset = 0
        while (true) {
            val rows = Repo.db.live().lite(pl.id, 5000, offset)
            if (rows.isEmpty()) break
            for (r in rows) {
                val p = Norm.parse(r.name, catNames[r.categoryId].orEmpty())
                if (p.key.isNotEmpty()) map.getOrPut(p.key) { ArrayList(2) }.add(r.streamId to p.country)
            }
            offset += rows.size
        }
        keyIdxCache = stamp to map
        return map
    }

    /** Country order per competition: English first then native language; Serie A Italian first then English. */
    fun languageOrder(slug: String, user: List<String>): List<String> {
        val base = when (slug) {
            "eng.1" -> listOf("GB", "IE", "US")
            "esp.1" -> listOf("GB", "IE", "US", "ES")
            "ger.1" -> listOf("GB", "IE", "US", "DE", "AT", "CH")
            "fra.1" -> listOf("GB", "IE", "US", "FR")
            "ita.1" -> listOf("IT", "GB", "IE", "US")
            else -> listOf("GB", "IE")
        }
        return (base + user + listOf("US")).distinct()
    }

    private fun rankOf(ch: LiveChannel, catNames: Map<String, String>, order: List<String>): Int {
        val c = Norm.splitCountry(ch.name, catNames[ch.categoryId].orEmpty()).first
        val i = order.indexOf(c)
        return if (i < 0) 50 else i
    }

    private fun sortByCountry(list: List<LiveChannel>, catNames: Map<String, String>, countries: List<String>): List<LiveChannel> =
        list.sortedBy { ch ->
            val c = Norm.splitCountry(ch.name, catNames[ch.categoryId].orEmpty()).first
            val i = countries.indexOf(c)
            if (i < 0) 50 else i
        }

    suspend fun pin(m: Match, pl: Playlist, ch: LiveChannel) {
        Repo.db.user().putPin(FootballPin(m.id, pl.id, ch.streamId, ch.name))
    }

    /** Start of the "football weekend": today if Fri–Mon, else the coming Friday. */
    fun weekendStart(): Long {
        val c = Calendar.getInstance()
        c.set(Calendar.HOUR_OF_DAY, 0); c.set(Calendar.MINUTE, 0); c.set(Calendar.SECOND, 0); c.set(Calendar.MILLISECOND, 0)
        when (c.get(Calendar.DAY_OF_WEEK)) {
            Calendar.TUESDAY -> c.add(Calendar.DAY_OF_MONTH, 3)
            Calendar.WEDNESDAY -> c.add(Calendar.DAY_OF_MONTH, 2)
            Calendar.THURSDAY -> c.add(Calendar.DAY_OF_MONTH, 1)
        }
        return c.timeInMillis
    }

    fun todayStart(): Long = Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }.timeInMillis
}

package com.zapptv.football

import com.zapptv.core.Net
import com.zapptv.core.Norm
import com.zapptv.core.Prefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Live TV listings from TheSportsDB (premium key, about $9/month): one request per day returns every
 * televised football match with channel and country. Matched to the ESPN fixtures by team names.
 */
object SportsDbTv {
    private val cache = HashMap<String, Pair<Long, List<JSONObject>>>()

    fun configured() = Prefs.tsdbKey.isNotBlank()

    private suspend fun day(date: String): List<JSONObject> = withContext(Dispatchers.IO) {
        synchronized(cache) { cache[date]?.let { if (System.currentTimeMillis() - it.first < 3 * 3600_000L) return@withContext it.second } }
        val key = URLEncoder.encode(Prefs.tsdbKey.trim(), "UTF-8")
        val txt = Net.getString("https://www.thesportsdb.com/api/v1/json/$key/eventstv.php?d=$date&s=Soccer")
        val o = JSONObject(txt.ifBlank { "{}" })
        val arr: JSONArray = o.optJSONArray("tvevents") ?: o.optJSONArray("tvevent") ?: o.optJSONArray("events") ?: JSONArray()
        val list = List(arr.length()) { arr.getJSONObject(it) }
        synchronized(cache) { cache[date] = System.currentTimeMillis() to list }
        list
    }

    /** Quick check for Settings: number of TV listings today, or an error message. */
    suspend fun test(): String = try {
        val d = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date())
        "OK – ${day(d).size} football TV listings today"
    } catch (e: Exception) { "Failed: ${e.message}" }

    suspend fun listings(matches: List<Football.Match>): Map<String, List<LiveSoccerTv.Listing>> {
        if (!configured() || matches.isEmpty()) return emptyMap()
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        val byDate = HashMap<String, List<JSONObject>>()
        for (d in matches.map { fmt.format(Date(it.kickoff)) }.distinct()) {
            byDate[d] = try { day(d) } catch (_: Exception) { emptyList() }
        }
        val out = HashMap<String, List<LiveSoccerTv.Listing>>()
        for (m in matches) {
            val events = byDate[fmt.format(Date(m.kickoff))].orEmpty()
            val res = ArrayList<LiveSoccerTv.Listing>()
            for (e in events) {
                val title = e.optString("strEvent")
                val parts = title.split(Regex("""\s+(?:vs\.?|v|-)\s+""", RegexOption.IGNORE_CASE), limit = 2)
                if (parts.size != 2) continue
                if (!LiveSoccerTv.sideMatches(parts[0], m.homeAliases) || !LiveSoccerTv.sideMatches(parts[1], m.awayAliases)) continue
                val countryName = e.optString("strCountry")
                val code = Norm.COUNTRY[Norm.stripAccents(countryName).lowercase().trim()] ?: continue
                val channel = e.optString("strChannel").trim()
                if (channel.isEmpty()) continue
                LiveSoccerTv.listing(code, channel, listOf(countryName))?.let { res.add(it) }
            }
            if (res.isNotEmpty()) out[m.id] = res.distinctBy { it.country + it.key }
        }
        return out
    }
}

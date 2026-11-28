package com.zapptv.epg

import android.content.Context
import android.util.Xml
import androidx.room.withTransaction
import com.zapptv.core.Norm
import com.zapptv.core.Prefs
import com.zapptv.data.EpgChannel
import com.zapptv.data.EpgProgramme
import com.zapptv.data.Repo
import com.zapptv.core.Net
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.xmlpull.v1.XmlPullParser
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.util.zip.GZIPInputStream

data class EpgState(val running: Boolean = false, val stage: String = "", val error: String = "", val finishedAt: Long = 0)

/**
 * XMLTV importer.
 *  1. downloads every source (provider xmltv.php, custom URLs, country presets)
 *  2. reads only the <channel> section of each and stores channel names
 *  3. auto-matches every playlist channel to an EPG channel (name + country aware)
 *  4. reads <programme> entries, keeping only matched channels in a rolling time window
 * Step 4's filter keeps the database small even with "all countries" guides.
 */
object EpgImporter {
    private val _state = MutableStateFlow(EpgState())
    val state: StateFlow<EpgState> = _state
    private val lock = Mutex()

    data class Source(val url: String, val country: String, val label: String)

    fun customSources(): MutableList<String> {
        val out = ArrayList<String>()
        try { val a = JSONArray(Prefs.epgSources); for (i in 0 until a.length()) out.add(a.getString(i)) } catch (_: Exception) {}
        return out
    }

    fun saveCustomSources(list: List<String>) { Prefs.epgSources = JSONArray(list).toString() }

    suspend fun sources(): List<Source> {
        val out = ArrayList<Source>()
        val countries = Prefs.epgCountries.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        for (c in countries) EpgPresets.byCode(c)?.let { p -> p.urls.forEach { out.add(Source(it, if (c.length == 2) c else "", p.name)) } }
        for (u in customSources()) out.add(Source(u, "", "Custom"))
        if (Prefs.epgUseProvider) {
            for (p in Repo.db.playlists().all()) {
                val u = Repo.providerEpgUrl(p)
                if (u.isNotEmpty()) out.add(Source(u, "", p.name))
            }
        }
        return out.distinctBy { it.url }
    }

    private fun open(f: File): InputStream {
        val bis = BufferedInputStream(FileInputStream(f), 128 * 1024)
        bis.mark(4)
        val b1 = bis.read(); val b2 = bis.read()
        bis.reset()
        return if (b1 == 0x1f && b2 == 0x8b) BufferedInputStream(GZIPInputStream(bis, 64 * 1024), 128 * 1024) else bis
    }

    suspend fun importAll(ctx: Context): Result<Int> = withContext(Dispatchers.IO) {
        lock.withLock {
            val db = Repo.db
            val dir = File(ctx.cacheDir, "epg").apply { mkdirs() }
            val errors = ArrayList<String>()
            try {
                val srcs = sources()
                if (srcs.isEmpty()) {
                    _state.value = EpgState(false, "No TV guide sources", "Add a country or URL in Settings → TV Guide", System.currentTimeMillis())
                    return@withLock Result.failure(IllegalStateException("No sources"))
                }
                // 1. download
                val files = ArrayList<Pair<Source, File>>()
                srcs.forEachIndexed { i, s ->
                    _state.value = EpgState(true, "Downloading guide ${i + 1}/${srcs.size} (${s.label})…")
                    val f = File(dir, "src$i.xml")
                    try {
                        Net.download(s.url, f) { d, _ -> _state.value = EpgState(true, "Downloading guide ${i + 1}/${srcs.size} (${s.label})… ${d / 1048576} MB") }
                        files.add(s to f)
                    } catch (e: Exception) { errors.add("${s.label}: ${e.message}") }
                }
                if (files.isEmpty()) throw IllegalStateException("All guide downloads failed. " + errors.joinToString("; "))

                // 2. channels
                _state.value = EpgState(true, "Reading guide channels…")
                db.epg().clearChannels()
                files.forEachIndexed { i, (s, f) ->
                    try { readChannels(f, s, i) } catch (e: Exception) { errors.add("${s.label}: ${e.message}") }
                }

                // 3. matching
                _state.value = EpgState(true, "Matching channels…")
                EpgMatcher.matchAll()
                val needed = HashSet<String>()
                needed.addAll(db.live().allMappedEpgIds())

                // 4. programmes
                val now = System.currentTimeMillis()
                val from = now - 6 * 3600_000L
                val to = now + Prefs.epgDays.coerceIn(1, 7) * 86400_000L
                var total = 0
                db.epg().clearProgrammes()
                files.forEachIndexed { i, (s, f) ->
                    _state.value = EpgState(true, "Loading programmes ${i + 1}/${files.size}…")
                    try { total += readProgrammes(f, needed, from, to) } catch (e: Exception) { errors.add("${s.label}: ${e.message}") }
                }
                EpgRepo.clearCache()
                Prefs.epgLastUpdated = System.currentTimeMillis()
                val err = if (errors.isEmpty()) "" else errors.joinToString("\n")
                _state.value = EpgState(false, "Guide updated: $total programmes", err, System.currentTimeMillis())
                Result.success(total)
            } catch (e: Exception) {
                _state.value = EpgState(false, "Guide update failed", e.message ?: "error", System.currentTimeMillis())
                Result.failure(e)
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    /** Re-run only the matching step (after editing sources/overrides). */
    suspend fun rematch() = withContext(Dispatchers.IO) { EpgMatcher.matchAll(); EpgRepo.clearCache() }

    private suspend fun readChannels(f: File, src: Source, srcIdx: Int) {
        val db = Repo.db
        val batch = ArrayList<EpgChannel>(1000)
        open(f).use { input ->
            val p = Xml.newPullParser()
            p.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            p.setInput(input, null)
            var ev = p.eventType
            var id = ""; val names = ArrayList<String>(3); var icon = ""
            var inChannel = false
            loop@ while (ev != XmlPullParser.END_DOCUMENT) {
                when (ev) {
                    XmlPullParser.START_TAG -> when (p.name) {
                        "channel" -> { inChannel = true; id = p.getAttributeValue(null, "id").orEmpty(); names.clear(); icon = "" }
                        "display-name" -> if (inChannel) { val t = p.nextText().trim(); if (t.isNotEmpty()) names.add(t) }
                        "icon" -> if (inChannel) icon = p.getAttributeValue(null, "src").orEmpty()
                        "programme" -> break@loop
                    }
                    XmlPullParser.END_TAG -> if (p.name == "channel" && inChannel) {
                        inChannel = false
                        if (id.isNotEmpty()) {
                            val first = names.firstOrNull() ?: id
                            val parsed = Norm.parse(first)
                            val idCountry = Norm.splitCountry(id).first
                            val country = parsed.country.ifEmpty { idCountry.ifEmpty { src.country } }
                            val alt = names.drop(1).map { Norm.parse(it).key }.filter { it.isNotEmpty() && it != parsed.key }.distinct().joinToString("|")
                            batch.add(EpgChannel(id, first, parsed.key, alt, country, icon, srcIdx))
                            if (batch.size >= 1000) { db.epg().insertChannels(batch); batch.clear() }
                        }
                    }
                }
                ev = p.next()
            }
        }
        if (batch.isNotEmpty()) db.epg().insertChannels(batch)
    }

    private suspend fun readProgrammes(f: File, needed: Set<String>, from: Long, to: Long): Int {
        val db = Repo.db
        val offset = Prefs.epgOffsetMin * 60_000L
        var count = 0
        val batch = ArrayList<EpgProgramme>(2000)
        open(f).use { input ->
            val p = Xml.newPullParser()
            p.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            p.setInput(input, null)
            var ev = p.eventType
            var ch = ""; var start = 0L; var stop = 0L; var title = ""; var desc = ""; var keep = false
            db.withTransaction {
                while (ev != XmlPullParser.END_DOCUMENT) {
                    if (ev == XmlPullParser.START_TAG) {
                        when (p.name) {
                            "programme" -> {
                                ch = p.getAttributeValue(null, "channel").orEmpty()
                                keep = ch in needed
                                if (keep) {
                                    start = parseTime(p.getAttributeValue(null, "start").orEmpty()) + offset
                                    stop = parseTime(p.getAttributeValue(null, "stop").orEmpty()) + offset
                                    if (stop <= start) stop = start + 30 * 60_000L
                                    keep = stop > from && start < to && start > 0
                                }
                                title = ""; desc = ""
                            }
                            "title" -> if (keep && title.isEmpty()) title = p.nextText().trim()
                            "desc" -> if (keep && desc.isEmpty()) desc = p.nextText().trim().take(400)
                        }
                    } else if (ev == XmlPullParser.END_TAG && p.name == "programme" && keep) {
                        batch.add(EpgProgramme(0, ch, start, stop, title, desc))
                        count++
                        if (batch.size >= 2000) { db.epg().insertProgrammes(batch); batch.clear() }
                        keep = false
                    }
                    ev = p.next()
                }
                if (batch.isNotEmpty()) db.epg().insertProgrammes(batch)
            }
        }
        return count
    }

    /** XMLTV time "20261128200000 +0100" -> epoch millis (fast, allocation-light). */
    fun parseTime(s: String): Long {
        if (s.length < 12) return 0
        return try {
            val y = s.substring(0, 4).toInt(); val mo = s.substring(4, 6).toInt(); val d = s.substring(6, 8).toInt()
            val h = s.substring(8, 10).toInt(); val mi = s.substring(10, 12).toInt()
            val se = if (s.length >= 14 && s[12].isDigit()) s.substring(12, 14).toInt() else 0
            var epoch = daysFromCivil(y, mo, d) * 86400L + h * 3600L + mi * 60L + se
            val rest = s.substring(minOf(s.length, 14)).trim()
            if (rest.length >= 5 && (rest[0] == '+' || rest[0] == '-')) {
                val oh = rest.substring(1, 3).toInt(); val om = rest.substring(3, 5).toInt()
                val off = (oh * 3600L + om * 60L) * (if (rest[0] == '-') -1 else 1)
                epoch -= off
            }
            epoch * 1000L
        } catch (e: Exception) { 0 }
    }

    private fun daysFromCivil(y0: Int, m: Int, d: Int): Long {
        val y = if (m <= 2) y0 - 1 else y0
        val era = (if (y >= 0) y else y - 399) / 400
        val yoe = y - era * 400
        val mp = if (m > 2) m - 3 else m + 9
        val doy = (153 * mp + 2) / 5 + d - 1
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        return era * 146097L + doe - 719468L
    }
}

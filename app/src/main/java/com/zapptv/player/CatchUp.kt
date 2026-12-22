package com.zapptv.player

import android.util.Base64
import com.zapptv.core.Net
import com.zapptv.core.Prefs
import com.zapptv.data.LiveChannel
import com.zapptv.data.Playlist
import com.zapptv.data.Repo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Catch-up / replay for channels the provider records ("tv_archive").
 * Recordings are opened with the Xtream timeshift link, whose start time is written in the
 * SERVER's time zone (reported by player_api, stored per playlist).
 */
object CatchUp {
    data class Programme(val title: String, val desc: String, val start: Long, val stop: Long)

    fun available(ch: LiveChannel) = ch.archive > 0

    private fun b64(s: String): String = try {
        if (s.isEmpty()) "" else String(Base64.decode(s, Base64.DEFAULT), Charsets.UTF_8)
    } catch (_: Exception) { s }

    /** Recorded programmes of a channel, newest first (from the provider's own archive list). */
    suspend fun programmes(p: Playlist, ch: LiveChannel): List<Programme> = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val out = ArrayList<Programme>()
        try {
            val o = JSONObject(Net.getString(Repo.api(p, "get_simple_data_table", "&stream_id=${ch.streamId}")))
            val a = o.optJSONArray("epg_listings")
            if (a != null) for (i in 0 until a.length()) {
                val e = a.getJSONObject(i)
                val start = e.optString("start_timestamp").toLongOrNull()?.times(1000) ?: continue
                val stop = e.optString("stop_timestamp").toLongOrNull()?.times(1000) ?: continue
                val archived = e.optString("has_archive") == "1" || e.optInt("has_archive", 0) == 1
                if (start < now && (archived || stop <= now)) out.add(Programme(b64(e.optString("title")), b64(e.optString("description")), start, stop))
            }
        } catch (_: Exception) {}
        if (out.isEmpty() && ch.epgId.isNotEmpty()) {
            // fall back to the guide we already have (last few hours)
            com.zapptv.epg.GuideStore.range(ch.epgId, now - 24 * 3600_000L, now).filter { it.start < now }
                .forEach { out.add(Programme(it.title, it.descr, it.start, it.stop)) }
        }
        out.sortedByDescending { it.start }
    }

    /** Timeshift link: plays [durationMin] minutes starting at [startMs]. */
    fun url(p: Playlist, ch: LiveChannel, startMs: Long, durationMin: Int): String {
        val c = Repo.creds(p)
        val tz = Prefs.serverTz(p.id).ifEmpty { TimeZone.getDefault().id }
        val f = SimpleDateFormat("yyyy-MM-dd:HH-mm", Locale.US).apply { timeZone = TimeZone.getTimeZone(tz) }
        val ext = if (Prefs.liveFormat == "m3u8") "m3u8" else "ts"
        return "${c.server}/timeshift/${c.user}/${c.pass}/${durationMin.coerceAtLeast(1)}/${f.format(Date(startMs))}/${ch.streamId}.$ext"
    }
}

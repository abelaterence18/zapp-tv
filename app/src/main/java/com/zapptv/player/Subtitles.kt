package com.zapptv.player

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import com.zapptv.core.CryptoBox
import com.zapptv.core.Net
import com.zapptv.core.Prefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.URLEncoder

/**
 * Automatic subtitles for movies & episodes via the OpenSubtitles.com REST API.
 * Needs a free API key (opensubtitles.com → Consumers) entered in Settings → Subtitles;
 * logging in with a free account raises the daily download limit.
 */
object Subtitles {
    private const val BASE = "https://api.opensubtitles.com/api/v1"
    private const val UA = "ZappTV v1.0"
    private var token: String? = null

    data class Result(val fileId: Int, val language: String, val release: String, val downloads: Int)

    val LANGS = listOf(
        "en" to "English", "it" to "Italiano", "es" to "Español", "fr" to "Français", "de" to "Deutsch",
        "pt-PT" to "Português", "pt-BR" to "Português (BR)", "nl" to "Nederlands", "mt" to "Malti", "ar" to "العربية",
        "tr" to "Türkçe", "el" to "Ελληνικά", "pl" to "Polski", "ro" to "Română", "sq" to "Shqip", "ru" to "Русский",
        "sv" to "Svenska", "da" to "Dansk", "no" to "Norsk", "fi" to "Suomi", "hr" to "Hrvatski", "sr" to "Srpski"
    )

    fun configured() = Prefs.osApiKey.isNotBlank()

    private fun base(url: String): Request.Builder = Request.Builder().url(url)
        .header("Api-Key", Prefs.osApiKey.trim())
        .header("User-Agent", UA)
        .header("Accept", "application/json")

    private fun login() {
        if (token != null || Prefs.osUser.isBlank()) return
        val pass = CryptoBox.decrypt(Prefs.osPassEnc)
        if (pass.isEmpty()) return
        val body = JSONObject().put("username", Prefs.osUser).put("password", pass).toString()
            .toRequestBody("application/json".toMediaType())
        Net.client.newCall(base("$BASE/login").post(body).build()).execute().use { r ->
            if (r.isSuccessful) token = JSONObject(r.body?.string() ?: "{}").optString("token").ifEmpty { null }
        }
    }

    /** Clean provider titles like "EN | The Matrix (1999) 4K" -> "The Matrix" */
    fun cleanTitle(raw: String): Pair<String, String> {
        var t = raw.replace(Regex("""^\s*[\[(|]?[A-Za-z]{2,4}[\])|:\-]+\s*"""), "")
        val year = Regex("""\((\d{4})\)|\b(19\d{2}|20\d{2})\b""").find(t)?.let { it.groupValues[1].ifEmpty { it.groupValues[2] } } ?: ""
        t = t.replace(Regex("""\(.*?\)|\[.*?]"""), " ")
            .replace(Regex("""(?i)\b(4k|uhd|fhd|hd|1080p|720p|multi|sub|ita|eng|hevc|x265|h265)\b"""), " ")
            .replace(Regex("""\b(19|20)\d{2}\b"""), " ")
            .replace(Regex("""[._]"""), " ").replace(Regex("""\s+"""), " ").trim().trimEnd('-', '|', ':').trim()
        return t to year
    }

    suspend fun search(title: String, tmdb: String = "", season: Int = 0, episode: Int = 0, lang: String = Prefs.subsLang): List<Result> =
        withContext(Dispatchers.IO) {
            if (!configured()) throw IOException("Add your free OpenSubtitles API key in Settings → Subtitles")
            val (clean, year) = cleanTitle(title)
            val sb = StringBuilder("$BASE/subtitles?languages=${URLEncoder.encode(lang.lowercase(), "UTF-8")}")
            if (tmdb.isNotEmpty() && season == 0) sb.append("&tmdb_id=").append(tmdb)
            else sb.append("&query=").append(URLEncoder.encode(clean, "UTF-8"))
            if (season > 0) sb.append("&season_number=").append(season).append("&episode_number=").append(episode)
            else if (year.isNotEmpty() && tmdb.isEmpty()) sb.append("&year=").append(year)
            Net.client.newCall(base(sb.toString()).build()).execute().use { r ->
                if (!r.isSuccessful) throw IOException("OpenSubtitles error ${r.code}")
                val data = JSONObject(r.body?.string() ?: "{}").optJSONArray("data") ?: return@withContext emptyList()
                val out = ArrayList<Result>()
                for (i in 0 until data.length()) {
                    val a = data.getJSONObject(i).optJSONObject("attributes") ?: continue
                    val files = a.optJSONArray("files") ?: continue
                    if (files.length() == 0) continue
                    out.add(Result(files.getJSONObject(0).optInt("file_id"), a.optString("language"), a.optString("release"), a.optInt("download_count")))
                }
                out.sortedByDescending { it.downloads }
            }
        }

    suspend fun download(ctx: Context, res: Result): MediaItem.SubtitleConfiguration = withContext(Dispatchers.IO) {
        login()
        val body = JSONObject().put("file_id", res.fileId).toString().toRequestBody("application/json".toMediaType())
        val req = base("$BASE/download").post(body)
        token?.let { req.header("Authorization", "Bearer $it") }
        val link = Net.client.newCall(req.build()).execute().use { r ->
            val txt = r.body?.string() ?: "{}"
            if (!r.isSuccessful) {
                val msg = try { JSONObject(txt).optString("message") } catch (_: Exception) { "" }
                throw IOException(msg.ifEmpty { "Download refused (${r.code}) – daily limit reached?" })
            }
            JSONObject(txt).optString("link")
        }
        if (link.isEmpty()) throw IOException("No download link")
        val dir = File(ctx.cacheDir, "subs").apply { mkdirs() }
        val f = File(dir, "${res.fileId}.srt")
        Net.download(link, f)
        MediaItem.SubtitleConfiguration.Builder(Uri.fromFile(f))
            .setMimeType(MimeTypes.APPLICATION_SUBRIP)
            .setLanguage(res.language)
            .setLabel("${res.language.uppercase()} (online)")
            .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
            .build()
    }

    /** Auto mode: best match in the preferred language, or null. */
    suspend fun auto(ctx: Context, title: String, tmdb: String, season: Int, episode: Int): MediaItem.SubtitleConfiguration? {
        if (!configured()) return null
        val list = try { search(title, tmdb, season, episode) } catch (_: Exception) { emptyList() }
        val best = list.firstOrNull() ?: return null
        return try { download(ctx, best) } catch (_: Exception) { null }
    }
}

package com.zapptv.data

import android.content.Context
import com.zapptv.core.CryptoBox
import com.zapptv.core.Prefs
import java.util.concurrent.ConcurrentHashMap

/** Decrypted credentials, only ever held in memory. */
data class Creds(val server: String, val user: String, val pass: String, val m3uUrl: String, val epgUrl: String)

object Repo {
    lateinit var db: AppDb
        private set
    private val credCache = ConcurrentHashMap<Long, Creds>()

    lateinit var appCtx: Context
        private set
    fun init(ctx: Context) { appCtx = ctx.applicationContext; credCache.clear(); db = AppDb.get(ctx) }

    fun creds(p: Playlist): Creds = credCache.getOrPut(p.id) {
        Creds(
            CryptoBox.decrypt(p.serverEnc).trimEnd('/'),
            CryptoBox.decrypt(p.userEnc),
            CryptoBox.decrypt(p.passEnc),
            CryptoBox.decrypt(p.urlEnc),
            CryptoBox.decrypt(p.epgUrlEnc)
        )
    }

    fun invalidate(id: Long) { credCache.remove(id) }

    suspend fun active(): Playlist? {
        val id = Prefs.activePlaylist
        val p = if (id != 0L) db.playlists().get(id) else null
        return p ?: db.playlists().all().firstOrNull()?.also { Prefs.activePlaylist = it.id }
    }

    /** the channel this playlist was last watching: the remembered one, else the newest in its history that still exists */
    suspend fun lastLive(p: Playlist): LiveChannel? {
        val id = Prefs.lastChannelOf(p.id)
        if (id.isNotEmpty()) db.live().get(p.id, id)?.let { return it }
        return db.live().recentList(p.id, 1).firstOrNull()?.also { Prefs.setLast(p.id, it.streamId, it.categoryId) }
    }

    suspend fun saveXtream(id: Long, name: String, server: String, user: String, pass: String): Long {
        var s = server.trim()
        if (!s.startsWith("http://") && !s.startsWith("https://")) s = "http://$s"
        s = s.trimEnd('/')
        val old = if (id != 0L) db.playlists().get(id) else null
        val p = (old ?: Playlist(name = name, type = PType.XTREAM)).copy(
            name = name, type = PType.XTREAM,
            serverEnc = CryptoBox.encrypt(s), userEnc = CryptoBox.encrypt(user.trim()), passEnc = CryptoBox.encrypt(pass.trim()),
            urlEnc = ""
        )
        val newId = db.playlists().upsert(p)
        invalidate(newId)
        return newId
    }

    suspend fun saveM3u(id: Long, name: String, url: String, epgUrl: String): Long {
        val old = if (id != 0L) db.playlists().get(id) else null
        // If it is an Xtream-style get.php link, keep the credentials too (enables account info & URL templating)
        val u = url.trim()
        val q = Regex("""^(https?://[^/]+)/get\.php\?(.*)$""").find(u)
        var server = ""; var user = ""; var pass = ""
        if (q != null) {
            server = q.groupValues[1]
            for (kv in q.groupValues[2].split('&')) {
                val parts = kv.split('=', limit = 2)
                if (parts.size == 2) {
                    if (parts[0] == "username") user = java.net.URLDecoder.decode(parts[1], "UTF-8")
                    if (parts[0] == "password") pass = java.net.URLDecoder.decode(parts[1], "UTF-8")
                }
            }
        }
        val p = (old ?: Playlist(name = name, type = PType.M3U)).copy(
            name = name, type = PType.M3U,
            urlEnc = CryptoBox.encrypt(u), epgUrlEnc = CryptoBox.encrypt(epgUrl.trim()),
            serverEnc = CryptoBox.encrypt(server), userEnc = CryptoBox.encrypt(user), passEnc = CryptoBox.encrypt(pass)
        )
        val newId = db.playlists().upsert(p)
        invalidate(newId)
        return newId
    }

    suspend fun deletePlaylist(id: Long) {
        db.live().clear(id); db.movies().clear(id); db.series().clear(id); db.series().clearEpisodes(id)
        db.categories().clearAll(id); db.user().clearFavs(id); db.user().clearHistory(id); db.user().clearOverrides(id)
        db.playlists().delete(id)
        invalidate(id)
        try { Importer.forget(appCtx, id) } catch (_: Throwable) {}
        Prefs.forgetLast(id)
        com.zapptv.epg.PlaylistGuide.set(id, com.zapptv.epg.PlaylistGuide.FOLLOW)
        if (Prefs.activePlaylist == id) Prefs.activePlaylist = 0
    }

    // ---------------- stream URLs ----------------
    /** M3U urls are stored with {U}/{P} placeholders so no plain credentials sit in the database. */
    fun expand(url: String, c: Creds): String =
        if (url.contains("{U}") || url.contains("{P}")) url.replace("{U}", c.user).replace("{P}", c.pass) else url

    fun liveUrl(p: Playlist, ch: LiveChannel): String {
        val c = creds(p)
        if (ch.url.isNotEmpty()) return expand(ch.url, c)
        val ext = if (Prefs.liveFormat == "m3u8") "m3u8" else "ts"
        return "${c.server}/live/${c.user}/${c.pass}/${ch.streamId}.$ext"
    }

    fun movieUrl(p: Playlist, m: Movie): String {
        val c = creds(p)
        if (m.url.isNotEmpty()) return expand(m.url, c)
        val ext = m.ext.ifEmpty { "mp4" }
        return "${c.server}/movie/${c.user}/${c.pass}/${m.streamId}.$ext"
    }

    fun episodeUrl(p: Playlist, episodeId: String, ext: String, directUrl: String = ""): String {
        val c = creds(p)
        if (directUrl.isNotEmpty()) return expand(directUrl, c)
        return "${c.server}/series/${c.user}/${c.pass}/$episodeId.${ext.ifEmpty { "mp4" }}"
    }

    fun api(p: Playlist, action: String = "", extra: String = ""): String {
        val c = creds(p)
        val u = java.net.URLEncoder.encode(c.user, "UTF-8")
        val pw = java.net.URLEncoder.encode(c.pass, "UTF-8")
        val a = if (action.isNotEmpty()) "&action=$action" else ""
        return "${c.server}/player_api.php?username=$u&password=$pw$a$extra"
    }

    fun hasXtreamApi(p: Playlist): Boolean {
        val c = creds(p)
        return c.server.isNotEmpty() && c.user.isNotEmpty()
    }

    fun providerEpgUrl(p: Playlist): String {
        val c = creds(p)
        if (c.epgUrl.isNotEmpty()) return c.epgUrl
        if (c.server.isEmpty() || c.user.isEmpty()) return ""
        val u = java.net.URLEncoder.encode(c.user, "UTF-8")
        val pw = java.net.URLEncoder.encode(c.pass, "UTF-8")
        return "${c.server}/xmltv.php?username=$u&password=$pw"
    }
}

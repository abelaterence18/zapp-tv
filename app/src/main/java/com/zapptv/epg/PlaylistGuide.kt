package com.zapptv.epg

import com.zapptv.core.Prefs
import com.zapptv.data.Playlist
import com.zapptv.data.Repo

/**
 * The TV Guide of one playlist. Every playlist follows the box's TV Guide setting (Settings → TV Guide) unless
 * it was given a guide of its own:
 *  - "provider": the guide that comes with this playlist's login (or its M3U guide link);
 *  - "link:<url>": one particular guide link.
 * Such a playlist is matched only against its own guide, and the Cloud Guide leaves it alone.
 */
object PlaylistGuide {
    const val FOLLOW = ""
    const val PROVIDER = "provider"
    private const val LINK = "link:"

    fun get(pid: Long): String = Prefs.sig(pid, "guide")
    fun set(pid: Long, v: String) = Prefs.setSig(pid, "guide", v)
    fun followsBox(pid: Long) = get(pid).isEmpty()
    fun link(url: String) = LINK + url.trim()
    fun linkOf(v: String): String = if (v.startsWith(LINK)) v.removePrefix(LINK) else ""

    /** when this playlist's own guide was last updated (a playlist that follows the box: the box's time) */
    fun updated(pid: Long): Long = if (followsBox(pid)) Prefs.epgLastUpdated else Prefs.sig(pid, "guideAt").toLongOrNull() ?: 0L
    fun setUpdated(pid: Long) = Prefs.setSig(pid, "guideAt", System.currentTimeMillis().toString())
    /** "Provider" / "Custom URL" */
    fun short(pid: Long): String = if (get(pid) == PROVIDER) "Provider" else if (followsBox(pid)) boxSetting() else "Custom URL"

    /** the guide sources this playlist may use (null: whatever the box's TV Guide setting gives) */
    fun allowedKeys(pid: Long): Set<String>? {
        val v = get(pid)
        return when {
            v == PROVIDER -> setOf("pv$pid")
            v.startsWith(LINK) -> setOf(EpgSources.keyForUrl(linkOf(v)))
            else -> null
        }
    }

    /** the downloadable guides of the playlists that have their own */
    suspend fun ownSources(firstPriority: Int): List<EpgSources.Source> {
        val out = ArrayList<EpgSources.Source>()
        var prio = firstPriority
        for (p in Repo.db.playlists().all()) {
            val v = get(p.id)
            when {
                v == PROVIDER -> Repo.providerEpgUrl(p).takeIf { it.isNotEmpty() }?.let { out.add(EpgSources.Source("pv${p.id}", it, "", "Provider (${p.name})", prio++)) }
                v.startsWith(LINK) -> linkOf(v).takeIf { it.startsWith("http") }?.let { out.add(EpgSources.Source(EpgSources.keyForUrl(it), it, "", "Guide of ${p.name}", prio++)) }
            }
        }
        return out
    }

    /** "Same as my TV Guide setting" / "Its own provider's guide" / "Guide link: epg.example.com" */
    fun label(pid: Long): String {
        val v = get(pid)
        return when {
            v == PROVIDER -> "Its provider's guide"
            v.startsWith(LINK) -> "Guide link: " + (try { java.net.URI(linkOf(v)).host.orEmpty().removePrefix("www.") } catch (_: Exception) { "" }).ifEmpty { "custom" }
            else -> "Same as TV Guide setting"
        }
    }

    /** what "the box's setting" is right now, in words */
    fun boxSetting(): String = when (Prefs.epgMode) {
        Prefs.GUIDE_CLOUD -> "Zapp Cloud Guide"
        Prefs.GUIDE_OWN -> "My Own Links"
        else -> "My Provider"
    }

    fun forget(p: Playlist) = set(p.id, FOLLOW)
}

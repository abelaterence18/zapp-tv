package com.zapptv.epg

import com.zapptv.core.Prefs
import com.zapptv.data.Playlist
import com.zapptv.data.Repo

/**
 * The TV Guide of one playlist. Every playlist follows the box's TV Guide setting (Settings → TV Guide) unless
 * it was given a guide of its own:
 *  - "provider": the guide that comes with this playlist's login (or its M3U guide link);
 *  - "link:<url>": one particular guide link;
 *  - "links": your own list of links and country guides, while the box itself is set to something else.
 * Such a playlist is matched only against its own guide, and the Cloud Guide leaves it alone.
 */
object PlaylistGuide {
    const val FOLLOW = ""
    const val PROVIDER = "provider"
    const val LINKS = "links"
    private const val LINK = "link:"

    fun get(pid: Long): String = Prefs.sig(pid, "guide")
    fun set(pid: Long, v: String) {
        Prefs.setSig(pid, "guide", v)
        // a playlist with a guide of its own is no longer one of the Cloud Guide's
        if (v.isNotEmpty()) CloudGuide.pids().let { c -> if (pid in c) Prefs.setSig(0, "cloudpids", (c - pid).joinToString(",")) }
    }

    /** where this playlist's guide comes from: Prefs.GUIDE_PROVIDER / GUIDE_OWN / GUIDE_CLOUD */
    fun modeOf(pid: Long): Int = when (get(pid)) { FOLLOW -> Prefs.epgMode; PROVIDER -> Prefs.GUIDE_PROVIDER; else -> Prefs.GUIDE_OWN }

    /** another guide for this one playlist: every other playlist keeps exactly the guide it has */
    suspend fun choose(pid: Long, mode: Int) {
        val others = Repo.db.playlists().all().filter { it.id != pid && followsBox(it.id) }
        when {
            others.isEmpty() -> { Prefs.epgMode = mode; if (mode != Prefs.GUIDE_CLOUD) Prefs.setSig(0, "cloudpids", ""); set(pid, FOLLOW) }
            mode == Prefs.epgMode -> set(pid, FOLLOW)
            mode == Prefs.GUIDE_CLOUD -> {
                // the Cloud Guide is a setting of the box: the others are given what they had as their own first
                val had = if (Prefs.epgMode == Prefs.GUIDE_OWN) LINKS else PROVIDER
                for (p in others) { set(p.id, had); setUpdated(p.id, Prefs.epgLastUpdated) }
                Prefs.epgMode = mode; set(pid, FOLLOW)
            }
            else -> set(pid, if (mode == Prefs.GUIDE_OWN) LINKS else PROVIDER)
        }
    }

    /** the keys of your own list, as far as this playlist can use them */
    private fun listKeys(pid: Long): Set<String> = EpgSources.list().filter { it.enabled }.flatMap { e ->
        when (e.type) {
            EpgSources.PROVIDER -> listOf("pv$pid")
            EpgSources.PRESET -> EpgPresets.byCode(e.value)?.let { ps -> ps.urls.indices.map { i -> "ps${ps.code}$i" } } ?: emptyList()
            else -> listOf(EpgSources.keyForUrl(e.value))
        }
    }.toSet()
    fun followsBox(pid: Long) = get(pid).isEmpty()
    fun link(url: String) = LINK + url.trim()
    fun linkOf(v: String): String = if (v.startsWith(LINK)) v.removePrefix(LINK) else ""

    /** when this playlist's own guide was last updated (a playlist that follows the box: the box's time) */
    fun updated(pid: Long): Long = if (followsBox(pid)) Prefs.epgLastUpdated else Prefs.sig(pid, "guideAt").toLongOrNull() ?: 0L
    fun setUpdated(pid: Long, at: Long = System.currentTimeMillis()) = Prefs.setSig(pid, "guideAt", at.toString())

    /** the guide sources this playlist may use (null: whatever the box's TV Guide setting gives) */
    fun allowedKeys(pid: Long): Set<String>? {
        val v = get(pid)
        return when {
            v == PROVIDER -> setOf("pv$pid")
            v == LINKS -> listKeys(pid)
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
        // playlists on your own list of links (in the order you gave them)
        val onList = Repo.db.playlists().all().filter { get(it.id) == LINKS }
        if (onList.isNotEmpty()) EpgSources.listSources(out, onList, prio)
        return out
    }

    /** "Same as my TV Guide setting" / "Its own provider's guide" / "Guide link: epg.example.com" */
    fun label(pid: Long): String {
        val v = get(pid)
        return when {
            v == PROVIDER -> "Its provider's guide"
            v == LINKS -> "My Own Links"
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

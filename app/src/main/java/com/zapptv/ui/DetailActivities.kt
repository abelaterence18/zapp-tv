package com.zapptv.ui

import android.os.Bundle
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.zapptv.R
import com.zapptv.core.Net
import com.zapptv.core.Prefs
import com.zapptv.data.Favorite
import com.zapptv.data.History
import com.zapptv.data.Kind
import com.zapptv.data.Movie
import com.zapptv.data.Playlist
import com.zapptv.data.Repo
import com.zapptv.data.Series
import com.zapptv.player.Subtitles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

private fun JSONObject.str(vararg keys: String): String {
    for (k in keys) { val v = optString(k, ""); if (v.isNotEmpty() && v != "null") return v }
    return ""
}

private fun JSONObject.firstBackdrop(): String {
    val a = optJSONArray("backdrop_path")
    if (a != null && a.length() > 0) return a.optString(0)
    return str("backdrop_path", "cover_big")
}

open class DetailBase : BaseActivity() {
    protected lateinit var pl: Playlist
    protected lateinit var titleV: TextView
    protected lateinit var meta: TextView
    protected lateinit var plot: TextView
    protected lateinit var cast: TextView
    protected lateinit var poster: ImageView
    protected lateinit var backdrop: ImageView
    protected lateinit var playBtn: Button
    protected lateinit var restartBtn: Button
    protected lateinit var favBtn: Button
    protected lateinit var extraBtn: Button
    protected lateinit var watchedBtn: Button

    protected fun bindViews() {
        setContentView(R.layout.activity_detail)
        titleV = findViewById(R.id.title); meta = findViewById(R.id.meta); plot = findViewById(R.id.plot); cast = findViewById(R.id.cast)
        poster = findViewById(R.id.poster); backdrop = findViewById(R.id.backdrop)
        playBtn = findViewById(R.id.play); restartBtn = findViewById(R.id.restart); favBtn = findViewById(R.id.fav); extraBtn = findViewById(R.id.trailer)
        watchedBtn = findViewById(R.id.watched)
        playBtn.requestFocus()
    }

    protected fun setFavLabel(on: Boolean) { favBtn.text = if (on) "★  Favourite" else "☆  Favourite" }

    protected fun metaLine(vararg parts: String) = parts.filter { it.isNotBlank() }.joinToString("   •   ")

    protected fun subtitleLangButton() {
        extraBtn.text = "Subtitles: ${Prefs.subsLang.uppercase()}"
        extraBtn.setOnClickListener {
            val langs = Subtitles.LANGS
            Dialogs.choose(this, "Preferred subtitle language", langs.map { it.second }, langs.indexOfFirst { it.first == Prefs.subsLang }) { w ->
                Prefs.subsLang = langs[w].first
                extraBtn.text = "Subtitles: ${Prefs.subsLang.uppercase()}"
                if (!Subtitles.configured()) toast("Tip: add a free OpenSubtitles API key in Settings → Subtitles for automatic subtitles")
            }
        }
    }
}

class MovieDetailActivity : DetailBase() {
    private var movie: Movie? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        bindViews()
        subtitleLangButton()
        val id = intent.getStringExtra("id") ?: return finish()
        lifecycleScope.launch {
            pl = Repo.active() ?: return@launch finish()
            val m = Repo.db.movies().get(pl.id, id) ?: return@launch finish()
            movie = m
            titleV.text = m.name
            meta.text = metaLine(m.year, if (m.rating.isNotEmpty()) "★ ${m.rating}" else "")
            poster.load(m.cover.ifEmpty { null }) { size(450, 675); allowRgb565(false); error(R.drawable.ic_movie) }
            var isFav = Repo.db.user().isFav(pl.id, Kind.MOVIE, m.streamId) > 0
            setFavLabel(isFav)
            favBtn.setOnClickListener {
                lifecycleScope.launch {
                    if (isFav) Repo.db.user().removeFav(pl.id, Kind.MOVIE, m.streamId)
                    else Repo.db.user().addFav(Favorite(pl.id, Kind.MOVIE, m.streamId, m.name, m.cover, System.currentTimeMillis()))
                    isFav = !isFav; setFavLabel(isFav)
                }
            }
            watchedBtn.show(true)
            watchedBtn.setOnClickListener {
                lifecycleScope.launch {
                    val seen = Watched.isMovieWatched(pl.id, m.streamId)
                    Watched.setMovie(pl.id, m.streamId, m.name, m.cover, !seen)
                    refreshResume()
                    toast(if (seen) "Marked as not watched" else "Marked as watched")
                }
            }
            refreshResume()
            var tmdb = m.tmdb
            if (Repo.hasXtreamApi(pl) && m.url.isEmpty()) {
                try {
                    val o = withContext(Dispatchers.IO) { JSONObject(Net.getString(Repo.api(pl, "get_vod_info", "&vod_id=${m.streamId}"))) }
                    val info = o.optJSONObject("info") ?: JSONObject()
                    plot.text = info.str("plot", "description")
                    cast.text = listOf(info.str("director").let { if (it.isNotEmpty()) "Director: $it" else "" }, info.str("cast", "actors").let { if (it.isNotEmpty()) "Cast: $it" else "" })
                        .filter { it.isNotEmpty() }.joinToString("\n")
                    meta.text = metaLine(info.str("releasedate", "release_date").take(4).ifEmpty { m.year }, info.str("genre"), info.str("duration"),
                        if (m.rating.isNotEmpty()) "★ ${m.rating}" else "")
                    tmdb = tmdb.ifEmpty { info.str("tmdb_id", "tmdb") }
                    val bd = info.firstBackdrop()
                    if (bd.isNotEmpty()) backdrop.load(bd) { size(1280, 720) }
                    val big = info.str("movie_image", "cover_big")
                    if (big.isNotEmpty()) poster.load(big) { size(450, 675); allowRgb565(false) }
                } catch (_: Exception) {}
            }
            val finalTmdb = tmdb
            playBtn.setOnClickListener { PlayerActivity.start(this@MovieDetailActivity, listOf(VodItem.movie(pl, m).copy(tmdb = finalTmdb)), 0, 1) }
            restartBtn.setOnClickListener { PlayerActivity.start(this@MovieDetailActivity, listOf(VodItem.movie(pl, m).copy(tmdb = finalTmdb)), 0, 2) }
        }
    }

    override fun onResume() {
        super.onResume()
        if (movie != null) lifecycleScope.launch { refreshResume() }
    }

    private suspend fun refreshResume() {
        val m = movie ?: return
        val h = Repo.db.user().history(pl.id, Kind.MOVIE, m.streamId)
        val pos = h?.positionMs ?: 0
        watchedBtn.text = if (pos < 0) "✓  Watched" else "Mark as Watched"
        if (pos > 30_000) {
            val s = pos / 1000
            playBtn.text = "▶  Resume " + String.format("%d:%02d:%02d", s / 3600, (s % 3600) / 60, s % 60)
            restartBtn.show(true)
        } else { playBtn.text = "▶  Play"; restartBtn.show(false) }
    }
}

class SeriesDetailActivity : DetailBase() {
    private data class Ep(val id: String, val season: Int, val num: Int, val title: String, val image: String, val plot: String, val duration: String, val ext: String, val direct: String)

    private var series: Series? = null
    private var episodes: List<Ep> = emptyList()
    private var seasons: List<Int> = emptyList()
    private var curSeason = 1
    /** season of the episode you continue with (null = not started) */
    private var watchingSeason: Int? = null
    private var watched: Map<String, History> = emptyMap()
    private lateinit var seasonView: android.widget.HorizontalScrollView
    private lateinit var seasonRow: android.widget.LinearLayout
    private lateinit var epView: RecyclerView
    private val epAdapter = EpAdapter()
    private var tmdb = ""
    /** seasons that arrived since you last looked at this series (a "NEW" sign on their tab until you open them) */
    private var newSeasons: MutableSet<Int> = HashSet()
    private var seenSeasons: MutableSet<Int> = HashSet()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        bindViews()
        subtitleLangButton()
        seasonView = findViewById(R.id.seasons); seasonRow = findViewById(R.id.seasonRow); epView = findViewById(R.id.episodes)
        epView.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        epView.itemAnimator = null
        epView.adapter = epAdapter
        seasonView.show(true); epView.show(true)
        // series page: a slightly smaller poster and description, so the season row and the full episode cards
        // (picture, title and text) always fit on the screen
        poster.layoutParams = poster.layoutParams.apply { width = dp(124); height = dp(186) }
        plot.maxLines = 3
        findViewById<TextView>(R.id.cast).maxLines = 1
        // DOWN from the buttons goes to the season you are watching
        for (b in listOf(playBtn, restartBtn, favBtn, findViewById<View>(R.id.trailer)))
            b.setOnKeyListener { _, k, e -> e.action == KeyEvent.ACTION_DOWN && k == KeyEvent.KEYCODE_DPAD_DOWN && seasons.size > 1 && focusCurrentSeason() }
        val id = intent.getStringExtra("id") ?: return finish()
        lifecycleScope.launch {
            pl = Repo.active() ?: return@launch finish()
            val s = Repo.db.series().get(pl.id, id) ?: return@launch finish()
            series = s
            titleV.text = s.name
            plot.text = s.plot
            meta.text = metaLine(s.year, if (s.rating.isNotEmpty()) "★ ${s.rating}" else "")
            poster.load(s.cover.ifEmpty { null }) { size(450, 675); allowRgb565(false); error(R.drawable.ic_series) }
            var isFav = Repo.db.user().isFav(pl.id, Kind.SERIES, s.seriesId) > 0
            setFavLabel(isFav)
            favBtn.setOnClickListener {
                lifecycleScope.launch {
                    if (isFav) Repo.db.user().removeFav(pl.id, Kind.SERIES, s.seriesId)
                    else Repo.db.user().addFav(Favorite(pl.id, Kind.SERIES, s.seriesId, s.name, s.cover, System.currentTimeMillis()))
                    isFav = !isFav; setFavLabel(isFav)
                }
            }
            playBtn.text = "Loading episodes…"
            episodes = try { loadEpisodes(s) } catch (e: Exception) { toast("Could not load episodes: ${e.message}"); emptyList() }
            seasons = episodes.map { it.season }.distinct().sorted()
            curSeason = seasons.firstOrNull() ?: 1
            findNewSeasons(s)
            refreshWatched()
            // open on the season you are watching
            watchingSeason?.let { if (it in seasons) curSeason = it }
            buildSeasonTabs()
            showSeason(curSeason)
            playBtn.setOnClickListener { playFromContinue() }
            restartBtn.text = "From episode 1"
            restartBtn.setOnClickListener { if (episodes.isNotEmpty()) play(0, 2) }
        }
    }

    override fun onResume() {
        super.onResume()
        if (series != null) lifecycleScope.launch { refreshWatched(); epAdapter.notifyDataSetChanged(); paintTabs() }
    }

    // ------------------------------------------------------------------ new seasons
    private fun seenKey(s: Series) = "seasons_${s.seriesId}"

    /** Only for a series you have started: seasons it did not have the last time you opened it are "NEW". */
    private suspend fun findNewSeasons(s: Series) {
        if (seasons.isEmpty()) return
        val stored = Prefs.sig(pl.id, seenKey(s)).split(',').mapNotNull { it.toIntOrNull() }.toMutableSet()
        val started = Repo.db.user().history(pl.id, Kind.SERIES, s.seriesId) != null
        if (stored.isEmpty() || !started) {
            // first visit (or not started yet): what is here now is what you know
            seenSeasons = seasons.toMutableSet()
            Prefs.setSig(pl.id, seenKey(s), seenSeasons.joinToString(","))
            newSeasons = HashSet()
        } else {
            seenSeasons = stored
            newSeasons = seasons.filter { it !in stored }.toMutableSet()
        }
    }

    /** you looked at a new season: its sign goes away */
    private fun seasonSeen(n: Int) {
        val s = series ?: return
        if (!newSeasons.remove(n)) return
        seenSeasons.add(n)
        Prefs.setSig(pl.id, seenKey(s), seenSeasons.joinToString(","))
        paintTabs()
    }

    private fun seasonDone(n: Int): Boolean {
        val l = episodes.filter { it.season == n }
        return l.isNotEmpty() && l.all { (watched[it.id]?.positionMs ?: 0) < 0 }
    }

    /** "Season 2 ✓" when you have seen all of it, "Season 3  NEW" when it is new */
    private fun tabLabel(n: Int): CharSequence {
        val sb = android.text.SpannableStringBuilder("Season $n")
        if (seasonDone(n)) {
            val a = sb.length; sb.append("  ✓")
            sb.setSpan(android.text.style.ForegroundColorSpan(0xFF4CD964.toInt()), a, sb.length, 0)
            sb.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), a, sb.length, 0)
        }
        if (n in newSeasons) {
            val a = sb.length; sb.append("  NEW")
            sb.setSpan(android.text.style.ForegroundColorSpan(attrColor(R.attr.zAccent)), a, sb.length, 0)
            sb.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), a, sb.length, 0)
            sb.setSpan(android.text.style.RelativeSizeSpan(0.8f), a, sb.length, 0)
        }
        return sb
    }

    private fun paintTabs() {
        for (j in 0 until seasonRow.childCount) {
            val n = seasons.getOrNull(j) ?: continue
            (seasonRow.getChildAt(j) as? TextView)?.text = tabLabel(n)
        }
    }

    // ------------------------------------------------------------------ marking episodes
    private fun extraOf(e: Ep): String = "${series?.seriesId}|${e.season}|${e.num}|${e.ext}|${e.direct}"
    private fun isSeen(e: Ep) = (watched[e.id]?.positionMs ?: 0) < 0

    /** hold OK (or MENU) on an episode */
    private fun episodeOptions(e: Ep) {
        val s = series ?: return
        val seasonEps = episodes.filter { it.season == e.season }
        val seasonSeen = seasonEps.all { isSeen(it) }
        val upTo = episodes.subList(0, episodes.indexOf(e) + 1)
        val opts = mutableListOf(
            if (isSeen(e)) "Mark as Not Watched" else "✓  Mark as Watched",
            "✓  Watched Up to Here",
            if (seasonSeen) "Mark Season ${e.season} as Not Watched" else "✓  Mark Season ${e.season} as Watched",
            "Cancel")
        Dialogs.choose(this, "S${e.season} E${e.num}  •  ${e.title.ifEmpty { "Episode ${e.num}" }}", opts) { w ->
            val (list, on) = when (w) {
                0 -> listOf(e) to !isSeen(e)
                1 -> upTo to true
                2 -> seasonEps to !seasonSeen
                else -> return@choose
            }
            lifecycleScope.launch {
                Watched.setEpisodes(pl.id, s.seriesId, s.name, s.cover, list.map { Watched.Ep(it.id, it.season, it.num, extraOf(it)) }, on)
                refreshWatched()
                epAdapter.notifyDataSetChanged()
                paintTabs()
                toast(when {
                    list.size == 1 -> if (on) "Marked as watched" else "Marked as not watched"
                    on -> "${list.size} episodes marked as watched"
                    else -> "${list.size} episodes marked as not watched"
                })
            }
        }
    }

    private suspend fun refreshWatched() {
        val s = series ?: return
        watched = Repo.db.user().episodeHistory(pl.id, "${s.seriesId}|%").associateBy { it.itemId }
        val last = Repo.db.user().history(pl.id, Kind.SERIES, s.seriesId)?.extra
        val ep = episodes.firstOrNull { it.id == last }
        if (ep != null) {
            val h = watched[ep.id]
            val next = if (h != null && h.positionMs < 0) episodes.getOrNull(episodes.indexOf(ep) + 1) else ep
            playBtn.text = if (next != null) "▶  Continue S${next.season} E${next.num}" else "▶  Play"
            watchingSeason = (next ?: ep).season
            restartBtn.show(true)
        } else {
            playBtn.text = if (episodes.isEmpty()) "No episodes" else "▶  Play S${episodes[0].season} E${episodes[0].num}"
            restartBtn.show(false)
        }
    }

    private fun playFromContinue() {
        val s = series ?: return
        lifecycleScope.launch {
            val last = Repo.db.user().history(pl.id, Kind.SERIES, s.seriesId)?.extra
            var idx = episodes.indexOfFirst { it.id == last }
            if (idx >= 0 && (watched[episodes[idx].id]?.positionMs ?: 0) < 0) idx++
            if (idx < 0 || idx >= episodes.size) idx = 0
            if (episodes.isNotEmpty()) play(idx, 1)
        }
    }

    private fun play(idx: Int, mode: Int = 0) {
        val s = series ?: return
        val items = episodes.map { e ->
            VodItem(Kind.EPISODE, e.id, e.title, e.image.ifEmpty { s.cover }, Repo.episodeUrl(pl, e.id, e.ext, e.direct), tmdb, e.season, e.num,
                "${s.seriesId}|${e.season}|${e.num}|${e.ext}|${e.direct}", s.name, s.cover)
        }
        PlayerActivity.start(this, items, idx, mode)
    }

    /** One tab per season, all created at once (a series has few seasons). Standard focus moves between them. */
    private fun buildSeasonTabs() {
        seasonRow.removeAllViews()
        seasonView.show(seasons.size > 1)
        for ((i, n) in seasons.withIndex()) {
            val tv = layoutInflater.inflate(R.layout.item_chip, seasonRow, false) as TextView
            tv.text = tabLabel(n)
            tv.isSelected = n == curSeason
            tv.setOnClickListener { showSeason(n); seasonSeen(n) }
            tv.setOnFocusChangeListener { _, has -> if (has) { if (n != curSeason) showSeason(n); seasonSeen(n) } }
            tv.setOnKeyListener { _, k, e ->
                if (e.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                when (k) {
                    KeyEvent.KEYCODE_DPAD_DOWN -> focusEpisode()
                    KeyEvent.KEYCODE_DPAD_UP -> { playBtn.requestFocus(); true }
                    // the first and last tab keep the selection (it never jumps out of the row)
                    KeyEvent.KEYCODE_DPAD_LEFT -> i == 0
                    KeyEvent.KEYCODE_DPAD_RIGHT -> i == seasons.size - 1
                    else -> false
                }
            }
            seasonRow.addView(tv)
        }
        // the season you are watching is in view straight away
        seasonView.post { seasonRow.getChildAt(seasons.indexOf(curSeason).coerceAtLeast(0))?.let { seasonView.scrollTo(maxOf(0, it.left - dp(40)), 0) } }
    }

    /** Shows a season's episodes and marks its tab. */
    private fun showSeason(n: Int) {
        curSeason = n
        for (j in 0 until seasonRow.childCount) seasonRow.getChildAt(j).isSelected = seasons.getOrNull(j) == n
        epAdapter.items = episodes.filter { it.season == n }
        epAdapter.notifyDataSetChanged()
        epView.scrollToPosition(0)
    }

    /** DOWN from a season tab: its first episode */
    private fun focusEpisode(): Boolean {
        if (epAdapter.itemCount == 0) return true
        epView.scrollToPosition(0)
        epView.post { (epView.findViewHolderForAdapterPosition(0)?.itemView ?: epView.getChildAt(0))?.requestFocus() }
        return true
    }

    /** UP from the episodes / DOWN from the buttons: the tab of the season shown */
    private fun focusCurrentSeason(): Boolean {
        val tab = seasonRow.getChildAt(seasons.indexOf(curSeason)) ?: return false
        tab.requestFocus()   // the row slides by itself to keep the selected tab in view
        return true
    }

    private suspend fun loadEpisodes(s: Series): List<Ep> {
        if (!Repo.hasXtreamApi(pl) || Repo.db.series().episodes(pl.id, s.seriesId).isNotEmpty()) {
            return Repo.db.series().episodes(pl.id, s.seriesId).map {
                Ep("${s.seriesId}_${it.season}_${it.episode}", it.season, it.episode, it.title, "", "", "", it.url.substringAfterLast('.', "mp4").substringBefore('?'), it.url)
            }
        }
        val o = withContext(Dispatchers.IO) { JSONObject(Net.getString(Repo.api(pl, "get_series_info", "&series_id=${s.seriesId}"))) }
        val info = o.optJSONObject("info")
        if (info != null) {
            plot.text = info.str("plot").ifEmpty { s.plot }
            cast.text = listOf(info.str("director").let { if (it.isNotEmpty()) "Director: $it" else "" }, info.str("cast").let { if (it.isNotEmpty()) "Cast: $it" else "" })
                .filter { it.isNotEmpty() }.joinToString("\n")
            meta.text = metaLine(info.str("releaseDate", "release_date").take(4).ifEmpty { s.year }, info.str("genre"), if (s.rating.isNotEmpty()) "★ ${s.rating}" else "")
            tmdb = info.str("tmdb", "tmdb_id")
            val bd = info.firstBackdrop()
            if (bd.isNotEmpty()) backdrop.load(bd) { size(1280, 720) }
        }
        val out = ArrayList<Ep>()
        fun addArr(arr: JSONArray, seasonHint: Int) {
            for (i in 0 until arr.length()) {
                val e = arr.optJSONObject(i) ?: continue
                val ei = e.optJSONObject("info") ?: JSONObject()
                val season = e.str("season").toIntOrNull() ?: seasonHint
                out.add(Ep(e.str("id"), season, e.str("episode_num").toIntOrNull() ?: (i + 1), e.str("title").ifEmpty { "Episode ${i + 1}" },
                    ei.str("movie_image", "cover_big"), ei.str("plot"), ei.str("duration"), e.str("container_extension").ifEmpty { "mp4" }, ""))
            }
        }
        when (val eps = o.opt("episodes")) {
            is JSONObject -> { val it = eps.keys(); while (it.hasNext()) { val k = it.next(); eps.optJSONArray(k)?.let { a -> addArr(a, k.toIntOrNull() ?: 1) } } }
            is JSONArray -> for (i in 0 until eps.length()) { eps.optJSONArray(i)?.let { a -> addArr(a, i + 1) } }
        }
        return out.sortedWith(compareBy<Ep>({ it.season }, { it.num }))
    }

    private inner class EpAdapter : RecyclerView.Adapter<EpAdapter.VH>() {
        var items: List<Ep> = emptyList()
        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val img: ImageView = v.findViewById(R.id.img)
            val title: TextView = v.findViewById(R.id.title)
            val sub: TextView = v.findViewById(R.id.sub)
            val prog: ProgressBar = v.findViewById(R.id.prog)
            val done: View = v.findViewById(R.id.done)
            val num: TextView = v.findViewById(R.id.num)
            val len: TextView = v.findViewById(R.id.len)
            init { v.findViewById<View>(R.id.thumb).clipToOutline = true }
        }
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = VH(LayoutInflater.from(parent.context).inflate(R.layout.item_episode, parent, false))
        override fun getItemCount() = items.size
        override fun onBindViewHolder(h: VH, pos: Int) {
            val e = items[pos]
            h.num.text = "E${e.num}"
            h.title.text = e.title.ifEmpty { "Episode ${e.num}" }
            h.len.text = e.duration
            h.sub.text = e.plot
            h.sub.show(e.plot.isNotEmpty())
            // sharp stills: full colour and a size that suits the card on a 4K / 1080p screen
            h.img.load(e.image.ifEmpty { series?.cover?.ifEmpty { null } }) {
                size(640, 360); allowRgb565(false); bitmapConfig(android.graphics.Bitmap.Config.ARGB_8888)
                crossfade(true); error(R.drawable.ic_series)
            }
            val w = watched[e.id]
            h.done.show(w != null && w.positionMs < 0)
            h.prog.show(w != null && w.positionMs > 0 && w.durationMs > 0)
            if (w != null && w.durationMs > 0 && w.positionMs > 0) h.prog.progress = ((w.positionMs * 100) / w.durationMs).toInt()
            h.itemView.setOnClickListener { play(episodes.indexOf(e)) }
            h.itemView.setOnLongClickListener { episodeOptions(e); true }
            h.itemView.setOnKeyListener { _, k, ev ->
                if (ev.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                when {
                    Keys.isMenu(k) -> { episodeOptions(e); true }
                    k == KeyEvent.KEYCODE_DPAD_UP -> seasons.size > 1 && focusCurrentSeason()
                    else -> false
                }
            }
        }
    }
}

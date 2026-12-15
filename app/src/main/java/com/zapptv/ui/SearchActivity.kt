package com.zapptv.ui

import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.zapptv.R
import com.zapptv.core.Norm
import com.zapptv.core.Prefs
import com.zapptv.data.Kind
import com.zapptv.data.Playlist
import com.zapptv.data.Repo
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.Player
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.GridLayoutManager
import com.zapptv.data.LiveChannel
import com.zapptv.data.Movie
import com.zapptv.data.Series
import com.zapptv.player.PStatus
import com.zapptv.player.PlayerHub

/**
 * Instant search across up to 300k items (indexed, normalised names; accents and symbols ignored).
 *
 * Results are split into Live TV, Movies and Series. OK on a result plays it in the preview on the right; OK on the
 * same result again opens it (a channel full screen, a film in the player, a series on its episodes page). Moving
 * to another result and pressing OK previews that one – no going back and forth to see if something works.
 */
class SearchActivity : BaseActivity() {
    override val hasTextFields = true
    private class Item(val kind: Int, val id: String, val name: String, val image: String, val obj: Any)
    private lateinit var pl: Playlist
    private var job: Job? = null
    private var only = -1

    private var results = arrayOf<List<Item>>(emptyList(), emptyList(), emptyList())   // live, movies, series
    private var tab = 0
    private lateinit var grid: RecyclerView
    private lateinit var gridLm: GridLayoutManager
    private val tabIds = intArrayOf(R.id.tabLive, R.id.tabMovies, R.id.tabSeries)
    private val tabNames = arrayOf("Live TV", "Movies", "Series")

    // ------------------------------------------------------------------ results grid
    private inner class Grid : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        var items: List<Item> = emptyList()
        override fun getItemViewType(position: Int) = if (items[position].kind == Kind.LIVE) 0 else 1
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val v = LayoutInflater.from(parent.context).inflate(if (viewType == 0) R.layout.item_search_live else R.layout.item_poster, parent, false)
            if (viewType == 0) v.layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(58)).apply { setMargins(dp(4), dp(4), dp(4), dp(4)) }
            else v.findViewById<View>(R.id.posterFrame)?.clipToOutline = true
            return object : RecyclerView.ViewHolder(v) {}
        }
        override fun getItemCount() = items.size
        override fun onBindViewHolder(h: RecyclerView.ViewHolder, pos: Int) {
            val it = items[pos]
            val poster = it.kind != Kind.LIVE
            h.itemView.findViewById<TextView>(R.id.name).text = it.name
            h.itemView.findViewById<ImageView>(R.id.img).load(it.image.ifEmpty { null }) { size(200, 300); error(if (poster) R.drawable.ic_movie else R.drawable.ic_tv) }
            h.itemView.findViewById<View>(R.id.rating)?.show(false)
            mark(h, it)
            h.itemView.setOnClickListener { _ -> pick(it) }
            // long press OK: add to / remove from Favourites
            h.itemView.setOnLongClickListener { _ ->
                if (::pl.isInitialized) FavSheet.show(this@SearchActivity, pl.id, it.kind, it.id, it.name, it.image)
                true
            }
        }
        override fun onBindViewHolder(h: RecyclerView.ViewHolder, pos: Int, payloads: MutableList<Any>) {
            if (payloads.isNotEmpty()) mark(h, items[pos]) else onBindViewHolder(h, pos)
        }
        /** the result playing in the preview: a red dot (channels) or a "Playing" tag (posters) */
        private fun mark(h: RecyclerView.ViewHolder, it: Item) {
            val on = previewing?.let { p -> p.kind == it.kind && p.id == it.id } == true
            h.itemView.findViewById<View>(R.id.playDot)?.show(on)
            h.itemView.findViewById<TextView>(R.id.epLabel)?.apply { text = "▶  Playing"; show(on) }
        }
    }
    private val gridAd = Grid()

    // ------------------------------------------------------------------ recent searches & suggestions
    private fun history(): List<String> = Prefs.searchHistory.split('\n').filter { it.isNotBlank() }.take(8)

    /** Saves what was typed (exactly as typed) at the top of the recent searches. */
    private fun remember() {
        val t = findViewById<EditText>(R.id.query).text.toString().trim()
        if (t.length < 2) return
        Prefs.searchHistory = (listOf(t) + history().filter { !it.equals(t, true) }).take(8).joinToString("\n")
    }

    private fun chip(text: String, onClick: () -> Unit, onLong: (() -> Unit)? = null): TextView = TextView(this).apply {
        this.text = text; textSize = 14f; setTextColor(0xFFFFFFFF.toInt())
        setBackgroundResource(R.drawable.chip_bg); isFocusable = true; isClickable = true
        setPadding(dp(16), dp(8), dp(16), dp(8))
        setOnClickListener { onClick() }
        if (onLong != null) setOnLongClickListener { onLong(); true }
        layoutParams = android.widget.LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(10) }
    }

    private fun setQuery(t: String) {
        val q = findViewById<EditText>(R.id.query)
        q.setText(t); q.setSelection(t.length)
    }

    /** Empty box: recent searches (OK = search again, hold OK = remove one) and "Clear history". */
    private fun showHistory() {
        val row = findViewById<android.widget.LinearLayout>(R.id.sugRow)
        row.removeAllViews()
        val h = history()
        findViewById<TextView>(R.id.sugLabel).apply { text = "Recent Searches"; show(h.isNotEmpty()) }
        findViewById<View>(R.id.sugScroll).show(h.isNotEmpty())
        for (t in h) row.addView(chip(t, { setQuery(t) }) {
            Prefs.searchHistory = history().filter { it != t }.joinToString("\n"); showHistory(); toast("Removed \"$t\"")
        })
        if (h.isNotEmpty()) row.addView(chip("✕  Clear History", {
            Prefs.searchHistory = ""; showHistory(); toast("Search history cleared")
            findViewById<EditText>(R.id.query).requestFocus()
        }))
    }


    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_search)
        only = intent.getIntExtra("kind", -1)
        grid = findViewById(R.id.grid)
        gridLm = GridLayoutManager(this, 2)
        grid.layoutManager = gridLm
        grid.adapter = gridAd
        grid.itemAnimator = null
        grid.setHasFixedSize(true)
        // columns follow the room there is: two channel rows side by side, or as many posters as fit
        grid.addOnLayoutChangeListener { _, l, _, r, _, ol, _, or_, _ -> if (r - l != or_ - ol) applySpan() }
        for (i in 0..2) findViewById<TextView>(tabIds[i]).setOnClickListener { selectTab(i) }
        // LEFT / RIGHT between the tabs changes the list; arriving on the tabs from elsewhere lands on the one shown
        window.decorView.viewTreeObserver.addOnGlobalFocusChangeListener { old, new ->
            val ni = tabIds.indexOf(new?.id ?: 0)
            if (ni < 0) return@addOnGlobalFocusChangeListener
            val oi = tabIds.indexOf(old?.id ?: 0)
            if (oi >= 0) { if (ni != tab) selectTab(ni) }
            else if (ni != tab) findViewById<View>(tabIds[tab]).requestFocus()
        }
        val q = findViewById<EditText>(R.id.query)
        q.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) { search(s?.toString().orEmpty()) }
        })
        q.setOnEditorActionListener { _, _, _ ->
            remember()
            (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).hideSoftInputFromWindow(q.windowToken, 0)
            // straight to the results
            if (gridAd.itemCount > 0) grid.post { (gridLm.findViewByPosition(0) ?: grid).requestFocus() }
            true
        }
        q.requestFocus()
        showHistory()
        lifecycleScope.launch {
            pl = Repo.active() ?: run { finish(); return@launch }
            // the instant search index is made while you start typing
            com.zapptv.data.SearchIndex.prepare(pl.id, only == -1 || only == Kind.LIVE, only == -1 || only == Kind.MOVIE, only == -1 || only == Kind.SERIES)
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) { PlayerHub.status.collect { renderStatus(it) } }
        }
    }

    private fun applySpan() {
        val w = grid.width - grid.paddingLeft - grid.paddingRight
        if (w <= 0) return
        val span = if (tab == 0) maxOf(1, w / dp(240)) else maxOf(2, w / dp(126))
        if (gridLm.spanCount != span) gridLm.spanCount = span
    }

    private fun search(text: String) {
        job?.cancel()
        val key = Norm.searchKey(text)
        val hint = findViewById<TextView>(R.id.hint)
        if (key.length < 2) {
            hint.text = "Type at least 2 letters"; hint.show(true)
            results = arrayOf(emptyList(), emptyList(), emptyList()); showResults(); showHistory(); return
        }
        job = lifecycleScope.launch {
            delay(150)            // instant search: only a short pause so a fast typist is not searched letter by letter
            if (!::pl.isInitialized) return@launch
            val SI = com.zapptv.data.SearchIndex
            val live = if (only == -1 || only == Kind.LIVE) SI.live(pl.id, key, 80).map { Item(Kind.LIVE, it.streamId, it.name, it.logo, it) } else emptyList()
            val movies = if (only == -1 || only == Kind.MOVIE) SI.movies(pl.id, key, 80).map { Item(Kind.MOVIE, it.streamId, it.name, it.cover, it) } else emptyList()
            val series = if (only == -1 || only == Kind.SERIES) SI.series(pl.id, key, 80).map { Item(Kind.SERIES, it.seriesId, it.name, it.cover, it) } else emptyList()
            results = arrayOf(live, movies, series)
            findViewById<View>(R.id.sugLabel).show(false); findViewById<View>(R.id.sugScroll).show(false)
            val none = live.isEmpty() && movies.isEmpty() && series.isEmpty()
            hint.text = "Nothing found"; hint.show(none)
            // while you type, the list shown is the first one with results (your choice of tab is kept once you browse)
            if (!grid.hasFocus() && results[tab].isEmpty()) results.indexOfFirst { it.isNotEmpty() }.takeIf { it >= 0 }?.let { tab = it }
            showResults()
        }
    }

    private fun showResults() {
        val any = results.any { it.isNotEmpty() }
        findViewById<View>(R.id.body).show(any)
        findViewById<View>(R.id.tabs).show(any && only == -1)
        for (i in 0..2) findViewById<TextView>(tabIds[i]).apply {
            val n = results[i].size
            text = if (n > 0) {
                val c = if (n >= 80) "80+" else n.toString()
                android.text.SpannableString("${tabNames[i]}   $c").apply {
                    setSpan(android.text.style.ForegroundColorSpan(0xB3FFFFFF.toInt()), length - c.length, length, 0)
                    setSpan(android.text.style.RelativeSizeSpan(0.86f), length - c.length, length, 0)
                }
            } else tabNames[i]
            isActivated = i == tab
            alpha = if (n > 0 || i == tab) 1f else 0.55f
        }
        findViewById<View>(R.id.query).nextFocusDownId = if (only == -1) tabIds[tab] else R.id.grid
        gridAd.items = results[tab]
        applySpan()
        gridAd.notifyDataSetChanged()
        grid.scrollToPosition(0)
    }

    private fun selectTab(i: Int) {
        if (i == tab) return
        tab = i
        showResults()
    }

    // ------------------------------------------------------------------ preview
    private var previewing: Item? = null
    private var launching = false
    private var infoJob: Job? = null
    private val pv by lazy { findViewById<PlayerView>(R.id.pvPlayer) }

    private val frameListener = object : Player.Listener {
        // the video layer is always there (a hidden one would get no picture): the cover simply lifts off it
        override fun onRenderedFirstFrame() { liftCover() }
    }

    private fun liftCover() {
        val c = findViewById<View>(R.id.pvCover)
        if (c.visibility != View.VISIBLE) return
        // a short fade where the box has the power for it; low-end mode simply shows the picture
        if (Prefs.animations && !Prefs.liteMode) c.animate().alpha(0f).setDuration(160).withEndAction { c.visibility = View.GONE; c.alpha = 1f }.start()
        else c.visibility = View.GONE
    }

    private fun markPlaying(old: Item?, new: Item?) {
        for (x in listOfNotNull(old, new)) {
            val i = gridAd.items.indexOfFirst { it.kind == x.kind && it.id == x.id }
            if (i >= 0) gridAd.notifyItemChanged(i, "playing")
        }
    }

    /** OK: preview it here. OK on what is already in the preview: open it. */
    private fun pick(it: Item) {
        remember()
        val cur = previewing
        if (cur != null && cur.kind == it.kind && cur.id == it.id) { open(it); return }
        preview(it)
    }

    private fun preview(it: Item) {
        if (!::pl.isInitialized) return
        val before = previewing
        previewing = it
        markPlaying(before, it)
        infoJob?.cancel()
        val cover = findViewById<ImageView>(R.id.pvCover)
        // until the first picture: the logo or poster, never a black box
        cover.animate().cancel(); cover.alpha = 1f
        cover.visibility = View.VISIBLE
        val live = it.kind == Kind.LIVE
        cover.setPadding(if (live) dp(64) else 0, if (live) dp(44) else 0, if (live) dp(64) else 0, if (live) dp(44) else 0)
        cover.scaleType = if (live) ImageView.ScaleType.FIT_CENTER else ImageView.ScaleType.CENTER_CROP
        cover.load(it.image.ifEmpty { null }) { crossfade(false); size(640, 360); error(if (live) R.drawable.ic_tv else R.drawable.ic_movie) }
        findViewById<TextView>(R.id.pvKind).text = when (it.kind) { Kind.LIVE -> "LIVE TV"; Kind.MOVIE -> "MOVIE"; else -> "SERIES" }
        findViewById<TextView>(R.id.pvTitle).text = it.name
        findViewById<TextView>(R.id.pvSub).text = ""
        findViewById<View>(R.id.pvProg).show(false)
        findViewById<View>(R.id.pvNext).show(false)
        findViewById<TextView>(R.id.pvBadge).apply {
            text = "● LIVE"; show(live)
            setBackgroundResource(if (live) R.drawable.live_badge else R.drawable.status_pill)
            val h = dp(if (live) 0 else 4); setPadding(dp(if (live) 7 else 10), h, dp(if (live) 7 else 10), h)
        }
        findViewById<TextView>(R.id.pvKeys).text = when (it.kind) {
            Kind.LIVE -> "Again for Full Screen"
            Kind.MOVIE -> "Again to Watch Full Screen"
            else -> "Again for All Episodes"
        }
        setBusy("Loading")
        PlayerHub.claim(this)
        val p = PlayerHub.player()
        p.removeListener(frameListener); p.addListener(frameListener)
        p.volume = 1f
        PlayerHub.attach(pv)
        when (val o = it.obj) {
            is LiveChannel -> {
                val url = Repo.liveUrl(pl, o)
                // already playing this very stream: there is no new first picture to wait for
                if (PlayerHub.current?.mediaId == url && PlayerHub.player().playbackState == Player.STATE_READY) { cover.show(false); setBusy(null) }
                PlayerHub.playLive(url, o.name, o.logo)
                infoJob = lifecycleScope.launch {
                    while (true) {
                        val t = System.currentTimeMillis()
                        val l = com.zapptv.epg.EpgRepo.upcoming(o.epgId, 3)
                        val now = l.firstOrNull { e -> e.start <= t && e.stop > t }
                        val next = l.firstOrNull { e -> e.start > t }
                        findViewById<TextView>(R.id.pvSub).text = now?.let { n -> "${Fmt.time(n.start)} – ${Fmt.time(n.stop)}   ${n.title}" } ?: ""
                        findViewById<ProgressBar>(R.id.pvProg).apply { show(now != null); progress = now?.let { n -> com.zapptv.epg.EpgRepo.progress(n) } ?: 0 }
                        findViewById<TextView>(R.id.pvNext).apply { text = next?.let { n -> "Next  ${Fmt.time(n.start)}   ${n.title}" } ?: ""; show(next != null) }
                        delay(30_000)
                    }
                }
            }
            is Movie -> {
                findViewById<TextView>(R.id.pvSub).text = listOf(o.year, if (o.rating.isNotEmpty() && o.rating != "0") "★ ${o.rating}" else "").filter { s -> s.isNotEmpty() }.joinToString("  ·  ")
                infoJob = lifecycleScope.launch {
                    // where you left off, if you started it before
                    val h = try { Repo.db.user().history(pl.id, Kind.MOVIE, o.streamId) } catch (_: Exception) { null }
                    if (previewing !== it) return@launch
                    val at = h?.positionMs?.takeIf { ms -> ms > 60_000 }
                    findViewById<TextView>(R.id.pvBadge).apply { text = at?.let { ms -> "Resumes at ${ms / 3600_000}:${"%02d".format(ms / 60_000 % 60)}" } ?: ""; show(at != null) }
                    PlayerHub.playVod(Repo.movieUrl(pl, o), o.name, h?.positionMs?.takeIf { ms -> ms > 0 } ?: 0L)
                }
            }
            is Series -> {
                val base = listOf(o.year, if (o.rating.isNotEmpty() && o.rating != "0") "★ ${o.rating}" else "").filter { s -> s.isNotEmpty() }.joinToString("  ·  ")
                findViewById<TextView>(R.id.pvSub).text = base
                infoJob = lifecycleScope.launch {
                    val ep = try { episodeToPreview(o) } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; null }
                    if (previewing !== it) return@launch
                    if (ep == null) { PlayerHub.stop(); setBusy(null); findViewById<TextView>(R.id.pvSub).text = listOf(base, "No episodes to preview").filter { s -> s.isNotEmpty() }.joinToString("\n"); return@launch }
                    findViewById<TextView>(R.id.pvSub).text = base
                    findViewById<TextView>(R.id.pvNext).apply { text = ep.second.substringAfter("·").trim(); show(text.isNotEmpty()) }
                    findViewById<TextView>(R.id.pvBadge).apply { text = ep.second.substringBefore("·").trim(); show(true) }
                    PlayerHub.playVod(ep.first, o.name, 0L)
                }
            }
        }
    }

    /** the episode you would continue with (or the first one): its address and a label */
    private suspend fun episodeToPreview(s: Series): Pair<String, String>? {
        val last = Repo.db.user().history(pl.id, Kind.SERIES, s.seriesId)?.extra.orEmpty()
        val local = Repo.db.series().episodes(pl.id, s.seriesId)
        if (local.isNotEmpty() || !Repo.hasXtreamApi(pl)) {
            if (local.isEmpty()) return null
            val e = local.firstOrNull { "${s.seriesId}_${it.season}_${it.episode}" == last } ?: local.first()
            val ext = e.url.substringAfterLast('.', "mp4").substringBefore('?')
            return Repo.episodeUrl(pl, "${s.seriesId}_${e.season}_${e.episode}", ext, e.url) to "S${e.season} E${e.episode}  ·  ${e.title}"
        }
        val o = withContext(Dispatchers.IO) { org.json.JSONObject(com.zapptv.core.Net.getString(Repo.api(pl, "get_series_info", "&series_id=${s.seriesId}"))) }
        class E(val id: String, val season: Int, val num: Int, val title: String, val ext: String)
        val out = ArrayList<E>()
        fun addArr(arr: org.json.JSONArray, seasonHint: Int) {
            for (i in 0 until arr.length()) {
                val e = arr.optJSONObject(i) ?: continue
                out.add(E(e.optString("id"), e.optString("season").toIntOrNull() ?: seasonHint, e.optString("episode_num").toIntOrNull() ?: (i + 1),
                    e.optString("title").ifEmpty { "Episode ${i + 1}" }, e.optString("container_extension").ifEmpty { "mp4" }))
            }
        }
        when (val eps = o.opt("episodes")) {
            is org.json.JSONObject -> { val k = eps.keys(); while (k.hasNext()) { val n = k.next(); eps.optJSONArray(n)?.let { a -> addArr(a, n.toIntOrNull() ?: 1) } } }
            is org.json.JSONArray -> for (i in 0 until eps.length()) { eps.optJSONArray(i)?.let { a -> addArr(a, i + 1) } }
        }
        if (out.isEmpty()) return null
        out.sortWith(compareBy<E>({ it.season }, { it.num }))
        val e = out.firstOrNull { it.id == last } ?: out.first()
        return Repo.episodeUrl(pl, e.id, e.ext) to "S${e.season} E${e.num}  ·  ${e.title}"
    }

    private fun open(it: Item) {
        when (val o = it.obj) {
            is LiveChannel -> {
                // the channel keeps playing: full screen takes over the same stream (no new start)
                launching = true
                startActivity(Intent(this, LiveActivity::class.java).putExtra("streamId", o.streamId).putExtra("full", true))
                finish()
            }
            is Movie -> PlayerActivity.start(this, listOf(VodItem.movie(pl, o)), 0, 1)
            is Series -> { stopPreview(); startActivity(Intent(this, SeriesDetailActivity::class.java).putExtra("id", o.seriesId)) }
        }
    }

    private fun setBusy(text: String?) {
        findViewById<View>(R.id.pvBusy).show(text != null)
        if (text != null) findViewById<TextView>(R.id.pvBusyText).text = text
    }

    private fun renderStatus(s: PStatus) {
        if (previewing == null) return
        when (s.state) {
            PStatus.LOADING -> setBusy("Loading")
            PStatus.RECONNECTING -> setBusy("Reconnecting")
            PStatus.ERROR -> setBusy("Not Available Right Now")
            PStatus.PLAYING -> setBusy(null)
            else -> {}
        }
    }

    private fun stopPreview() {
        infoJob?.cancel()
        if (previewing == null) return
        PlayerHub.player().removeListener(frameListener)
        PlayerHub.stopIfOwner(this)
        markPlaying(previewing, null)
        previewing = null
        pv.player = null
        findViewById<View>(R.id.pvCover).show(true)
        setBusy(null)
    }

    override fun onStart() {
        super.onStart()
        launching = false
        // back from a film or a series: the preview shows what was last chosen, ready for OK
        if (previewing == null) {
            findViewById<TextView>(R.id.pvKind).text = "PREVIEW"
            findViewById<TextView>(R.id.pvTitle).text = "Nothing Playing Yet"
            findViewById<TextView>(R.id.pvSub).text = "Choose a result and press OK to watch it here."
            findViewById<View>(R.id.pvProg).show(false); findViewById<View>(R.id.pvNext).show(false); findViewById<View>(R.id.pvBadge).show(false)
            findViewById<TextView>(R.id.pvKeys).text = "Preview"
            findViewById<ImageView>(R.id.pvCover).apply { animate().cancel(); alpha = 0.5f; visibility = View.VISIBLE; setImageResource(R.drawable.live_play_big); scaleType = ImageView.ScaleType.CENTER; setPadding(0, 0, 0, 0) }
        }
    }

    override fun onStop() {
        super.onStop()
        if (launching) {
            infoJob?.cancel()
            if (previewing != null) PlayerHub.player().removeListener(frameListener)
            pv.player = null
            previewing = null
        } else stopPreview()
    }
}

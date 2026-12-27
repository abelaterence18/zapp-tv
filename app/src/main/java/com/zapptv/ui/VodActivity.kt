package com.zapptv.ui

import android.content.Intent
import android.os.Bundle
import android.widget.ImageView
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.zapptv.R
import com.zapptv.core.Norm
import com.zapptv.core.Prefs
import com.zapptv.data.Category
import com.zapptv.data.Kind
import com.zapptv.data.Movie
import com.zapptv.data.Playlist
import com.zapptv.data.Repo
import com.zapptv.data.Series
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

private val MOVIE_DIFF = object : DiffUtil.ItemCallback<Movie>() {
    override fun areItemsTheSame(a: Movie, b: Movie) = a.streamId == b.streamId
    override fun areContentsTheSame(a: Movie, b: Movie) = a == b
}
private val SERIES_DIFF = object : DiffUtil.ItemCallback<Series>() {
    override fun areItemsTheSame(a: Series, b: Series) = a.seriesId == b.seriesId
    override fun areContentsTheSame(a: Series, b: Series) = a == b
}

/** Movies or Series browser: categories on the left, paged poster grid on the right. */
class VodActivity : BaseActivity() {
    companion object {
        const val ALL = "__all"; const val RECENT = "__recent"; const val FAV = "__fav"; const val CONT = "__cont"
    }

    private var kind = Kind.MOVIE
    private lateinit var pl: Playlist
    private lateinit var grid: RecyclerView
    private lateinit var catsView: RecyclerView
    private var span = 6
    private val catAdapter = CatListAdapter(
        onSelect = { selectCat(it, focusGrid = true) },
        onFocusSelect = { c -> focusJob?.cancel(); focusJob = lifecycleScope.launch { delay(350); selectCat(c, false) } },
        onRight = { grid.post { grid.getChildAt(0)?.requestFocus() } }
    )
    private var focusJob: Job? = null
    private var pageJob: Job? = null
    private var unlocked = false

    private val movieAdapter by lazy {
        PosterAdapter(MOVIE_DIFF, { PosterInfo(it.streamId, it.name, it.cover, it.rating) }, { openMovie(it) }, { focusCats() }, { span }).also { a ->
            // hold OK on a film: mark it watched / not watched (and in Continue Watching also remove it)
            a.onLongPress = { m -> movieOptions(m); true }   // Favourites card, with watched / Continue Watching under it
        }
    }
    private val seriesAdapter by lazy {
        PosterAdapter(SERIES_DIFF, { PosterInfo(it.seriesId, it.name, it.cover, it.rating) }, { openSeries(it) }, { focusCats() }, { span }).also { a ->
            a.onLongPress = { s -> seriesOptions(s); true }
        }
    }

    /** hold OK on a film: the Favourites card, with watched / Continue Watching under it */
    private fun movieOptions(m: Movie) {
        if (!::pl.isInitialized) return
        val seen = movieAdapter.marks[m.streamId]?.pct == -1
        val extras = ArrayList<Pair<String, () -> Unit>>()
        extras.add((if (seen) "Mark as Not Watched" else "✓  Mark as Watched") to {
            lifecycleScope.launch {
                Watched.setMovie(pl.id, m.streamId, m.name, m.cover, !seen)
                refreshMarks()
                toast(if (seen) "Marked as not watched" else "Marked as watched")
            }; Unit
        })
        if (catAdapter.selected == CONT) extras.add("Remove from Continue Watching" to {
            askRemove(m.name, confirm = false) { Repo.db.user().removeHistory(pl.id, Kind.MOVIE, m.streamId) }
        })
        FavSheet.show(this, pl.id, Kind.MOVIE, m.streamId, m.name, m.cover, extras) { now -> favChanged(now) }
    }

    private fun seriesOptions(s: Series) {
        if (!::pl.isInitialized) return
        val extras = ArrayList<Pair<String, () -> Unit>>()
        if (catAdapter.selected == CONT) extras.add("Remove from Continue Watching" to {
            askRemove(s.name, confirm = false) {
                Repo.db.user().removeHistory(pl.id, Kind.SERIES, s.seriesId)
                Repo.db.user().removeEpisodeHistory(pl.id, "${s.seriesId}|%")
            }
        })
        FavSheet.show(this, pl.id, Kind.SERIES, s.seriesId, s.name, s.cover, extras) { now -> favChanged(now) }
    }

    /** taken out while looking at ★ Favourites: the grid follows at once (focus stays in place) */
    private fun favChanged(now: Boolean) {
        if (!now && catAdapter.selected == FAV) doRemove(null) { }
    }

    /** the ✓ / progress marks on the posters, read again whenever you come back to this screen */
    private fun refreshMarks() {
        if (!::pl.isInitialized) return
        val pid = pl.id
        lifecycleScope.launch {
            if (kind == Kind.MOVIE) movieAdapter.marks = Watched.movieMarks(pid)
            else seriesAdapter.marks = Watched.seriesMarks(pid)
        }
    }

    /** Long press in Continue watching: remove the title and forget where you stopped. */
    private fun askRemove(name: String, confirm: Boolean = true, remove: suspend () -> Unit) {
        if (!confirm) { doRemove(remove = remove); return }
        Dialogs.choose(this, name, listOf("Remove from Continue Watching", "Cancel")) { w ->
            if (w == 0) doRemove(remove = remove)
        }
    }

    private fun doRemove(note: String? = "Removed – it will start from the beginning next time", remove: suspend () -> Unit) {
        run {
            val pos = grid.focusedChild?.let { grid.getChildAdapterPosition(it) }?.takeIf { it >= 0 } ?: 0
            lifecycleScope.launch {
                remove()
                val a: androidx.paging.PagingDataAdapter<*, *> = if (kind == Kind.MOVIE) movieAdapter else seriesAdapter
                // after the list reloads: the title that moved into this place gets the focus, or the folder if the list is empty
                lateinit var once: () -> Unit
                once = {
                    a.removeOnPagesUpdatedListener(once)
                    grid.post {
                        if (a.itemCount == 0) focusCats()
                        else {
                            val t = minOf(pos, a.itemCount - 1)
                            grid.scrollToPosition(t)
                            grid.post { grid.findViewHolderForAdapterPosition(t)?.itemView?.requestFocus() ?: focusCats() }
                        }
                    }
                }
                a.addOnPagesUpdatedListener(once)
                grid.requestFocus()
                a.refresh()
                refreshMarks()
                note?.let { toast(it) }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_vod)
        kind = intent.getIntExtra("kind", Kind.MOVIE)
        grid = findViewById(R.id.grid)
        catsView = findViewById(R.id.cats)
        findViewById<TextView>(R.id.title).text = if (kind == Kind.MOVIE) "Movies" else "Series"
        findViewById<ImageView>(R.id.icon).setImageResource(if (kind == Kind.MOVIE) R.drawable.ic_movie else R.drawable.ic_series)
        findViewById<android.view.View>(R.id.searchBtn).setOnClickListener {
            startActivity(Intent(this, SearchActivity::class.java).putExtra("kind", kind))
        }
        catsView.layoutManager = CenterLayoutManager(this, steady = true)
        catsView.adapter = catAdapter
        window.decorView.viewTreeObserver.addOnGlobalFocusChangeListener { _, now ->
            catAdapter.focusInside = now != null && isInside(now, catsView)
            keepPosters(now)
        }
        catsView.itemAnimator = null
        grid.itemAnimator = null
        grid.setHasFixedSize(true)
        grid.setItemViewCacheSize(18)
        grid.post {
            span = maxOf(4, (grid.width / dp(124)))
            grid.layoutManager = PosterGridManager(this, span)
            grid.adapter = if (kind == Kind.MOVIE) movieAdapter else seriesAdapter
            lifecycleScope.launch { load() }
        }
    }

    /** the poster that has the highlight, -1 while it is anywhere else */
    private var posterAt = -1

    /** Search is only reached from the top row. If a poster vanishes under the highlight (the list was renewed), Android
     *  hands it to the Search button: it goes back to the posters at once. */
    private fun keepPosters(now: android.view.View?) {
        if (now == null) return
        if (isInside(now, grid)) { grid.findContainingItemView(now)?.let { v -> posterAt = grid.getChildAdapterPosition(v) }; return }
        val at = posterAt
        posterAt = -1
        if (now.id != R.id.searchBtn || at < span) return
        grid.post {
            val to = minOf(at, (grid.adapter?.itemCount ?: 0) - 1)
            if (to < 0 || !now.hasFocus()) return@post
            val v = grid.findViewHolderForAdapterPosition(to)?.itemView
            if (v != null) v.requestFocus()
            else { grid.scrollToPosition(to); grid.post { if (now.hasFocus()) grid.findViewHolderForAdapterPosition(to)?.itemView?.requestFocus() } }
        }
    }

    /** LEFT from the posters: back to the SAME category (never a random one). */
    private fun focusCats() {
        catAdapter.suppressUntil = System.currentTimeMillis() + 1200
        val i = catAdapter.items.indexOfFirst { it.catId == catAdapter.selected }.coerceAtLeast(0)
        val vh = catsView.findViewHolderForAdapterPosition(i)
        if (vh != null) vh.itemView.requestFocus()
        else {
            (catsView.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(i, catsView.height / 3)
            catsView.post { catsView.findViewHolderForAdapterPosition(i)?.itemView?.requestFocus() }
        }
    }

    private fun isInside(v: android.view.View, parent: android.view.View): Boolean {
        var p: android.view.ViewParent? = v.parent
        while (p != null) { if (p === parent) return true; p = p.parent }
        return false
    }

    private suspend fun buildCats(): List<Category> {
        val count = if (kind == Kind.MOVIE) pl.movieCount else pl.seriesCount
        val hidden = Prefs.hiddenCats.split('\n').toSet()
        val real = Repo.db.categories().list(pl.id, kind).filter { "${pl.id}:${it.catId}" !in hidden }
        return listOf(
            Category(pl.id, kind, CONT, "Continue Watching", -4, 0),
            Category(pl.id, kind, RECENT, "Recently Added", -3, 0),
            Category(pl.id, kind, FAV, "★ Favourites", -2, 0),
            Category(pl.id, kind, ALL, "All", -1, count)
        ) + real
    }

    /** A playlist update finished while this screen is open: folders and counts refresh in place. */
    private var seenImport = 0L
    private fun watchUpdates() {
        seenImport = maxOf(seenImport, com.zapptv.data.Importer.state.value.finishedAt)
        lifecycleScope.launch {
            repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
                com.zapptv.data.Importer.state.collect { st ->
                    if (st.running || st.finishedAt <= seenImport || !::pl.isInitialized) return@collect
                    seenImport = st.finishedAt
                    if (st.error.isNotEmpty()) return@collect
                    pl = Repo.active() ?: return@collect
                    findViewById<TextView>(R.id.count).text = "%,d".format(if (kind == Kind.MOVIE) pl.movieCount else pl.seriesCount)
                    val fresh = buildCats()
                    if (FolderDiff.same(catAdapter.items, fresh)) return@collect
                    val old = catAdapter.items
                    catAdapter.items = fresh
                    FolderDiff.apply(old, fresh, catAdapter)
                    if (fresh.none { it.catId == catAdapter.selected }) selectCat(fresh[3], false)
                }
            }
        }
    }

    private suspend fun load() {
        pl = Repo.active() ?: run { finish(); return }
        val count = if (kind == Kind.MOVIE) pl.movieCount else pl.seriesCount
        findViewById<TextView>(R.id.count).text = "%,d".format(count)
        catAdapter.items = buildCats()
        refreshMarks()
        watchUpdates()
        catAdapter.labeler = { if (Prefs.lockAdult && Norm.isAdult(it.name)) "🔒 ${it.name}" else it.name }
        catAdapter.notifyDataSetChanged()
        selectCat(catAdapter.items[3], false)
        catsView.post { catsView.findViewHolderForAdapterPosition(3)?.itemView?.requestFocus() }
    }

    private fun selectCat(c: Category, focusGrid: Boolean) {
        if (Prefs.lockAdult && !unlocked && Norm.isAdult(c.name)) {
            Dialogs.pin(this) { unlocked = true; selectCat(c, focusGrid) }; return
        }
        catAdapter.select(c.catId)
        pageJob?.cancel()
        val pid = pl.id
        val cfg = PagingConfig(pageSize = span * 6, prefetchDistance = span * 4, enablePlaceholders = true, initialLoadSize = span * 10)
        pageJob = lifecycleScope.launch {
            if (kind == Kind.MOVIE) {
                val d = Repo.db.movies()
                Pager(cfg) {
                    when (c.catId) { ALL -> d.pageAll(pid); RECENT -> d.pageRecent(pid); FAV -> d.pageFav(pid); CONT -> d.pageContinue(pid); else -> d.pageCat(pid, c.catId) }
                }.flow.collectLatest { movieAdapter.submitData(it) }
            } else {
                val d = Repo.db.series()
                Pager(cfg) {
                    when (c.catId) { ALL -> d.pageAll(pid); RECENT -> d.pageRecent(pid); FAV -> d.pageFav(pid); CONT -> d.pageContinue(pid); else -> d.pageCat(pid, c.catId) }
                }.flow.collectLatest { seriesAdapter.submitData(it) }
            }
        }
        grid.scrollToPosition(0)
        if (focusGrid) grid.postDelayed({ grid.getChildAt(0)?.requestFocus() }, 300)
    }

    override fun onResume() {
        super.onResume()
        catAdapter.suppressUntil = System.currentTimeMillis() + 1200
        refreshMarks()
    }

    private fun openMovie(m: Movie) {
        startActivity(Intent(this, MovieDetailActivity::class.java).putExtra("id", m.streamId))
    }

    private fun openSeries(s: Series) {
        startActivity(Intent(this, SeriesDetailActivity::class.java).putExtra("id", s.seriesId))
    }
}

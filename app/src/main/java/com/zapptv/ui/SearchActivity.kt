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

/** Instant search across up to 300k items (indexed, normalised names; accents and symbols ignored). */
class SearchActivity : BaseActivity() {
    override val hasTextFields = true
    private class Item(val id: String, val name: String, val image: String)
    private lateinit var pl: Playlist
    private var job: Job? = null
    private var only = -1

    private inner class ResAdapter(val layout: Int, val onClick: (Item) -> Unit) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        var items: List<Item> = emptyList()
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val v = LayoutInflater.from(parent.context).inflate(layout, parent, false)
            if (layout == R.layout.item_poster) { v.layoutParams = v.layoutParams.apply { width = dp(132) }; v.findViewById<View>(R.id.posterFrame)?.clipToOutline = true }
            return object : RecyclerView.ViewHolder(v) {}
        }
        override fun getItemCount() = items.size
        override fun onBindViewHolder(h: RecyclerView.ViewHolder, pos: Int) {
            val it = items[pos]
            h.itemView.findViewById<TextView>(R.id.name).text = it.name
            h.itemView.findViewById<ImageView>(R.id.img).load(it.image.ifEmpty { null }) { size(200, 300); error(if (layout == R.layout.item_poster) R.drawable.ic_movie else R.drawable.ic_tv) }
            h.itemView.findViewById<View>(R.id.rating)?.show(false)
            h.itemView.setOnClickListener { _ -> onClick(it) }
        }
    }

    // a channel opened from search replaces the search screen: BACK from Live TV goes home, not back here
    private val liveAd by lazy { ResAdapter(R.layout.item_search_live) { remember(); startActivity(Intent(this, LiveActivity::class.java).putExtra("streamId", it.id).putExtra("full", true)); finish() } }
    private val movieAd by lazy { ResAdapter(R.layout.item_poster) { remember(); startActivity(Intent(this, MovieDetailActivity::class.java).putExtra("id", it.id)) } }
    private val seriesAd by lazy { ResAdapter(R.layout.item_poster) { remember(); startActivity(Intent(this, SeriesDetailActivity::class.java).putExtra("id", it.id)) } }

    // ------------------------------------------------------------------ recent searches & suggestions
    private fun history(): List<String> = Prefs.searchHistory.split('\n').filter { it.isNotBlank() }

    /** Saves what was typed (exactly as typed) at the top of the recent searches. */
    private fun remember() {
        val t = findViewById<EditText>(R.id.query).text.toString().trim()
        if (t.length < 2) return
        Prefs.searchHistory = (listOf(t) + history().filter { !it.equals(t, true) }).take(15).joinToString("\n")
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

    /** While typing: names that match, as suggestions you can pick – the text you typed is never altered. */
    private fun showSuggestions(names: List<String>, typed: String) {
        val row = findViewById<android.widget.LinearLayout>(R.id.sugRow)
        row.removeAllViews()
        val pick = names.map { it.trim() }.filter { it.isNotEmpty() && !it.equals(typed, true) }.distinctBy { it.lowercase() }.take(8)
        findViewById<TextView>(R.id.sugLabel).apply { text = "Suggestions"; show(pick.isNotEmpty()) }
        findViewById<View>(R.id.sugScroll).show(pick.isNotEmpty())
        for (n in pick) row.addView(chip(n, { setQuery(n) }))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_search)
        only = intent.getIntExtra("kind", -1)
        fun setup(id: Int, ad: RecyclerView.Adapter<*>) {
            val rv = findViewById<RecyclerView>(id)
            rv.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
            rv.adapter = ad
            rv.itemAnimator = null
        }
        setup(R.id.live, liveAd); setup(R.id.movies, movieAd); setup(R.id.series, seriesAd)
        val q = findViewById<EditText>(R.id.query)
        q.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) { search(s?.toString().orEmpty()) }
        })
        q.setOnEditorActionListener { _, _, _ ->
            remember()
            (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).hideSoftInputFromWindow(q.windowToken, 0)
            true
        }
        q.requestFocus()
        showHistory()
        lifecycleScope.launch {
            pl = Repo.active() ?: run { finish(); return@launch }
            // the instant search index is made while you start typing
            com.zapptv.data.SearchIndex.prepare(pl.id, only == -1 || only == Kind.LIVE, only == -1 || only == Kind.MOVIE, only == -1 || only == Kind.SERIES)
        }
    }

    private fun search(text: String) {
        job?.cancel()
        val key = Norm.searchKey(text)
        val hint = findViewById<TextView>(R.id.hint)
        if (key.length < 2) { hint.text = "Type at least 2 letters"; show(emptyList(), emptyList(), emptyList()); showHistory(); return }
        job = lifecycleScope.launch {
            delay(150)            // instant search: only a short pause so a fast typist is not searched letter by letter
            if (!::pl.isInitialized) return@launch
            val SI = com.zapptv.data.SearchIndex
            val live = if (only == -1 || only == Kind.LIVE) SI.live(pl.id, key, 80).map { Item(it.streamId, it.name, it.logo) } else emptyList()
            val movies = if (only == -1 || only == Kind.MOVIE) SI.movies(pl.id, key, 80).map { Item(it.streamId, it.name, it.cover) } else emptyList()
            val series = if (only == -1 || only == Kind.SERIES) SI.series(pl.id, key, 80).map { Item(it.seriesId, it.name, it.cover) } else emptyList()
            show(live, movies, series)
            showSuggestions((live.take(4) + movies.take(3) + series.take(3)).map { it.name }, text.trim())
            hint.text = if (live.isEmpty() && movies.isEmpty() && series.isEmpty()) "Nothing found" else "${live.size} channels • ${movies.size} movies • ${series.size} series"
        }
    }

    private fun show(live: List<Item>, movies: List<Item>, series: List<Item>) {
        liveAd.items = live; liveAd.notifyDataSetChanged()
        movieAd.items = movies; movieAd.notifyDataSetChanged()
        seriesAd.items = series; seriesAd.notifyDataSetChanged()
        findViewById<View>(R.id.labelLive).show(live.isNotEmpty()); findViewById<View>(R.id.live).show(live.isNotEmpty())
        findViewById<View>(R.id.labelMovies).show(movies.isNotEmpty()); findViewById<View>(R.id.movies).show(movies.isNotEmpty())
        findViewById<View>(R.id.labelSeries).show(series.isNotEmpty()); findViewById<View>(R.id.series).show(series.isNotEmpty())
    }
}

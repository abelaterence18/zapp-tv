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
            if (layout == R.layout.item_poster) v.layoutParams = v.layoutParams.apply { width = dp(132) }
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

    private val liveAd by lazy { ResAdapter(R.layout.item_search_live) { startActivity(Intent(this, LiveActivity::class.java).putExtra("streamId", it.id).putExtra("full", true)) } }
    private val movieAd by lazy { ResAdapter(R.layout.item_poster) { startActivity(Intent(this, MovieDetailActivity::class.java).putExtra("id", it.id)) } }
    private val seriesAd by lazy { ResAdapter(R.layout.item_poster) { startActivity(Intent(this, SeriesDetailActivity::class.java).putExtra("id", it.id)) } }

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
        q.requestFocus()
        lifecycleScope.launch { pl = Repo.active() ?: run { finish(); return@launch } }
    }

    private fun search(text: String) {
        job?.cancel()
        val key = Norm.searchKey(text)
        val hint = findViewById<TextView>(R.id.hint)
        if (key.length < 2) { hint.text = "Type at least 2 letters"; show(emptyList(), emptyList(), emptyList()); return }
        job = lifecycleScope.launch {
            delay(350)
            if (!::pl.isInitialized) return@launch
            hint.text = "Searching…"
            val like = "%" + key.replace(" ", "%") + "%"
            val db = Repo.db
            val live = if (only == -1 || only == Kind.LIVE) db.live().search(pl.id, like, 80).map { Item(it.streamId, it.name, it.logo) } else emptyList()
            val movies = if (only == -1 || only == Kind.MOVIE) db.movies().search(pl.id, like, 80).map { Item(it.streamId, it.name, it.cover) } else emptyList()
            val series = if (only == -1 || only == Kind.SERIES) db.series().search(pl.id, like, 80).map { Item(it.seriesId, it.name, it.cover) } else emptyList()
            show(live, movies, series)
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

package com.zapptv.ui

import android.content.Intent
import android.os.Bundle
import android.util.LruCache
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingDataAdapter
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.zapptv.R
import com.zapptv.data.Category
import com.zapptv.data.EpgProgramme
import com.zapptv.data.Kind
import com.zapptv.data.LiveChannel
import com.zapptv.data.Playlist
import com.zapptv.data.Repo
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

private val GUIDE_DIFF = object : DiffUtil.ItemCallback<LiveChannel>() {
    override fun areItemsTheSame(a: LiveChannel, b: LiveChannel) = a.streamId == b.streamId
    override fun areContentsTheSame(a: LiveChannel, b: LiveChannel) = a == b
}

class GuideActivity : BaseActivity() {
    private lateinit var pl: Playlist
    private lateinit var rows: RecyclerView
    private lateinit var ruler: TimeRulerView
    private lateinit var info: TextView
    private val st = GuideState()
    private val adapter = RowAdapter()
    private val cache = LruCache<String, List<EpgProgramme>>(300)
    private var cats: List<Category> = emptyList()
    private var cat = LiveActivity.CAT_ALL
    private var pageJob: Job? = null
    private val step = 30 * 60_000L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_guide)
        rows = findViewById(R.id.rows)
        ruler = findViewById(R.id.ruler)
        info = findViewById(R.id.progInfo)
        st.accent = attrColor(R.attr.zAccent); st.block = attrColor(R.attr.zPanel2); st.blockNow = blend(st.block, st.accent)
        st.text = attrColor(R.attr.zText); st.textDim = attrColor(R.attr.zTextDim)
        st.pxPerMin = dp(6).toFloat()
        resetToNow()
        ruler.state = st
        rows.layoutManager = LinearLayoutManager(this)
        rows.adapter = adapter
        rows.itemAnimator = null
        rows.setHasFixedSize(true)
        rows.setItemViewCacheSize(16)

        findViewById<Button>(R.id.nowBtn).setOnClickListener { resetToNow(); refreshAll() }
        findViewById<Button>(R.id.catBtn).setOnClickListener { chooseCategory() }

        lifecycleScope.launch {
            pl = Repo.active() ?: run { finish(); return@launch }
            cats = listOf(
                Category(pl.id, Kind.LIVE, LiveActivity.CAT_ALL, "All Channels", 0, 0),
                Category(pl.id, Kind.LIVE, LiveActivity.CAT_FAV, "★ Favourites", 0, 0)
            ) + Repo.db.categories().list(pl.id, Kind.LIVE)
            if (com.zapptv.epg.GuideStore.programmeCount() == 0) info.text = "No TV Guide data yet. It loads automatically after a playlist update, or go to Settings → TV Guide → Update now."
            load()
        }
    }

    private fun blend(a: Int, b: Int): Int {
        fun ch(x: Int, s: Int) = (x shr s) and 0xFF
        val r = (ch(a, 16) * 3 + ch(b, 16)) / 4; val g = (ch(a, 8) * 3 + ch(b, 8)) / 4; val bl = (ch(a, 0) * 3 + ch(b, 0)) / 4
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or bl
    }

    private fun resetToNow() {
        val now = System.currentTimeMillis()
        st.start = (now / step) * step - step
        st.focusTime = now
        updateDay()
    }

    private fun updateDay() { findViewById<TextView>(R.id.dayLabel).text = Fmt.day(st.start + step) }

    private fun load() {
        findViewById<Button>(R.id.catBtn).text = cats.firstOrNull { it.catId == cat }?.name ?: "All Channels"
        pageJob?.cancel()
        val pid = pl.id
        val d = Repo.db.live()
        pageJob = lifecycleScope.launch {
            Pager(PagingConfig(pageSize = 40, prefetchDistance = 20, enablePlaceholders = true)) {
                when (cat) { LiveActivity.CAT_ALL -> d.pageAll(pid); LiveActivity.CAT_FAV -> d.pageFav(pid); else -> d.pageCat(pid, cat) }
            }.flow.collectLatest { adapter.submitData(it) }
        }
        rows.postDelayed({ rows.getChildAt(0)?.requestFocus() }, 400)
    }

    private fun chooseCategory() {
        Dialogs.choose(this, "Category", cats.map { it.name }, cats.indexOfFirst { it.catId == cat }) { w -> cat = cats[w].catId; load() }
    }

    private fun refreshAll() {
        ruler.invalidate()
        updateDay()
        for (i in 0 until rows.childCount) {
            val vh = rows.getChildViewHolder(rows.getChildAt(i)) as? RowAdapter.VH ?: continue
            vh.bindProgrammes()
        }
    }

    private fun visibleWidthMs(): Long = ((ruler.width / st.pxPerMin) * 60_000L).toLong()

    private fun showInfo(ch: LiveChannel, p: EpgProgramme?) {
        info.text = if (p == null) "${ch.name}: no programme information"
        else "${Fmt.dayTime(p.start)} – ${Fmt.time(p.stop)}   ${p.title}\n${p.descr}"
    }

    inner class RowAdapter : PagingDataAdapter<LiveChannel, RowAdapter.VH>(GUIDE_DIFF) {
        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val num: TextView = v.findViewById(R.id.num)
            val logo: ImageView = v.findViewById(R.id.logo)
            val name: TextView = v.findViewById(R.id.name)
            val row: EpgRowView = v.findViewById(R.id.row)
            var ch: LiveChannel? = null
            var job: Job? = null

            fun bindProgrammes() {
                val c = ch ?: return
                row.invalidate()
                if (c.epgId.isEmpty()) { row.emptyText = "No TV Guide linked"; row.programmes = emptyList(); return }
                row.emptyText = ""
                val from = st.start - 3 * 3600_000L
                val to = st.start + 12 * 3600_000L
                val key = "${c.epgId}|${from / 3600_000L}"
                cache.get(key)?.let { row.programmes = it; return }
                job?.cancel()
                job = lifecycleScope.launch {
                    val list = com.zapptv.epg.GuideStore.range(c.epgId, from, to)
                    cache.put(key, list)
                    if (ch === c) row.programmes = list
                }
            }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val vh = VH(LayoutInflater.from(parent.context).inflate(R.layout.item_guide_row, parent, false))
            vh.row.state = st
            vh.itemView.setOnFocusChangeListener { _, has ->
                vh.row.rowFocused = has
                if (has) vh.ch?.let { showInfo(it, vh.row.programmeAt(st.focusTime)) }
            }
            vh.itemView.setOnKeyListener { _, k, e ->
                if (e.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                val ch = vh.ch ?: return@setOnKeyListener false
                when (k) {
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        val cur = vh.row.programmeAt(st.focusTime)
                        val next = vh.row.programmes.firstOrNull { it.start >= (cur?.stop ?: (st.focusTime + 1)) }
                        st.focusTime = next?.start ?: (st.focusTime + step)
                        if (st.focusTime > st.start + visibleWidthMs() - step) { st.start += step * 2; refreshAll() }
                        else for (i in 0 until rows.childCount) rows.getChildAt(i).findViewById<EpgRowView>(R.id.row)?.invalidate()
                        showInfo(ch, vh.row.programmeAt(st.focusTime))
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        val cur = vh.row.programmeAt(st.focusTime)
                        val prev = vh.row.programmes.lastOrNull { it.stop <= (cur?.start ?: st.focusTime) }
                        val nt = prev?.start ?: (st.focusTime - step)
                        val minT = System.currentTimeMillis() - 6 * 3600_000L
                        if (nt < minT) return@setOnKeyListener true
                        st.focusTime = maxOf(nt, if (prev != null && prev.start < st.start) prev.start else nt)
                        if (st.focusTime < st.start) { st.start = (st.focusTime / step) * step; refreshAll() }
                        else for (i in 0 until rows.childCount) rows.getChildAt(i).findViewById<EpgRowView>(R.id.row)?.invalidate()
                        showInfo(ch, vh.row.programmeAt(st.focusTime))
                        true
                    }
                    else -> false
                }
            }
            vh.itemView.setOnClickListener {
                val ch = vh.ch ?: return@setOnClickListener
                val p = vh.row.programmeAt(st.focusTime)
                val now = System.currentTimeMillis()
                if (p == null || (p.start <= now && p.stop > now)) watch(ch)
                else AlertDialog.Builder(this@GuideActivity).setTitle(p.title)
                    .setMessage("${ch.name}\n${Fmt.dayTime(p.start)} – ${Fmt.time(p.stop)}\n\n${p.descr}")
                    .setPositiveButton("Watch channel now") { _, _ -> watch(ch) }
                    .setNegativeButton("Close", null).show()
            }
            return vh
        }

        override fun onBindViewHolder(h: VH, pos: Int) {
            val c = getItem(pos)
            h.ch = c
            h.job?.cancel()
            if (c == null) { h.num.text = ""; h.name.text = ""; h.logo.setImageDrawable(null); h.row.programmes = emptyList(); return }
            h.num.text = c.num.toString()
            h.name.text = c.name
            h.logo.load(c.logo.ifEmpty { null }) { size(100 * 2, 68 * 2); scale(coil.size.Scale.FIT); precision(coil.size.Precision.INEXACT); error(R.drawable.ic_tv) }
            h.bindProgrammes()
        }
    }

    private fun watch(ch: LiveChannel) {
        startActivity(Intent(this, LiveActivity::class.java).putExtra("streamId", ch.streamId).putExtra("full", true))
    }
}

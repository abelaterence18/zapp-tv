package com.zapptv.ui

import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.zapptv.R
import com.zapptv.core.Norm
import com.zapptv.core.Prefs
import com.zapptv.data.LiveChannel
import com.zapptv.data.Playlist
import com.zapptv.data.Repo
import com.zapptv.epg.EpgImporter
import com.zapptv.football.Football
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Calendar

/**
 * Football weekend: every fixture of the selected competitions with the channel(s) that show it,
 * found in YOUR playlist. Press a channel chip to start watching instantly.
 */
class FootballActivity : BaseActivity() {
    private sealed class Row {
        class Header(val text: String) : Row()
        class Game(val m: Football.Match) : Row()
    }

    private lateinit var pl: Playlist
    private lateinit var list: RecyclerView
    private lateinit var info: TextView
    private var rows: List<Row> = emptyList()
    private var hits: Map<String, List<Football.Hit>> = emptyMap()
    private var matches: List<Football.Match> = emptyList()
    private var from = Football.weekendStart()
    private var days = 4
    private val adapter = MatchAdapter()
    private var loadJob: Job? = null
    private var channelsDone = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_football)
        list = findViewById(R.id.list)
        info = findViewById(R.id.info)
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = adapter
        list.itemAnimator = null

        findViewById<Button>(R.id.btnWeekend).setOnClickListener { from = Football.weekendStart(); days = weekendDays(); load(true) }
        findViewById<Button>(R.id.btnToday).setOnClickListener { from = Football.todayStart(); days = 1; load(true) }
        findViewById<Button>(R.id.btnWeek).setOnClickListener { from = Football.todayStart(); days = 7; load(true) }
        findViewById<Button>(R.id.btnLeagues).setOnClickListener { chooseLeagues() }
        days = weekendDays()

        lifecycleScope.launch {
            pl = Repo.active() ?: run { finish(); return@launch }
            Football.refreshRights()
            load(false)
            // refresh live scores every minute
            while (isActive) { delay(60_000); if (matches.any { it.state == "in" }) load(true, quiet = true) }
        }
        findViewById<Button>(R.id.btnWeekend).requestFocus()
    }

    /** Friday–Monday window from the weekend start. */
    private fun weekendDays(): Int {
        val c = Calendar.getInstance().apply { timeInMillis = Football.weekendStart() }
        return when (c.get(Calendar.DAY_OF_WEEK)) { Calendar.FRIDAY -> 4; Calendar.SATURDAY -> 3; Calendar.SUNDAY -> 2; Calendar.MONDAY -> 1; else -> 4 }
    }

    private fun load(force: Boolean, quiet: Boolean = false) {
        loadJob?.cancel()
        loadJob = lifecycleScope.launch {
            if (!quiet) info.text = "Loading fixtures…"
            matches = Football.fixtures(from, days, force)
            buildRows()
            if (matches.isEmpty()) { info.text = "No matches found for these days (check your internet connection or the competitions filter)."; return@launch }
            info.text = "${matches.size} matches • finding channels in your playlist…"
            channelsDone = false
            hits = try {
                kotlinx.coroutines.withTimeoutOrNull(60_000) { Football.findChannels(applicationContext, pl, matches) } ?: emptyMap()
            } catch (e: Exception) { emptyMap() }
            channelsDone = true
            adapter.notifyDataSetChanged()
            val found = hits.values.count { it.isNotEmpty() }
            val epgNote = if (Prefs.epgLastUpdated == 0L) "  •  Tip: load the TV guide (Settings → TV Guide) for exact channel matches." else ""
            info.text = "${matches.size} matches • channels found for $found • ${Fmt.day(from)}${if (days > 1) " – " + Fmt.day(from + (days - 1) * 86400_000L) else ""}$epgNote"
            if (Prefs.epgLastUpdated == 0L && !EpgImporter.state.value.running) {
                androidx.lifecycle.ProcessLifecycleOwner.get().lifecycleScope.launch { EpgImporter.importAll(applicationContext) }
            }
        }
    }

    private fun buildRows() {
        val out = ArrayList<Row>()
        var lastDay = ""; var lastLeague = ""
        for (m in matches) {
            val day = Fmt.day(m.kickoff)
            if (day != lastDay) { out.add(Row.Header("📅  $day")); lastDay = day; lastLeague = "" }
            if (m.league.slug != lastLeague) { out.add(Row.Header("     ${m.league.name}")); lastLeague = m.league.slug }
            out.add(Row.Game(m))
        }
        rows = out
        adapter.notifyDataSetChanged()
        list.post { list.scrollToPosition(firstUpcoming()) }
    }

    private fun firstUpcoming(): Int {
        val now = System.currentTimeMillis()
        val i = rows.indexOfFirst { it is Row.Game && (it.m.state == "in" || it.m.kickoff > now - 2 * 3600_000L) }
        return maxOf(0, i - 1)
    }

    private fun chooseLeagues() {
        val off = Prefs.footballLeagues.split(',').filter { it.isNotEmpty() }.toSet()
        val all = Football.LEAGUES
        Dialogs.multi(this, "Competitions", all.map { it.name }, BooleanArray(all.size) { all[it].slug !in off }) { sel ->
            Prefs.footballLeagues = all.filterIndexed { i, _ -> !sel[i] }.joinToString(",") { it.slug }
            load(true)
        }
    }

    private fun watch(ch: LiveChannel) {
        startActivity(Intent(this, LiveActivity::class.java).putExtra("streamId", ch.streamId).putExtra("full", true))
    }

    private fun pickChannel(m: Football.Match) {
        Dialogs.input(this, "Search your channels for ${m.home} v ${m.away}", "", "e.g. sky sport, dazn, tnt") { q ->
            lifecycleScope.launch {
                val res = Repo.db.live().search(pl.id, "%" + Norm.searchKey(q).replace(" ", "%") + "%", 150)
                if (res.isEmpty()) { toast("No channel matches \"$q\""); return@launch }
                Dialogs.choose(this@FootballActivity, "Pin channel for this match", res.map { it.name }) { w ->
                    lifecycleScope.launch {
                        Football.pin(m, pl, res[w])
                        hits = hits + (m.id to (listOf(Football.Hit(res[w], Football.Hit.PINNED, "Pinned")) + (hits[m.id] ?: emptyList()).filter { it.ch.streamId != res[w].streamId }))
                        adapter.notifyDataSetChanged()
                        watch(res[w])
                    }
                }
            }
        }
    }

    private fun matchMenu(m: Football.Match) {
        Dialogs.choose(this, "${m.home} v ${m.away}", listOf("Choose / pin a channel…", "Remove pinned channel", "Show all channels found")) { w ->
            when (w) {
                0 -> pickChannel(m)
                1 -> lifecycleScope.launch { Repo.db.user().removePin(m.id); hits = Football.findChannels(applicationContext, pl, matches); adapter.notifyDataSetChanged() }
                2 -> {
                    val h = hits[m.id].orEmpty()
                    if (h.isEmpty()) pickChannel(m)
                    else Dialogs.choose(this, "Channels", h.map { "${it.ch.name}   (${it.label})" }) { i -> watch(h[i].ch) }
                }
            }
        }
    }

    inner class MatchAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        inner class GameVH(v: View) : RecyclerView.ViewHolder(v) {
            val main: View = v.findViewById(R.id.main)
            val time: TextView = v.findViewById(R.id.time)
            val status: TextView = v.findViewById(R.id.status)
            val home: TextView = v.findViewById(R.id.home)
            val away: TextView = v.findViewById(R.id.away)
            val hs: TextView = v.findViewById(R.id.homeScore)
            val aws: TextView = v.findViewById(R.id.awayScore)
            val hl: ImageView = v.findViewById(R.id.homeLogo)
            val al: ImageView = v.findViewById(R.id.awayLogo)
            val chips: LinearLayout = v.findViewById(R.id.chips)
        }

        override fun getItemViewType(position: Int) = if (rows[position] is Row.Header) 0 else 1
        override fun getItemCount() = rows.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inf = LayoutInflater.from(parent.context)
            return if (viewType == 0) object : RecyclerView.ViewHolder(inf.inflate(R.layout.item_match_header, parent, false)) {}
            else GameVH(inf.inflate(R.layout.item_match, parent, false))
        }

        override fun onBindViewHolder(h: RecyclerView.ViewHolder, pos: Int) {
            val r = rows[pos]
            if (r is Row.Header) { (h.itemView as TextView).text = r.text; return }
            val m = (r as Row.Game).m
            val g = h as GameVH
            g.time.text = Fmt.time(m.kickoff)
            g.status.text = when (m.state) { "in" -> "● LIVE"; "post" -> "FT"; else -> m.league.short }
            g.status.setTextColor(if (m.state == "in") 0xFFE53935.toInt() else attrColor(R.attr.zTextDim))
            g.home.text = m.home; g.away.text = m.away
            val showScore = m.state != "pre"
            g.hs.text = if (showScore) m.homeScore else ""; g.aws.text = if (showScore) m.awayScore else ""
            g.hl.load(m.homeLogo.ifEmpty { null }) { size(44, 44) }
            g.al.load(m.awayLogo.ifEmpty { null }) { size(44, 44) }

            val found = hits[m.id].orEmpty()
            g.main.setOnClickListener { if (found.isNotEmpty()) watch(found[0].ch) else pickChannel(m) }
            g.main.setOnKeyListener { _, k, e -> if (e.action == KeyEvent.ACTION_DOWN && Keys.isMenu(k)) { matchMenu(m); true } else false }
            g.main.setOnLongClickListener { matchMenu(m); true }

            g.chips.removeAllViews()
            val inf = LayoutInflater.from(g.chips.context)
            if (found.isEmpty()) {
                val t = inf.inflate(R.layout.item_chip, g.chips, false) as TextView
                t.text = if (!channelsDone) "Searching…" else "🔍  Find channel"
                t.setOnClickListener { pickChannel(m) }
                g.chips.addView(t)
            } else {
                for (hit in found.take(6)) {
                    val t = inf.inflate(R.layout.item_chip, g.chips, false) as TextView
                    val badge = when (hit.kind) { Football.Hit.PINNED -> "📌 "; Football.Hit.EPG_BOTH -> "✓ "; Football.Hit.LSTV -> "📺 "; else -> "" }
                    t.text = badge + hit.ch.name.take(34)
                    t.isSelected = hit.kind <= Football.Hit.LSTV
                    t.setOnClickListener { watch(hit.ch) }
                    t.setOnLongClickListener { matchMenu(m); true }
                    t.setOnKeyListener { _, k, e -> if (e.action == KeyEvent.ACTION_DOWN && Keys.isMenu(k)) { matchMenu(m); true } else false }
                    g.chips.addView(t)
                }
            }
        }
    }
}

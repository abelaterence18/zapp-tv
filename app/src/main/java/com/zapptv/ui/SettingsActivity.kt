package com.zapptv.ui

import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.imageLoader
import com.zapptv.BuildConfig
import com.zapptv.R
import com.zapptv.backup.AppUpdater
import com.zapptv.core.CryptoBox
import com.zapptv.core.Prefs
import com.zapptv.data.Importer
import com.zapptv.data.Repo
import com.zapptv.data.Scheduler
import com.zapptv.epg.EpgImporter
import com.zapptv.epg.EpgPresets
import com.zapptv.epg.EpgSources
import com.zapptv.football.Football
import com.zapptv.player.PlayerHub
import com.zapptv.player.Subtitles
import kotlinx.coroutines.launch

class SettingsActivity : BaseActivity() {
    /**
     * One row = one decision. The row shows only its name and the current choice;
     * what it does is shown in the header while the row is selected (help).
     */
    private class SItem(val title: String, val value: () -> String = { "" }, val help: () -> String = { "" }, val toggle: (() -> Boolean)? = null,
                        /** value rows that mean "switched on" are highlighted exactly like an ON switch */
                        val lit: (() -> Boolean)? = null, val good: Boolean = false,
                        /** a warning colour for the value (0 = none) */
                        val tint: Int = 0, val action: () -> Unit)
    private fun toggle(title: String, help: String, get: () -> Boolean, set: (Boolean) -> Unit, after: (() -> Unit)? = null) =
        SItem(title, { "" }, { help }, get) { set(!get()); refresh(); after?.invoke() }

    private val sections = listOf("Playlists", "Automatic Updates", "Live TV", "Player", "TV Guide (EPG)", "Subtitles", "Appearance", "Low-End Devices", "Backup & Transfer", "AI-SR Upscaling", "About & Updates")
    private val LOW_END = 7; private val BACKUP = 8; private val AISR = 9
    /** order of the sections on screen (the numbers are the sections above) */
    private val order = listOf(6, 0, 1, 4, 3, 2, 5, AISR, LOW_END, BACKUP, 10)
    private fun posOf(id: Int) = order.indexOf(id).coerceAtLeast(0)
    private var section = 0
    private var shownSection = -1
    private var items: List<SItem> = emptyList()
    private lateinit var itemsView: RecyclerView
    private lateinit var secView: RecyclerView
    private val itemAdapter = ItemAdapter()
    private var epgStats = ""
    private var epgStatsAt = 0L
    /** the row last pressed (focus returns there after its dialog) */
    private var lastRow = 0
    private var restoreRow = false
    /** Settings opens on the sections menu (Playlists), not inside the list on the right */
    private var initialFocus = true
    /** while a section repaints itself, the sections column must not take over */
    private var holdSectionUntil = 0L
    private var updatesInfo = ""
    private var hiddenChannels = 0
    private var playlistsCache: List<com.zapptv.data.Playlist> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        lifecycleScope.launch { hiddenChannels = Repo.db.user().hiddenChannelCount() }
        // the TV Guide rows follow a guide update live: "Updating…" while it runs, then the key turns green "Active"
        // and the counts are fresh as soon as it is done (no need to open the key again)
        lifecycleScope.launch {
            var wasRunning = EpgImporter.state.value.running
            EpgImporter.state.collect { st ->
                if (st.running == wasRunning) return@collect
                wasRunning = st.running
                if (!::itemsView.isInitialized || itemsView.isComputingLayout) return@collect
                if (!st.running) { epgStatsAt = 0L; if (section == 4) showSection(4) else refresh() } else refresh()
            }
        }
        secView = findViewById(R.id.sections)
        itemsView = findViewById(R.id.items)
        secView.layoutManager = LinearLayoutManager(this)
        itemsView.layoutManager = LinearLayoutManager(this)
        itemsView.adapter = itemAdapter
        itemsView.itemAnimator = null   // rows are repainted in place: the selected row never loses its focus
        secView.adapter = SecAdapter()
        var wasInSections = true
        window.decorView.viewTreeObserver.addOnGlobalFocusChangeListener { _, now ->
            val inSec = now != null && now.parent === secView
            if (inSec != wasInSections) {
                wasInSections = inSec
                // repainted just after the focus change, never while the list is laying itself out
                secView.post { if (!secView.isComputingLayout) secView.adapter?.notifyItemRangeChanged(0, sections.size, "act") }
            }
        }
        secView.post { secView.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus() }
        showSection(order[0])
    }

    override fun onResume() {
        super.onResume()
        // the AI-SR switch may have been changed in the box's own settings meanwhile
        if (Prefs.aiSrStatus >= com.zapptv.core.AiSr.DIRECT) lifecycleScope.launch {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { com.zapptv.core.AiSr.readState(applicationContext) }?.let { Prefs.aiSrOn = it }
            showSection(section)
        }
        showSection(section)
    }

    /** Repaints values in place so the focused row keeps its focus. */
    private fun refresh() { itemAdapter.notifyItemRangeChanged(0, items.size) }

    /** what a section is about (and its status), shown in the header when no row explains itself */
    private fun sectionInfo(i: Int): String = when (i) {
        0 -> "Choose the playlist to watch, update or edit one, or add a new one."
        1 -> updatesInfo
        2 -> "Channel list, zapping and parental lock."
        3 -> "Buffer, decoder and picture."
        4 -> epgStats
        5 -> "Subtitle look and automatic downloads for movies and series."
        6 -> "Theme and clock."
        LOW_END -> "Lighter settings for slower boxes." + if (Prefs.lowRamBox) "  This box is a slower model – the options marked Recommended help it." else ""
        BACKUP -> "Move your setup to another box. \"Export Everything\" is ready to watch at once; a backup file is small and loads the channels again."
        AISR -> "The box's AI chip sharpens 720p / 1080p video to look closer to 4K. Only some boxes have it."
        else -> "Zapp ${BuildConfig.VERSION_NAME} (build ${BuildConfig.VERSION_CODE})  •  Logins are encrypted with this box's hardware key and never leave it."
    }
    private fun showHelp(text: String) {
        val v = findViewById<TextView>(R.id.secDesc)
        val t = text.ifEmpty { sectionInfo(section) }
        if (v.text.toString() != t) v.text = t
    }
    private var sectionJob: kotlinx.coroutines.Job? = null
    /** the playlist you are watching: the TV Guide section is about its guide */
    private var guidePl: com.zapptv.data.Playlist? = null
    private var guideMany = false
    private var epgStatsFor = ""

    private fun showSection(i: Int) {
        val oldSection = section
        section = i
        // the "selected" mark moves at once (no half-highlighted section left behind)
        if (oldSection != i) { secView.adapter?.notifyItemChanged(posOf(oldSection), "act"); secView.adapter?.notifyItemChanged(posOf(i), "act") }
        // About shows the installed version in its title, always visible
        findViewById<TextView>(R.id.secTitle).text = if (i == 10) "About & Updates  •  Version ${BuildConfig.VERSION_NAME}" else sections[i]
        findViewById<TextView>(R.id.secDesc).text = sectionInfo(i)
        sectionJob?.cancel()
        sectionJob = lifecycleScope.launch {
            if (i == 0) playlistsCache = Repo.db.playlists().all()
            if (i == 1) {
                val last = Repo.db.playlists().all().filter { it.lastUpdated > 0 }.minOfOrNull { it.lastUpdated } ?: 0L
                val next = Scheduler.nextUpdate()
                updatesInfo = "Last update: " + (if (last > 0) Fmt.whenAt(last) else "never") +
                    (if (next > 0) "   •   Next: " + Fmt.whenAt(next) else "")
                findViewById<TextView>(R.id.secDesc).text = sectionInfo(i)
            }
            if (i == 4) {
                guidePl = Repo.active()
                guideMany = Repo.db.playlists().all().size > 1
                if (section == 4) findViewById<TextView>(R.id.secTitle).text = sections[4] + (if (guideMany) "  •  ${guidePl?.name.orEmpty()}" else "")
                // another playlist, another guide or a newer one: counted again
                val k = guidePl?.let { "${it.id}|${com.zapptv.epg.PlaylistGuide.get(it.id)}|${com.zapptv.epg.PlaylistGuide.updated(it.id)}" }.orEmpty()
                if (k != epgStatsFor) { epgStatsFor = k; epgStatsAt = 0L }
            }
            if (i == 4 && System.currentTimeMillis() - epgStatsAt > 60_000) {
                // counting a guide of a million programmes takes a moment on a TV box: the rows never wait for it,
                // the line under the title fills in when the count is ready (and is reused for a minute)
                epgStatsAt = System.currentTimeMillis()
                lifecycleScope.launch {
                    val db = Repo.db
                    val pl = Repo.active()
                    val mapped = pl?.let { db.live().mappedCount(it.id) } ?: 0
                    val own = pl != null && !com.zapptv.epg.PlaylistGuide.followsBox(pl.id)
                    val count = if (own) db.epg().programmeCountOf(pl!!.id) else com.zapptv.epg.GuideStore.programmeCount()
                    val at = if (pl != null) com.zapptv.epg.PlaylistGuide.updated(pl.id) else Prefs.epgLastUpdated
                    epgStats = "${"%,d".format(mapped)} of ${"%,d".format(pl?.liveCount ?: 0)} channels have a guide  •  ${"%,d".format(count)} programmes" +
                        (if (at > 0) "  •  updated ${Fmt.ago(at)}" else "")
                    if (section == 4) findViewById<TextView>(R.id.secDesc).text = sectionInfo(4)
                }
            }
            // a focus change can arrive while the list is laying itself out: the rows are swapped right after that
            while (itemsView.isComputingLayout || secView.isComputingLayout) kotlinx.coroutines.delay(16)
            val newItems = build(i)
            val sameSection = i == shownSection
            val oldSize = items.size
            items = newItems
            if (sameSection) {
                // same section with rows added / removed (e.g. a second update time): repaint in place and stay on the
                // row you changed – never jump to another section
                if (!secView.hasFocus()) holdSectionUntil = System.currentTimeMillis() + 800
                val common = minOf(oldSize, newItems.size)
                itemAdapter.notifyItemRangeChanged(0, common)
                if (newItems.size > oldSize) itemAdapter.notifyItemRangeInserted(oldSize, newItems.size - oldSize)
                else if (newItems.size < oldSize) itemAdapter.notifyItemRangeRemoved(newItems.size, oldSize - newItems.size)
                // only after you pressed a row (its dialog took the focus): never when Settings just opened
                if (restoreRow) itemsView.post {
                    restoreRow = false
                    if (!itemsView.hasFocus() && !secView.hasFocus() || secView.hasFocus() && System.currentTimeMillis() < holdSectionUntil) {
                        val row = lastRow.coerceIn(0, maxOf(0, items.size - 1))
                        itemsView.scrollToPosition(row)
                        itemsView.post { (itemsView.findViewHolderForAdapterPosition(row)?.itemView ?: itemsView.getChildAt(0))?.requestFocus() }
                    }
                }
            } else {
                itemAdapter.notifyDataSetChanged()
                // a new section always starts at its top (no half-scrolled list from the previous section)
                if (!sameSection) (itemsView.layoutManager as androidx.recyclerview.widget.LinearLayoutManager).scrollToPositionWithOffset(0, 0)
                // keep the focus on the sections column when browsing sections
                if (itemsView.hasFocus()) itemsView.post { itemsView.getChildAt(0)?.requestFocus() }
            }
            shownSection = i
            // you moved on while this section was being built: show the one you are on now
            secView.focusedChild?.let { f ->
                val id = order.getOrNull(secView.getChildAdapterPosition(f))
                if (id != null && id != i && id == section) showSection(id)
                else if (id != null && id != i && System.currentTimeMillis() > holdSectionUntil) showSection(id)
            }
        }
    }

    // ------------------------------------------------------------------ AI-SR
    private fun aiSrSummary(): String = when (Prefs.aiSrStatus) {
        com.zapptv.core.AiSr.UNCHECKED -> "Not Checked"
        com.zapptv.core.AiSr.NONE -> "Not Supported"
        com.zapptv.core.AiSr.DIRECT -> if (Prefs.aiSrOn) "ON · " + com.zapptv.core.AiSr.LEVELS[Prefs.aiSrLevel.coerceIn(1, 3)] else "OFF"
        else -> if (Prefs.aiSrOn) "ON" else "OFF"
    }
    private fun aiSrHelp(): String = when (Prefs.aiSrStatus) {
        com.zapptv.core.AiSr.UNCHECKED -> "Not checked yet – use Check This Box below."
        com.zapptv.core.AiSr.NONE -> "This box has no AI-SR chip."
        com.zapptv.core.AiSr.DIRECT -> "Choose how strongly the picture is sharpened."
        else -> "This box keeps the switch in its own picture settings – Zapp opens that screen for you."
    }

    private fun aiSrCheck() {
        toast("Checking this box…")
        lifecycleScope.launch {
            val r = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { com.zapptv.core.AiSr.check(applicationContext) }
            val head = when (r.status) {
                com.zapptv.core.AiSr.NONE -> "✗  This box does not support AI-SR.\nThe option stays switched off."
                com.zapptv.core.AiSr.DIRECT -> "✓  AI-SR supported – Zapp can switch it for you."
                com.zapptv.core.AiSr.SCREEN -> "✓  AI-SR supported.\nThis box keeps the switch in its own picture settings – Zapp opens that screen for you."
                else -> "✓  AI-SR chip found, but this firmware hides the switch from apps.\nLook for AI-SR / AI-PQ in the box's Display or Picture settings."
            }
            androidx.appcompat.app.AlertDialog.Builder(this@SettingsActivity).setTitle("AI-SR check")
                .setMessage("$head\n\n— Details —\n${r.details}")
                .setPositiveButton("OK", null).show()
            refresh()
        }
    }

    private fun aiSrClick() {
        val ai = com.zapptv.core.AiSr
        when (Prefs.aiSrStatus) {
            ai.UNCHECKED -> aiSrCheck()
            ai.NONE -> toast("AI-SR is not available on this box")
            ai.DIRECT -> {
                if (!ai.hasWritePermission(this)) {
                    toast("Allow Zapp to \"modify system settings\", then come back")
                    try { startActivity(ai.writePermissionIntent(this)) } catch (_: Exception) { toast("This box does not allow it – use its picture settings") }
                    return
                }
                Dialogs.choose(this, "AI-SR upscaling", ai.LEVELS, if (Prefs.aiSrOn) Prefs.aiSrLevel.coerceIn(1, 3) else 0) { lv ->
                    if (ai.setLevel(this, lv)) toast("AI-SR ${ai.LEVELS[lv]}") else { toast("The box refused – opening its picture settings"); ai.openScreen(this) }
                    refresh()
                }
            }
            else -> Dialogs.choose(this, "AI-SR upscaling", listOf("Open the Box's AI-SR Settings", "I Have Turned AI-SR ON", "I Have Turned AI-SR OFF")) { w ->
                when (w) {
                    0 -> if (!ai.openScreen(this)) toast("Could not open the box's settings")
                    1 -> { Prefs.aiSrOn = true; refresh() }
                    else -> { Prefs.aiSrOn = false; refresh() }
                }
            }
        }
    }

    private fun onOff(b: Boolean) = if (b) "On" else "Off"
    private fun csvToggle(csv: String, code: String, on: Boolean): String {
        val l = csv.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
        l.remove(code); if (on) l.add(code)
        return l.joinToString(",")
    }

    private val rec get() = if (Prefs.lowRamBox) "  Recommended for this box." else ""

    private fun build(i: Int): List<SItem> = when (i) {
        0 -> playlistsCache.map { p ->
            val lv = Expiry.level(p)
            val warn = lv == Expiry.Level.SOON || lv == Expiry.Level.EXPIRED
            SItem(p.name, { listOfNotNull(if (p.id == Prefs.activePlaylist) "Watching" else null, if (warn) Expiry.short(p) else null).joinToString("  •  ") },
                lit = { p.id == Prefs.activePlaylist },
                tint = if (!warn) 0 else if (lv == Expiry.Level.SOON) Expiry.YELLOW else Expiry.RED, help = {
                val err = if (p.lastError.isNotEmpty()) "  •  Last update failed: ${p.lastError}" else ""
                "${"%,d".format(p.liveCount)} channels • ${"%,d".format(p.movieCount)} movies • ${"%,d".format(p.seriesCount)} series  •  ${Expiry.line(p)}\n" +
                    "Updated ${if (p.lastUpdated > 0) Fmt.ago(p.lastUpdated) else "never"}${if (p.maxConn > 0) "  •  ${p.maxConn} connection(s)" else ""}$err"
            }) { playlistMenu(p) }
        } + SItem("Add Playlist", help = { "Xtream Codes login or an M3U link." }) { startActivity(Intent(this, AddPlaylistActivity::class.java)) }

        1 -> buildList {
            add(SItem("Automatic Updates", {
                when (Prefs.updateMode) { 2 -> "Twice a Day"; 1 -> "Once a Day"; else -> "Every ${Prefs.updateHours} Hours" }
            }, { "Runs in the background at the times you choose – even when Zapp is closed. If the box is off then, Zapp updates as soon as it is opened." }) {
                val modes = listOf("Twice a day at set times", "Once a day at a set time", "Every 6 hours", "Every 12 hours", "Every 24 hours")
                val cur = when (Prefs.updateMode) { 2 -> 0; 1 -> 1; else -> when (Prefs.updateHours) { 6 -> 2; 12 -> 3; else -> 4 } }
                Dialogs.choose(this@SettingsActivity, "Automatic updates", modes, cur) { w ->
                    when (w) {
                        0 -> Prefs.updateMode = 2
                        1 -> Prefs.updateMode = 1
                        else -> { Prefs.updateMode = 0; Prefs.updateHours = listOf(6, 12, 24)[w - 2] }
                    }
                    Scheduler.schedule(this@SettingsActivity, force = true); showSection(1)
                }
            })
            if (Prefs.updateMode == 1 || Prefs.updateMode == 2) add(SItem(if (Prefs.updateMode == 2) "First Update Time" else "Update Time", { hhmm(Prefs.updateAtMinutes) },
                { "A quiet time is best, e.g. early morning." }) {
                Dialogs.time(this@SettingsActivity, if (Prefs.updateMode == 2) "First update at" else "Update every day at", Prefs.updateAtMinutes) { m ->
                    Prefs.updateAtMinutes = m; Scheduler.schedule(this@SettingsActivity, force = true); showSection(1)
                }
            })
            if (Prefs.updateMode == 2) add(SItem("Second Update Time", { hhmm(Prefs.updateAt2Minutes) }, { "About 12 hours after the first works well, e.g. late afternoon." }) {
                Dialogs.time(this@SettingsActivity, "Second update at", Prefs.updateAt2Minutes) { m ->
                    Prefs.updateAt2Minutes = m; Scheduler.schedule(this@SettingsActivity, force = true); showSection(1)
                }
            })
            add(toggle("Also Update the TV Guide", "The guide refreshes together with the playlists. Unchanged guides are skipped, so it is quick.", { Prefs.updateEpgToo }, { Prefs.updateEpgToo = it }))
            add(SItem("Update Everything Now", help = { "All your playlists and the TV Guide. You can keep watching while it runs." }) { RefreshUi.run(this@SettingsActivity, all = true) })
        }

        2 -> listOf(
            SItem("Stream Format", { if (Prefs.liveFormat == "m3u8") "HLS" else "MPEG-TS" }, { "MPEG-TS changes channel fastest. Try HLS if channels stutter." }) {
                Dialogs.choose(this, "Live stream format", listOf("MPEG-TS (.ts) – fastest zapping", "HLS (.m3u8) – try if TS stutters"), if (Prefs.liveFormat == "m3u8") 1 else 0) { Prefs.liveFormat = if (it == 1) "m3u8" else "ts"; refresh() }
            },
            SItem("OK on a Channel", { if (Prefs.clickFullscreen) "Full Screen" else "Preview First" }, { "What OK does on a channel in the list." }) {
                Dialogs.choose(this, "OK on a channel", listOf("Opens full screen", "Preview first, OK again for full screen"), if (Prefs.clickFullscreen) 0 else 1) { Prefs.clickFullscreen = it == 0; refresh() }
            },
            SItem("Zapping Delay", { if (Prefs.zapDelayMs == 0) "Instant" else "${Prefs.zapDelayMs} ms" }, { "Wait before tuning while you flick through channels with Up / Down. If channels refuse to open while flicking, choose 250 ms or more." }) {
                val v = listOf(0, 150, 250, 400, 600)
                Dialogs.choose(this, "Wait before tuning while flicking channels", v.map { if (it == 0) "Instant" else "$it ms" }, v.indexOf(Prefs.zapDelayMs)) { Prefs.zapDelayMs = v[it]; refresh() }
            },
            toggle("Auto-Reconnect", "Keeps retrying a channel that stopped until it is back.", { Prefs.autoReconnect }, { Prefs.autoReconnect = it }),
            SItem("Freeze Detection", { "${Prefs.stallTimeoutSec} s" }, { "A channel that stops loading is reconnected after this long. A frozen picture is fixed at once, without waiting." }) {
                val v = listOf(6, 8, 12, 20, 30)
                Dialogs.choose(this, "Reconnect after", v.map { "$it seconds" }, v.indexOf(Prefs.stallTimeoutSec)) { Prefs.stallTimeoutSec = v[it]; refresh() }
            },
            toggle("Start with Last Channel", "Opening Zapp goes straight to the channel you watched last.", { Prefs.resumeLastChannel }, { Prefs.resumeLastChannel = it }),
            SItem("Show Hidden Channels", { if (hiddenChannels == 0) "None" else "$hiddenChannels Hidden" }, { "Makes every channel you hid visible again." }) {
                if (hiddenChannels == 0) { toast("No hidden channels"); return@SItem }
                lifecycleScope.launch { Repo.db.user().unhideAllChannels(); hiddenChannels = 0; refresh(); toast("All channels visible again") }
            },
            SItem("Show Hidden Categories", { val n = Prefs.hiddenCats.split('\n').count { it.isNotEmpty() }; if (n == 0) "None" else "$n Hidden" }, { "Makes every category you hid visible again." }) {
                Prefs.hiddenCats = ""; refresh(); toast("All categories visible again")
            },
            toggle("Lock Adult Categories", "Adult categories ask for the parental PIN.", { Prefs.lockAdult }, { v -> Dialogs.pin(this) { Prefs.lockAdult = v; refresh() } }),
            SItem("Change Parental PIN", help = { "The default PIN is 0000." }) {
                Dialogs.pin(this, "Current PIN") {
                    Dialogs.input(this, "New 4-digit PIN", "", "", number = true) { n ->
                        if (n.length < 4) toast("PIN must have 4 digits") else { Prefs.parentalPinEnc = CryptoBox.encrypt(n); toast("PIN changed") }
                    }
                }
            }
        )

        3 -> listOf(
            SItem("Buffer", { listOf("Fast Zapping", "Automatic", "Stable")[Prefs.bufferProfile] }, {
                val m = com.zapptv.core.NetSpeed.bps / 1_000_000
                "Automatic follows your internet speed" + (if (m > 0) " (measured: about $m Mbit/s)" else "") + " – quick channel starts on a fast line, a deeper cushion on a slower one."
            }) {
                Dialogs.choose(this, "Buffer", listOf("Fast zapping (small buffer)", "Automatic (recommended)", "Stable (slow / unstable internet)"), Prefs.bufferProfile) { Prefs.bufferProfile = it; PlayerHub.rebuild(); refresh() }
            },
            SItem("Video Decoder", { if (Prefs.softwareDecoder) "Software" else "Hardware" }, { "Hardware is fastest. Software only if a channel shows no picture." }) {
                Dialogs.choose(this, "Video decoder", listOf("Hardware (fastest, recommended)", "Software (compatibility)"), if (Prefs.softwareDecoder) 1 else 0) { Prefs.softwareDecoder = it == 1; PlayerHub.rebuild(); refresh() }
            },
            toggle("Steady Screen", "The TV keeps one picture mode, so the screen does not go black for a second between channels. HDR channels are shown in normal colours. Android 12 or newer.", { Prefs.steadyScreen }, { Prefs.steadyScreen = it }) { PlayerHub.rebuild() },
            toggle("Match Frame Rate", "The TV switches to each channel's frame rate. Turn on if 50 fps channels look jerky – the screen blanks a moment on a switch.", { Prefs.matchFrameRate }, { Prefs.matchFrameRate = it }),
            toggle("Tunneled Playback", "Only for boxes that support it. Turn off if the picture or sound misbehaves.", { Prefs.tunneling }, { Prefs.tunneling = it }) { PlayerHub.rebuild() },
            SItem("Aspect Ratio", { listOf("Fit", "Stretch", "Zoom")[Prefs.aspectMode] }, { "How the picture fills the screen." }) { Dialogs.choose(this, "Aspect ratio", listOf("Fit", "Stretch", "Zoom"), Prefs.aspectMode) { Prefs.aspectMode = it; refresh() } },
            SItem("Audio Language", { Subtitles.LANGS.firstOrNull { it.first == Prefs.audioLang }?.second ?: "Stream Default" }, { "Preferred language when a stream has several." }) {
                val langs = listOf("" to "Stream default") + Subtitles.LANGS
                Dialogs.choose(this, "Audio language", langs.map { it.second }) { Prefs.audioLang = langs[it].first; PlayerHub.rebuild(); refresh() }
            },
            SItem("User Agent", { Prefs.userAgent }, { "Only change if your provider asks you to." }) { Dialogs.input(this, "HTTP user agent", Prefs.userAgent) { if (it.isNotBlank()) { Prefs.userAgent = it.trim(); PlayerHub.rebuild(); refresh() } } }
        )

        4 -> buildList {
            // everything here is about the playlist you are watching; the others keep their guide
            val mode = guidePl?.let { com.zapptv.epg.PlaylistGuide.modeOf(it.id) } ?: Prefs.epgMode
            val PG = com.zapptv.epg.PlaylistGuide
            val pl = guidePl
            val oneLink = pl?.let { PG.linkOf(PG.get(it.id)) }.orEmpty()
            val only = if (pl != null && guideMany) "Only for ${pl.name}.  " else ""
            add(SItem("TV Guide Source", { if (oneLink.isNotEmpty()) "Custom URL" else GUIDE_MODES[mode] }, {
                only + if (oneLink.isNotEmpty()) "Your own guide link for this playlist." else when (mode) {
                    Prefs.GUIDE_CLOUD -> com.zapptv.epg.CloudGuide.statusLine(this@SettingsActivity)
                    Prefs.GUIDE_OWN -> "Your own guide links and free country guides, in your order of priority."
                    else -> "The guide that comes with your playlist login."
                }
            }) { guideModeDialog() })
            if (mode == Prefs.GUIDE_CLOUD) add(SItem("Zapp Cloud Code", {
                    when {
                        !com.zapptv.epg.CloudGuide.validKey(Prefs.cloudKey) -> "Not Set"
                        com.zapptv.epg.CloudGuide.hasRecent(this@SettingsActivity) -> "Active"
                        else -> "Set"
                    }
                }, { "The code for your guide. Export Everything passes it to your other boxes." },
                lit = { com.zapptv.epg.CloudGuide.validKey(Prefs.cloudKey) && com.zapptv.epg.CloudGuide.hasRecent(this@SettingsActivity) }, good = true) { enterCloudKey(false) })
            add(SItem("Update TV Guide Now", { val s = EpgImporter.state.value; if (s.running) "Updating…" else "" }, {
                val s = EpgImporter.state.value
                if (s.error.isNotEmpty()) "Last run: ${s.stage} – ${s.error.take(120)}"
                else if (mode == Prefs.GUIDE_CLOUD) "Gets the newest guide from the cloud – usually just the changes, in seconds."
                else "Only guides that changed are read again – a repeat update takes seconds."
            }) { RefreshUi.run(this@SettingsActivity, playlist = false, guide = true) })
            if (oneLink.isNotEmpty() && pl != null) add(SItem("Guide Link", { try { java.net.URI(oneLink).host.orEmpty().removePrefix("www.") } catch (_: Exception) { "" } },
                { "The XMLTV link of this playlist (.xml or .xml.gz)." }) {
                Dialogs.input(this@SettingsActivity, "Guide Link For ${pl.name}", oneLink, hint = "https://…/guide.xml.gz") { link ->
                    val u = link.trim()
                    if (!u.startsWith("http://") && !u.startsWith("https://")) { toast("That is not a link – it starts with http:// or https://"); return@input }
                    if (u != oneLink) { PG.set(pl.id, PG.link(u)); showSection(4); RefreshUi.run(this@SettingsActivity, playlist = false, guide = true, restart = true) }
                }
            })
            else if (mode == Prefs.GUIDE_OWN) addAll(listOf(
            SItem("Guide Sources & Priority", {
                val on = EpgSources.list().filter { it.enabled }
                if (on.isEmpty()) "None" else "${on.size} Source${if (on.size == 1) "" else "s"}"
            }, {
                val on = EpgSources.list().filter { it.enabled }
                if (on.isEmpty()) "No guide yet – add a link or a country guide." else
                    on.mapIndexed { n, e -> (if (n == 0) "Primary: " else if (n == 1) "Secondary: " else "Backup: ") + EpgSources.nice(e, on).first }.take(3).joinToString("   •   ") +
                        "\nEach channel uses the first source that has its guide."
            }) { manageSources() },
            SItem("Add Guide Link", help = { "Any XMLTV link (.xml or .xml.gz). Add as many as you like." }) { addGuideLink() },
            SItem("Add Free Country Guide", help = { "Ready-made guides per country – UK, Italy, Spain, Germany, France…" }) {
                val l = EpgSources.list()
                val have = l.filter { it.type == EpgSources.PRESET }.map { it.value }.toSet()
                val all = EpgPresets.ALL
                Dialogs.multi(this@SettingsActivity, "Free guides by country", all.map { it.name }, BooleanArray(all.size) { all[it].code in have }) { sel ->
                    val keep = l.filter { it.type != EpgSources.PRESET || all.indexOfFirst { p -> p.code == it.value }.let { i -> i >= 0 && sel[i] } }.toMutableList()
                    all.forEachIndexed { i, p -> if (sel[i] && p.code !in have) keep.add(EpgSources.Entry(EpgSources.PRESET, p.code)) }
                    EpgSources.save(keep); refresh(); askEpgUpdate()
                }
            }
            ))
            if (mode != Prefs.GUIDE_CLOUD) {
                add(SItem("Days to Load", { "${Prefs.epgDays} Days" }, { "How many days ahead the guide shows. Fewer days update faster." }) { val v = (1..7).toList(); Dialogs.choose(this@SettingsActivity, "Days of guide to keep", v.map { "$it days" }, v.indexOf(Prefs.epgDays)) { Prefs.epgDays = v[it]; refresh(); askEpgUpdate() } })
                add(SItem("Time Shift", { val m = Prefs.epgOffsetMin; if (m == 0) "None" else "${if (m > 0) "+" else ""}${m / 60} h" }, { "Moves all guide times if they are off by some hours." }) {
                val v = (-12..12).toList()
                Dialogs.choose(this@SettingsActivity, "Shift all guide times by", v.map { if (it == 0) "None" else "${if (it > 0) "+" else ""}$it h" }, v.indexOf(Prefs.epgOffsetMin / 60)) { Prefs.epgOffsetMin = v[it] * 60; refresh(); askEpgUpdate() }
            })
                add(SItem("Re-Link Channels", help = { "Matches channels to the guide again. Your manual links are kept." }) {
                lifecycleScope.launch { EpgImporter.rematch(); toast("Channels re-linked"); showSection(4) }
            })
            }
        }

        5 -> listOf(
            toggle("Automatic Subtitles", "Downloads subtitles when a movie or episode has none in your language.", { Prefs.subsAuto }, { Prefs.subsAuto = it }),
            SItem("Subtitle Language", { Subtitles.LANGS.firstOrNull { it.first == Prefs.subsLang }?.second ?: Prefs.subsLang }, { "Language picked first, embedded or downloaded." }) {
                val l = Subtitles.LANGS
                Dialogs.choose(this, "Subtitle language", l.map { it.second }, l.indexOfFirst { it.first == Prefs.subsLang }) { Prefs.subsLang = l[it].first; PlayerHub.rebuild(); refresh() }
            },
            SItem("Subtitle Size", { listOf("Small", "Normal", "Large", "Extra Large")[Prefs.subsSize] }) {
                Dialogs.choose(this, "Subtitle size", listOf("Small", "Normal", "Large", "Extra large"), Prefs.subsSize) { Prefs.subsSize = it; refresh() }
            },
            SItem("Subtitle Style", { SubStyle.NAMES[Prefs.subsStyle].substringBefore(" (") }) {
                Dialogs.choose(this, "Subtitle style", SubStyle.NAMES, Prefs.subsStyle) { Prefs.subsStyle = it; refresh() }
            },
            SItem("Subtitle Position", { SubStyle.POSITIONS[Prefs.subsPosition] }) {
                Dialogs.choose(this, "Subtitle position", SubStyle.POSITIONS, Prefs.subsPosition) { Prefs.subsPosition = it; refresh() }
            },
            SItem("OpenSubtitles API Key", { if (Prefs.osApiKey.isEmpty()) "Not Set" else "Active" }, { "Needed for downloaded subtitles. Free at opensubtitles.com → API consumers." },
                lit = { Prefs.osApiKey.isNotEmpty() }, good = true) {
                Dialogs.input(this, "OpenSubtitles API key", Prefs.osApiKey) { Prefs.osApiKey = it.trim(); refresh() }
            },
            SItem("OpenSubtitles Username", { Prefs.osUser.ifEmpty { "Not Set" } }, { "Optional – raises the daily download limit." }) {
                Dialogs.input(this, "OpenSubtitles username", Prefs.osUser) { Prefs.osUser = it.trim(); refresh() }
            },
            SItem("OpenSubtitles Password", { if (Prefs.osPassEnc.isEmpty()) "Not Set" else "••••••" }, { "Stored encrypted on this box." }) {
                Dialogs.input(this, "OpenSubtitles password", "", "", password = true) { Prefs.osPassEnc = CryptoBox.encrypt(it); refresh() }
            }
        )

        6 -> listOf(
            SItem("Colour Theme", { Themes.NAMES[Prefs.theme] }) { Dialogs.choose(this, "Theme", Themes.NAMES, Prefs.theme) { Prefs.theme = it; recreate() } },
            toggle("24-Hour Clock", "", { Prefs.clock24 }, { Prefs.clock24 = it })
        )

        LOW_END -> listOf(
            toggle("Low-End Device Mode", "Lighter Home screen and gentler updates. Fully applied after restarting Zapp.$rec", { Prefs.liteMode }, { Prefs.liteMode = it }) {
                toast("Applied after restarting Zapp")
            },
            toggle("Safe Video Switching", "Prevents freezes and stuck pictures on some boxes (e.g. Tanix). Applied after restarting Zapp." + if (Prefs.riskyVideoBox) "  Recommended for this box." else "",
                { Prefs.safeVideoSwitch }, { Prefs.safeVideoSwitch = it }) { toast("Applied after restarting Zapp") },
            toggle("Limit Video to 1080p", "4K streams play at 1080p – smoother on weak boxes.", { Prefs.limit1080 }, { Prefs.limit1080 = it }) { PlayerHub.rebuild() },
            toggle("Live Preview on Home", "Your last channel plays silently in the Live card. Turn off to keep slow boxes snappy.", { Prefs.homePreview }, { Prefs.homePreview = it }),
            toggle("Animations", "Screen transitions and effects. Turn off on very slow boxes.", { Prefs.animations }, { Prefs.animations = it })
        )

        AISR -> listOf(
            SItem("AI-SR Upscaling", { aiSrSummary() }, { aiSrHelp() },
                lit = { Prefs.aiSrOn && Prefs.aiSrStatus != com.zapptv.core.AiSr.NONE && Prefs.aiSrStatus != com.zapptv.core.AiSr.UNCHECKED }) { aiSrClick() },
            SItem("Check This Box", help = { "Finds out if this box can use AI super resolution." }) { aiSrCheck() },
            toggle("Show AI-SR Sign", "A small sign on screen while the picture is being upscaled.", { Prefs.aiSrBadge }, { Prefs.aiSrBadge = it })
        )
        BACKUP -> listOf(
            SItem("Export Everything", help = { "One file with all your playlists, channels, movies, series, TV Guide, favourites, progress and settings. Open it on another box and it is ready to watch." }) { BackupUi.exportAll(this) },
            SItem("Save Backup File", help = { "Playlists, logins, favourites, progress, guide links and settings – protected with a password." }) { BackupUi.saveToFile(this) },
            SItem("Send to Another Box", help = { "Direct transfer over your home network." }) { BackupUi.sendToBox(this) },
            SItem("Restore Backup", help = { "From another box, a file or a link." }) { BackupUi.restoreMenu(this) { showSection(0) } }
        )

        else -> listOf(
            SItem("Check for App Update", help = { "Download page: github.com/${BuildConfig.REPO_SLUG}/releases" }) {
                lifecycleScope.launch {
                    val r = AppUpdater.newer()
                    if (r == null) toast("You have the latest version") else Dialogs.confirm(this@SettingsActivity, "Update available", "${r.name} is ready.", "Install") { UpdateUi.install(this@SettingsActivity, r) }
                }
            },
            SItem("Error Report", { if (java.io.File(filesDir, "last_crash.txt").exists()) "1 Report" else "None" }, {
                val f = java.io.File(filesDir, "last_crash.txt"); if (f.exists()) f.readLines().firstOrNull().orEmpty() else "No errors recorded."
            }) {
                val f = java.io.File(filesDir, "last_crash.txt")
                val u = java.io.File(filesDir, "last_update.txt").takeIf { it.exists() }?.readText().orEmpty()
                val crash = if (f.exists()) f.readText().take(3000) else "No errors recorded."
                val b = androidx.appcompat.app.AlertDialog.Builder(this).setTitle(if (f.exists()) "Last error" else "Diagnostics")
                    .setMessage(crash + (if (u.isNotEmpty()) "\n\n— Last update —\n$u" else "") +
                        "\n\n— Zapp Cloud Guide —\n" + com.zapptv.epg.CloudGuide.statusLine(this) +
                        "\n\n— Channel start —\n" + com.zapptv.player.ZapStats.line() +
                        "\n\n— Picture —\n" + pictureLine() +
                        "\n\n— Sound —\n" + soundLine())
                    .setPositiveButton("Close", null)
                if (f.exists()) b.setNegativeButton("Clear") { _, _ -> f.delete(); refresh() }
                b.show()
            },
            SItem("Clear Image Cache", help = { "Frees storage used by logos and posters." }) {
                imageLoader.memoryCache?.clear(); cacheDir.resolve("img").deleteRecursively(); toast("Image cache cleared")
            },
            SItem("Exit Zapp", help = { "Stops playback and closes the app (or press BACK twice on the Home screen)." }) { AppExit.quit(this) }
        )
    }

    /** On the settings rows the arrows only move between the rows: the last row never jumps to the next section (holding
     *  DOWN used to run through several sections), RIGHT does nothing, and only LEFT goes back to the sections. */
    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        val k = e.keyCode
        if (e.action == KeyEvent.ACTION_DOWN && itemsView.hasFocus() &&
            (k == KeyEvent.KEYCODE_DPAD_DOWN || k == KeyEvent.KEYCODE_DPAD_UP || k == KeyEvent.KEYCODE_DPAD_RIGHT)) {
            if (k == KeyEvent.KEYCODE_DPAD_RIGHT) return true
            val f = itemsView.focusedChild ?: return true
            val pos = itemsView.getChildAdapterPosition(f)
            val down = k == KeyEvent.KEYCODE_DPAD_DOWN
            // the rows are being swapped, or you are on the first / last row: stay where you are
            if (pos == RecyclerView.NO_POSITION || (down && pos >= items.size - 1) || (!down && pos <= 0)) return true
            val next = f.focusSearch(if (down) View.FOCUS_DOWN else View.FOCUS_UP)
            var p: android.view.ViewParent? = next?.parent
            while (p != null && p !== itemsView) p = p.parent
            if (next != null && p === itemsView) { next.requestFocus(); return true }
            // the next row is not on screen yet: scroll to it and focus it, never leave the list
            val target = pos + if (down) 1 else -1
            itemsView.scrollToPosition(target)
            itemsView.post { itemsView.findViewHolderForAdapterPosition(target)?.itemView?.requestFocus() }
            return true
        }
        return super.dispatchKeyEvent(e)
    }

    private fun hhmm(m: Int) = String.format("%02d:%02d", m / 60, m % 60)

    private val GUIDE_MODES = listOf("My Provider", "My Own Links", "Zapp Cloud Guide")

    /** the three guide sources: the server's own guide (default), your own links, or the Zapp Cloud Guide */
    private fun guideModeDialog() {
        val pl = guidePl ?: return
        val cur = com.zapptv.epg.PlaylistGuide.modeOf(pl.id)
        fun row(i: Int, title: String, sub: String) =
            Dialogs.Row(title, sub, badge = if (i == cur) "Active" else "", badgeStyle = Dialogs.BADGE_PRIMARY)
        val rows = listOf(
            row(Prefs.GUIDE_PROVIDER, "My Provider", "The guide that comes with your playlist"),
            row(Prefs.GUIDE_OWN, "My Own Links", "Guide links and country guides you add"),
            row(Prefs.GUIDE_CLOUD, "Zapp Cloud Guide", "Ready-made in the cloud · updates in seconds"))
        Dialogs.rich(this, if (guideMany) "TV Guide For ${pl.name}" else "TV Guide Source", rows, focus = cur) { m ->
            if (m == cur) return@rich
            if (m == Prefs.GUIDE_CLOUD && !com.zapptv.epg.CloudGuide.validKey(Prefs.cloudKey)) { enterCloudKey(true); return@rich }
            setGuideMode(m)
        }
    }

    /** the guide of the playlist you are watching, and only of that one */
    private fun setGuideMode(m: Int) {
        val pl = guidePl ?: return
        lifecycleScope.launch {
            com.zapptv.epg.PlaylistGuide.choose(pl.id, m)
            // own links: the list you made is used; nothing set up yet → straight to adding one
            showSection(4)
            if (m == Prefs.GUIDE_OWN && EpgSources.list().none { it.enabled && it.type != EpgSources.PROVIDER }) { addGuideLink(); return@launch }
            // straight away: an update that is running (with the old source) stops, the new source is used at once
            RefreshUi.run(this@SettingsActivity, playlist = false, guide = true, restart = true)
        }
    }

    /** switchTo: entering the key also switches the guide source to the Cloud Guide */
    private fun enterCloudKey(switchTo: Boolean) {
        CloudCode.ask(this) { k ->
            // the same guide as before (a number code for the key this TV already has): nothing to load again
            val same = com.zapptv.epg.CloudGuide.validKey(Prefs.cloudKey) && com.zapptv.epg.CloudGuide.normKey(k) == com.zapptv.epg.CloudGuide.normKey(Prefs.cloudKey)
            Prefs.cloudKey = k
            toast("Code accepted")
            if (same && !switchTo) { refresh(); return@ask }
            if (switchTo || guidePl?.let { com.zapptv.epg.PlaylistGuide.modeOf(it.id) } == Prefs.GUIDE_CLOUD) setGuideMode(Prefs.GUIDE_CLOUD) else refresh()
        }
    }

    private fun askEpgUpdate() {
        Dialogs.confirm(this, "Update TV Guide now?", "Download the guide with the new settings.", "Update") {
            val ctx = applicationContext
            ProcessLifecycleOwner.get().lifecycleScope.launch { EpgImporter.importAll(ctx) }
        }
    }

    /** Ordered source list: 1 = primary, 2 = secondary, … Each channel uses the first source that has its guide. */
    private fun manageSources(focus: Int = 0) {
        val l = EpgSources.list()
        if (l.isEmpty()) { toast("No guide sources yet – add a link or a country guide"); return }
        var rank = 0
        val rows = l.map { e ->
            val (title, sub) = EpgSources.nice(e, l)
            if (!e.enabled) Dialogs.Row(title, sub, "Off", Dialogs.BADGE_DIM, rank = "–")
            else {
                val r = rank++
                val badge = when (r) { 0 -> "Primary"; 1 -> "Secondary"; else -> "Backup" }
                Dialogs.Row(title, sub, badge, if (r == 0) Dialogs.BADGE_PRIMARY else Dialogs.BADGE_OUTLINE, rank = "${r + 1}")
            }
        }
        Dialogs.rich(this, "Guide sources", rows, focus, "+ Add Guide Link", { addGuideLink() }) { w ->
            val e = l[w]
            val acts = buildList {
                if (w > 0) add("Make Primary")
                if (w > 0) add("Move Up")
                if (w < l.size - 1) add("Move Down")
                add("Rename")
                add(if (e.enabled) "Turn Off" else "Turn on")
                add(if (e.type == EpgSources.PROVIDER) "Remove (Turns It Off)" else "Remove")
            }
            Dialogs.choose(this, EpgSources.nice(e, l).first, acts) { a ->
                var at = w
                when (acts[a]) {
                    "Make Primary" -> { l.removeAt(w); l.add(0, e); at = 0 }
                    "Move Up" -> { l.removeAt(w); l.add(w - 1, e); at = w - 1 }
                    "Move Down" -> { l.removeAt(w); l.add(w + 1, e); at = w + 1 }
                    "Turn Off", "Turn on" -> l[w] = e.copy(enabled = !e.enabled)
                    "Rename" -> {
                        Dialogs.input(this, "Name for This Guide", EpgSources.nice(e, l).first) { n ->
                            l[w] = e.copy(name = n.trim()); EpgSources.save(l); refresh(); manageSources(w)
                        }
                        return@choose
                    }
                    else -> if (e.type == EpgSources.PROVIDER) { l[w] = e.copy(enabled = false); toast("Provider guide turned off (it cannot be removed)") } else { l.removeAt(w); at = 0 }
                }
                EpgSources.save(l)
                refresh()
                manageSources(at)
                lifecycleScope.launch { EpgImporter.rematch() }
            }
        }
    }

    private fun addGuideLink() {
        Dialogs.input(this, "XMLTV URL (.xml or .xml.gz)", "https://") { u ->
            val url = u.trim()
            if (!url.startsWith("http")) return@input
            val l = EpgSources.list()
            if (l.none { it.type == EpgSources.URL && it.value == url }) { l.add(EpgSources.Entry(EpgSources.URL, url)); EpgSources.save(l) }
            refresh(); askEpgUpdate()
        }
    }

    /** whether the FFmpeg sound safety net is loaded on this box */
    /** the last picture, and what the box sends to the TV */
    private fun pictureLine(): String {
        val tv = try {
            @Suppress("DEPRECATION") val d = windowManager.defaultDisplay
            if (android.os.Build.VERSION.SDK_INT >= 23) d.mode.let { "TV ${it.physicalWidth}×${it.physicalHeight} at ${Math.round(it.refreshRate)} Hz" } else ""
        } catch (_: Throwable) { "" }
        return PlayerHub.pictureInfo.ifEmpty { "No channel played yet" } + "\n" + tv + "  ·  Steady Screen " + (if (Prefs.steadyScreen) "on" else "off") + "  ·  Android ${android.os.Build.VERSION.RELEASE}"
    }

    private fun soundLine(): String = try {
        if (androidx.media3.decoder.ffmpeg.FfmpegLibrary.isAvailable())
            "Dolby / DTS safety net ready (FFmpeg ${androidx.media3.decoder.ffmpeg.FfmpegLibrary.getVersion() ?: ""})".replace(" )", ")")
        else "Box decoders only (safety net not available on this box)"
    } catch (_: Throwable) { "Box decoders only" }

    private fun playlistMenu(p: com.zapptv.data.Playlist) {
        Dialogs.choose(this, p.name, listOf("Use This Playlist", "Update Now", "Edit Login", "Delete")) { w ->
            when (w) {
                0 -> { Prefs.activePlaylist = p.id; showSection(0) }
                1 -> { val ctx = applicationContext; ProcessLifecycleOwner.get().lifecycleScope.launch { Importer.refresh(ctx, p.id) }; toast("Updating ${p.name}…") }
                2 -> startActivity(Intent(this, AddPlaylistActivity::class.java).putExtra("id", p.id))
                3 -> Dialogs.confirm(this, "Delete ${p.name}?", "Channels, favourites and progress for this playlist will be removed from this box.", "Delete") {
                    lifecycleScope.launch { com.zapptv.epg.PlaylistGuide.forget(p); Repo.deletePlaylist(p.id); showSection(0) }
                }
            }
        }
    }

    inner class SecAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            object : RecyclerView.ViewHolder(LayoutInflater.from(parent.context).inflate(R.layout.item_category, parent, false)) {}
        override fun getItemCount() = sections.size
        override fun onBindViewHolder(h: RecyclerView.ViewHolder, pos: Int, payloads: MutableList<Any>) {
            if (payloads.isNotEmpty()) { h.itemView.isActivated = order[pos] == section && !secView.hasFocus(); return }
            onBindViewHolder(h, pos)
        }
        override fun onBindViewHolder(h: RecyclerView.ViewHolder, pos: Int) {
            h.itemView.findViewById<TextView>(R.id.name).text = sections[order[pos]]
            if (pos == 0 && initialFocus) { initialFocus = false; h.itemView.post { h.itemView.requestFocus() } }
            h.itemView.findViewById<TextView>(R.id.count).text = ""
            val id = order[pos]
            h.itemView.isActivated = id == section && !secView.hasFocus()
            h.itemView.setOnFocusChangeListener { _, has -> if (has && id != section && System.currentTimeMillis() > holdSectionUntil) showSection(id) }
            h.itemView.setOnClickListener { showSection(id); itemsView.post { itemsView.getChildAt(0)?.requestFocus() } }
            h.itemView.setOnKeyListener { _, k, e ->
                if (e.action == KeyEvent.ACTION_DOWN && k == KeyEvent.KEYCODE_DPAD_RIGHT) { itemsView.getChildAt(0)?.requestFocus(); true } else false
            }
        }
    }

    inner class ItemAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        private val dp by lazy { resources.displayMetrics.density }
        private fun pill(color: Int) = android.graphics.drawable.GradientDrawable().apply { setColor(color); cornerRadius = 20 * dp }
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            object : RecyclerView.ViewHolder(LayoutInflater.from(parent.context).inflate(R.layout.item_setting, parent, false)) {}
        override fun getItemCount() = items.size

        /** the choice on the right: a switch-like ON / OFF for toggles, a soft pill for choices, nothing for actions */
        private fun paint(row: View, it: SItem) {
            val v = row.findViewById<TextView>(R.id.count)
            val focused = row.hasFocus() || row.isFocused
            // "good" rows (a key that works) show green when on; everything else uses the theme colour
            val accent = if (it.good) 0xFF1FA463.toInt() else attrColor(R.attr.zAccent)
            val t = it.toggle
            val lit = it.lit
            if (t != null || lit != null) {
                val on = t?.invoke() ?: lit!!.invoke()
                v.text = if (t != null) (if (on) "ON" else "OFF") else it.value()
                v.background = pill(when { on && focused -> 0xFFFFFFFF.toInt(); on -> accent; focused -> 0x40000000; else -> 0x1FFFFFFF })
                v.setTextColor(when { on && focused -> accent; on -> 0xFFFFFFFF.toInt(); else -> 0xB3FFFFFF.toInt() })
                v.show(v.text.isNotEmpty())
            } else {
                val value = it.value()
                v.text = value
                v.background = pill(if (focused) 0x33000000 else 0x1AFFFFFF)
                v.setTextColor(if (focused) 0xFFFFFFFF.toInt() else 0xCCFFFFFF.toInt())
                v.show(value.isNotEmpty())
            }
            // a playlist about to end (yellow) or expired (red): the same with and without the highlight
            if (it.tint != 0 && v.text.isNotEmpty()) { v.background = pill(it.tint); v.setTextColor(if (it.tint == Expiry.YELLOW) 0xFF2A1E00.toInt() else 0xFFFFFFFF.toInt()) }
            // the arrow keeps its place on every row (hidden on switches), so all values line up in one column
            row.findViewById<View>(R.id.chev).visibility = if (t == null) View.VISIBLE else View.INVISIBLE
        }

        override fun onBindViewHolder(h: RecyclerView.ViewHolder, pos: Int) {
            val it = items[pos]
            h.itemView.findViewById<TextView>(R.id.name).text = it.title
            paint(h.itemView, it)
            h.itemView.setOnFocusChangeListener { v, has ->
                paint(v, it)
                if (has) showHelp(it.help()) else if (!itemsView.hasFocus()) showHelp("")
            }
            if (h.itemView.hasFocus()) showHelp(it.help())
            h.itemView.setOnClickListener { _ -> lastRow = h.bindingAdapterPosition.coerceAtLeast(0); restoreRow = true; it.action() }
            h.itemView.setOnKeyListener { _, k, e ->
                if (e.action == KeyEvent.ACTION_DOWN && k == KeyEvent.KEYCODE_DPAD_LEFT) { secView.findViewHolderForAdapterPosition(posOf(section))?.itemView?.requestFocus(); true } else false
            }
        }
    }
}

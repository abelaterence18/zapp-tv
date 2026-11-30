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
    private class SItem(val title: String, val value: () -> String, val action: () -> Unit)

    private val sections = listOf("Playlists", "Automatic Updates", "Live TV", "Player", "TV Guide (EPG)", "Subtitles", "Appearance", "Backup & Transfer", "AI-SR Upscaling", "About & Updates")
    private var section = 0
    private var shownSection = -1
    private var items: List<SItem> = emptyList()
    private lateinit var itemsView: RecyclerView
    private lateinit var secView: RecyclerView
    private val itemAdapter = ItemAdapter()
    private var epgStats = ""
    private var hiddenChannels = 0
    private var playlistsCache: List<com.zapptv.data.Playlist> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        lifecycleScope.launch { hiddenChannels = Repo.db.user().hiddenChannelCount() }
        secView = findViewById(R.id.sections)
        itemsView = findViewById(R.id.items)
        secView.layoutManager = LinearLayoutManager(this)
        itemsView.layoutManager = LinearLayoutManager(this)
        itemsView.adapter = itemAdapter
        secView.adapter = SecAdapter()
        var wasInSections = true
        window.decorView.viewTreeObserver.addOnGlobalFocusChangeListener { _, now ->
            val inSec = now != null && now.parent === secView
            if (inSec != wasInSections) { wasInSections = inSec; secView.adapter?.notifyItemRangeChanged(0, sections.size, "act") }
        }
        secView.post { secView.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus() }
        showSection(0)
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

    private val sectionInfo = listOf(
        "Your playlists – choose, edit or add one", "When the playlist and TV Guide refresh by themselves",
        "Channel list, zapping and parental lock", "Buffer, decoder and picture options",
        "TV Guide sources, linking and updates", "Subtitle language, size and online search",
        "Theme, animations and home screen", "Move your setup to another box", "AI super resolution on supported boxes",
        "Version, updates and help")
    private var sectionJob: kotlinx.coroutines.Job? = null

    private fun showSection(i: Int) {
        val oldSection = section
        section = i
        // the "selected" mark moves at once (no half-highlighted section left behind)
        if (oldSection != i) { secView.adapter?.notifyItemChanged(oldSection, "act"); secView.adapter?.notifyItemChanged(i, "act") }
        findViewById<TextView>(R.id.secTitle).text = sections[i]
        findViewById<TextView>(R.id.secDesc).text = sectionInfo.getOrElse(i) { "" }
        sectionJob?.cancel()
        sectionJob = lifecycleScope.launch {
            if (i == 0) playlistsCache = Repo.db.playlists().all()
            if (i == 4) {
                val db = Repo.db
                val pl = Repo.active()
                val mapped = pl?.let { db.live().mappedCount(it.id) } ?: 0
                epgStats = "${db.epg().channelCount()} guide channels • ${db.epg().programmeCount()} programmes • $mapped of ${pl?.liveCount ?: 0} channels linked • updated ${Fmt.ago(Prefs.epgLastUpdated)}"
            }
            val newItems = build(i)
            val sameSection = i == shownSection
            val oldSize = items.size
            items = newItems
            if (sameSection && oldSize == newItems.size) itemAdapter.notifyItemRangeChanged(0, newItems.size)
            else {
                itemAdapter.notifyDataSetChanged()
                // a new section always starts at its top (no half-scrolled list from the previous section)
                if (!sameSection) (itemsView.layoutManager as androidx.recyclerview.widget.LinearLayoutManager).scrollToPositionWithOffset(0, 0)
                // keep the focus on the sections column when browsing sections
                if (itemsView.hasFocus()) itemsView.post { itemsView.getChildAt(0)?.requestFocus() }
            }
            shownSection = i
        }
    }

    // ------------------------------------------------------------------ AI-SR
    private fun aiSrSummary(): String = when (Prefs.aiSrStatus) {
        com.zapptv.core.AiSr.UNCHECKED -> "Not checked yet – use \"Check this box\" below"
        com.zapptv.core.AiSr.NONE -> "Not supported on this box"
        com.zapptv.core.AiSr.DIRECT -> if (Prefs.aiSrOn) "On – ${com.zapptv.core.AiSr.LEVELS[Prefs.aiSrLevel.coerceIn(1, 3)]}" else "Off"
        else -> (if (Prefs.aiSrOn) "On" else "Off") + "  •  set in the box's picture settings"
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

    private fun build(i: Int): List<SItem> = when (i) {
        0 -> playlistsCache.map { p ->
            val active = p.id == Prefs.activePlaylist
            SItem((if (active) "✓  " else "") + p.name, {
                val exp = Fmt.expiry(p.expiry) + "\n"
                val err = if (p.lastError.isNotEmpty()) " • last update failed: ${p.lastError}" else ""
                "$exp${"%,d".format(p.liveCount)} live • ${"%,d".format(p.movieCount)} movies • ${"%,d".format(p.seriesCount)} series\nLast updated ${if (p.lastUpdated > 0) Fmt.dayTime(p.lastUpdated) else "never"} (${Fmt.ago(p.lastUpdated)})${if (p.maxConn > 0) " • ${p.maxConn} connection(s)" else ""}$err"
            }) { playlistMenu(p) }
        } + SItem("+  Add Playlist", { "Xtream Codes login or M3U link" }) { startActivity(Intent(this, AddPlaylistActivity::class.java)) }

        1 -> listOf(
            SItem("Update Schedule", { if (Prefs.updateMode == 1) "Every day at ${hhmm(Prefs.updateAtMinutes)}" else "Every ${Prefs.updateHours} hours" }) {
                Dialogs.choose(this, "Update schedule", listOf("Every 6 hours", "Every 12 hours", "Every 24 hours", "Every 48 hours", "Every day at a set time…")) { w ->
                    when (w) {
                        4 -> Dialogs.time(this, "Update every day at", Prefs.updateAtMinutes) { m -> Prefs.updateMode = 1; Prefs.updateAtMinutes = m; Scheduler.schedule(this); showSection(1) }
                        else -> { Prefs.updateMode = 0; Prefs.updateHours = listOf(6, 12, 24, 48)[w]; Scheduler.schedule(this); showSection(1) }
                    }
                }
            },
            SItem("Also Update the TV Guide", { onOff(Prefs.updateEpgToo) }) { Prefs.updateEpgToo = !Prefs.updateEpgToo; refresh() },
            SItem("Update Everything Now", { val s = Importer.state.value; if (s.running) s.stage else "Playlists + TV Guide" }) {
                RefreshUi.run(this)
            },
            SItem("Note", { "If the box was switched off at the scheduled time, Zapp TV catches up as soon as it is opened." }) {}
        )

        2 -> listOf(
            SItem("Stream Format", { if (Prefs.liveFormat == "m3u8") "HLS (.m3u8)" else "MPEG-TS (.ts) – fastest" }) {
                Dialogs.choose(this, "Live stream format", listOf("MPEG-TS (.ts) – fastest zapping", "HLS (.m3u8) – try if TS stutters"), if (Prefs.liveFormat == "m3u8") 1 else 0) { Prefs.liveFormat = if (it == 1) "m3u8" else "ts"; refresh() }
            },
            SItem("OK on a Channel", { if (Prefs.clickFullscreen) "Opens full screen" else "Preview first, OK again for full screen" }) { Prefs.clickFullscreen = !Prefs.clickFullscreen; refresh() },
            SItem("Zapping Delay (Channel Up/Down)", { if (Prefs.zapDelayMs == 0) "Instant" else "${Prefs.zapDelayMs} ms" }) {
                val v = listOf(0, 150, 250, 400, 600)
                Dialogs.choose(this, "Wait before tuning while flicking channels", v.map { if (it == 0) "Instant" else "$it ms" }, v.indexOf(Prefs.zapDelayMs)) { Prefs.zapDelayMs = v[it]; refresh() }
            },
            SItem("Auto-Reconnect Dead Streams", { if (Prefs.autoReconnect) "On – keeps retrying until the channel is back" else "Off" }) { Prefs.autoReconnect = !Prefs.autoReconnect; refresh() },
            SItem("Freeze Detection", { "Reconnect after ${Prefs.stallTimeoutSec} s without picture" }) {
                val v = listOf(6, 8, 12, 20, 30)
                Dialogs.choose(this, "Reconnect after", v.map { "$it seconds" }, v.indexOf(Prefs.stallTimeoutSec)) { Prefs.stallTimeoutSec = v[it]; refresh() }
            },
            SItem("Start with Last Channel", { onOff(Prefs.resumeLastChannel) }) { Prefs.resumeLastChannel = !Prefs.resumeLastChannel; refresh() },
            SItem("Hidden Channels", { if (hiddenChannels == 0) "None" else "$hiddenChannels hidden – press to show them again" }) {
                lifecycleScope.launch { Repo.db.user().unhideAllChannels(); hiddenChannels = 0; refresh(); toast("All channels visible again") }
            },
            SItem("Hidden Categories", { val n = Prefs.hiddenCats.split('\n').count { it.isNotEmpty() }; if (n == 0) "None" else "$n hidden – press to show all again" }) { Prefs.hiddenCats = ""; refresh(); toast("All categories visible again") },
            SItem("Lock Adult Categories", { onOff(Prefs.lockAdult) }) { Dialogs.pin(this) { Prefs.lockAdult = !Prefs.lockAdult; refresh() } },
            SItem("Change Parental PIN", { "Default PIN is 0000" }) {
                Dialogs.pin(this, "Current PIN") {
                    Dialogs.input(this, "New 4-digit PIN", "", "", number = true) { n ->
                        if (n.length < 4) toast("PIN must have 4 digits") else { Prefs.parentalPinEnc = CryptoBox.encrypt(n); toast("PIN changed") }
                    }
                }
            }
        )

        3 -> listOf(
            SItem("Match Frame Rate", { if (Prefs.matchFrameRate) "On – the TV switches to the channel's frame rate (screen blanks a moment on a switch)" else "Off – turn on if 50 fps channels look jerky on this box" }) {
                Prefs.matchFrameRate = !Prefs.matchFrameRate; refresh()
            },
            SItem("Safe Video Switching", { (if (Prefs.safeVideoSwitch) "On" else "Off") + " – prevents freezes and stuck pictures on some boxes (e.g. Tanix)" + (if (Prefs.riskyVideoBox && !Prefs.safeVideoSwitch) " · recommended ON" else "") }) {
                Prefs.safeVideoSwitch = !Prefs.safeVideoSwitch; refresh(); toast("Applied after restarting Zapp")
            },
            SItem("Buffer", { listOf("Fast zapping (small buffer)", "Balanced (recommended)", "Stable (slow / unstable internet)")[Prefs.bufferProfile] }) {
                Dialogs.choose(this, "Buffer", listOf("Fast zapping (small buffer)", "Balanced (recommended)", "Stable (slow / unstable internet)"), Prefs.bufferProfile) { Prefs.bufferProfile = it; PlayerHub.rebuild(); refresh() }
            },
            SItem("Video Decoder", { if (Prefs.softwareDecoder) "Software (compatibility)" else "Hardware (fastest, recommended)" }) { Prefs.softwareDecoder = !Prefs.softwareDecoder; PlayerHub.rebuild(); refresh() },
            SItem("Limit Video to 1080p", { if (Prefs.limit1080) "On – smoother on weak boxes" else "Off" }) { Prefs.limit1080 = !Prefs.limit1080; PlayerHub.rebuild(); refresh() },
            SItem("Tunneled Playback", { if (Prefs.tunneling) "On" else "Off (turn on only if your box supports it)" }) { Prefs.tunneling = !Prefs.tunneling; PlayerHub.rebuild(); refresh() },
            SItem("Aspect Ratio", { listOf("Fit", "Stretch", "Zoom")[Prefs.aspectMode] }) { Dialogs.choose(this, "Aspect ratio", listOf("Fit", "Stretch", "Zoom"), Prefs.aspectMode) { Prefs.aspectMode = it; refresh() } },
            SItem("Preferred Audio Language", { Prefs.audioLang.ifEmpty { "Stream default" } }) {
                val langs = listOf("" to "Stream default") + Subtitles.LANGS
                Dialogs.choose(this, "Audio language", langs.map { it.second }) { Prefs.audioLang = langs[it].first; PlayerHub.rebuild(); refresh() }
            },
            SItem("User Agent", { Prefs.userAgent }) { Dialogs.input(this, "HTTP user agent", Prefs.userAgent) { if (it.isNotBlank()) { Prefs.userAgent = it.trim(); PlayerHub.rebuild(); refresh() } } }
        )

        4 -> listOf(
            SItem("Status", { epgStats }) {},
            SItem("Guide Sources & Priority", {
                val on = EpgSources.list().filter { it.enabled }
                if (on.isEmpty()) "None" else on.mapIndexed { n, e -> (if (n == 0) "Primary: " else if (n == 1) "Secondary: " else "Backup: ") + EpgSources.nice(e, on).first }.take(3).joinToString("   •   ")
            }) { manageSources() },
            SItem("+  Add Guide Link (XMLTV URL)", { "Any .xml or .xml.gz link – add as many as you like" }) { addGuideLink() },
            SItem("+  Add Free Country Guide", { "Generated per country – UK, Italy, Spain, Germany, France…" }) {
                val l = EpgSources.list()
                val have = l.filter { it.type == EpgSources.PRESET }.map { it.value }.toSet()
                val all = EpgPresets.ALL
                Dialogs.multi(this, "Free guides by country", all.map { it.name }, BooleanArray(all.size) { all[it].code in have }) { sel ->
                    val keep = l.filter { it.type != EpgSources.PRESET || all.indexOfFirst { p -> p.code == it.value }.let { i -> i >= 0 && sel[i] } }.toMutableList()
                    all.forEachIndexed { i, p -> if (sel[i] && p.code !in have) keep.add(EpgSources.Entry(EpgSources.PRESET, p.code)) }
                    EpgSources.save(keep); refresh(); askEpgUpdate()
                }
            },
            SItem("Days to Load", { "${Prefs.epgDays} days" }) { val v = (1..7).toList(); Dialogs.choose(this, "Days of guide to keep", v.map { "$it days" }, v.indexOf(Prefs.epgDays)) { Prefs.epgDays = v[it]; refresh() } },
            SItem("Time Shift", { val m = Prefs.epgOffsetMin; if (m == 0) "None" else "${if (m > 0) "+" else ""}${m / 60} h" }) {
                val v = (-12..12).toList()
                Dialogs.choose(this, "Shift all guide times by", v.map { if (it == 0) "None" else "${if (it > 0) "+" else ""}$it h" }, v.indexOf(Prefs.epgOffsetMin / 60)) { Prefs.epgOffsetMin = v[it] * 60; refresh(); askEpgUpdate() }
            },
            SItem("Auto-Update", { "The guide updates automatically together with the playlist (see Automatic updates). Unchanged sources are skipped, so it is fast." }) {},
            SItem("Update TV Guide Now", { val s = EpgImporter.state.value; if (s.running) s.stage else if (s.error.isNotEmpty()) "Last run: ${s.stage} – ${s.error.take(120)}" else s.stage.ifEmpty { "Download and link all guide sources" } }) {
                val ctx = applicationContext
                ProcessLifecycleOwner.get().lifecycleScope.launch { EpgImporter.importAll(ctx, force = true) }
                toast("Updating TV Guide in the background")
            },
            SItem("Re-Link Channels Automatically", { "Runs the name matcher again (your manual links are kept)" }) {
                lifecycleScope.launch { EpgImporter.rematch(); toast("Channels re-linked"); showSection(4) }
            }
        )

        5 -> listOf(
            SItem("Automatic Subtitles", { if (Prefs.subsAuto) "On – downloads subtitles when a movie has none in your language" else "Off" }) { Prefs.subsAuto = !Prefs.subsAuto; refresh() },
            SItem("Subtitle Language", { Subtitles.LANGS.firstOrNull { it.first == Prefs.subsLang }?.second ?: Prefs.subsLang }) {
                val l = Subtitles.LANGS
                Dialogs.choose(this, "Subtitle language", l.map { it.second }, l.indexOfFirst { it.first == Prefs.subsLang }) { Prefs.subsLang = l[it].first; PlayerHub.rebuild(); refresh() }
            },
            SItem("Subtitle Size", { listOf("Small", "Normal", "Large", "Extra large")[Prefs.subsSize] }) {
                Dialogs.choose(this, "Subtitle size", listOf("Small", "Normal", "Large", "Extra large"), Prefs.subsSize) { Prefs.subsSize = it; refresh() }
            },
            SItem("Subtitle Style", { SubStyle.NAMES[Prefs.subsStyle] }) {
                Dialogs.choose(this, "Subtitle style", SubStyle.NAMES, Prefs.subsStyle) { Prefs.subsStyle = it; refresh() }
            },
            SItem("Subtitle Position", { SubStyle.POSITIONS[Prefs.subsPosition] }) {
                Dialogs.choose(this, "Subtitle position", SubStyle.POSITIONS, Prefs.subsPosition) { Prefs.subsPosition = it; refresh() }
            },
            SItem("OpenSubtitles API Key", { if (Prefs.osApiKey.isEmpty()) "Not set – free at opensubtitles.com → API consumers" else "Set (${Prefs.osApiKey.take(4)}…)" }) {
                Dialogs.input(this, "OpenSubtitles API key", Prefs.osApiKey) { Prefs.osApiKey = it.trim(); refresh() }
            },
            SItem("OpenSubtitles Username (Optional)", { Prefs.osUser.ifEmpty { "Not set – raises the daily download limit" } }) {
                Dialogs.input(this, "OpenSubtitles username", Prefs.osUser) { Prefs.osUser = it.trim(); refresh() }
            },
            SItem("OpenSubtitles Password", { if (Prefs.osPassEnc.isEmpty()) "Not set" else "••••••  (encrypted)" }) {
                Dialogs.input(this, "OpenSubtitles password", "", "", password = true) { Prefs.osPassEnc = CryptoBox.encrypt(it); refresh() }
            }
        )

        6 -> listOf(
            SItem("Low-End Device Mode", { if (Prefs.liteMode) "On – lighter Home screen and updates for slower boxes" + (if (Prefs.lowRamBox) " (recommended for this box)" else "") else "Off" + (if (Prefs.lowRamBox) " – recommended ON for this box" else "") }) {
                Prefs.liteMode = !Prefs.liteMode; refresh()
                toast(if (Prefs.liteMode) "Low-end mode on – fully applied after restarting Zapp" else "Low-end mode off – fully applied after restarting Zapp")
            },
            SItem("Colour Theme", { Themes.NAMES[Prefs.theme] }) { Dialogs.choose(this, "Theme", Themes.NAMES, Prefs.theme) { Prefs.theme = it; recreate() } },
            SItem("24-Hour Clock", { onOff(Prefs.clock24) }) { Prefs.clock24 = !Prefs.clock24; refresh() },
            SItem("Live Preview on Home Screen", { if (Prefs.homePreview) "On – your last channel plays silently in the Live card" else "Off" }) { Prefs.homePreview = !Prefs.homePreview; refresh() },
            SItem("Animations", { if (Prefs.animations) "On" else "Off (for very slow boxes)" }) { Prefs.animations = !Prefs.animations; refresh() }
        )

        8 -> listOf(
            SItem("AI-SR Picture Upscaling", { aiSrSummary() }) { aiSrClick() },
            SItem("Check This Box for AI-SR", { "Finds out if this box can use AI super resolution (AI-SR)" }) { aiSrCheck() },
            SItem("Show AI-SR Sign on Screen", { if (Prefs.aiSrBadge) "On – small sign while the picture is being upscaled" else "Off" }) { Prefs.aiSrBadge = !Prefs.aiSrBadge; refresh() },
            SItem("What Is AI-SR?", { "The box's AI chip sharpens lower-resolution video (720p / 1080p) to look closer to 4K on a 4K TV. Only some boxes have it." }) {}
        )
        7 -> listOf(
            SItem("Save Backup File", { "Playlists, logins, favourites, progress, guide links and settings – password protected" }) { BackupUi.saveToFile(this) },
            SItem("Send to Another Box", { "Direct transfer over your home Wi-Fi / network" }) { BackupUi.sendToBox(this) },
            SItem("Restore Backup", { "From another box, a file or a link" }) { BackupUi.restoreMenu(this) { showSection(0) } }
        )

        else -> listOf(
            SItem("Version", { "Zapp ${BuildConfig.VERSION_NAME} (build ${BuildConfig.VERSION_CODE})" }) {},
            SItem("Last Error Report", { val f = java.io.File(filesDir, "last_crash.txt"); if (f.exists()) f.readLines().firstOrNull().orEmpty() else "No errors – all good" }) {
                val f = java.io.File(filesDir, "last_crash.txt")
                if (!f.exists()) { toast("No errors recorded"); return@SItem }
                androidx.appcompat.app.AlertDialog.Builder(this).setTitle("Last error")
                    .setMessage(f.readText().take(3000))
                    .setPositiveButton("Close", null)
                    .setNegativeButton("Clear") { _, _ -> f.delete(); refresh() }.show()
            },
            SItem("Check for App Update", { "Download link: github.com/${BuildConfig.REPO_SLUG}/releases" }) {
                lifecycleScope.launch {
                    val r = AppUpdater.newer()
                    if (r == null) toast("You have the latest version") else Dialogs.confirm(this@SettingsActivity, "Update available", "${r.name} is ready.", "Install") { UpdateUi.install(this@SettingsActivity, r) }
                }
            },
            SItem("Clear Image Cache", { "Frees storage used by logos and posters" }) {
                imageLoader.memoryCache?.clear(); cacheDir.resolve("img").deleteRecursively(); toast("Image cache cleared")
            },
            SItem("Exit Zapp", { "Stops playback and closes the app completely (or press BACK twice on the home screen)" }) { AppExit.quit(this) },
            SItem("Security", { "Logins are encrypted with a hardware-backed Android Keystore key and excluded from cloud backups." }) {}
        )
    }

    private fun hhmm(m: Int) = String.format("%02d:%02d", m / 60, m % 60)

    private fun askEpgUpdate() {
        Dialogs.confirm(this, "Update TV Guide now?", "Download the guide with the new settings.", "Update") {
            val ctx = applicationContext
            ProcessLifecycleOwner.get().lifecycleScope.launch { EpgImporter.importAll(ctx, force = true) }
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

    private fun playlistMenu(p: com.zapptv.data.Playlist) {
        Dialogs.choose(this, p.name, listOf("Use this playlist", "Update now", "Edit login", "Delete")) { w ->
            when (w) {
                0 -> { Prefs.activePlaylist = p.id; showSection(0) }
                1 -> { val ctx = applicationContext; ProcessLifecycleOwner.get().lifecycleScope.launch { Importer.refresh(ctx, p.id) }; toast("Updating ${p.name}…") }
                2 -> startActivity(Intent(this, AddPlaylistActivity::class.java).putExtra("id", p.id))
                3 -> Dialogs.confirm(this, "Delete ${p.name}?", "Channels, favourites and progress for this playlist will be removed from this box.", "Delete") {
                    lifecycleScope.launch { Repo.deletePlaylist(p.id); showSection(0) }
                }
            }
        }
    }

    inner class SecAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            object : RecyclerView.ViewHolder(LayoutInflater.from(parent.context).inflate(R.layout.item_category, parent, false)) {}
        override fun getItemCount() = sections.size
        override fun onBindViewHolder(h: RecyclerView.ViewHolder, pos: Int, payloads: MutableList<Any>) {
            if (payloads.isNotEmpty()) { h.itemView.isActivated = pos == section && !secView.hasFocus(); return }
            onBindViewHolder(h, pos)
        }
        override fun onBindViewHolder(h: RecyclerView.ViewHolder, pos: Int) {
            h.itemView.findViewById<TextView>(R.id.name).text = sections[pos]
            h.itemView.findViewById<TextView>(R.id.count).text = ""
            h.itemView.isActivated = pos == section && !secView.hasFocus()
            h.itemView.setOnFocusChangeListener { _, has -> if (has && pos != section) showSection(pos) }
            h.itemView.setOnClickListener { showSection(pos); itemsView.post { itemsView.getChildAt(0)?.requestFocus() } }
            h.itemView.setOnKeyListener { _, k, e ->
                if (e.action == KeyEvent.ACTION_DOWN && k == KeyEvent.KEYCODE_DPAD_RIGHT) { itemsView.getChildAt(0)?.requestFocus(); true } else false
            }
        }
    }

    inner class ItemAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            object : RecyclerView.ViewHolder(LayoutInflater.from(parent.context).inflate(R.layout.item_setting, parent, false)) {}
        override fun getItemCount() = items.size
        override fun onBindViewHolder(h: RecyclerView.ViewHolder, pos: Int) {
            val it = items[pos]
            h.itemView.findViewById<TextView>(R.id.name).text = it.title
            val v = it.value()
            h.itemView.findViewById<TextView>(R.id.count).apply { text = v; show(v.isNotEmpty()) }
            h.itemView.setOnClickListener { _ -> it.action() }
            h.itemView.setOnKeyListener { _, k, e ->
                if (e.action == KeyEvent.ACTION_DOWN && k == KeyEvent.KEYCODE_DPAD_LEFT) { secView.findViewHolderForAdapterPosition(section)?.itemView?.requestFocus(); true } else false
            }
        }
    }
}

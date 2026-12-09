package com.zapptv.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.C
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.zapptv.R
import com.zapptv.core.Prefs
import com.zapptv.data.History
import com.zapptv.data.Kind
import com.zapptv.data.Movie
import com.zapptv.data.Playlist
import com.zapptv.data.Repo
import com.zapptv.player.PStatus
import com.zapptv.player.PlayerHub
import com.zapptv.player.Subtitles
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** A movie or an episode ready to play. extra (episodes) = "seriesId|season|episode|ext|directUrlTemplate" */
data class VodItem(
    val kind: Int, val itemId: String, val title: String, val image: String, val url: String,
    val tmdb: String, val season: Int, val episode: Int, val extra: String,
    val seriesName: String = "", val seriesCover: String = ""
) {
    companion object {
        fun movie(p: Playlist, m: Movie) = VodItem(Kind.MOVIE, m.streamId, m.name, m.cover, Repo.movieUrl(p, m), m.tmdb, 0, 0, "")
    }
}

class PlayerActivity : BaseActivity() {
    override val uiState: String get() = com.zapptv.sync.UiState.FULL
    companion object {
        private var queue: List<VodItem> = emptyList()
        private var index = 0
        /** 0 = ask, 1 = resume silently, 2 = from the beginning */
        private var resumeMode = 0
        fun start(ctx: Context, items: List<VodItem>, idx: Int, mode: Int = 0) {
            queue = items; index = idx; resumeMode = mode
            ctx.startActivity(Intent(ctx, PlayerActivity::class.java))
        }
    }

    private lateinit var pv: PlayerView
    private lateinit var pl: Playlist
    private var item: VodItem? = null
    private var saveJob: Job? = null
    private var nextJob: Job? = null
    private var autoSubsTried = false
    private var seekAccum = 0L
    private var seekJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_player)
        pv = findViewById(R.id.player)
        pv.player = PlayerHub.player()
        PlayerHub.claim(this)
        PlayerHub.player().volume = 1f
        pv.useController = false           // our own clean info panel instead of the stock controls
        pv.resizeMode = when (Prefs.aspectMode) { 1 -> AspectRatioFrameLayout.RESIZE_MODE_FILL; 2 -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM; else -> AspectRatioFrameLayout.RESIZE_MODE_FIT }
        pv.subtitleView?.let { SubStyle.apply(it) }
        setupButtons()
        // downloaded subtitles: the right line for the current moment, ~6 times a second (cheap binary search)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                var shown: com.zapptv.player.Srt.Cue? = null
                while (true) {
                    val ext = PlayerHub.external
                    if (ext != null) {
                        val c = com.zapptv.player.Srt.at(ext.cues, PlayerHub.player().currentPosition - PlayerHub.subOffsetMs)
                        if (c !== shown) {
                            shown = c
                            pv.subtitleView?.setCues(if (c == null) emptyList() else listOf(androidx.media3.common.text.Cue.Builder().setText(c.text).build()))
                        }
                    } else if (shown != null) { shown = null; pv.subtitleView?.setCues(emptyList()) }
                    delay(50)
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                val badge = findViewById<android.view.View>(R.id.aiSrBadge)
                while (true) {
                    val vf = PlayerHub.player().videoFormat
                    val fps = vf?.frameRate?.takeIf { it > 0 }?.let { Math.round(it) } ?: PlayerHub.measuredFps
                    if (fps > 0) com.zapptv.player.FrameRate.apply(this@PlayerActivity, fps)
                    val h = vf?.height ?: 0
                    badge.show(!infoVisible() && com.zapptv.core.AiSr.enhancing(this@PlayerActivity, h))
                    delay(1500)
                }
            }
        }
        PlayerHub.player().addListener(listener)
        // the "Next Episode" card during the last seconds of an episode
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) { while (true) { updateNextCard(); delay(400) } }
        }

        lifecycleScope.launch {
            pl = Repo.active() ?: run { finish(); return@launch }
            playCurrent(askResume = true)
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                PlayerHub.status.collect { s ->
                    val box = findViewById<android.view.View>(R.id.statusBox)
                    val t = findViewById<TextView>(R.id.statusText)
                    when (s.state) {
                        PStatus.RECONNECTING -> { box.show(true); t.text = "Connection lost – retrying (${s.attempt})…\n${s.message}" }
                        PStatus.ERROR -> { box.show(true); t.text = "Cannot play: ${s.message}" }
                        else -> box.show(false)
                    }
                }
            }
        }
    }

    private suspend fun playCurrent(askResume: Boolean) {
        val cur = queue.getOrNull(index) ?: run { finish(); return }
        item = cur
        autoSubsTried = false
        nextDismissed = false
        showNextCard(false)
        PlayerHub.external = null
        findViewById<TextView>(R.id.title).text = cur.title
        findViewById<TextView>(R.id.vodSub).text = if (cur.kind == Kind.EPISODE) "${cur.seriesName}   •   Season ${cur.season}, Episode ${cur.episode}" else "Movie"
        val h = Repo.db.user().history(pl.id, cur.kind, cur.itemId)
        val pos = (h?.positionMs ?: 0L).coerceAtLeast(0L)
        if (askResume && resumeMode == 1) { resumeMode = 0; start(cur, pos); return }
        if (askResume && resumeMode == 2) { resumeMode = 0; start(cur, 0); return }
        if (askResume && pos > 30_000 && (h?.durationMs ?: 0) > 0 && pos < (h!!.durationMs * 0.95)) {
            val opts = listOf("▶  Resume from ${fmtPos(pos)}", "⟲  Start from the beginning", "✕  Remove from Continue watching")
            Dialogs.chooseOrCancel(this, cur.title, opts, onCancel = { finish() }) { w ->
                when (w) {
                    0 -> start(cur, pos)
                    1 -> start(cur, 0)
                    else -> lifecycleScope.launch {
                        Repo.db.user().removeHistory(pl.id, cur.kind, cur.itemId)
                        toast("Removed from Continue watching"); finish()
                    }
                }
            }
        } else start(cur, 0)
    }

    private fun start(it: VodItem, pos: Long) {
        PlayerHub.playVod(it.url, it.title, pos)
        saveJob?.cancel()
        saveJob = lifecycleScope.launch { while (isActive) { delay(10_000); saveProgress() } }
    }

    private fun fmtPos(ms: Long): String {
        val s = ms / 1000
        return if (s >= 3600) String.format("%d:%02d:%02d", s / 3600, (s % 3600) / 60, s % 60) else String.format("%d:%02d", s / 60, s % 60)
    }

    private val listener = object : Player.Listener {
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (userToggle || !playWhenReady) showPauseState()
            userToggle = false
        }
        override fun onPlaybackStateChanged(state: Int) {
            if (state == Player.STATE_ENDED && !PlayerHub.isLive) onEnded()
        }
        override fun onTracksChanged(tracks: Tracks) {
            if (autoSubsTried || !Prefs.subsAuto) return
            val cur = item ?: return
            if (tracks.groups.isEmpty()) return
            autoSubsTried = true
            val want = Prefs.subsLang.substringBefore('-').lowercase()
            val hasLang = tracks.groups.any { g ->
                g.type == C.TRACK_TYPE_TEXT && (0 until g.length).any { i -> g.getTrackFormat(i).language?.lowercase()?.startsWith(want) == true }
            }
            // the film carries its own subtitles in your language: use them (instant, no download)
            if (hasLang) { PlayerHub.preferEmbeddedSubs(want); return }
            if (!Subtitles.configured()) return
            lifecycleScope.launch {
                val seriesTitle = if (cur.kind == Kind.EPISODE) cur.seriesName.ifEmpty { cur.title } else cur.title
                val sub = Subtitles.auto(applicationContext, seriesTitle, cur.tmdb, cur.season, cur.episode)
                if (sub != null && item == cur) { PlayerHub.addSubtitle(sub.cues, sub.label); toast("Subtitles added (${sub.language.uppercase()})") }
            }
        }
    }

    // ------------------------------------------------------------------ next episode
    private var nextDismissed = false
    private fun nextCard() = findViewById<android.view.View>(R.id.nextCard)
    private fun nextCardVisible() = nextCard().visibility == android.view.View.VISIBLE

    /** the last 30 s of an episode (10 s for very short ones; 5 % of it in between) */
    private fun nextLead(dur: Long) = (dur / 20).coerceIn(10_000L, 30_000L)

    private fun showNextCard(on: Boolean) {
        val c = nextCard()
        if (on == nextCardVisible()) return
        c.animate().cancel()
        if (on) {
            c.show(true)
            if (Prefs.animations) { c.alpha = 0f; c.translationY = dp(16).toFloat(); c.animate().alpha(1f).translationY(0f).setDuration(220).withLayer().start() }
            else { c.alpha = 1f; c.translationY = 0f }
        } else { c.alpha = 1f; c.translationY = 0f; c.show(false) }
    }

    private fun updateNextCard() {
        val cur = item
        val next = queue.getOrNull(index + 1)
        val p = PlayerHub.player()
        val dur = p.duration.takeIf { it > 0 && it != C.TIME_UNSET } ?: 0L
        if (cur == null || cur.kind != Kind.EPISODE || next == null || dur <= 0 || nextJob?.isActive == true || timingVisible()) { showNextCard(false); return }
        val rem = dur - p.currentPosition
        val lead = nextLead(dur)
        if (rem > lead + 5_000) nextDismissed = false   // you went back: the card may come again later
        val want = rem in 1..lead && !nextDismissed && p.playbackState != Player.STATE_ENDED
        if (want) {
            findViewById<TextView>(R.id.nextCardTitle).text = "▶  Next Episode  ·  ${(rem + 999) / 1000} s"
            findViewById<TextView>(R.id.nextCardName).text = "S${next.season} E${next.episode}" + if (next.title.isNotBlank()) "  •  ${next.title}" else ""
        }
        showNextCard(want)
    }

    /** OK on the card (or the card ran out): this episode counts as watched and the next one starts */
    private fun playNextNow() {
        showNextCard(false)
        nextJob?.cancel()
        findViewById<TextView>(R.id.nextBox).show(false)
        lifecycleScope.launch { saveProgress(finished = true); index++; playCurrent(false) }
    }

    private fun onEnded() {
        // the card was showing (you did not hide it): straight on to the next episode
        if (nextCardVisible() && index + 1 < queue.size) { playNextNow(); return }
        showNextCard(false)
        lifecycleScope.launch { saveProgress(finished = true) }
        if (index + 1 < queue.size) {
            val nb = findViewById<TextView>(R.id.nextBox)
            nextJob?.cancel()
            nextJob = lifecycleScope.launch {
                for (s in 5 downTo 1) { nb.text = "Next episode in $s…  (OK = play now, BACK = cancel)"; nb.show(true); delay(1000) }
                nb.show(false); index++; playCurrent(askResume = false)
            }
        } else finish()
    }

    private suspend fun saveProgress(finished: Boolean = false) {
        val it = item ?: return
        if (it.kind == Kind.CATCHUP) return
        val p = PlayerHub.player()
        val dur = p.duration.takeIf { d -> d > 0 } ?: 0L
        val pos = if (finished || (dur > 0 && p.currentPosition > dur * 0.95)) -1L else p.currentPosition
        if (pos == 0L) return
        val now = System.currentTimeMillis()
        val img = if (it.kind == Kind.EPISODE) it.seriesCover.ifEmpty { it.image } else it.image
        val name = if (it.kind == Kind.EPISODE) "${it.seriesName} S${it.season}E${it.episode}" else it.title
        Repo.db.user().putHistory(History(pl.id, it.kind, it.itemId, name, img, pos, dur, now, it.extra))
        if (it.kind == Kind.EPISODE) {
            val sid = it.extra.substringBefore('|')
            Repo.db.user().putHistory(History(pl.id, Kind.SERIES, sid, it.seriesName, it.seriesCover, 0, 0, now, it.itemId))
        }
    }

    private fun showSeek(deltaMs: Long) {
        val p = PlayerHub.player()
        seekAccum += deltaMs
        val target = (p.currentPosition + seekAccum).coerceIn(0, if (p.duration > 0) p.duration else Long.MAX_VALUE)
        val hint = findViewById<TextView>(R.id.seekHint)
        hint.text = (if (seekAccum > 0) "+" else "−") + "${Math.abs(seekAccum) / 1000}s   ${fmtPos(target)}"
        hint.show(true)
        seekJob?.cancel()
        seekJob = lifecycleScope.launch {
            delay(700)
            p.seekTo(target); seekAccum = 0; hint.show(false)
        }
    }

    private var lastKey = 0L

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && timingVisible()) return timingKey(event)
        if (event.action == KeyEvent.ACTION_DOWN) {
            lastKey = System.currentTimeMillis()
            val k = event.keyCode
            // the Next Episode card: OK plays it, BACK hides it (with the info panel open, the keys work the panel)
            if (nextCardVisible() && !infoVisible()) {
                if (Keys.isOk(k)) { playNextNow(); return true }
                if (k == KeyEvent.KEYCODE_BACK) { nextDismissed = true; showNextCard(false); return true }
            }
            if (nextJob?.isActive == true) {
                if (Keys.isOk(k)) { nextJob?.cancel(); findViewById<TextView>(R.id.nextBox).show(false); index++; lifecycleScope.launch { playCurrent(false) }; return true }
                if (k == KeyEvent.KEYCODE_BACK) { nextJob?.cancel(); findViewById<TextView>(R.id.nextBox).show(false); return true }
            }
            val btns = findViewById<android.view.View>(R.id.vodBtns)
            val inBtns = currentFocus?.let { f -> f.parent === btns } == true
            if (inBtns) {
                // the icon row: LEFT / RIGHT / OK work on the buttons, UP or BACK return to the timeline
                showInfo()
                when (k) {
                    KeyEvent.KEYCODE_DPAD_UP -> { buttonsFocusable(false); return true }
                    KeyEvent.KEYCODE_BACK -> { hideInfo(); return true }
                    KeyEvent.KEYCODE_DPAD_DOWN -> return true
                }
                if (k != KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) return super.dispatchKeyEvent(event)
            }
            when {
                Keys.isDown(k) && infoVisible() -> { buttonsFocusable(true); findViewById<android.view.View>(R.id.bPlay).requestFocus(); return true }
                k == KeyEvent.KEYCODE_DPAD_LEFT || k == KeyEvent.KEYCODE_MEDIA_REWIND -> { showSeek(-10_000); showInfo(); return true }
                k == KeyEvent.KEYCODE_DPAD_RIGHT || k == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { showSeek(30_000); showInfo(); return true }
                // first OK shows what you are watching and where you are, the second OK pauses / plays
                Keys.isOk(k) -> { if (infoVisible()) togglePause() else showInfo(); return true }
                k == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE || k == KeyEvent.KEYCODE_MEDIA_PLAY || k == KeyEvent.KEYCODE_MEDIA_PAUSE -> { togglePause(); return true }
                Keys.isUp(k) || Keys.isDown(k) -> { showInfo(); return true }
                Keys.isMenu(k) -> { menu(); return true }
                // BACK first removes the panel (the movie keeps playing / stays paused), the next BACK leaves
                k == KeyEvent.KEYCODE_BACK && infoVisible() -> { hideInfo(); return true }
                k == KeyEvent.KEYCODE_BACK -> { leave(); return true }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    // ------------------------------------------------------------------ info panel / pause
    private var infoJob: Job? = null
    private fun infoVisible() = findViewById<android.view.View>(R.id.vodInfo).visibility == android.view.View.VISIBLE

    private fun showInfo() {
        lastKey = maxOf(lastKey, System.currentTimeMillis())
        val v = findViewById<android.view.View>(R.id.vodInfo)
        refreshButtons()
        if (!infoVisible()) {
            v.show(true)
            if (Prefs.animations) { v.alpha = 0f; v.animate().alpha(1f).setDuration(150).withLayer().start() }
        }
        infoJob?.cancel()
        infoJob = lifecycleScope.launch {
            while (isActive) {
                updateInfo()
                delay(250)
                // while playing it goes away 2.5 s after the last button press; while paused it stays
                if (PlayerHub.player().playWhenReady && seekJob?.isActive != true &&
                    System.currentTimeMillis() - lastKey > 2500) { hideInfo(); break }
            }
        }
    }

    private fun hideInfo() {
        infoJob?.cancel()
        buttonsFocusable(false)
        findViewById<android.view.View>(R.id.vodInfo).show(false)
    }

    private fun updateInfo() {
        val p = PlayerHub.player()
        val dur = p.duration.takeIf { it > 0 } ?: 0L
        val pos = (p.currentPosition + seekAccum).coerceIn(0, if (dur > 0) dur else Long.MAX_VALUE)
        findViewById<TextView>(R.id.vodPos).text = fmtPos(pos)
        findViewById<TextView>(R.id.vodDur).text = if (dur > 0) fmtPos(dur) else ""
        findViewById<android.widget.ProgressBar>(R.id.vodProg).apply {
            progress = if (dur > 0) ((pos * 1000) / dur).toInt() else 0
            secondaryProgress = if (dur > 0) ((p.bufferedPosition * 1000) / dur).toInt() else 0
        }
        findViewById<TextView>(R.id.vodEnds).text = if (dur > 0) {
            val left = dur - pos
            "${left / 60000} min left   •   ends at ${Fmt.time(System.currentTimeMillis() + left)}"
        } else ""
    }

    /** OK (second press) = pause / play. A clean symbol in the middle, never stuck on screen. */
    private var userToggle = false
    private fun togglePause() {
        val p = PlayerHub.player()
        userToggle = true
        p.playWhenReady = !p.playWhenReady
        showInfo()
    }

    private fun buttonsFocusable(on: Boolean) {
        val row = findViewById<android.view.ViewGroup>(R.id.vodBtns)
        // the whole row is blocked at once: focus can't hop from button to button (that made them all flash)
        row.descendantFocusability = if (on) android.view.ViewGroup.FOCUS_AFTER_DESCENDANTS else android.view.ViewGroup.FOCUS_BLOCK_DESCENDANTS
        // the timeline is "active" (bright) when the buttons are not in use
        findViewById<android.view.View>(R.id.vodProg).alpha = if (on) 0.5f else 1f
        if (!on) currentFocus?.let { if (it.parent === row) it.clearFocus() }
    }

    private fun setupButtons() {
        buttonsFocusable(false)
        findViewById<android.view.View>(R.id.bPlay).setOnClickListener { togglePause() }
        findViewById<android.view.View>(R.id.bRestart).setOnClickListener { PlayerHub.player().seekTo(0); PlayerHub.player().playWhenReady = true; showInfo() }
        findViewById<android.view.View>(R.id.bAudio).setOnClickListener { TrackUi.audio(this) }
        findViewById<android.view.View>(R.id.bSubs).setOnClickListener { TrackUi.subtitles(this) { onlineSubs() } }
        findViewById<android.view.View>(R.id.bFind).setOnClickListener { onlineSubs() }
        findViewById<android.view.View>(R.id.bTiming).setOnClickListener { subtitleTiming() }
        findViewById<android.view.View>(R.id.bSpeed).setOnClickListener {
            val speeds = listOf(0.75f, 1f, 1.25f, 1.5f, 2f)
            val cur = speeds.indexOfFirst { it == PlayerHub.player().playbackParameters.speed }
            Dialogs.choose(this, "Playback Speed", speeds.map { if (it == 1f) "Normal" else "${it}x" }, cur) { i -> PlayerHub.player().playbackParameters = PlaybackParameters(speeds[i]) }
        }
        findViewById<android.view.View>(R.id.bAspect).setOnClickListener {
            Dialogs.choose(this, "Picture", listOf("Fit (Original)", "Stretch to Screen", "Zoom / Crop"), Prefs.aspectMode) { a ->
                Prefs.aspectMode = a
                pv.resizeMode = when (a) { 1 -> AspectRatioFrameLayout.RESIZE_MODE_FILL; 2 -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM; else -> AspectRatioFrameLayout.RESIZE_MODE_FIT }
            }
        }
        findViewById<android.view.View>(R.id.bNext).setOnClickListener { lifecycleScope.launch { saveProgress(); index++; playCurrent(false) } }
    }

    private fun refreshButtons() {
        val paused = !PlayerHub.player().playWhenReady
        findViewById<android.widget.ImageView>(R.id.bPlayImg).setImageResource(if (paused) R.drawable.ic_play_big else R.drawable.ic_pause_big)
        findViewById<TextView>(R.id.bPlayTxt).text = if (paused) "Play" else "Pause"
        findViewById<android.view.View>(R.id.bNext).show(index + 1 < queue.size)
    }

    private var iconJob: Job? = null
    private fun showPauseState() {
        refreshButtons()
        val paused = !PlayerHub.player().playWhenReady
        val box = findViewById<android.view.View>(R.id.centerIcon)
        findViewById<android.widget.ImageView>(R.id.centerImg).setImageResource(if (paused) R.drawable.ic_pause_big else R.drawable.ic_play_big)
        iconJob?.cancel()
        box.show(true)
        if (paused) { box.alpha = 1f; showInfo() }
        else iconJob = lifecycleScope.launch { delay(700); box.animate().alpha(0f).setDuration(200).withEndAction { box.show(false); box.alpha = 1f }.start() }
    }

    /** BACK: stop the video before the screen closes – no black pause while the decoder lets go of the screen. */
    private fun leave() {
        saveNow()
        saveJob?.cancel()
        PlayerHub.player().removeListener(listener)
        PlayerHub.stopIfOwner(this)
        pv.player = null
        left = true
        finish()
        overridePendingTransition(0, 0)
    }
    private var left = false

    private fun saveNow() {
        val it = item
        if (it != null && it.kind != Kind.CATCHUP && ::pl.isInitialized) {
            val p = PlayerHub.player()
            val dur = p.duration.takeIf { d -> d > 0 } ?: 0L
            val pos = if (dur > 0 && p.currentPosition > dur * 0.95) -1L else p.currentPosition
            if (pos != 0L) {
                val img = if (it.kind == Kind.EPISODE) it.seriesCover.ifEmpty { it.image } else it.image
                val name = if (it.kind == Kind.EPISODE) "${it.seriesName} S${it.season}E${it.episode}" else it.title
                val h = History(pl.id, it.kind, it.itemId, name, img, pos, dur, System.currentTimeMillis(), it.extra)
                androidx.lifecycle.ProcessLifecycleOwner.get().lifecycleScope.launch { Repo.db.user().putHistory(h) }
                if (it.kind == Kind.EPISODE) {
                    val sid = it.extra.substringBefore('|')
                    val sh = History(pl.id, Kind.SERIES, sid, it.seriesName, it.seriesCover, 0, 0, System.currentTimeMillis(), it.itemId)
                    androidx.lifecycle.ProcessLifecycleOwner.get().lifecycleScope.launch { Repo.db.user().putHistory(sh) }
                }
            }
        }
    }

    // ------------------------------------------------------------------ subtitle timing (small box)
    private var timingIdle: Job? = null
    private fun timingVisible() = findViewById<android.view.View>(R.id.timingBox).visibility == android.view.View.VISIBLE

    private fun showTimingValue() {
        val o = PlayerHub.subOffsetMs
        findViewById<TextView>(R.id.timingValue).text =
            if (o == 0L) "0.0 s" else (if (o > 0) "+" else "−") + String.format(java.util.Locale.US, "%.1f s", kotlin.math.abs(o) / 1000.0)
    }

    /** ◀ / ▶ move downloaded subtitles by 0.1 s (faster while held), OK or BACK closes. */
    private fun subtitleTiming() {
        if (PlayerHub.external == null) {
            Dialogs.info(this, "Subtitle Timing", "Timing can be changed for subtitles loaded from \"Find subtitles\". Subtitles built into the video are already in time with it."); return
        }
        hideInfo()
        findViewById<android.view.View>(R.id.timingBox).show(true)
        showTimingValue()
        bumpTimingIdle()
    }

    private fun bumpTimingIdle() {
        timingIdle?.cancel()
        timingIdle = lifecycleScope.launch { delay(6000); findViewById<android.view.View>(R.id.timingBox).show(false) }
    }

    private fun timingKey(e: KeyEvent): Boolean {
        val k = e.keyCode
        val dir = when (k) { KeyEvent.KEYCODE_DPAD_LEFT -> -1; KeyEvent.KEYCODE_DPAD_RIGHT -> 1; else -> 0 }
        if (dir != 0) {
            // held down: 0.1 s → 0.5 s → 1 s steps
            val step = when { e.repeatCount > 40 -> 1000L; e.repeatCount > 12 -> 500L; else -> 100L }
            PlayerHub.subOffsetMs = ((PlayerHub.subOffsetMs + dir * step) / 100) * 100
            showTimingValue(); bumpTimingIdle(); return true
        }
        if (Keys.isOk(k) || k == KeyEvent.KEYCODE_BACK) { timingIdle?.cancel(); findViewById<android.view.View>(R.id.timingBox).show(false); return true }
        return true
    }

    private fun menu() {
        val opts = mutableListOf("Audio Track", "Subtitles", "Search Subtitles Online", "Playback Speed", "Aspect Ratio", "Subtitle Timing")
        if (index + 1 < queue.size) opts.add("Next Episode")
        Dialogs.choose(this, item?.title ?: "Options", opts) { w ->
            when (w) {
                0 -> TrackUi.audio(this)
                1 -> TrackUi.subtitles(this) { onlineSubs() }
                2 -> onlineSubs()
                3 -> {
                    val speeds = listOf(0.75f, 1f, 1.25f, 1.5f, 2f)
                    Dialogs.choose(this, "Speed", speeds.map { "${it}x" }) { s -> PlayerHub.player().playbackParameters = PlaybackParameters(speeds[s]) }
                }
                4 -> Dialogs.choose(this, "Aspect Ratio", listOf("Fit", "Stretch", "Zoom"), Prefs.aspectMode) { a ->
                    Prefs.aspectMode = a
                    pv.resizeMode = when (a) { 1 -> AspectRatioFrameLayout.RESIZE_MODE_FILL; 2 -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM; else -> AspectRatioFrameLayout.RESIZE_MODE_FIT }
                }
                5 -> subtitleTiming()
                6 -> { lifecycleScope.launch { saveProgress(); index++; playCurrent(false) } }
            }
        }
    }

    private fun onlineSubs() {
        val cur = item ?: return
        if (!Subtitles.configured()) {
            Dialogs.info(this, "Online subtitles", "To download subtitles automatically, create a free account at opensubtitles.com, open \"API Consumers\", create a key and enter it in Settings → Subtitles."); return
        }
        val langs = Subtitles.LANGS
        Dialogs.choose(this, "Subtitle language", langs.map { it.second }, langs.indexOfFirst { it.first == Prefs.subsLang }) { li ->
            val lang = langs[li].first
            lifecycleScope.launch {
                toast("Searching subtitles…")
                try {
                    val title = if (cur.kind == Kind.EPISODE) cur.seriesName.ifEmpty { cur.title } else cur.title
                    val res = Subtitles.search(title, cur.tmdb, cur.season, cur.episode, lang)
                    if (res.isEmpty()) { toast("No subtitles found"); return@launch }
                    Dialogs.choose(this@PlayerActivity, "Choose subtitles", res.take(25).map { "${it.language.uppercase()}  ${it.release.take(60)}  (${it.downloads}↓)" }) { ri ->
                        lifecycleScope.launch {
                            try { val l = Subtitles.download(applicationContext, res[ri]); PlayerHub.addSubtitle(l.cues, l.label); toast("Subtitles loaded") }
                            catch (e: Exception) { toast(e.message ?: "Download failed") }
                        }
                    }
                } catch (e: Exception) { toast(e.message ?: "Search failed") }
            }
        }
    }

    override fun onStop() {
        super.onStop()
        com.zapptv.player.FrameRate.reset(this)
        if (!left) {
            saveNow()
            saveJob?.cancel()
            PlayerHub.player().removeListener(listener)
            PlayerHub.stopIfOwner(this)
            pv.player = null
            finish()
        }
    }
}

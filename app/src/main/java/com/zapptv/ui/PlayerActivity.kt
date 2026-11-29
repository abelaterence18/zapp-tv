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
        pv.controllerShowTimeoutMs = 4000
        pv.controllerAutoShow = false      // pausing must not pin the full menu on screen
        pv.resizeMode = when (Prefs.aspectMode) { 1 -> AspectRatioFrameLayout.RESIZE_MODE_FILL; 2 -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM; else -> AspectRatioFrameLayout.RESIZE_MODE_FIT }
        pv.setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { v ->
            findViewById<TextView>(R.id.title).visibility = v
        })
        pv.subtitleView?.let { SubStyle.apply(it) }
        PlayerHub.player().addListener(listener)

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
        findViewById<TextView>(R.id.title).text = if (cur.kind == Kind.EPISODE) "${cur.seriesName.ifEmpty { "" }}  S${cur.season} E${cur.episode}  ${cur.title}".trim() else cur.title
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
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying) pv.postDelayed({ if (PlayerHub.player().isPlaying) pv.hideController() }, 1200)
        }
        override fun onPlaybackStateChanged(state: Int) {
            if (state == Player.STATE_ENDED && !PlayerHub.isLive) onEnded()
        }
        override fun onTracksChanged(tracks: Tracks) {
            if (autoSubsTried || !Prefs.subsAuto || !Subtitles.configured()) return
            val cur = item ?: return
            if (tracks.groups.isEmpty()) return
            autoSubsTried = true
            val want = Prefs.subsLang.substringBefore('-').lowercase()
            val hasLang = tracks.groups.any { g ->
                g.type == C.TRACK_TYPE_TEXT && (0 until g.length).any { i -> g.getTrackFormat(i).language?.lowercase()?.startsWith(want) == true }
            }
            if (hasLang) return
            lifecycleScope.launch {
                val seriesTitle = if (cur.kind == Kind.EPISODE) cur.seriesName.ifEmpty { cur.title } else cur.title
                val sub = Subtitles.auto(applicationContext, seriesTitle, cur.tmdb, cur.season, cur.episode)
                if (sub != null && item == cur) { PlayerHub.addSubtitle(sub); toast("Subtitles added (${sub.language})") }
            }
        }
    }

    private fun onEnded() {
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

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            val k = event.keyCode
            if (nextJob?.isActive == true) {
                if (Keys.isOk(k)) { nextJob?.cancel(); findViewById<TextView>(R.id.nextBox).show(false); index++; lifecycleScope.launch { playCurrent(false) }; return true }
                if (k == KeyEvent.KEYCODE_BACK) { nextJob?.cancel(); findViewById<TextView>(R.id.nextBox).show(false); return true }
            }
            if (!pv.isControllerFullyVisible) {
                when {
                    k == KeyEvent.KEYCODE_DPAD_LEFT || k == KeyEvent.KEYCODE_MEDIA_REWIND -> { showSeek(-10_000); return true }
                    k == KeyEvent.KEYCODE_DPAD_RIGHT || k == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { showSeek(30_000); return true }
                    Keys.isOk(k) || k == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> { togglePause(); return true }
                    Keys.isUp(k) || Keys.isDown(k) -> { pv.showController(); return true }
                }
            }
            if (Keys.isMenu(k)) { menu(); return true }
            if (k == KeyEvent.KEYCODE_BACK && pv.isControllerFullyVisible) { pv.hideController(); return true }
        }
        return super.dispatchKeyEvent(event)
    }

    /** OK = pause / play with a small badge, the movie never stops by itself. */
    private fun togglePause() {
        val p = PlayerHub.player()
        p.playWhenReady = !p.playWhenReady
        val hint = findViewById<TextView>(R.id.seekHint)
        hint.text = if (p.playWhenReady) "▶" else "❚❚  Paused – OK to continue"
        hint.show(true)
        seekJob?.cancel()
        if (p.playWhenReady) seekJob = lifecycleScope.launch { delay(900); hint.show(false) }
    }

    private fun menu() {
        val opts = mutableListOf("Audio track", "Subtitles", "Search subtitles online", "Playback speed", "Aspect ratio")
        if (index + 1 < queue.size) opts.add("Next episode")
        Dialogs.choose(this, item?.title ?: "Options", opts) { w ->
            when (w) {
                0 -> TrackUi.audio(this)
                1 -> TrackUi.subtitles(this) { onlineSubs() }
                2 -> onlineSubs()
                3 -> {
                    val speeds = listOf(0.75f, 1f, 1.25f, 1.5f, 2f)
                    Dialogs.choose(this, "Speed", speeds.map { "${it}x" }) { s -> PlayerHub.player().playbackParameters = PlaybackParameters(speeds[s]) }
                }
                4 -> Dialogs.choose(this, "Aspect ratio", listOf("Fit", "Stretch", "Zoom"), Prefs.aspectMode) { a ->
                    Prefs.aspectMode = a
                    pv.resizeMode = when (a) { 1 -> AspectRatioFrameLayout.RESIZE_MODE_FILL; 2 -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM; else -> AspectRatioFrameLayout.RESIZE_MODE_FIT }
                }
                5 -> { lifecycleScope.launch { saveProgress(); index++; playCurrent(false) } }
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
                            try { PlayerHub.addSubtitle(Subtitles.download(applicationContext, res[ri])); toast("Subtitles loaded") }
                            catch (e: Exception) { toast(e.message ?: "Download failed") }
                        }
                    }
                } catch (e: Exception) { toast(e.message ?: "Search failed") }
            }
        }
    }

    override fun onStop() {
        super.onStop()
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
            }
        }
        saveJob?.cancel()
        PlayerHub.player().removeListener(listener)
        PlayerHub.stopIfOwner(this)
        pv.player = null
        finish()
    }
}

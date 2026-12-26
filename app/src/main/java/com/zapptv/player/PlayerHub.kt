package com.zapptv.player

import android.app.ActivityManager
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import com.zapptv.core.Net
import com.zapptv.core.Prefs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

data class PStatus(val state: Int = IDLE, val attempt: Int = 0, val message: String = "") {
    companion object { const val IDLE = 0; const val LOADING = 1; const val PLAYING = 2; const val RECONNECTING = 3; const val ERROR = 4; const val ENDED = 5 }
}

/**
 * One ExoPlayer for the whole app. Re-using the same instance (and the same keep-alive HTTP
 * connections) is what makes zapping fast: no decoder/surface teardown between channels.
 *
 * The watchdog keeps a dead or frozen stream retrying forever (1s,2s…5s back-off) until the
 * channel comes back, so the viewer never has to switch away and back.
 */
object PlayerHub {
    private var exo: ExoPlayer? = null
    private var trackSelector: DefaultTrackSelector? = null
    private lateinit var app: Context
    private val handler = Handler(Looper.getMainLooper())

    private val _status = MutableStateFlow(PStatus())
    val status: StateFlow<PStatus> = _status

    var current: MediaItem? = null
        private set
    var isLive = false
        private set
    var currentTitle = ""
        private set
    private var attempts = 0
    private var bufferingSince = 0L
    private var lastPos = 0L
    private var frozenSince = 0L
    private var lastPosSample = -1L
    private var watching = false

    fun init(ctx: Context) { app = ctx.applicationContext }

    /** The screen that currently uses the player. A screen that is closing only stops playback if it is still the owner,
     *  so going back from Live TV to the home preview never cuts the picture. */
    @Volatile private var owner: Any? = null
    fun claim(o: Any) { owner = o }
    /** Last picture of the Home preview, shown by Live TV until its own first frame arrives (no black flash). */
    var handoffFrame: android.graphics.Bitmap? = null
    /** Last picture of Live TV, shown on the Home card until the live picture is confirmed on screen (never black). */
    @Volatile var homeCover: android.graphics.Bitmap? = null
    @Volatile var homeCoverAt = 0L
    var onHomeCover: (() -> Unit)? = null
    /** called once the picture check sees the live picture on screen */
    var onPictureVisible: (() -> Unit)? = null

    fun stopIfOwner(o: Any) { if (owner === o) { owner = null; stop() } }

    fun player(): ExoPlayer = exo ?: build().also { exo = it }

    fun trackSelector(): DefaultTrackSelector? = trackSelector

    private fun isLowRam(): Boolean {
        val am = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        return am.isLowRamDevice || am.memoryClass <= 192
    }

    private fun build(): ExoPlayer {
        val sw = Prefs.softwareDecoder
        val selector = MediaCodecSelector { mime, secure, tunneling ->
            val list = MediaCodecSelector.DEFAULT.getDecoderInfos(mime, secure, tunneling)
            if (sw) list.sortedBy { if (it.hardwareAccelerated) 1 else 0 } else list
        }
        val renderers = (if (Prefs.safeVideoSwitch) SafeRenderersFactory(app) else DefaultRenderersFactory(app))
            .setEnableDecoderFallback(true)
            .setMediaCodecSelector(selector)
            // the box's own decoders first (hardware, passthrough to a soundbar); FFmpeg only for what the box cannot
            // decode – e.g. Dolby AC3 / E-AC3 or DTS sound on a box without a licence for it: no more silent channels
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)

        // Automatic: the buffer follows your real internet speed (measured on playlist / guide downloads):
        // a fast line starts channels quicker, a slower one gets a deeper cushion against stutter
        val mbps = com.zapptv.core.NetSpeed.bps / 1_000_000
        val (minB, maxB, playB, rebufB) = when (Prefs.bufferProfile) {
            0 -> listOf(6_000, 25_000, 500, 1_500)      // fastest zapping
            2 -> listOf(30_000, 90_000, 2_500, 5_000)   // most stable (weak connections)
            else -> when {
                mbps in 1..7 -> listOf(30_000, 90_000, 1_500, 4_000)                            // slow line: safety first
                mbps >= 25 -> if (Prefs.liteMode) listOf(25_000, 70_000, 600, 2_500) else listOf(15_000, 50_000, 450, 2_000)  // fast line
                Prefs.liteMode -> listOf(30_000, 80_000, 900, 3_000)                            // slower boxes: deeper cushion
                else -> listOf(20_000, 60_000, 600, 2_500)                                       // quick start, deep cushion afterwards
            }
        }
        val lc = AdaptiveLoad(minB, maxB, playB, rebufB, if (isLowRam()) 24 * 1024 * 1024 else 64 * 1024 * 1024)
            .also { load = it; it.rebufferMs = cushionMs }

        val ts = DefaultTrackSelector(app)
        val pb = ts.buildUponParameters()
            .setTunnelingEnabled(Prefs.tunneling)
            .setPreferredTextLanguage(Prefs.subsLang)
            .setSelectUndeterminedTextLanguage(true)
        if (Prefs.audioLang.isNotEmpty()) pb.setPreferredAudioLanguage(Prefs.audioLang)
        if (Prefs.limit1080) pb.setMaxVideoSize(1920, 1088)
        ts.setParameters(pb)
        trackSelector = ts

        // streams get their own short timeouts: a frozen connection is dropped and re-opened within seconds;
        // the servers they come from are noted, so a connection to them can be kept ready for the next zap
        val streamClient = Net.client.newBuilder()
            .addNetworkInterceptor { chain -> Net.noteStreamHost(chain.request().url); chain.proceed(chain.request()) }
            .connectTimeout(7, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(9, java.util.concurrent.TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
        val http = OkHttpDataSource.Factory(streamClient).setUserAgent(Prefs.userAgent)
            .setTransferListener(byteCounter)
        val extractors = DefaultExtractorsFactory()
            .setTsExtractorFlags(DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES)
            .setConstantBitrateSeekingEnabled(true)
        val msf = DefaultMediaSourceFactory(http, extractors)
            // network hiccups on HLS segments are retried quietly instead of interrupting the picture
            .setLoadErrorHandlingPolicy(androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy(6))

        val p = ExoPlayer.Builder(app, renderers)
            .setBandwidthMeter(bandwidth())
            .setLoadControl(lc)
            .setTrackSelector(ts)
            .setMediaSourceFactory(msf)
            .build()
        p.setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
        p.addListener(listener)
        return p
    }

    /**
     * One speed estimate for every player, starting from your measured internet speed: streams that come in several
     * qualities (HLS) start at the right one straight away instead of beginning blurry and sharpening after seconds.
     */
    private var meter: androidx.media3.exoplayer.upstream.DefaultBandwidthMeter? = null
    private fun bandwidth(): androidx.media3.exoplayer.upstream.DefaultBandwidthMeter = meter ?: run {
        val b = androidx.media3.exoplayer.upstream.DefaultBandwidthMeter.Builder(app)
        val known = com.zapptv.core.NetSpeed.bps
        if (known > 1_000_000) b.setInitialBitrateEstimate(known * 7 / 10)   // a little headroom
        b.build().also { meter = it }
    }

    /** Call after changing player settings. */
    fun rebuild() {
        val item = current; val live = isLive; val title = currentTitle
        val pos = exo?.currentPosition ?: 0L
        release()
        if (item != null) start(item, live, title, if (live) 0 else pos)
    }

    // ------------------------------------------------------------------ black-picture guard
    // Some boxes keep the sound but show no picture after the video surface changes (screen switch)
    // or after a zap. If no frame reaches the screen within a few seconds the stream is re-opened.
    private var frameSeen = false
    private var frameWaitSince = 0L
    private var blackFixes = 0

    /** Connects a screen's video view to the shared player and starts watching for a first frame. */
    private var attached: java.lang.ref.WeakReference<androidx.media3.ui.PlayerView>? = null

    /** Live TV opened from Home: the running stream is opened again on the full-screen picture.
     *  The last Home frame covers the moment, so it looks seamless – and no box can keep a frozen picture. */
    /** fresh: a brand-new decoder too (a heavy picture, or one the box was struggling with, is never carried over) */
    fun attachFresh(view: androidx.media3.ui.PlayerView, fresh: Boolean = false) {
        attach(view, reopenIfSafe = false)
        if (!isLive || current == null) return
        // only when this screen's video surface really exists. The first opening after Zapp starts is slower, and a stream
        // started before its surface was there kept the sound without a picture on some boxes
        var tries = 0
        val go = object : Runnable {
            override fun run() {
                if (attached?.get() !== view) return
                val ready = (view.videoSurfaceView as? android.view.SurfaceView)?.let { it.width > 0 && it.holder.surface?.isValid == true } ?: true
                if (!ready && tries++ < 40) { handler.postDelayed(this, 30); return }
                blackFixes = 0; reopen(fresh = fresh)
            }
        }
        handler.postDelayed(go, 60)
    }

    /** for the Error Report: "3840×2160 · 50 fps · HDR (HLG)" of the last picture, remembered after it stopped */
    @Volatile var pictureInfo = ""
        private set
    private fun notePicture() {
        val f = try { exo?.videoFormat } catch (_: Throwable) { null } ?: return
        fun name(t: Int?) = when (t) { 7 -> "HDR (HLG)"; 6 -> "HDR10"; 3 -> "normal colours"; else -> "colours not stated" }
        val fps = if (f.frameRate > 0) Math.round(f.frameRate) else measuredFps
        pictureInfo = "${f.width}×${f.height}" + (if (fps > 0) " · $fps fps" else "") + " · ${f.sampleMimeType.orEmpty().removePrefix("video/")} · " + name(f.colorInfo?.colorTransfer)
    }

    /** A picture this heavy (4K, or Full HD at 50/60 fps) is too much for most boxes to draw through a small
     *  TextureView card (Home) next to the app's own drawing: it stutters there and the decoder falls behind. */
    val heavyVideo: Boolean get() {
        val f = try { exo?.videoFormat } catch (_: Throwable) { null } ?: return false
        val fps = if (f.frameRate > 0) f.frameRate.toInt() else measuredFps
        return f.height > 1100 || f.width > 2000 || (f.height >= 1000 && fps > 32)
    }

    /** a 4K picture: its decoder is never handed from one screen to another while playing (HDR ones can stand still then) */
    val ultraHd: Boolean get() = (try { exo?.videoFormat } catch (_: Throwable) { null })?.let { it.height > 1100 || it.width > 2000 } ?: false

    // channels known to be heavy from the last time they played (only a number per address, the newest 60), so Home can
    // start them on the box's own video layer at once instead of moving them there while they play
    private fun heavyKey(url: String) = Integer.toHexString(url.hashCode())
    private var heavyNoted = ""
    private fun noteHeavy() {
        val url = current?.mediaId ?: return
        if (!isLive) return
        val f = try { exo?.videoFormat } catch (_: Throwable) { null } ?: return
        val heavy = heavyVideo
        if (!heavy && f.frameRate <= 0 && measuredFps < 10) return      // cannot tell yet
        val k = heavyKey(url)
        if (heavyNoted == "$k$heavy") return
        heavyNoted = "$k$heavy"
        val l = Prefs.sig(0, "heavyCh").split(",").filter { it.isNotEmpty() }
        val n = if (heavy) (l - k + k).takeLast(60) else l - k
        if (n != l) Prefs.setSig(0, "heavyCh", n.joinToString(","))
    }
    private val uhdName = Regex("(^|[^A-Z0-9])(4K|8K|UHD|2160P?|3840P?)([^A-Z0-9]|$)")
    /** a channel that is heavy for sure or very likely: seen before, or its name says 4K / UHD (also in small raised letters) */
    fun heavyExpected(url: String, name: String): Boolean =
        heavyKey(url) in Prefs.sig(0, "heavyCh").split(",") ||
            uhdName.containsMatchIn(java.text.Normalizer.normalize(name, java.text.Normalizer.Form.NFKC).uppercase(java.util.Locale.ROOT))

    // frames the box had to drop since the picture moved to its current screen
    private var dropMark = -1L
    private var rendMark = 0L
    private fun markDrops() {
        val c = try { exo?.videoDecoderCounters?.also { it.ensureUpdated() } } catch (_: Throwable) { null }
        dropMark = c?.droppedBufferCount?.toLong() ?: -1L
        rendMark = c?.renderedOutputBufferCount?.toLong() ?: 0L
    }
    /** the box has not been keeping up with this picture on the current screen (stutter): at least 1 frame in 6 dropped */
    fun struggling(): Boolean {
        val c = try { exo?.videoDecoderCounters?.also { it.ensureUpdated() } } catch (_: Throwable) { null } ?: return false
        if (dropMark < 0) { markDrops(); return false }
        val d = c.droppedBufferCount - dropMark
        val r = c.renderedOutputBufferCount - rendMark
        if (d < 0 || r < 0) { markDrops(); return false }   // counters started over (new decoder)
        return d >= 15 && d * 5 >= r
    }

    fun attach(view: androidx.media3.ui.PlayerView, reopenIfSafe: Boolean = true) {
        val p = player()
        val moved = view.player !== p
        if (moved) view.player = p
        val prev = attached?.get()
        attached = java.lang.ref.WeakReference(view)
        expectFrame(newStream = false)   // same stream: keep its known frame rate for the frozen-picture check
        armPixelCheck()
        markDrops()
        // boxes with fragile video drivers (Safe Video Switching): a live stream that moves to another screen
        // is opened again on that screen – otherwise the first picture can stay frozen while the sound plays
        if (reopenIfSafe && Prefs.safeVideoSwitch && isLive && current != null && (moved || prev !== view)) {
            handler.postDelayed({ if (attached?.get() === view) { blackFixes = 0; reopen() } }, 150)
        }
    }

    /**
     * A live channel coming back after an outage gets a brand-new player: new decoder and a fresh link to the
     * screen. Re-using the old one is what leaves some boxes with sound but a black picture once the channel returns.
     * (Live only – the movie player screen keeps its own listeners on the player.)
     */
    /** the player's picture really goes to this view */
    fun shownOn(view: androidx.media3.ui.PlayerView): Boolean = exo == null || (attached?.get() === view && view.player === exo)

    /** times the full screen had to take its picture back / got a new video surface since Zapp started (Error Report) */
    @Volatile var pictureTaken = 0
    @Volatile var surfaceRenewed = 0
        private set

    /** a brand-new video surface and decoder for this screen – what leaving Live TV and coming back does, without leaving */
    fun renewSurface(view: androidx.media3.ui.PlayerView) {
        val sv = view.videoSurfaceView as? android.view.SurfaceView ?: run { attachFresh(view, fresh = true); return }
        surfaceRenewed++
        sv.visibility = android.view.View.GONE
        handler.postDelayed({ sv.visibility = android.view.View.VISIBLE; if (attached?.get() === view && current != null) attachFresh(view, fresh = true) }, 80)
    }

    private fun freshLive() {
        val old = exo ?: return
        val vol = old.volume
        val v = attached?.get()
        if (v != null && v.player === old) v.player = null
        old.removeListener(listener); old.release()
        exo = null; trackSelector = null
        val p = player(); p.volume = vol
        if (v != null) v.player = p
    }

    /** pictures shown so far by the current decoder (goes up while a channel plays) */
    fun renderedFrames(): Long = try { exo?.videoDecoderCounters?.let { it.ensureUpdated(); it.renderedOutputBufferCount.toLong() } ?: -1L } catch (_: Throwable) { -1L }

    /** Live TV: a new channel's first picture is on screen (also after a reconnect / new decoder) */
    @Volatile var onFrame: (() -> Unit)? = null

    /** the stream showed a picture before: a return with sound only is not accepted */
    private var hadVideo = false
    private var noVideoSince = 0L

    /** Gives the video view a fresh connection to the decoder: some boxes keep the sound but show black after a reconnect. */
    private fun reconnectView() {
        val v = attached?.get() ?: return
        val p = exo ?: return
        if (v.player === p && v.isAttachedToWindow) { v.player = null; v.player = p }
    }

    // ------------------------------------------------------------------ bitrate
    // what the stream really sends: bytes received per second of picture received (most live streams announce nothing,
    // and the announced value is often wrong). Measured against the picture time, so the fast start burst does not count.
    private val bytesIn = java.util.concurrent.atomic.AtomicLong()
    private val byteCounter = object : androidx.media3.datasource.TransferListener {
        override fun onTransferInitializing(source: androidx.media3.datasource.DataSource, dataSpec: androidx.media3.datasource.DataSpec, isNetwork: Boolean) {}
        override fun onTransferStart(source: androidx.media3.datasource.DataSource, dataSpec: androidx.media3.datasource.DataSpec, isNetwork: Boolean) {}
        override fun onBytesTransferred(source: androidx.media3.datasource.DataSource, dataSpec: androidx.media3.datasource.DataSpec, isNetwork: Boolean, bytesTransferred: Int) {
            if (isNetwork) bytesIn.addAndGet(bytesTransferred.toLong())
        }
        override fun onTransferEnd(source: androidx.media3.datasource.DataSource, dataSpec: androidx.media3.datasource.DataSpec, isNetwork: Boolean) {}
    }
    /** the playing stream's bitrate in kbit/s, 0 while not measured yet */
    @Volatile var measuredKbps = 0
        private set
    private var brBytes = -1L
    private var brBuf = 0L
    private fun sampleBitrate(p: ExoPlayer) {
        val bytes = bytesIn.get()
        val buf = p.bufferedPosition
        if (brBytes < 0 || buf < brBuf || bytes < brBytes) { brBytes = bytes; brBuf = buf; return }
        val media = buf - brBuf
        if (media < 4000) return
        val kbps = ((bytes - brBytes) * 8 / media).toInt()     // bytes·8 / ms = kbit/s
        if (kbps in 30..200_000) measuredKbps = if (measuredKbps == 0) kbps else (measuredKbps * 6 + kbps * 4) / 10
        brBytes = bytes; brBuf = buf
    }

    // measured frame rate (most live streams do not announce it): decoded frames per second over a few seconds
    @Volatile var measuredFps = 0
        private set
    private var fpsFrames = -1L
    private var fpsSince = 0L
    private fun sampleFps(p: ExoPlayer, now: Long) {
        val c = p.videoDecoderCounters ?: run { fpsFrames = -1; return }
        c.ensureUpdated()
        val total = c.renderedOutputBufferCount.toLong() + c.skippedOutputBufferCount + c.droppedBufferCount
        if (fpsFrames < 0 || total < fpsFrames) { fpsFrames = total; fpsSince = now; return }
        val dt = now - fpsSince
        if (dt >= 3000) {
            val raw = (total - fpsFrames) * 1000.0 / dt
            val std = intArrayOf(24, 25, 30, 48, 50, 60, 100, 120)
            measuredFps = std.minByOrNull { kotlin.math.abs(it - raw) }?.takeIf { kotlin.math.abs(it - raw) < 3 } ?: Math.round(raw).toInt()
            fpsFrames = total; fpsSince = now
        }
    }

    private var lastRendered = -1L
    private var renderedAt = 0L

    private var renderedAtExpect = -1L

    private fun expectFrame(newStream: Boolean = true) {
        renderedAtExpect = try { exo?.videoDecoderCounters?.let { it.ensureUpdated(); it.renderedOutputBufferCount.toLong() } ?: -1L } catch (_: Throwable) { -1L }
        lastRendered = -1L; renderedAt = System.currentTimeMillis()
        if (newStream) { measuredFps = 0; measuredKbps = 0 }
        brBytes = -1L
        fpsFrames = -1; frameSeen = false; frameWaitSince = System.currentTimeMillis(); blackFixes = 0; ensureWatchdog() }

    private fun hasVideo(p: ExoPlayer) = try { p.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO) } catch (_: Exception) { false }

    private val listener = object : Player.Listener {
        override fun onRenderedFirstFrame() {
            frameSeen = true
            val t = tuneAt
            if (t > 0) { tuneAt = 0; ZapStats.add(android.os.SystemClock.elapsedRealtime() - t) }
            onFrame?.invoke()
        }

        override fun onPlaybackStateChanged(state: Int) {
            when (state) {
                Player.STATE_READY -> {
                    attempts = 0; bufferingSince = 0; wasReady = true
                    _status.value = PStatus(PStatus.PLAYING)
                }
                Player.STATE_BUFFERING -> {
                    if (wasReady && isLive) noteStop()
                    wasReady = false
                    if (bufferingSince == 0L) bufferingSince = System.currentTimeMillis()
                    if (attempts == 0) _status.value = PStatus(PStatus.LOADING)
                }
                Player.STATE_ENDED -> {
                    // a live stream should never "end": the server dropped us – reconnect
                    if (isLive) retry("Stream ended") else _status.value = PStatus(PStatus.ENDED)
                }
                Player.STATE_IDLE -> {}
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            val p = exo ?: return
            if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                p.seekToDefaultPosition(); p.prepare(); return
            }
            retry(describe(error))
        }
    }

    private fun describe(e: PlaybackException): String = when (e.errorCode) {
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> "No connection to server"
        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> "Server refused stream (offline or too many connections)"
        PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND -> "Stream not found"
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED, PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED -> "Stream data corrupted"
        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED, PlaybackException.ERROR_CODE_DECODING_FAILED -> "Decoder error (try software decoder in settings)"
        else -> e.errorCodeName
    }

    private var retryPending = false
    private var freshNext = false
    private val retryRunnable = Runnable {
        retryPending = false
        if (exo == null) return@Runnable
        val item = current ?: return@Runnable
        // a short hiccup re-uses the player; a real outage comes back on a new one (no black picture with sound)
        // a frozen picture means the decoder itself is stuck: it never gets a second chance, a new one takes over at once
        if (isLive && (attempts >= 2 || freshNext)) freshLive() else reconnectView()
        freshNext = false
        val p = exo ?: return@Runnable
        if (isLive) p.setMediaItem(item) else p.setMediaItem(item, lastPos)
        p.prepare()
        p.playWhenReady = true
        bufferingSince = System.currentTimeMillis()
        frameSeen = false; frameWaitSince = bufferingSince; blackFixes = 0; noVideoSince = 0
        // after a reconnect only a real first picture counts: frames sent to a dead screen must not fool the guard
        renderedAtExpect = -1
        armPixelCheck()
    }

    /** Re-opens the same stream without the "reconnecting" message (used by the black-picture guard). */
    private fun reopen(fresh: Boolean = false) {
        if (exo == null) return
        val item = current ?: return
        val keep = blackFixes
        if (fresh && isLive) freshLive() else reconnectView()
        val p = exo ?: return
        renderedAtExpect = -1
        noVideoSince = 0
        if (isLive) p.setMediaItem(item) else p.setMediaItem(item, p.currentPosition)
        p.prepare(); p.playWhenReady = true
        frameSeen = false; blackFixes = keep
    }

    /** Retry the current stream immediately (OK on the offline screen). */
    /** Live TV: a channel that never got a running picture is opened again on a brand-new player */
    fun reconnectFresh() {
        if (current == null) return
        freshNext = true
        attempts++
        handler.removeCallbacks(retryRunnable)
        _status.value = PStatus(PStatus.RECONNECTING, attempts, "No picture")
        retryPending = true
        handler.post(retryRunnable)
    }

    fun retryNow() {
        if (current == null) return
        handler.removeCallbacks(retryRunnable)
        _status.value = PStatus(PStatus.RECONNECTING, attempts, "Retrying now")
        handler.post(retryRunnable)
    }

    private fun retry(reason: String) {
        if (current == null) return
        if (!Prefs.autoReconnect || (!isLive && attempts >= 8)) {
            _status.value = PStatus(PStatus.ERROR, attempts, reason); return
        }
        attempts++
        _status.value = PStatus(PStatus.RECONNECTING, attempts, reason)
        handler.removeCallbacks(retryRunnable)
        retryPending = true
        val delay = if (attempts == 1) 300L else minOf(1000L * (attempts - 1), 5000L)
        handler.postDelayed(retryRunnable, delay)
    }

    // ---- real picture check: for a few seconds after the picture moves to another screen (e.g. Live TV -> Home)
    // or after a reconnect, a few pixels of the actual picture are looked at. Some video chips keep decoding (and
    // playing the sound) while the new screen stays black – counting frames cannot see that, the pixels can.
    private var pixelCheckUntil = 0L
    private var blackSamples = 0
    private var pixelBusy = false
    /** looks at the picture every 0.4 s for 9 s: a black picture with sound is caught in about 1.2 s and re-opened */
    private fun armPixelCheck() {
        pixelCheckUntil = System.currentTimeMillis() + 9000; blackSamples = 0; pixelBusy = false
        handler.removeCallbacks(pixelTick); handler.postDelayed(pixelTick, 400)
    }
    private val pixelTick = object : Runnable {
        override fun run() {
            val now = System.currentTimeMillis()
            if (now > pixelCheckUntil) return
            val p = exo
            if (p != null && p.playbackState == Player.STATE_READY) checkPixels(p, now)
            handler.postDelayed(this, 400)
        }
    }

    private fun isBlack(b: android.graphics.Bitmap): Boolean {
        for (y in 0 until b.height) for (x in 0 until b.width) {
            val c = b.getPixel(x, y)
            if (((c shr 16) and 0xFF) > 24 || ((c shr 8) and 0xFF) > 24 || (c and 0xFF) > 24) return false
        }
        return true
    }

    // can the full-screen picture be read back on this box? "" = not known yet, "1" = yes, "x" = no. 4K is often drawn
    // differently from HD, so each has its own answer
    private fun copyKey() = if ((try { exo?.videoFormat?.height } catch (_: Throwable) { null } ?: 0) > 1100) "copyUhd" else "copyHd"
    private fun copyState() = Prefs.sig(0, copyKey())
    fun copyWorks() { if (copyState().isEmpty()) Prefs.setSig(0, copyKey(), "1") }
    private var surfaceFixes = 0

    /** answers true = black, false = picture visible, null = cannot tell (then nothing is done) */
    private fun samplePicture(v: androidx.media3.ui.PlayerView, done: (Boolean?) -> Unit) {
        try {
            when (val sv = v.videoSurfaceView) {
                is android.view.TextureView -> {
                    if (!sv.isAvailable || sv.width == 0) { done(null); return }
                    val b = sv.getBitmap(32, 18) ?: run { done(null); return }
                    val black = isBlack(b); b.recycle(); done(black)
                }
                // full screen: some boxes draw the video in a layer that cannot be read back (always black). So a black copy
                // only counts on a box where a real picture has been read back before – never guessed
                is android.view.SurfaceView -> {
                    if (android.os.Build.VERSION.SDK_INT < 24 || !sv.holder.surface.isValid || sv.width == 0 || copyState() == "x") { done(null); return }
                    val b = android.graphics.Bitmap.createBitmap(32, 18, android.graphics.Bitmap.Config.ARGB_8888)
                    android.view.PixelCopy.request(sv, b, { r ->
                        val black = if (r == android.view.PixelCopy.SUCCESS) isBlack(b) else null
                        b.recycle()
                        if (black == false) copyWorks()
                        done(if (black == true && copyState() != "1") null else black)
                    }, handler)
                }
                else -> done(null)
            }
        } catch (_: Throwable) { done(null) }
    }

    private fun checkPixels(p: ExoPlayer, now: Long) {
        if (now > pixelCheckUntil || pixelBusy || retryPending || !p.isPlaying || !hasVideo(p) || Prefs.tunneling) return
        val v = attached?.get() ?: return
        if (!v.isAttachedToWindow || !v.isShown) return
        pixelBusy = true
        samplePicture(v) { black ->
            pixelBusy = false
            when (black) {
                // (full screen: a little longer, a film may simply be dark for a moment)
                true -> if (++blackSamples >= (if (v.videoSurfaceView is android.view.SurfaceView) 7 else blackLimit)) {
                    blackSamples = 0
                    if (v.videoSurfaceView is android.view.SurfaceView) {
                        // sound with a black full-screen picture: opened again on a new decoder, twice at most. Still black
                        // then: the copy cannot be trusted for this kind of picture and is never used for it again
                        if (++surfaceFixes > 2) { surfaceFixes = 0; Prefs.setSig(0, copyKey(), "x"); pixelCheckUntil = 0L; return@samplePicture }
                        // the second time the video surface itself is made anew too
                        if (surfaceFixes >= 2) renewSurface(v) else reopen(fresh = true)
                    } else if (blackFixes < 3) {
                        // 3 seconds of sound with a black picture: open the stream again on this screen (then on a new player)
                        blackFixes++
                        reopen(fresh = blackFixes >= 2)
                    } else if (!retryPending) { freshNext = true; retry("No picture") }   // never left on a black screen
                    armPixelCheck()
                }
                false -> { blackSamples = 0; surfaceFixes = 0; pixelCheckUntil = 0L; onPictureVisible?.invoke() }   // picture is there: done
                null -> {}
            }
        }
    }

    private var lastBuffered = 0L
    private val watchdog = object : Runnable {
        override fun run() {
            val p = exo
            if (p != null && current != null && p.playWhenReady) {
                val now = System.currentTimeMillis()
                when (p.playbackState) {
                    Player.STATE_BUFFERING -> {
                        // data still arriving (just slowly, or filling the deeper cushion): not a stall
                        val bp = p.bufferedPosition
                        if (bp < lastBuffered) lastBuffered = bp   // a reopened stream starts counting again
                        if (bp > lastBuffered + 200) { lastBuffered = bp; if (bufferingSince > 0) bufferingSince = maxOf(bufferingSince, now - Prefs.stallTimeoutSec * 500L) }
                        if (bufferingSince > 0 && now - bufferingSince > Prefs.stallTimeoutSec * 1000L && !retryPending) {
                            bufferingSince = now
                            retry("Stream stalled")
                        }
                    }
                    Player.STATE_READY -> {
                        if (p.isPlaying) { sampleFps(p, now); sampleBitrate(p); notePicture(); noteHeavy() }
                        // frozen picture with sound still going: no new video frame for 3.5 s -> a new decoder takes over
                        if (p.isPlaying && hasVideo(p)) {
                            val c = p.videoDecoderCounters
                            if (c != null) {
                                c.ensureUpdated()
                                val r = c.renderedOutputBufferCount.toLong()
                                if (r != lastRendered) { lastRendered = r; renderedAt = now }
                                // also before the frame rate is known (right after a zap / coming back from Home): a little longer then
                                else if (renderedAt > 0 && now - renderedAt > (if (measuredFps >= 10 || ultraHd) 3500 else 10_000) && !retryPending) { renderedAt = now; freshNext = true; retry("Picture froze") }
                            }
                        } else renderedAt = now
                        // frames still reaching the screen (e.g. after moving to another screen's video view) = picture is fine
                        if (!frameSeen) p.videoDecoderCounters?.let { c ->
                            c.ensureUpdated()
                            if (renderedAtExpect >= 0 && c.renderedOutputBufferCount > renderedAtExpect + 5) frameSeen = true
                        }
                        val video = hasVideo(p)
                        if (video) { hadVideo = true; noVideoSince = 0 }
                        if (!frameSeen && frameWaitSince > 0 && now - frameWaitSince > 3500 && p.isPlaying && video && blackFixes >= 3 && !retryPending) {
                            frameWaitSince = now; freshNext = true; retry("No picture")   // the quick fixes did not help: reconnect, and keep trying
                        } else if (!frameSeen && frameWaitSince > 0 && now - frameWaitSince > 3500 && p.isPlaying && video && blackFixes < 3) {
                            // no picture yet: first re-open the stream, then start over on a brand-new player
                            blackFixes++; frameWaitSince = now
                            reopen(fresh = blackFixes >= 2)
                        }
                        // a live channel that had a picture came back with sound only: open it again until the picture is back
                        if (isLive && hadVideo && !video && p.isPlaying && !retryPending) {
                            if (noVideoSince == 0L) noVideoSince = now
                            else if (now - noVideoSince > 4000 && blackFixes < 4) { blackFixes++; noVideoSince = 0; frameWaitSince = now; reopen(fresh = true) }
                            else if (now - noVideoSince > 4000 && !retryPending) { noVideoSince = 0; freshNext = true; retry("No picture") }
                        }
                        val pos = p.currentPosition
                        if (!isLive) lastPos = pos
                        // frozen picture detection: position not advancing while "playing"
                        if (pos == lastPosSample && p.isPlaying.not() && p.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE) {
                            if (frozenSince == 0L) frozenSince = now
                            else if (now - frozenSince > Prefs.stallTimeoutSec * 1000L) { frozenSince = 0; retry("Stream froze") }
                        } else frozenSince = 0
                        lastPosSample = pos
                    }
                }
            }
            handler.postDelayed(this, 1000)
        }
    }

    /**
     * Frozen picture with the sound still going, caught in about a second and fixed without a "Reconnecting":
     *  1.2 s without a new frame → the picture is re-attached to the screen (fixes a stuck video surface)
     *  2.4 s → the stream is opened again on a brand-new decoder (fixes a decoder that stalled or fell behind)
     * Only for real video (frame rate known, 10+ fps): still-picture radio channels are never touched.
     */
    private var fgRendered = -1L
    private var fgAt = 0L
    private var fgStage = 0
    private val freezeGuard = object : Runnable {
        override fun run() {
            val p = exo
            val now = System.currentTimeMillis()
            if (p != null && current != null && p.playWhenReady && p.playbackState == Player.STATE_READY && p.isPlaying &&
                hasVideo(p) && measuredFps >= 10 && !retryPending) {
                val r = try { p.videoDecoderCounters?.let { it.ensureUpdated(); it.renderedOutputBufferCount.toLong() } ?: -1L } catch (_: Throwable) { -1L }
                if (r != fgRendered || r < 0) { fgRendered = r; fgAt = now; fgStage = 0 }
                else if (fgStage == 0 && now - fgAt > 1200) { fgStage = 1; reconnectView() }
                else if (fgStage == 1 && now - fgAt > 2400) {
                    fgStage = 2; blackFixes = 0
                    renderedAt = now           // the slower check waits for this fix first
                    reopen(fresh = isLive)
                }
            } else { fgRendered = -1L; fgStage = 0 }
            handler.postDelayed(this, 300)
        }
    }

    /**
     * A channel that keeps stopping to buffer gets a deeper cushion before it plays on: after 2 stops within 90 s it
     * waits for 5 s of stream, after more for 8 s – so it then plays smoothly instead of stopping every few seconds.
     * Back to normal on the next channel. It also starts as soon as the buffer cannot grow any further.
     */
    // the player's own buffer logic, with one change: the cushion after a stop can be raised (everything else inherited)
    private class AdaptiveLoad(minB: Int, maxB: Int, playB: Int, rebufB: Int, bytes: Int) : DefaultLoadControl(
        androidx.media3.exoplayer.upstream.DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE),
        minB, maxB, playB, rebufB, bytes, true, DEFAULT_BACK_BUFFER_DURATION_MS, DEFAULT_RETAIN_BACK_BUFFER_FROM_KEYFRAME
    ) {
        @Volatile var rebufferMs = 0
        override fun shouldStartPlayback(parameters: androidx.media3.exoplayer.LoadControl.Parameters): Boolean {
            val r = rebufferMs
            if (parameters.rebuffering && r > 0)
                return parameters.bufferedDurationUs >= r * 1000L || !shouldContinueLoading(parameters)
            return super.shouldStartPlayback(parameters)
        }
    }
    private var load: AdaptiveLoad? = null
    private var cushionMs = 0
    private val stops = ArrayDeque<Long>()
    private var wasReady = false
    private fun noteStop() {
        val now = System.currentTimeMillis()
        stops.addLast(now)
        while (stops.isNotEmpty() && now - stops.first() > 90_000) stops.removeFirst()
        val want = when { stops.size >= 4 -> 8000; stops.size >= 2 -> 5000; else -> cushionMs }
        if (want > cushionMs) { cushionMs = want; load?.rebufferMs = want }
    }
    private fun resetCushion() { stops.clear(); cushionMs = 0; load?.rebufferMs = 0; wasReady = false }

    private fun ensureWatchdog() {
        if (!watching) { watching = true; handler.postDelayed(watchdog, 1000); handler.postDelayed(freezeGuard, 300) }
    }

    fun mimeFor(url: String): String? {
        val path = url.substringBefore('?').lowercase()
        return when {
            path.endsWith(".m3u8") || path.contains("/hls/") -> MimeTypes.APPLICATION_M3U8
            path.endsWith(".mpd") -> MimeTypes.APPLICATION_MPD
            path.endsWith(".ts") -> MimeTypes.VIDEO_MP2T
            else -> null
        }
    }

    @Volatile private var tuneAt = 0L

    /** logo of the live channel playing (shown on the Home card while the picture comes back) */
    @Volatile var currentLogo = ""
    /** black looks in a row before the stream is re-opened (2 while the Home card is covered: quicker, and hidden) */
    @Volatile var blackLimit = 3

    fun playLive(url: String, title: String, logo: String = currentLogo) {
        currentLogo = logo
        // already playing this stream (e.g. home preview -> full screen): keep it, no re-buffering
        val p = exo
        if (p != null && isLive && current?.mediaId == url && p.playbackState != Player.STATE_IDLE && p.playbackState != Player.STATE_ENDED) {
            currentTitle = title; return
        }
        val item = MediaItem.Builder().setUri(Uri.parse(url)).setMimeType(mimeFor(url)).setMediaId(url).build()
        if (current?.mediaId != url) resetCushion()
        tuneAt = android.os.SystemClock.elapsedRealtime()      // channel start time: until its first picture
        start(item, true, title, 0)
    }

    fun playVod(url: String, title: String, startMs: Long, subs: List<MediaItem.SubtitleConfiguration> = emptyList()) {
        val item = MediaItem.Builder().setUri(Uri.parse(url)).setMimeType(mimeFor(url)).setMediaId(url)
            .setSubtitleConfigurations(subs).build()
        start(item, false, title, startMs)
    }

    /** Adds an external subtitle file to the playing VOD without losing position. */
    /** Downloaded subtitles, drawn by the player screen in step with the video – the stream is never re-opened for them. */
    data class ExtSubs(val cues: List<com.zapptv.player.Srt.Cue>, val label: String)
    @Volatile var external: ExtSubs? = null
    /** subtitle timing correction: + shows subtitles later, − earlier */
    @Volatile var subOffsetMs = 0L

    fun addSubtitle(cues: List<com.zapptv.player.Srt.Cue>, label: String) {
        external = ExtSubs(cues, label); subOffsetMs = 0
        // the stream's own subtitle track (if any) is switched off while these are shown
        trackSelector?.let { ts -> ts.setParameters(ts.buildUponParameters().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)) }
    }

    /** Turns the stream's own subtitle track in a language on (embedded subtitles). */
    fun preferEmbeddedSubs(lang: String) {
        external = null
        trackSelector?.let { ts -> ts.setParameters(ts.buildUponParameters().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false).setPreferredTextLanguage(lang)) }
    }

    /** Live TV subtitles are off unless you switch them on (then they stay on while you zap, until Zapp restarts). */
    @Volatile var liveSubsOn = false
    val playingLive: Boolean get() = isLive

    private fun start(item: MediaItem, live: Boolean, title: String, startMs: Long) {
        handler.removeCallbacks(retryRunnable)
        trackSelector?.let { ts ->
            ts.setParameters(ts.buildUponParameters().clearOverridesOfType(C.TRACK_TYPE_TEXT).setTrackTypeDisabled(C.TRACK_TYPE_TEXT, live && !liveSubsOn))
        }
        attempts = 0; frozenSince = 0; lastPosSample = -1; lastPos = startMs; hadVideo = false; noVideoSince = 0
        bufferingSince = System.currentTimeMillis()
        current = item; isLive = live; currentTitle = title
        expectFrame()
        val p = player()
        if (live || startMs <= 0) p.setMediaItem(item) else p.setMediaItem(item, startMs)
        p.prepare()
        p.playWhenReady = true
        _status.value = PStatus(PStatus.LOADING)
        ensureWatchdog()
    }

    fun stop() {
        handler.removeCallbacks(retryRunnable)
        current = null
        exo?.stop()
        exo?.clearMediaItems()
        _status.value = PStatus()
    }

    fun release() {
        handler.removeCallbacks(retryRunnable)
        exo?.removeListener(listener)
        exo?.release()
        exo = null
        trackSelector = null
        current = null
        _status.value = PStatus()
    }
}

package com.zapptv.ui

import android.os.Bundle
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingDataAdapter
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.zapptv.R
import com.zapptv.core.Norm
import com.zapptv.core.Prefs
import com.zapptv.data.Category
import com.zapptv.data.Favorite
import com.zapptv.data.History
import com.zapptv.data.Kind
import com.zapptv.data.LiveChannel
import com.zapptv.data.Playlist
import com.zapptv.data.Repo
import com.zapptv.epg.EpgRepo
import com.zapptv.player.PStatus
import com.zapptv.player.PlayerHub
import com.zapptv.player.CatchUp
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

private val CH_DIFF = object : DiffUtil.ItemCallback<LiveChannel>() {
    override fun areItemsTheSame(a: LiveChannel, b: LiveChannel) = a.streamId == b.streamId
    override fun areContentsTheSame(a: LiveChannel, b: LiveChannel) = a == b
}

/**
 * Live TV in the classic 3-pane layout (categories | channels | preview + guide).
 * The video surface is never recreated: going full screen just resizes the same view,
 * so switching between browse and full screen is instant and never re-buffers.
 */
class LiveActivity : BaseActivity() {
    override val uiState: String get() = if (mode == FULL) com.zapptv.sync.UiState.FULL else com.zapptv.sync.UiState.MENU
    companion object {
        const val CAT_ALL = "__all"; const val CAT_FAV = "__fav"; const val CAT_RECENT = "__recent"
        private const val BROWSE = 0; private const val FULL = 1; private const val OVERLAY = 2; private const val GUIDE = 3
    }

    private lateinit var pl: Playlist
    private lateinit var playerView: PlayerView
    private lateinit var root: FrameLayout
    private lateinit var panels: View
    private lateinit var rightCol: View
    private lateinit var previewHole: View
    private lateinit var catsView: RecyclerView
    private lateinit var chView: RecyclerView
    private lateinit var infoBar: View
    private lateinit var numEntry: TextView
    private lateinit var statusBox: View
    private lateinit var statusText: TextView

    private var mode = BROWSE
    private val catAdapter = CatAdapter()
    private val chAdapter = ChannelAdapter()
    private var cats: List<Category> = emptyList()
    private var browseCat = CAT_ALL
    private var playCat = CAT_ALL
    private var playing: LiveChannel? = null
    private var zapTarget: LiveChannel? = null
    private var favIds = HashSet<String>()
    private var adultUnlocked = false
    private var pagingJob: Job? = null
    private var catSelectJob: Job? = null
    private var epgJob: Job? = null
    private var zapJob: Job? = null
    private var numberBuf = ""
    private var pendingFocusId: String? = null
    /** focus that arrives on a folder by itself (screen change, programmatic) must not switch folders */
    private var suppressCatFocusUntil = 0L
    /** folder whose channels the list is showing right now (null while a new folder is loading) */
    private var listCat: String? = null
    private var submittedCat: String? = null
    private var catsFocused = false
    private var searching = false
    private val searchAdapter = SearchAdapter()
    private var searchJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_live)
        root = findViewById(R.id.root)
        playerView = findViewById(R.id.player)
        panels = findViewById(R.id.panels)
        rightCol = findViewById(R.id.rightCol)
        previewHole = findViewById(R.id.previewHole)
        catsView = findViewById(R.id.cats)
        chView = findViewById(R.id.channels)
        infoBar = findViewById(R.id.infoBar)
        numEntry = findViewById(R.id.numEntry)
        statusBox = findViewById(R.id.statusBox)
        statusText = findViewById(R.id.statusText)

        catsView.layoutManager = CenterLayoutManager(this, steady = true)
        catsView.adapter = catAdapter
        // the "selected folder" marker is hidden while you move through the folders (the focus shows where you are)
        window.decorView.viewTreeObserver.addOnGlobalFocusChangeListener { _, now ->
            val inCats = now != null && isInside(now, catsView)
            if (inCats != catsFocused) {
                catsFocused = inCats
                // repainted just after the focus change: a focus change can happen while the list is laying itself out,
                // and a list must not be told to repaint at that moment (that closed the app)
                catsView.post { cats.indexOfFirst { it.catId == browseCat }.let { if (it >= 0 && !catsView.isComputingLayout) catAdapter.notifyItemChanged(it, "act") } }
            }
        }
        findViewById<View>(R.id.liveSearchBtn).setOnClickListener { openSearch() }
        setupInfoPanel()
        PlayerHub.handoffFrame?.let { bmp ->
            PlayerHub.handoffFrame = null
            overridePendingTransition(0, 0)
            val iv = findViewById<ImageView>(R.id.handoff)
            // same framing as the full-screen video (fit / stretch / zoom), so nothing jumps when it switches
            iv.scaleType = when (Prefs.aspectMode) { 1 -> ImageView.ScaleType.FIT_XY; 2 -> ImageView.ScaleType.CENTER_CROP; else -> ImageView.ScaleType.FIT_CENTER }
            iv.setBackgroundColor(0xFF000000.toInt())
            iv.setImageBitmap(bmp); iv.show(true)
            val hide = Runnable { if (iv.visibility == View.VISIBLE) { iv.show(false); iv.setImageDrawable(null) } }
            val l = object : androidx.media3.common.Player.Listener {
                override fun onRenderedFirstFrame() { PlayerHub.player().removeListener(this); iv.postDelayed(hide, 50) }
            }
            PlayerHub.player().addListener(l)
            iv.postDelayed({ PlayerHub.player().removeListener(l); hide.run() }, 4000)
        }
        // sound without a picture: once a second, only a comparison (nothing is drawn or read back)
        lifecycleScope.launch {
            repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.RESUMED) { while (true) { delay(1000); keepPicture() } }
        }
        // AI-SR sign (bottom right) while the box upscales a smaller picture
        lifecycleScope.launch {
            repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
                val badge = findViewById<View>(R.id.aiSrBadge)
                while (true) {
                    val vf = PlayerHub.player().videoFormat
                    val fps = vf?.frameRate?.takeIf { it > 0 }?.let { Math.round(it) } ?: PlayerHub.measuredFps
                    if (fps > 0) com.zapptv.player.FrameRate.apply(this@LiveActivity, fps)
                    val h = vf?.height ?: 0
                    badge.show((mode == FULL || mode == OVERLAY) && infoBar.visibility != View.VISIBLE && PlayerHub.current != null &&
                        com.zapptv.core.AiSr.enhancing(this@LiveActivity, h))
                    delay(1500)
                }
            }
        }
        val q = findViewById<android.widget.EditText>(R.id.liveQuery)
        q.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(e: android.text.Editable?) { runSearch(e?.toString().orEmpty()) }
        })
        // leaving the search box (DOWN to the results) always closes the keyboard
        q.setOnFocusChangeListener { _, has ->
            if (!has) (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).hideSoftInputFromWindow(q.windowToken, 0)
        }
        q.setOnEditorActionListener { _, _, _ ->
            (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).hideSoftInputFromWindow(q.windowToken, 0)
            q.clearFocus()
            chView.post { chView.getChildAt(0)?.requestFocus() }; true
        }
        catsView.setItemViewCacheSize(20); catsView.setHasFixedSize(true)
        chView.layoutManager = CenterLayoutManager(this)
        // a row whose channel finishes loading is repainted in place (no swap that would drop the selection)
        (chView.itemAnimator as? androidx.recyclerview.widget.SimpleItemAnimator)?.supportsChangeAnimations = false
        // the list changes height when the menu's header appears / the mode changes: the selected channel (and the
        // folder) are put back in the middle at once, so they never end up low on the screen
        chView.addOnLayoutChangeListener { _, _, t, _, b, _, ot, _, ob -> if (b - t != ob - ot && ob - ot > 0) chView.post { recenterFocused(chView) } }
        catsView.addOnLayoutChangeListener { _, _, t, _, b, _, ot, _, ob ->
            if (b - t != ob - ot && ob - ot > 0) catsView.post { if (catsView.hasFocus()) recenterFocused(catsView) else showFolderInList(browseCat) }
        }
        chView.adapter = chAdapter
        // the list's channels belong to this folder once its first page has arrived
        chAdapter.addOnPagesUpdatedListener {
            val arrived = listCat != submittedCat
            listCat = submittedCat
            if (arrived) onFolderArrived()
            // once per folder (not on every page while scrolling)
            if (prefetchedCat != submittedCat) { prefetchedCat = submittedCat; prefetchLogos() }
        }
        chView.setHasFixedSize(true)
        chView.setItemViewCacheSize(24)
        chView.itemAnimator = null
        catsView.itemAnimator = null

        playerView.player = PlayerHub.player()
        playerView.subtitleView?.let { SubStyle.apply(it) }
        applyAspect()
        previewHole.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> if (mode == BROWSE) placePlayer() }
        setupGuide()
        // 16:9 preview, sized whenever the right column gets its width (also when the screen opened full screen first)
        rightCol.addOnLayoutChangeListener { _, l, _, r, _, _, _, _, _ ->
            val want = ((r - l) * 9) / 16
            if (want > 0 && previewHole.layoutParams.height != want) {
                previewHole.post { previewHole.layoutParams = previewHole.layoutParams.apply { height = want } }
            }
        }

        // opened straight into a channel (Home live card, search): start full screen at once, no menu flash
        if (intent.getStringExtra("streamId") != null && intent.getBooleanExtra("full", true)) setMode(FULL)
        lifecycleScope.launch {
            pl = Repo.active() ?: run { finish(); return@launch }
            favIds = Repo.db.live().favList(pl.id).map { it.streamId }.toHashSet()
            loadCategories()
            watchUpdates()
            val startCat = intent.getStringExtra("cat") ?: CAT_ALL
            val directId = intent.getStringExtra("streamId")
            val direct = directId?.let { Repo.db.live().get(pl.id, it) }
            if (direct != null) {
                // a channel opened from Home or Search: the menu shows the folder it is in (small, opens at once),
                // not the whole channel list; a folder that is locked or missing falls back to All Channels
                val given = intent.getStringExtra("playCat")
                val own = direct.categoryId.takeIf { c -> cats.any { it.catId == c && !isLocked(it) } }
                val ctxCat = given?.takeIf { g -> g == CAT_ALL || cats.any { it.catId == g } } ?: own ?: CAT_ALL
                play(direct, ctxCat)
                selectCategory(ctxCat, focusList = false)
                if (intent.getBooleanExtra("full", true)) setMode(FULL)
            } else selectCategory(startCat, focusList = false)
            if (directId != null) {
                // the channel is gone from the list: nothing to play
            } else if (Prefs.resumeLastChannel && Prefs.lastChannel.isNotEmpty()) {
                Repo.db.live().get(pl.id, Prefs.lastChannel)?.let { ch ->
                    val c = Prefs.lastCat.takeIf { lc -> cats.any { it.catId == lc } } ?: CAT_ALL
                    if (c != browseCat) selectCategory(c, focusList = false)
                    play(ch, c)
                    focusPlaying()
                }
            }
            setMode(mode)
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                PlayerHub.status.collect { s -> renderStatus(s) }
            }
        }
    }

    override fun onStart() {
        // the first real picture of the channel removes its card at once
        PlayerHub.onFrame = {
            val zap = zapArmedAt
            // the picture reaches the screen a moment after it is reported: only then the curtain goes
            root.postDelayed({ if (zap == zapArmedAt) { zapSeen = true; zapLastMove = System.currentTimeMillis(); curtain.clear() } }, 40)
        }
        super.onStart()
        warmConnections()
        PlayerHub.claim(this)
        PlayerHub.player().volume = 1f
        // first start from Home: fresh start on this screen (some boxes freeze the picture when it is handed over)
        // coming from Home with a heavy picture (4K / 50-60 fps) or one the box was struggling with there: it starts again on
        // a brand-new decoder here (a decoder that fell behind on Home would otherwise freeze and need a reconnect)
        val heavy = PlayerHub.current != null && (PlayerHub.heavyVideo || PlayerHub.struggling())
        if (!startedOnce && (Prefs.safeVideoSwitch || heavy) && intent.getStringExtra("streamId") != null && PlayerHub.current != null) PlayerHub.attachFresh(playerView, fresh = heavy)
        else PlayerHub.attach(playerView)
        startedOnce = true
        if (PlayerHub.current == null) playing?.let { stopTimeshiftUi(); PlayerHub.playLive(Repo.liveUrl(pl, it), it.name, it.logo) }
    }

    private fun mostlyBlack(b: android.graphics.Bitmap): Boolean {
        var bright = 0
        for (y in 0 until 9) for (x in 0 until 16) {
            val c = b.getPixel(x * b.width / 16 + b.width / 32, y * b.height / 9 + b.height / 18)
            if (((c shr 16) and 0xFF) > 28 || ((c shr 8) and 0xFF) > 28 || (c and 0xFF) > 28) bright++
        }
        return bright < 6
    }

    override fun onPause() {
        super.onPause()
        // leaving Live TV: keep its last picture for the Home card (shown there until the live picture is on screen)
        if (isFinishing && android.os.Build.VERSION.SDK_INT >= 24 && PlayerHub.current != null) try {
            val sv = playerView.videoSurfaceView as? android.view.SurfaceView
            if (sv != null && sv.holder.surface.isValid && sv.width > 0) {
                val bmp = android.graphics.Bitmap.createBitmap(480, 270, android.graphics.Bitmap.Config.ARGB_8888)
                android.view.PixelCopy.request(sv, bmp, { r ->
                    // some boxes draw full-screen video in a layer a screenshot cannot see (the copy comes out black):
                    // such a copy is never used
                    if (r == android.view.PixelCopy.SUCCESS && !mostlyBlack(bmp)) { PlayerHub.copyWorks(); PlayerHub.homeCover = bmp; PlayerHub.homeCoverAt = System.currentTimeMillis(); PlayerHub.onHomeCover?.invoke() }
                }, android.os.Handler(android.os.Looper.getMainLooper()))
            }
        } catch (_: Throwable) {}
    }

    override fun onStop() {
        PlayerHub.onFrame = null
        com.zapptv.player.FrameRate.reset(this)
        super.onStop()
        PlayerHub.stopIfOwner(this)
        playerView.player = null
    }

    // ------------------------------------------------------------------ Android picture-in-picture
    private fun pipSupported() = android.os.Build.VERSION.SDK_INT >= 26 &&
        packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_PICTURE_IN_PICTURE)

    fun enterPip(): Boolean {
        if (!pipSupported() || playing == null) return false
        return try {
            enterPictureInPictureMode(android.app.PictureInPictureParams.Builder().setAspectRatio(android.util.Rational(16, 9)).build())
        } catch (_: Exception) { false }
    }

    // (no automatic small window on HOME: it stayed on top of the box's home screen and of Zapp itself)

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: android.content.res.Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (isInPictureInPictureMode) {
            panels.show(false); infoBar.show(false); statusBox.show(false); numEntry.show(false)
            fullPlayer()
        } else setMode(mode)
    }

    // ------------------------------------------------------------------ modes & layout
    private fun setMode(m: Int) {
        if (m != FULL) warmConnections()   // you are about to change channel: the connection is ready
        com.zapptv.sync.UiState.set(this, if (m == FULL) com.zapptv.sync.UiState.FULL else com.zapptv.sync.UiState.MENU)
        val numbersChange = (mode == BROWSE) != (m == BROWSE)
        mode = m
        if (numbersChange) chAdapter.notifyItemRangeChanged(0, chAdapter.itemCount, "mode")
        suppressCatFocusUntil = System.currentTimeMillis() + 500
        if (m != GUIDE) findViewById<View>(R.id.guideView).show(false)
        when (m) {
            BROWSE -> {
                closePanel()
                hidePanelsUntilFocused()
                root.setBackgroundResource(R.drawable.bg_screen)
                panels.show(true); panels.background = null; rightCol.visibility = View.VISIBLE
                catsView.visibility = View.VISIBLE; catsView.alpha = 1f
                catsView.setBackgroundResource(R.drawable.panel_bg)
                panels.setPadding(dp(24), dp(14), dp(24), dp(14))
                findViewById<View>(R.id.chCol).apply {
                    setBackgroundResource(R.drawable.panel_bg)
                    layoutParams = (layoutParams as LinearLayout.LayoutParams).apply { marginStart = dp(10) }
                }
                findViewById<View>(R.id.header).visibility = View.VISIBLE
                showFolderInList(playCat)
                placePlayer()
                infoBar.show(false)
                setOffline(false, PlayerHub.status.value)
            }
            FULL -> {
                // leaving the menu: nothing may move the highlight later
                focusJob?.cancel(); pendingFocusId = null; lockFolders(false)
                root.setBackgroundColor(0xFF000000.toInt())
                panels.show(false)
                fullPlayer()
                showInfo(playing)
            }
            GUIDE -> {
                closePanel(); infoBar.show(false); infoHide?.cancel()
                root.setBackgroundResource(R.drawable.guide_bg)
                panels.show(false)
                val gv = findViewById<View>(R.id.guideView)
                gv.show(true)
                if (Prefs.animations) { gv.alpha = 0f; gv.animate().alpha(1f).setDuration(160).withLayer().start() }
                placePlayer(findViewById(R.id.guideHole))
            }
            OVERLAY -> {
                closePanel()
                root.setBackgroundColor(0xFF000000.toInt())
                fullPlayer()
                hidePanelsUntilFocused()
                // no full-screen shading over the video: only the list itself has a background (much less work per frame)
                panels.background = null
                rightCol.visibility = View.INVISIBLE
                // picture stays visible: a see-through list of the playing folder along the left, full height
                catsView.visibility = View.GONE
                // flush against the left edge of the screen, full height: no gap before the list
                panels.setPadding(0, 0, 0, 0)
                catsView.setBackgroundResource(R.drawable.overlay_panel_flat)
                findViewById<View>(R.id.chCol).apply {
                    setBackgroundResource(R.drawable.overlay_panel_edge)
                    layoutParams = (layoutParams as LinearLayout.LayoutParams).apply { marginStart = 0 }
                }
                findViewById<View>(R.id.header).visibility = View.GONE
                panels.show(true)
                infoBar.show(false)
                focusPlaying()
            }
        }
    }

    // The menu stays invisible while the list lays itself out and scrolls to your channel, then fades in
    // already in place – so it never visibly slides up or down when LEFT / BACK opens it.
    private var revealPending = false
    private var hiddenAt = 0L
    // normally the menu appears the moment your channel is selected; if that takes longer (a busy database during an
    // update) it waits a little more rather than showing a highlight in the wrong place, and never longer than 1.5 s
    private val revealFallback = Runnable {
        if (focusJob?.isActive == true && System.currentTimeMillis() - hiddenAt < 600) root.postDelayed(revealFallbackRef, 100)
        else revealPanels()
    }
    private val revealFallbackRef: Runnable get() = revealFallback

    private fun hidePanelsUntilFocused() {
        panels.animate().cancel(); panels.translationX = 0f; panels.translationY = 0f
        panels.alpha = 0f
        hiddenAt = System.currentTimeMillis()
        revealPending = true
        root.removeCallbacks(revealFallback)
        root.postDelayed(revealFallback, 450)
    }

    private fun revealPanels() {
        if (!revealPending) return
        revealPending = false
        root.removeCallbacks(revealFallback)
        if (Prefs.animations) panels.animate().alpha(1f).setDuration(130).withLayer().start() else panels.alpha = 1f
    }

    private fun fullPlayer() {
        val lp = playerView.layoutParams as FrameLayout.LayoutParams
        lp.width = FrameLayout.LayoutParams.MATCH_PARENT; lp.height = FrameLayout.LayoutParams.MATCH_PARENT
        lp.leftMargin = 0; lp.topMargin = 0
        playerView.layoutParams = lp
    }

    private fun placePlayer(hole: View = previewHole) {
        hole.post {
            if (mode != BROWSE && mode != GUIDE) return@post
            val loc = IntArray(2); val rootLoc = IntArray(2)
            hole.getLocationInWindow(loc); root.getLocationInWindow(rootLoc)
            val lp = playerView.layoutParams as FrameLayout.LayoutParams
            val x = loc[0] - rootLoc[0]; val y = loc[1] - rootLoc[1]
            val g = android.view.Gravity.TOP or android.view.Gravity.START
            // unchanged place and size: the video surface is left alone (re-applying it on every list change, e.g. a
            // folder switch, made some boxes freeze the picture while the sound went on)
            if (lp.width == hole.width && lp.height == hole.height && lp.leftMargin == x && lp.topMargin == y && lp.gravity == g) return@post
            lp.width = hole.width; lp.height = hole.height
            lp.leftMargin = x; lp.topMargin = y
            lp.gravity = g
            playerView.layoutParams = lp
        }
    }

    private fun applyAspect() {
        playerView.resizeMode = when (Prefs.aspectMode) {
            1 -> AspectRatioFrameLayout.RESIZE_MODE_FILL
            2 -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
    }

    private var offlinePulse: android.animation.Animator? = null

    /** A stream that keeps failing gets a proper "offline" page instead of a spinner; it keeps retrying by itself. */
    private fun setOffline(on: Boolean, s: PStatus) {
        val v = findViewById<View>(R.id.offlineView)
        if (on) {
            findViewById<TextView>(R.id.offlineChannel).text = playing?.let { "${it.num}  ${it.name}" } ?: ""
            findViewById<TextView>(R.id.offlineReason).text = s.message
            findViewById<TextView>(R.id.offlineRetry).text = "Trying again automatically…  attempt ${s.attempt}"
            if (v.visibility != View.VISIBLE) {
                v.alpha = 0f; v.show(true); v.animate().alpha(1f).setDuration(250).start()
                val ring = findViewById<View>(R.id.offlineRing)
                offlinePulse = android.animation.AnimatorSet().apply {
                    playTogether(
                        android.animation.ObjectAnimator.ofFloat(ring, "scaleX", 0.85f, 1.12f).apply { repeatCount = android.animation.ValueAnimator.INFINITE; repeatMode = android.animation.ValueAnimator.REVERSE },
                        android.animation.ObjectAnimator.ofFloat(ring, "scaleY", 0.85f, 1.12f).apply { repeatCount = android.animation.ValueAnimator.INFINITE; repeatMode = android.animation.ValueAnimator.REVERSE },
                        android.animation.ObjectAnimator.ofFloat(ring, "alpha", 1f, 0.45f).apply { repeatCount = android.animation.ValueAnimator.INFINITE; repeatMode = android.animation.ValueAnimator.REVERSE }
                    )
                    duration = 1100; start()
                }
            }
        } else if (v.visibility == View.VISIBLE) {
            offlinePulse?.cancel(); offlinePulse = null
            v.show(false)
        }
    }

    // ------------------------------------------------------------------ between two channels
    // The last picture dims softly (ZapCurtain) and the first real picture removes that.
    // A channel that does not start must never leave the previous channel's picture on screen: after 1.2 s without a
    // picture the curtain closes completely (name, "Connecting…"), and if the channel fails it says so (the full
    // offline page follows in full screen).
    private val curtain by lazy { ZapCurtain(playerView.overlayFrameLayout ?: root, Prefs.liteMode || !Prefs.animations) { dp(it) } }
    /** true from a switch until the new channel has played steadily for 3 s (or turned out to be radio) */
    private var zapWaiting = false
    private var zapRetries = 0
    /** the new channel has shown a picture */
    private var zapSeen = false
    private var zapArmedAt = 0L
    private var zapLastFrames = -1L
    private var zapLastMove = 0L
    private var zapStreak = 0
    private var zapRetryAt = 0L
    /**
     * Watches a channel you switched to until its picture really runs. A few frames that then stop (a broken stream)
     * do not count: the curtain closes over the dead picture and the channel is reconnected every few seconds –
     * for as long as you stay on it.
     */
    private val zapMonitor = object : Runnable {
        override fun run() {
            if (!zapWaiting) return
            val now = System.currentTimeMillis()
            val f = PlayerHub.renderedFrames()
            if (f >= 0 && zapLastFrames >= 0 && f > zapLastFrames) { zapStreak++; zapLastMove = now; zapSeen = true } else zapStreak = 0
            zapLastFrames = f
            val p = PlayerHub.player()
            val radio = p.playbackState == androidx.media3.common.Player.STATE_READY && p.isPlaying &&
                !p.currentTracks.isEmpty && !p.currentTracks.isTypeSelected(androidx.media3.common.C.TRACK_TYPE_VIDEO)
            // sound only: its name stays (never the old channel's picture). Looked at again every second: the moment a
            // picture comes after all, it shows
            if (radio && zapStreak == 0) { curtain.state("Radio", ZapCurtain.QUIET); curtain.full(); zapLastMove = now; root.postDelayed(this, 1000); return }
            if (zapStreak >= 6) { endZap(); curtain.clear(); return }          // 3 s of steady picture
            val still = now - zapLastMove
            // the picture is moving right now: nothing covers it; no new picture for a while: the curtain closes
            // (the first picture stands still for a moment while the stream fills up: that is not a dead picture)
            if (still > (if (zapSeen) 2500 else 1200)) curtain.full() else if (zapSeen) curtain.clear()
            if (still > 5000 && now - zapRetryAt > 6000 && now - zapArmedAt > 4000) {
                zapRetryAt = now
                curtain.state("No picture · trying again", 0xFFFFCC80.toInt())
                // a second time without a picture: a new video surface as well
                if (++zapRetries >= 2 && playerView.isShown) PlayerHub.renewSurface(playerView) else PlayerHub.reconnectFresh()
            }
            root.postDelayed(this, 500)
        }
    }

    private fun armZap(ch: LiveChannel) {
        zapWaiting = true; zapSeen = false; zapRetries = 0
        curtain.begin(ch.name)
        root.removeCallbacks(zapMonitor); root.removeCallbacks(zapFirstLook)
        val now = System.currentTimeMillis()
        zapArmedAt = now; zapLastMove = now; zapStreak = 0; zapRetryAt = now; zapLastFrames = -1L
        // the counter of the decoder that is about to play is read once the switch has gone through
        root.postDelayed(zapFirstLook, 300)
    }
    private val zapFirstLook = Runnable { if (zapWaiting) { zapLastFrames = PlayerHub.renderedFrames(); root.postDelayed(zapMonitor, 500) } }

    private fun endZap() { zapWaiting = false; root.removeCallbacks(zapMonitor); root.removeCallbacks(zapFirstLook) }

    private fun renderStatus(s: PStatus) {
        if (s.state == PStatus.ENDED) { if (tsStart > 0) goLive(); return }
        // a channel that never showed a picture since you switched to it and fails: say so at once
        if (zapWaiting && (s.state == PStatus.ERROR || s.state == PStatus.RECONNECTING)) {
            curtain.state("Channel not available right now · trying again", 0xFFFF8A80.toInt())
            curtain.full()
        }
        val offline = (s.state == PStatus.ERROR || (s.state == PStatus.RECONNECTING && (s.attempt >= 3 || (zapWaiting && s.attempt >= 2)))) && (mode == FULL || mode == OVERLAY) && playing != null
        setOffline(offline, s)
        if (offline) { statusBox.show(false); return }
        when (s.state) {
            PStatus.RECONNECTING -> { statusBox.show(true); statusText.show(true); statusText.text = "Reconnecting…" }
            PStatus.ERROR -> { statusBox.show(true); statusText.show(true); statusText.text = s.message }
            // while a channel starts the curtain says it all; the tiny spinner in the corner is for a pause later on
            PStatus.LOADING -> { statusBox.show((mode == FULL || mode == OVERLAY) && !(zapWaiting && !zapSeen)); statusText.show(false) }
            else -> statusBox.show(false)
        }
    }

    // ------------------------------------------------------------------ categories & channels
    private suspend fun buildCategories(): List<Category> {
        val hidden = Prefs.hiddenCats.split('\n').toSet()
        val real = Repo.db.categories().list(pl.id, Kind.LIVE).filter { "${pl.id}:${it.catId}" !in hidden }
        val virtual = listOf(
            Category(pl.id, Kind.LIVE, CAT_ALL, "All Channels", -3, pl.liveCount),
            Category(pl.id, Kind.LIVE, CAT_FAV, "★ Favourites", -2, favIds.size),
            Category(pl.id, Kind.LIVE, CAT_RECENT, "Recently Watched", -1, 0)
        )
        return virtual + real
    }

    private suspend fun loadCategories() {
        cats = buildCategories()
        catAdapter.notifyDataSetChanged()
    }

    /** A playlist update finished while this screen is open: folders refresh in place (channels refresh by themselves). */
    private var seenImport = 0L
    private fun watchUpdates() {
        seenImport = maxOf(seenImport, com.zapptv.data.Importer.state.value.finishedAt)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                com.zapptv.data.Importer.state.collect { st ->
                    if (st.running || st.finishedAt <= seenImport || !::pl.isInitialized) return@collect
                    seenImport = st.finishedAt
                    if (st.error.isNotEmpty() || searching) return@collect
                    pl = Repo.active() ?: return@collect
                    val fresh = buildCategories()
                    if (FolderDiff.same(cats, fresh)) return@collect
                    val old = cats
                    cats = fresh
                    FolderDiff.apply(old, fresh, catAdapter)
                    if (cats.none { it.catId == browseCat }) selectCategory(CAT_ALL, focusList = false)
                    else findViewById<TextView>(R.id.catCount).text = cats.firstOrNull { it.catId == browseCat }?.cnt?.takeIf { it > 0 }?.let { "%,d".format(it) } ?: ""
                }
            }
        }
    }

    private fun catName(id: String) = cats.firstOrNull { it.catId == id }?.name ?: ""

    private fun isLocked(c: Category) = Prefs.lockAdult && !adultUnlocked && Norm.isAdult(c.name)

    private fun selectCategory(id: String, focusList: Boolean) {
        val c = cats.firstOrNull { it.catId == id }
        if (c != null && isLocked(c)) {
            Dialogs.pin(this) { adultUnlocked = true; selectCategory(id, focusList) }
            return
        }
        val oldIdx = cats.indexOfFirst { it.catId == browseCat }
        browseCat = id
        // only repaint the two rows that changed: a full refresh would steal the focus and jump to the top
        if (oldIdx >= 0) catAdapter.notifyItemChanged(oldIdx, "act")
        cats.indexOfFirst { it.catId == id }.let { if (it >= 0) catAdapter.notifyItemChanged(it, "act") }
        if (!catsView.hasFocus()) showFolderInList(id)
        setHeader(id)
        pagingJob?.cancel()
        listCat = null; submittedCat = id; submittedAt = System.currentTimeMillis()
        arrivalPos = -1
        // the previous folder's channels never pass for this one's: if the new list takes a moment, the old one fades out
        root.removeCallbacks(dimList); root.removeCallbacks(undimList)
        root.postDelayed(dimList, 140); root.postDelayed(undimList, 8000)
        val pid = pl.id
        val dao = Repo.db.live()
        val watching = if (id == playCat) playing else null
        pagingJob = lifecycleScope.launch {
            // the folder you are watching opens at your channel: its part of the list is loaded first, already in place
            val at = if (watching != null && (id == CAT_ALL || id == watching.categoryId)) knownPos(id).takeIf { it >= 0 } ?: positionOf(watching, id) else -1
            arrivalPos = at
            Pager(PagingConfig(pageSize = 60, prefetchDistance = 40, enablePlaceholders = true, initialLoadSize = 120),
                initialKey = if (at > 0) maxOf(0, at - 50) else null) {
                when (id) {
                    CAT_ALL -> dao.pageAll(pid)
                    CAT_FAV -> dao.pageFav(pid)
                    CAT_RECENT -> dao.pageRecent(pid)
                    else -> dao.pageCat(pid, id)
                }
            }.flow.collectLatest { chAdapter.submitData(it) }
        }
        if (focusList) {
            focusJob?.cancel()
            val want = playing?.streamId
            focusJob = lifecycleScope.launch {
                val pos = positionOf(playing, id)
                if (pos >= 0) pendingFocusId = want
                // the playing channel is found in the list itself even where the database can't say (Favourites, Recent)
                focusChannelAt(pos, cat = id, wantId = want)
            }
        }
    }

    /** the header always names the folder whose channels the list shows (or is about to show) */
    private fun setHeader(id: String) {
        findViewById<TextView>(R.id.catTitle).text = catName(id).ifEmpty { "Live TV" }
        findViewById<TextView>(R.id.catCount).text = cats.firstOrNull { it.catId == id }?.cnt?.takeIf { it > 0 }?.let { "%,d".format(it) } ?: ""
    }

    private var arrivalPos = -1
    private val dimList = Runnable { if (listCat != submittedCat) chView.alpha = 0.55f }
    private val undimList = Runnable { chView.alpha = 1f }

    /** a folder's channels have just arrived: show them in the right place at once */
    private fun onFolderArrived() {
        root.removeCallbacks(dimList); root.removeCallbacks(undimList)
        chView.alpha = 1f
        if (focusJob?.isActive == true || chView.hasFocus()) return     // moving to a channel: that places the list itself
        val cat = submittedCat ?: return
        val lm = chView.layoutManager as CenterLayoutManager
        // your channel, if this is the folder you are watching (found in the list itself first), otherwise the top
        val id = if (cat == playCat) playing?.streamId else null
        val inList = if (id == null) -1 else try { chAdapter.snapshot().indexOfFirst { it?.streamId == id } } catch (_: Exception) { -1 }
        val at = if (inList >= 0) inList else arrivalPos
        if (id != null && at in 0 until chAdapter.itemCount) {
            val rowH = chView.getChildAt(0)?.height?.takeIf { it > 0 } ?: dp(56)
            lm.scrollToPositionWithOffset(at, alignedTop(chView.height - chView.paddingTop - chView.paddingBottom, rowH))
        } else lm.scrollToPositionWithOffset(0, 0)
    }

    private suspend fun positionOf(c0: LiveChannel?, cat: String): Int {
        c0 ?: return -1
        // its current place (an update may have moved channels since it started playing)
        val ch = try { Repo.db.live().get(pl.id, c0.streamId) } catch (_: Exception) { null } ?: c0
        return when (cat) {
            CAT_ALL -> Repo.db.live().positionAll(pl.id, ch.sortIdx)
            ch.categoryId -> Repo.db.live().positionInCat(pl.id, cat, ch.sortIdx)
            else -> -1
        }
    }

    /** keepStill: only for RIGHT from a folder – the list stays where it is if the row is on screen; otherwise the row is centred. */
    /** cat: the folder the row belongs to – the highlight waits until the list really shows that folder */
    /** wantId: the channel to land on – the highlight goes to that channel itself, wherever it really is in the list */
    private fun focusChannelAt(pos: Int, keepStill: Boolean = false, cat: String = browseCat, wantId: String? = null) {
        val lm = chView.layoutManager as CenterLayoutManager
        lm.snapUntil = System.currentTimeMillis() + 400
        // already on screen: move the highlight in one step (no scroll-then-focus twitch)
        if (keepStill && listCat == cat && pos >= 0) chView.findViewHolderForAdapterPosition(pos)?.itemView?.let { v ->
            if (v.top >= 0 && v.bottom <= chView.height) { lm.holdUntil = System.currentTimeMillis() + 300; v.requestFocus(); chView.postDelayed({ revealPanels() }, 40); return }
        }
        focusJob?.cancel()
        val token = ++focusToken
        if (wantId != null) pendingFocusId = wantId     // the moment its row is drawn it takes the highlight
        fun mid(): Int {
            val rowH = chView.getChildAt(0)?.height?.takeIf { it > 0 } ?: dp(56)
            return alignedTop(chView.height - chView.paddingTop - chView.paddingBottom, rowH)
        }
        // the list already shows this folder and the place is known: move there in this very frame
        if (pos >= 0 && listReady(cat) && pos < chAdapter.itemCount) lm.scrollToPositionWithOffset(pos, mid())
        focusJob = lifecycleScope.launch {
            try {
                // the list can take longer to load (e.g. while an update writes to the database): wait for the row itself.
                // It never falls back to the top of the list when your channel is known.
                val until = System.currentTimeMillis() + 5000
                fun now() = System.currentTimeMillis()
                // checked every frame: as soon as your channel's row is on screen, it gets the highlight
                fun landed(): Boolean {
                    if (!listReady(cat)) return false
                    val r = boundRow(wantId) ?: return false
                    landOn(r); return true
                }
                fun inList(): Int = if (wantId == null || !listReady(cat)) -1 else
                    try { chAdapter.snapshot().indexOfFirst { it?.streamId == wantId } } catch (_: Exception) { -1 }
                // the list must show this folder (not the previous one)
                while (!listReady(cat) && now() < until) delay(16)
                if (landed()) return@launch
                var target = inList().takeIf { it >= 0 } ?: pos
                // and be long enough to hold the row
                if (target >= 0) while (chAdapter.itemCount <= target && now() < until) { delay(16); if (landed()) return@launch }
                target = when {
                    chAdapter.itemCount == 0 -> 0
                    target < 0 -> 0                                         // your channel is not in this folder
                    else -> target.coerceAtMost(chAdapter.itemCount - 1)    // list shrank meanwhile: the nearest row, never the top
                }
                lm.scrollToPositionWithOffset(target, mid())
                // far down the folder (e.g. the last channel) the row first shows as an empty placeholder while its part of the
                // list loads: wait for the real channel
                while (chAdapter.itemCount > target && chAdapter.peek(target) == null && now() < until) { delay(16); if (landed()) return@launch }
                // now that this part of the list is loaded, the list itself says exactly where your channel is
                inList().let { if (it >= 0 && it != target) { target = it; lm.scrollToPositionWithOffset(target, mid()) } }
                if (landed()) return@launch
                lm.scrollToPositionWithOffset(target, mid())
                var row: View? = null
                while (now() < until) {
                    delay(16)
                    if (landed()) return@launch
                    // the list moved (loading / an update): follow your channel to its real place
                    inList().let { if (it >= 0 && it != target) { target = it; lm.scrollToPositionWithOffset(target, mid()) } }
                    row = chView.findViewHolderForAdapterPosition(target)?.itemView
                    // the row at that place is drawn but holds another channel: your channel is not in this list any more
                    if (row != null && (wantId == null || inList() < 0)) break
                    row = null
                }
                // last resort: the row nearest to it (never the top of the list)
                if (row == null) row = (0 until chView.childCount).map { chView.getChildAt(it) }
                    .minByOrNull { kotlin.math.abs(chView.getChildAdapterPosition(it) - target) }
                if (row != null) landOn(row) else revealPanels()
            } finally {
                if (token == focusToken) lockFolders(false)
            }
        }
    }
    private var focusToken = 0

    /** the list on screen really holds this folder's channels */
    private fun listReady(cat: String) = listCat == cat ||
        // (safety: a folder shown for a while is ready even if its "loaded" signal was missed)
        (submittedCat == cat && chAdapter.itemCount > 0 && System.currentTimeMillis() - submittedAt > 2500)
    private var submittedAt = 0L

    /** the row on screen that shows this channel, if any */
    private fun boundRow(id: String?): View? {
        id ?: return null
        for (i in 0 until chView.childCount) {
            val v = chView.getChildAt(i)
            if ((v.getTag(R.id.name) as? LiveChannel)?.streamId == id && chView.getChildAdapterPosition(v) != RecyclerView.NO_POSITION) return v
        }
        return null
    }

    /** gives the highlight to this row, puts it in the middle, shows the menu and opens the folder column again */
    private fun landOn(v: View) {
        pendingFocusId = null
        (chView.layoutManager as CenterLayoutManager).snapUntil = System.currentTimeMillis() + 400
        v.requestFocus()
        recenterFocused(chView)
        lockFolders(false)
        chView.post { recenterFocused(chView); revealPanels() }
    }

    /** While the list moves to your channel nothing else can take the highlight: not the folders, not Search (Android
     *  would otherwise hand it to the first thing on screen the moment the menu appears). The channel list itself holds
     *  it meanwhile, showing no highlight at all, until your channel's row has it. */
    private val unlockFolders = Runnable {
        lockFolders(false)
        // safety net only: never leave the list without a highlight
        if (chView.isFocused && mode == BROWSE) chView.getChildAt(chView.childCount / 2)?.requestFocus()
    }
    private var foldersLocked = false
    private var catsFocusable = true
    private fun lockFolders(on: Boolean) {
        root.removeCallbacks(unlockFolders)
        if (on == foldersLocked) { if (on) root.postDelayed(unlockFolders, 5500); return }
        foldersLocked = on
        val search = findViewById<View>(R.id.liveSearchBtn)
        if (on) {
            // the folder list itself must not take the highlight either (a RecyclerView is focusable on its own)
            catsFocusable = catsView.isFocusable
            catsView.isFocusable = false
            catsView.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            search.isFocusable = false
            // the channel list takes it itself (no row lit) instead of handing it to a random row
            chView.descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
            root.postDelayed(unlockFolders, 5500)
        } else {
            catsView.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
            catsView.isFocusable = catsFocusable
            search.isFocusable = true
            chView.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        }
    }

    // where your channel sits in the list on screen: kept up to date as rows are drawn, as you pick and as you zap
    private var playPos = -1
    private var playPosCat: String? = null

    /** where your channel is in the list on screen right now (no database lookup: instant), -1 if not known */
    private fun knownPos(cat: String): Int {
        val id = playing?.streamId ?: return -1
        if (submittedCat != cat || !listReady(cat)) return -1
        val n = chAdapter.itemCount
        if (playPosCat == cat && playPos in 0 until n && chAdapter.peek(playPos)?.streamId == id) return playPos
        val i = try { chAdapter.snapshot().indexOfFirst { it?.streamId == id } } catch (_: Exception) { -1 }
        if (i >= 0) return i
        // that part of the list is not loaded right now: the place it was last drawn at (checked again once loaded)
        return if (playPosCat == cat && playPos in 0 until n) playPos else -1
    }
    private var focusJob: Job? = null

    // ---- menus that never wait: logos of a folder's channels are fetched in the background, one at a time,
    // before you scroll to them (fewer and gentler on low-end boxes)
    private val prefetched = HashSet<String>()
    private var prefetchedCat: String? = null
    private var prefetchJob: Job? = null
    private fun prefetchLogos() {
        if (prefetchJob?.isActive == true) return
        val todo = chAdapter.snapshot().items.asSequence().map { it.logo }
            .filter { it.isNotEmpty() && prefetched.add(it) }.take(if (Prefs.liteMode) 60 else 200).toList()
        if (todo.isEmpty()) return
        prefetchJob = lifecycleScope.launch {
            delay(700)   // after the list is on screen
            val loader = coil.Coil.imageLoader(this@LiveActivity)
            for (u in todo) {
                try {
                    loader.execute(coil.request.ImageRequest.Builder(this@LiveActivity).data(u).size(116 * 2, 76 * 2)
                        .scale(coil.size.Scale.FIT).precision(coil.size.Precision.INEXACT).build())
                } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e }
                delay(if (Prefs.liteMode) 40 else 8)
            }
        }
    }

    /** keeps a connection to your provider ready, so the next channel change skips connecting */
    private fun warmConnections() {
        val u = PlayerHub.current?.mediaId
        Thread { try { com.zapptv.core.Net.warmStreams(u) } catch (_: Throwable) {} }.start()
    }

    /** puts the selected row of a list in its middle slot (the same place every time), without animation */
    private fun recenterFocused(list: RecyclerView) {
        val f = list.focusedChild ?: return
        if (f.height <= 0) return
        val dy = f.top - alignedTop(list.height - list.paddingTop - list.paddingBottom, f.height) - list.paddingTop
        if (dy != 0) list.scrollBy(0, dy)
    }

    private fun focusPlaying() {
        // nothing but your channel can take the highlight until it has it
        lockFolders(true)
        if (!chView.hasFocus()) chView.requestFocus()
        if (browseCat != playCat) { selectCategory(playCat, focusList = true); return }
        val want = playing?.streamId
        // the list already knows where your channel is: straight there, no lookup
        val quick = knownPos(browseCat)
        if (quick >= 0) { focusChannelAt(quick, wantId = want); return }
        // the whole lookup counts as "moving to your channel" (folders can never take over meanwhile)
        focusJob?.cancel()
        val cat = browseCat
        pendingFocusId = want
        focusJob = lifecycleScope.launch {
            val pos = positionOf(playing, cat)
            focusChannelAt(pos, cat = cat, wantId = want)
        }
    }

    // ------------------------------------------------------------------ playback & zapping
    /** the player must show its picture on this screen: if anything else took it, it is taken back */
    private fun keepPicture() {
        if (PlayerHub.current == null || PlayerHub.shownOn(playerView)) return
        PlayerHub.pictureTaken++
        PlayerHub.claim(this)
        PlayerHub.attachFresh(playerView, fresh = true)
    }

    private fun play(ch: LiveChannel, context: String) {
        stopTimeshiftUi()
        // a different channel: the last picture stays only for a moment (a normal zap), then the channel's own card
        // (only when a different stream really starts: opening Live TV on the channel already playing is not a switch)
        if (playing?.streamId != ch.streamId && PlayerHub.current?.mediaId != Repo.liveUrl(pl, ch)) armZap(ch)
        playing = ch
        zapTarget = null
        playCat = context
        PlayerHub.playLive(Repo.liveUrl(pl, ch), ch.name, ch.logo)
        Prefs.setLast(pl.id, ch.streamId, context)
        chAdapter.notifyItemRangeChanged(0, chAdapter.itemCount, "playing")
        updateEpgPanel(ch)
        lifecycleScope.launch {
            Repo.db.user().putHistory(History(pl.id, Kind.LIVE, ch.streamId, ch.name, ch.logo, 0, 0, System.currentTimeMillis(), ""))
            Repo.db.user().trimLiveHistory(pl.id)
        }
    }

    private suspend fun neighbor(from: LiveChannel, dir: Int): LiveChannel? {
        val d = Repo.db.live()
        val pid = pl.id
        return when (playCat) {
            CAT_ALL -> (if (dir > 0) d.nextAll(pid, from.sortIdx) else d.prevAll(pid, from.sortIdx)) ?: (if (dir > 0) d.firstAll(pid) else d.lastAll(pid))
            CAT_FAV, CAT_RECENT -> {
                val list = if (playCat == CAT_FAV) d.favList(pid) else emptyList()
                if (list.isEmpty()) return (if (dir > 0) d.nextAll(pid, from.sortIdx) else d.prevAll(pid, from.sortIdx))
                val i = list.indexOfFirst { it.streamId == from.streamId }
                list[((if (i < 0) 0 else i + dir) + list.size) % list.size]
            }
            else -> (if (dir > 0) d.nextInCat(pid, playCat, from.sortIdx) else d.prevInCat(pid, playCat, from.sortIdx))
                ?: (if (dir > 0) d.firstInCat(pid, playCat) else d.lastInCat(pid, playCat))
        }
    }

    private fun zap(dir: Int) {
        val base = zapTarget ?: playing ?: return
        lifecycleScope.launch {
            val next = neighbor(base, dir) ?: return@launch
            zapTarget = next
            showInfo(next)
            zapJob?.cancel()
            val now = System.currentTimeMillis()
            val held = now - lastZapKey < 130
            val flicking = now - lastZapKey < 450
            lastZapKey = now
            zapJob = launch {
                // your own setting, really: Instant tunes at once. Only a key that is held down waits until it is let go
                // (it repeats many times a second: each repeat would open and drop a stream at your provider)
                val wait = if (held) maxOf(Prefs.zapDelayMs.toLong(), 220) else if (flicking) Prefs.zapDelayMs.toLong() else 0L
                if (wait > 0) delay(wait)
                if (playPosCat == playCat && submittedCat == playCat && playPos >= 0) {
                    val n = chAdapter.itemCount
                    playPos = listOf(playPos + dir, if (dir > 0) 0 else n - 1)
                        .firstOrNull { it in 0 until n && chAdapter.peek(it)?.streamId == next.streamId } ?: playPos
                }
                play(next, playCat)
                showInfo(next)
            }
        }
    }

    private var lastZapKey = 0L
    private var infoHide: Job? = null
    private fun showInfo(ch: LiveChannel?) {
        ch ?: return
        if (mode == BROWSE || mode == GUIDE) return
        infoBar.show(true)
        findViewById<TextView>(R.id.infoName).text = ch.name
        findViewById<View>(R.id.infoArchive).show(CatchUp.available(ch))
        if (!panelOpen) findViewById<View>(R.id.infoMore).show(false)
        findViewById<ImageView>(R.id.infoLogo).load(ch.logo.ifEmpty { null }) { size(300, 184); scale(coil.size.Scale.FIT); precision(coil.size.Precision.INEXACT); error(R.drawable.ic_tv) }
        val titleV = findViewById<TextView>(R.id.infoTitle)
        val nowV = findViewById<TextView>(R.id.infoNow); val nextV = findViewById<TextView>(R.id.infoNext)
        val leftV = findViewById<TextView>(R.id.infoLeft)
        val prog = findViewById<ProgressBar>(R.id.infoProg)
        nowV.text = ""; nextV.text = ""; leftV.text = ""; prog.progress = 0
        titleV.text = ch.name
        showQuality()
        val forChannel = ch.streamId
        lifecycleScope.launch {
            val l = EpgRepo.upcoming(ch.epgId)
            if (playing?.streamId == forChannel && tsStart > 0) {
                // replaying: show what is on at the replay position
                val at = tsPosition()
                val p = com.zapptv.epg.GuideStore.range(ch.epgId, at - 6 * 3600_000L, at + 60_000L).lastOrNull { it.start <= at }
                titleV.text = p?.title ?: tsTitle
                nowV.text = "Replay  •  ${Fmt.time(at)}"
                prog.show(p != null); p?.let { prog.progress = (((at - it.start) * 100) / (it.stop - it.start).coerceAtLeast(1)).toInt() }
                leftV.text = "−${(System.currentTimeMillis() - at) / 60000} min"
                return@launch
            }
            val nowMs = System.currentTimeMillis()
            val now = l.firstOrNull { it.start <= nowMs }
            if (now != null) {
                titleV.text = now.title
                nowV.text = "${Fmt.time(now.start)} – ${Fmt.time(now.stop)}"
                prog.show(true); prog.progress = EpgRepo.progress(now)
                leftV.text = "${((now.stop - nowMs) / 60000).coerceAtLeast(0)} min"
            } else { prog.show(true); prog.progress = 0; nowV.text = "" }   // no guide: nothing written
            l.firstOrNull { it.start > nowMs }?.let { nextV.text = "Next  ${Fmt.time(it.start)}   ${it.title}" }
        }
        scheduleHide()
    }

    /** Picture quality of the playing stream: 720p / 1080p / 4K, frame rate and sound. */
    private fun showQuality() {
        val box = findViewById<LinearLayout>(R.id.infoBadges)
        fun fill() {
            box.removeAllViews()
            val p = PlayerHub.player()
            val v = p.videoFormat; val a = p.audioFormat
            val tags = ArrayList<String>()
            if (tsStart > 0) tags.add("REPLAY")
            if (v != null && v.height > 0) {
                val h = minOf(v.height, v.width.takeIf { it > 0 }?.let { it * 9 / 16 + 8 } ?: v.height).coerceAtLeast(v.height * 3 / 4)
                tags.add(when { h >= 2000 -> "4K"; h >= 1400 -> "1440p"; h >= 1000 -> "1080p"; h >= 700 -> "720p"; h >= 560 -> "576p"; else -> "${v.height}p" })
                val fps = if (v.frameRate > 0) Math.round(v.frameRate) else PlayerHub.measuredFps
                if (fps > 0) tags.add("$fps FPS")
            }
            // the bitrate the stream really sends (the higher, the sharper the picture – handy to pick the best sports feed)
            PlayerHub.measuredKbps.takeIf { it > 0 && tsStart == 0L }?.let { tags.add(Fmt.bitrate(it)) }
            if (v != null && v.height > 0) playing?.let { Prefs.setQuality(it.streamId, tags.filter { t -> t != "REPLAY" }.joinToString(" · ")) }
            if (a != null && a.channelCount > 0) tags.add(when { a.channelCount >= 6 -> "5.1"; a.channelCount == 1 -> "MONO"; else -> "STEREO" })
            for (t in tags) box.addView(TextView(this).apply {
                text = t; textSize = 11f; setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(0xFFFFFFFF.toInt()); setBackgroundResource(R.drawable.quality_badge)
                setPadding(dp(6), dp(1), dp(6), dp(1))
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(6) })
        }
        fill()
        // a channel that just started may not know its format yet
        // the frame rate is measured over the first seconds of playback
        // the bitrate needs a few seconds of picture
        for (ms in longArrayOf(1800, 4000, 7000, 11000, 16000)) box.postDelayed({ if (infoBar.visibility == View.VISIBLE) fill() }, ms)
    }

    private fun updateEpgPanel(ch: LiveChannel) {
        epgJob?.cancel()
        findViewById<TextView>(R.id.epgChannel).text = ch.name
        findViewById<View>(R.id.epgArchive).show(CatchUp.available(ch))
        findViewById<ImageView>(R.id.epgLogo).load(ch.logo.ifEmpty { null }) { size(216, 144); scale(coil.size.Scale.FIT); precision(coil.size.Precision.INEXACT); error(R.drawable.ic_tv) }
        epgJob = lifecycleScope.launch {
            delay(80)
            val titleV = findViewById<TextView>(R.id.epgNowTitle); val timeV = findViewById<TextView>(R.id.epgNowTime)
            val descV = findViewById<TextView>(R.id.epgDesc); val rows = findViewById<LinearLayout>(R.id.epgNextRows)
            val prog = findViewById<ProgressBar>(R.id.epgProg); val pill = findViewById<View>(R.id.epgNowPill)
            val nextLabel = findViewById<View>(R.id.epgNextLabel)
            val l = EpgRepo.upcoming(ch.epgId, 5)
            val nowMs = System.currentTimeMillis()
            val now = l.firstOrNull { it.start <= nowMs }
            if (now != null) {
                val left = ((now.stop - nowMs) / 60000).coerceAtLeast(0)
                pill.show(true); prog.show(true)
                titleV.text = now.title
                timeV.text = "${Fmt.time(now.start)} – ${Fmt.time(now.stop)}   •   $left min left"
                descV.text = now.descr
                prog.progress = EpgRepo.progress(now)
            } else {
                pill.show(false); prog.show(false)
                titleV.text = ""      // no guide (a pay-per-view with only its name, say): nothing written
                timeV.text = ""
                descV.text = ""
            }
            rows.removeAllViews()
            val next = l.filter { it.start > nowMs }.take(3)
            nextLabel.show(next.isNotEmpty())
            for (p in next) {
                val row = LinearLayout(this@LiveActivity).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(3), 0, dp(3)) }
                row.addView(TextView(this@LiveActivity).apply {
                    text = Fmt.time(p.start); setTextColor(attrColor(R.attr.zAccent)); textSize = 13f; width = dp(58)
                })
                row.addView(TextView(this@LiveActivity).apply {
                    text = p.title; setTextColor(attrColor(R.attr.zText)); textSize = 13f; maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                rows.addView(row)
            }
        }
    }

    // ------------------------------------------------------------------ keys
    private var numberJob: Job? = null
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (searching && currentFocus is android.widget.EditText) return super.onKeyDown(keyCode, event)
        val digit = Keys.digit(keyCode)
        if (digit >= 0) {
            numberBuf = (numberBuf + digit).takeLast(5)
            numEntry.text = numberBuf; numEntry.show(true)
            numberJob?.cancel()
            numberJob = lifecycleScope.launch {
                delay(1500)
                val n = numberBuf.toIntOrNull(); numberBuf = ""; numEntry.show(false)
                if (n != null) {
                    val ch = Repo.db.live().byNum(pl.id, n)
                    if (ch != null) { play(ch, CAT_ALL); if (mode == BROWSE) setMode(FULL) else showInfo(ch) } else toast("Channel $n not found")
                }
            }
            return true
        }
        if (mode == FULL && panelOpen) {
            // the info panel is open: arrows move between the timeline and the buttons
            if (keyCode == KeyEvent.KEYCODE_CHANNEL_UP) { closePanel(); zap(+1); return true }
            if (keyCode == KeyEvent.KEYCODE_CHANNEL_DOWN) { closePanel(); zap(-1); return true }
            if (keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                val f = currentFocus
                val dir = if (keyCode == KeyEvent.KEYCODE_DPAD_UP) View.FOCUS_UP else View.FOCUS_DOWN
                val next = f?.focusSearch(dir)
                if (next == null || !isInside(next, infoBar)) return true
            }
            return super.onKeyDown(keyCode, event)
        }
        if (mode == FULL) {
            when {
                Keys.isUp(keyCode) -> { zap(+1); return true }
                Keys.isDown(keyCode) -> { zap(-1); return true }
                Keys.isOk(keyCode) && findViewById<View>(R.id.offlineView).visibility == View.VISIBLE -> { PlayerHub.retryNow(); return true }
                Keys.isOk(keyCode) -> { openPanel(); return true }
                (keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE || keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE || keyCode == KeyEvent.KEYCODE_MEDIA_PLAY) && tsStart > 0 -> {
                    PlayerHub.player().let { it.playWhenReady = !it.playWhenReady }; showInfo(playing); return true
                }
                keyCode == KeyEvent.KEYCODE_DPAD_LEFT -> { lockFolders(true); setMode(OVERLAY); return true }
                keyCode == KeyEvent.KEYCODE_DPAD_RIGHT -> { showInfo(playing); return true }
                keyCode == KeyEvent.KEYCODE_MEDIA_REWIND || keyCode == KeyEvent.KEYCODE_MEDIA_PREVIOUS -> { playing?.let { if (CatchUp.available(it)) startFromBeginning(it) }; return true }
                Keys.isMenu(keyCode) -> { playing?.let { channelMenu(it) }; return true }
                keyCode == KeyEvent.KEYCODE_LAST_CHANNEL -> { previousChannel(); return true }
            }
        } else {
            if (keyCode == KeyEvent.KEYCODE_CHANNEL_UP) { zap(+1); return true }
            if (keyCode == KeyEvent.KEYCODE_CHANNEL_DOWN) { zap(-1); return true }
            if (Keys.isMenu(keyCode)) {
                val focused = currentFocus
                val ch = (focused?.getTag(R.id.name) as? LiveChannel) ?: playing
                ch?.let { channelMenu(it) }
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (searching) { closeSearch(); return }
        when (mode) {
            // first BACK only removes the info bar, the next one opens the menu
            FULL -> if (infoBar.visibility == View.VISIBLE) { closePanel(); infoHide?.cancel(); infoBar.show(false) } else { lockFolders(true); setMode(BROWSE); focusPlaying() }
            GUIDE -> setMode(FULL)
            OVERLAY -> setMode(FULL)
            else -> if (catsView.hasFocus() || playing == null) super.onBackPressed() else {
                // first back from the channel list goes to the categories, like most IPTV apps
                if (chView.hasFocus()) focusCurrentFolder() else super.onBackPressed()
            }
        }
    }

    // ------------------------------------------------------------------ OK info panel: programme info, catch-up timeline, history
    private var panelOpen = false

    private fun scheduleHide() {
        infoHide?.cancel()
        infoHide = lifecycleScope.launch { delay(if (panelOpen) 10_000 else 4500); closePanel(); infoBar.show(false) }
    }

    private var backLongDone = false
    private var startedOnce = false

    /** time of the last arrow key you pressed: only your own moves on the folder list switch folders */
    private var lastArrowAt = 0L

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && (event.keyCode == KeyEvent.KEYCODE_DPAD_UP || event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN ||
                event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT || event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT)) {
            lastArrowAt = System.currentTimeMillis()
            if (foldersLocked && chView.isFocused && focusJob?.isActive == true) return true   // a split second: your channel is about to be lit
            pendingFocusId = null
            // you are already moving inside the list: your move wins, the automatic one stops
            if (chView.hasFocus() && !chView.isFocused && focusJob?.isActive == true) { focusJob?.cancel(); revealPanels() }
            if (focusJob?.isActive != true) {
                val wasLocked = foldersLocked
                lockFolders(false)
                if (wasLocked && chView.isFocused) { chView.getChildAt(chView.childCount / 2)?.requestFocus(); return true }
            }
        }
        // hold BACK for 1.5 s while browsing folders: jump straight back to the folder and channel you are watching
        if (event.keyCode == KeyEvent.KEYCODE_BACK && (mode == BROWSE || mode == OVERLAY) && !searching) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount > 0) {
                if (!backLongDone && event.eventTime - event.downTime >= 1500) {
                    backLongDone = true
                    playing?.let { ch ->
                        catsView.findFocus()?.clearFocus()
                        focusPlaying()
                        toast("Back to ${ch.name}")
                    }
                }
                return true
            }
            if (event.action == KeyEvent.ACTION_UP && backLongDone) { backLongDone = false; return true }
            if (event.action == KeyEvent.ACTION_DOWN) backLongDone = false
        }
        if (panelOpen && event.action == KeyEvent.ACTION_DOWN) scheduleHide()
        return super.dispatchKeyEvent(event)
    }

    private fun setupInfoPanel() {
        val tl = findViewById<TimelineBar>(R.id.timeline)
        tl.accent = attrColor(R.attr.zAccent)
        tl.onPick = { t ->
            val ch = playing
            if (ch != null) {
                if (tl.atLive) { closePanel(); if (tsStart > 0) goLive() else infoBar.show(false) }
                else {
                    val p = tl.progs.firstOrNull { it.start <= t && it.stop > t }
                    val end = maxOf(p?.stop ?: 0L, System.currentTimeMillis())
                    closePanel(); infoBar.show(false)
                    playCatchUp(ch, p?.title ?: "from ${Fmt.time(t)}", t, ((end - t) / 60_000L).toInt() + 5)
                }
            }
        }
        tl.onMove = {
            val p = tl.progs.firstOrNull { it.start <= tl.cursor && it.stop > tl.cursor }
            if (p != null && !tl.atLive) {
                findViewById<TextView>(R.id.infoTitle).text = p.title
                findViewById<TextView>(R.id.infoNow).text = "${Fmt.time(p.start)} – ${Fmt.time(p.stop)}"
            }
            else if (tl.atLive) playing?.let { refreshNowLine(it) }
        }
        findViewById<View>(R.id.btnLive).setOnClickListener { closePanel(); goLive() }
        findViewById<View>(R.id.btnGuide).setOnClickListener { playing?.let { closePanel(); openGuide(it) } }
        findViewById<View>(R.id.btnClearHistory).setOnClickListener {
            lifecycleScope.launch {
                Repo.db.user().clearHistoryKind(pl.id, Kind.LIVE)
                findViewById<LinearLayout>(R.id.recentRow).removeAllViews()
                toast("Channel history cleared")
                findViewById<View>(R.id.btnOptions).requestFocus()
                if (browseCat == CAT_RECENT) selectCategory(CAT_RECENT, focusList = false)
            }
        }
        findViewById<View>(R.id.btnOptions).setOnClickListener { playing?.let { closePanel(); channelMenu(it) } }
    }

    private fun refreshNowLine(ch: LiveChannel) {
        lifecycleScope.launch {
            val now = EpgRepo.upcoming(ch.epgId).firstOrNull { it.start <= System.currentTimeMillis() }
            findViewById<TextView>(R.id.infoTitle).text = now?.title ?: ch.name
            findViewById<TextView>(R.id.infoNow).text = now?.let { "${Fmt.time(it.start)} – ${Fmt.time(it.stop)}" } ?: ""
        }
    }

    private fun openPanel() {
        val ch = playing ?: return
        panelOpen = true
        showInfo(ch)
        val more = findViewById<View>(R.id.infoMore)
        more.show(true)
        val tl = findViewById<TimelineBar>(R.id.timeline)
        val catchUp = CatchUp.available(ch)
        tl.show(catchUp)
        tl.reset(tsPosition())
        findViewById<View>(R.id.btnLive).show(tsStart > 0)
        fillRecent(ch)
        if (Prefs.animations) { more.alpha = 0f; more.animate().alpha(1f).setDuration(150).withLayer().start() }
        if (catchUp) {
            tl.requestFocus()
            lifecycleScope.launch {
                val now = System.currentTimeMillis()
                tl.earliest = now - 3 * 86400_000L
                tl.progs = if (ch.epgId.isEmpty()) emptyList()
                    else com.zapptv.epg.GuideStore.range(ch.epgId, now - 72 * 3600_000L, now + 4 * 3600_000L).map { TimelineBar.Prog(it.start, it.stop, it.title) }
                tl.invalidate()
            }
        } else findViewById<View>(if (tsStart > 0) R.id.btnLive else R.id.btnGuide).requestFocus()
        scheduleHide()
    }

    private fun closePanel() {
        if (!panelOpen) return
        panelOpen = false
        findViewById<View>(R.id.infoMore).show(false)
        currentFocus?.let { if (isInside(it, infoBar)) it.clearFocus() }
        if (infoBar.visibility == View.VISIBLE) scheduleHide()
    }

    /** Recently watched channels as cards next to the TV Guide / History buttons. */
    private fun fillRecent(cur: LiveChannel) {
        val row = findViewById<LinearLayout>(R.id.recentRow)
        lifecycleScope.launch {
            val list = Repo.db.live().recentList(pl.id, 7).filter { it.streamId != cur.streamId }.take(6)
            row.removeAllViews()
            for (c in list) {
                val v = layoutInflater.inflate(R.layout.item_recent_card, row, false)
                v.findViewById<ImageView>(R.id.logo).load(c.logo.ifEmpty { null }) { crossfade(false); size(300, 160); scale(coil.size.Scale.FIT); error(R.drawable.ic_tv) }
                val n = EpgRepo.cachedNow(c.epgId)
                v.findViewById<TextView>(R.id.name).text = c.name
                v.findViewById<TextView>(R.id.quality).apply { text = Prefs.quality(c.streamId); show(text.isNotEmpty()) }
                v.findViewById<ProgressBar>(R.id.prog).apply { show(n != null); progress = n?.let { EpgRepo.progress(it) } ?: 0 }
                v.setOnClickListener {
                    closePanel(); infoHide?.cancel()
                    play(c, if (cats.any { it.catId == c.categoryId }) c.categoryId else CAT_ALL)
                    showInfo(c)
                }
                row.addView(v)
            }
        }
    }

    // ------------------------------------------------------------------ full-screen TV Guide of the playing channel
    private class GItem(val head: String?, val day: Int, val start: Long = 0, val stop: Long = 0, val title: String = "", val desc: String = "")
    private var gItems: List<GItem> = emptyList()
    private var gDays: List<Pair<Int, String>> = emptyList()
    private var gDay = 0
    private var gChannel: LiveChannel? = null
    private val gAdapter = GuideAdapter()
    private val gDayAdapter = GuideDayAdapter()

    private fun dayKey(ms: Long): Int { val c = java.util.Calendar.getInstance(); c.timeInMillis = ms; return c.get(java.util.Calendar.YEAR) * 1000 + c.get(java.util.Calendar.DAY_OF_YEAR) }

    private fun setupGuide() {
        val list = findViewById<RecyclerView>(R.id.guideList)
        list.layoutManager = CenterLayoutManager(this); list.adapter = gAdapter; list.itemAnimator = null; list.setItemViewCacheSize(20)
        val days = findViewById<RecyclerView>(R.id.guideDays)
        days.layoutManager = LinearLayoutManager(this); days.adapter = gDayAdapter; days.itemAnimator = null
        val right = findViewById<View>(R.id.guideRight); val hole = findViewById<View>(R.id.guideHole)
        right.addOnLayoutChangeListener { _, l, _, r, _, _, _, _, _ ->
            val want = (r - l) * 9 / 16
            if (want > 0 && hole.layoutParams.height != want) hole.post { hole.layoutParams = hole.layoutParams.apply { height = want } }
        }
        hole.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> if (mode == GUIDE) placePlayer(hole) }
    }

    private fun openGuide(ch: LiveChannel) {
        gChannel = ch
        val catchUp = CatchUp.available(ch)
        findViewById<TextView>(R.id.guideChannel).text = "${ch.num}   ${ch.name}"
        findViewById<TextView>(R.id.guideHint).text = if (catchUp) "Past programmes play from the start  •  ▶ OK to watch" else "TV Guide"
        findViewById<ImageView>(R.id.guideLogo).load(ch.logo.ifEmpty { null }) { size(132, 88); scale(coil.size.Scale.FIT); error(R.drawable.ic_tv) }
        lifecycleScope.launch {
            val now = System.currentTimeMillis()
            data class P(val start: Long, val stop: Long, val title: String, val desc: String)
            var progs = if (ch.epgId.isEmpty()) emptyList()
                else com.zapptv.epg.GuideStore.range(ch.epgId, now - (if (catchUp) 72 else 4) * 3600_000L, now + 72 * 3600_000L).map { P(it.start, it.stop, it.title, it.descr) }
            if (catchUp && progs.none { it.stop <= now }) {
                val past = CatchUp.programmes(pl, ch).map { P(it.start, it.stop, it.title, it.desc) }
                progs = (past + progs).distinctBy { it.start }.sortedBy { it.start }
            }
            if (progs.isEmpty()) { toast(if (ch.epgId.isEmpty()) "No TV Guide for this channel – link one in Options" else "No programmes in the guide for ${ch.name}"); return@launch }
            val today = dayKey(now)
            val cal = java.util.Calendar.getInstance()
            fun label(ms: Long): String {
                val k = dayKey(ms)
                cal.timeInMillis = now; cal.add(java.util.Calendar.DAY_OF_YEAR, -1); val y = dayKey(cal.timeInMillis)
                cal.timeInMillis = now; cal.add(java.util.Calendar.DAY_OF_YEAR, 1); val t = dayKey(cal.timeInMillis)
                return when (k) { today -> "Today"; y -> "Yesterday"; t -> "Tomorrow"; else -> Fmt.day(ms) }
            }
            val items = ArrayList<GItem>(); val days = ArrayList<Pair<Int, String>>()
            var last = -1
            for (p in progs) {
                val k = dayKey(p.start)
                if (k != last) {
                    last = k; items.add(GItem(label(p.start), k))
                    days.add(k to java.text.SimpleDateFormat("EEE\nd MMM", java.util.Locale.getDefault()).format(java.util.Date(p.start)))
                }
                items.add(GItem(null, k, p.start, p.stop, p.title, p.desc))
            }
            gItems = items; gDays = days
            gAdapter.notifyDataSetChanged(); gDayAdapter.notifyDataSetChanged()
            setMode(GUIDE)
            val at = tsPosition()
            val idx = items.indexOfFirst { it.head == null && it.start <= at && it.stop > at }.takeIf { it >= 0 }
                ?: items.indexOfFirst { it.head == null && it.start > at }.takeIf { it >= 0 } ?: items.lastIndex
            focusGuideRow(idx)
        }
    }

    private fun focusGuideRow(i: Int) {
        val list = findViewById<RecyclerView>(R.id.guideList)
        (list.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(i, list.height / 2 - dp(29))
        list.post { list.findViewHolderForAdapterPosition(i)?.itemView?.requestFocus() ?: list.postDelayed({ list.findViewHolderForAdapterPosition(i)?.itemView?.requestFocus() }, 80) }
    }

    private fun showGuideItem(g: GItem) {
        val now = System.currentTimeMillis()
        val catchUp = gChannel?.let { CatchUp.available(it) } == true
        findViewById<TextView>(R.id.guideTitle).text = g.title
        findViewById<TextView>(R.id.guideTime).text = "${Fmt.dayTime(g.start)} – ${Fmt.time(g.stop)}   •   ${(g.stop - g.start) / 60000} min"
        findViewById<TextView>(R.id.guideDesc).text = g.desc.ifEmpty { "No description." }
        val st = findViewById<TextView>(R.id.guideState)
        when {
            g.start <= now && g.stop > now -> { st.text = "●  LIVE NOW" + if (catchUp) "   •   OK: watch from the start" else ""; st.setBackgroundResource(R.drawable.live_badge) }
            g.stop <= now && catchUp -> { st.text = "▶  OK to watch"; st.setBackgroundResource(R.drawable.archive_badge) }
            g.stop <= now -> { st.text = "Ended"; st.setBackgroundResource(R.drawable.quality_badge) }
            else -> {
                val m = (g.start - now) / 60000
                st.text = "Starts in " + if (m >= 60) "${m / 60} h ${m % 60} min" else "$m min"; st.setBackgroundResource(R.drawable.quality_badge)
            }
        }
        if (g.day != gDay) {
            val old = gDays.indexOfFirst { it.first == gDay }; gDay = g.day
            if (old >= 0) gDayAdapter.notifyItemChanged(old)
            gDays.indexOfFirst { it.first == gDay }.let { if (it >= 0) { gDayAdapter.notifyItemChanged(it); findViewById<RecyclerView>(R.id.guideDays).scrollToPosition(it) } }
        }
    }

    private fun pickGuideItem(g: GItem) {
        val ch = gChannel ?: return
        val now = System.currentTimeMillis()
        val catchUp = CatchUp.available(ch)
        when {
            g.start <= now && g.stop > now -> {
                if (catchUp) playCatchUp(ch, g.title, g.start, ((g.stop - g.start) / 60000).toInt() + 5)
                else { if (ch.streamId != playing?.streamId || tsStart > 0) play(ch, playCat); setMode(FULL) }
            }
            g.stop <= now && catchUp -> playCatchUp(ch, g.title, g.start, ((g.stop - g.start) / 60000).toInt() + 5)
            g.stop <= now -> toast("This channel has no catch-up – past programmes cannot be played")
            else -> toast("${g.title} starts at ${Fmt.time(g.start)}")
        }
    }

    inner class GuideAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemViewType(position: Int) = if (gItems[position].head != null) 0 else 1
        override fun getItemCount() = gItems.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val v = LayoutInflater.from(parent.context).inflate(if (viewType == 0) R.layout.item_guide_head else R.layout.item_guide_prog, parent, false)
            val vh = object : RecyclerView.ViewHolder(v) {}
            if (viewType == 1) {
                v.setOnFocusChangeListener { _, has -> if (has) gItems.getOrNull(vh.bindingAdapterPosition)?.let { showGuideItem(it) } }
                v.setOnClickListener { gItems.getOrNull(vh.bindingAdapterPosition)?.let { pickGuideItem(it) } }
                v.setOnKeyListener { _, k, e ->
                    if (e.action == KeyEvent.ACTION_DOWN && k == KeyEvent.KEYCODE_DPAD_RIGHT) {
                        val days = findViewById<RecyclerView>(R.id.guideDays)
                        val i = gDays.indexOfFirst { it.first == gDay }.coerceAtLeast(0)
                        days.findViewHolderForAdapterPosition(i)?.itemView?.requestFocus(); true
                    } else if (e.action == KeyEvent.ACTION_DOWN && k == KeyEvent.KEYCODE_DPAD_UP && vh.bindingAdapterPosition <= 1) true
                    else false
                }
            }
            return vh
        }
        override fun onBindViewHolder(h: RecyclerView.ViewHolder, pos: Int) {
            val g = gItems[pos]
            if (g.head != null) { (h.itemView as TextView).text = g.head; return }
            val now = System.currentTimeMillis()
            val v = h.itemView
            val live = g.start <= now && g.stop > now
            val catchUp = gChannel?.let { CatchUp.available(it) } == true
            v.findViewById<TextView>(R.id.time).text = Fmt.time(g.start)
            v.findViewById<TextView>(R.id.title).text = g.title
            v.findViewById<View>(R.id.live).show(live)
            v.findViewById<View>(R.id.play).show(catchUp && g.start <= now)
            v.alpha = if (g.stop <= now && !catchUp) 0.55f else 1f
            v.isActivated = tsStart > 0 && tsPosition() in g.start until g.stop
        }
    }

    inner class GuideDayAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount() = gDays.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_guide_day, parent, false)
            val vh = object : RecyclerView.ViewHolder(v) {}
            // choosing a day jumps the programme list to it
            v.setOnFocusChangeListener { _, has ->
                if (!has) return@setOnFocusChangeListener
                val d = gDays.getOrNull(vh.bindingAdapterPosition) ?: return@setOnFocusChangeListener
                val i = gItems.indexOfFirst { it.head != null && it.day == d.first }
                if (i >= 0) {
                    val list = findViewById<RecyclerView>(R.id.guideList)
                    (list.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(i, 0)
                    gItems.getOrNull(i + 1)?.let { showGuideItem(it) }
                }
            }
            val goList = {
                val d = gDays.getOrNull(vh.bindingAdapterPosition)
                val i = gItems.indexOfFirst { it.head == null && it.day == d?.first }
                if (i >= 0) focusGuideRow(i)
            }
            v.setOnClickListener { goList() }
            v.setOnKeyListener { _, k, e -> if (e.action == KeyEvent.ACTION_DOWN && k == KeyEvent.KEYCODE_DPAD_LEFT) { goList(); true } else false }
            return vh
        }
        override fun onBindViewHolder(h: RecyclerView.ViewHolder, pos: Int) {
            (h.itemView as TextView).text = gDays[pos].second
            h.itemView.isActivated = gDays[pos].first == gDay
        }
    }

    /** Channels you watched recently – pick one to switch straight to it. */
    private fun historyList() {
        lifecycleScope.launch {
            val list = Repo.db.live().recentList(pl.id, 6)
            if (list.isEmpty()) { toast("No channels watched yet"); return@launch }
            val rows = list.map { c ->
                val now = EpgRepo.cachedNow(c.epgId)
                Dialogs.Row("${c.num}   ${c.name}", now?.title ?: catName(c.categoryId), if (c.streamId == playing?.streamId) "Watching" else "",
                    Dialogs.BADGE_PRIMARY, logo = c.logo)
            }
            closePanel()
            Dialogs.rich(this@LiveActivity, "History", rows, if (list.size > 1 && list[0].streamId == playing?.streamId) 1 else 0) { i ->
                val c = list[i]
                if (c.streamId != playing?.streamId) play(c, if (cats.any { it.catId == c.categoryId }) c.categoryId else CAT_ALL)
                showInfo(c)
            }
        }
    }

    /** Jump back to the channel watched before this one. */
    private fun previousChannel() {
        lifecycleScope.launch {
            val prev = Repo.db.live().recentList(pl.id, 2).firstOrNull { it.streamId != playing?.streamId } ?: return@launch
            play(prev, if (cats.any { it.catId == prev.categoryId }) prev.categoryId else CAT_ALL)
            showInfo(prev)
        }
    }

    /** long press OK on a channel: the Favourites card (the full channel menu one press away) */
    private fun favCard(ch: LiveChannel) {
        if (!::pl.isInitialized) return
        FavSheet.show(this, pl.id, Kind.LIVE, ch.streamId, ch.name, ch.logo, listOf("More Options" to { channelMenu(ch) })) { now ->
            if (now) favIds.add(ch.streamId) else favIds.remove(ch.streamId)
            chAdapter.notifyItemRangeChanged(0, chAdapter.itemCount, "fav")
            // in ★ Favourites the list follows at once
            if (!now && browseCat == CAT_FAV && !searching) chAdapter.refresh()
        }
    }

    // ------------------------------------------------------------------ channel menu
    private fun channelMenu(ch: LiveChannel) {
        val isFav = ch.streamId in favIds
        val acts = ArrayList<Pair<String, () -> Unit>>()
        if (CatchUp.available(ch)) {
            acts.add("Start Programme from the Beginning" to { startFromBeginning(ch) })
            acts.add("Past Programmes (Catch-Up)" to { catchUpList(ch) })
            acts.add("Rewind Live TV" to { rewindLive(ch) })
        }
        acts.add((if (isFav) "Remove from Favourites" else "Add to Favourites") to {
            lifecycleScope.launch {
                if (isFav) { Repo.db.user().removeFav(pl.id, Kind.LIVE, ch.streamId); favIds.remove(ch.streamId) }
                else { Repo.db.user().addFav(Favorite(pl.id, Kind.LIVE, ch.streamId, ch.name, ch.logo, System.currentTimeMillis())); favIds.add(ch.streamId) }
                chAdapter.notifyItemRangeChanged(0, chAdapter.itemCount, "fav")
                toast(if (isFav) "Removed from favourites" else "Added to favourites")
            }; Unit
        })
        acts.add("Audio Track" to { TrackUi.audio(this) })
        acts.add("Subtitles" to { TrackUi.subtitles(this) })
        acts.add("Aspect Ratio" to {
            Dialogs.choose(this, "Aspect Ratio", listOf("Fit (original)", "Stretch to screen", "Zoom / crop"), Prefs.aspectMode) { Prefs.aspectMode = it; applyAspect() }
        })
        acts.add("Reload Stream" to { playing?.let { PlayerHub.stop(); play(it, playCat) }; Unit })
        acts.add("Set TV Guide Channel" to { EpgPicker.pick(this, pl, ch) { updateEpgPanel(ch); chAdapter.notifyItemRangeChanged(0, chAdapter.itemCount) } })
        acts.add("Remove TV Guide Link" to {
            lifecycleScope.launch {
                Repo.db.user().putOverride(com.zapptv.data.EpgOverride(pl.id, ch.streamId, ""))
                Repo.db.live().setEpg(pl.id, ch.streamId, ""); toast("TV Guide link removed")
            }; Unit
        })
        acts.add("Hide This Channel" to {
            lifecycleScope.launch {
                Repo.db.user().addFav(Favorite(pl.id, Kind.HIDDEN_LIVE, ch.streamId, ch.name, ch.logo, System.currentTimeMillis()))
                chAdapter.refresh()
                toast("${ch.name} hidden (show it again in Settings → Live TV)")
            }; Unit
        })
        // every option on one page, as tiles with an icon and a short name
        val look = mapOf(
            "Start Programme from the Beginning" to ("From the Start" to R.drawable.ic_opt_start),
            "Past Programmes (Catch-Up)" to ("Catch-Up" to R.drawable.ic_opt_history),
            "Rewind Live TV" to ("Rewind Live" to R.drawable.ic_opt_rewind),
            "Add to Favourites" to ("Add to Favourites" to R.drawable.ic_star),
            "Remove from Favourites" to ("Remove Favourite" to R.drawable.ic_star_outline),
            "Audio Track" to ("Audio" to R.drawable.ic_opt_audio),
            "Subtitles" to ("Subtitles" to R.drawable.ic_opt_subs),
            "Aspect Ratio" to ("Aspect Ratio" to R.drawable.ic_opt_aspect),
            "Reload Stream" to ("Reload Stream" to R.drawable.ic_upd_all),
            "Set TV Guide Channel" to ("Set TV Guide" to R.drawable.ic_upd_guide),
            "Remove TV Guide Link" to ("Remove Guide Link" to R.drawable.ic_opt_linkoff),
            "Hide This Channel" to ("Hide Channel" to R.drawable.ic_opt_hide))
        val items = acts.map { (label, act) -> val l = look[label]; OptionGrid.Item(l?.first ?: label, l?.second ?: R.drawable.ic_tv, act) }
        val now = EpgRepo.cachedNow(ch.epgId)?.title
        OptionGrid.show(this, ch.name, now?.let { "Now: $it" }, ch.logo, items)
    }

    // ------------------------------------------------------------------ catch-up / replay
    // Replays play right here (same screen, same timeline); BACK no longer restarts a new stream.
    private var tsStart = 0L
    private var tsTitle = ""
    private var tsJob: Job? = null

    private fun tsPosition(): Long = if (tsStart > 0) tsStart + PlayerHub.player().currentPosition.coerceAtLeast(0) else System.currentTimeMillis()

    private fun playCatchUp(ch: LiveChannel, title: String, startMs: Long, minutes: Int) {
        if (ch.streamId != playing?.streamId) {
            playing = ch
            playCat = if (cats.any { it.catId == ch.categoryId }) ch.categoryId else playCat
            chAdapter.notifyItemRangeChanged(0, chAdapter.itemCount, "playing")
            updateEpgPanel(ch)
        }
        tsStart = startMs; tsTitle = title
        // ask for everything from the start point up to now, so you can keep watching until you catch up with live
        val dur = maxOf(minutes, ((System.currentTimeMillis() - startMs) / 60_000L).toInt() + 10)
        PlayerHub.playVod(CatchUp.url(pl, ch, startMs, dur), "${ch.name}  •  $title", 0)
        if (mode != FULL) setMode(FULL) else showInfo(ch)
        tsJob?.cancel()
        tsJob = lifecycleScope.launch {
            val chip = findViewById<TextView>(R.id.tsChip)
            chip.show(true)
            while (tsStart > 0) {
                val back = (System.currentTimeMillis() - tsPosition()) / 60_000L
                chip.text = "REPLAY   ${Fmt.time(tsPosition())}   •   −${if (back >= 60) "${back / 60}h ${back % 60}m" else "$back min"}" +
                    if (!PlayerHub.player().playWhenReady) "   •   PAUSED" else ""
                delay(1000)
            }
        }
    }

    private fun stopTimeshiftUi() {
        tsStart = 0; tsTitle = ""; tsJob?.cancel()
        findViewById<View>(R.id.tsChip).show(false)
    }

    /** Back to the live picture of the channel you are replaying. */
    private fun goLive() {
        val ch = playing ?: return
        stopTimeshiftUi()
        PlayerHub.playLive(Repo.liveUrl(pl, ch), ch.name, ch.logo)
        showInfo(ch)
    }

    private fun startFromBeginning(ch: LiveChannel) {
        lifecycleScope.launch {
            val now = System.currentTimeMillis()
            val cur = EpgRepo.upcoming(ch.epgId).firstOrNull { it.start <= now && it.stop > now }
                ?: CatchUp.programmes(pl, ch).firstOrNull { it.start <= now && it.stop > now }?.let {
                    com.zapptv.data.EpgProgramme("", it.start, it.stop, it.title, it.desc)
                }
            if (cur == null) { toast("No programme information – use Rewind live TV instead"); return@launch }
            val minutes = ((cur.stop - cur.start) / 60000).toInt() + 5
            playCatchUp(ch, cur.title, cur.start, minutes)
        }
    }

    private fun catchUpList(ch: LiveChannel) {
        lifecycleScope.launch {
            toast("Loading recordings…")
            val list = CatchUp.programmes(pl, ch)
            if (list.isEmpty()) { toast("No recordings available for ${ch.name}"); return@launch }
            val labels = list.map { p -> "${Fmt.day(p.start)}   ${Fmt.time(p.start)}–${Fmt.time(p.stop)}    ${p.title}" }
            Dialogs.choose(this@LiveActivity, "${ch.name} – catch-up", labels) { i ->
                val p = list[i]
                playCatchUp(ch, p.title, p.start, ((p.stop - p.start) / 60000).toInt() + 5)
            }
        }
    }

    private fun rewindLive(ch: LiveChannel) {
        val opts = listOf(15, 30, 60, 120, 180)
        Dialogs.choose(this, "Rewind ${ch.name}", opts.map { if (it < 60) "⏪   $it minutes back" else "⏪   ${it / 60} hour${if (it > 60) "s" else ""} back" }) { i ->
            val m = opts[i]
            playCatchUp(ch, "from $m min ago", System.currentTimeMillis() - m * 60_000L, m + 5)
        }
    }

    private fun isInside(v: View, parent: View): Boolean {
        var p: android.view.ViewParent? = v.parent
        while (p != null) { if (p === parent) return true; p = p.parent }
        return false
    }

    /** Moves the focus to the folder you are browsing (never to a random one). */
    /** Keeps the folder you are in in the middle of the folder list (always the same place after LEFT / BACK). */
    private fun showFolderInList(id: String) {
        val i = cats.indexOfFirst { it.catId == id }
        if (i < 0) return
        val center = Runnable {
            val lm = catsView.layoutManager as LinearLayoutManager
            val rowH = lm.findViewByPosition(i)?.height?.takeIf { it > 0 } ?: catsView.getChildAt(0)?.height?.takeIf { it > 0 } ?: dp(52)
            lm.scrollToPositionWithOffset(i, alignedTop(catsView.height - catsView.paddingTop - catsView.paddingBottom, rowH))
        }
        // once now and once after the menu has finished its layout (the list changes height when the header appears)
        catsView.post(center)
        catsView.postOnAnimation { catsView.post(center) }
    }

    /** Moves to the folder you are in – always shown in the middle of the folder list, without a visible jump. */
    private fun focusCurrentFolder() {
        // you asked for the folders: any automatic move to a channel stops and the folder column is open again
        focusJob?.cancel(); pendingFocusId = null; lockFolders(false)
        val wasHidden = catsView.visibility != View.VISIBLE
        if (wasHidden) {
            // full screen: the folder column slides in from the left and pushes the channel list along smoothly
            if (Prefs.animations) (panels as android.view.ViewGroup).layoutTransition = android.animation.LayoutTransition().apply {
                disableTransitionType(android.animation.LayoutTransition.APPEARING)
                disableTransitionType(android.animation.LayoutTransition.DISAPPEARING)
                disableTransitionType(android.animation.LayoutTransition.CHANGING)
                enableTransitionType(android.animation.LayoutTransition.CHANGE_APPEARING)
                setDuration(170)
                setInterpolator(android.animation.LayoutTransition.CHANGE_APPEARING, android.view.animation.DecelerateInterpolator(1.6f))
                setAnimateParentHierarchy(false)
            }
            catsView.alpha = 0f; catsView.visibility = View.VISIBLE
            panels.postDelayed({ (panels as android.view.ViewGroup).layoutTransition = null }, 260)
        }
        suppressCatFocusUntil = System.currentTimeMillis() + 500
        val i = cats.indexOfFirst { it.catId == browseCat }.coerceAtLeast(0)
        val lm = catsView.layoutManager as CenterLayoutManager
        val place = Runnable {
            val v = lm.findViewByPosition(i)
            if (v != null && !wasHidden && v.top >= 0 && v.bottom <= catsView.height) {
                // the folder is on screen (it is kept in the middle): select it; any last bit glides, never jumps
                lm.snapUntil = 0L; lm.holdUntil = 0L
                v.requestFocus()
            } else {
                lm.snapUntil = System.currentTimeMillis() + 400
                val rowH = v?.height?.takeIf { it > 0 } ?: catsView.getChildAt(0)?.height?.takeIf { it > 0 } ?: dp(52)
                lm.scrollToPositionWithOffset(i, alignedTop(catsView.height - catsView.paddingTop - catsView.paddingBottom, rowH))
                catsView.post { lm.holdUntil = System.currentTimeMillis() + 300; catsView.findViewHolderForAdapterPosition(i)?.itemView?.requestFocus() }
            }
            if (wasHidden) catsView.post { catsView.animate().alpha(1f).setDuration(150).withLayer().start() }
        }
        // a list that was hidden has no size yet: place the folder after it is laid out
        if (wasHidden || catsView.height == 0) catsView.post { catsView.post(place) } else place.run()
    }

    // ------------------------------------------------------------------ channel search
    private fun openSearch() {
        if (::pl.isInitialized) com.zapptv.data.SearchIndex.prepare(pl.id, live = true, movies = false, series = false)
        if (mode != BROWSE) setMode(BROWSE)
        searching = true
        findViewById<View>(R.id.searchBar).show(true)
        chView.adapter = searchAdapter
        searchAdapter.items = emptyList(); searchAdapter.notifyDataSetChanged()
        findViewById<TextView>(R.id.catTitle).text = "Search"
        findViewById<TextView>(R.id.catCount).text = ""
        val q = findViewById<android.widget.EditText>(R.id.liveQuery)
        q.setText("")
        q.requestFocus()
        q.post { (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).showSoftInput(q, 0) }
    }

    private fun closeSearch() {
        searching = false
        searchJob?.cancel()
        val q = findViewById<android.widget.EditText>(R.id.liveQuery)
        (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).hideSoftInputFromWindow(q.windowToken, 0)
        findViewById<View>(R.id.searchBar).show(false)
        chView.adapter = chAdapter
        findViewById<TextView>(R.id.catTitle).text = catName(browseCat).ifEmpty { "Live TV" }
        focusPlaying()
    }

    private fun runSearch(text: String) {
        searchJob?.cancel()
        val countV = findViewById<TextView>(R.id.searchCount)
        val key = Norm.searchKey(text)
        if (key.isEmpty()) { searchAdapter.items = emptyList(); searchAdapter.notifyDataSetChanged(); countV.text = ""; return }
        searchJob = lifecycleScope.launch {
            delay(250)
            val num = text.trim().toIntOrNull()
            val res = ArrayList<LiveChannel>()
            if (num != null) Repo.db.live().byNum(pl.id, num)?.let { res.add(it) }
            res.addAll(com.zapptv.data.SearchIndex.live(pl.id, key, 300).filter { r -> res.none { it.streamId == r.streamId } })
            searchAdapter.items = res
            searchAdapter.notifyDataSetChanged()
            countV.text = if (res.size >= 300) "300+" else "${res.size} found"
        }
    }

    inner class SearchAdapter : RecyclerView.Adapter<SearchAdapter.VH>() {
        var items: List<LiveChannel> = emptyList()
        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val num: TextView = v.findViewById(R.id.num); val logo: ImageView = v.findViewById(R.id.logo)
            val name: TextView = v.findViewById(R.id.name); val now: TextView = v.findViewById(R.id.now)
            val prog: ProgressBar = v.findViewById(R.id.prog)
        }
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = VH(LayoutInflater.from(parent.context).inflate(R.layout.item_channel, parent, false))
        override fun getItemCount() = items.size
        override fun onBindViewHolder(h: VH, pos: Int) {
            val ch = items[pos]
            h.num.text = ch.num.toString(); h.num.show(false); h.name.text = ch.name
            h.now.text = catName(ch.categoryId); h.prog.show(false)
            h.logo.load(ch.logo.ifEmpty { null }) { crossfade(false); size(116 * 2, 76 * 2); scale(coil.size.Scale.FIT); precision(coil.size.Precision.INEXACT); error(R.drawable.ic_tv) }
            h.itemView.findViewById<View>(R.id.playing)?.show(ch.streamId == playing?.streamId)
            h.itemView.setOnLongClickListener { favCard(ch); true }
            h.itemView.setOnClickListener {
                val ctx = if (cats.any { it.catId == ch.categoryId }) ch.categoryId else CAT_ALL
                if (ch.streamId != playing?.streamId) {
                    // first OK: it plays in the preview, the results stay (OK again for full screen)
                    val before = items.indexOfFirst { it.streamId == playing?.streamId }
                    play(ch, ctx)
                    if (before >= 0) notifyItemChanged(before)
                    notifyItemChanged(h.bindingAdapterPosition)
                    return@setOnClickListener
                }
                searching = false
                findViewById<View>(R.id.searchBar).show(false)
                chView.adapter = chAdapter
                if (ctx != CAT_ALL) selectCategory(ctx, focusList = false)
                if (playCat != ctx) play(ch, ctx)
                setMode(FULL)
            }
            h.itemView.setOnFocusChangeListener { _, has -> if (has) updateEpgPanel(ch) }
        }
    }

    /** Full programme list for one channel (next 24 hours). */
    private fun channelGuide(ch: LiveChannel) {
        if (ch.epgId.isEmpty()) { toast("No TV Guide for this channel"); return }
        lifecycleScope.launch {
            val now = System.currentTimeMillis()
            val list = com.zapptv.epg.GuideStore.range(ch.epgId, now, now + 24 * 3600_000L)
            if (list.isEmpty()) { toast("No programmes in the guide for ${ch.name}"); return@launch }
            val labels = list.map { p -> (if (p.start <= now) "▶ NOW  " else "") + "${Fmt.time(p.start)} – ${Fmt.time(p.stop)}   ${p.title}" }
            Dialogs.choose(this@LiveActivity, "${ch.name} – TV Guide", labels) { i ->
                val p = list[i]
                androidx.appcompat.app.AlertDialog.Builder(this@LiveActivity).setTitle(p.title)
                    .setMessage("${Fmt.dayTime(p.start)} – ${Fmt.time(p.stop)}\n\n${p.descr.ifEmpty { "No description." }}")
                    .setPositiveButton("Watch channel") { _, _ -> play(ch, browseCat); setMode(FULL) }
                    .setNegativeButton("Back", null).show()
            }
        }
    }

    // ------------------------------------------------------------------ adapters
    inner class CatAdapter : RecyclerView.Adapter<CatAdapter.VH>() {
        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val name: TextView = v.findViewById(R.id.name)
            val count: TextView = v.findViewById(R.id.count)
        }
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = VH(LayoutInflater.from(parent.context).inflate(R.layout.item_category, parent, false))
        override fun getItemCount() = cats.size
        override fun onBindViewHolder(h: VH, pos: Int, payloads: MutableList<Any>) {
            if (payloads.isNotEmpty()) { h.itemView.isActivated = cats[pos].catId == browseCat && !catsFocused; return }
            onBindViewHolder(h, pos)
        }
        override fun onBindViewHolder(h: VH, pos: Int) {
            val c = cats[pos]
            h.name.text = if (Prefs.lockAdult && Norm.isAdult(c.name)) "🔒 ${c.name}" else c.name
            h.count.text = if (c.cnt > 0) c.cnt.toString() else ""
            h.itemView.isActivated = c.catId == browseCat && !catsFocused
            h.itemView.setOnClickListener { catSelectJob?.cancel(); selectCategory(c.catId, focusList = true) }
            h.itemView.setOnFocusChangeListener { _, has ->
                if (!has) { catSelectJob?.cancel(); return@setOnFocusChangeListener }
                // only when YOU moved onto this folder with the arrows (focus arriving by itself never switches folders),
                // and then every time – also straight after opening the menu
                val now = System.currentTimeMillis()
                val yours = now - lastArrowAt < 600
                if (mode != FULL && yours && c.catId != browseCat && !isLocked(c)) {
                    catSelectJob?.cancel()
                    findViewById<TextView>(R.id.catTitle).text = c.name
                    catSelectJob = lifecycleScope.launch { delay(110); selectCategory(c.catId, focusList = false) }
                } else if (c.catId == browseCat) {
                    // back on the folder that is showing before the other one loaded: the header names it again
                    catSelectJob?.cancel(); setHeader(browseCat)
                }
            }
            h.itemView.setOnKeyListener { _, k, e ->
                val fast = holdStep(e, k)
                if (fast != 0) { jumpTo(catsView, (h.bindingAdapterPosition + fast).coerceIn(0, maxOf(0, cats.size - 1))); true }
                else if (e.action == KeyEvent.ACTION_DOWN && k == KeyEvent.KEYCODE_DPAD_UP && h.bindingAdapterPosition == 0 && mode == BROWSE) {
                    findViewById<View>(R.id.liveSearchBtn).requestFocus(); true
                } else if (e.action == KeyEvent.ACTION_DOWN && k == KeyEvent.KEYCODE_DPAD_RIGHT) {
                    catSelectJob?.cancel()
                    if (c.catId != browseCat) selectCategory(c.catId, focusList = true)
                    else lifecycleScope.launch { val p = positionOf(playing, browseCat); focusChannelAt(if (p >= 0) p else firstVisible(), keepStill = true) }
                    true
                } else false
            }
        }
    }

    /** Holding UP / DOWN: after 2 s the list moves 3 rows per step, after 4 s 8 rows – to reach the bottom folders quickly. */
    private fun holdStep(e: KeyEvent, k: Int): Int {
        if (e.action != KeyEvent.ACTION_DOWN || e.repeatCount == 0) return 0
        val dir = when (k) { KeyEvent.KEYCODE_DPAD_DOWN -> 1; KeyEvent.KEYCODE_DPAD_UP -> -1; else -> return 0 }
        val held = e.eventTime - e.downTime
        return when { held > 4000 -> 8 * dir; held > 2000 -> 3 * dir; else -> 0 }
    }

    /** Moves the highlight several rows at once, but never past the rows already on screen,
     *  so the selected row is never thrown away while you hold the button. */
    private fun jumpTo(rv: RecyclerView, target: Int) {
        val lm = rv.layoutManager as LinearLayoutManager
        val cur = rv.focusedChild ?: return
        val from = rv.getChildAdapterPosition(cur)
        if (from == RecyclerView.NO_POSITION) return
        if (rv === catsView) (lm as? CenterLayoutManager)?.makeRoom()
        val to = if (target > from) minOf(target, lm.findLastVisibleItemPosition()) else maxOf(target, lm.findFirstVisibleItemPosition())
        if (to == RecyclerView.NO_POSITION || to == from) return
        // folders: 3 rows per step still glide; only the very fast steps (8 rows) jump
        if (rv !== catsView || kotlin.math.abs(target - from) > 3) (lm as? CenterLayoutManager)?.snapUntil = System.currentTimeMillis() + 250
        rv.findViewHolderForAdapterPosition(to)?.itemView?.requestFocus()
    }

    private fun firstVisible(): Int = (chView.layoutManager as LinearLayoutManager).findFirstVisibleItemPosition().coerceAtLeast(0)

    inner class ChannelAdapter : PagingDataAdapter<LiveChannel, ChannelAdapter.VH>(CH_DIFF) {
        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val num: TextView = v.findViewById(R.id.num)
            val logo: ImageView = v.findViewById(R.id.logo)
            val name: TextView = v.findViewById(R.id.name)
            val now: TextView = v.findViewById(R.id.now)
            val prog: ProgressBar = v.findViewById(R.id.prog)
            val fav: View = v.findViewById(R.id.fav)
            val on: View = v.findViewById(R.id.playing)
            val archive: View = v.findViewById(R.id.archive)
            var job: Job? = null
        }
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val vh = VH(LayoutInflater.from(parent.context).inflate(R.layout.item_channel, parent, false))
            vh.itemView.setOnClickListener {
                val ch = vh.itemView.getTag(R.id.name) as? LiveChannel ?: return@setOnClickListener
                when {
                    mode == OVERLAY -> { if (ch.streamId != playing?.streamId) { playPos = vh.bindingAdapterPosition; playPosCat = submittedCat; play(ch, browseCat) }; setMode(FULL) }
                    ch.streamId == playing?.streamId -> setMode(FULL)
                    else -> { playPos = vh.bindingAdapterPosition; playPosCat = submittedCat; play(ch, browseCat); if (Prefs.clickFullscreen) setMode(FULL) }
                }
            }
            vh.itemView.setOnFocusChangeListener { _, has ->
                if (has) (vh.itemView.getTag(R.id.name) as? LiveChannel)?.let { if (mode == BROWSE) updateEpgPanel(it) }
            }
            vh.itemView.setOnLongClickListener { (vh.itemView.getTag(R.id.name) as? LiveChannel)?.let { favCard(it) }; true }
            vh.itemView.setOnKeyListener { _, k, e ->
                if (e.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                val pos = vh.bindingAdapterPosition
                val fast = holdStep(e, k)
                when {
                    fast != 0 -> { jumpTo(chView, (pos + fast).coerceIn(0, maxOf(0, (chView.adapter?.itemCount ?: 1) - 1))); true }
                    k == KeyEvent.KEYCODE_DPAD_LEFT && !searching -> { focusCurrentFolder(); true }
                    k == KeyEvent.KEYCODE_DPAD_UP && pos == 0 -> { if (mode == BROWSE && !searching) findViewById<View>(R.id.liveSearchBtn).requestFocus(); true }
                    k == KeyEvent.KEYCODE_DPAD_DOWN && pos == chAdapter.itemCount - 1 -> true
                    else -> false
                }
            }
            return vh
        }

        override fun onBindViewHolder(h: VH, pos: Int, payloads: MutableList<Any>) {
            val ch = getItem(pos)
            if (ch != null && ch.streamId == playing?.streamId) { playPos = pos; playPosCat = submittedCat }
            if (payloads.isNotEmpty() && ch != null) {
                if (pendingFocusId == ch.streamId && listReady(submittedCat ?: "")) h.itemView.post { if ((h.itemView.getTag(R.id.name) as? LiveChannel)?.streamId == pendingFocusId) landOn(h.itemView) }
                h.num.show(false)
                h.on.show(ch.streamId == playing?.streamId)
                h.fav.show(ch.streamId in favIds)
                return
            }
            onBindViewHolder(h, pos)
        }

        override fun onBindViewHolder(h: VH, pos: Int) {
            val ch = getItem(pos)
            h.itemView.setTag(R.id.name, ch)
            h.job?.cancel()
            if (ch == null) {
                h.num.text = ""; h.name.text = "…"; h.now.text = ""; h.prog.progress = 0; h.logo.setImageDrawable(null)
                h.fav.show(false); h.on.show(false)
                return
            }
            h.num.text = ch.num.toString()
            h.num.show(false)
            h.name.text = ch.name
            h.archive.show(CatchUp.available(ch))
            h.fav.show(ch.streamId in favIds)
            h.on.show(ch.streamId == playing?.streamId)
            h.logo.load(ch.logo.ifEmpty { null }) { crossfade(false); size(116 * 2, 76 * 2); scale(coil.size.Scale.FIT); precision(coil.size.Precision.INEXACT); error(R.drawable.ic_tv) }
            val cached = EpgRepo.cachedNow(ch.epgId)
            // every row has the same shape: a channel without a guide shows a quiet line and an empty time bar
            h.prog.show(true)
            if (cached != null) { h.now.alpha = 1f; h.now.text = cached.title; h.prog.progress = EpgRepo.progress(cached) }
            else {
                h.prog.progress = 0
                h.now.alpha = 0.55f
                h.now.text = ""       // no guide: nothing written, just the empty time bar
                if (ch.epgId.isNotEmpty()) h.job = lifecycleScope.launch {
                    delay(90)   // rows that fly past while scrolling fast are not looked up: every frame stays light
                    val n = EpgRepo.upcoming(ch.epgId).firstOrNull { it.start <= System.currentTimeMillis() }
                    if (h.itemView.getTag(R.id.name) !== ch) return@launch
                    if (n != null) { h.now.alpha = 1f; h.now.text = n.title; h.prog.progress = EpgRepo.progress(n) }
                    else h.now.text = ""
                }
            }
            if (ch.streamId == playing?.streamId) { playPos = pos; playPosCat = submittedCat }
            if (pendingFocusId == ch.streamId && listReady(submittedCat ?: ""))
                h.itemView.post { if ((h.itemView.getTag(R.id.name) as? LiveChannel)?.streamId == pendingFocusId) landOn(h.itemView) }
        }
    }
}

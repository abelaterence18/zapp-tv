package com.zapptv.ui

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.zapptv.R
import com.zapptv.backup.AppUpdater
import com.zapptv.core.Prefs
import com.zapptv.data.History
import com.zapptv.data.Importer
import com.zapptv.data.Kind
import com.zapptv.data.Repo
import com.zapptv.data.Scheduler
import com.zapptv.epg.EpgImporter
import com.zapptv.football.Football
import com.zapptv.player.PlayerHub
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

class HomeActivity : BaseActivity() {
    companion object { @Volatile private var startupChecked = false }
    override val uiState: String get() = com.zapptv.sync.UiState.HOME
    private val lite = Prefs.liteMode   // fixed for this screen; a change applies after restarting Zapp
    // heavy pictures (4K, 50/60 fps) or a box that stutters on the card: the box draws the video itself (as in low-end mode)
    private var surfacePreview = false
    private val homePv get() = if (lite || surfacePreview) R.id.homePlayerLite else R.id.homePlayer
    private fun showPreviewView() {
        val s = lite || surfacePreview
        findViewById<View>(R.id.homePlayer).visibility = if (s) View.GONE else View.VISIBLE
        findViewById<View>(R.id.homePlayerLite).visibility = if (s) View.VISIBLE else View.GONE
    }
    /** watches the card's picture: the moment it is heavy or stutters, it moves to the box's own video layer (fluid) */
    private val previewGuard = object : Runnable {
        override fun run() {
            if (!leaving && !lite && !surfacePreview && PlayerHub.current != null && (PlayerHub.heavyVideo || PlayerHub.struggling())) {
                // 4K: opened again on the new layer (behind the dimmed last picture); its running decoder would stand still there
                val again = PlayerHub.ultraHd
                val last = if (again) dimmedPicture() else null
                findViewById<androidx.media3.ui.PlayerView>(R.id.homePlayer).player = null
                surfacePreview = true; showPreviewView()
                if (again) { coverUntilPicture(last); PlayerHub.attachFresh(findViewById(R.id.homePlayerLite), fresh = true) }
                else PlayerHub.attach(findViewById(R.id.homePlayerLite))
            }
            if (!surfacePreview && !lite) status.postDelayed(this, 1500)
        }
    }
    private lateinit var plName: TextView
    private lateinit var plInfo: TextView
    private lateinit var status: TextView
    private val continueAdapter = ContinueAdapter()
    private var lastFinish = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_home)
        plName = findViewById(R.id.plName)
        plInfo = findViewById(R.id.plInfo)
        status = findViewById(R.id.statusLine)

        findViewById<View>(R.id.tileLive).setOnClickListener { openLive() }
        // Live preview renders in a TextureView, so it is truly clipped to the rounded card: nothing can leak past the frame
        findViewById<View>(R.id.liveClip).apply {
            val r = 19f * resources.displayMetrics.density
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(v: View, o: android.graphics.Outline) { o.setRoundRect(0, 0, v.width, v.height, r) }
            }
            clipToOutline = true
        }
        // low-end mode: video drawn by the box itself (square corners), no card animations
        if (lite) {
            findViewById<View>(R.id.homePlayer).visibility = View.GONE
            findViewById<View>(R.id.homePlayerLite).visibility = View.VISIBLE
        }
        // Movies / Series cards: a soft lift drawn by the render thread from a cached image of the card
        // (no shadow recalculation, no redraw of the posters per frame) – fluid even on slow boxes
        for (id in intArrayOf(R.id.tileMovies, R.id.tileSeries)) {
            val card = findViewById<View>(id)
            card.stateListAnimator = null
            card.setOnFocusChangeListener { v, has ->
                if (lite) return@setOnFocusChangeListener
                v.animate().cancel()
                v.animate().scaleX(if (has) 1.035f else 1f).scaleY(if (has) 1.035f else 1f)
                    .setDuration(if (has) 180L else 150L).setInterpolator(android.view.animation.DecelerateInterpolator(1.5f))
                    .withLayer().start()
            }
        }
        findViewById<View>(R.id.tileMovies).setOnClickListener { startActivity(Intent(this, VodActivity::class.java).putExtra("kind", Kind.MOVIE)) }
        findViewById<View>(R.id.tileSeries).setOnClickListener { startActivity(Intent(this, VodActivity::class.java).putExtra("kind", Kind.SERIES)) }
        findViewById<View>(R.id.footballBtn).setOnClickListener { startActivity(Intent(this, FootballActivity::class.java)) }
        findViewById<View>(R.id.searchBtn).setOnClickListener { startActivity(Intent(this, SearchActivity::class.java)) }
        setupCard(R.id.tileMovies, "Movies", R.drawable.ic_movie)
        setupCard(R.id.tileSeries, "Series", R.drawable.ic_series)
        // rounded clipping for the live preview and poster cards
        for (id in intArrayOf(R.id.tileMovies, R.id.tileSeries)) findViewById<View>(id).findViewById<View>(R.id.clip).apply { outlineProvider = android.view.ViewOutlineProvider.BACKGROUND; clipToOutline = true }
        findViewById<View>(R.id.settingsBtn).setOnClickListener { startActivity(Intent(this, SettingsActivity::class.java)) }
        findViewById<View>(R.id.refreshBtn).setOnClickListener { refreshMenu() }
        findViewById<View>(R.id.accountBtn).setOnClickListener { switchPlaylist() }
        findViewById<View>(R.id.exitBtn).setOnClickListener { AppExit.quit(this) }
        findViewById<View>(R.id.netBadge).setOnClickListener { SpeedTestUi.show(this) }
        findViewById<View>(R.id.updateBtn).setOnClickListener { pendingRelease?.let { r -> UpdateUi.install(this, r) } }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (true) {
                    val vpn = com.zapptv.core.NetInfo.isVpn(this@HomeActivity)
                    findViewById<ImageView>(R.id.netIcon).apply {
                        setImageResource(if (vpn) R.drawable.ic_shield else R.drawable.ic_speed)
                        setColorFilter(if (vpn) 0xFF4CD964.toInt() else 0xFFFFFFFF.toInt())
                    }
                    findViewById<TextView>(R.id.netTitle).text = if (vpn) "VPN On" else "VPN Off"
                    findViewById<TextView>(R.id.netSub).text = "Test Speed"
                    kotlinx.coroutines.delay(4000)
                }
            }
        }

        findViewById<View>(R.id.tileLive).requestFocus()
        // reopen straight on the channel you watched last (back returns here)
        if (savedInstanceState == null && intent.getBooleanExtra("resumeLive", false) && Prefs.resumeLastChannel && Prefs.lastChannel.isNotEmpty()) {
            pendingAutoLive = true; launchingLive = true
            startActivity(Intent(this, LiveActivity::class.java).putExtra("streamId", Prefs.lastChannel)
                .putExtra("playCat", Prefs.lastCat).putExtra("full", true))
        }
        if (Prefs.animations) introAnimation()

        // the refresh button shows the update's percentage (playlists, TV Guide or both)
        val ring = UpdateRing(findViewById(R.id.refreshBtn), attrColor(R.attr.zAccent), R.drawable.ic_refresh)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { while (true) { com.zapptv.sync.Updates.poll(this@HomeActivity); kotlinx.coroutines.delay(700) } }
                com.zapptv.sync.UpdatePlan.state.collect { ring.update(it) }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                Importer.state.combine(EpgImporter.state) { a, b -> a to b }.collect { (a, b) ->
                    val txt = when {
                        a.running -> "⟳ ${a.stage}"
                        b.running -> "⟳ ${b.stage}"
                        a.error.isNotEmpty() && a.finishedAt > 0 && shownLevel == Expiry.Level.EXPIRED -> "Playlist expired. Renew it with your provider"
                        a.error.isNotEmpty() && a.finishedAt > 0 -> "Playlist update failed: ${a.error}"
                        else -> statusIdle()
                    }
                    if (status.text.toString() != txt) status.text = txt
                    if (!a.running && a.finishedAt > lastFinish) { lastFinish = a.finishedAt; loadInfo() }
                    // the guide is ready a little later than the playlist: its time, and the programme on the Live card
                    if (!b.running && b.finishedAt > lastGuide) { lastGuide = b.finishedAt; if (System.currentTimeMillis() - b.finishedAt < 30_000L) { loadInfo(); if (PlayerHub.current != null) startPreview() } }
                }
            }
        }

        // Zapp left open for days: the colour follows the calendar by itself
        lifecycleScope.launch { repeatOnLifecycle(Lifecycle.State.STARTED) { while (true) { kotlinx.coroutines.delay(60_000); shownPl?.let { paintExpiry(it) } } } }

        // catch up on missed automatic updates, check app updates & rights table
        // once per app start (not every time Home comes back): continue a stopped update or catch up a missed one.
        // The updater decides: if an update is still running there, these only follow it – never a second one.
        if (!startupChecked) { startupChecked = true; ProcessLifecycleOwner.get().lifecycleScope.launch { try {
            val ctx = applicationContext
            val stopped = Prefs.resumePlaylist || Prefs.resumeEpg
            // no guide stored (e.g. after the guide storage was improved in an app update): load it now
            val noGuide = Repo.db.playlists().all().isNotEmpty() && com.zapptv.epg.EpgSources.resolve().isNotEmpty() && !com.zapptv.epg.GuideStore.hasProgrammes()
            // Everything that is owed is done in ONE update. (A stopped guide was finished first and the missed playlist update
            // came at the next opening, so Zapp seemed to update all over again.)
            if (Scheduler.isDue()) { Prefs.setSig(0, "why", "missed set time"); com.zapptv.sync.Updates.run(ctx, com.zapptv.sync.UpdatePlan.ALL, Prefs.updateEpgToo || Prefs.resumeEpg || noGuide, follow = true) }
            // updates at set times: a guide or playlist update that was cut short waits for the set time (every step it saved is
            // complete). Opening Zapp only makes up for a set time that was missed, or a guide that is really running out
            else if (stopped && Scheduler.times().isEmpty()) { Prefs.setSig(0, "why", "continued a stopped update"); com.zapptv.sync.Updates.resume(ctx) }
            else if (noGuide) { Prefs.setSig(0, "why", "no guide stored"); com.zapptv.sync.Updates.run(ctx, 0L, true, follow = true) }
            else if (Prefs.updateEpgToo && (Prefs.epgLastUpdated == 0L ||
                    (if (Scheduler.times().isNotEmpty()) System.currentTimeMillis() - Prefs.epgLastUpdated > 36 * 3600_000L else System.currentTimeMillis() - Prefs.epgLastUpdated > Scheduler.intervalMs()))) {
                Prefs.setSig(0, "why", "missed guide update"); com.zapptv.sync.Updates.run(ctx, 0L, true, follow = true)
            }
            Football.refreshRights()
        } catch (e: Exception) {
            // a start-up check must never close the app; it simply runs again next time
            if (e is kotlinx.coroutines.CancellationException) throw e
        } } }
        checkAppUpdate()
        if (Prefs.lastVersion != 0 && Prefs.lastVersion < com.zapptv.BuildConfig.VERSION_CODE)
            android.widget.Toast.makeText(this, "Zapp updated to ${com.zapptv.BuildConfig.VERSION_NAME}  ✓", android.widget.Toast.LENGTH_LONG).show()
        Prefs.lastVersion = com.zapptv.BuildConfig.VERSION_CODE
    }

    /** colour of the card frame when not selected (theme background lightened like the frame) */
    private fun blendBg(): Int {
        val b = attrColor(R.attr.zBg)
        fun ch(x: Int, sh: Int) = (x shr sh) and 0xFF
        fun mix(c: Int) = (c + (255 - c) * 0.08).toInt()
        return (0xFF shl 24) or (mix(ch(b, 16)) shl 16) or (mix(ch(b, 8)) shl 8) or mix(ch(b, 0))
    }

    /** Tiles slide in once when the home screen opens (GPU-only, ~300 ms). */
    private fun introAnimation() {
        val ids = intArrayOf(R.id.tileLive, R.id.tileMovies, R.id.tileSeries)
        ids.forEachIndexed { i, id ->
            val v = findViewById<View>(id) ?: return@forEachIndexed
            v.alpha = 0f; v.translationY = dp(24).toFloat()
            v.animate().alpha(1f).translationY(0f).setStartDelay(40L * i).setDuration(260)
                .setInterpolator(android.view.animation.DecelerateInterpolator()).start()
        }
    }

    /** e.g. "Updated today at 04:02 • TV Guide today at 04:03 • Next update today at 17:00" */
    private fun statusIdle(): String {
        val cloud = guideFollows && com.zapptv.epg.CloudGuide.enabled && com.zapptv.epg.CloudGuide.hasRecent(this)
        val g = if (guideAt > 0) "  •  TV Guide ${Fmt.whenAt(guideAt)}" + (if (cloud) " (Cloud)" else "") else ""
        val n = if (nextUpdateAt > System.currentTimeMillis()) "  •  Next update ${Fmt.whenAt(nextUpdateAt)}" else ""
        return "Updated $lastUpdatedText$g$n"
    }
    private var lastUpdatedText = ""
    /** TV Guide of the playlist you are watching: when it was updated, and whether it follows the box's setting */
    private var guideAt = 0L
    private var lastGuide = 0L
    private var guideFollows = true
    private var nextUpdateAt = 0L

    override fun onResume() {
        super.onResume()
        leaving = false
        loadInfo()
        findViewById<View>(R.id.footballBtn).show(Prefs.showFootball)
        askAllowUpdates()
    }

    // ------------------------------------------------------------------ app updates allowed (Android 8 and newer)
    private var allowAsked = false
    private var allowWaiting = false

    /**
     * A box set up through Downloader cannot install Zapp's own updates until "Install unknown apps" is on for Zapp.
     * New users are asked once, with the two steps spelled out; "Not Now" asks again after a week.
     */
    private fun askAllowUpdates() {
        if (android.os.Build.VERSION.SDK_INT < 26) return
        if (com.zapptv.backup.AppUpdater.canInstall(this)) {
            if (allowWaiting) { allowWaiting = false; toast("Done – Zapp can now update itself") }
            return
        }
        if (allowWaiting) { allowWaiting = false; return }   // back without switching it on: no nagging now
        if (allowAsked) return
        val last = Prefs.sig(0, "allowUpdatesAsk").toLongOrNull() ?: 0L
        if (System.currentTimeMillis() - last < 7 * 86_400_000L) return
        allowAsked = true
        window.decorView.postDelayed({
            if (isFinishing || !hasWindowFocus()) { allowAsked = false; return@postDelayed }   // another window is open: next time
            Prefs.setSig(0, "allowUpdatesAsk", System.currentTimeMillis().toString())
            val v = layoutInflater.inflate(R.layout.dialog_allow_updates, null)
            val d = androidx.appcompat.app.AlertDialog.Builder(this).setView(v)
                .setPositiveButton("Allow Updates") { _, _ -> allowWaiting = true; com.zapptv.backup.AppUpdater.openInstallPermission(this) }
                .setNegativeButton("Not Now", null).show()
            d.window?.setLayout(minOf(dp(560), (resources.displayMetrics.widthPixels * 0.9).toInt()), android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
            d.getButton(android.content.DialogInterface.BUTTON_POSITIVE).requestFocus()
        }, 1500)
    }

    // ------------------------------------------------------------------ live preview inside the Live card
    private var launchingLive = false
    /** another screen is opening on top: Home must not take the player's picture back from it any more */
    private var leaving = false
    override fun onPause() { super.onPause(); leaving = true }
    private var pendingAutoLive = false
    private var previewJob: kotlinx.coroutines.Job? = null

    /**
     * Coming back from Live TV: the channel's last picture covers the card until the live picture is really on screen
     * (confirmed by looking at it), then fades away – the card is never black, even if the box needs a moment.
     */
    private fun showCoverFromLive() {
        val cover = findViewById<android.widget.ImageView>(R.id.homeCover)
        val since = System.currentTimeMillis()
        val gen = ++coverGen; covered = false
        fun hide() {
            if (gen != coverGen) return
            PlayerHub.onPictureVisible = null; PlayerHub.onHomeCover = null; PlayerHub.blackLimit = 3
            if (cover.visibility == View.VISIBLE) cover.animate().alpha(0f).setDuration(200).withEndAction { cover.visibility = View.GONE; cover.setImageDrawable(null) }.start()
            PlayerHub.homeCover = null
        }
        fun showBitmap(b: android.graphics.Bitmap) {
            cover.animate().cancel()
            cover.background = null; cover.setPadding(0, 0, 0, 0); cover.scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
            cover.setImageBitmap(b); cover.alpha = 1f; cover.visibility = View.VISIBLE
        }
        fun showPlain() {
            // no usable picture of the channel: the card's own background (never a black card)
            cover.animate().cancel()
            cover.setBackgroundResource(R.drawable.hero_inner)
            cover.setImageDrawable(null)
            cover.alpha = 1f; cover.visibility = View.VISIBLE
        }
        PlayerHub.blackLimit = 2
        PlayerHub.onPictureVisible = { cover.post { hide() } }
        val b = PlayerHub.homeCover
        if (b != null && since - PlayerHub.homeCoverAt < 4000) showBitmap(b)
        else {
            // only if the live picture is not there within a third of a second (normally it is)
            cover.postDelayed({ if (PlayerHub.onPictureVisible != null && cover.visibility != View.VISIBLE) showPlain() }, 350)
            // a picture taken a moment later (the copy is made while Live TV closes) replaces it
            PlayerHub.onHomeCover = { val nb = PlayerHub.homeCover; if (nb != null && System.currentTimeMillis() - since < 1500) cover.post { showBitmap(nb) } }
        }
        // low-end mode cannot look at its picture: the first frame on screen is taken as the sign instead
        if (lite || surfacePreview) PlayerHub.player().addListener(object : androidx.media3.common.Player.Listener {
            override fun onRenderedFirstFrame() { PlayerHub.player().removeListener(this); cover.postDelayed({ hide() }, 150) }
        })
        // never longer than this: long enough to cover a reconnect, short enough never to look frozen
        cover.postDelayed({ hide() }, 4000)
    }

    override fun onStart() {
        super.onStart()
        freshenCloudGuide()
        if (pendingAutoLive) return       // the app is reopening straight on the last channel
        launchingLive = false; leaving = false
        // a heavy picture (4K, 50/60 fps) is shown through the box's own video layer, everything else on the rounded card
        surfacePreview = !lite && PlayerHub.current != null && PlayerHub.heavyVideo
        showPreviewView()
        // take over the player right away so the channel coming back from Live TV keeps playing without a gap
        if (Prefs.homePreview && Prefs.lastChannel.isNotEmpty()) {
            PlayerHub.claim(this)
            // the stream coming back from Live TV is shown at once, without waiting for the database (busy during guide updates)
            if (PlayerHub.current != null) {
                findViewById<View>(R.id.liveIcon).show(false)
                showCoverFromLive()
                PlayerHub.attach(findViewById(homePv))
            }
        }
        startPreview()
        status.removeCallbacks(previewGuard)
        if (!lite && !surfacePreview) status.postDelayed(previewGuard, 1500)
    }

    /**
     * Cloud Guide: opening Zapp more than 3 hours after the last guide check fetches the newest guide in the background
     * (a few seconds: only the changes). The sources add the next day's programmes during the night, so a guide from
     * yesterday afternoon would otherwise run out the next morning until the automatic update at its set time.
     */
    private fun freshenCloudGuide() {
        if (Prefs.epgMode != Prefs.GUIDE_CLOUD || !com.zapptv.epg.CloudGuide.validKey(Prefs.cloudKey)) return
        val now = System.currentTimeMillis()
        val lastCheck = Prefs.sig(0, "openGuideCheck").toLongOrNull() ?: 0L
        if (now - maxOf(Prefs.epgLastUpdated, lastCheck) < 3 * 3600_000L) return
        if (com.zapptv.sync.Updates.running) return
        // updates at set times: opening Zapp never starts one by itself
        if (Scheduler.times().isNotEmpty()) return
        Prefs.setSig(0, "openGuideCheck", now.toString())
        val app = applicationContext
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO).launch {
            try {
                kotlinx.coroutines.delay(4_000)   // let Home and the preview start first
                // only when the guide on this box is really running out: far fewer programmes starting 3–6 hours from now
                // than in the last 3 hours (the sources add the next day during the night). A guide that still covers the
                // coming hours is left alone – then your daily update time is all there is.
                val t = System.currentTimeMillis()
                val e = com.zapptv.epg.GuideStore
                val before = e.countStarts(t - 3 * 3600_000L, t)
                val later = e.countStarts(t + 3 * 3600_000L, t + 6 * 3600_000L)
                if (before > 0 && later * 100 >= before * 35) return@launch
                if (Repo.db.playlists().all().isNotEmpty())
                    com.zapptv.sync.Updates.run(app, playlist = 0L, guide = true, follow = true)
            } catch (_: Exception) {}
        }
    }

    override fun onStop() {
        super.onStop()
        status.removeCallbacks(previewGuard)
        previewJob?.cancel()
        findViewById<androidx.media3.ui.PlayerView>(homePv).player = null
        findViewById<androidx.media3.ui.PlayerView>(R.id.homePlayer).player = null
        findViewById<androidx.media3.ui.PlayerView>(R.id.homePlayerLite).player = null
        if (!launchingLive) PlayerHub.stopIfOwner(this)
        pendingAutoLive = false
    }

    /** another playlist: the old channel ends at once and the last channel of this playlist takes its place */
    private fun watchPlaylist(p: com.zapptv.data.Playlist) {
        if (Prefs.activePlaylist != p.id) toast("Now watching ${p.name}")
        Prefs.activePlaylist = p.id
        previewJob?.cancel()
        PlayerHub.homeCover = null; PlayerHub.handoffFrame = null
        val last = dimmedPicture()
        PlayerHub.stopIfOwner(this)
        findViewById<TextView>(R.id.liveName).text = ""
        findViewById<TextView>(R.id.liveNow).text = ""
        findViewById<View>(R.id.liveProg).show(false)
        loadInfo()
        startPreview(switched = true, last = last)
    }

    /** the card's last picture, dimmed: what the card shows until the next channel's picture (null where the box draws the video itself) */
    private fun dimmedPicture(): android.graphics.Bitmap? = try {
        val tv = if (lite || surfacePreview || covered || PlayerHub.current == null) null
            else findViewById<androidx.media3.ui.PlayerView>(R.id.homePlayer).videoSurfaceView as? android.view.TextureView
        val card = findViewById<View>(R.id.homeCover).parent as View
        val b = if (tv != null && tv.isAvailable && tv.width > 0 && card.width > 0) tv.getBitmap(480, (480L * tv.height / tv.width).toInt().coerceIn(1, 480)) else null
        b?.let {
            // cropped exactly like the picture on the card, so nothing jumps
            val want = card.width.toFloat() / card.height
            val w = minOf(it.width, Math.round(it.height * want)); val h = minOf(it.height, Math.round(it.width / want))
            val out = android.graphics.Bitmap.createBitmap(it, (it.width - w) / 2, (it.height - h) / 2, w, h).let { c -> if (c.isMutable) c else c.copy(android.graphics.Bitmap.Config.ARGB_8888, true) }
            android.graphics.Canvas(out).drawColor(0x9E070B14.toInt())
            out
        }
    } catch (_: Throwable) { null }

    /** the card is covered because there is no picture yet */
    private var covered = false

    /** covers the card until the channel's first picture (no black card; the old channel's last picture only dimmed) */
    private fun coverUntilPicture(last: android.graphics.Bitmap? = null) {
        val cover = findViewById<ImageView>(R.id.homeCover)
        PlayerHub.onPictureVisible = null; PlayerHub.onHomeCover = null; PlayerHub.blackLimit = 3
        cover.animate().cancel()
        if (last != null) cover.background = android.graphics.drawable.BitmapDrawable(resources, last) else cover.setBackgroundResource(R.drawable.hero_inner)
        cover.setImageDrawable(null)
        val calm = lite || !Prefs.animations
        // softly over the last picture; at once on slower boxes
        if (calm || cover.visibility == View.VISIBLE) cover.alpha = 1f else cover.alpha = 0f
        cover.visibility = View.VISIBLE
        if (cover.alpha < 1f) cover.animate().alpha(1f).setStartDelay(0).setDuration(180).start()
        covered = true
        val gen = ++coverGen
        var player = PlayerHub.player()
        var listener: androidx.media3.common.Player.Listener? = null
        fun end() {
            listener?.let { player.removeListener(it) }; listener = null
            if (gen != coverGen) return
            coverGen++; covered = false
            cover.animate().cancel()
            if (calm) { cover.visibility = View.GONE; cover.setImageDrawable(null); cover.background = null }
            else cover.animate().alpha(0f).setStartDelay(0).setDuration(200).withEndAction { cover.visibility = View.GONE; cover.setImageDrawable(null); cover.background = null }.start()
        }
        listener = object : androidx.media3.common.Player.Listener {
            override fun onRenderedFirstFrame() {
                val of = player
                // a last picture of a player that is being replaced does not count
                cover.postDelayed({ if (PlayerHub.player() === of) end() }, 120)
            }
        }.also { player.addListener(it) }
        // the player may have been made anew meanwhile: then a running stream is the sign. A channel that does not start
        // stays covered – what is behind it is the last picture of the old channel
        val check = object : Runnable {
            override fun run() {
                if (gen != coverGen || isDestroyed) { listener?.let { player.removeListener(it) }; listener = null; return }
                if (PlayerHub.current != null && PlayerHub.player().isPlaying) end() else cover.postDelayed(this, 1500)
            }
        }
        cover.postDelayed(check, 4000)
        // a stream opened again gets a new player: its first picture is the one that counts
        val follow = object : Runnable {
            override fun run() {
                val l = listener ?: return
                if (gen != coverGen || isDestroyed) return
                val now = PlayerHub.player()
                if (now !== player) { player.removeListener(l); player = now; now.addListener(l) }
                cover.postDelayed(this, 100)
            }
        }
        cover.postDelayed(follow, 100)
    }
    /** which cover is on the card: an older one's timer never removes a newer one */
    private var coverGen = 0

    private fun startPreview(switched: Boolean = false, last: android.graphics.Bitmap? = null) {
        previewJob?.cancel()
        previewJob = lifecycleScope.launch {
            val p = Repo.active() ?: return@launch
            val ch = Repo.lastLive(p)
            val icon = findViewById<View>(R.id.liveIcon)
            val badge = findViewById<View>(R.id.liveBadge)
            if (ch == null) {
                // clean empty state with a gently pulsing play button (nothing watched in this playlist yet)
                findViewById<androidx.media3.ui.PlayerView>(homePv).player = null
                if (switched) findViewById<ImageView>(R.id.homeCover).apply {
                    // hides the last picture of the other playlist's channel
                    coverGen++; covered = false; animate().cancel(); setImageDrawable(null); setBackgroundResource(R.drawable.hero_inner); alpha = 1f; visibility = View.VISIBLE
                }
                icon.show(true); badge.show(false)
                findViewById<TextView>(R.id.liveName).text = ""
                findViewById<TextView>(R.id.liveNow).text = ""
                findViewById<View>(R.id.liveProg).show(false)
                val play = findViewById<View>(R.id.livePlayBig)
                if (Prefs.animations) play.animate().scaleX(1.08f).scaleY(1.08f).setDuration(900).withEndAction {
                    play.animate().scaleX(1f).scaleY(1f).setDuration(900).start()
                }.start()
                return@launch
            }
            findViewById<TextView>(R.id.liveName).text = ch.name
            badge.show(true)
            if (Prefs.homePreview) {
                icon.show(false)
                // Live TV or a film was opened while this was still looking up the channel: the picture belongs to that screen
                // (taking it back here left the full screen black with sound). Ends by itself once Home is out of view
                while (leaving) kotlinx.coroutines.delay(150)
                val url = Repo.liveUrl(p, ch)
                val fresh = switched || PlayerHub.current == null
                // a 4K or 50/60 fps channel starts on the box's own video layer, so it never has to move there while playing
                val direct = !lite && !surfacePreview && fresh && PlayerHub.heavyExpected(url, ch.name)
                if (direct) {
                    findViewById<androidx.media3.ui.PlayerView>(R.id.homePlayer).player = null
                    surfacePreview = true; showPreviewView()
                }
                val pv = findViewById<androidx.media3.ui.PlayerView>(homePv)
                PlayerHub.claim(this@HomeActivity)
                PlayerHub.player().volume = 1f
                PlayerHub.attach(pv)
                // the stream starts here (Zapp just opened, back from Movies or Settings, another playlist): the card's
                // own background, or the dimmed last picture, until the channel is there – never a black card
                if (fresh) coverUntilPicture(last)
                // the stream opens once that layer exists (normally a few hundredths of a second)
                if (direct) {
                    var tries = 0
                    while (tries++ < 40 && (pv.videoSurfaceView as? android.view.SurfaceView)?.let { it.width > 0 && it.holder.surface?.isValid == true } == false) kotlinx.coroutines.delay(30)
                }
                while (leaving) kotlinx.coroutines.delay(150)
                if (!launchingLive) PlayerHub.playLive(url, ch.name, ch.logo)
            } else { icon.show(false); if (switched) findViewById<View>(R.id.homeCover).visibility = View.GONE }
            while (true) {
                val now = com.zapptv.epg.EpgRepo.upcoming(ch.epgId).firstOrNull { it.start <= System.currentTimeMillis() }
                findViewById<TextView>(R.id.liveNow).text = now?.let { "Now: ${it.title}  •  until ${Fmt.time(it.stop)}" } ?: "Press OK to continue watching"
                findViewById<ProgressBar>(R.id.liveProg).apply { show(now != null); progress = now?.let { com.zapptv.epg.EpgRepo.progress(it) } ?: 0 }
                kotlinx.coroutines.delay(30_000)
            }
        }
    }

    /** Live card: continue the last channel full screen instantly (the preview stream keeps playing). */
    private fun openLive() {
        launchingLive = true
        val i = Intent(this, LiveActivity::class.java)
        if (Prefs.lastChannel.isNotEmpty()) i.putExtra("streamId", Prefs.lastChannel).putExtra("playCat", Prefs.lastCat).putExtra("full", true)
        // hand the current picture over so the switch to full screen is seamless
        PlayerHub.handoffFrame = try {
            val tv = if (lite || surfacePreview || covered) null else findViewById<androidx.media3.ui.PlayerView>(R.id.homePlayer).videoSurfaceView as? android.view.TextureView
            // the TextureView holds the whole video frame (the card only crops it), so it matches the full-screen picture exactly
            if (tv != null && tv.isAvailable && PlayerHub.current != null && tv.width > 0) tv.getBitmap(1280, (1280L * tv.height / tv.width).toInt()) else null
        } catch (_: Throwable) { null }
        startActivity(i)
        if (PlayerHub.handoffFrame != null) overridePendingTransition(0, 0)
    }

    // ------------------------------------------------------------------ movies / series cards with the newest posters
    private fun setupCard(id: Int, title: String, icon: Int) {
        val c = findViewById<View>(id)
        c.findViewById<TextView>(R.id.title).text = title
        c.findViewById<ImageView>(R.id.icon).setImageResource(icon)
    }

    private fun fillCard(id: Int, count: String, covers: List<String>, latest: String) {
        val c = findViewById<View>(id)
        c.findViewById<TextView>(R.id.count).text = count
        c.findViewById<TextView>(R.id.latest).text = if (latest.isNotEmpty()) "New: $latest" else ""
        val strip = c.findViewById<ViewGroup>(R.id.posters)
        for (i in 0 until strip.childCount) {
            val iv = strip.getChildAt(i) as ImageView
            val url = covers.getOrNull(i)
            if (url.isNullOrEmpty()) iv.setImageDrawable(null) else iv.load(url) { size(180, 270) }
        }
    }

    private var shownPl: com.zapptv.data.Playlist? = null
    private var shownLevel: Expiry.Level? = null

    /** the playlist button: normal, yellow in the last 3 days, red once expired */
    private fun paintExpiry(p: com.zapptv.data.Playlist) {
        shownPl = p
        val lv = Expiry.level(p)
        // when it is about to end, only that matters: no connection count then
        val text = Expiry.line(p) + (if (p.maxConn > 0 && (lv == Expiry.Level.OK || lv == Expiry.Level.UNKNOWN)) "  •  ${p.maxConn} connection${if (p.maxConn == 1) "" else "s"}" else "")
        if (plInfo.text.toString() != text) plInfo.text = text
        if (lv == shownLevel) return
        shownLevel = lv
        val b = findViewById<View>(R.id.accountBtn)
        val l = b.paddingLeft; val t = b.paddingTop; val r = b.paddingRight; val bt = b.paddingBottom
        b.setBackgroundResource(when (lv) { Expiry.Level.SOON -> R.drawable.glass_chip_soon; Expiry.Level.EXPIRED -> R.drawable.glass_chip_expired; else -> R.drawable.glass_chip })
        b.setPadding(l, t, r, bt)
        val strong = lv == Expiry.Level.SOON || lv == Expiry.Level.EXPIRED
        plInfo.setTextColor(when (lv) { Expiry.Level.SOON -> Expiry.YELLOW; Expiry.Level.EXPIRED -> 0xFFFFFFFF.toInt(); else -> attrColor(R.attr.zTextDim) })
        plInfo.setTypeface(null, if (strong) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
    }

    private fun loadInfo() {
        lifecycleScope.launch {
            val p = Repo.active() ?: run {
                startActivity(Intent(this@HomeActivity, AddPlaylistActivity::class.java)); finish(); return@launch
            }
            plName.text = p.name
            findViewById<TextView>(R.id.plAvatar).text = p.name.trim().take(1).uppercase()
            paintExpiry(p)
            // the playlist box only ever grows while this screen is open, so the buttons beside it never jump
            findViewById<View>(R.id.accountBtn).let { b -> b.post { b.minimumWidth = maxOf(b.minimumWidth, b.width) } }
            // about to run out or expired: has it been renewed meanwhile?
            if (Expiry.level(p) == Expiry.Level.SOON || Expiry.level(p) == Expiry.Level.EXPIRED) lifecycleScope.launch {
                if (Importer.checkAccount(p)) Repo.db.playlists().get(p.id)?.let { if (it.id == Prefs.activePlaylist) paintExpiry(it) }
            }
            lastUpdatedText = Fmt.whenAt(p.lastUpdated)
            guideFollows = com.zapptv.epg.PlaylistGuide.followsBox(p.id)
            guideAt = com.zapptv.epg.PlaylistGuide.updated(p.id)
            nextUpdateAt = try { Scheduler.nextUpdate() } catch (_: Exception) { 0L }
            if (!Importer.state.value.running && !EpgImporter.state.value.running) status.text = statusIdle()
            findViewById<TextView>(R.id.countLive).text = "${"%,d".format(p.liveCount)} Channels"
            val lm = Repo.db.movies().latest(p.id, 5)
            val ls = Repo.db.series().latest(p.id, 5)
            fillCard(R.id.tileMovies, "${"%,d".format(p.movieCount)} Movies", lm.map { it.cover }, lm.firstOrNull()?.name.orEmpty())
            fillCard(R.id.tileSeries, "${"%,d".format(p.seriesCount)} Series", ls.map { it.cover }, ls.firstOrNull()?.name.orEmpty())
        }
    }

    private fun refreshMenu() {
        com.zapptv.sync.Updates.poll(this)
        if (com.zapptv.sync.Updates.running) { RefreshUi.run(this, false, false); return }
        // three clear choices as cards, the usual one first and marked
        val v = layoutInflater.inflate(R.layout.dialog_update, null)
        v.findViewById<TextView>(R.id.updTitle).text = "Update ${plName.text}"
        v.findViewById<TextView>(R.id.updWhen).text = statusIdle().replace("  •  ", "  ·  ")
        val d = androidx.appcompat.app.AlertDialog.Builder(this).setView(v).setNegativeButton("Cancel", null).show()
        fun pick(id: Int, playlist: Boolean, guide: Boolean) = v.findViewById<View>(id).setOnClickListener { d.dismiss(); RefreshUi.run(this, playlist = playlist, guide = guide) }
        pick(R.id.updAll, true, true); pick(R.id.updList, true, false); pick(R.id.updGuide, false, true)
        val sw = resources.displayMetrics.widthPixels
        d.window?.setLayout(minOf(dp(720), (sw * 0.9).toInt()), android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
        v.findViewById<View>(R.id.updAll).requestFocus()
    }

    /** "53,256 Channels   51,224 Movies   13,367 Series": the numbers stand out, the words stay quiet */
    private fun counts(p: com.zapptv.data.Playlist): CharSequence {
        val sb = android.text.SpannableStringBuilder()
        for ((n, w) in listOf(p.liveCount to "Channels", p.movieCount to "Movies", p.seriesCount to "Series")) {
            if (sb.isNotEmpty()) sb.append("    ")
            val a = sb.length
            sb.append("%,d".format(n))
            sb.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), a, sb.length, 0)
            sb.setSpan(android.text.style.ForegroundColorSpan(0xFFFFFFFF.toInt()), a, sb.length, 0)
            sb.append(" ").append(w)
        }
        return sb
    }

    private fun switchPlaylist() {
        lifecycleScope.launch {
            val all = Repo.db.playlists().all()
            val v = layoutInflater.inflate(R.layout.dialog_playlists, null)
            val list = v.findViewById<android.widget.LinearLayout>(R.id.plsList)
            v.findViewById<TextView>(R.id.plsSub).text =
                if (all.size > 1) "${all.size} playlists  ·  choose what to watch" else "Add another playlist to switch between them"
            var d: androidx.appcompat.app.AlertDialog? = null
            var focus: View? = null
            for (p in all) {
                val c = layoutInflater.inflate(R.layout.item_playlist_card, list, false)
                c.findViewById<TextView>(R.id.pcAvatar).text = p.name.trim().take(1).uppercase().ifEmpty { "P" }
                c.findViewById<TextView>(R.id.pcName).text = p.name
                c.findViewById<TextView>(R.id.pcCounts).text = counts(p)
                val lv = Expiry.level(p)
                c.findViewById<View>(R.id.pcMeta).show(lv != Expiry.Level.UNKNOWN)
                c.findViewById<TextView>(R.id.pcDays).apply {
                    text = Expiry.short(p)
                    if (lv == Expiry.Level.SOON) setTextColor(Expiry.YELLOW)
                    if (lv == Expiry.Level.EXPIRED) { setBackgroundResource(R.drawable.expired_badge); setPadding(dp(8), dp(1), dp(8), dp(1)) }
                }
                c.findViewById<TextView>(R.id.pcExpiry).apply { text = if (p.expiry > 0) Fmt.date(p.expiry) else ""; show(p.expiry > 0) }
                val active = p.id == Prefs.activePlaylist
                c.findViewById<View>(R.id.pcActive).show(active)
                if (active) focus = c
                c.setOnClickListener {
                    d?.dismiss()
                    if (!active) watchPlaylist(p)
                }
                // long press OK: watch or delete it
                c.setOnLongClickListener {
                    val items = ArrayList<OptionGrid.Item>()
                    if (!active) items.add(OptionGrid.Item("Watch This", R.drawable.ic_play) { d?.dismiss(); watchPlaylist(p) })
                    items.add(OptionGrid.Item("Delete Playlist", R.drawable.ic_delete) { confirmDelete(p, d) })
                    OptionGrid.show(this@HomeActivity, p.name, listOfNotNull(
                        if (Expiry.level(p) != Expiry.Level.UNKNOWN) Expiry.line(p) else null,
                        if (p.maxConn > 0) "${p.maxConn} ${if (p.maxConn == 1) "Connection" else "Connections"}" else null).joinToString("  ·  "), null, items, cols = items.size)
                    true
                }
                list.addView(c)
            }
            // Add Playlist stays below the list, always in full view; only the playlists scroll when there are many
            v.findViewById<View>(R.id.plsAdd).setOnClickListener { d?.dismiss(); startActivity(Intent(this@HomeActivity, AddPlaylistActivity::class.java)) }
            val sc = v.findViewById<View>(R.id.plsScroll)
            val maxH = (resources.displayMetrics.heightPixels * 0.46).toInt()
            sc.post { if (sc.height > maxH) sc.layoutParams = sc.layoutParams.apply { height = maxH } }
            d = androidx.appcompat.app.AlertDialog.Builder(this@HomeActivity).setView(v).setNegativeButton("Close", null).show()
            d.window?.setLayout(minOf(dp(540), (resources.displayMetrics.widthPixels * 0.9).toInt()), android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
            // lands on the playlist you are watching (after the window is up, so the system does not move it)
            val target = focus ?: list.getChildAt(0) ?: v.findViewById<View>(R.id.plsAdd)
            list.post { target?.requestFocus() }
        }
    }

    private fun confirmDelete(p: com.zapptv.data.Playlist, list: androidx.appcompat.app.AlertDialog?) {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Delete ${p.name}?")
            .setMessage("Its channels, movies, series, favourites and watch history are removed from this TV. Your provider account is not affected.")
            .setPositiveButton("Delete") { _, _ ->
                if (com.zapptv.sync.Updates.running) { toast("An update is running – delete it when it has finished"); return@setPositiveButton }
                toast("Deleting ${p.name}…")
                lifecycleScope.launch {
                    val wasActive = p.id == Prefs.activePlaylist
                    Repo.deletePlaylist(p.id)
                    val left = Repo.db.playlists().all()
                    if (wasActive || Prefs.activePlaylist == 0L) Prefs.activePlaylist = left.maxByOrNull { it.liveCount + it.movieCount }?.id ?: 0L
                    list?.dismiss()
                    toast("${p.name} deleted")
                    if (left.isEmpty()) { startActivity(Intent(this@HomeActivity, AddPlaylistActivity::class.java)); finish(); return@launch }
                    if (wasActive) Repo.active()?.let { watchPlaylist(it) } else loadInfo()
                    switchPlaylist()     // the list again, without the deleted one
                }
            }
            .setNegativeButton("Cancel", null).show()
    }

    private var pendingRelease: AppUpdater.Release? = null

    /** Checks GitHub on every start; the newest release always contains all earlier changes. */
    private fun checkAppUpdate() {
        lifecycleScope.launch {
            val r = AppUpdater.newer() ?: return@launch
            pendingRelease = r
            findViewById<TextView>(R.id.updateBtn).apply { text = "Update to ${r.name.substringAfterLast(' ')}"; show(true) }
            val showPopup = System.currentTimeMillis() - Prefs.lastUpdateCheck > 6 * 3600_000L
            Prefs.lastUpdateCheck = System.currentTimeMillis()
            if (showPopup) {
                AlertDialog.Builder(this@HomeActivity).setTitle("Update available")
                    .setMessage("${r.name} is ready to install.")
                    .setPositiveButton("Install") { _, _ -> UpdateUi.install(this@HomeActivity, r) }
                    .setNegativeButton("Later", null).show()
            }
        }
    }

    private var lastBack = 0L
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val now = System.currentTimeMillis()
        if (now - lastBack < 2000) AppExit.quit(this)
        else { lastBack = now; android.widget.Toast.makeText(this, "Press BACK again to exit", android.widget.Toast.LENGTH_SHORT).show() }
    }

    inner class ContinueAdapter : RecyclerView.Adapter<ContinueAdapter.VH>() {
        var items: List<History> = emptyList()
        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val img: ImageView = v.findViewById(R.id.img)
            val title: TextView = v.findViewById(R.id.title)
            val sub: TextView = v.findViewById(R.id.sub)
            val prog: ProgressBar = v.findViewById(R.id.prog)
        }
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = VH(LayoutInflater.from(parent.context).inflate(R.layout.item_history, parent, false))
        override fun getItemCount() = items.size
        override fun onBindViewHolder(h: VH, pos: Int) {
            val hi = items[pos]
            h.title.text = hi.name
            h.sub.text = if (hi.durationMs > 0) "${Fmt.duration(hi.durationMs - hi.positionMs)} left" else Fmt.ago(hi.updatedAt)
            h.prog.progress = if (hi.durationMs > 0) ((hi.positionMs * 100) / hi.durationMs).toInt() else 0
            h.img.load(hi.image.ifEmpty { null }) { size(120, 170); error(R.drawable.ic_movie) }
            h.itemView.setOnClickListener { resume(hi) }
            h.itemView.setOnLongClickListener { removeHistory(hi); true }
            h.itemView.setOnKeyListener { _, k, e -> if (e.action == android.view.KeyEvent.ACTION_DOWN && Keys.isMenu(k)) { removeHistory(hi); true } else false }
        }
    }

    private fun removeHistory(h: History) {
        Dialogs.choose(this, h.name, listOf("▶  Play", "✕  Remove from Continue watching")) { w ->
            if (w == 0) resume(h) else lifecycleScope.launch { Repo.db.user().removeHistory(h.playlistId, h.kind, h.itemId); loadInfo() }
        }
    }

    private fun resume(h: History) {
        lifecycleScope.launch {
            val p = Repo.active() ?: return@launch
            if (h.kind == Kind.MOVIE) {
                val m = Repo.db.movies().get(p.id, h.itemId) ?: return@launch toast("This movie is no longer in the playlist")
                PlayerActivity.start(this@HomeActivity, listOf(VodItem.movie(p, m)), 0)
            } else {
                val parts = h.extra.split('|')
                if (parts.size >= 5) {
                    val item = VodItem(Kind.EPISODE, h.itemId, h.name, h.image, Repo.episodeUrl(p, h.itemId, parts[3], parts[4]),
                        "", parts[1].toIntOrNull() ?: 0, parts[2].toIntOrNull() ?: 0, h.extra)
                    PlayerActivity.start(this@HomeActivity, listOf(item), 0)
                }
            }
        }
    }
}

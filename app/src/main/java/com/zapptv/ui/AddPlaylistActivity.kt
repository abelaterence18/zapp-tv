package com.zapptv.ui

import android.content.Intent
import android.os.Bundle
import android.widget.Button
import androidx.appcompat.app.AlertDialog
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.zapptv.R
import com.zapptv.core.Prefs
import com.zapptv.data.Importer
import com.zapptv.data.PType
import com.zapptv.data.Repo
import com.zapptv.data.Scheduler
import com.zapptv.epg.EpgImporter
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class AddPlaylistActivity : BaseActivity() {
    override val hasTextFields = true
    private var editId = 0L
    private var type = PType.XTREAM
    private lateinit var status: TextView
    private lateinit var progress: ProgressBar
    private var watch: Job? = null
    /** the very first playlist on this box: step 2 (the TV Guide choice) follows */
    private var firstInstall = false
    private var guideStep = false
    /** a further playlist on a box that already has one: step 2 is this playlist's own TV Guide */
    private var extraPlaylist = false
    /** the TV Guide choice made on the phone (then step 2 is not needed) */
    private var phoneGuide: PhoneSetup.Details? = null
    private var phoneJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_add_playlist)
        editId = intent.getLongExtra("id", 0L)
        status = findViewById(R.id.status)
        progress = findViewById(R.id.progress)
        val name = findViewById<EditText>(R.id.name)
        val server = findViewById<EditText>(R.id.server)
        val user = findViewById<EditText>(R.id.user)
        val pass = findViewById<EditText>(R.id.pass)
        val m3u = findViewById<EditText>(R.id.m3u)
        val epg = findViewById<EditText>(R.id.epg)
        val xBox = findViewById<LinearLayout>(R.id.xtreamBox)
        val mBox = findViewById<LinearLayout>(R.id.m3uBox)
        val tabX = findViewById<Button>(R.id.tabXtream)
        val tabM = findViewById<Button>(R.id.tabM3u)
        for (f in listOf(name, server, user, pass, m3u, epg)) {
            // OK on a field opens the keyboard (a click handler stops Android from doing it by itself on some boxes)
            f.setOnClickListener { v ->
                v.requestFocus()
                (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).showSoftInput(v, 0)
            }
        }

        fun setType(t: Int) {
            type = t
            xBox.show(t == PType.XTREAM); mBox.show(t == PType.M3U)
            tabX.isSelected = t == PType.XTREAM; tabM.isSelected = t == PType.M3U
            tabX.alpha = if (t == PType.XTREAM) 1f else 0.6f
            tabM.alpha = if (t == PType.M3U) 1f else 0.6f
        }
        tabX.setOnClickListener { setType(PType.XTREAM) }
        tabM.setOnClickListener { setType(PType.M3U) }
        setType(PType.XTREAM)

        // the page explains itself: welcome on a new box, "add" for a further playlist, "edit" for an existing one
        val title = findViewById<TextView>(R.id.title)
        val sub = findViewById<TextView>(R.id.subtitle)
        val steps = findViewById<android.view.View>(R.id.steps)
        steps.show(false)
        if (editId != 0L) {
            title.text = "Edit playlist"; sub.text = "Change the login details, then load the playlist again."
            findViewById<TextView>(R.id.cardTitle).text = "Playlist details"
            findViewById<Button>(R.id.save).text = "Save & Reload"
        } else lifecycleScope.launch {
            firstInstall = Repo.db.playlists().all().isEmpty()
            extraPlaylist = !firstInstall
            steps.show(true)
            if (!firstInstall) { title.text = "Add a Playlist"; sub.text = "Sign in with the details from your IPTV provider, or set it up from your phone in seconds." }
        }
        tabX.post { tabX.requestFocus() }
        // step 2 cards. A new box: My Provider / My Own Links / Zapp Cloud Guide.
        // A further playlist: Same as my other playlists / One particular guide link / This playlist's own guide.
        findViewById<android.view.View>(R.id.guideProvider).setOnClickListener {
            if (extraPlaylist) finishPlaylistGuide(com.zapptv.epg.PlaylistGuide.PROVIDER) else finishWithGuide(Prefs.GUIDE_PROVIDER)
        }
        findViewById<android.view.View>(R.id.guideOwn).setOnClickListener {
            Dialogs.input(this, if (extraPlaylist) "Guide link for this playlist" else "Your TV Guide link", "", hint = "https://…/guide.xml.gz") { link ->
                val u = link.trim()
                if (!u.startsWith("http://") && !u.startsWith("https://")) { toast("That is not a link – it starts with http:// or https://"); return@input }
                if (extraPlaylist) finishPlaylistGuide(com.zapptv.epg.PlaylistGuide.link(u)) else { addOwnLink(u); finishWithGuide(Prefs.GUIDE_OWN) }
            }
        }
        findViewById<android.view.View>(R.id.guideCloud).setOnClickListener {
            // a further playlist on the Zapp Cloud Guide: no new code needed when the box already has one
            if (extraPlaylist && com.zapptv.epg.CloudGuide.validKey(Prefs.cloudKey)) { finishPlaylistCloud(""); return@setOnClickListener }
            CloudCode.ask(this) { k ->
                if (extraPlaylist) { finishPlaylistCloud(k); return@ask }
                Prefs.cloudKey = k
                finishWithGuide(Prefs.GUIDE_CLOUD)
            }
        }

        // set up with your phone
        val phoneBtn = findViewById<android.view.View>(R.id.phone)
        phoneBtn.show(editId == 0L)
        phoneBtn.setOnClickListener { startPhoneSetup() }
        findViewById<Button>(R.id.phoneBack).setOnClickListener { stopPhoneSetup(); findViewById<android.view.View>(R.id.save).requestFocus() }

        if (editId != 0L) lifecycleScope.launch {
            val p = Repo.db.playlists().get(editId) ?: return@launch
            val c = Repo.creds(p)
            name.setText(p.name)
            setType(p.type)
            if (p.type == PType.XTREAM) { server.setText(c.server); user.setText(c.user); pass.setText(c.pass) }
            else { m3u.setText(c.m3uUrl); epg.setText(c.epgUrl) }
        }

        findViewById<Button>(R.id.restore).setOnClickListener {
            BackupUi.restoreMenu(this) { goHome() }
        }

        findViewById<Button>(R.id.save).setOnClickListener {
            val n = name.text.toString().trim().ifEmpty { "My IPTV" }
            if (type == PType.XTREAM && (server.text.isBlank() || user.text.isBlank() || pass.text.isBlank())) {
                status.text = "Please fill in server, username and password"; return@setOnClickListener
            }
            if (type == PType.M3U && m3u.text.isBlank()) { status.text = "Please enter the M3U URL"; return@setOnClickListener }
            setFormLocked(true)
            progress.show(true)
            lifecycleScope.launch {
                // the same login is never added twice: it updates the playlist that is already on this TV
                if (editId == 0L) sameAs(type, server.text.toString(), user.text.toString(), m3u.text.toString())?.let { editId = it; status.text = "Already on this TV – updating it" }
                val id = if (type == PType.XTREAM) Repo.saveXtream(editId, n, server.text.toString(), user.text.toString(), pass.text.toString())
                else Repo.saveM3u(editId, n, m3u.text.toString(), epg.text.toString())
                Prefs.activePlaylist = id
                watch?.cancel()
                watch = launch { Importer.state.collect { s -> if (s.playlistId == id && s.running) status.text = s.stage } }
                val r = Importer.refresh(applicationContext, id)
                watch?.cancel()
                progress.show(false)
                setFormLocked(false)
                if (r.isSuccess) {
                    val p = Repo.db.playlists().get(id)
                    status.text = "Loaded ${p?.liveCount ?: 0} channels, ${p?.movieCount ?: 0} movies, ${p?.seriesCount ?: 0} series"
                    Scheduler.schedule(applicationContext)
                    // the guide chosen on the phone needs no step 2; otherwise: a new box – where the TV Guide comes from,
                    // a further playlist – its own TV Guide; an edited playlist – the guide loads in the background
                    val pg = phoneGuide
                    when {
                        editId != 0L -> { startGuide(); goHome() }
                        pg != null && applyPhoneGuide(id, pg) -> {}
                        else -> showGuideStep()
                    }
                } else {
                    status.text = "Could not load playlist: ${r.exceptionOrNull()?.message}"
                }
            }
        }
    }

    /** a playlist already on this TV with the same login (Xtream: server + username; M3U: the same link) */
    private suspend fun sameAs(t: Int, server: String, user: String, url: String): Long? {
        fun host(s: String) = s.trim().trimEnd('/').lowercase().removePrefix("http://").removePrefix("https://")
        return Repo.db.playlists().all().firstOrNull { p ->
            val c = Repo.creds(p)
            if (t == PType.XTREAM) c.server.isNotEmpty() && host(c.server) == host(server) && c.user.trim() == user.trim()
            else c.m3uUrl.isNotEmpty() && c.m3uUrl.trim() == url.trim()
        }?.id
    }

    /** step 2: a new box – three clear choices for the TV Guide; a further playlist – the guide of this playlist */
    private fun showGuideStep() {
        guideStep = true
        findViewById<android.view.View>(R.id.phone).show(false)
        if (extraPlaylist) {
            findViewById<TextView>(R.id.gTitle).text = "TV Guide For This Playlist"
            findViewById<TextView>(R.id.gSub).text = "Your other playlists keep their guide. You can change this later in Settings → TV Guide."
            findViewById<TextView>(R.id.gProvT).text = "Provider"
            findViewById<TextView>(R.id.gProvS).text = "The guide that comes with this playlist's login"
            findViewById<TextView>(R.id.gOwnT).text = "Custom URL"
            findViewById<TextView>(R.id.gOwnS).text = "An XMLTV link just for this playlist (.xml or .xml.gz)"
            findViewById<TextView>(R.id.gCloudT).text = "Zapp Cloud Guide"
            findViewById<TextView>(R.id.gCloudS).text = if (com.zapptv.epg.CloudGuide.validKey(Prefs.cloudKey)) "Your Zapp Cloud Guide · already connected on this TV"
                else "Ready-made in the cloud · updates in seconds · needs a code"
        }
        findViewById<android.view.View>(R.id.formScroll).show(false)
        findViewById<android.view.View>(R.id.guideBox).show(true)
        findViewById<TextView>(R.id.step1).apply { setBackgroundResource(R.drawable.step_off); text = "✓  Playlist"; setTextColor(attrColor(R.attr.zTextDim)) }
        findViewById<TextView>(R.id.step2).apply { setBackgroundResource(R.drawable.step_on); setTextColor(0xFFFFFFFF.toInt()) }
        findViewById<TextView>(R.id.title).text = "Almost Done"
        findViewById<TextView>(R.id.subtitle).text = if (extraPlaylist) "Your playlist is ready. Choose its TV Guide to finish."
            else "Your playlist is ready. Choose where your TV Guide comes from."
        findViewById<android.view.View>(R.id.guideProvider).post { findViewById<android.view.View>(R.id.guideProvider).requestFocus() }
    }

    private fun finishWithGuide(mode: Int) {
        Prefs.epgMode = mode
        startGuide()
        goHome()
    }

    /** a further playlist: its own TV Guide (or the box's setting); the guide is fetched straight away */
    private fun finishPlaylistGuide(v: String) {
        val id = Prefs.activePlaylist
        com.zapptv.epg.PlaylistGuide.set(id, v)
        val ctx = applicationContext
        ProcessLifecycleOwner.get().lifecycleScope.launch { try { com.zapptv.sync.Updates.restartGuide(ctx, id) } catch (_: Exception) {} }
        goHome()
    }

    /**
     * A further playlist on the Zapp Cloud Guide. The playlists that are already here keep the guide they have.
     */
    private fun finishPlaylistCloud(key: String) {
        if (key.isNotBlank()) Prefs.cloudKey = key.trim().uppercase()
        val id = Prefs.activePlaylist
        val ctx = applicationContext
        ProcessLifecycleOwner.get().lifecycleScope.launch {
            try { com.zapptv.epg.PlaylistGuide.choose(id, Prefs.GUIDE_CLOUD); com.zapptv.sync.Updates.restartGuide(ctx, id) } catch (_: Exception) {}
        }
        goHome()
    }

    private fun addOwnLink(u: String) {
        val l = com.zapptv.epg.EpgSources.list().filter { it.type != com.zapptv.epg.EpgSources.URL || it.value != u }.toMutableList()
        l.add(com.zapptv.epg.EpgSources.Entry(com.zapptv.epg.EpgSources.URL, u))
        com.zapptv.epg.EpgSources.save(l)
    }

    /** the TV Guide chosen on the phone; false when it can not be used as sent (then step 2 asks) */
    private fun applyPhoneGuide(id: Long, d: PhoneSetup.Details): Boolean {
        if (extraPlaylist) {
            when (d.guide) {
                "same" -> finishPlaylistGuide(com.zapptv.epg.PlaylistGuide.FOLLOW)
                "provider" -> finishPlaylistGuide(com.zapptv.epg.PlaylistGuide.PROVIDER)
                "own", "link" -> if (d.link.startsWith("http")) finishPlaylistGuide(com.zapptv.epg.PlaylistGuide.link(d.link)) else return false
                "cloud" -> when {
                    com.zapptv.epg.CloudGuide.validKey(d.cloudKey) -> finishPlaylistCloud(d.cloudKey)
                    com.zapptv.epg.CloudGuide.validKey(Prefs.cloudKey) -> finishPlaylistCloud("")
                    else -> return false        // no key anywhere: step 2 asks for it
                }
                else -> return false
            }
            return true
        }
        when (d.guide) {
            "provider" -> finishWithGuide(Prefs.GUIDE_PROVIDER)
            "own" -> if (d.link.startsWith("http")) { addOwnLink(d.link); finishWithGuide(Prefs.GUIDE_OWN) } else return false
            "cloud" -> if (com.zapptv.epg.CloudGuide.validKey(d.cloudKey)) { Prefs.cloudKey = d.cloudKey.trim().uppercase(); finishWithGuide(Prefs.GUIDE_CLOUD) } else return false
            else -> return false
        }
        return true
    }

    // ------------------------------------------------------------------ set up with your phone
    private fun startPhoneSetup() {
        stopPhoneSetup()
        val ps = PhoneSetup(firstBox = !extraPlaylist)
        findViewById<android.widget.ImageView>(R.id.qr).setImageBitmap(ps.qr(400))
        val dot = findViewById<android.view.View>(R.id.phoneSpin)
        dot.setBackgroundResource(R.drawable.wait_dot)
        dot.animate().cancel()
        dotPulse?.cancel()
        dotPulse = android.animation.ObjectAnimator.ofFloat(dot, android.view.View.ALPHA, 1f, 0.25f).apply {
            duration = 900; repeatMode = android.animation.ValueAnimator.REVERSE; repeatCount = android.animation.ValueAnimator.INFINITE; start()
        }
        val bar = findViewById<android.view.View>(R.id.qrTimer)
        bar.pivotX = 0f
        qrRun?.cancel()
        qrRun = android.animation.ObjectAnimator.ofFloat(bar, android.view.View.SCALE_X, 1f, 0f).apply {
            duration = (ps.endsAt - System.currentTimeMillis()).coerceAtLeast(1000L)
            interpolator = android.view.animation.LinearInterpolator(); start()
        }
        findViewById<android.view.View>(R.id.formScroll).show(false)
        findViewById<android.view.View>(R.id.phoneBox).show(true)
        val st = findViewById<TextView>(R.id.phoneStatus)
        st.text = "Waiting For Your Phone"
        findViewById<android.view.View>(R.id.phoneBack).requestFocus()
        phoneJob = lifecycleScope.launch {
            val d = ps.await { why ->
                st.text = if (why.isEmpty()) "Waiting For Your Phone" else "No Connection  ·  $why"
            }
            if (d == null) { startPhoneSetup(); return@launch }   // 10 minutes over: a fresh code (new name and key)
            dotPulse?.cancel(); dot.alpha = 1f
            dot.setBackgroundResource(R.drawable.status_dot)
            qrRun?.cancel()
            st.text = "Details Received  ·  Adding"
            // the code was shown only on this TV and works once: what arrives goes straight in
            var use = d
            if (d.guide == "cloud" && d.cloudKey.isNotBlank()) {
                // 10 numbers stand for the long key: worked out before anything is added
                st.text = "Checking Your Code"
                val key = try { CloudCode.resolve(d.cloudKey) } catch (e: CloudCode.Wrong) { toast(e.message.orEmpty()); "" }
                    catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; "" }
                use = d.copy(cloudKey = key)              // not right: the playlist still loads, and the TV asks for the code
            }
            usePhone(use)
        }
    }

    override fun onDestroy() {
        dotPulse?.cancel(); qrRun?.cancel()
        super.onDestroy()
    }

    private var dotPulse: android.animation.Animator? = null
    private var qrRun: android.animation.Animator? = null

    private fun stopPhoneSetup() {
        phoneJob?.cancel(); phoneJob = null
        dotPulse?.cancel(); dotPulse = null
        qrRun?.cancel(); qrRun = null
        findViewById<android.view.View>(R.id.phoneBox)?.show(false)
        findViewById<android.view.View>(R.id.formScroll)?.show(true)
        findViewById<android.widget.ImageView>(R.id.qr)?.setImageDrawable(null)
    }

    /** nothing is added before you say so on the TV */
    private fun confirmPhone(d: PhoneSetup.Details) {
        val host = try { java.net.URI(if (d.xtream) d.server else d.m3u).host.orEmpty() } catch (_: Exception) { "" }
        val what = if (d.xtream) "Xtream Codes  ·  $host\nUsername:  ${d.user}" else "M3U URL  ·  $host"
        val guide = when (d.guide) {
            "provider" -> "Provider"
            "cloud" -> "Zapp Cloud Guide"
            "own" -> "Custom URL"
            "link" -> "Custom URL"
            else -> "Same As My Other Playlists"
        }
        AlertDialog.Builder(this)
            .setTitle("Add This Playlist?")
            .setMessage("${d.name.ifEmpty { "My IPTV" }}\n$what\n\nTV Guide:  $guide")
            .setPositiveButton("Add") { _, _ -> usePhone(d) }
            .setNegativeButton("Cancel") { _, _ -> stopPhoneSetup() }
            .setCancelable(false)
            .show()
    }

    /** fills the form with what came from the phone and loads it exactly like "Connect & Load" */
    private fun usePhone(d: PhoneSetup.Details) {
        stopPhoneSetup()
        phoneGuide = d
        findViewById<EditText>(R.id.name).setText(d.name)
        if (d.xtream) {
            findViewById<Button>(R.id.tabXtream).performClick()
            findViewById<EditText>(R.id.server).setText(d.server); findViewById<EditText>(R.id.user).setText(d.user); findViewById<EditText>(R.id.pass).setText(d.pass)
        } else {
            findViewById<Button>(R.id.tabM3u).performClick()
            findViewById<EditText>(R.id.m3u).setText(d.m3u); findViewById<EditText>(R.id.epg).setText(d.epg)
        }
        findViewById<Button>(R.id.save).performClick()
    }

    /** the TV Guide loads in the background: watching can start right away */
    private fun startGuide() {
        val ctx = applicationContext
        ProcessLifecycleOwner.get().lifecycleScope.launch { EpgImporter.importAll(ctx) }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // step 2 is the last step of the setup: the choice finishes it (My Provider if you just want to start)
        if (findViewById<android.view.View>(R.id.phoneBox).visibility == android.view.View.VISIBLE) { stopPhoneSetup(); return }
        if (guideStep && extraPlaylist) { finishPlaylistGuide(com.zapptv.epg.PlaylistGuide.FOLLOW); return }
        if (guideStep) { toast("Choose a TV Guide to finish – My Provider if unsure"); return }
        @Suppress("DEPRECATION") super.onBackPressed()
    }

    /** While loading, nothing in the form can be changed. */
    private fun setFormLocked(locked: Boolean) {
        val ids = intArrayOf(R.id.name, R.id.server, R.id.user, R.id.pass, R.id.m3u, R.id.epg, R.id.tabXtream, R.id.tabM3u, R.id.save, R.id.restore, R.id.phone)
        for (id in ids) findViewById<android.view.View>(id)?.let { v ->
            v.isEnabled = !locked
            v.isFocusable = !locked
            v.alpha = if (locked) 0.45f else 1f
        }
        if (locked) {
            currentFocus?.clearFocus()
            (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).hideSoftInputFromWindow(window.decorView.windowToken, 0)
        } else findViewById<android.view.View>(R.id.save).requestFocus()
    }

    private fun goHome() {
        startActivity(Intent(this, HomeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
        finish()
    }
}

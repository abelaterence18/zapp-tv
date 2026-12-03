package com.zapptv.ui

import android.content.Intent
import android.os.Bundle
import android.widget.Button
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
            if (firstInstall) steps.show(true)
            else { title.text = "Add a playlist"; sub.text = "Enter the login details from your IPTV provider." }
        }
        tabX.post { tabX.requestFocus() }
        findViewById<android.view.View>(R.id.guideProvider).setOnClickListener { finishWithGuide(Prefs.GUIDE_PROVIDER) }
        findViewById<android.view.View>(R.id.guideOwn).setOnClickListener {
            Dialogs.input(this, "Your TV Guide link", "", hint = "https://…/guide.xml.gz") { link ->
                val u = link.trim()
                if (!u.startsWith("http://") && !u.startsWith("https://")) { toast("That is not a link – it starts with http:// or https://"); return@input }
                val l = com.zapptv.epg.EpgSources.list().filter { it.type != com.zapptv.epg.EpgSources.URL || it.value != u }.toMutableList()
                l.add(com.zapptv.epg.EpgSources.Entry(com.zapptv.epg.EpgSources.URL, u))
                com.zapptv.epg.EpgSources.save(l)
                finishWithGuide(Prefs.GUIDE_OWN)
            }
        }
        findViewById<android.view.View>(R.id.guideCloud).setOnClickListener {
            Dialogs.input(this, "Zapp Cloud Guide key", "", hint = "ZAPP-XXXXX-XXXXX-XXXXX-XXXXX") { k ->
                if (!com.zapptv.epg.CloudGuide.validKey(k)) { toast("That key is not complete – it has 4 groups of 5 after ZAPP"); return@input }
                Prefs.cloudKey = k.trim().uppercase()
                finishWithGuide(Prefs.GUIDE_CLOUD)
            }
        }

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
                    // a new box: step 2 – where the TV Guide comes from; otherwise the guide loads in the background
                    if (firstInstall && editId == 0L) showGuideStep()
                    else { startGuide(); goHome() }
                } else {
                    status.text = "Could not load playlist: ${r.exceptionOrNull()?.message}"
                }
            }
        }
    }

    /** step 2 on a new box: three clear choices for the TV Guide */
    private fun showGuideStep() {
        guideStep = true
        findViewById<android.view.View>(R.id.formScroll).show(false)
        findViewById<android.view.View>(R.id.guideBox).show(true)
        findViewById<TextView>(R.id.step1).apply { setBackgroundResource(R.drawable.step_off); text = "✓  Playlist"; setTextColor(attrColor(R.attr.zTextDim)) }
        findViewById<TextView>(R.id.step2).apply { setBackgroundResource(R.drawable.step_on); setTextColor(0xFFFFFFFF.toInt()) }
        findViewById<TextView>(R.id.title).text = "Almost done"
        findViewById<TextView>(R.id.subtitle).text = "Your playlist is in. One last choice: where your TV Guide comes from."
        findViewById<android.view.View>(R.id.guideProvider).post { findViewById<android.view.View>(R.id.guideProvider).requestFocus() }
    }

    private fun finishWithGuide(mode: Int) {
        Prefs.epgMode = mode
        startGuide()
        goHome()
    }

    /** the TV Guide loads in the background: watching can start right away */
    private fun startGuide() {
        val ctx = applicationContext
        ProcessLifecycleOwner.get().lifecycleScope.launch { EpgImporter.importAll(ctx) }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // step 2 is the last step of the setup: the choice finishes it (My Provider if you just want to start)
        if (guideStep) { toast("Choose a TV Guide to finish – My Provider if unsure"); return }
        @Suppress("DEPRECATION") super.onBackPressed()
    }

    /** While loading, nothing in the form can be changed. */
    private fun setFormLocked(locked: Boolean) {
        val ids = intArrayOf(R.id.name, R.id.server, R.id.user, R.id.pass, R.id.m3u, R.id.epg, R.id.tabXtream, R.id.tabM3u, R.id.save, R.id.restore)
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

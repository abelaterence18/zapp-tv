package com.zapptv.ui

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import android.widget.TextView
import android.view.View
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import com.zapptv.backup.AppUpdater
import com.zapptv.backup.Backup
import com.zapptv.core.Norm
import com.zapptv.data.EpgOverride
import com.zapptv.data.Importer
import com.zapptv.data.Scheduler
import com.zapptv.data.LiveChannel
import com.zapptv.data.Playlist
import com.zapptv.data.Repo
import com.zapptv.epg.EpgImporter
import com.zapptv.epg.EpgRepo
import com.zapptv.player.PlayerHub
import kotlinx.coroutines.launch
import coil.load
import java.util.Locale
import kotlin.random.Random

object TrackUi {
    fun audio(a: Activity) = pick(a, C.TRACK_TYPE_AUDIO, "Audio track")
    fun subtitles(a: Activity, extra: (() -> Unit)? = null) = pick(a, C.TRACK_TYPE_TEXT, "Subtitles", extra)

    private fun label(f: Format, i: Int): String {
        val lang = f.language?.takeIf { it.isNotEmpty() && it != "und" }?.let { Locale(it).displayLanguage }
        val parts = ArrayList<String>()
        parts.add(f.label ?: lang ?: "Track ${i + 1}")
        if (f.label != null && lang != null && !f.label!!.contains(lang, true)) parts.add(lang)
        if (f.channelCount > 0) parts.add(when (f.channelCount) { 1 -> "mono"; 2 -> "stereo"; 6 -> "5.1"; 8 -> "7.1"; else -> "${f.channelCount}ch" })
        f.sampleMimeType?.substringAfter('/')?.let { if (it.length < 12) parts.add(it) }
        return parts.joinToString(" • ")
    }

    private fun pick(a: Activity, type: Int, title: String, extra: (() -> Unit)? = null) {
        val p = PlayerHub.player()
        val labels = ArrayList<String>()
        val refs = ArrayList<Pair<Tracks.Group, Int>>()
        if (type == C.TRACK_TYPE_TEXT) labels.add(if (PlayerHub.external != null) "Off  (now: ${PlayerHub.external?.label})" else "Off")
        for (g in p.currentTracks.groups) {
            if (g.type != type) continue
            for (i in 0 until g.length) {
                if (!g.isTrackSupported(i)) continue
                labels.add((if (g.isTrackSelected(i)) "✓ " else "") + label(g.getTrackFormat(i), refs.size))
                refs.add(g to i)
            }
        }
        if (extra != null) labels.add("Search Subtitles Online…")
        if (refs.isEmpty() && extra == null) { Toast.makeText(a, "No ${title.lowercase()} options in this stream", Toast.LENGTH_SHORT).show(); return }
        Dialogs.choose(a, title, labels) { w ->
            if (extra != null && w == labels.size - 1) { extra(); return@choose }
            val b = p.trackSelectionParameters.buildUpon()
            if (type == C.TRACK_TYPE_TEXT) PlayerHub.external = null
            if (type == C.TRACK_TYPE_TEXT && w == 0) b.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            else {
                val idx = if (type == C.TRACK_TYPE_TEXT) w - 1 else w
                if (idx !in refs.indices) return@choose
                val (g, i) = refs[idx]
                b.setTrackTypeDisabled(type, false).setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, i))
            }
            p.trackSelectionParameters = b.build()
            // Live TV remembers your choice while you zap (it starts off again after a restart)
            if (type == C.TRACK_TYPE_TEXT && PlayerHub.playingLive) PlayerHub.liveSubsOn = w != 0
        }
    }
}

object EpgPicker {
    fun pick(a: BaseActivity, pl: Playlist, ch: LiveChannel, done: () -> Unit) {
        Dialogs.input(a, "Search TV Guide for…", Norm.parse(ch.name).norm) { q ->
            a.lifecycleScope.launch {
                val key = Norm.parse(q).key
                val res = Repo.db.epg().searchChannels("%$key%", "%${q.trim()}%")
                if (res.isEmpty()) {
                    a.toast(if (Repo.db.epg().channelCount() == 0) "No TV Guide loaded yet. Add countries in Settings → TV Guide." else "No guide channel matches \"$q\"")
                    return@launch
                }
                Dialogs.choose(a, "Choose guide channel", res.map { "${it.name}   [${it.country.ifEmpty { "?" }}]   ${it.id}" }) { w ->
                    val e = res[w]
                    a.lifecycleScope.launch {
                        Repo.db.user().putOverride(EpgOverride(pl.id, ch.streamId, e.id))
                        Repo.db.live().setEpg(pl.id, ch.streamId, e.id)
                        EpgRepo.clearCache()
                        val has = Repo.db.epg().upcoming(e.id, System.currentTimeMillis(), 1).isNotEmpty()
                        a.toast(if (has) "Linked to ${e.name}" else "Linked to ${e.name}. Programmes will appear after the next guide update.")
                        done()
                        if (!has) ProcessLifecycleOwner.get().lifecycleScope.launch { EpgImporter.importAll(a.applicationContext) }
                    }
                }
            }
        }
    }
}

object UpdateUi {
    /** release waiting for the "allow installs" permission; installation continues by itself when you come back */
    var waiting: AppUpdater.Release? = null

    fun resumeIfAllowed(a: BaseActivity) {
        val r = waiting ?: return
        if (AppUpdater.canInstall(a)) { waiting = null; install(a, r) }
    }

    fun install(a: BaseActivity, r: AppUpdater.Release) {
        if (!AppUpdater.canInstall(a)) {
            waiting = r
            a.toast("Allow Zapp to install updates – the update continues by itself when you come back")
            AppUpdater.openInstallPermission(a)
            return
        }
        val box = android.widget.LinearLayout(a).apply { orientation = android.widget.LinearLayout.VERTICAL; setPadding(a.dp(24), a.dp(20), a.dp(24), a.dp(8)) }
        val label = android.widget.TextView(a).apply { text = "Downloading ${r.name}…  0%"; textSize = 16f; setTextColor(0xFFFFFFFF.toInt()) }
        val bar = android.widget.ProgressBar(a, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100; progress = 0 }
        box.addView(label); box.addView(bar, android.widget.LinearLayout.LayoutParams(a.dp(360), a.dp(10)).apply { topMargin = a.dp(14) })
        val d = AlertDialog.Builder(a).setTitle("Updating Zapp").setView(box).setCancelable(false)
            .setPositiveButton("Keep Waiting", null).setNegativeButton("Try Again", null).show()
        val wait = d.getButton(AlertDialog.BUTTON_POSITIVE); val again = d.getButton(AlertDialog.BUTTON_NEGATIVE)
        fun buttons(on: Boolean) { val v = if (on) android.view.View.VISIBLE else android.view.View.GONE; wait.visibility = v; again.visibility = v }
        buttons(false)
        a.lifecycleScope.launch {
            try {
                // pressed again while Android still installs: show that, do not start all over
                if (!AppUpdater.installing(r))
                    AppUpdater.downloadAndInstall(a, r) { pct -> a.runOnUiThread { bar.progress = pct; label.text = "Downloading ${r.name}…  $pct%" } }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { a.toast("Update failed: ${e.message}"); d.dismiss(); return@launch }
            // Android closes Zapp when it is done. Until then this stays, because a slow box shows nothing itself for a minute or two
            label.text = "Installing ${r.name}…\n\nThis can take a minute or two. Zapp closes and opens again by itself."
            bar.isIndeterminate = true
            d.setCancelable(true)          // BACK hides the message; the install goes on
            wait.setOnClickListener { buttons(false) }
            again.setOnClickListener { AppUpdater.install.value = null; d.dismiss(); install(a, r) }
            val t0 = System.currentTimeMillis()
            var asked = 0
            while (d.isShowing) {
                if (AppUpdater.install.value?.problem != null) { d.dismiss(); break }       // the reason is shown by the receiver
                // after 90 seconds, and every 90 after that, you can start again
                val n = ((System.currentTimeMillis() - t0) / 90_000L).toInt()
                if (n > asked) { asked = n; buttons(true); wait.requestFocus() }
                kotlinx.coroutines.delay(500)
            }
        }
    }
}

object BackupUi {
    const val REQ_OPEN = 4711
    private var pendingDone: (() -> Unit)? = null

    private fun askNewPassword(a: Activity, onOk: (String) -> Unit) {
        Dialogs.input(a, "Choose a backup password (min 4 characters)", "", "you need it to restore", password = true) { p1 ->
            if (p1.length < 4) { Toast.makeText(a, "Password too short", Toast.LENGTH_SHORT).show(); return@input }
            Dialogs.input(a, "Repeat password", "", "", password = true) { p2 ->
                if (p1 != p2) Toast.makeText(a, "Passwords do not match", Toast.LENGTH_SHORT).show() else onOk(p1)
            }
        }
    }

    fun saveToFile(a: BaseActivity) {
        askNewPassword(a) { pw ->
            a.lifecycleScope.launch {
                try {
                    val where = Backup.saveToDownloads(a, Backup.encrypted(pw))
                    Dialogs.info(a, "Backup saved", "Saved to $where\n\nCopy it to a USB stick or another box and use Restore → From file. Or use \"Send to another box\" for a direct transfer.")
                } catch (e: Exception) { a.toast("Backup failed: ${e.message}") }
            }
        }
    }

    /** One ready-to-watch file of everything on this box (opens straight into Zapp on another box). */
    fun exportAll(a: BaseActivity) {
        Dialogs.input(a, "Password for the file (leave empty for none)", "", "protects your logins inside the file", password = true) { pw ->
            val msg = android.widget.TextView(a).apply { text = "Starting…"; textSize = 17f; setTextColor(0xFFFFFFFF.toInt()); setPadding(a.dp(26), a.dp(22), a.dp(26), a.dp(22)) }
            val d = AlertDialog.Builder(a).setTitle("Exporting").setView(msg).setCancelable(false).show()
            a.lifecycleScope.launch {
                try {
                    val where = com.zapptv.backup.FullExport.export(a.applicationContext, pw.trim()) { s -> a.runOnUiThread { msg.text = s } }
                    d.dismiss()
                    Dialogs.info(a, "Export ready", "Saved to $where\n\nSend this file to the other box (e.g. with a file transfer app or a USB stick) and open it there – Zapp switches to it straight away, ready to watch." +
                        if (pw.isBlank()) "\n\nThe file has no password: keep it private, it contains your logins." else "")
                } catch (e: Exception) { d.dismiss(); a.toast("Export failed: ${e.message}") }
            }
        }
    }

    private fun openFull(a: BaseActivity, uri: Uri) {
        a.startActivity(Intent(a, ImportActivity::class.java).setData(uri))
    }

    fun sendToBox(a: BaseActivity) {
        val code = String.format("%06d", Random.nextInt(0, 1_000_000))
        a.lifecycleScope.launch {
            try {
                Backup.startSending(Backup.encrypted(code))
                AlertDialog.Builder(a).setTitle("Send to another box")
                    .setMessage("On the other box open Zapp → Restore backup → From another box, and enter:\n\nAddress:  ${Backup.localIp()}\nCode:  $code\n\nKeep this window open until the other box has finished.")
                    .setPositiveButton("Done") { _, _ -> Backup.stopSending() }
                    .setOnDismissListener { Backup.stopSending() }
                    .show()
            } catch (e: Exception) { a.toast("Could not start transfer: ${e.message}") }
        }
    }

    fun restoreMenu(a: BaseActivity, onDone: () -> Unit) {
        Dialogs.choose(a, "Restore backup", listOf("From another box (home network)", "From a file on this box", "From a web link (URL)")) { w ->
            when (w) {
                0 -> Dialogs.input(a, "Address shown on the other box", "192.168.1.", "e.g. 192.168.1.20") { ip ->
                    Dialogs.input(a, "6-digit code", "", "", number = true) { code ->
                        a.lifecycleScope.launch {
                            try { finish(a, Backup.restore(a, Backup.receive(ip), code.trim()), onDone) }
                            catch (e: Exception) { a.toast("Restore failed: ${e.message}") }
                        }
                    }
                }
                1 -> fromFile(a, onDone)
                2 -> Dialogs.input(a, "Backup file URL", "https://") { url ->
                    a.lifecycleScope.launch {
                        try {
                            val blob = Backup.fromUrl(url.trim())
                            askPasswordAndRestore(a, blob, onDone)
                        } catch (e: Exception) { a.toast("Download failed: ${e.message}") }
                    }
                }
            }
        }
    }

    private fun fromFile(a: BaseActivity, onDone: () -> Unit) {
        val files = Backup.localFiles(a)
        val labels = files.map { "${it.name}  (${Fmt.ago(it.lastModified())})" } + "Browse with file picker…"
        Dialogs.choose(a, "Choose backup file", labels) { w ->
            if (w < files.size) {
                if (files[w].name.endsWith(com.zapptv.backup.FullExport.EXT)) openFull(a, Uri.fromFile(files[w]))
                else askPasswordAndRestore(a, files[w].readBytes(), onDone)
            } else {
                val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                if (i.resolveActivity(a.packageManager) == null) {
                    a.toast("This box has no file picker. Put the .ztv file in the Download folder, or use \"From another box\".")
                    return@choose
                }
                pendingDone = onDone
                @Suppress("DEPRECATION")
                a.startActivityForResult(i, REQ_OPEN)
            }
        }
    }

    /** Called from BaseActivity.onActivityResult */
    fun onResult(a: BaseActivity, data: Intent?) {
        val uri = data?.data ?: return
        val done = pendingDone ?: {}
        a.lifecycleScope.launch {
            if (com.zapptv.backup.FullExport.inspect(a, uri) != null) { openFull(a, uri); return@launch }
            try { askPasswordAndRestore(a, Backup.readUri(a, uri), done) } catch (e: Exception) { a.toast("Cannot read file: ${e.message}") }
        }
    }

    private fun askPasswordAndRestore(a: BaseActivity, blob: ByteArray, onDone: () -> Unit) {
        Dialogs.input(a, "Backup password", "", "", password = true) { pw ->
            a.lifecycleScope.launch {
                try { finish(a, Backup.restore(a, blob, pw), onDone) } catch (e: Exception) { a.toast(e.message ?: "Restore failed") }
            }
        }
    }

    private fun finish(a: BaseActivity, count: Int, onDone: () -> Unit) {
        a.toast("Restored $count playlist(s). Loading channels…")
        val ctx = a.applicationContext
        ProcessLifecycleOwner.get().lifecycleScope.launch { com.zapptv.sync.Updates.run(ctx, com.zapptv.sync.UpdatePlan.ALL, true) }
        onDone()
    }
}

object SpeedTestUi {
    fun show(a: BaseActivity) {
        val vpn = com.zapptv.core.NetInfo.isVpn(a)
        val v = a.layoutInflater.inflate(com.zapptv.R.layout.dialog_speed, null)
        val icon = v.findViewById<android.widget.ImageView>(com.zapptv.R.id.spIcon)
        icon.setImageResource(if (vpn) com.zapptv.R.drawable.ic_shield else com.zapptv.R.drawable.ic_globe)
        androidx.core.widget.ImageViewCompat.setImageTintList(icon, android.content.res.ColorStateList.valueOf(if (vpn) 0xFF2ECC71.toInt() else 0xFFFFFFFF.toInt()))
        val where = v.findViewById<TextView>(com.zapptv.R.id.spWhere)
        val speed = v.findViewById<TextView>(com.zapptv.R.id.spSpeed)
        val phase = v.findViewById<TextView>(com.zapptv.R.id.spPhase)
        val ping = v.findViewById<TextView>(com.zapptv.R.id.spPing)
        val server = v.findViewById<TextView>(com.zapptv.R.id.spServer)
        val ipV = v.findViewById<TextView>(com.zapptv.R.id.spIp)
        val vBox = v.findViewById<View>(com.zapptv.R.id.spVerdictBox)
        val vDot = v.findViewById<View>(com.zapptv.R.id.spDot)
        val vText = v.findViewById<TextView>(com.zapptv.R.id.spVerdict)
        val bar = SmoothBar(a, a.attrColor(com.zapptv.R.attr.zAccent))
        v.findViewById<android.widget.FrameLayout>(com.zapptv.R.id.spBar).addView(bar, android.widget.FrameLayout.LayoutParams(-1, -1))
        val d = AlertDialog.Builder(a).setView(v).setPositiveButton("Test Again", null).setNegativeButton("Close", null).show()
        val sw = a.resources.displayMetrics.widthPixels
        d.window?.setLayout(minOf(a.dp(600), (sw * 0.9).toInt()), android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
        val again = d.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
        fun ms(x: Long) = if (x >= 0) "$x ms" else "No answer"
        var job: kotlinx.coroutines.Job? = null
        fun run() {
            job?.cancel()
            again.isEnabled = false; again.alpha = 0.4f
            speed.text = "–"; ping.text = "–"; server.text = "–"; ipV.text = "–"
            phase.text = "Measuring…"; vBox.visibility = View.INVISIBLE
            bar.set(-1f)
            job = a.lifecycleScope.launch {
                val head = if (vpn) "VPN Active" else "Direct Connection"
                where.text = "$head  ·  finding your location…"
                val ip = com.zapptv.core.NetInfo.ipInfo()
                where.text = listOfNotNull(head, ip?.let { "${countryName(it.country)} via ${it.datacenter}" }).joinToString("  ·  ")
                ipV.text = ip?.ip ?: "Unknown"
                ping.text = ms(com.zapptv.core.NetInfo.latency("https://www.cloudflare.com/cdn-cgi/trace"))
                val host = Repo.active()?.let { Repo.creds(it).server }.orEmpty()
                server.text = if (host.isEmpty()) "–" else ms(com.zapptv.core.NetInfo.latency(host))
                phase.text = "Download"
                val t0 = System.currentTimeMillis()
                bar.set(0f)
                val mbps = com.zapptv.core.NetInfo.downloadMbps { cur ->
                    a.runOnUiThread {
                        speed.text = String.format(java.util.Locale.US, "%.1f", cur)
                        bar.set(((System.currentTimeMillis() - t0) / 10_000f).coerceAtMost(0.98f))
                    }
                }
                speed.text = String.format(java.util.Locale.US, "%.1f", mbps)
                bar.set(1f)
                val (c, t) = when {
                    mbps >= 25 -> 0xFF2ECC71.toInt() to "Excellent  ·  4K and Full HD play smoothly"
                    mbps >= 10 -> 0xFF2ECC71.toInt() to "Good  ·  HD plays smoothly"
                    mbps >= 5 -> 0xFFFFB020.toInt() to "Fair  ·  choose the Stable buffer in Settings → Player"
                    else -> 0xFFFF5252.toInt() to "Slow  ·  expect buffering, try another VPN server"
                }
                androidx.core.view.ViewCompat.setBackgroundTintList(vDot, android.content.res.ColorStateList.valueOf(c))
                vText.text = t; vBox.visibility = View.VISIBLE
                phase.text = "Download speed"
                again.isEnabled = true; again.alpha = 1f
            }
        }
        again.setOnClickListener { run() }
        d.setOnDismissListener { job?.cancel() }
        run()
    }

    private fun countryName(code: String): String =
        if (code.length == 2) java.util.Locale("", code).getDisplayCountry(java.util.Locale.ENGLISH).ifEmpty { code } else code
}

object AppExit {
    fun quit(a: Activity) {
        PlayerHub.release()
        Backup.stopSending()
        a.finishAffinity()
        android.os.Process.killProcess(android.os.Process.myPid())
    }
}

/** Cinema-style subtitle looks, applied to embedded and downloaded subtitles alike. */
object SubStyle {
    val NAMES = listOf("Cinema (white, black outline)", "Cinema yellow", "Streaming (white, soft shadow)", "Boxed (white on dark box)")
    val POSITIONS = listOf("Low", "Normal", "Higher")
    fun apply(sv: androidx.media3.ui.SubtitleView) {
        val tf = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
        val st = when (com.zapptv.core.Prefs.subsStyle) {
            1 -> androidx.media3.ui.CaptionStyleCompat(0xFFFFE14D.toInt(), 0, 0, androidx.media3.ui.CaptionStyleCompat.EDGE_TYPE_OUTLINE, 0xFF000000.toInt(), tf)
            2 -> androidx.media3.ui.CaptionStyleCompat(0xFFFFFFFF.toInt(), 0, 0, androidx.media3.ui.CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW, 0xE6000000.toInt(), tf)
            3 -> androidx.media3.ui.CaptionStyleCompat(0xFFFFFFFF.toInt(), 0xB3000000.toInt(), 0, androidx.media3.ui.CaptionStyleCompat.EDGE_TYPE_NONE, 0, tf)
            else -> androidx.media3.ui.CaptionStyleCompat(0xFFFFFFFF.toInt(), 0, 0, androidx.media3.ui.CaptionStyleCompat.EDGE_TYPE_OUTLINE, 0xFF000000.toInt(), tf)
        }
        sv.setApplyEmbeddedStyles(false)
        sv.setApplyEmbeddedFontSizes(false)
        sv.setStyle(st)
        sv.setFractionalTextSize(when (com.zapptv.core.Prefs.subsSize) { 0 -> 0.045f; 2 -> 0.068f; 3 -> 0.085f; else -> 0.056f })
        sv.setBottomPaddingFraction(when (com.zapptv.core.Prefs.subsPosition) { 0 -> 0.04f; 2 -> 0.16f; else -> 0.08f })
    }
}

/** "Update now" window: one real percentage while working, then a summary. BACK or Hide closes it – the update carries on. */
object RefreshUi {
    /**
     * Updates the playlist you are watching and its TV Guide; all = every playlist on this TV.
     * restart: the guide source just changed – a running update is stopped and the guide comes from the new source.
     */
    fun run(a: BaseActivity, playlist: Boolean = true, guide: Boolean = true, restart: Boolean = false, all: Boolean = false) {
        val pad = a.dp(22)
        val box = android.widget.LinearLayout(a).apply { orientation = android.widget.LinearLayout.VERTICAL; setPadding(pad, pad, pad, a.dp(8)); gravity = android.view.Gravity.CENTER_HORIZONTAL }
        val ring = RingDrawable(a, a.attrColor(com.zapptv.R.attr.zAccent))
        val ringView = android.widget.ImageView(a).apply { setImageDrawable(ring) }
        val done = android.widget.TextView(a).apply { text = "✓"; textSize = 46f; setTextColor(0xFF4CAF50.toInt()); visibility = android.view.View.GONE; gravity = android.view.Gravity.CENTER }
        val what = when { playlist && guide -> "Updating Playlist + TV Guide"; playlist -> "Updating Playlist"; guide -> "Updating TV Guide"; else -> "Updating" }
        val title = android.widget.TextView(a).apply { text = what; textSize = 20f; setTextColor(0xFFFFFFFF.toInt()); setPadding(0, a.dp(12), 0, a.dp(4)); gravity = android.view.Gravity.CENTER }
        val stage = android.widget.TextView(a).apply { text = "Starting…"; textSize = 14f; setTextColor(0xFFB0BEC5.toInt()); gravity = android.view.Gravity.CENTER; minLines = 2 }
        val bar = SmoothBar(a, a.attrColor(com.zapptv.R.attr.zAccent))
        box.addView(ringView, a.dp(72), a.dp(72)); box.addView(done)
        box.addView(title); box.addView(stage)
        box.addView(bar, android.widget.LinearLayout.LayoutParams(a.dp(320), a.dp(6)).apply { topMargin = a.dp(12) })
        bar.set(0f)
        val d = AlertDialog.Builder(a).setView(box).setCancelable(true)
            .setNegativeButton("Hide (Keeps Updating)", null)
            .setPositiveButton("Close", null).show()
        d.setCanceledOnTouchOutside(false)
        d.getButton(android.content.DialogInterface.BUTTON_POSITIVE).visibility = android.view.View.GONE
        val ctx = a.applicationContext
        val watch = a.lifecycleScope.launch {
            while (true) {
                com.zapptv.sync.Updates.poll(ctx)
                val u = com.zapptv.sync.UpdatePlan.state.value
                val p = Importer.state.value; val g = EpgImporter.state.value
                val since = if (u.running && u.startedAt > 0) u.startedAt else 0L
                val secs = if (since > 0) (System.currentTimeMillis() - since) / 1000 else 0
                val time = if (secs >= 60) "${secs / 60} min ${secs % 60} s" else "$secs s"
                val f = if (u.running) maxOf(0f, u.progress) else 0f
                val txt = (if (p.running) p.stage else if (g.running) g.stage else "Working…") + "\n$time"
                if (stage.text.toString() != txt) stage.text = txt
                ring.to(f); bar.set(f)
                kotlinx.coroutines.delay(500)
            }
        }
        d.setOnDismissListener { watch.cancel() }
        ProcessLifecycleOwner.get().lifecycleScope.launch {
            val mine = if (all) null else Repo.active()
            val err = if (!playlist && !guide) {
                // an update is already running: just follow it
                com.zapptv.sync.Updates.awaitIdle(ctx)
                com.zapptv.sync.UpdatePlan.state.value.error
            } else if (restart) com.zapptv.sync.Updates.restartGuide(ctx, mine?.id ?: 0L)
            else com.zapptv.sync.Updates.run(ctx, if (!playlist) 0L else mine?.id ?: com.zapptv.sync.UpdatePlan.ALL, guide, scope = mine?.id ?: 0L)
            // a manual update counts as the latest one: the automatic schedule starts again from now
            val every = Repo.db.playlists().all()
            if (playlist && (mine == null || every.size == 1)) try { Scheduler.restartFromNow(ctx) } catch (_: Exception) {}
            val shown = if (mine == null) every else every.filter { it.id == mine.id }
            val summary = buildString {
                for (pl in shown) append("${pl.name}:  ${"%,d".format(pl.liveCount)} channels • ${"%,d".format(pl.movieCount)} movies • ${"%,d".format(pl.seriesCount)} series\n")
                if (guide) append(EpgImporter.state.value.stage).append('\n')
            }
            a.runOnUiThread {
                watch.cancel()
                if (!d.isShowing) return@runOnUiThread   // the top button shows 100 % instead
                ring.to(1f); bar.set(1f)
                ringView.postDelayed({
                    if (!d.isShowing) return@postDelayed
                    ringView.visibility = android.view.View.GONE; bar.visibility = android.view.View.GONE
                    done.visibility = android.view.View.VISIBLE
                    if (err.isNotEmpty()) { done.text = "!"; done.setTextColor(0xFFFFA726.toInt()) }
                    done.scaleX = 0.3f; done.scaleY = 0.3f
                    done.animate().scaleX(1f).scaleY(1f).setDuration(250).start()
                    val u = com.zapptv.sync.UpdatePlan.state.value
                val stopped = u.finishedAt == 0L || u.finishedAt < u.startedAt
                title.text = when { stopped -> "Update paused"; err.isEmpty() -> "Update complete"; else -> "Update finished with problems" }
                if (stopped) { done.text = "…"; done.setTextColor(0xFFFFA726.toInt()) }
                    stage.text = if (stopped) "It continues by itself the next time Zapp opens." else (err + "\n" + summary).trim()
                    d.getButton(android.content.DialogInterface.BUTTON_NEGATIVE).visibility = android.view.View.GONE
                    d.getButton(android.content.DialogInterface.BUTTON_POSITIVE).apply { visibility = android.view.View.VISIBLE; requestFocus() }
                }, 600)
            }
        }
    }
}

/**
 * Long press OK on a channel, film or series: one clear card – picture, name, and a single big button to add it to
 * (or take it out of) Favourites. Confirms in place and closes by itself.
 */
object FavSheet {
    fun show(a: BaseActivity, playlistId: Long, kind: Int, id: String, name: String, image: String,
             extras: List<Pair<String, () -> Unit>> = emptyList(), onChanged: ((Boolean) -> Unit)? = null) {
        a.lifecycleScope.launch {
            val fav = try { Repo.db.user().isFav(playlistId, kind, id) > 0 } catch (_: Exception) { false }
            val v = a.layoutInflater.inflate(com.zapptv.R.layout.dialog_fav, null)
            val live = kind == com.zapptv.data.Kind.LIVE
            v.findViewById<View>(com.zapptv.R.id.favArtBox).layoutParams.apply { width = a.dp(if (live) 64 else 44); height = a.dp(if (live) 40 else 64) }
            v.findViewById<android.widget.ImageView>(com.zapptv.R.id.favArt).apply {
                scaleType = if (live) android.widget.ImageView.ScaleType.FIT_CENTER else android.widget.ImageView.ScaleType.CENTER_CROP
                if (live) setPadding(a.dp(5), a.dp(4), a.dp(5), a.dp(4))
                clipToOutline = true
                load(image.ifEmpty { null }) { size(240, 360); error(if (live) com.zapptv.R.drawable.ic_tv else com.zapptv.R.drawable.ic_movie) }
            }
            v.findViewById<TextView>(com.zapptv.R.id.favKind).text = when (kind) { com.zapptv.data.Kind.LIVE -> "CHANNEL"; com.zapptv.data.Kind.MOVIE -> "MOVIE"; else -> "SERIES" }
            v.findViewById<TextView>(com.zapptv.R.id.favName).text = name
            val state = v.findViewById<TextView>(com.zapptv.R.id.favState)
            val icon = v.findViewById<android.widget.ImageView>(com.zapptv.R.id.favIcon)
            val text = v.findViewById<TextView>(com.zapptv.R.id.favBtnText)
            state.text = if (fav) "★  In your Favourites" else "Not in your Favourites yet"
            icon.setImageResource(if (fav) com.zapptv.R.drawable.ic_star_outline else com.zapptv.R.drawable.ic_star)
            text.text = if (fav) "Remove from Favourites" else "Add to Favourites"
            val d = AlertDialog.Builder(a).setView(v).show()
            d.window?.setLayout(minOf(a.dp(360), (a.resources.displayMetrics.widthPixels * 0.9).toInt()), android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
            // the other things you can do with it, as quieter buttons under the main one
            val box = v.findViewById<android.widget.LinearLayout>(com.zapptv.R.id.favExtras)
            for ((label, act) in extras) {
                val b = a.layoutInflater.inflate(com.zapptv.R.layout.item_fav_extra, box, false) as TextView
                b.text = label
                b.setOnClickListener { d.dismiss(); act() }
                box.addView(b)
            }
            val btn = v.findViewById<View>(com.zapptv.R.id.favBtn)
            btn.setOnClickListener {
                btn.isEnabled = false
                a.lifecycleScope.launch {
                    try {
                        if (fav) Repo.db.user().removeFav(playlistId, kind, id)
                        else Repo.db.user().addFav(com.zapptv.data.Favorite(playlistId, kind, id, name, image, System.currentTimeMillis()))
                    } catch (_: Exception) { btn.isEnabled = true; return@launch }
                    onChanged?.invoke(!fav)
                    // confirmed in place, then the card closes by itself
                    icon.setImageResource(if (fav) com.zapptv.R.drawable.ic_star_outline else com.zapptv.R.drawable.ic_star)
                    text.text = if (fav) "Removed from Favourites" else "Added to Favourites"
                    state.text = if (fav) "Not in your Favourites" else "★  In your Favourites"
                    v.postDelayed({ if (d.isShowing) d.dismiss() }, 700)
                }
            }
            btn.requestFocus()
        }
    }
}

/**
 * Options as one page of small tiles (icon + name), so everything is seen at once – no scrolling through a list.
 * Each item: label, icon, action. Four per row; the first tile has the focus.
 */
object OptionGrid {
    class Item(val label: String, val icon: Int, val action: () -> Unit)

    fun show(a: BaseActivity, title: String, sub: String?, logo: String?, items: List<Item>, cols: Int = 4) {
        val v = a.layoutInflater.inflate(com.zapptv.R.layout.dialog_options, null)
        v.findViewById<TextView>(com.zapptv.R.id.optTitle).text = title
        v.findViewById<TextView>(com.zapptv.R.id.optSub).apply { text = sub.orEmpty(); show(!sub.isNullOrEmpty()) }
        val logoV = v.findViewById<android.widget.ImageView>(com.zapptv.R.id.optLogo)
        if (logo == null) (logoV.parent as View).visibility = View.GONE
        else logoV.load(logo.ifEmpty { null }) { size(160, 100); error(com.zapptv.R.drawable.ic_tv) }
        val grid = v.findViewById<android.widget.LinearLayout>(com.zapptv.R.id.optGrid)
        val d = AlertDialog.Builder(a).setView(v).create()
        var first: View? = null
        items.chunked(cols).forEach { rowItems ->
            val row = android.widget.LinearLayout(a).apply { orientation = android.widget.LinearLayout.HORIZONTAL }
            for (it in rowItems) {
                val t = a.layoutInflater.inflate(com.zapptv.R.layout.item_option_tile, row, false)
                t.findViewById<android.widget.ImageView>(com.zapptv.R.id.tileIcon).setImageResource(it.icon)
                t.findViewById<TextView>(com.zapptv.R.id.tileText).text = it.label
                t.setOnClickListener { _ -> d.dismiss(); it.action() }
                row.addView(t)
                if (first == null) first = t
            }
            // a short last row keeps the same tile size
            repeat(cols - rowItems.size) { row.addView(View(a), android.widget.LinearLayout.LayoutParams(0, 1, 1f).apply { setMargins(a.dp(4), 0, a.dp(4), 0) }) }
            grid.addView(row)
        }
        d.show()
        d.window?.setLayout(minOf(a.dp(cols * 132 + 44), (a.resources.displayMetrics.widthPixels * 0.92).toInt()), android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
        grid.post { first?.requestFocus() }
    }
}

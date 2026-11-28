package com.zapptv.ui

import android.app.Activity
import android.content.Intent
import android.widget.Toast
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
import com.zapptv.data.LiveChannel
import com.zapptv.data.Playlist
import com.zapptv.data.Repo
import com.zapptv.epg.EpgImporter
import com.zapptv.epg.EpgRepo
import com.zapptv.player.PlayerHub
import kotlinx.coroutines.launch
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
        if (type == C.TRACK_TYPE_TEXT) labels.add("Off")
        for (g in p.currentTracks.groups) {
            if (g.type != type) continue
            for (i in 0 until g.length) {
                if (!g.isTrackSupported(i)) continue
                labels.add((if (g.isTrackSelected(i)) "✓ " else "") + label(g.getTrackFormat(i), refs.size))
                refs.add(g to i)
            }
        }
        if (extra != null) labels.add("Search subtitles online…")
        if (refs.isEmpty() && extra == null) { Toast.makeText(a, "No ${title.lowercase()} options in this stream", Toast.LENGTH_SHORT).show(); return }
        Dialogs.choose(a, title, labels) { w ->
            if (extra != null && w == labels.size - 1) { extra(); return@choose }
            val b = p.trackSelectionParameters.buildUpon()
            if (type == C.TRACK_TYPE_TEXT && w == 0) b.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            else {
                val idx = if (type == C.TRACK_TYPE_TEXT) w - 1 else w
                if (idx !in refs.indices) return@choose
                val (g, i) = refs[idx]
                b.setTrackTypeDisabled(type, false).setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, i))
            }
            p.trackSelectionParameters = b.build()
        }
    }
}

object EpgPicker {
    fun pick(a: BaseActivity, pl: Playlist, ch: LiveChannel, done: () -> Unit) {
        Dialogs.input(a, "Search TV guide for…", Norm.parse(ch.name).norm) { q ->
            a.lifecycleScope.launch {
                val key = Norm.parse(q).key
                val res = Repo.db.epg().searchChannels("%$key%", "%${q.trim()}%")
                if (res.isEmpty()) {
                    a.toast(if (Repo.db.epg().channelCount() == 0) "No TV guide loaded yet. Add countries in Settings → TV Guide." else "No guide channel matches \"$q\"")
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
    fun install(a: BaseActivity, r: AppUpdater.Release) {
        if (!AppUpdater.canInstall(a)) {
            a.toast("Allow Zapp TV to install updates, then press Install again")
            AppUpdater.openInstallPermission(a)
            return
        }
        val d = AlertDialog.Builder(a).setTitle("Downloading update…").setMessage("0%").setCancelable(false).show()
        a.lifecycleScope.launch {
            try {
                AppUpdater.downloadAndInstall(a, r) { pct -> a.runOnUiThread { d.setMessage("$pct%") } }
            } catch (e: Exception) { a.toast("Update failed: ${e.message}") }
            d.dismiss()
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

    fun sendToBox(a: BaseActivity) {
        val code = String.format("%06d", Random.nextInt(0, 1_000_000))
        a.lifecycleScope.launch {
            try {
                Backup.startSending(Backup.encrypted(code))
                AlertDialog.Builder(a).setTitle("Send to another box")
                    .setMessage("On the other box open Zapp TV → Restore backup → From another box, and enter:\n\nAddress:  ${Backup.localIp()}\nCode:  $code\n\nKeep this window open until the other box has finished.")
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
                askPasswordAndRestore(a, files[w].readBytes(), onDone)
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
        try { askPasswordAndRestore(a, Backup.readUri(a, uri), done) } catch (e: Exception) { a.toast("Cannot read file: ${e.message}") }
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
        ProcessLifecycleOwner.get().lifecycleScope.launch {
            Importer.refreshAll(ctx)
            EpgImporter.importAll(ctx)
        }
        onDone()
    }
}

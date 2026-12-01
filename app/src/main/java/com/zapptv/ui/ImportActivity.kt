package com.zapptv.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.FrameLayout
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import com.zapptv.R
import com.zapptv.backup.Backup
import com.zapptv.backup.FullExport
import kotlinx.coroutines.launch

/**
 * Opens a Zapp file straight from a file manager or file-transfer app:
 *  - a ".zapp" export: the box switches to everything in it, ready to watch
 *  - an older ".ztv" backup: playlists, favourites and settings are restored (channels then load as usual)
 */
class ImportActivity : BaseActivity() {
    private var uri: Uri? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(FrameLayout(this).apply { setBackgroundResource(R.drawable.bg_screen) })
        uri = intent?.data
        val u = uri ?: run { finish(); return }
        lifecycleScope.launch {
            val info = FullExport.inspect(this@ImportActivity, u)
            if (info == null) classic(u) else confirm(u, info)
        }
    }

    private fun confirm(u: Uri, info: FullExport.Info) {
        val pls = if (info.playlists.isEmpty()) "" else "Playlists: ${info.playlists.joinToString(", ")}\n"
        AlertDialog.Builder(this).setTitle("Open Zapp file")
            .setMessage("Created ${Fmt.whenAt(info.created)}\n$pls\nThis box switches to everything in the file – playlists with all channels, movies and series, the TV Guide, favourites, progress and settings – ready to watch. What is on this box now is replaced.")
            .setPositiveButton("Import") { _, _ -> if (info.encrypted) askPassword(u) else run(u, "") }
            .setNegativeButton("Cancel") { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .show()
    }

    private fun askPassword(u: Uri) {
        Dialogs.input(this, "Password of this file", "", "", password = true) { pw -> run(u, pw) }
    }

    private fun run(u: Uri, pw: String) {
        val msg = android.widget.TextView(this).apply { text = "Starting…"; textSize = 17f; setTextColor(0xFFFFFFFF.toInt()); setPadding(dp(26), dp(22), dp(26), dp(22)) }
        val d = AlertDialog.Builder(this).setTitle("Importing").setView(msg).setCancelable(false).show()
        lifecycleScope.launch {
            try {
                FullExport.import(applicationContext, u, pw) { s -> runOnUiThread { msg.text = s } }
                d.dismiss()
                toast("Ready – everything imported")
                startActivity(Intent(this@ImportActivity, HomeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                finish()
            } catch (e: Exception) {
                d.dismiss()
                if (e.message == "Wrong password") { toast("Wrong password"); askPassword(u); return@launch }
                AlertDialog.Builder(this@ImportActivity).setTitle("Could not import").setMessage(e.message ?: "The file could not be read")
                    .setPositiveButton("OK") { _, _ -> finish() }.setOnCancelListener { finish() }.show()
            }
        }
    }

    /** an older password backup (.ztv) */
    private fun displayName(u: Uri): String = try {
        if (u.scheme == "file") u.lastPathSegment.orEmpty()
        else contentResolver.query(u, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0).orEmpty() else ""
        } ?: ""
    } catch (_: Exception) { "" }

    private fun classic(u: Uri) {
        val name = displayName(u)
        if (name.isNotEmpty() && !name.endsWith(".ztv", ignoreCase = true)) {
            AlertDialog.Builder(this).setTitle("Not a Zapp file")
                .setMessage("Zapp opens its own export files (.zapp) and backups (.ztv). This file is neither.")
                .setPositiveButton("OK") { _, _ -> finish() }.setOnCancelListener { finish() }.show()
            return
        }
        val blob = try { Backup.readUri(this, u) } catch (e: Exception) { toast("Cannot read the file"); finish(); return }
        Dialogs.input(this, "Backup password", "", "", password = true) { pw ->
            lifecycleScope.launch {
                try {
                    val n = Backup.restore(applicationContext, blob, pw)
                    toast("Restored $n playlist(s). Loading channels…")
                    androidx.lifecycle.ProcessLifecycleOwner.get().lifecycleScope.launch { com.zapptv.sync.Updates.run(applicationContext, com.zapptv.sync.UpdatePlan.ALL, true) }
                    startActivity(Intent(this@ImportActivity, HomeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                    finish()
                } catch (e: Exception) { toast(e.message ?: "Restore failed"); finish() }
            }
        }
    }
}

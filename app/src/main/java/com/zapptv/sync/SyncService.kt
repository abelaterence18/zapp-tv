package com.zapptv.sync

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import com.zapptv.core.Prefs
import com.zapptv.data.Importer
import com.zapptv.data.Repo
import com.zapptv.epg.EpgImporter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * The background updater, running in its own process (":sync").
 * Playlist and TV Guide imports allocate a lot of memory; here their clean-up pauses can never stall
 * the screen, the Home picture or the menus of the app.
 */
class SyncService : Service() {
    companion object { const val RUN = 1; const val DONE = 2 }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val messenger = Messenger(Handler(Looper.getMainLooper()) { m -> if (m.what == RUN) handle(m); true })

    override fun onCreate() {
        super.onCreate()
        // keeps the shared progress file current while anything runs
        scope.launch {
            while (isActive) { SyncState.write(applicationContext); delay(300) }
        }
    }

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    private fun handle(m: Message) {
        val data = Bundle(m.data)
        val reply = m.replyTo
        val job = data.getString("job").orEmpty()
        val arg = data.getLong("arg"); val force = data.getBoolean("force"); val guide = data.getBoolean("guide"); val token = data.getLong("token")
        Prefs.reload()
        scope.launch {
            val ctx = applicationContext
            val err = try {
                when (job) {
                    "update" -> UpdatePlan.run(ctx, arg, guide, force)
                    "resume" -> UpdatePlan.resume(ctx)
                    "auto" -> UpdatePlan.run(ctx, arg, guide, force, followIfBusy = true)
                    "playlist" -> UpdatePlan.run(ctx, arg, false, force)
                    "playlists" -> UpdatePlan.run(ctx, UpdatePlan.ALL, false, force)
                    "epg" -> UpdatePlan.run(ctx, 0L, true, force)
                    "prefetch" -> { EpgImporter.prefetchLocal(ctx); "" }
                    "rematch" -> { EpgImporter.rematchLocal(); "" }
                    else -> "Unknown job"
                }
            } catch (e: Throwable) { e.message ?: "Update failed" }
            SyncState.write(ctx)
            try { reply?.send(Message.obtain(null, DONE).apply { this.data = Bundle().apply { putLong("token", token); putString("error", err) } }) } catch (_: Throwable) {}
        }
    }

    override fun onDestroy() { scope.cancel(); super.onDestroy() }
}

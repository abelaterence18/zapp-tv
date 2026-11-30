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
        val arg = data.getLong("arg"); val force = data.getBoolean("force"); val token = data.getLong("token")
        Prefs.reload()
        scope.launch {
            val ctx = applicationContext
            val err = try {
                when (job) {
                    "playlist" -> Importer.refreshLocal(ctx, arg).exceptionOrNull()?.message.orEmpty()
                    "playlists" -> {
                        val errs = StringBuilder()
                        for (p in Repo.db.playlists().all()) Importer.refreshLocal(ctx, p.id).exceptionOrNull()?.let { errs.append(p.name).append(": ").append(it.message).append('\n') }
                        errs.toString().trim()
                    }
                    "epg" -> EpgImporter.importAllLocal(ctx, force).exceptionOrNull()?.message.orEmpty()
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

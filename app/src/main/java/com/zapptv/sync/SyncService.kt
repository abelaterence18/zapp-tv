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
        // the updater never competes with the picture or the menus for the processor
        try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND) } catch (_: Throwable) {}
        // keeps the shared progress file current while anything runs
        scope.launch {
            while (isActive) { SyncState.write(applicationContext); delay(300) }
        }
    }

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    // while an update runs the box stays awake (also in standby), so it finishes instead of pausing
    private var busy = 0
    private var wake: android.os.PowerManager.WakeLock? = null
    private var wifi: android.net.wifi.WifiManager.WifiLock? = null
    private fun awake(on: Boolean) {
        try {
            if (on) {
                if (busy++ > 0) return
                wake = (getSystemService(POWER_SERVICE) as android.os.PowerManager).newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "zapp:update").apply { acquire(60 * 60_000L) }
                @Suppress("DEPRECATION")
                wifi = (applicationContext.getSystemService(WIFI_SERVICE) as? android.net.wifi.WifiManager)?.createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "zapp:update")?.apply { acquire() }
            } else {
                if (--busy > 0) return
                busy = 0
                wake?.let { if (it.isHeld) it.release() }; wake = null
                wifi?.let { if (it.isHeld) it.release() }; wifi = null
            }
        } catch (_: Throwable) {}
    }

    private fun handle(m: Message) {
        val data = Bundle(m.data)
        val reply = m.replyTo
        val job = data.getString("job").orEmpty()
        val arg = data.getLong("arg"); val force = data.getBoolean("force"); val guide = data.getBoolean("guide"); val token = data.getLong("token"); val guideOf = data.getLong("scope")
        Prefs.reload()
        scope.launch {
            val ctx = applicationContext
            awake(true)
            val err = try {
                when (job) {
                    "update" -> UpdatePlan.run(ctx, arg, guide, force, scope = guideOf)
                    "resume" -> UpdatePlan.resume(ctx)
                    "restart" -> UpdatePlan.restart(ctx, guideOf)
                    "auto" -> UpdatePlan.run(ctx, arg, guide, force, followIfBusy = true, scope = guideOf)
                    "playlist" -> UpdatePlan.run(ctx, arg, false, force)
                    "playlists" -> UpdatePlan.run(ctx, UpdatePlan.ALL, false, force)
                    "epg" -> UpdatePlan.run(ctx, 0L, true, force)
                    "prefetch" -> { EpgImporter.prefetchLocal(ctx); "" }
                    "rematch" -> { EpgImporter.rematchLocal(); "" }
                    else -> "Unknown job"
                }
            } catch (e: Throwable) {
                // an update stopped because the guide source changed is not a failure (a new one follows at once)
                if (e is kotlinx.coroutines.CancellationException) "" else e.message ?: "Update failed"
            } finally { awake(false) }
            SyncState.write(ctx)
            try { reply?.send(Message.obtain(null, DONE).apply { this.data = Bundle().apply { putLong("token", token); putString("error", err) } }) } catch (_: Throwable) {}
        }
    }

    override fun onDestroy() { scope.cancel(); super.onDestroy() }
}

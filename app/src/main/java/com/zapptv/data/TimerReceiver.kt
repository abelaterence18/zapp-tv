package com.zapptv.data

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.zapptv.core.Prefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Wakes the box at the update times you set (also from standby) and starts the update in the background.
 * The scheduled job stays as a backup; both together never run two updates (the second one only follows).
 */
class TimerReceiver : BroadcastReceiver() {
    companion object { private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main) }

    override fun onReceive(ctx: Context, intent: Intent) {
        val app = ctx.applicationContext
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == "android.intent.action.QUICKBOOT_POWERON") {
            try { Scheduler.schedule(app) } catch (_: Exception) {}
            return
        }
        try { Scheduler.bookAlarm(app) } catch (_: Exception) {}   // the next time
        val wl = try {
            (app.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager)
                .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "zapp:timer").apply { acquire(60 * 60_000L) }
        } catch (_: Throwable) { null }
        scope.launch {
            try {
                val list = Repo.db.playlists().all()
                // updated very recently (by hand): skip this round
                if (list.isNotEmpty() && !list.all { System.currentTimeMillis() - it.lastUpdated < 45 * 60_000L })
                    com.zapptv.sync.Updates.run(app, com.zapptv.sync.UpdatePlan.ALL, Prefs.updateEpgToo, follow = true)
            } catch (_: Exception) {
            } finally { try { if (wl?.isHeld == true) wl.release() } catch (_: Throwable) {} }
        }
    }
}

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
    private fun online(ctx: Context): Boolean = try {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        if (android.os.Build.VERSION.SDK_INT >= 23) cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        else @Suppress("DEPRECATION") (cm.activeNetworkInfo?.isConnected == true)
    } catch (_: Throwable) { true }

    companion object { private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main) }

    override fun onReceive(ctx: Context, intent: Intent) {
        val app = ctx.applicationContext
        val boot = intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == "android.intent.action.QUICKBOOT_POWERON"
        val topUp = intent.action == GuideTopUp.ACTION
        if (topUp) {
            try { GuideTopUp.bookAlarm(app) } catch (_: Exception) {}        // tomorrow
            if (!online(app)) return                                          // the booked job does it once the connection is back
        } else if (boot) {
            // many boxes switch off almost completely in standby: book the times again, and if a timed update was
            // missed while the box was off, start it now – the data is fresh before Zapp is even opened
            try { Scheduler.schedule(app) } catch (_: Exception) {}
        } else try { Scheduler.bookAlarm(app) } catch (_: Exception) {}   // the next time
        // no internet right now (Wi-Fi often sleeps in standby): the update runs as soon as the connection is back
        if (!online(app)) { try { Scheduler.catchUpWhenOnline(app) } catch (_: Exception) {}; return }
        val wl = try {
            (app.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager)
                .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "zapp:timer").apply { acquire(if (topUp) 15 * 60_000L else 60 * 60_000L) }
        } catch (_: Throwable) { null }
        scope.launch {
            try {
                if (topUp) {
                    if (!com.zapptv.sync.Updates.running && GuideTopUp.wanted()) { Prefs.setSig(0, "why", "morning guide (06:45)"); com.zapptv.sync.Updates.run(app, 0L, true, follow = true) }
                    return@launch
                }
                val list = Repo.db.playlists().all()
                // at power-on only when an update was really missed; at the set time unless updated very recently
                val run = if (boot) Scheduler.isDue() else Scheduler.isDue() && !list.all { System.currentTimeMillis() - it.lastUpdated < 45 * 60_000L }
                if (run)
                    com.zapptv.sync.Updates.run(app, com.zapptv.sync.UpdatePlan.ALL, Prefs.updateEpgToo, follow = true)
            } catch (_: Exception) {
            } finally { try { if (wl?.isHeld == true) wl.release() } catch (_: Throwable) {} }
        }
    }
}

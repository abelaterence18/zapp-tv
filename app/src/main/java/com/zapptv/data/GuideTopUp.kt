package com.zapptv.data

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.zapptv.core.Prefs
import java.util.Calendar
import java.util.concurrent.TimeUnit

/**
 * Morning TV Guide top-up (Cloud Guide only).
 *
 * The guide sources add the coming day overnight and the cloud publishes it before 06:00. Boxes that update at midday
 * would show holes in the morning, so at 06:45 the box takes the new day: TV Guide only, as a small change on top of
 * the guide it has (no playlist reload, no full download). It is a job for a box in standby: it never starts while Zapp
 * is on the screen, and never later than 08:00. A box that was off then keeps its guide until the set update time.
 */
object GuideTopUp {
    private const val WORK = "zapp_guide_topup"
    const val AT_MIN = 6 * 60 + 45
    private const val WINDOW = 75 * 60_000L

    /** Zapp is on the screen */
    private fun onScreen() = try {
        androidx.lifecycle.ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)
    } catch (_: Throwable) { false }

    /** wakes a box in standby at 06:45, like the set update time does (the booked job alone may wait until the box is used) */
    fun bookAlarm(ctx: Context) {
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as android.app.AlarmManager
        val flags = android.app.PendingIntent.FLAG_UPDATE_CURRENT or (if (android.os.Build.VERSION.SDK_INT >= 23) android.app.PendingIntent.FLAG_IMMUTABLE else 0)
        val pi = android.app.PendingIntent.getBroadcast(ctx, 9013, android.content.Intent(ctx, TimerReceiver::class.java).setAction(ACTION), flags)
        if (!com.zapptv.epg.CloudGuide.enabled) { am.cancel(pi); return }
        if (android.os.Build.VERSION.SDK_INT >= 23) am.setAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP, nextAt(), pi)
        else am.set(android.app.AlarmManager.RTC_WAKEUP, nextAt(), pi)
    }
    const val ACTION = "com.zapptv.GUIDE_TOPUP"

    private fun at(base: Long, dayShift: Int): Long = Calendar.getInstance().apply {
        timeInMillis = base
        set(Calendar.HOUR_OF_DAY, AT_MIN / 60); set(Calendar.MINUTE, AT_MIN % 60); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        if (dayShift != 0) add(Calendar.DAY_OF_MONTH, dayShift)
    }.timeInMillis

    fun nextAt(now: Long = System.currentTimeMillis()): Long = at(now, 0).let { if (it > now + 60_000L) it else at(now, 1) }
    fun lastAt(now: Long = System.currentTimeMillis()): Long = at(now, 0).let { if (it <= now) it else at(now, -1) }

    /**
     * Books the next top-up. Two alternating slots: a running top-up books the other slot, because replacing its own
     * slot would cancel itself before it does anything (that is what stopped it running at all).
     */
    fun book(ctx: Context, nextSlot: String? = null) {
        val wm = WorkManager.getInstance(ctx)
        fun pending(slot: String) = try { wm.getWorkInfosForUniqueWork(WORK + slot).get().any { !it.state.isFinished } } catch (_: Exception) { false }
        val slot = nextSlot ?: run {
            if (pending("a") || pending("b")) return     // already booked
            "a"
        }
        val req = OneTimeWorkRequestBuilder<GuideTopUpWorker>()
            .setInitialDelay((nextAt() - System.currentTimeMillis()).coerceAtLeast(0L), TimeUnit.MILLISECONDS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInputData(androidx.work.workDataOf("slot" to slot))
            .build()
        wm.enqueueUniqueWork(WORK + slot, ExistingWorkPolicy.REPLACE, req)
        // the first version used one name that cancelled itself: gone
        try { wm.cancelUniqueWork(WORK) } catch (_: Exception) {}
    }

    /** whether this morning's top-up is still to do */
    suspend fun wanted(): Boolean {
        if (!com.zapptv.epg.CloudGuide.enabled) return false                         // own links: slow, never in the background
        val since = System.currentTimeMillis() - lastAt()
        if (since < 0L || since > WINDOW || onScreen()) return false                 // too late, or somebody is watching
        val pls = Repo.db.playlists().all()
        if (pls.none { com.zapptv.epg.PlaylistGuide.followsBox(it.id) }) return false
        if (Prefs.epgLastUpdated >= lastAt()) return false                           // already has this morning's guide
        val now = System.currentTimeMillis()
        // the set-time update is about to run anyway (it brings the guide too)
        if (Prefs.updateEpgToo) { val n = Scheduler.nextAt(now); if (n > 0 && n - now < TimeUnit.MINUTES.toMillis(90)) return false }
        return true
    }
}

class GuideTopUpWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        // the next morning is booked first, so the chain never breaks
        val slot = inputData.getString("slot") ?: "a"
        try { GuideTopUp.book(applicationContext, if (slot == "a") "b" else "a") } catch (_: Exception) {}
        return try {
            // a job that was overdue starts together with the app: let the screen come up first, then decide
            kotlinx.coroutines.delay(8000)
            if (!com.zapptv.sync.Updates.running && GuideTopUp.wanted()) {
                Prefs.setSig(0, "why", "morning guide (06:45)")
                com.zapptv.sync.Updates.run(applicationContext, 0L, true, follow = true)
            }
            Result.success()
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Result.success()     // tomorrow is booked; the set-time update still brings the guide
        }
    }
}

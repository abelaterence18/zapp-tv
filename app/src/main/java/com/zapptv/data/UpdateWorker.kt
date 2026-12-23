package com.zapptv.data

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.zapptv.core.Prefs
import com.zapptv.epg.EpgImporter
import java.util.Calendar
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

class UpdateWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val slot = inputData.getString("slot")
        // a timed update books the next one first, so the chain never breaks (even if this run is stopped)
        if (slot != null) try { Scheduler.bookNext(applicationContext, if (slot == "a") "b" else "a") } catch (_: Exception) {}
        val list = Repo.db.playlists().all()
        if (list.isEmpty()) return Result.success()
        // catch-up after the internet came back: only if the set-time update was really missed
        if (inputData.getBoolean("catchup", false)) {
            if (!Scheduler.isDue()) return Result.success()
            com.zapptv.sync.Updates.run(applicationContext, com.zapptv.sync.UpdatePlan.ALL, Prefs.updateEpgToo, follow = true)
            return Result.success()
        }
        val now = System.currentTimeMillis()
        // updated very recently (by hand or at start-up): skip this round
        val recent = if (slot != null) TimeUnit.MINUTES.toMillis(45) else Scheduler.intervalMs() - TimeUnit.HOURS.toMillis(1)
        if (list.all { now - it.lastUpdated < recent }) return Result.success()
        // a booked job that Android held back until the box was used again: the set time was already taken care of
        if (slot != null && !Scheduler.isDue()) return Result.success()
        return try {
            com.zapptv.sync.Updates.run(applicationContext, com.zapptv.sync.UpdatePlan.ALL, Prefs.updateEpgToo, follow = true)
            Result.success()
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            if (slot != null) Result.success() else Result.retry()
        }
    }
}

/**
 * Automatic updates, also while Zapp is closed:
 *  - once or twice a day at the times you set (mode 1 / 2), or every few hours (mode 0)
 *  - a box that was off at the set time catches up as soon as Zapp is opened
 */
object Scheduler {
    private const val PERIODIC = "zapp_auto_update"
    private const val NOW = "zapp_update_now"
    private const val TIMER = "zapp_timer_"

    fun intervalMs(): Long = when (Prefs.updateMode) {
        1 -> TimeUnit.HOURS.toMillis(24)
        2 -> TimeUnit.HOURS.toMillis(12)
        else -> TimeUnit.HOURS.toMillis(Prefs.updateHours.toLong())
    }

    /** the daily update times in minutes after midnight (empty = every few hours) */
    fun times(): List<Int> = when (Prefs.updateMode) {
        1 -> listOf(Prefs.updateAtMinutes)
        2 -> listOf(Prefs.updateAtMinutes, Prefs.updateAt2Minutes).distinct().sorted()
        else -> emptyList()
    }

    private fun at(base: Long, minutes: Int, dayShift: Int): Long = Calendar.getInstance().apply {
        timeInMillis = base
        set(Calendar.HOUR_OF_DAY, minutes / 60); set(Calendar.MINUTE, minutes % 60); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        if (dayShift != 0) add(Calendar.DAY_OF_MONTH, dayShift)
    }.timeInMillis

    /** next set time after now (a time that is less than a minute away counts as passed) */
    fun nextAt(now: Long = System.currentTimeMillis()): Long {
        val t = times()
        if (t.isEmpty()) return 0L
        return t.minOf { m -> val today = at(now, m, 0); if (today > now + 60_000L) today else at(now, m, 1) }
    }

    /** the most recent set time that has already passed */
    fun lastAt(now: Long = System.currentTimeMillis()): Long {
        val t = times()
        if (t.isEmpty()) return 0L
        return t.maxOf { m -> val today = at(now, m, 0); if (today <= now) today else at(now, m, -1) }
    }

    /** when the next automatic update runs (for the screens); 0 = unknown */
    suspend fun nextUpdate(): Long {
        val n = nextAt()
        if (n > 0) return n
        val last = Repo.db.playlists().all().minOfOrNull { it.lastUpdated } ?: return 0L
        return if (last > 0) last + intervalMs() else 0L
    }

    private fun constraints() = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    /** wake-up alarm at the next set time: the box wakes from standby and the update starts at once */
    fun bookAlarm(ctx: Context) {
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as android.app.AlarmManager
        val flags = android.app.PendingIntent.FLAG_UPDATE_CURRENT or (if (android.os.Build.VERSION.SDK_INT >= 23) android.app.PendingIntent.FLAG_IMMUTABLE else 0)
        val pi = android.app.PendingIntent.getBroadcast(ctx, 9012, android.content.Intent(ctx, TimerReceiver::class.java).setAction("com.zapptv.UPDATE_TIMER"), flags)
        val next = nextAt()
        if (next <= 0L) { am.cancel(pi); return }
        if (android.os.Build.VERSION.SDK_INT >= 23) am.setAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP, next, pi)
        else am.set(android.app.AlarmManager.RTC_WAKEUP, next, pi)
    }

    /** books the timed update in the given slot ("a" / "b") for the next set time */
    fun bookNext(ctx: Context, slot: String) {
        val next = nextAt()
        if (next <= 0L) return
        val delay = (next - System.currentTimeMillis()).coerceAtLeast(0L)
        val req = OneTimeWorkRequestBuilder<UpdateWorker>()
            .setInitialDelay(delay, TimeUnit.MILLISECONDS)
            .setConstraints(constraints())
            .setInputData(androidx.work.workDataOf("slot" to slot))
            .build()
        WorkManager.getInstance(ctx).enqueueUniqueWork(TIMER + slot, ExistingWorkPolicy.REPLACE, req)
    }

    private fun timerBooked(wm: WorkManager): Boolean = listOf("a", "b").any { s ->
        try {
            wm.getWorkInfosForUniqueWork(TIMER + s).get().any { !it.state.isFinished }
        } catch (_: Exception) { false }
    }

    /**
     * Makes sure automatic updates are booked. force = the settings changed: everything is booked again.
     * Called at every app start (keeps what is booked – never cancels an update that is running).
     */
    fun schedule(ctx: Context, force: Boolean = false) {
        val wm = WorkManager.getInstance(ctx)
        try { bookAlarm(ctx) } catch (_: Exception) {}
        try { GuideTopUp.book(ctx) } catch (_: Exception) {}
        try { GuideTopUp.bookAlarm(ctx) } catch (_: Exception) {}
        if (times().isNotEmpty()) {
            wm.cancelUniqueWork(PERIODIC)
            if (force) { wm.cancelUniqueWork(TIMER + "b"); bookNext(ctx, "a") }
            else if (!timerBooked(wm)) bookNext(ctx, "a")
        } else {
            wm.cancelUniqueWork(TIMER + "a"); wm.cancelUniqueWork(TIMER + "b")
            val h = Prefs.updateHours.toLong().coerceAtLeast(1)
            val req = PeriodicWorkRequestBuilder<UpdateWorker>(h, TimeUnit.HOURS)
                .setInitialDelay(h, TimeUnit.HOURS)
                .setConstraints(constraints()).build()
            wm.enqueueUniquePeriodicWork(PERIODIC, if (force) ExistingPeriodicWorkPolicy.UPDATE else ExistingPeriodicWorkPolicy.KEEP, req)
        }
    }

    /** After a manual update the next automatic one is a full interval later (set daily times keep their times). */
    fun restartFromNow(ctx: Context) {
        if (times().isNotEmpty()) return
        val h = Prefs.updateHours.toLong().coerceAtLeast(1)
        val req = PeriodicWorkRequestBuilder<UpdateWorker>(h, TimeUnit.HOURS).setInitialDelay(h, TimeUnit.HOURS).setConstraints(constraints()).build()
        WorkManager.getInstance(ctx).enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE, req)
    }

    /** runs the missed update as soon as the box is online again */
    fun catchUpWhenOnline(ctx: Context) {
        val req = OneTimeWorkRequestBuilder<UpdateWorker>().setConstraints(constraints())
            .setInputData(androidx.work.workDataOf("catchup" to true)).build()
        WorkManager.getInstance(ctx).enqueueUniqueWork("zapp_catchup", ExistingWorkPolicy.KEEP, req)
    }

    fun runNow(ctx: Context) {
        val req = OneTimeWorkRequestBuilder<UpdateWorker>().build()
        WorkManager.getInstance(ctx).enqueueUniqueWork(NOW, ExistingWorkPolicy.KEEP, req)
    }

    /** TV boxes are often switched off at night: catch up on launch if an update was missed. */
    suspend fun isDue(): Boolean {
        val list = Repo.db.playlists().all()
        if (list.isEmpty()) return false
        val oldest = list.minOf { it.lastUpdated }
        if (oldest == 0L) return true
        val now = System.currentTimeMillis()
        if (times().isNotEmpty()) return oldest < lastAt(now)
        return now - oldest > intervalMs()
    }
}

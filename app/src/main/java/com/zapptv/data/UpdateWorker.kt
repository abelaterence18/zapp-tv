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
        // already updated recently (by hand or at start-up): skip this round
        if (Prefs.updateMode != 1) {
            val list = Repo.db.playlists().all()
            if (list.isNotEmpty() && list.all { System.currentTimeMillis() - it.lastUpdated < Scheduler.intervalMs() - java.util.concurrent.TimeUnit.HOURS.toMillis(1) }) return Result.success()
        }
        return try {
            kotlinx.coroutines.coroutineScope {
                if (Prefs.updateEpgToo) launch { EpgImporter.prefetch(applicationContext) }
                Importer.refreshAll(applicationContext)
            }
            if (Prefs.updateEpgToo) EpgImporter.importAll(applicationContext)
            Result.success()
        } catch (e: Exception) {
            Result.retry()
        }
    }
}

object Scheduler {
    private const val PERIODIC = "zapp_auto_update"
    private const val NOW = "zapp_update_now"

    fun intervalMs(): Long = if (Prefs.updateMode == 1) TimeUnit.HOURS.toMillis(24) else TimeUnit.HOURS.toMillis(Prefs.updateHours.toLong())

    /** (Re)schedules automatic playlist + EPG updates according to the settings. */
    fun schedule(ctx: Context) {
        val wm = WorkManager.getInstance(ctx)
        val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        val req = if (Prefs.updateMode == 1) {
            val now = Calendar.getInstance()
            val target = Calendar.getInstance().apply {
                set(Calendar.HOUR_OF_DAY, Prefs.updateAtMinutes / 60)
                set(Calendar.MINUTE, Prefs.updateAtMinutes % 60)
                set(Calendar.SECOND, 0)
                if (before(now)) add(Calendar.DAY_OF_MONTH, 1)
            }
            PeriodicWorkRequestBuilder<UpdateWorker>(24, TimeUnit.HOURS)
                .setInitialDelay(target.timeInMillis - now.timeInMillis, TimeUnit.MILLISECONDS)
                .setConstraints(constraints).build()
        } else {
            val h = Prefs.updateHours.toLong().coerceAtLeast(1)
            PeriodicWorkRequestBuilder<UpdateWorker>(h, TimeUnit.HOURS)
                .setInitialDelay(h, TimeUnit.HOURS)
                .setConstraints(constraints).build()
        }
        wm.enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.UPDATE, req)
    }

    /** After a manual update the next automatic one is a full interval later (fixed-time schedules keep their time). */
    fun restartFromNow(ctx: Context) {
        if (Prefs.updateMode == 1) return
        val h = Prefs.updateHours.toLong().coerceAtLeast(1)
        val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        val req = PeriodicWorkRequestBuilder<UpdateWorker>(h, TimeUnit.HOURS).setInitialDelay(h, TimeUnit.HOURS).setConstraints(constraints).build()
        WorkManager.getInstance(ctx).enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE, req)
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
        if (Prefs.updateMode == 1) {
            val todayTarget = Calendar.getInstance().apply {
                set(Calendar.HOUR_OF_DAY, Prefs.updateAtMinutes / 60)
                set(Calendar.MINUTE, Prefs.updateAtMinutes % 60)
                set(Calendar.SECOND, 0)
            }.timeInMillis
            val lastTarget = if (todayTarget > now) todayTarget - TimeUnit.DAYS.toMillis(1) else todayTarget
            return oldest < lastTarget
        }
        return now - oldest > intervalMs()
    }
}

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
 * the guide it has (no playlist reload, no full download). A box that is off at 06:45 does it when it wakes, unless
 * its guide is already newer than this morning.
 */
object GuideTopUp {
    private const val WORK = "zapp_guide_topup"
    const val AT_MIN = 6 * 60 + 45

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
            if (!com.zapptv.sync.Updates.running && GuideTopUp.wanted())
                com.zapptv.sync.Updates.run(applicationContext, 0L, true, follow = true)
            Result.success()
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Result.success()     // tomorrow is booked; the set-time update still brings the guide
        }
    }
}

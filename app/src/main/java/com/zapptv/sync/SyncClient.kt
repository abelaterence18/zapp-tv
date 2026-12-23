package com.zapptv.sync

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** App side: hands updates to the background updater process and mirrors its progress for the screens. */
object SyncClient {
    private val pending = ConcurrentHashMap<Long, CompletableDeferred<String>>()
    private val tokens = AtomicLong(1)
    @Volatile private var service: Messenger? = null
    @Volatile private var connected = CompletableDeferred<Messenger>()
    private var bound = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var mirrorJob: Job? = null

    private val replies = Messenger(Handler(Looper.getMainLooper()) { m ->
        if (m.what == SyncService.DONE) pending.remove(m.data.getLong("token"))?.complete(m.data.getString("error").orEmpty())
        true
    })

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, b: IBinder?) {
            val ms = Messenger(b); service = ms; connected.complete(ms)
        }
        override fun onServiceDisconnected(name: ComponentName?) {
            // the updater process stopped (e.g. killed by the system): running jobs end, the next start resumes them
            service = null; connected = CompletableDeferred()
            val waiting = pending.values.toList(); pending.clear()
            waiting.forEach { it.complete("Update interrupted – it continues on the next start") }
        }
    }

    private fun bind(ctx: Context) {
        if (bound) return
        bound = try { ctx.applicationContext.bindService(Intent(ctx.applicationContext, SyncService::class.java), conn, Context.BIND_AUTO_CREATE) } catch (_: Throwable) { false }
    }

    /** false if this box refuses the updater process: the work then simply runs inside the app as before */
    fun available(ctx: Context): Boolean { bind(ctx); return bound }

    /** Keeps the screens' progress in step with the updater (only reads a tiny file, and only while work runs). */
    fun startMirror(ctx: Context) {
        if (mirrorJob?.isActive == true) return
        val app = ctx.applicationContext
        mirrorJob = scope.launch {
            var idle = 0
            while (isActive) {
                val running = SyncState.mirror(app)
                if (!running && pending.isEmpty()) { if (++idle > 6) break } else idle = 0
                delay(400)
            }
        }
    }

    /** Runs a job in the updater and waits for it. Returns "" on success or the error text. */
    suspend fun call(ctx: Context, job: String, arg: Long = 0, force: Boolean = false, guide: Boolean = false, scope: Long = 0L): String {
        bind(ctx)
        val ms = service ?: (kotlinx.coroutines.withTimeoutOrNull(15_000) { connected.await() } ?: return "Updater did not start")
        val token = tokens.getAndIncrement()
        val done = CompletableDeferred<String>()
        pending[token] = done
        startMirror(ctx)
        try {
            ms.send(Message.obtain(null, SyncService.RUN).apply {
                data = Bundle().apply { putString("job", job); putLong("arg", arg); putBoolean("force", force); putBoolean("guide", guide); putLong("scope", scope); putLong("token", token) }
                replyTo = replies
            })
        } catch (e: Exception) { pending.remove(token); return e.message ?: "Updater not reachable" }
        val r = done.await()
        SyncState.mirror(ctx.applicationContext)
        return r
    }
}

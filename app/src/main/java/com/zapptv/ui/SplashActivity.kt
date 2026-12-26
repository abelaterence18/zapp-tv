package com.zapptv.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.lifecycle.lifecycleScope
import com.zapptv.R
import com.zapptv.data.Repo
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

class SplashActivity : BaseActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_splash)
        val watch = lifecycleScope.launch { SlowOpen.watch(this@SplashActivity) }
        lifecycleScope.launch {
            val p = Repo.active()
            watch.cancel()
            if (p == null) startActivity(Intent(this@SplashActivity, AddPlaylistActivity::class.java).putExtra("first", true))
            else startActivity(Intent(this@SplashActivity, HomeActivity::class.java))
            finish()
        }
    }
}

/**
 * Zapp opens in a moment. If it does not, something holds its database, and it frees itself the way "Force stop" does –
 * step by step, and only while the opening screen is really stuck. Nothing can be lost: a save is either complete or not there.
 */
object SlowOpen {
    private fun note(ctx: Context) = File(ctx.filesDir, "slow_open.txt")
    private fun restarted(ctx: Context) = File(ctx.filesDir, "slow_open_restart")

    /** for the Error Report: the last time opening got stuck, and what it was waiting for */
    fun last(ctx: Context): String = try { note(ctx).takeIf { it.exists() }?.readText()?.take(1500).orEmpty() } catch (_: Throwable) { "" }

    suspend fun watch(a: SplashActivity) {
        val app = a.applicationContext
        delay(2_000)
        // the updater may have been put to sleep by the box in the middle of a save: connecting to it wakes it up
        try { com.zapptv.sync.SyncClient.available(app) } catch (_: Throwable) {}
        delay(7_000)
        write(app)
        // still held: the updater is stopped (it starts again by itself when it is needed)
        try {
            val am = app.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
            am.runningAppProcesses?.filter { it.uid == android.os.Process.myUid() && it.processName.endsWith(":sync") }
                ?.forEach { android.os.Process.killProcess(it.pid) }
        } catch (_: Throwable) {}
        delay(13_000)
        // the last step, at most once in ten minutes: Zapp starts itself again
        val mark = restarted(app)
        if (System.currentTimeMillis() - mark.lastModified() in 0L..600_000L) return
        try {
            mark.writeText("1")
            a.startActivity(Intent(a, SplashActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            android.os.Process.killProcess(android.os.Process.myPid())
        } catch (_: Throwable) {}
    }

    private fun write(ctx: Context) = try {
        val sb = StringBuilder(java.util.Date().toString()).append('\n')
        for ((t, st) in Thread.getAllStackTraces()) {
            if (!t.name.startsWith("zapp-db") && !t.name.startsWith("zapp-read")) continue
            if (st.none { it.className.contains("sqlite", true) || it.className.contains("room", true) }) continue
            sb.append(t.name).append(": ").append(st.take(12).filter { !it.isNativeMethod }.joinToString(" < ") { it.className.substringAfterLast('.') + "." + it.methodName }).append('\n')
        }
        note(ctx).writeText(sb.toString())
    } catch (_: Throwable) {}
}

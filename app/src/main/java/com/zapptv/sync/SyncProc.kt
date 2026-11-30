package com.zapptv.sync

import android.app.Application
import android.content.Context
import android.os.Build
import java.io.File

/** Which process we are in, and what the screen is doing (so the updater can step back while you watch / browse). */
object SyncProc {
    @Volatile var isUpdater = false
        private set

    fun detect(app: Application) {
        val name = try {
            if (Build.VERSION.SDK_INT >= 28) Application.getProcessName()
            else File("/proc/self/cmdline").readText().trim { it <= ' ' || it == '\u0000' }
        } catch (_: Throwable) { "" }
        isUpdater = name.endsWith(":sync")
    }
}

/**
 * What the user is looking at, written by the app and read by the updater:
 *  home = Home screen with its live picture (updater slows right down), menu = other screens,
 *  full = full-screen video (drawn by the box itself, unaffected) or bg = app not visible (updater at full speed).
 */
object UiState {
    const val HOME = "home"; const val MENU = "menu"; const val FULL = "full"; const val BG = "bg"
    @Volatile private var last = ""
    private fun file(ctx: Context) = File(ctx.filesDir, "ui_state")

    fun set(ctx: Context, s: String) {
        if (s == last) return
        last = s
        try { file(ctx).writeText(s) } catch (_: Throwable) {}
    }

    @Volatile private var cached = BG
    @Volatile private var cachedAt = 0L
    fun read(ctx: Context): String {
        val now = System.currentTimeMillis()
        if (now - cachedAt > 400) {
            cachedAt = now
            cached = try { file(ctx).readText().trim().ifEmpty { BG } } catch (_: Throwable) { BG }
        }
        return cached
    }
}

package com.zapptv

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.zapptv.core.CryptoBox
import com.zapptv.core.Net
import com.zapptv.core.Prefs
import com.zapptv.data.Repo
import com.zapptv.data.Scheduler
import com.zapptv.player.PlayerHub

class App : Application(), ImageLoaderFactory {
    /** the box is short of memory: the instant search index is let go (it is made again at the next search) */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
            level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) com.zapptv.data.SearchIndex.clear()
    }

    override fun onCreate() {
        super.onCreate()
        try {
            val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
            Prefs.lowRamBox = am.isLowRamDevice || mi.totalMem < 1_700L * 1024 * 1024
        } catch (_: Throwable) {}
        // keep the last crash report (Settings → About → Last error) so problems can be fixed precisely
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                val sw = java.io.StringWriter(); e.printStackTrace(java.io.PrintWriter(sw))
                java.io.File(filesDir, "last_crash.txt").writeText("Zapp ${BuildConfig.VERSION_NAME}  •  ${java.util.Date()}\n\n$sw")
            } catch (_: Throwable) {}
            prev?.uncaughtException(t, e)
        }
        com.zapptv.sync.SyncProc.detect(this)
        val updater = com.zapptv.sync.SyncProc.isUpdater
        CryptoBox.init(this)
        Prefs.init(this, inUpdater = updater)
        Repo.init(this)
        if (updater) return   // background updater: no player, no scheduling, no images
        PlayerHub.init(this)
        // the app tells the updater when it is in the background (updates then run at full speed)
        androidx.lifecycle.ProcessLifecycleOwner.get().lifecycle.addObserver(object : androidx.lifecycle.DefaultLifecycleObserver {
            override fun onStop(owner: androidx.lifecycle.LifecycleOwner) { com.zapptv.sync.UiState.set(this@App, com.zapptv.sync.UiState.BG) }
        })
        // background scheduling does not need to hold up the first screen
        Thread { try { Scheduler.schedule(this) } catch (_: Exception) {} }.apply { priority = Thread.MIN_PRIORITY }.start()
    }

    /** Image loading tuned for low-memory TV boxes: RGB_565, small caches, shared HTTP client. */
    override fun newImageLoader(): ImageLoader {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val low = am.isLowRamDevice || am.memoryClass <= 192 || Prefs.liteMode
        return ImageLoader.Builder(this)
            .okHttpClient { Net.client }
            .allowRgb565(true)
            .crossfade(!low)
            .respectCacheHeaders(false)
            .memoryCache { MemoryCache.Builder(this).maxSizePercent(if (low) 0.12 else 0.2).build() }
            .diskCache { DiskCache.Builder().directory(cacheDir.resolve("img")).maxSizeBytes(200L * 1024 * 1024).build() }
            .build()
    }
}

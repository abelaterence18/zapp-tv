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
    override fun onCreate() {
        super.onCreate()
        CryptoBox.init(this)
        Prefs.init(this)
        Repo.init(this)
        PlayerHub.init(this)
        try { Scheduler.schedule(this) } catch (_: Exception) {}
    }

    /** Image loading tuned for low-memory TV boxes: RGB_565, small caches, shared HTTP client. */
    override fun newImageLoader(): ImageLoader {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val low = am.isLowRamDevice || am.memoryClass <= 192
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

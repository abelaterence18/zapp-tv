package com.zapptv.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.Request
import java.net.NetworkInterface
import java.util.concurrent.TimeUnit

/** VPN detection and a simple speed / latency test. */
object NetInfo {

    fun isVpn(ctx: Context): Boolean {
        try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            if (Build.VERSION.SDK_INT >= 23) {
                @Suppress("DEPRECATION")
                for (n in cm.allNetworks) {
                    val caps = cm.getNetworkCapabilities(n) ?: continue
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return true
                }
            }
        } catch (_: Exception) {}
        // fallback (older boxes / some VPN apps): look for tunnel interfaces
        try {
            for (ni in NetworkInterface.getNetworkInterfaces()) {
                if (!ni.isUp) continue
                val n = ni.name.lowercase()
                if (n.startsWith("tun") || n.startsWith("ppp") || n.startsWith("wg") || n.startsWith("ipsec") || n.startsWith("utun")) return true
            }
        } catch (_: Exception) {}
        return false
    }

    data class IpInfo(val ip: String, val country: String, val datacenter: String)

    /** Fresh connections every time so the numbers reflect the current route (VPN or not). */
    private val fresh by lazy {
        Net.client.newBuilder().connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
            .connectTimeout(8, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).build()
    }

    suspend fun ipInfo(): IpInfo? = withContext(Dispatchers.IO) {
        try {
            val txt = fresh.newCall(Request.Builder().url("https://www.cloudflare.com/cdn-cgi/trace").build()).execute().use { it.body?.string() ?: "" }
            val m = txt.lines().mapNotNull { l -> l.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1] } }.toMap()
            IpInfo(m["ip"].orEmpty(), m["loc"].orEmpty(), m["colo"].orEmpty())
        } catch (_: Exception) { null }
    }

    /** Median time-to-first-byte in ms over a few requests, or -1. */
    suspend fun latency(url: String, samples: Int = 4): Long = withContext(Dispatchers.IO) {
        val times = ArrayList<Long>()
        repeat(samples) {
            try {
                val t0 = System.nanoTime()
                fresh.newCall(Request.Builder().url(url).header("User-Agent", Prefs.userAgent).build()).execute().use { r -> r.body?.source()?.request(1) }
                times.add((System.nanoTime() - t0) / 1_000_000)
            } catch (_: Exception) {}
        }
        if (times.isEmpty()) -1L else times.sorted()[times.size / 2]
    }

    /** Download speed in Mbit/s (max ~10 s or 50 MB). */
    suspend fun downloadMbps(progress: (Double) -> Unit): Double = withContext(Dispatchers.IO) {
        val req = Request.Builder().url("https://speed.cloudflare.com/__down?bytes=50000000").build()
        var bytes = 0L
        val t0 = System.nanoTime()
        try {
            fresh.newCall(req).execute().use { r ->
                val inp = r.body?.byteStream() ?: return@use
                val buf = ByteArray(64 * 1024)
                var lastReport = t0
                while (true) {
                    val n = inp.read(buf)
                    if (n < 0) break
                    bytes += n
                    val now = System.nanoTime()
                    val secs = (now - t0) / 1e9
                    if (now - lastReport > 400_000_000L) { lastReport = now; progress(bytes * 8 / secs / 1e6) }
                    if (secs > 10) break
                }
            }
        } catch (_: Exception) {}
        val secs = (System.nanoTime() - t0) / 1e9
        if (secs <= 0 || bytes == 0L) 0.0 else bytes * 8 / secs / 1e6
    }
}

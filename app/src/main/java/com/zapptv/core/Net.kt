package com.zapptv.core

import okhttp3.ConnectionPool
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Remembers server addresses for a few minutes: a channel change no longer waits for a name lookup
 * (on many home routers that alone takes a noticeable fraction of a second).
 */
object CachedDns : okhttp3.Dns {
    private class Entry(val ips: List<java.net.InetAddress>, val at: Long)
    private val map = java.util.concurrent.ConcurrentHashMap<String, Entry>()
    override fun lookup(hostname: String): List<java.net.InetAddress> {
        val now = System.currentTimeMillis()
        map[hostname]?.let { e ->
            if (now - e.at < 3 * 60_000L) return e.ips
            // older than 3 min: still used at once, refreshed in the background for next time
            if (now - e.at < 30 * 60_000L) { Thread { try { map[hostname] = Entry(okhttp3.Dns.SYSTEM.lookup(hostname), System.currentTimeMillis()) } catch (_: Throwable) {} }.start(); return e.ips }
        }
        val ips = okhttp3.Dns.SYSTEM.lookup(hostname)
        map[hostname] = Entry(ips, now)
        return ips
    }
}

/** Real internet speed, measured on big downloads (playlists, TV Guide) – a live stream only uses what it needs. */
object NetSpeed {
    /** bits per second, 0 = not measured yet */
    val bps: Long get() = Prefs.sig(0, "netbps").toLongOrNull() ?: 0L
    fun record(bytes: Long, ms: Long) {
        if (bytes < 3L * 1024 * 1024 || ms < 300) return
        val now = bytes * 8 * 1000 / ms
        val old = bps
        Prefs.setSig(0, "netbps", (if (old <= 0) now else (old * 2 + now) / 3).toString())
    }
}

object Net {
    /** Shared client: keep-alive connections and remembered addresses make channel zapping noticeably faster. */
    val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .dns(CachedDns)
            .connectionPool(ConnectionPool(10, 10, TimeUnit.MINUTES))
            .build()
    }

    // ---- ready connections: while you are in Live TV, a connection to your provider's servers is kept open, so a
    // channel change skips connecting (and the encryption handshake on https)
    private val warmedAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val streamHosts = java.util.concurrent.ConcurrentHashMap<String, Long>()
    /** the player tells which servers its streams come from (also the server a provider redirects to) */
    fun noteStreamHost(u: okhttp3.HttpUrl) { streamHosts[u.scheme + "://" + u.host + ":" + u.port] = System.currentTimeMillis() }
    fun warm(base: String) {
        val now = System.currentTimeMillis()
        if (now - (warmedAt[base] ?: 0L) < 40_000L) return
        warmedAt[base] = now
        try {
            client.newCall(Request.Builder().url("$base/").head().header("User-Agent", Prefs.userAgent).build())
                .enqueue(object : okhttp3.Callback {
                    override fun onFailure(call: okhttp3.Call, e: IOException) {}
                    override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) { response.close() }
                })
        } catch (_: Throwable) {}
    }
    /** opens connections to the provider and to the stream servers used in the last half hour */
    fun warmStreams(providerUrl: String?) {
        providerUrl?.toHttpUrlOrNullSafe()?.let { warm(it.scheme + "://" + it.host + ":" + it.port) }
        val cut = System.currentTimeMillis() - 30 * 60_000L
        for ((h, at) in streamHosts) if (at > cut) warm(h)
    }
    private fun String.toHttpUrlOrNullSafe(): okhttp3.HttpUrl? = try { this.toHttpUrlOrNull() } catch (_: Throwable) { null }

    /** Separate client with long read timeout for huge playlist / EPG downloads. */
    val bulk: OkHttpClient by lazy {
        client.newBuilder().readTimeout(180, TimeUnit.SECONDS).build()
    }

    fun req(url: String): Request = Request.Builder().url(url).header("User-Agent", Prefs.userAgent).build()

    fun getString(url: String): String {
        client.newCall(req(url)).execute().use { r ->
            if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
            return r.body?.string() ?: ""
        }
    }

    data class DlResult(val changed: Boolean, val etag: String, val lastModified: String, val md5: String = "")

    /**
     * Conditional download: if the server says the file did not change since last time (HTTP 304)
     * the cached copy is kept and nothing is transferred.
     */
    fun downloadIfChanged(url: String, dest: File, etag: String, lastModified: String, onBytes: ((Long, Long) -> Unit)? = null): DlResult {
        val b = okhttp3.Request.Builder().url(url).header("User-Agent", Prefs.userAgent)
        if (dest.exists() && dest.length() > 0) {
            if (etag.isNotEmpty()) b.header("If-None-Match", etag)
            if (lastModified.isNotEmpty()) b.header("If-Modified-Since", lastModified)
        }
        bulk.newCall(b.build()).execute().use { r ->
            if (r.code == 304) return DlResult(false, etag, lastModified)
            val md = java.security.MessageDigest.getInstance("MD5")
            if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
            val body = r.body ?: throw IOException("Empty response")
            val total = body.contentLength()
            val tmp = File(dest.path + ".part")
            val t0 = System.currentTimeMillis(); var got = 0L
            body.byteStream().use { input ->
                tmp.outputStream().buffered(64 * 1024).use { out ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L; var last = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n); md.update(buf, 0, n); done += n
                        if (onBytes != null && done - last > 256 * 1024) { last = done; onBytes(done, total) }
                    }
                    got = done
                }
            }
            NetSpeed.record(got, System.currentTimeMillis() - t0)
            if (dest.exists()) dest.delete()
            if (!tmp.renameTo(dest)) throw IOException("Could not save file")
            val sum = md.digest().joinToString("") { String.format("%02x", it) }
            return DlResult(true, r.header("ETag").orEmpty(), r.header("Last-Modified").orEmpty(), sum)
        }
    }

    /** Streams a (possibly very large) response straight to disk. */
    fun download(url: String, dest: File, onBytes: ((Long, Long) -> Unit)? = null) {
        bulk.newCall(req(url)).execute().use { r ->
            if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
            val body = r.body ?: throw IOException("Empty response")
            val total = body.contentLength()
            val tmp = File(dest.path + ".part")
            val t0 = System.currentTimeMillis(); var got = 0L
            body.byteStream().use { input ->
                tmp.outputStream().buffered(64 * 1024).use { out ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    var lastReport = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (onBytes != null && done - lastReport > 512 * 1024) { lastReport = done; onBytes(done, total) }
                    }
                    got = done
                }
            }
            NetSpeed.record(got, System.currentTimeMillis() - t0)
            if (dest.exists()) dest.delete()
            if (!tmp.renameTo(dest)) throw IOException("Could not save file")
        }
    }
}

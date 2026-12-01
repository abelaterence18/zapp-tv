package com.zapptv.core

import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

object Net {
    /** Shared client: keep-alive connections make channel zapping noticeably faster. */
    val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .connectionPool(ConnectionPool(8, 5, TimeUnit.MINUTES))
            .build()
    }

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
                }
            }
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
                }
            }
            if (dest.exists()) dest.delete()
            if (!tmp.renameTo(dest)) throw IOException("Could not save file")
        }
    }
}

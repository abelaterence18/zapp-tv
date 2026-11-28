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

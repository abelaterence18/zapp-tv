package com.zapptv.backup

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.zapptv.core.CryptoBox
import com.zapptv.core.Net
import com.zapptv.core.Prefs
import com.zapptv.data.EpgOverride
import com.zapptv.data.Favorite
import com.zapptv.data.FootballPin
import com.zapptv.data.History
import com.zapptv.data.PType
import com.zapptv.data.Repo
import com.zapptv.data.Scheduler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

/**
 * Full backup: playlists (with logins), favourites, watch progress, EPG fixes, football pins and
 * every setting. The file is always encrypted with a password you choose (AES-256-GCM, PBKDF2).
 */
object Backup {

    suspend fun buildJson(): ByteArray = withContext(Dispatchers.IO) {
        val db = Repo.db
        val pls = db.playlists().all()
        val index = HashMap<Long, Int>()
        val pa = JSONArray()
        pls.forEachIndexed { i, p ->
            index[p.id] = i
            val c = Repo.creds(p)
            pa.put(JSONObject().put("id", p.id).put("name", p.name).put("type", p.type).put("server", c.server).put("user", c.user)
                .put("pass", c.pass).put("url", c.m3uUrl).put("epg", c.epgUrl).put("active", p.id == Prefs.activePlaylist))
        }
        val fa = JSONArray()
        for (f in db.user().allFavs()) { val i = index[f.playlistId] ?: continue
            fa.put(JSONObject().put("pl", i).put("k", f.kind).put("id", f.itemId).put("n", f.name).put("img", f.image).put("t", f.addedAt)) }
        val ha = JSONArray()
        for (h in db.user().allHistory()) { val i = index[h.playlistId] ?: continue
            ha.put(JSONObject().put("pl", i).put("k", h.kind).put("id", h.itemId).put("n", h.name).put("img", h.image)
                .put("pos", h.positionMs).put("dur", h.durationMs).put("t", h.updatedAt).put("x", h.extra)) }
        val oa = JSONArray()
        for (o in db.user().allOverrides()) { val i = index[o.playlistId] ?: continue
            oa.put(JSONObject().put("pl", i).put("id", o.streamId).put("epg", o.epgId)) }
        val pins = JSONArray()
        for (p in db.user().pins()) { val i = index[p.playlistId] ?: continue
            pins.put(JSONObject().put("pl", i).put("m", p.matchKey).put("id", p.streamId).put("n", p.name)) }
        JSONObject().put("app", "ZappTV").put("v", 1).put("created", System.currentTimeMillis())
            .put("playlists", pa).put("favorites", fa).put("history", ha).put("overrides", oa).put("pins", pins)
            .put("prefs", Prefs.exportJson())
            .toString().toByteArray(Charsets.UTF_8)
    }

    suspend fun encrypted(password: String): ByteArray = CryptoBox.encryptWithPassword(buildJson(), password)

    /** Returns number of playlists restored. Throws on wrong password. */
    suspend fun restore(ctx: Context, blob: ByteArray, password: String): Int = withContext(Dispatchers.IO) {
        val plain = CryptoBox.decryptWithPassword(blob, password) ?: throw IOException("Wrong password or damaged backup file")
        val o = JSONObject(String(plain, Charsets.UTF_8))
        if (o.optString("app") != "ZappTV") throw IOException("Not a Zapp TV backup")
        val db = Repo.db
        o.optJSONObject("prefs")?.let { Prefs.importJson(it) }
        val pa = o.optJSONArray("playlists") ?: JSONArray()
        val ids = LongArray(pa.length())
        var activeId = 0L
        for (i in 0 until pa.length()) {
            val p = pa.getJSONObject(i)
            val id = if (p.optInt("type") == PType.XTREAM)
                Repo.saveXtream(0, p.optString("name"), p.optString("server"), p.optString("user"), p.optString("pass"))
            else Repo.saveM3u(0, p.optString("name"), p.optString("url"), p.optString("epg"))
            ids[i] = id
            if (p.optBoolean("active")) activeId = id
        }
        fun pl(j: JSONObject): Long? = j.optInt("pl", -1).let { if (it in ids.indices) ids[it] else null }
        val favs = ArrayList<Favorite>(); val hist = ArrayList<History>(); val ovs = ArrayList<EpgOverride>(); val pins = ArrayList<FootballPin>()
        o.optJSONArray("favorites")?.let { a -> for (i in 0 until a.length()) { val j = a.getJSONObject(i); val p = pl(j) ?: continue
            favs.add(Favorite(p, j.optInt("k"), j.optString("id"), j.optString("n"), j.optString("img"), j.optLong("t"))) } }
        o.optJSONArray("history")?.let { a -> for (i in 0 until a.length()) { val j = a.getJSONObject(i); val p = pl(j) ?: continue
            hist.add(History(p, j.optInt("k"), j.optString("id"), j.optString("n"), j.optString("img"), j.optLong("pos"), j.optLong("dur"), j.optLong("t"), j.optString("x"))) } }
        o.optJSONArray("overrides")?.let { a -> for (i in 0 until a.length()) { val j = a.getJSONObject(i); val p = pl(j) ?: continue
            ovs.add(EpgOverride(p, j.optString("id"), j.optString("epg"))) } }
        o.optJSONArray("pins")?.let { a -> for (i in 0 until a.length()) { val j = a.getJSONObject(i); val p = pl(j) ?: continue
            pins.add(FootballPin(j.optString("m"), p, j.optString("id"), j.optString("n"))) } }
        db.user().insertFavs(favs); db.user().insertHistory(hist); db.user().insertOverrides(ovs); db.user().insertPins(pins)
        Prefs.activePlaylist = if (activeId != 0L) activeId else ids.firstOrNull() ?: 0L
        Scheduler.schedule(ctx)
        ids.size
    }

    private fun fileName() = "ZappTV-backup-" + SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date()) + ".ztv"

    /** Saves to Download/ZappTV. Returns a human readable location. */
    suspend fun saveToDownloads(ctx: Context, blob: ByteArray): String = withContext(Dispatchers.IO) {
        val name = fileName()
        if (Build.VERSION.SDK_INT >= 29) {
            val cv = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream")
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/ZappTV")
            }
            val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv) ?: throw IOException("Cannot create file")
            ctx.contentResolver.openOutputStream(uri)?.use { it.write(blob) } ?: throw IOException("Cannot write file")
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "ZappTV").apply { mkdirs() }
            File(dir, name).writeBytes(blob)
        }
        // keep a private copy too, handy for the LAN transfer and for quick restore
        File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, name).writeBytes(blob)
        "Download/ZappTV/$name"
    }

    /** Backup files this device can see without a file picker. */
    fun localFiles(ctx: Context): List<File> {
        val out = ArrayList<File>()
        @Suppress("DEPRECATION")
        val dirs = listOfNotNull(
            File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "ZappTV"),
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            ctx.getExternalFilesDir(null), ctx.filesDir
        )
        for (d in dirs) try { d.listFiles()?.filter { it.isFile && (it.name.endsWith(".ztv") || it.name.endsWith(".zapp")) }?.let { out.addAll(it) } } catch (_: Exception) {}
        return out.distinctBy { it.name }.sortedByDescending { it.lastModified() }
    }

    fun readUri(ctx: Context, uri: Uri): ByteArray =
        ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: throw IOException("Cannot open file")

    suspend fun fromUrl(url: String): ByteArray = withContext(Dispatchers.IO) {
        Net.client.newCall(Net.req(url)).execute().use { r ->
            if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
            r.body?.bytes() ?: throw IOException("Empty")
        }
    }

    // ------------------------------------------------------------------ box-to-box over the home network
    const val PORT = 8686
    private var server: ServerSocket? = null

    fun localIp(): String {
        try {
            for (ni in NetworkInterface.getNetworkInterfaces()) {
                if (!ni.isUp || ni.isLoopback) continue
                for (a in ni.inetAddresses) if (a is Inet4Address && a.isSiteLocalAddress) return a.hostAddress ?: continue
            }
        } catch (_: Exception) {}
        return "?"
    }

    /** Serves the backup (encrypted with [code]) until [stopSending] is called. */
    fun startSending(blob: ByteArray) {
        stopSending()
        val ss = ServerSocket(PORT)
        server = ss
        thread(name = "zapp-lan", isDaemon = true) {
            while (!ss.isClosed) {
                try {
                    val s = ss.accept()
                    thread(isDaemon = true) {
                        s.use { sock ->
                            sock.soTimeout = 10_000
                            val input = sock.getInputStream().bufferedReader()
                            val first = input.readLine() ?: ""
                            while (true) { val l = input.readLine() ?: break; if (l.isEmpty()) break }
                            val out = sock.getOutputStream()
                            if (first.contains("/zapp-backup")) {
                                out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nContent-Length: ${blob.size}\r\nConnection: close\r\n\r\n").toByteArray())
                                out.write(blob)
                            } else {
                                out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                            }
                            out.flush()
                        }
                    }
                } catch (_: Exception) { }
            }
        }
    }

    fun stopSending() { try { server?.close() } catch (_: Exception) {}; server = null }

    suspend fun receive(ip: String): ByteArray = fromUrl("http://${ip.trim()}:$PORT/zapp-backup")
}

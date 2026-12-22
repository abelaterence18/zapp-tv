package com.zapptv.backup

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.zapptv.BuildConfig
import com.zapptv.core.CryptoBox
import com.zapptv.core.Prefs
import com.zapptv.data.AppDb
import com.zapptv.data.Repo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * "Export Everything": one .zapp file with the complete, ready-to-watch state of this box –
 * playlists with all channels, movies and series, the TV Guide with its channel links, favourites,
 * progress and every setting. Opened on another box, Zapp switches to it straight away: nothing to download first.
 *
 * Logins are never stored readable: inside the database they are locked to this box's hardware key, and a
 * separate copy is either protected with your password or (if you choose no password) kept as plain text.
 */
object FullExport {
    const val EXT = ".zapp"
    private const val DB_VERSION = 3
    private val SKIP = listOf(".xml", ".tmp", ".part")

    class Info(val encrypted: Boolean, val created: Long, val playlists: List<String>, val fromVersion: String)

    private fun prefsToJson(m: Map<String, *>): JSONObject {
        val o = JSONObject()
        for ((k, v) in m) when (v) {
            is String -> o.put(k, "s:$v"); is Int -> o.put(k, "i:$v"); is Long -> o.put(k, "l:$v")
            is Boolean -> o.put(k, "b:$v"); is Float -> o.put(k, "f:$v")
        }
        return o
    }

    private fun output(ctx: Context, name: String): Pair<OutputStream, String> {
        if (Build.VERSION.SDK_INT >= 29) {
            val cv = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream")
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/ZappTV")
            }
            val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv) ?: throw IOException("Cannot create the file")
            return (ctx.contentResolver.openOutputStream(uri) ?: throw IOException("Cannot write the file")) to "Download/ZappTV/$name"
        }
        @Suppress("DEPRECATION")
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "ZappTV").apply { mkdirs() }
        return File(dir, name).outputStream() to "Download/ZappTV/$name"
    }

    private fun putBytes(z: ZipOutputStream, name: String, b: ByteArray) { z.putNextEntry(ZipEntry(name)); z.write(b); z.closeEntry() }
    private fun putFile(z: ZipOutputStream, name: String, f: File) {
        z.putNextEntry(ZipEntry(name))
        f.inputStream().buffered(256 * 1024).use { it.copyTo(z, 256 * 1024) }
        z.closeEntry()
    }

    /** Writes the file to Download/ZappTV. password "" = no password. Returns where it was saved. */
    suspend fun export(ctx: Context, password: String, step: (String) -> Unit): String = withContext(Dispatchers.IO) {
        com.zapptv.sync.Updates.poll(ctx)
        if (com.zapptv.sync.Updates.running) throw IOException("An update is running – export again when it has finished")
        step("Collecting your setup…")
        val json = Backup.buildJson()
        val pls = Repo.db.playlists().all()
        // everything written so far goes into the main database file, so one file holds it all
        try { Repo.db.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(TRUNCATE)").use { it.moveToFirst() } } catch (_: Throwable) {}
        val name = "Zapp-" + SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date()) + EXT
        val (out, where) = output(ctx, name)
        val meta = JSONObject().put("app", "ZappTV").put("kind", "full").put("v", 1).put("db", DB_VERSION)
            .put("created", System.currentTimeMillis()).put("from", BuildConfig.VERSION_NAME).put("encrypted", password.isNotEmpty())
            .put("playlists", JSONArray(pls.map { it.name }))
        ZipOutputStream(BufferedOutputStream(out, 256 * 1024)).use { z ->
            z.setLevel(5)
            putBytes(z, "meta.json", meta.toString().toByteArray())
            if (password.isNotEmpty()) putBytes(z, "backup.ztv", CryptoBox.encryptWithPassword(json, password))
            else putBytes(z, "backup.json", json)
            @Suppress("DEPRECATION")
            putBytes(z, "sync_prefs.json", prefsToJson(ctx.getSharedPreferences(com.zapptv.core.SplitPrefs.SIDE, Context.MODE_MULTI_PROCESS).all).toString().toByteArray())
            step("Packing channels, movies, series and TV Guide…")
            putFile(z, "db/zapp.db", ctx.getDatabasePath("zapp.db"))
            for (d in listOf("epgcache", "rowhash", "guidefile")) {
                File(ctx.filesDir, d).listFiles()?.forEach { f -> if (f.isFile && SKIP.none { f.name.endsWith(it) }) putFile(z, "files/$d/${f.name}", f) }
            }
        }
        where
    }

    /** Reads only the small description at the start of the file. Null = not a full Zapp export. */
    suspend fun inspect(ctx: Context, uri: Uri): Info? = withContext(Dispatchers.IO) {
        try {
            ZipInputStream(BufferedInputStream(ctx.contentResolver.openInputStream(uri) ?: return@withContext null)).use { z ->
                val e = z.nextEntry ?: return@withContext null
                if (e.name != "meta.json") return@withContext null
                val m = JSONObject(String(z.readBytes()))
                if (m.optString("app") != "ZappTV" || m.optString("kind") != "full") return@withContext null
                val names = m.optJSONArray("playlists")?.let { a -> (0 until a.length()).map { a.optString(it) } } ?: emptyList()
                Info(m.optBoolean("encrypted"), m.optLong("created"), names, m.optString("from"))
            }
        } catch (_: Exception) { null }
    }

    private fun enc(s: String) = if (s.isEmpty()) "" else CryptoBox.encrypt(s)

    /**
     * Switches this box to the state in the file. Everything is checked and prepared first; only then is the
     * current data replaced (so a wrong password or a damaged file changes nothing).
     */
    suspend fun import(ctx: Context, uri: Uri, password: String, step: (String) -> Unit) = withContext(Dispatchers.IO) {
        val tmp = File(ctx.cacheDir, "full_import").apply { deleteRecursively(); mkdirs() }
        try {
            step("Reading the file…")
            ZipInputStream(BufferedInputStream(ctx.contentResolver.openInputStream(uri) ?: throw IOException("Cannot open the file"), 256 * 1024)).use { z ->
                while (true) {
                    val e = z.nextEntry ?: break
                    if (e.isDirectory) continue
                    val out = File(tmp, e.name)
                    // a file name may never point outside the import folder
                    if (!out.canonicalPath.startsWith(tmp.canonicalPath + File.separator)) continue
                    out.parentFile?.mkdirs()
                    out.outputStream().buffered(256 * 1024).use { z.copyTo(it, 256 * 1024) }
                }
            }
            val meta = try { JSONObject(File(tmp, "meta.json").readText()) } catch (_: Exception) { throw IOException("Not a Zapp export file") }
            if (meta.optString("app") != "ZappTV" || meta.optString("kind") != "full") throw IOException("Not a Zapp export file")
            val dbFile = File(tmp, "db/zapp.db")
            if (!dbFile.exists()) throw IOException("The file is incomplete")
            val v = SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READONLY).use { it.version }
            if (v > DB_VERSION) throw IOException("This file comes from a newer Zapp – update Zapp on this box first")
            val raw = File(tmp, "backup.json").takeIf { it.exists() }?.readBytes()
                ?: File(tmp, "backup.ztv").takeIf { it.exists() }?.readBytes()?.let { CryptoBox.decryptWithPassword(it, password) ?: throw IOException("Wrong password") }
                ?: throw IOException("The file is incomplete")
            val o = JSONObject(String(raw, Charsets.UTF_8))
            val pa = o.optJSONArray("playlists") ?: JSONArray()

            step("Preparing…")
            // logins are locked again with this box's own key, inside the new database, before it is used
            var activeId = 0L
            SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READWRITE).use { sdb ->
                for (i in 0 until pa.length()) {
                    val p = pa.getJSONObject(i)
                    val id = p.optLong("id", 0L)
                    if (id == 0L) continue
                    if (p.optBoolean("active")) activeId = id
                    val cv = ContentValues().apply {
                        put("serverEnc", enc(p.optString("server"))); put("userEnc", enc(p.optString("user"))); put("passEnc", enc(p.optString("pass")))
                        put("urlEnc", enc(p.optString("url"))); put("epgUrlEnc", enc(p.optString("epg")))
                    }
                    sdb.update("playlist", cv, "id = ?", arrayOf(id.toString()))
                }
            }

            step("Switching over…")
            // the background updater stops, the database is swapped, then everything opens again on the new data
            killUpdater(ctx)
            com.zapptv.player.PlayerHub.release()
            AppDb.closeForSwap()
            val target = ctx.getDatabasePath("zapp.db")
            for (sfx in listOf("-wal", "-shm", "-journal")) File(target.path + sfx).delete()
            target.delete()
            if (!dbFile.renameTo(target)) dbFile.copyTo(target, overwrite = true)
            for (d in listOf("epgcache", "rowhash", "guidefile")) {
                val dst = File(ctx.filesDir, d); dst.deleteRecursively()
                File(tmp, "files/$d").takeIf { it.exists() }?.copyRecursively(dst, overwrite = true)
            }
            File(ctx.filesDir, "sync_state.json").delete()
            // updater-side settings (fingerprints, guide stamps) – an update is never "half done" after an import
            File(tmp, "sync_prefs.json").takeIf { it.exists() }?.let { f ->
                val j = JSONObject(f.readText())
                @Suppress("DEPRECATION")
                val e = ctx.getSharedPreferences(com.zapptv.core.SplitPrefs.SIDE, Context.MODE_MULTI_PROCESS).edit().clear()
                val it = j.keys()
                while (it.hasNext()) {
                    val k = it.next(); val r = j.optString(k)
                    if (r.length < 2 || r[1] != ':' || k.startsWith("resume")) continue
                    val x = r.substring(2)
                    when (r[0]) {
                        's' -> e.putString(k, x); 'i' -> x.toIntOrNull()?.let { n -> e.putInt(k, n) }
                        'l' -> x.toLongOrNull()?.let { n -> e.putLong(k, n) }; 'b' -> e.putBoolean(k, x == "true")
                        'f' -> x.toFloatOrNull()?.let { n -> e.putFloat(k, n) }
                    }
                }
                e.commit()
            }
            o.optJSONObject("prefs")?.let { Prefs.importJson(it) }
            Repo.init(ctx)
            Prefs.activePlaylist = activeId
            try { com.zapptv.data.Scheduler.schedule(ctx, force = true) } catch (_: Exception) {}
        } finally {
            tmp.deleteRecursively()
        }
    }

    private fun killUpdater(ctx: Context) {
        try {
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
            am.runningAppProcesses?.forEach { if (it.processName == ctx.packageName + ":sync") android.os.Process.killProcess(it.pid) }
        } catch (_: Throwable) {}
    }
}

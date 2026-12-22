package com.zapptv.epg

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.zapptv.data.EpgProgramme
import com.zapptv.data.Repo
import java.io.File
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * The Zapp Cloud Guide as one finished, read-only database file made in the cloud. An update puts the new file next to
 * the old one and switches over with one tiny write: no programme is saved row by row, and the app's own database
 * (playlists, favourites, history) is never busy with the guide.
 *
 * The background updater writes the files, the screens read them. "current" holds the name of the file in use; every
 * reader looks at it (at most twice a second) and moves to the new file by itself. A file that is still open somewhere
 * keeps working after it was removed, so a switch never disturbs what is on screen.
 */
object GuideFile {
    const val FORMAT = 1
    private fun dir(ctx: Context) = File(ctx.filesDir, "guidefile").apply { mkdirs() }
    private fun pointer(ctx: Context) = File(dir(ctx), "current")

    private class Open(val name: String, val db: SQLiteDatabase, val programmes: Int)
    private val lock = ReentrantReadWriteLock()
    private var open: Open? = null
    private var badName = ""
    @Volatile private var lookedAt = 0L

    /** name of the guide file in use ("" = none: the guide is in the app's database) */
    fun current(ctx: Context): String {
        // asked twice at most: between reading the name and looking at the file, the updater may just have switched
        repeat(2) {
            try {
                val p = pointer(ctx)
                if (!p.exists()) return ""
                val n = p.readText().trim()
                if (n.isNotEmpty() && File(dir(ctx), n).exists()) return n
            } catch (_: Exception) {}
        }
        return ""
    }

    private fun openFile(f: File): SQLiteDatabase =
        // a damaged file is only closed, never "repaired": the next update brings a new one
        SQLiteDatabase.openDatabase(f.path, null, SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS) { try { it.close() } catch (_: Throwable) {} }

    /** moves to the newest file when it changed (cheap: one tiny file, at most twice a second) */
    private fun look() {
        val now = android.os.SystemClock.elapsedRealtime()
        if (lookedAt != 0L && now - lookedAt < 500) return
        val ctx = Repo.appCtx
        val name = current(ctx)
        if (name != lock.read { open?.name.orEmpty() } && (name.isEmpty() || name != badName)) lock.write {
            if (name != open?.name.orEmpty()) {
                try { open?.db?.close() } catch (_: Throwable) {}
                open = null
                if (name.isNotEmpty()) try {
                    val db = openFile(File(dir(ctx), name))
                    val n = db.rawQuery("SELECT v FROM info WHERE k = 'programmes'", null).use { if (it.moveToFirst()) it.getString(0).toInt() else 0 }
                    open = Open(name, db, n)
                } catch (_: Exception) { badName = name }
            }
        }
        lookedAt = now
    }

    /** runs a question on the open file; null = there is no guide file */
    private fun <T> ask(q: (Open) -> T): T? {
        look()
        return lock.read { val o = open ?: return null; try { q(o) } catch (_: Exception) { null } }
    }

    fun active(): Boolean = ask { true } ?: false
    fun programmes(): Int = ask { it.programmes } ?: 0

    private const val COLS = "SELECT p.a, p.b, t.t, t.d FROM pr p JOIN txt t ON t.id = p.x WHERE p.c = (SELECT id FROM ch WHERE k = ?)"
    private fun rows(o: Open, channelId: String, tail: String): List<EpgProgramme> =
        o.db.rawQuery("$COLS $tail", arrayOf(channelId.removePrefix(CloudGuide.PREFIX))).use { c ->
            val l = ArrayList<EpgProgramme>(c.count)
            while (c.moveToNext()) l.add(EpgProgramme(channelId, c.getLong(0) * 1000, c.getLong(1) * 1000, c.getString(2), c.getString(3)))
            l
        }

    fun upcoming(channelId: String, now: Long, n: Int): List<EpgProgramme>? =
        ask { rows(it, channelId, "AND p.b > ${now / 1000} ORDER BY p.a LIMIT $n") }

    fun range(channelId: String, from: Long, to: Long): List<EpgProgramme>? =
        ask { rows(it, channelId, "AND p.b > ${Math.floorDiv(from, 1000L)} AND p.a < ${(to + 999) / 1000} ORDER BY p.a") }

    fun startingBetween(from: Long, to: Long, minStop: Long): List<EpgProgramme>? = ask { o ->
        o.db.rawQuery("SELECT c.k, p.a, p.b, t.t, t.d FROM pr p JOIN ch c ON c.id = p.c JOIN txt t ON t.id = p.x " +
            "WHERE p.a >= ${from / 1000} AND p.a <= ${to / 1000} AND p.b > ${minStop / 1000}", null).use { c ->
            val l = ArrayList<EpgProgramme>(4096)
            while (c.moveToNext()) l.add(EpgProgramme(CloudGuide.PREFIX + c.getString(0), c.getLong(1) * 1000, c.getLong(2) * 1000, c.getString(3), c.getString(4)))
            l
        }
    }

    fun countStarts(a: Long, b: Long): Int? = ask { o ->
        o.db.rawQuery("SELECT COUNT(*) FROM pr WHERE a >= ${a / 1000} AND a < ${b / 1000}", null).use { if (it.moveToFirst()) it.getInt(0) else 0 }
    }

    // ------------------------------------------------------------------ writing (background updater only)
    /** room for the new file next to the one in use, with some to spare */
    fun hasRoom(ctx: Context, bytes: Long): Boolean = try { dir(ctx).usableSpace > bytes + 150L * 1024 * 1024 } catch (_: Exception) { false }

    /** unpacks and checks the new file, writes the channel links to [mapping]; nothing is switched yet */
    fun prepare(ctx: Context, name: String, plain: java.io.InputStream, size: Long, mapping: File, onFrac: (Float) -> Unit) {
        val tmp = File(dir(ctx), "new.tmp")
        try {
            java.io.FileOutputStream(tmp).use { out ->
                val buf = ByteArray(256 * 1024)
                var got = 0L
                while (true) {
                    val n = plain.read(buf); if (n < 0) break
                    out.write(buf, 0, n); got += n
                    if (got > size) break
                    onFrac((got.toFloat() / size.coerceAtLeast(1L)).coerceAtMost(1f))
                }
                out.fd.sync()       // complete on the storage before anything points to it (box switched off at the plug)
                if (got != size) throw CloudGuide.CloudError("the guide file is not complete")
            }
            openFile(tmp).use { db ->
                if (db.version != FORMAT) throw CloudGuide.CloudError("the guide file has another format")
                val n = db.rawQuery("SELECT v FROM info WHERE k = 'programmes'", null).use { if (it.moveToFirst()) it.getString(0).toInt() else 0 }
                if (n <= 0) throw CloudGuide.CloudError("the guide file is empty")
                val mt = File(mapping.path + ".tmp")
                mt.bufferedWriter().use { w ->
                    db.rawQuery("SELECT sid, k, n FROM map", null).use { c -> while (c.moveToNext()) { w.write(c.getString(0)); w.write("\t"); w.write(c.getString(1)); w.write("\t"); w.write(c.getString(2)); w.write("\n") } }
                }
                if (!mt.renameTo(mapping)) throw java.io.IOException("the channel links could not be saved")
            }
            if (!tmp.renameTo(File(dir(ctx), name))) throw java.io.IOException("the guide file could not be saved")
        } finally { tmp.delete() }
    }

    /** the switch: from now on every screen reads this file; older ones go */
    fun use(ctx: Context, name: String) {
        val p = pointer(ctx); val t = File(p.path + ".tmp")
        java.io.FileOutputStream(t).use { it.write(name.toByteArray()); it.fd.sync() }
        if (!t.renameTo(p)) throw java.io.IOException("the new guide could not be switched on")
        lookedAt = 0L
        dir(ctx).listFiles()?.forEach { if (it.name != name && it.name != p.name) it.delete() }
    }

    /** back to the guide in the app's database */
    fun clear(ctx: Context) {
        val d = dir(ctx)
        pointer(ctx).delete()
        d.listFiles()?.forEach { it.delete() }
        lookedAt = 0L
    }
}

/** Where the screens ask for programmes: Cloud Guide channels from the guide file, everything else from the database. */
object GuideStore {
    private fun cloud(id: String) = id.startsWith(CloudGuide.PREFIX)
    private suspend fun <T> io(f: suspend () -> T): T = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { f() }

    suspend fun upcoming(id: String, now: Long, n: Int): List<EpgProgramme> = io {
        (if (cloud(id)) GuideFile.upcoming(id, now, n) else null) ?: Repo.db.epg().upcoming(id, now, n)
    }

    suspend fun range(id: String, from: Long, to: Long): List<EpgProgramme> = io {
        val f = (if (cloud(id)) GuideFile.range(id, from, to) else null) ?: return@io Repo.db.epg().range(id, from, to)
        // the first days after the change: older history is still in the database (it goes by itself after 3 days)
        val first = f.firstOrNull()?.start ?: minOf(to, System.currentTimeMillis() - 12 * 3600_000L)
        if (from >= first) f else Repo.db.epg().range(id, from, first).filter { it.stop <= first } + f
    }

    suspend fun startingBetween(from: Long, to: Long, minStop: Long): List<EpgProgramme> = io {
        val f = GuideFile.startingBetween(from, to, minStop) ?: return@io Repo.db.epg().startingBetween(from, to, minStop)
        f + Repo.db.epg().startingBetween(from, to, minStop).filter { !cloud(it.channelId) }
    }

    suspend fun programmeCount(): Int = io { if (GuideFile.active()) GuideFile.programmes() else Repo.db.epg().programmeCount() }
    suspend fun hasProgrammes(): Boolean = io { GuideFile.active() || Repo.db.epg().hasProgrammes() }
    suspend fun countStarts(a: Long, b: Long): Int = io { GuideFile.countStarts(a, b) ?: Repo.db.epg().countStarts(a, b) }
}

package com.zapptv.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [
        Playlist::class, Category::class, LiveChannel::class, Movie::class, Series::class, M3uEpisode::class,
        Favorite::class, History::class, EpgChannel::class, EpgProgramme::class, EpgOverride::class, FootballPin::class
    ],
    version = 1,
    exportSchema = false
)
abstract class AppDb : RoomDatabase() {
    abstract fun playlists(): PlaylistDao
    abstract fun categories(): CategoryDao
    abstract fun live(): LiveDao
    abstract fun movies(): MovieDao
    abstract fun series(): SeriesDao
    abstract fun user(): UserDao
    abstract fun epg(): EpgDao

    companion object {
        @Volatile private var inst: AppDb? = null
        fun get(ctx: Context): AppDb = inst ?: synchronized(this) {
            inst ?: Room.databaseBuilder(ctx.applicationContext, AppDb::class.java, "zapp.db")
                .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                // the app and the background updater share this database: changes made by one appear at once in the other
                .enableMultiInstanceInvalidation()
                .setTransactionExecutor(com.zapptv.core.Bg.dbWrites)
                .fallbackToDestructiveMigration()
                .addCallback(object : RoomDatabase.Callback() {
                    override fun onOpen(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                        try { db.query("PRAGMA busy_timeout = 30000").use { it.moveToFirst() } } catch (_: Throwable) {}
                        // write-ahead log: a commit no longer waits for the slow flash memory of TV boxes to confirm twice
                        try { db.query("PRAGMA synchronous = NORMAL").use { it.moveToFirst() } } catch (_: Throwable) {}
                        try { db.query("PRAGMA temp_store = MEMORY").use { it.moveToFirst() } } catch (_: Throwable) {}
                    }
                })
                .build().also { inst = it }
        }
    }
}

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
    version = 2,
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

        /** programmes grouped by channel + time in one compact table (no separate row numbers) */
        fun createProgrammes(db: androidx.sqlite.db.SupportSQLiteDatabase) {
            db.execSQL("DROP TABLE IF EXISTS `epg_programme`")
            db.execSQL("CREATE TABLE IF NOT EXISTS `epg_programme` (`channelId` TEXT NOT NULL, `start` INTEGER NOT NULL, `stop` INTEGER NOT NULL, " +
                "`title` TEXT NOT NULL, `descr` TEXT NOT NULL, PRIMARY KEY(`channelId`, `start`)) WITHOUT ROWID")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_epg_programme_start` ON `epg_programme` (`start`)")
        }

        val MIGRATION_1_2 = object : androidx.room.migration.Migration(1, 2) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) { createProgrammes(db) }
        }
        fun get(ctx: Context): AppDb = inst ?: synchronized(this) {
            inst ?: Room.databaseBuilder(ctx.applicationContext, AppDb::class.java, "zapp.db")
                .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                // the app and the background updater share this database: changes made by one appear at once in the other
                .enableMultiInstanceInvalidation()
                .setTransactionExecutor(com.zapptv.core.Bg.dbWrites)
                // version 2 changes only how TV Guide programmes are stored: playlists, favourites, progress and settings
                // stay; the guide is simply loaded again (that happens by itself on the next start)
                .addMigrations(MIGRATION_1_2)
                .fallbackToDestructiveMigration()
                .addCallback(object : RoomDatabase.Callback() {
                    override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                        // new installs get the same compact programme table as updated ones
                        try { createProgrammes(db) } catch (_: Throwable) {}
                    }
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

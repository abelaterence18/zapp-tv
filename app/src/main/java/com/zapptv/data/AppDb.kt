package com.zapptv.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory

@Database(
    entities = [
        Playlist::class, Category::class, LiveChannel::class, Movie::class, Series::class, M3uEpisode::class,
        Favorite::class, History::class, EpgChannel::class, EpgProgramme::class, EpgOverride::class, FootballPin::class
    ],
    version = 3,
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

        private fun exists(db: SupportSQLiteDatabase, table: String): Boolean =
            db.query("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?", arrayOf(table)).use { it.moveToFirst() }
        private fun names(db: SupportSQLiteDatabase, pragma: String): List<String> =
            db.query(pragma).use { c -> val i = c.getColumnIndex("name"); buildList { while (c.moveToNext()) add(c.getString(i)) } }

        /**
         * Brings the TV Guide programme table to the current layout. Instant on any box: the old table is only renamed
         * (it is emptied later, in small steps, by the background updater) – nothing slow happens while the app opens.
         * Safe to run twice (both the app and the updater may open the database at the same moment).
         * Playlists, favourites, progress and settings are never touched.
         */
        fun upgradeProgrammes(db: SupportSQLiteDatabase) {
            if (exists(db, "epg_programme") && "idx_prog_start" !in names(db, "PRAGMA index_list(`epg_programme`)")) {
                val old = if ("pid" in names(db, "PRAGMA table_info(`epg_programme`)")) "epg_old_v1" else "epg_old_v2"
                if (exists(db, old)) db.execSQL("DROP TABLE `$old`")
                db.execSQL("ALTER TABLE `epg_programme` RENAME TO `$old`")
            }
            db.execSQL("CREATE TABLE IF NOT EXISTS `epg_programme` (`channelId` TEXT NOT NULL, `start` INTEGER NOT NULL, `stop` INTEGER NOT NULL, " +
                "`title` TEXT NOT NULL, `descr` TEXT NOT NULL, PRIMARY KEY(`channelId`, `start`))")
            db.execSQL("CREATE INDEX IF NOT EXISTS `idx_prog_start` ON `epg_programme` (`start`)")
        }

        private val MIGRATION_1_3 = object : Migration(1, 3) { override fun migrate(db: SupportSQLiteDatabase) = upgradeProgrammes(db) }
        private val MIGRATION_2_3 = object : Migration(2, 3) { override fun migrate(db: SupportSQLiteDatabase) = upgradeProgrammes(db) }

        /** Old guide tables left by the upgrade are emptied in small steps (the app keeps working), then removed. */
        suspend fun dropOldGuideTables() {
            val db = inst?.openHelper?.writableDatabase ?: return
            for (t in listOf("epg_old_v1", "epg_old_v2")) {
                try {
                    if (!exists(db, t)) continue
                    while (db.query("SELECT 1 FROM `$t` LIMIT 1").use { it.moveToFirst() }) {
                        db.execSQL("DELETE FROM `$t` WHERE channelId IN (SELECT DISTINCT channelId FROM `$t` LIMIT 40)")
                        kotlinx.coroutines.delay(com.zapptv.core.Bg.breather + 20)
                    }
                    db.execSQL("DROP TABLE IF EXISTS `$t`")
                } catch (_: Throwable) {}
            }
        }

        /**
         * Tune-up after an update: SQLite refreshes its knowledge of the tables (how many channels, programmes, …), so
         * it keeps choosing the quickest way to read folders, the guide and Continue Watching as the data changes every
         * day. Bounded to a small sample per index, so it takes about a second even on a slow box; older Android
         * versions simply ignore it. The settings, data and guide are not touched.
         */
        @Volatile private var tunedAt = 0L
        fun tuneUp() {
            val now = System.currentTimeMillis()
            if (now - tunedAt < 30 * 60_000L) return
            tunedAt = now
            try {
                val db = inst?.openHelper?.writableDatabase ?: return
                // only where SQLite can keep it short (3.32+, Android 12 and newer): older versions would read whole
                // tables of a million programmes for it, and the screens would wait – there it is simply not done
                val v = db.query("SELECT sqlite_version()").use { if (it.moveToFirst()) it.getString(0) else "" }
                    .split('.').mapNotNull { it.toIntOrNull() }
                if (v.size < 2 || v[0] < 3 || (v[0] == 3 && v[1] < 32)) return
                db.query("PRAGMA analysis_limit = 400").use { it.moveToFirst() }
                db.query("PRAGMA optimize").use { while (it.moveToNext()) {} }
                db.query("PRAGMA wal_checkpoint(PASSIVE)").use { it.moveToFirst() }
            } catch (_: Throwable) {}
        }

        /** an imported database replaces this one: close it; the next Repo.init opens the new file */
        fun closeForSwap() = synchronized(this) { try { inst?.close() } catch (_: Throwable) {}; inst = null }

        fun get(ctx: Context): AppDb = inst ?: synchronized(this) {
            inst ?: Room.databaseBuilder(ctx.applicationContext, AppDb::class.java, "zapp.db")
                .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                // the app and the background updater share this database: changes made by one appear at once in the other
                .enableMultiInstanceInvalidation()
                .setTransactionExecutor(com.zapptv.core.Bg.dbWrites)
                // the updater keeps its single lane; in the app, screens never wait behind a save
                .setQueryExecutor(if (com.zapptv.sync.SyncProc.isUpdater) com.zapptv.core.Bg.dbWrites else com.zapptv.core.Bg.dbReads)
                // waits for the other process instead of failing while it opens the database
                .openHelperFactory(PatientFactory())
                .addMigrations(MIGRATION_1_3, MIGRATION_2_3)
                .fallbackToDestructiveMigration()
                .fallbackToDestructiveMigrationOnDowngrade()
                .addCallback(object : RoomDatabase.Callback() {
                    override fun onOpen(db: SupportSQLiteDatabase) {
                        try { db.query("PRAGMA busy_timeout = 30000").use { it.moveToFirst() } } catch (_: Throwable) {}
                        // Your own data (history, favourites, progress) is written to storage at once, so it survives the box
                        // being switched off at the plug. Only the background updater (lists that can always be downloaded
                        // again) uses the faster mode.
                        val sync = if (com.zapptv.sync.SyncProc.isUpdater) "NORMAL" else "FULL"
                        try { db.query("PRAGMA synchronous = $sync").use { it.moveToFirst() } } catch (_: Throwable) {}
                        try { db.query("PRAGMA temp_store = MEMORY").use { it.moveToFirst() } } catch (_: Throwable) {}
                        // the write-ahead file shrinks back to 32 MB after each big save (instead of staying as large as the
                        // biggest guide update ever was), so reading the database stays quick
                        try { db.query("PRAGMA journal_size_limit = 33554432").use { it.moveToFirst() } } catch (_: Throwable) {}
                    }
                })
                .build().also { inst = it }
        }
    }
}

/**
 * Sets a long wait for a busy database before anything else happens on a new connection (also before an upgrade),
 * so when the app and the background updater open the database together, one waits for the other instead of crashing.
 */
private class PatientFactory(private val inner: SupportSQLiteOpenHelper.Factory = FrameworkSQLiteOpenHelperFactory()) : SupportSQLiteOpenHelper.Factory {
    override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper {
        val cb = configuration.callback
        val wrapped = object : SupportSQLiteOpenHelper.Callback(cb.version) {
            override fun onConfigure(db: SupportSQLiteDatabase) {
                try { db.query("PRAGMA busy_timeout = 30000").use { it.moveToFirst() } } catch (_: Throwable) {}
                cb.onConfigure(db)
            }
            override fun onCreate(db: SupportSQLiteDatabase) = cb.onCreate(db)
            override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = cb.onUpgrade(db, oldVersion, newVersion)
            override fun onDowngrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = cb.onDowngrade(db, oldVersion, newVersion)
            override fun onOpen(db: SupportSQLiteDatabase) = cb.onOpen(db)
            override fun onCorruption(db: SupportSQLiteDatabase) = cb.onCorruption(db)
        }
        return inner.create(
            SupportSQLiteOpenHelper.Configuration.builder(configuration.context)
                .name(configuration.name).callback(wrapped)
                .noBackupDirectory(configuration.useNoBackupDirectory)
                .allowDataLossOnRecovery(configuration.allowDataLossOnRecovery)
                .build()
        )
    }
}

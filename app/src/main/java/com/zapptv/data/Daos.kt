package com.zapptv.data

import androidx.paging.PagingSource
import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface PlaylistDao {
    @Query("SELECT * FROM playlist ORDER BY id") suspend fun all(): List<Playlist>
    @Query("SELECT * FROM playlist ORDER BY id") fun observeAll(): Flow<List<Playlist>>
    @Query("SELECT * FROM playlist WHERE id = :id") suspend fun get(id: Long): Playlist?
    @Query("SELECT * FROM playlist WHERE id = :id") fun observe(id: Long): Flow<Playlist?>
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun upsert(p: Playlist): Long
    @Query("DELETE FROM playlist WHERE id = :id") suspend fun delete(id: Long)
    @Query("UPDATE playlist SET expiry = :expiry, maxConn = :conn, status = :status WHERE id = :id") suspend fun setAccount(id: Long, expiry: Long, conn: Int, status: String)
}

@Dao
interface CategoryDao {
    @Query("SELECT * FROM category WHERE playlistId = :p AND kind = :kind ORDER BY sortIdx")
    suspend fun list(p: Long, kind: Int): List<Category>
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun insertAll(list: List<Category>)
    @Query("DELETE FROM category WHERE playlistId = :p AND kind = :kind") suspend fun clear(p: Long, kind: Int)
    @Query("DELETE FROM category WHERE playlistId = :p") suspend fun clearAll(p: Long)
}

@Dao
interface LiveDao {
    // (hidden channels are left out by row number: SQLite then skips through the index alone and never opens the
    // 50,000 rows before the one it needs – opening All Channels at your channel is much quicker)
    @Query("SELECT * FROM live WHERE playlistId = :p AND rowid NOT IN (SELECT h.rowid FROM favorite f INNER JOIN live h ON h.playlistId = f.playlistId AND h.streamId = f.itemId WHERE f.playlistId = :p AND f.kind = 9) ORDER BY sortIdx")
    fun pageAll(p: Long): PagingSource<Int, LiveChannel>
    @Query("SELECT * FROM live WHERE playlistId = :p AND rowid NOT IN (SELECT h.rowid FROM favorite f INNER JOIN live h ON h.playlistId = f.playlistId AND h.streamId = f.itemId WHERE f.playlistId = :p AND f.kind = 9) AND categoryId = :c ORDER BY sortIdx")
    fun pageCat(p: Long, c: String): PagingSource<Int, LiveChannel>
    @Query("SELECT l.* FROM live l INNER JOIN favorite f ON f.playlistId = l.playlistId AND f.itemId = l.streamId AND f.kind = 0 WHERE l.playlistId = :p ORDER BY f.addedAt DESC")
    fun pageFav(p: Long): PagingSource<Int, LiveChannel>
    @Query("SELECT l.* FROM live l INNER JOIN history h ON h.playlistId = l.playlistId AND h.itemId = l.streamId AND h.kind = 0 WHERE l.playlistId = :p ORDER BY h.updatedAt DESC LIMIT 100")
    fun pageRecent(p: Long): PagingSource<Int, LiveChannel>
    @Query("SELECT l.* FROM live l INNER JOIN history h ON h.playlistId = l.playlistId AND h.itemId = l.streamId AND h.kind = 0 WHERE l.playlistId = :p ORDER BY h.updatedAt DESC LIMIT :limit")
    suspend fun recentList(p: Long, limit: Int): List<LiveChannel>
    @Query("SELECT streamId, epgId FROM live WHERE playlistId = :p AND epgId != ''")
    suspend fun epgLinks(p: Long): List<EpgLink>

    @Query("SELECT * FROM live WHERE playlistId = :p AND streamId = :id") suspend fun get(p: Long, id: String): LiveChannel?
    @Query("SELECT * FROM live WHERE playlistId = :p AND num = :num LIMIT 1") suspend fun byNum(p: Long, num: Int): LiveChannel?
    @Query("SELECT * FROM live WHERE playlistId = :p AND search LIKE :q ORDER BY sortIdx LIMIT :limit")
    suspend fun search(p: Long, q: String, limit: Int): List<LiveChannel>
    // instant search (SearchIndex): every name key in list order, then the found rows by their row number
    @Query("SELECT rowid AS rid, search AS s FROM live WHERE playlistId = :p ORDER BY sortIdx") suspend fun searchKeys(p: Long): List<SearchRow>
    @Query("SELECT * FROM live WHERE rowid IN (:ids)") suspend fun byRowids(ids: List<Long>): List<LiveChannel>

    // zapping neighbours (index backed, constant time even with 100k channels)
    @Query("SELECT * FROM live WHERE playlistId = :p AND streamId NOT IN (SELECT itemId FROM favorite WHERE playlistId = :p AND kind = 9) AND categoryId = :c AND sortIdx > :idx ORDER BY sortIdx LIMIT 1") suspend fun nextInCat(p: Long, c: String, idx: Int): LiveChannel?
    @Query("SELECT * FROM live WHERE playlistId = :p AND streamId NOT IN (SELECT itemId FROM favorite WHERE playlistId = :p AND kind = 9) AND categoryId = :c AND sortIdx < :idx ORDER BY sortIdx DESC LIMIT 1") suspend fun prevInCat(p: Long, c: String, idx: Int): LiveChannel?
    @Query("SELECT * FROM live WHERE playlistId = :p AND streamId NOT IN (SELECT itemId FROM favorite WHERE playlistId = :p AND kind = 9) AND categoryId = :c ORDER BY sortIdx LIMIT 1") suspend fun firstInCat(p: Long, c: String): LiveChannel?
    @Query("SELECT * FROM live WHERE playlistId = :p AND streamId NOT IN (SELECT itemId FROM favorite WHERE playlistId = :p AND kind = 9) AND categoryId = :c ORDER BY sortIdx DESC LIMIT 1") suspend fun lastInCat(p: Long, c: String): LiveChannel?
    @Query("SELECT * FROM live WHERE playlistId = :p AND streamId NOT IN (SELECT itemId FROM favorite WHERE playlistId = :p AND kind = 9) AND sortIdx > :idx ORDER BY sortIdx LIMIT 1") suspend fun nextAll(p: Long, idx: Int): LiveChannel?
    @Query("SELECT * FROM live WHERE playlistId = :p AND streamId NOT IN (SELECT itemId FROM favorite WHERE playlistId = :p AND kind = 9) AND sortIdx < :idx ORDER BY sortIdx DESC LIMIT 1") suspend fun prevAll(p: Long, idx: Int): LiveChannel?
    @Query("SELECT * FROM live WHERE playlistId = :p AND streamId NOT IN (SELECT itemId FROM favorite WHERE playlistId = :p AND kind = 9) ORDER BY sortIdx LIMIT 1") suspend fun firstAll(p: Long): LiveChannel?
    @Query("SELECT * FROM live WHERE playlistId = :p AND streamId NOT IN (SELECT itemId FROM favorite WHERE playlistId = :p AND kind = 9) ORDER BY sortIdx DESC LIMIT 1") suspend fun lastAll(p: Long): LiveChannel?
    @Query("SELECT COUNT(*) FROM live WHERE playlistId = :p AND rowid NOT IN (SELECT h.rowid FROM favorite f INNER JOIN live h ON h.playlistId = f.playlistId AND h.streamId = f.itemId WHERE f.playlistId = :p AND f.kind = 9) AND categoryId = :c AND sortIdx < :idx") suspend fun positionInCat(p: Long, c: String, idx: Int): Int
    @Query("SELECT COUNT(*) FROM live WHERE playlistId = :p AND rowid NOT IN (SELECT h.rowid FROM favorite f INNER JOIN live h ON h.playlistId = f.playlistId AND h.streamId = f.itemId WHERE f.playlistId = :p AND f.kind = 9) AND sortIdx < :idx") suspend fun positionAll(p: Long, idx: Int): Int
    @Query("SELECT l.* FROM live l INNER JOIN favorite f ON f.playlistId = l.playlistId AND f.itemId = l.streamId AND f.kind = 0 WHERE l.playlistId = :p ORDER BY f.addedAt DESC")
    suspend fun favList(p: Long): List<LiveChannel>

    @Query("SELECT streamId, name, categoryId, epgChannelId, epgId FROM live WHERE playlistId = :p ORDER BY sortIdx LIMIT :limit OFFSET :offset")
    suspend fun lite(p: Long, limit: Int, offset: Int): List<LiveLite>
    @Query("UPDATE live SET epgId = :epgId WHERE playlistId = :p AND streamId = :id") suspend fun setEpg(p: Long, id: String, epgId: String)
    @Query("SELECT * FROM live WHERE playlistId = :p AND epgId IN (:ids)") suspend fun byEpgIds(p: Long, ids: List<String>): List<LiveChannel>
    @Query("SELECT DISTINCT epgId FROM live WHERE epgId != ''") suspend fun allMappedEpgIds(): List<String>
    @Query("SELECT DISTINCT epgChannelId FROM live WHERE epgChannelId != ''") suspend fun allProviderEpgIds(): List<String>
    @Query("SELECT COUNT(*) FROM live WHERE playlistId = :p AND epgId != ''") suspend fun mappedCount(p: Long): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun insertAll(list: List<LiveChannel>)
    @Query("DELETE FROM live WHERE playlistId = :p") suspend fun clear(p: Long)
    @Query("UPDATE live SET playlistId = :p WHERE playlistId = :tmp") suspend fun promote(p: Long, tmp: Long)
    @Query("DELETE FROM live WHERE playlistId = :p AND streamId IN (:ids)") suspend fun deleteIds(p: Long, ids: List<String>)
    @Query("SELECT COUNT(*) FROM live WHERE playlistId = :p") suspend fun count(p: Long): Int

    /** the stored rows, a part at a time (rebuilds the memory of the last update) */
    @Query("SELECT * FROM live WHERE playlistId = :p AND streamId > :after ORDER BY streamId LIMIT :n") suspend fun rowsAfter(p: Long, after: String, n: Int): List<LiveChannel>
    @Query("UPDATE live SET sortIdx = :v WHERE playlistId = :p AND streamId = :id") suspend fun setSort(p: Long, id: String, v: Int)
    @Query("UPDATE live SET num = :v WHERE playlistId = :p AND streamId = :id") suspend fun setNum(p: Long, id: String, v: Int)
    /** channel numbers of neighbours that all moved by the same amount */
    @Query("UPDATE live SET num = num + :d WHERE playlistId = :p AND sortIdx BETWEEN :a AND :b") suspend fun shiftNums(p: Long, a: Int, b: Int, d: Int)
}

@Dao
interface MovieDao {
    @Query("SELECT * FROM movie WHERE playlistId = :p ORDER BY sortIdx") fun pageAll(p: Long): PagingSource<Int, Movie>
    @Query("SELECT * FROM movie WHERE playlistId = :p AND categoryId = :c ORDER BY sortIdx") fun pageCat(p: Long, c: String): PagingSource<Int, Movie>
    @Query("SELECT * FROM movie WHERE playlistId = :p ORDER BY added DESC") fun pageRecent(p: Long): PagingSource<Int, Movie>
    @Query("SELECT m.* FROM movie m INNER JOIN favorite f ON f.playlistId = m.playlistId AND f.itemId = m.streamId AND f.kind = 1 WHERE m.playlistId = :p ORDER BY f.addedAt DESC")
    fun pageFav(p: Long): PagingSource<Int, Movie>
    @Query("SELECT m.* FROM movie m INNER JOIN history h ON h.playlistId = m.playlistId AND h.itemId = m.streamId AND h.kind = 1 WHERE m.playlistId = :p ORDER BY h.updatedAt DESC")
    fun pageContinue(p: Long): PagingSource<Int, Movie>
    @Query("SELECT * FROM movie WHERE playlistId = :p AND search LIKE :q ORDER BY sortIdx LIMIT :limit") suspend fun search(p: Long, q: String, limit: Int): List<Movie>
    // instant search (SearchIndex): every name key in list order, then the found rows by their row number
    @Query("SELECT rowid AS rid, search AS s FROM movie WHERE playlistId = :p ORDER BY sortIdx") suspend fun searchKeys(p: Long): List<SearchRow>
    @Query("SELECT * FROM movie WHERE rowid IN (:ids)") suspend fun byRowids(ids: List<Long>): List<Movie>
    @Query("SELECT * FROM movie WHERE playlistId = :p AND streamId = :id") suspend fun get(p: Long, id: String): Movie?
    @Query("SELECT * FROM movie WHERE playlistId = :p AND cover != '' ORDER BY added DESC LIMIT :n") suspend fun latest(p: Long, n: Int): List<Movie>
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun insertAll(list: List<Movie>)
    @Query("DELETE FROM movie WHERE playlistId = :p") suspend fun clear(p: Long)
    @Query("UPDATE movie SET playlistId = :p WHERE playlistId = :tmp") suspend fun promote(p: Long, tmp: Long)
    @Query("DELETE FROM movie WHERE playlistId = :p AND streamId IN (:ids)") suspend fun deleteIds(p: Long, ids: List<String>)
    @Query("SELECT COUNT(*) FROM movie WHERE playlistId = :p") suspend fun count(p: Long): Int

    /** the stored rows, a part at a time (rebuilds the memory of the last update) */
    @Query("SELECT * FROM movie WHERE playlistId = :p AND streamId > :after ORDER BY streamId LIMIT :n") suspend fun rowsAfter(p: Long, after: String, n: Int): List<Movie>
    @Query("UPDATE movie SET sortIdx = :v WHERE playlistId = :p AND streamId = :id") suspend fun setSort(p: Long, id: String, v: Int)
}

@Dao
interface SeriesDao {
    @Query("SELECT * FROM series WHERE playlistId = :p ORDER BY sortIdx") fun pageAll(p: Long): PagingSource<Int, Series>
    @Query("SELECT * FROM series WHERE playlistId = :p AND categoryId = :c ORDER BY sortIdx") fun pageCat(p: Long, c: String): PagingSource<Int, Series>
    @Query("SELECT * FROM series WHERE playlistId = :p ORDER BY added DESC") fun pageRecent(p: Long): PagingSource<Int, Series>
    @Query("SELECT s.* FROM series s INNER JOIN favorite f ON f.playlistId = s.playlistId AND f.itemId = s.seriesId AND f.kind = 2 WHERE s.playlistId = :p ORDER BY f.addedAt DESC")
    fun pageFav(p: Long): PagingSource<Int, Series>
    @Query("SELECT s.* FROM series s INNER JOIN history h ON h.playlistId = s.playlistId AND h.itemId = s.seriesId AND h.kind = 2 WHERE s.playlistId = :p ORDER BY h.updatedAt DESC")
    fun pageContinue(p: Long): PagingSource<Int, Series>
    @Query("SELECT * FROM series WHERE playlistId = :p AND search LIKE :q ORDER BY sortIdx LIMIT :limit") suspend fun search(p: Long, q: String, limit: Int): List<Series>
    // instant search (SearchIndex): every name key in list order, then the found rows by their row number
    @Query("SELECT rowid AS rid, search AS s FROM series WHERE playlistId = :p ORDER BY sortIdx") suspend fun searchKeys(p: Long): List<SearchRow>
    @Query("SELECT * FROM series WHERE rowid IN (:ids)") suspend fun byRowids(ids: List<Long>): List<Series>
    @Query("SELECT * FROM series WHERE playlistId = :p AND seriesId = :id") suspend fun get(p: Long, id: String): Series?
    @Query("SELECT * FROM series WHERE playlistId = :p AND cover != '' ORDER BY added DESC LIMIT :n") suspend fun latest(p: Long, n: Int): List<Series>
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun insertAll(list: List<Series>)
    @Query("DELETE FROM series WHERE playlistId = :p") suspend fun clear(p: Long)
    @Query("UPDATE series SET playlistId = :p WHERE playlistId = :tmp") suspend fun promote(p: Long, tmp: Long)
    @Query("DELETE FROM series WHERE playlistId = :p AND seriesId IN (:ids)") suspend fun deleteIds(p: Long, ids: List<String>)
    @Query("SELECT COUNT(*) FROM series WHERE playlistId = :p") suspend fun count(p: Long): Int

    /** the stored rows, a part at a time (rebuilds the memory of the last update) */
    @Query("SELECT * FROM series WHERE playlistId = :p AND seriesId > :after ORDER BY seriesId LIMIT :n") suspend fun rowsAfter(p: Long, after: String, n: Int): List<Series>
    @Query("UPDATE series SET sortIdx = :v WHERE playlistId = :p AND seriesId = :id") suspend fun setSort(p: Long, id: String, v: Int)

    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun insertEpisodes(list: List<M3uEpisode>)
    @Query("DELETE FROM m3u_episode WHERE playlistId = :p") suspend fun clearEpisodes(p: Long)
    @Query("UPDATE m3u_episode SET playlistId = :p WHERE playlistId = :tmp") suspend fun promoteEpisodes(p: Long, tmp: Long)
    @Query("SELECT * FROM m3u_episode WHERE playlistId = :p AND seriesId = :s ORDER BY season, episode") suspend fun episodes(p: Long, s: String): List<M3uEpisode>
}

@Dao
interface UserDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun addFav(f: Favorite)
    @Query("DELETE FROM favorite WHERE playlistId = :p AND kind = :k AND itemId = :id") suspend fun removeFav(p: Long, k: Int, id: String)
    @Query("SELECT COUNT(*) FROM favorite WHERE playlistId = :p AND kind = :k AND itemId = :id") suspend fun isFav(p: Long, k: Int, id: String): Int
    @Query("SELECT * FROM favorite") suspend fun allFavs(): List<Favorite>
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun insertFavs(l: List<Favorite>)

    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putHistory(h: History)
    /** channel history keeps only the last 6 channels */
    @Query("DELETE FROM history WHERE playlistId = :p AND kind = 0 AND itemId NOT IN (SELECT itemId FROM history WHERE playlistId = :p AND kind = 0 ORDER BY updatedAt DESC LIMIT 6)")
    suspend fun trimLiveHistory(p: Long)
    @Query("SELECT * FROM history WHERE playlistId = :p AND kind = :k AND itemId = :id") suspend fun history(p: Long, k: Int, id: String): History?
    @Query("SELECT * FROM history WHERE playlistId = :p AND kind = :k") suspend fun historyOfKind(p: Long, k: Int): List<History>
    @Query("SELECT * FROM history WHERE playlistId = :p AND kind IN (1, 3) AND positionMs > 0 ORDER BY updatedAt DESC LIMIT :limit") suspend fun continueWatching(p: Long, limit: Int): List<History>
    @Query("SELECT * FROM history WHERE playlistId = :p AND kind = 3 AND extra LIKE :seriesPrefix") suspend fun episodeHistory(p: Long, seriesPrefix: String): List<History>
    @Query("DELETE FROM history WHERE playlistId = :p AND kind = 3 AND extra LIKE :seriesPrefix") suspend fun removeEpisodeHistory(p: Long, seriesPrefix: String)
    @Query("SELECT * FROM history") suspend fun allHistory(): List<History>
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun insertHistory(l: List<History>)
    @Query("DELETE FROM history WHERE playlistId = :p AND kind = :k AND itemId = :id") suspend fun removeHistory(p: Long, k: Int, id: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putOverride(o: EpgOverride)
    @Query("DELETE FROM epg_override WHERE playlistId = :p AND streamId = :id") suspend fun removeOverride(p: Long, id: String)
    @Query("SELECT * FROM epg_override WHERE playlistId = :p") suspend fun overrides(p: Long): List<EpgOverride>
    @Query("SELECT * FROM epg_override") suspend fun allOverrides(): List<EpgOverride>
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun insertOverrides(l: List<EpgOverride>)

    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putPin(p: FootballPin)
    @Query("SELECT * FROM football_pin") suspend fun pins(): List<FootballPin>
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun insertPins(l: List<FootballPin>)
    @Query("DELETE FROM football_pin WHERE matchKey = :k") suspend fun removePin(k: String)

    @Query("DELETE FROM favorite WHERE playlistId = :p") suspend fun clearFavs(p: Long)
    @Query("DELETE FROM history WHERE playlistId = :p") suspend fun clearHistory(p: Long)
    @Query("DELETE FROM history WHERE playlistId = :p AND kind = :k") suspend fun clearHistoryKind(p: Long, k: Int)
    @Query("DELETE FROM favorite WHERE kind = 9") suspend fun unhideAllChannels()
    @Query("SELECT COUNT(*) FROM favorite WHERE kind = 9") suspend fun hiddenChannelCount(): Int
    @Query("DELETE FROM epg_override WHERE playlistId = :p") suspend fun clearOverrides(p: Long)
}

@Dao
interface EpgDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun insertChannels(l: List<EpgChannel>)
    /** a programme that is listed twice (same channel, same start) simply replaces the other one */
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun insertProgrammes(l: List<EpgProgramme>)
    @Query("DELETE FROM epg_channel") suspend fun clearChannels()
    @Query("DELETE FROM epg_programme") suspend fun clearProgrammes()
    @Query("SELECT EXISTS(SELECT 1 FROM epg_programme LIMIT 1)") suspend fun hasProgrammes(): Boolean
    /** a changed channel: its programmes from the file's first one on are replaced, and its history older than 3 days goes */
    @Query("DELETE FROM epg_programme WHERE channelId = :c AND (start >= :from OR start < :purgeBefore)") suspend fun replaceFrom(c: String, from: Long, purgeBefore: Long)
    @Query("DELETE FROM epg_programme WHERE channelId = :c") suspend fun deleteChannel(c: String)
    @Query("SELECT * FROM epg_programme WHERE channelId = :c AND start >= :from") suspend fun rowsFrom(c: String, from: Long): List<EpgProgramme>
    @Query("DELETE FROM epg_programme WHERE channelId = :c AND start IN (:starts)") suspend fun deleteStarts(c: String, starts: List<Long>)
    @Query("SELECT MIN(start) FROM epg_programme") suspend fun minStart(): Long?
    @Query("DELETE FROM epg_programme WHERE start >= :a AND start < :b") suspend fun deleteStartBetween(a: Long, b: Long)
    @Query("DELETE FROM epg_programme WHERE rowid IN (SELECT rowid FROM epg_programme WHERE start < :t LIMIT :n)") suspend fun deleteOlderThan(t: Long, n: Int): Int
    /** how many programmes start in a time window (only the start index is read: quick) */
    @Query("SELECT COUNT(*) FROM epg_programme WHERE start >= :a AND start < :b") suspend fun countStarts(a: Long, b: Long): Int
    @Query("SELECT * FROM epg_channel") suspend fun allChannels(): List<EpgChannel>
    @Query("SELECT id FROM epg_channel") suspend fun allChannelIds(): List<String>
    @Query("SELECT COUNT(*) FROM epg_channel") suspend fun channelCount(): Int
    @Query("SELECT COUNT(*) FROM epg_programme") suspend fun programmeCount(): Int
    @Query("SELECT COUNT(*) FROM epg_programme WHERE channelId IN (SELECT DISTINCT epgId FROM live WHERE playlistId = :p AND epgId != '')") suspend fun programmeCountOf(p: Long): Int
    @Query("SELECT * FROM epg_channel WHERE nkey LIKE :q OR name LIKE :q2 ORDER BY name LIMIT 200") suspend fun searchChannels(q: String, q2: String): List<EpgChannel>
    @Query("SELECT * FROM epg_channel WHERE id = :id") suspend fun channel(id: String): EpgChannel?

    @Query("SELECT * FROM epg_programme WHERE channelId = :ch AND stop > :now ORDER BY start LIMIT :n")
    suspend fun upcoming(ch: String, now: Long, n: Int): List<EpgProgramme>
    @Query("SELECT * FROM epg_programme WHERE channelId = :ch AND stop > :from AND start < :to ORDER BY start")
    suspend fun range(ch: String, from: Long, to: Long): List<EpgProgramme>
    @Query("SELECT * FROM epg_programme WHERE start >= :from AND start <= :to AND stop > :minStop")
    suspend fun startingBetween(from: Long, to: Long, minStop: Long): List<EpgProgramme>
    @Query("SELECT DISTINCT channelId FROM epg_programme") suspend fun channelsWithProgrammes(): List<String>
    /** the normal guide's programmes (everything that is not Zapp Cloud Guide), removed in slices */
    // (read along the channel index – the cloud guide's channels all start with "z|"; the rest sort before or after it)
    @Query("DELETE FROM epg_programme WHERE rowid IN (SELECT rowid FROM epg_programme WHERE channelId < 'z|' LIMIT :n)") suspend fun deleteNonCloudLow(n: Int): Int
    @Query("DELETE FROM epg_programme WHERE rowid IN (SELECT rowid FROM epg_programme WHERE channelId >= 'z}' LIMIT :n)") suspend fun deleteNonCloudHigh(n: Int): Int
}

/** one name key of a channel, film or series with its row number (instant search) */
data class SearchRow(val rid: Long, val s: String)

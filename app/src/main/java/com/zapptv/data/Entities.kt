package com.zapptv.data

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

object Kind { const val LIVE = 0; const val MOVIE = 1; const val SERIES = 2; const val EPISODE = 3; const val CATCHUP = 4; const val HIDDEN_LIVE = 9 }
object PType { const val XTREAM = 0; const val M3U = 1 }

@Entity(tableName = "playlist")
data class Playlist(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val type: Int,
    val serverEnc: String = "",
    val userEnc: String = "",
    val passEnc: String = "",
    val urlEnc: String = "",
    val epgUrlEnc: String = "",
    val lastUpdated: Long = 0,
    val expiry: Long = 0,
    val maxConn: Int = 0,
    val status: String = "",
    val liveCount: Int = 0,
    val movieCount: Int = 0,
    val seriesCount: Int = 0,
    val lastError: String = ""
)

@Entity(tableName = "category", primaryKeys = ["playlistId", "kind", "catId"])
data class Category(
    val playlistId: Long,
    val kind: Int,
    val catId: String,
    val name: String,
    val sortIdx: Int,
    val cnt: Int = 0
)

@Entity(
    tableName = "live",
    primaryKeys = ["playlistId", "streamId"],
    indices = [
        Index(value = ["playlistId", "categoryId", "sortIdx"]),
        Index(value = ["playlistId", "sortIdx"]),
        Index(value = ["playlistId", "num"]),
        Index(value = ["playlistId", "epgId"])
    ]
)
data class LiveChannel(
    val playlistId: Long,
    val streamId: String,
    val num: Int,
    val name: String,
    val search: String,
    val logo: String,
    val categoryId: String,
    val epgChannelId: String,
    val epgId: String,
    val archive: Int,
    val url: String,
    val sortIdx: Int
)

@Entity(
    tableName = "movie",
    primaryKeys = ["playlistId", "streamId"],
    indices = [
        Index(value = ["playlistId", "categoryId", "sortIdx"]),
        Index(value = ["playlistId", "sortIdx"]),
        Index(value = ["playlistId", "added"])
    ]
)
data class Movie(
    val playlistId: Long,
    val streamId: String,
    val name: String,
    val search: String,
    val cover: String,
    val categoryId: String,
    val rating: String,
    val added: Long,
    val ext: String,
    val tmdb: String,
    val year: String,
    val url: String,
    val sortIdx: Int
)

@Entity(
    tableName = "series",
    primaryKeys = ["playlistId", "seriesId"],
    indices = [
        Index(value = ["playlistId", "categoryId", "sortIdx"]),
        Index(value = ["playlistId", "sortIdx"]),
        Index(value = ["playlistId", "added"])
    ]
)
data class Series(
    val playlistId: Long,
    val seriesId: String,
    val name: String,
    val search: String,
    val cover: String,
    val categoryId: String,
    val rating: String,
    val plot: String,
    val year: String,
    val added: Long,
    val sortIdx: Int
)

/** Only used for M3U playlists, where series episodes arrive as flat entries. */
@Entity(tableName = "m3u_episode", primaryKeys = ["playlistId", "seriesId", "season", "episode"])
data class M3uEpisode(
    val playlistId: Long,
    val seriesId: String,
    val season: Int,
    val episode: Int,
    val title: String,
    val url: String
)

@Entity(tableName = "favorite", primaryKeys = ["playlistId", "kind", "itemId"])
data class Favorite(
    val playlistId: Long,
    val kind: Int,
    val itemId: String,
    val name: String,
    val image: String,
    val addedAt: Long
)

@Entity(
    tableName = "history",
    primaryKeys = ["playlistId", "kind", "itemId"],
    indices = [Index(value = ["playlistId", "kind", "updatedAt"])]
)
data class History(
    val playlistId: Long,
    val kind: Int,
    val itemId: String,
    val name: String,
    val image: String,
    val positionMs: Long,
    val durationMs: Long,
    val updatedAt: Long,
    val extra: String
)

@Entity(tableName = "epg_channel", indices = [Index(value = ["nkey"])])
data class EpgChannel(
    @PrimaryKey val id: String,
    val name: String,
    val nkey: String,
    val alt: String,
    val country: String,
    val icon: String,
    val source: Int
)

/**
 * Stored grouped by channel and time (the key): showing a channel's guide and replacing one channel's programmes
 * touch one compact part of the table. The time index serves the football finder.
 */
@Entity(
    tableName = "epg_programme",
    primaryKeys = ["channelId", "start"],
    indices = [Index(value = ["start"], name = "idx_prog_start")]
)
data class EpgProgramme(
    val channelId: String,
    val start: Long,
    val stop: Long,
    val title: String,
    val descr: String
)

@Entity(tableName = "epg_override", primaryKeys = ["playlistId", "streamId"])
data class EpgOverride(
    val playlistId: Long,
    val streamId: String,
    val epgId: String
)

@Entity(tableName = "football_pin")
data class FootballPin(
    @PrimaryKey val matchKey: String,
    val playlistId: Long,
    val streamId: String,
    val name: String
)

/** light projection used during EPG matching */
data class LiveLite(val streamId: String, val name: String, val categoryId: String, val epgChannelId: String, val epgId: String)

/** last programme start per guide channel (quick TV Guide refresh) */
data class ChannelLast(val channelId: String, val last: Long)

data class EpgLink(val streamId: String, val epgId: String)

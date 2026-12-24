package com.zapptv.ui

import com.zapptv.data.Playlist
import java.util.Calendar

/** How long a playlist still runs – the same words and colours everywhere (main menu, Playlists window, Settings). */
object Expiry {
    enum class Level { UNKNOWN, OK, SOON, EXPIRED }
    /** yellow from this many days before the end */
    private const val SOON_DAYS = 3
    const val YELLOW = 0xFFFFD54F.toInt()
    const val RED = 0xFFD32F2F.toInt()

    fun level(p: Playlist, now: Long = System.currentTimeMillis()): Level = when {
        p.status.equals("Expired", ignoreCase = true) -> Level.EXPIRED
        p.expiry <= 0L -> Level.UNKNOWN
        now >= p.expiry -> Level.EXPIRED
        days(p.expiry, now) <= SOON_DAYS -> Level.SOON
        else -> Level.OK
    }

    /** calendar days: 0 = today, 1 = tomorrow (also when that is only a few hours away) */
    fun days(end: Long, now: Long = System.currentTimeMillis()): Int {
        fun noon(ms: Long) = Calendar.getInstance().apply { timeInMillis = ms; set(Calendar.HOUR_OF_DAY, 12); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0) }.timeInMillis
        return Math.round((noon(end) - noon(now)) / 86_400_000.0).toInt()
    }

    /** "Expired", "Expires Today", "Expires Tomorrow", "3 Days Left"; "" when the provider gives no date */
    fun short(p: Playlist): String = when (level(p)) {
        Level.UNKNOWN -> ""
        Level.EXPIRED -> "Expired"
        else -> when (val d = days(p.expiry)) { 0 -> "Expires Today"; 1 -> "Expires Tomorrow"; else -> "$d Days Left" }
    }

    /** one line: "Expires 18 May 2027 • 145 days", "3 Days Left • 27 Dec 2026", "Expired • 18 May 2027" */
    fun line(p: Playlist): String = when (level(p)) {
        Level.UNKNOWN -> "No expiry date"
        Level.OK -> "Expires ${Fmt.date(p.expiry)} • ${days(p.expiry)} days"
        else -> short(p) + (if (p.expiry > 0) " • ${Fmt.date(p.expiry)}" else "")
    }
}

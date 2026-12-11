package com.zapptv.data

/**
 * Saves guide programmes 40 at a time with one statement (instead of one statement per programme).
 * On a TV box most of the time of a guide save is the work around each statement, not the data itself,
 * so this saves the same rows in a fraction of the time. Same table, same columns, same "replace" rule.
 * Must be called inside a Room transaction (it uses that same connection).
 */
object BulkProgrammes {
    private const val ROWS = 40            // 200 values per statement (well under SQLite's limit of 999)

    private fun sql(n: Int) = buildString {
        append("INSERT OR REPLACE INTO epg_programme (channelId, start, stop, title, descr) VALUES ")
        for (i in 0 until n) { if (i > 0) append(','); append("(?,?,?,?,?)") }
    }

    suspend fun insert(l: List<EpgProgramme>) {
        if (l.isEmpty()) return
        var i = 0
        try {
            val db = Repo.db.openHelper.writableDatabase
            // 40 at a time, then 8 at a time; the last few the usual way (its statement is kept ready by Room)
            for (size in intArrayOf(ROWS, 8)) {
                if (l.size - i < size) continue
                db.compileStatement(sql(size)).use { st ->
                    while (i + size <= l.size) {
                        st.clearBindings()
                        for (j in 0 until size) bind(st, j * 5, l[i + j])
                        st.execute()
                        i += size
                    }
                }
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            // never lose a save over this: the rest the usual one-by-one way ("replace" makes a repeat harmless)
        }
        if (i < l.size) Repo.db.epg().insertProgrammes(if (i == 0) l else l.subList(i, l.size))
    }

    private fun bind(st: androidx.sqlite.db.SupportSQLiteStatement, o: Int, p: EpgProgramme) {
        st.bindString(o + 1, p.channelId); st.bindLong(o + 2, p.start); st.bindLong(o + 3, p.stop)
        st.bindString(o + 4, p.title); st.bindString(o + 5, p.descr)
    }
}

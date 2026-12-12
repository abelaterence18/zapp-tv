package com.zapptv.player

import com.zapptv.core.Prefs

/**
 * How long channels take to start on this box: from choosing a channel to its first picture on screen.
 * The last 20 are kept, so the Error Report shows real numbers (not a feeling) and changes can be measured.
 */
object ZapStats {
    private const val KEEP = 20
    @Synchronized fun add(ms: Long) {
        if (ms !in 50..20_000) return                 // no picture for 20 s is a broken channel, not a start time
        val l = list().toMutableList()
        l.add(ms)
        while (l.size > KEEP) l.removeAt(0)
        Prefs.setSig(0, "zapms", l.joinToString(","))
    }

    fun list(): List<Long> = Prefs.sig(0, "zapms").split(',').mapNotNull { it.toLongOrNull() }

    /** "last 0.8 s · typical 1.1 s · fastest 0.6 s (20 channels)" */
    fun line(): String {
        val l = list()
        if (l.isEmpty()) return "Not measured yet – open a few channels"
        val s = l.sorted()
        fun f(ms: Long) = String.format(java.util.Locale.US, "%.1f s", ms / 1000.0)
        return "last ${f(l.last())}  ·  typical ${f(s[s.size / 2])}  ·  fastest ${f(s.first())}  (${l.size} channels)"
    }
}

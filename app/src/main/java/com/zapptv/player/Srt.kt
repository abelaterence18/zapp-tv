package com.zapptv.player

import java.io.File

/** Small SRT / WebVTT reader for downloaded subtitles. */
object Srt {
    data class Cue(val start: Long, val end: Long, val text: String)

    private val TIME = Regex("(\\d{1,2}):(\\d{2}):(\\d{2})[,.](\\d{1,3})\\s*-->\\s*(\\d{1,2}):(\\d{2}):(\\d{2})[,.](\\d{1,3})")
    private val SHORT = Regex("(\\d{2}):(\\d{2})[,.](\\d{1,3})\\s*-->\\s*(\\d{2}):(\\d{2})[,.](\\d{1,3})")
    private val TAGS = Regex("<[^>]+>|\\{\\\\[^}]*\\}")

    private fun ms(h: String, m: String, s: String, f: String) =
        ((h.toLong() * 60 + m.toLong()) * 60 + s.toLong()) * 1000 + f.padEnd(3, '0').take(3).toLong()

    fun parse(f: File): List<Cue> {
        val raw = f.readBytes()
        val text = try { String(raw, Charsets.UTF_8).let { if (it.contains('\uFFFD')) String(raw, charset("windows-1252")) else it } } catch (_: Exception) { String(raw) }
        val out = ArrayList<Cue>()
        val lines = text.replace("\r", "").split('\n')
        var i = 0
        while (i < lines.size) {
            val l = lines[i]
            val m = TIME.find(l)
            val sm = if (m == null) SHORT.find(l) else null
            if (m != null || sm != null) {
                val (st, en) = if (m != null) {
                    val g = m.groupValues
                    ms(g[1], g[2], g[3], g[4]) to ms(g[5], g[6], g[7], g[8])
                } else {
                    val g = sm!!.groupValues
                    ms("0", g[1], g[2], g[3]) to ms("0", g[4], g[5], g[6])
                }
                val sb = StringBuilder()
                i++
                while (i < lines.size && lines[i].isNotBlank()) { if (sb.isNotEmpty()) sb.append('\n'); sb.append(lines[i].replace(TAGS, "")); i++ }
                if (sb.isNotBlank()) out.add(Cue(st, en, sb.toString().trim()))
            } else i++
        }
        return out.sortedBy { it.start }
    }

    /** cue shown at a position (binary search) */
    fun at(cues: List<Cue>, pos: Long): Cue? {
        var lo = 0; var hi = cues.size - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val c = cues[mid]
            when {
                pos < c.start -> hi = mid - 1
                pos >= c.end -> lo = mid + 1
                else -> return c
            }
        }
        return null
    }
}

package com.zapptv.core

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings

/**
 * AI Super Resolution (Amlogic S905X5 / S905X5M "AI-SR" and similar chips).
 * Android has no public switch for it, so the box is checked in several ways:
 *  - chip / model / system properties that mention AI-SR,
 *  - vendor settings keys that hold the AI-SR level (read, and written when the box allows it),
 *  - the box's own AI-SR / picture settings screen (opened directly when Zapp cannot switch it itself).
 * Boxes without AI-SR are reported as "not supported" and the option stays locked.
 */
object AiSr {
    const val UNCHECKED = 0; const val NONE = 1; const val DIRECT = 2; const val SCREEN = 3; const val DETECTED = 4

    val LEVELS = listOf("Off", "Low", "Medium", "High")

    data class Report(
        val status: Int,
        val chip: String,
        val settingTable: String = "", val settingKey: String = "", val settingValue: String = "",
        val screen: ComponentName? = null,
        val details: String
    )

    private val MARK = Regex("ai[_\\-.]?sr|aisr|super[_\\-]?res|nn[_\\-]?sr|sr[_\\-]?mode|ai[_\\-]?pq|aipq", RegexOption.IGNORE_CASE)
    private val CHIP = Regex("s905x5|s7d|s928x|aisr|ai-sr", RegexOption.IGNORE_CASE)

    private fun prop(k: String): String = try {
        val c = Class.forName("android.os.SystemProperties")
        (c.getMethod("get", String::class.java).invoke(null, k) as? String).orEmpty()
    } catch (_: Throwable) { "" }

    /** All readable system properties that mention AI-SR (key to value). */
    private fun aiProps(): List<Pair<String, String>> = try {
        val p = Runtime.getRuntime().exec(arrayOf("getprop"))
        val out = p.inputStream.bufferedReader().readText(); p.waitFor()
        out.lines().mapNotNull { l ->
            val m = Regex("^\\[(.+?)]: \\[(.*)]$").find(l.trim()) ?: return@mapNotNull null
            val (k, v) = m.destructured
            if (MARK.containsMatchIn(k)) k to v else null
        }
    } catch (_: Throwable) { emptyList() }

    /** Vendor settings rows (system / global / secure) whose name mentions AI-SR. */
    private fun aiSettings(ctx: Context): List<Triple<String, String, String>> {
        val out = ArrayList<Triple<String, String, String>>()
        for (table in listOf("system", "global", "secure")) {
            try {
                ctx.contentResolver.query(Uri.parse("content://settings/$table"), arrayOf("name", "value"), null, null, null)?.use { c ->
                    while (c.moveToNext()) {
                        val n = c.getString(0) ?: continue
                        if (MARK.containsMatchIn(n)) out.add(Triple(table, n, c.getString(1).orEmpty()))
                    }
                }
            } catch (_: Throwable) {}
        }
        return out
    }

    /** An exported screen of the box's settings apps that is about AI-SR (best) or picture quality. */
    private fun findScreen(ctx: Context): ComponentName? {
        val pm = ctx.packageManager
        val pkgs = try { pm.getInstalledPackages(0).map { it.packageName } } catch (_: Throwable) { emptyList() }
        val candidates = pkgs.filter { it.contains("droidlogic") || it.contains("tv.settings") || it.contains("tvsettings") || it.contains("amlogic") || it.contains("picture") }
        var best: ComponentName? = null; var bestScore = 0
        for (p in candidates) {
            val acts = try {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(p, PackageManager.GET_ACTIVITIES).activities.orEmpty()
            } catch (_: Throwable) { continue }
            for (a in acts) {
                if (!a.exported) continue
                val n = a.name.lowercase()
                val score = when {
                    n.contains("aisr") || n.contains("ai_sr") || n.contains("superres") -> 3
                    n.contains("aipq") || n.contains("ai_pq") -> 2
                    n.contains("picture") || n.contains("pqsetting") -> 1
                    else -> 0
                }
                if (score > bestScore) { bestScore = score; best = ComponentName(p, a.name) }
            }
        }
        return best
    }

    fun check(ctx: Context): Report {
        val chipInfo = buildList {
            if (Build.VERSION.SDK_INT >= 31) { add("SoC: ${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}") }
            add("Hardware: ${Build.HARDWARE}"); add("Board: ${Build.BOARD}")
            add("Model: ${Build.MANUFACTURER} ${Build.MODEL}")
            prop("ro.board.platform").takeIf { it.isNotEmpty() }?.let { add("Platform: $it") }
            prop("ro.soc.model").takeIf { it.isNotEmpty() }?.let { add("SoC model: $it") }
        }
        val chipText = chipInfo.joinToString("  •  ")
        val props = aiProps()
        val settings = aiSettings(ctx)
        val screen = findScreen(ctx)
        val chipSays = CHIP.containsMatchIn(chipText + " " + Build.MODEL)
        val capable = chipSays || props.isNotEmpty() || settings.isNotEmpty() || (screen != null && screen.className.lowercase().let { it.contains("aisr") || it.contains("ai_sr") })
        // the most likely level / enable row
        val row = settings.sortedByDescending { (_, n, v) ->
            (if (n.contains("level", true) || n.contains("mode", true)) 2 else 0) + (if (v.toIntOrNull() != null) 1 else 0)
        }.firstOrNull()
        val details = buildString {
            appendLine(chipText)
            appendLine()
            appendLine("AI-SR properties: " + if (props.isEmpty()) "none readable" else props.take(8).joinToString { "${it.first}=${it.second}" })
            appendLine("AI-SR settings: " + if (settings.isEmpty()) "none readable" else settings.take(8).joinToString { "${it.first}/${it.second}=${it.third}" })
            appendLine("Settings screen: " + (screen?.flattenToShortString() ?: "not found"))
        }
        val status = when {
            !capable -> NONE
            row != null && row.first == "system" && canWrite(ctx, row.first, row.second) -> DIRECT
            screen != null -> SCREEN
            else -> DETECTED
        }
        val r = Report(status, chipText, row?.first.orEmpty(), row?.second.orEmpty(), row?.third.orEmpty(), screen, details)
        Prefs.aiSrStatus = status
        Prefs.aiSrTable = r.settingTable; Prefs.aiSrKey = r.settingKey
        Prefs.aiSrScreen = screen?.flattenToString().orEmpty()
        readState(ctx)?.let { Prefs.aiSrOn = it }
        return r
    }

    /** Android only lets normal apps change vendor rows of the "system" table, and only with "Modify system settings". */
    private fun canWrite(ctx: Context, table: String, key: String): Boolean = table == "system" && key.isNotEmpty()

    fun hasWritePermission(ctx: Context) = Build.VERSION.SDK_INT < 23 || Settings.System.canWrite(ctx)

    fun writePermissionIntent(ctx: Context) =
        Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:${ctx.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** Current state when the box lets us read it; null = unknown. */
    fun readState(ctx: Context): Boolean? {
        val key = Prefs.aiSrKey; val table = Prefs.aiSrTable
        if (key.isNotEmpty()) {
            val v = try {
                when (table) {
                    "system" -> Settings.System.getString(ctx.contentResolver, key)
                    "global" -> Settings.Global.getString(ctx.contentResolver, key)
                    else -> Settings.Secure.getString(ctx.contentResolver, key)
                }
            } catch (_: Throwable) { null }
            if (v != null) return isOnValue(v)
        }
        aiProps().firstOrNull { it.first.contains("enable", true) || it.first.contains("level", true) || it.first.contains("mode", true) }
            ?.let { return isOnValue(it.second) }
        return null
    }

    private fun isOnValue(v: String) = v.trim().lowercase().let { it != "0" && it != "false" && it != "off" && it != "disable" && it.isNotEmpty() }

    /** level 0..3 (Off, Low, Medium, High). Returns true when the box accepted it. */
    fun setLevel(ctx: Context, level: Int): Boolean {
        val key = Prefs.aiSrKey
        if (key.isEmpty() || Prefs.aiSrTable != "system" || !hasWritePermission(ctx)) return false
        return try {
            val cur = Settings.System.getString(ctx.contentResolver, key).orEmpty()
            val value = if (cur.lowercase() in listOf("true", "false")) (level > 0).toString() else level.toString()
            Settings.System.putString(ctx.contentResolver, key, value)
            Prefs.aiSrOn = level > 0; Prefs.aiSrLevel = level
            true
        } catch (_: Throwable) { false }
    }

    /** Opens the box's own AI-SR / picture screen. */
    fun openScreen(ctx: Context): Boolean {
        val c = ComponentName.unflattenFromString(Prefs.aiSrScreen)
        val tries = buildList {
            if (c != null) add(Intent().setComponent(c))
            add(Intent("android.settings.PICTURE_SETTINGS"))
            add(Intent(Settings.ACTION_DISPLAY_SETTINGS))
        }
        for (i in tries) {
            try { ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); return true } catch (_: Throwable) {}
        }
        return false
    }

    /** True when the sign should show: AI-SR on and the picture is smaller than the screen (that is when it upscales). */
    fun enhancing(ctx: Context, videoHeight: Int): Boolean {
        if (!Prefs.aiSrBadge || videoHeight <= 0) return false
        if (Prefs.aiSrStatus == NONE || Prefs.aiSrStatus == UNCHECKED) return false
        if (!Prefs.aiSrOn) return false
        val screenH = try {
            val d = (ctx.getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager).defaultDisplay
            if (Build.VERSION.SDK_INT >= 23) d.mode.physicalHeight else ctx.resources.displayMetrics.heightPixels
        } catch (_: Throwable) { ctx.resources.displayMetrics.heightPixels }
        return videoHeight < screenH * 0.9
    }
}

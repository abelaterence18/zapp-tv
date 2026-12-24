package com.zapptv.core

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject

/** Plain (non-secret) settings. Secrets go through CryptoBox. */
object Prefs {
    private lateinit var sp: SharedPreferences
    fun init(ctx: Context, inUpdater: Boolean = false) {
        // updater-owned values that may still sit in the main file from older versions are copied over once
        val split = SplitPrefs(ctx, inUpdater)
        if (!inUpdater) migrateSyncKeys(ctx)
        sp = split
        if (!inUpdater) migrateLast()
    }
    /** updater process: pick up settings changed in the app since the last run */
    fun reload() { (sp as? SplitPrefs)?.reloadMain() }

    private fun migrateSyncKeys(ctx: Context) {
        val main = ctx.getSharedPreferences(SplitPrefs.MAIN, Context.MODE_PRIVATE)
        @Suppress("DEPRECATION") val side = ctx.getSharedPreferences(SplitPrefs.SIDE, Context.MODE_MULTI_PROCESS)
        val move = main.all.filterKeys { SplitPrefs.isSyncKey(it) }
        if (move.isEmpty()) return
        val se = side.edit(); val me = main.edit()
        for ((k, v) in move) {
            if (!side.contains(k)) when (v) { is String -> se.putString(k, v); is Long -> se.putLong(k, v); is Int -> se.putInt(k, v); is Boolean -> se.putBoolean(k, v); is Float -> se.putFloat(k, v) }
            me.remove(k)
        }
        se.commit(); me.apply()
    }

    private fun s(k: String, d: String) = sp.getString(k, d) ?: d
    private fun i(k: String, d: Int) = sp.getInt(k, d)
    private fun b(k: String, d: Boolean) = sp.getBoolean(k, d)
    private fun l(k: String, d: Long) = sp.getLong(k, d)

    var activePlaylist: Long get() = l("activePlaylist", 0); set(v) = sp.edit().putLong("activePlaylist", v).apply()
    var theme: Int get() = i("theme", 0); set(v) = sp.edit().putInt("theme", v).apply()

    // auto update: mode 0 = every N hours, 1 = daily at time
    var updateMode: Int get() = i("updateMode", 1); set(v) = sp.edit().putInt("updateMode", v).apply()
    var updateHours: Int get() = i("updateHours", 24); set(v) = sp.edit().putInt("updateHours", v).apply()
    var updateAtMinutes: Int get() = i("updateAt", 12 * 60); set(v) = sp.edit().putInt("updateAt", v).apply()
    /** second daily update time (used when updates run twice a day) */
    var updateAt2Minutes: Int get() = i("updateAt2", 0); set(v) = sp.edit().putInt("updateAt2", v).apply()
    var updateEpgToo: Boolean get() = b("updateEpgToo", true); set(v) = sp.edit().putBoolean("updateEpgToo", v).apply()

    // live
    var liveFormat: String get() = s("liveFormat", "ts"); set(v) = sp.edit().putString("liveFormat", v).apply()
    var clickFullscreen: Boolean get() = b("clickFullscreen", false); set(v) = sp.edit().putBoolean("clickFullscreen", v).apply()
    var zapDelayMs: Int get() = i("zapDelay", 150); set(v) = sp.edit().putInt("zapDelay", v).apply()
    var autoReconnect: Boolean get() = b("autoReconnect", true); set(v) = sp.edit().putBoolean("autoReconnect", v).apply()
    var stallTimeoutSec: Int get() = i("stallTimeout", 8); set(v) = sp.edit().putInt("stallTimeout", v).apply()
    var resumeLastChannel: Boolean get() = b("resumeLast2", true); set(v) = sp.edit().putBoolean("resumeLast2", v).apply()
    /** the last channel and its folder, remembered for every playlist (these two: of the playlist you are watching) */
    val lastChannel: String get() = lastChannelOf(activePlaylist)
    val lastCat: String get() = s("lastCat_$activePlaylist", "")
    fun lastChannelOf(pid: Long): String = s("lastCh_$pid", "")
    fun setLast(pid: Long, streamId: String, cat: String) = sp.edit().putString("lastCh_$pid", streamId).putString("lastCat_$pid", cat).apply()
    fun forgetLast(pid: Long) = sp.edit().remove("lastCh_$pid").remove("lastCat_$pid").apply()
    /** older versions had one last channel for all playlists: it goes to the playlist in use */
    private fun migrateLast() {
        val ch = s("lastChannel", ""); val pid = activePlaylist
        if (ch.isEmpty() || pid == 0L) return
        if (lastChannelOf(pid).isEmpty()) setLast(pid, ch, s("lastCat", ""))
        sp.edit().remove("lastChannel").remove("lastCat").apply()
    }

    // player
    var bufferProfile: Int get() = i("bufferProfile", 1); set(v) = sp.edit().putInt("bufferProfile", v).apply()
    var softwareDecoder: Boolean get() = b("swDecoder", false); set(v) = sp.edit().putBoolean("swDecoder", v).apply()
    var tunneling: Boolean get() = b("tunneling", false); set(v) = sp.edit().putBoolean("tunneling", v).apply()
    /** switch the TV output to the stream's frame rate (25/50 fps channels without judder) */
    /** the TV keeps one picture mode: HDR in normal colours, no frame rate switching (no black second between channels) */
    var steadyScreen: Boolean get() = b("steadyScreen", false); set(v) = sp.edit().putBoolean("steadyScreen", v).apply()
    var matchFrameRate: Boolean get() = b("matchFps", false); set(v) = sp.edit().putBoolean("matchFps", v).apply()
    var limit1080: Boolean get() = b("limit1080", true); set(v) = sp.edit().putBoolean("limit1080", v).apply()
    var aspectMode: Int get() = i("aspect", 0); set(v) = sp.edit().putInt("aspect", v).apply()
    var userAgent: String get() = s("ua", "ZappTV/1.0 (Linux; Android) ExoPlayer"); set(v) = sp.edit().putString("ua", v).apply()
    var audioLang: String get() = s("audioLang", ""); set(v) = sp.edit().putString("audioLang", v).apply()

    // epg
    var epgLastSources: String get() = s("epgLastSources", ""); set(v) = sp.edit().putString("epgLastSources", v).apply()
    var epgSourceList: String get() = s("epgSourceList", ""); set(v) = sp.edit().putString("epgSourceList", v).apply()
    var epgSources: String get() = s("epgSources", "[]"); set(v) = sp.edit().putString("epgSources", v).apply()
    var epgCountries: String get() = s("epgCountries", "GB,IT"); set(v) = sp.edit().putString("epgCountries", v).apply()
    var epgUseProvider: Boolean get() = b("epgProvider", true); set(v) = sp.edit().putBoolean("epgProvider", v).apply()
    var epgOffsetMin: Int get() = i("epgOffset", 0); set(v) = sp.edit().putInt("epgOffset", v).apply()
    var epgLastFull: Long get() = l("epgFullAt", 0); set(v) = sp.edit().putLong("epgFullAt", v).apply()
    var epgNeededHash: String get() = s("epgNeedHash", ""); set(v) = sp.edit().putString("epgNeedHash", v).apply()
    var epgLastUpdated: Long get() = l("epgLast", 0); set(v) = sp.edit().putLong("epgLast", v).apply()
    var epgDays: Int get() = i("epgDays", 3); set(v) = sp.edit().putInt("epgDays", v).apply()
    /** Zapp Cloud Guide key ("ZAPP-XXXXX-…"); empty = off. Travels with "Export Everything". */
    var cloudKey: String get() = s("cloudKey", ""); set(v) = sp.edit().putString("cloudKey", v).apply()
    /** Where the TV Guide comes from: 0 = my provider (the server's own guide, default), 1 = my own links / countries,
     *  2 = Zapp Cloud Guide. Older versions had no choice: worked out once from what was set up. */
    const val GUIDE_PROVIDER = 0; const val GUIDE_OWN = 1; const val GUIDE_CLOUD = 2
    var epgMode: Int
        get() {
            val v = i("epgMode", -1)
            if (v >= 0) return v
            return when {
                com.zapptv.epg.CloudGuide.validKey(cloudKey) -> GUIDE_CLOUD
                com.zapptv.epg.EpgSources.list().any { it.enabled && it.type != com.zapptv.epg.EpgSources.PROVIDER } -> GUIDE_OWN
                else -> GUIDE_PROVIDER
            }
        }
        set(v) = sp.edit().putInt("epgMode", v).apply()

    // subtitles
    var subsAuto: Boolean get() = b("subsAuto", true); set(v) = sp.edit().putBoolean("subsAuto", v).apply()
    var subsLang: String get() = s("subsLang", "en"); set(v) = sp.edit().putString("subsLang", v).apply()
    var subsStyle: Int get() = i("subsStyle", 0); set(v) = sp.edit().putInt("subsStyle", v).apply()
    var subsPosition: Int get() = i("subsPos", 1); set(v) = sp.edit().putInt("subsPos", v).apply()
    var subsSize: Int get() = i("subsSize", 1); set(v) = sp.edit().putInt("subsSize", v).apply()
    var osApiKey: String get() = s("osKey", ""); set(v) = sp.edit().putString("osKey", v).apply()
    var osUser: String get() = s("osUser", ""); set(v) = sp.edit().putString("osUser", v).apply()
    var osPassEnc: String get() = s("osPass", ""); set(v) = sp.edit().putString("osPass", v).apply()

    // football
    var footballCountries: String get() = s("fbCountries", "GB,IT,MT"); set(v) = sp.edit().putString("fbCountries", v).apply()
    var footballLeagues: String get() = s("fbLeagues", ""); set(v) = sp.edit().putString("fbLeagues", v).apply()
    var tsdbKey: String get() = s("tsdbKey", ""); set(v) = sp.edit().putString("tsdbKey", v).apply()
    var useLiveOnSat: Boolean get() = b("useLos", true); set(v) = sp.edit().putBoolean("useLos", v).apply()
    var useLstv: Boolean get() = b("useLstv", true); set(v) = sp.edit().putBoolean("useLstv", v).apply()
    var rightsJson: String get() = s("rightsJson", ""); set(v) = sp.edit().putString("rightsJson", v).apply()
    var rightsChecked: Long get() = l("rightsChecked", 0); set(v) = sp.edit().putLong("rightsChecked", v).apply()

    // parental
    var parentalPinEnc: String get() = s("pin", ""); set(v) = sp.edit().putString("pin", v).apply()
    var lockAdult: Boolean get() = b("lockAdult", true); set(v) = sp.edit().putBoolean("lockAdult", v).apply()
    var hiddenCats: String get() = s("hiddenCats", ""); set(v) = sp.edit().putString("hiddenCats", v).apply()

    // misc
    var homePreview: Boolean get() = b("homePreview", true); set(v) = sp.edit().putBoolean("homePreview", v).apply()
    var showFootball: Boolean get() = b("showFootball", false); set(v) = sp.edit().putBoolean("showFootball", v).apply()
    var animations: Boolean get() = b("anim", true); set(v) = sp.edit().putBoolean("anim", v).apply()
    /** Low-end device mode: on by default for boxes with about 1.5 GB of memory or less */
    var liteMode: Boolean
        get() = if (sp.contains("lite")) b("lite", false) else lowRamBox
        set(v) = sp.edit().putBoolean("lite", v).apply()
    @Volatile var lowRamBox = false
    /** close / reopen the decoder when the picture changes screen (fixes freezes on some boxes, e.g. Tanix) */
    var safeVideoSwitch: Boolean
        // on by default on slower boxes and whenever Low-End Device Mode is on (your own choice always wins)
        get() = if (sp.contains("safeVideo")) b("safeVideo", false) else riskyVideoBox || liteMode
        set(v) = sp.edit().putBoolean("safeVideo", v).apply()
    val riskyVideoBox: Boolean get() {
        val id = (android.os.Build.MANUFACTURER + " " + android.os.Build.BRAND + " " + android.os.Build.MODEL + " " + android.os.Build.HARDWARE + " " + android.os.Build.BOARD).lowercase()
        return lowRamBox || listOf("tanix", "tx3", "tx6", "tx9", "sun50i", "allwinner", "h616", "h313", "h6").any { id.contains(it) }
    }
    var clock24: Boolean get() = b("clock24", true); set(v) = sp.edit().putBoolean("clock24", v).apply()
    var lastVersion: Int get() = i("lastVersion", 0); set(v) = sp.edit().putInt("lastVersion", v).apply()
    var lastUpdateCheck: Long get() = l("lastUpdCheck", 0); set(v) = sp.edit().putLong("lastUpdCheck", v).apply()

    /** fingerprints of the last indexed lists (skip re-indexing identical lists) */
    fun sig(pid: Long, kind: String): String = s("sig_${pid}_$kind", "")
    fun setSig(pid: Long, kind: String, v: String) = sp.edit().putString("sig_${pid}_$kind", v).apply()

    fun serverTz(pid: Long): String = s("tz_$pid", "")
    fun setServerTz(pid: Long, v: String) = sp.edit().putString("tz_$pid", v).apply()

    fun pin(): String = CryptoBox.decrypt(parentalPinEnc).ifEmpty { "0000" }

    /** Everything except secrets, for backups. */
    fun exportJson(): JSONObject {
        val o = JSONObject()
        for ((k, v) in sp.all) {
            if (k == "osPass" || k == "pin" || k == "activePlaylist" || k == "lastUpdCheck") continue
            when (v) {
                is String -> o.put(k, "s:$v")
                is Int -> o.put(k, "i:$v")
                is Long -> o.put(k, "l:$v")
                is Boolean -> o.put(k, "b:$v")
            }
        }
        o.put("__osPass", CryptoBox.decrypt(osPassEnc))
        o.put("__pin", CryptoBox.decrypt(parentalPinEnc))
        return o
    }

    fun importJson(o: JSONObject) {
        val e = sp.edit()
        val it = o.keys()
        while (it.hasNext()) {
            val k = it.next()
            if (k.startsWith("__")) continue
            val raw = o.optString(k)
            if (raw.length < 2 || raw[1] != ':') continue
            val v = raw.substring(2)
            when (raw[0]) {
                's' -> e.putString(k, v)
                'i' -> v.toIntOrNull()?.let { x -> e.putInt(k, x) }
                'l' -> v.toLongOrNull()?.let { x -> e.putLong(k, x) }
                'b' -> e.putBoolean(k, v == "true")
            }
        }
        e.apply()
        o.optString("__osPass").takeIf { it.isNotEmpty() }?.let { osPassEnc = CryptoBox.encrypt(it) }
        o.optString("__pin").takeIf { it.isNotEmpty() }?.let { parentalPinEnc = CryptoBox.encrypt(it) }
    }
    /** last seen picture quality per channel, e.g. "1080p · 50 FPS · STEREO" */
    fun quality(id: String): String = sp.getString("q_$id", "") ?: ""
    fun setQuality(id: String, q: String) { if (q.isNotEmpty() && quality(id) != q) sp.edit().putString("q_$id", q).apply() }
    // AI-SR (AI super resolution) – see AiSr
    var aiSrStatus: Int get() = i("aiSrStatus", 0); set(v) = sp.edit().putInt("aiSrStatus", v).apply()
    var aiSrTable: String get() = s("aiSrTable", ""); set(v) = sp.edit().putString("aiSrTable", v).apply()
    var aiSrKey: String get() = s("aiSrKey", ""); set(v) = sp.edit().putString("aiSrKey", v).apply()
    var aiSrScreen: String get() = s("aiSrScreen", ""); set(v) = sp.edit().putString("aiSrScreen", v).apply()
    var aiSrOn: Boolean get() = b("aiSrOn", false); set(v) = sp.edit().putBoolean("aiSrOn", v).apply()
    var aiSrLevel: Int get() = i("aiSrLevel", 0); set(v) = sp.edit().putInt("aiSrLevel", v).apply()
    var aiSrBadge: Boolean get() = b("aiSrBadge", true); set(v) = sp.edit().putBoolean("aiSrBadge", v).apply()
    /** an update was running when the app was closed: it is continued on the next start */
    var resumePlaylist: Boolean get() = b("resumePlaylist", false); set(v) = sp.edit().putBoolean("resumePlaylist", v).commit().let { }
    var resumeEpg: Boolean get() = b("resumeEpg", false); set(v) = sp.edit().putBoolean("resumeEpg", v).commit().let { }
    /** recent search words, newest first (newline separated) */
    var searchHistory: String get() = s("searchHistory", ""); set(v) = sp.edit().putString("searchHistory", v).apply()
}

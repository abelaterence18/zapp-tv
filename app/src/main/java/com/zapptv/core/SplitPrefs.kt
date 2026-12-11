package com.zapptv.core

import android.content.Context
import android.content.SharedPreferences

/**
 * Settings shared safely between the app and its background update process.
 * Keys owned by the updater (signatures, time zone, TV Guide stamps, resume flags) live in their own small
 * file that both processes read fresh; everything else lives in the main file, which only the app writes.
 * So an update running in the background can never overwrite a setting you change meanwhile.
 */
class SplitPrefs(private val ctx: Context, private val inUpdater: Boolean) : SharedPreferences {
    companion object {
        const val MAIN = "zapp_settings"; const val SIDE = "zapp_sync"
        private val PREFIXES = listOf("sig_", "tz_", "resume", "epgLast", "epgFull", "epgNeed")
        fun isSyncKey(k: String) = PREFIXES.any { k.startsWith(it) }
    }
    @Suppress("DEPRECATION")
    private val mode = Context.MODE_MULTI_PROCESS
    @Volatile private var mainSp: SharedPreferences = ctx.getSharedPreferences(MAIN, if (inUpdater) mode else Context.MODE_PRIVATE)
    /** re-read so the side file (and, in the updater, the main file) reflects the other process's writes */
    private fun side(): SharedPreferences = ctx.getSharedPreferences(SIDE, mode)
    fun reloadMain() { if (inUpdater) mainSp = ctx.getSharedPreferences(MAIN, mode) }

    private fun src(k: String?) = if (k != null && isSyncKey(k)) side() else mainSp

    override fun getAll(): MutableMap<String, *> = HashMap<String, Any?>(mainSp.all).apply { putAll(side().all) }
    override fun getString(k: String?, d: String?) = src(k).getString(k, d)
    override fun getStringSet(k: String?, d: MutableSet<String>?) = src(k).getStringSet(k, d)
    override fun getInt(k: String?, d: Int) = src(k).getInt(k, d)
    override fun getLong(k: String?, d: Long) = src(k).getLong(k, d)
    override fun getFloat(k: String?, d: Float) = src(k).getFloat(k, d)
    override fun getBoolean(k: String?, d: Boolean) = src(k).getBoolean(k, d)
    override fun contains(k: String?) = src(k).contains(k)
    override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = mainSp.registerOnSharedPreferenceChangeListener(l)
    override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = mainSp.unregisterOnSharedPreferenceChangeListener(l)

    override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
        private val m = if (inUpdater) null else mainSp.edit()
        private val s = side().edit()
        private fun pick(k: String?): SharedPreferences.Editor? = if (k != null && isSyncKey(k)) s else m
        override fun putString(k: String?, v: String?) = apply { pick(k)?.putString(k, v) }
        override fun putStringSet(k: String?, v: MutableSet<String>?) = apply { pick(k)?.putStringSet(k, v) }
        override fun putInt(k: String?, v: Int) = apply { pick(k)?.putInt(k, v) }
        override fun putLong(k: String?, v: Long) = apply { pick(k)?.putLong(k, v) }
        override fun putFloat(k: String?, v: Float) = apply { pick(k)?.putFloat(k, v) }
        override fun putBoolean(k: String?, v: Boolean) = apply { pick(k)?.putBoolean(k, v) }
        override fun remove(k: String?) = apply { pick(k)?.remove(k) }
        override fun clear() = apply { m?.clear() }
        override fun commit(): Boolean { val a = m?.commit() ?: true; val b = s.commit(); return a && b }
        override fun apply() { m?.apply(); s.commit() }   // the side file is written at once so the other process sees it
    }
}

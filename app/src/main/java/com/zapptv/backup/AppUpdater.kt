package com.zapptv.backup

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.zapptv.BuildConfig
import com.zapptv.core.Net
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/** Checks your GitHub releases for a newer build and installs it (family boxes stay up to date). */
object AppUpdater {
    data class Release(val versionCode: Int, val name: String, val apkUrl: String, val notes: String)

    suspend fun latest(): Release? = withContext(Dispatchers.IO) {
        try {
            val o = JSONObject(Net.getString("https://api.github.com/repos/${BuildConfig.REPO_SLUG}/releases/latest"))
            val tag = o.optString("tag_name")
            val code = Regex("""(\d+)$""").find(tag)?.groupValues?.get(1)?.toIntOrNull() ?: return@withContext null
            val assets = o.optJSONArray("assets") ?: return@withContext null
            var url = ""
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                if (a.optString("name").endsWith(".apk")) { url = a.optString("browser_download_url"); break }
            }
            if (url.isEmpty()) null else Release(code, o.optString("name", tag), url, o.optString("body"))
        } catch (e: Exception) { null }
    }

    suspend fun newer(): Release? = latest()?.takeIf { it.versionCode > BuildConfig.VERSION_CODE }

    fun canInstall(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < 26 || ctx.packageManager.canRequestPackageInstalls()

    fun openInstallPermission(ctx: Context) {
        if (Build.VERSION.SDK_INT >= 26) {
            try {
                ctx.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (_: Exception) {
                ctx.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }
    }

    suspend fun downloadAndInstall(ctx: Context, r: Release, progress: (Int) -> Unit) {
        val f = File(ctx.cacheDir, "update.apk")
        withContext(Dispatchers.IO) {
            Net.download(r.apkUrl, f) { done, total -> if (total > 0) progress(((done * 100) / total).toInt()) }
        }
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", f)
        val i = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(i)
    }
}

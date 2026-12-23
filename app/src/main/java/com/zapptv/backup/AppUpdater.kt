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

    /**
     * Newest release. GitHub's API answers only 60 questions an hour per home connection (boxes restarted often,
     * or several boxes at home, run out), so when it refuses, the public release page is asked instead – it has no limit.
     */
    suspend fun latest(): Release? = withContext(Dispatchers.IO) { fromApi() ?: fromPage() }

    private fun fromPage(): Release? = try {
        val noRedirect = Net.client.newBuilder().followRedirects(false).followSslRedirects(false).build()
        val req = okhttp3.Request.Builder().url("https://github.com/${BuildConfig.REPO_SLUG}/releases/latest").header("User-Agent", "ZappTV").head().build()
        noRedirect.newCall(req).execute().use { r ->
            // ".../releases/tag/v1.0.89"
            val loc = r.header("Location").orEmpty()
            val tag = loc.substringAfter("/releases/tag/", "").substringBefore('?')
            val code = Regex("""(\d+)$""").find(tag)?.groupValues?.get(1)?.toIntOrNull()
            if (tag.isEmpty() || code == null) null
            else Release(code, "Zapp ${tag.removePrefix("v").substringBefore("-b")}", "https://github.com/${BuildConfig.REPO_SLUG}/releases/download/$tag/ZappTV.apk", "")
        }
    } catch (_: Exception) { null }

    private fun fromApi(): Release? {
        return try {
            val o = JSONObject(Net.getString("https://api.github.com/repos/${BuildConfig.REPO_SLUG}/releases/latest?nocache=${System.currentTimeMillis()}"))
            val tag = o.optString("tag_name")
            val code = Regex("""(\d+)$""").find(tag)?.groupValues?.get(1)?.toIntOrNull() ?: return null
            val assets = o.optJSONArray("assets") ?: return null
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

    /** an install handed to Android: problem = null while Android is busy with it, otherwise why it ended without installing */
    data class Install(val versionCode: Int, val session: Int, val at: Long, val problem: String? = null)
    val install = kotlinx.coroutines.flow.MutableStateFlow<Install?>(null)

    /** Android still works on this version (a slow box needs a minute or two, and shows nothing itself meanwhile) */
    fun installing(r: Release): Boolean =
        install.value?.let { it.versionCode == r.versionCode && it.problem == null && System.currentTimeMillis() - it.at < 5 * 60_000L } ?: false

    /** the file of an earlier try, when it is complete and the right version */
    private fun ready(ctx: Context, f: File, r: Release): Boolean = try {
        @Suppress("DEPRECATION")
        f.exists() && ctx.packageManager.getPackageArchiveInfo(f.path, 0)?.let { it.packageName == ctx.packageName && it.versionCode == r.versionCode } == true
    } catch (_: Exception) { false }

    suspend fun downloadAndInstall(ctx: Context, r: Release, progress: (Int) -> Unit) {
        val f = File(ctx.cacheDir, "update.apk")
        withContext(Dispatchers.IO) {
            if (!ready(ctx, f, r)) {
                f.delete()
                Net.download(r.apkUrl, f) { done, total -> if (total > 0) progress(((done * 100) / total).toInt()) }
            }
        }
        install.value = Install(r.versionCode, -1, System.currentTimeMillis())
        // the system installer session opens the Install screen reliably on the first press
        try { withContext(Dispatchers.IO) { sessionInstall(ctx, f, r) } }
        catch (e: Exception) { viewInstall(ctx, f) }
    }

    private fun sessionInstall(ctx: Context, f: File, r: Release) {
        val pi = ctx.packageManager.packageInstaller
        // earlier tries that never finished still hold their copy of the app: a small box needs that space
        try { for (s in pi.mySessions) try { pi.abandonSession(s.sessionId) } catch (_: Exception) {} } catch (_: Exception) {}
        val params = android.content.pm.PackageInstaller.SessionParams(android.content.pm.PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(ctx.packageName)
        // Android 12 and newer: Zapp updates itself without the system Install screen once it installed itself one time
        // (the box asks as before when that is not allowed – the first update after installing from Downloader, older Android)
        if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(android.content.pm.PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        val id = pi.createSession(params)
        install.value = Install(r.versionCode, id, System.currentTimeMillis())
        pi.openSession(id).use { session ->
            session.openWrite("zapp.apk", 0, f.length()).use { out ->
                f.inputStream().use { it.copyTo(out, 128 * 1024) }
                session.fsync(out)
            }
            val flags = android.app.PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= 31) android.app.PendingIntent.FLAG_MUTABLE else 0)
            val cb = android.app.PendingIntent.getBroadcast(ctx, id, Intent(ctx, InstallReceiver::class.java), flags)
            session.commit(cb.intentSender)
        }
    }

    private fun viewInstall(ctx: Context, f: File) {
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", f)
        val i = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(i)
    }
}

/** Receives the installer result: shows the system "Install" screen when it asks for confirmation. */
class InstallReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(ctx: Context, i: Intent) {
        when (i.getIntExtra(android.content.pm.PackageInstaller.EXTRA_STATUS, -999)) {
            android.content.pm.PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                try { ctx.startActivity(confirm) } catch (_: Exception) {}
            }
            // delivered to the new version right after it is installed: open Zapp again
            android.content.pm.PackageInstaller.STATUS_SUCCESS -> UpdatedReceiver.reopen(ctx)
            else -> {
                val msg = i.getStringExtra(android.content.pm.PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
                val now = AppUpdater.install.value
                // the end of an earlier try that was cleared away is not news
                if (now != null && now.session != i.getIntExtra(android.content.pm.PackageInstaller.EXTRA_SESSION_ID, -1)) return
                val why = when (i.getIntExtra(android.content.pm.PackageInstaller.EXTRA_STATUS, -999)) {
                    android.content.pm.PackageInstaller.STATUS_FAILURE_ABORTED -> "The update was cancelled"
                    android.content.pm.PackageInstaller.STATUS_FAILURE_STORAGE -> "Not enough free space on this box"
                    android.content.pm.PackageInstaller.STATUS_FAILURE_BLOCKED -> "This box blocked the update"
                    else -> "Update not installed${if (msg.isNotEmpty()) ": $msg" else ""}"
                }
                AppUpdater.install.value = now?.copy(problem = why)
                android.widget.Toast.makeText(ctx, why, android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }
}

/** Android closes an app while it replaces it: open Zapp again as soon as the new version is installed. */
class UpdatedReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(ctx: Context, i: Intent) {
        if (i.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        reopen(ctx)
    }

    companion object {
        @Volatile private var reopenedAt = 0L
        /** both "installed" signals arrive: Zapp is opened once */
        fun reopen(ctx: Context) {
            val now = System.currentTimeMillis()
            if (now - reopenedAt < 10_000) return
            reopenedAt = now
            try {
                ctx.startActivity(Intent(ctx, com.zapptv.ui.SplashActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            } catch (_: Exception) {}
        }
    }
}

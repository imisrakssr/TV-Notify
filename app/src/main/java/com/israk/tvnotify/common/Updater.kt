package com.israk.tvnotify.common

import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import com.israk.tvnotify.App
import com.israk.tvnotify.BuildConfig
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * In-app updates from the GitHub releases (same flow as DhakaFlix TV / FTP TV):
 * check the releases feed → show the notes → download the APK → Android's install screen.
 * One APK serves phone and TV, so there is no ABI choice to make.
 */
object Updater {
    private const val REPO = "imisrakssr/TV-Notify"
    private const val FEED = "https://github.com/$REPO/releases.atom"

    data class Release(val version: String, val notes: String, val url: String)

    @Volatile var available: Release? = null
        private set
    @Volatile private var lastCheck = 0L

    private fun open(url: String, method: String = "GET"): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 15000
            readTimeout = 30000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "TVNotify/${BuildConfig.VERSION_NAME}")
        }

    /** Quiet check at most every few hours (from the home screens). */
    fun checkIfStale(onFound: (Release) -> Unit) {
        if (System.currentTimeMillis() - lastCheck < 6 * 3600_000L) return
        check { r -> r.getOrNull()?.let(onFound) }
    }

    /** Looks for a newer release. Callback on the main thread: the release, null when up to date, or the error. */
    fun check(cb: (Result<Release?>) -> Unit) {
        lastCheck = System.currentTimeMillis()
        thread(name = "update-check", isDaemon = true) {
            val r = runCatching {
                val c = open(FEED)
                val feed = try {
                    if (c.responseCode !in 200..299) throw IOException("GitHub answered ${c.responseCode}")
                    c.inputStream.bufferedReader().use { it.readText() }
                } finally { c.disconnect() }
                val entries = Regex("<entry>([\\s\\S]*?)</entry>").findAll(feed).map { it.groupValues[1] }.toList()
                val newer = entries.mapNotNull { e ->
                    val tag = Regex("/releases/tag/(v[0-9.]+)").find(e)?.groupValues?.get(1) ?: return@mapNotNull null
                    if (compareVersions(tag.removePrefix("v"), BuildConfig.VERSION_NAME) <= 0) return@mapNotNull null
                    val notes = Regex("<content[^>]*>([\\s\\S]*?)</content>").find(e)?.groupValues?.get(1).orEmpty()
                    tag to cleanNotes(unescapeHtml(notes))
                }
                if (newer.isEmpty()) null
                else {
                    val tag = newer.first().first
                    Release(tag.removePrefix("v"), newer.joinToString("\n") { it.second }.trim(),
                        "https://github.com/$REPO/releases/download/$tag/TVNotify-$tag.apk")
                }
            }.recoverCatching {
                throw IOException(
                    if (it is java.net.UnknownHostException || it is java.net.SocketTimeoutException || it is java.net.ConnectException)
                        "Couldn't reach GitHub. Check the internet and try again." else (it.message ?: it.toString())
                )
            }
            r.onSuccess { available = it }
            App.ui { cb(r) }
        }
    }

    /** Downloads the APK; progress 0..100 and result on the main thread. */
    fun download(rel: Release, progress: (Int) -> Unit, done: (Result<File>) -> Unit) {
        thread(name = "update-download", isDaemon = true) {
            val r = runCatching {
                val file = File(App.instance.cacheDir, "update.apk")
                val c = open(rel.url)
                try {
                    if (c.responseCode !in 200..299) throw IOException("Download failed (HTTP ${c.responseCode})")
                    val total = c.contentLengthLong
                    c.inputStream.use { input ->
                        file.outputStream().use { out ->
                            val buf = ByteArray(32 * 1024)
                            var got = 0L
                            var last = -1
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                got += n
                                if (total > 0) {
                                    val pct = (got * 100 / total).toInt()
                                    if (pct != last) { last = pct; App.ui { progress(pct) } }
                                }
                            }
                        }
                    }
                } finally { c.disconnect() }
                file
            }
            App.ui { done(r) }
        }
    }

    fun canInstall(ctx: Context): Boolean = ctx.packageManager.canRequestPackageInstalls()

    /** Settings page where "Install unknown apps" is allowed for this app (TV boxes often only have the global one). */
    fun openInstallPermission(ctx: Context): Boolean {
        val candidates = listOf(
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}")),
            Intent(Settings.ACTION_SECURITY_SETTINGS),
            Intent(Settings.ACTION_SETTINGS),
        )
        for (i in candidates) {
            if (i.resolveActivity(ctx.packageManager) == null) continue
            if (runCatching { ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess) return true
        }
        return false
    }

    /** Hands the APK to Android's package installer, which shows its own "Update this app?" screen. */
    fun install(ctx: Context, file: File) {
        val pi = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(ctx.packageName)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = pi.createSession(params)
        pi.openSession(id).use { session ->
            file.inputStream().use { input ->
                session.openWrite("base.apk", 0, file.length()).use { out ->
                    input.copyTo(out, 64 * 1024)
                    session.fsync(out)
                }
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)
            val intent = Intent(ctx, InstallReceiver::class.java)
            session.commit(PendingIntent.getBroadcast(ctx, id, intent, flags).intentSender)
        }
    }

    private fun compareVersions(a: String, b: String): Int {
        val x = a.split('.').map { it.toIntOrNull() ?: 0 }
        val y = b.split('.').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(x.size, y.size)) {
            val d = (x.getOrNull(i) ?: 0) - (y.getOrNull(i) ?: 0)
            if (d != 0) return d
        }
        return 0
    }

    private fun unescapeHtml(s: String) = s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
        .replace("&#39;", "'").replace("&amp;", "&").replace(Regex("<li>"), "- ").replace(Regex("<[^>]+>"), "").trim()

    private fun cleanNotes(body: String): String = body.lines()
        .filterNot { it.startsWith("One APK for both") }
        .joinToString("\n").replace("**", "").trim()
}

/** The whole "Check for updates" flow as dialogs, for both the phone and the TV screens. */
object UpdateDialog {
    fun check(a: Activity) {
        val checking = Ui.dialog(a).setTitle("Check for updates").setMessage("Checking GitHub…").show()
        Updater.check { r ->
            if (a.isFinishing) return@check
            checking.dismiss()
            r.onFailure { Ui.dialog(a).setTitle("Update check failed").setMessage(it.message).setPositiveButton("OK", null).show() }
            r.onSuccess { rel ->
                if (rel == null) Ui.dialog(a).setTitle("You're up to date")
                    .setMessage("TV Notify v${BuildConfig.VERSION_NAME} is the latest version.").setPositiveButton("OK", null).show()
                else offer(a, rel)
            }
        }
    }

    fun offer(a: Activity, rel: Updater.Release) {
        Ui.dialog(a).setTitle("Update to v${rel.version}?")
            .setMessage(rel.notes.ifBlank { "A new version is available." })
            .setPositiveButton("Update") { _, _ -> start(a, rel) }
            .setNegativeButton("Later", null)
            .show()
    }

    private fun start(a: Activity, rel: Updater.Release) {
        if (!Updater.canInstall(a)) {
            Ui.dialog(a).setTitle("Allow installing updates")
                .setMessage("Android needs permission for TV Notify to install its own updates.\n\n" +
                    "Turn on \"Install unknown apps\" (on some TVs: Security → Unknown sources) for TV Notify, then press Update again.")
                .setPositiveButton("Open settings") { _, _ -> Updater.openInstallPermission(a) }
                .setNegativeButton("Cancel", null)
                .show()
            return
        }
        val dlg: AlertDialog = Ui.dialog(a).setTitle("Downloading v${rel.version}").setMessage("0%").setCancelable(false).show()
        Updater.download(rel, progress = { dlg.setMessage("$it%") }) { r ->
            if (!a.isFinishing) dlg.dismiss()
            r.onSuccess { f ->
                runCatching { Updater.install(a.applicationContext, f) }
                    .onFailure { Toast.makeText(a, "Install failed: ${it.message}", Toast.LENGTH_LONG).show() }
            }
            r.onFailure { if (!a.isFinishing) Ui.dialog(a).setTitle("Download failed").setMessage(it.message).setPositiveButton("OK", null).show() }
        }
    }
}

class InstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                val ok = confirm != null && runCatching { context.startActivity(confirm) }.isSuccess
                if (!ok) Toast.makeText(context, "Turn on Unknown sources for TV Notify, then update again", Toast.LENGTH_LONG).show()
            }
            PackageInstaller.STATUS_SUCCESS, PackageInstaller.STATUS_FAILURE_ABORTED -> Unit
            else -> Toast.makeText(context, "Update failed: " + (intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: status), Toast.LENGTH_LONG).show()
        }
    }
}

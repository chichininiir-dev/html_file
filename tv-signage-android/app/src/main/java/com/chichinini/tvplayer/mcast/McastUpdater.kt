package com.chichinini.tvplayer.mcast

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import com.chichinini.tvplayer.BuildConfig
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * In-app update. The player reads `version.json` from an update folder on a web server, downloads the
 * APK named in it and hands it to Android's package installer (one confirmation with the remote).
 *
 * Update folder: Settings > Advanced > "Update address" if set (also `update.url` in local.properties),
 * otherwise `<CMS address>/player`. Because the default follows the CMS address, moving the system to
 * another server needs no change in the app.
 *
 * version.json: {"versionCode": 16, "versionName": "1.2", "apk": "mcast.apk"}
 * "apk" may be a file name (relative to the update folder) or a full http(s) address.
 */
class McastUpdater(context: Context, private val config: McastConfig) {
    class Info(val versionCode: Int, val versionName: String, val apkUrl: String)

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("xibo_update", Context.MODE_PRIVATE)

    /** Folder that holds version.json and the APK. */
    fun baseUrl(): String {
        val custom = config.updateUrl.trim().trimEnd('/')
        return if (custom.isNotBlank()) custom else config.cmsUrl.trim().trimEnd('/') + "/player"
    }

    /** Version found by the last check (0 = none known). */
    val availableCode: Int get() = prefs.getInt("avail_code", 0)
    val availableName: String get() = prefs.getString("avail_name", "") ?: ""
    val lastCheckMs: Long get() = prefs.getLong("last_check", 0L)
    val lastResult: String get() = prefs.getString("last_result", "") ?: ""

    /** Remember that a check was attempted (also after a failure) so a missing server is not retried at every sync. */
    fun markChecked() = prefs.edit().putLong("last_check", System.currentTimeMillis()).apply()

    fun hasUpdate(): Boolean = availableCode > BuildConfig.VERSION_CODE

    /** Reads version.json. Blocking: call from a background thread. Throws on network or format errors. */
    fun check(): Info {
        val base = baseUrl()
        if (base.startsWith("/") || !base.startsWith("http")) throw IllegalStateException("No CMS or update address is set.")
        val text = httpGetText("$base/version.json")
        val json = JSONObject(text)
        val code = json.getInt("versionCode")
        val name = json.optString("versionName", code.toString())
        val apk = json.getString("apk").trim()
        val apkUrl = if (apk.startsWith("http://") || apk.startsWith("https://")) apk else "$base/${apk.trimStart('/')}"
        prefs.edit()
            .putInt("avail_code", code)
            .putString("avail_name", name)
            .putLong("last_check", System.currentTimeMillis())
            .apply()
        return Info(code, name, apkUrl)
    }

    /** Downloads the APK to app storage. Blocking. progress gets 0..100 (or -1 when the size is unknown). */
    fun download(info: Info, progress: (Int) -> Unit): File {
        val dir = appContext.getExternalFilesDir(null) ?: appContext.filesDir
        val target = File(dir, "update.apk")
        val partial = File(dir, "update.apk.part")
        val conn = open(info.apkUrl)
        try {
            if (conn.responseCode != 200) throw IllegalStateException("Server answered ${conn.responseCode} for the APK.")
            val total = conn.contentLengthLong
            var done = 0L
            var lastPct = -2
            conn.inputStream.use { input ->
                partial.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                        done += n
                        val pct = if (total > 0) (done * 100 / total).toInt() else -1
                        if (pct != lastPct) {
                            lastPct = pct
                            progress(pct)
                        }
                    }
                }
            }
            if (total > 0 && done != total) throw IllegalStateException("Download incomplete ($done of $total bytes).")
        } finally {
            conn.disconnect()
        }
        if (target.exists()) target.delete()
        if (!partial.renameTo(target)) throw IllegalStateException("Cannot save the downloaded file.")
        return target
    }

    /** True when Android lets this app install packages; otherwise opens the "install unknown apps" screen. */
    fun ensureInstallPermission(): Boolean {
        if (Build.VERSION.SDK_INT < 26 || appContext.packageManager.canRequestPackageInstalls()) return true
        val intents = listOf(
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${appContext.packageName}")),
            Intent(Settings.ACTION_SECURITY_SETTINGS),
            Intent(Settings.ACTION_SETTINGS)
        )
        for (intent in intents) {
            try {
                appContext.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                break
            } catch (e: Exception) {
                Log.w(TAG, "cannot open ${intent.action}: ${e.message}")
            }
        }
        return false
    }

    /** Hands the APK to Android's installer; the result arrives in [UpdateResultReceiver]. */
    fun install(apk: File) {
        val installer = appContext.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(appContext.packageName)
        val id = installer.createSession(params)
        installer.openSession(id).use { session ->
            apk.inputStream().use { input ->
                session.openWrite("mcast.apk", 0, apk.length()).use { out ->
                    input.copyTo(out)
                    session.fsync(out)
                }
            }
            val intent = Intent(appContext, UpdateResultReceiver::class.java).setAction(UpdateResultReceiver.ACTION)
            var flags = PendingIntent.FLAG_UPDATE_CURRENT
            if (Build.VERSION.SDK_INT >= 31) flags = flags or PendingIntent.FLAG_MUTABLE
            val pending = PendingIntent.getBroadcast(appContext, id, intent, flags)
            session.commit(pending.intentSender)
        }
        setResult("Installer opened; confirm the installation with the remote.")
    }

    fun setResult(text: String) {
        prefs.edit().putString("last_result", text).apply()
    }

    private fun open(url: String): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 10_000
        conn.readTimeout = 30_000
        conn.useCaches = false
        conn.instanceFollowRedirects = true
        return conn
    }

    private fun httpGetText(url: String): String {
        val conn = open(url)
        try {
            if (conn.responseCode != 200) throw IllegalStateException("Server answered ${conn.responseCode} for $url")
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        const val TAG = "McastUpdater"
    }
}

/** Receives the installer's status: shows the Android confirmation screen, records failures. */
class UpdateResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val updater = McastUpdater(context, McastConfig(context))
        when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                if (confirm != null) {
                    try {
                        context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    } catch (e: Exception) {
                        updater.setResult("Cannot open the install screen: ${e.message}")
                    }
                }
            }
            PackageInstaller.STATUS_SUCCESS -> updater.setResult("Updated.")
            else -> {
                val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "code $status"
                Log.w(McastUpdater.TAG, "install failed: $message")
                updater.setResult("Install failed: $message")
            }
        }
    }

    companion object {
        const val ACTION = "com.chichinini.tvplayer.UPDATE_RESULT"
    }
}

package com.rpauyll.notified

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Self-update from the app shelf (an F-Droid-style repo), so friends need no store app.
 *
 * Reads `<repo>/index-v1.json` (public, read-only), and when it lists a newer versionCode for this package:
 * downloads that APK, checks its SHA-256 against the index, checks it really is this app with that version,
 * and hands it to Android's PackageInstaller. Android itself refuses an update not signed with the same key.
 * Nothing about the user is sent. The repo address is `R.string.update_repo`, set at build time with -PupdateRepo; empty = no update checks.
 *
 * Self-contained on purpose: the same file is copied into every app of the shelf (rename the package).
 */
object Updater {
    /** One available version from the index. */
    data class Release(val versionCode: Long, val versionName: String, val apkName: String, val sha256: String, val size: Long)

    // ---------- pure (unit tested) ----------

    /** The newest release of [packageName] in an index-v1.json text, or null. */
    fun newest(indexJson: String, packageName: String): Release? {
        val list = JSONObject(indexJson).optJSONObject("packages")?.optJSONArray(packageName) ?: return null
        return (0 until list.length()).map { list.getJSONObject(it) }
            .filter { it.optString("hashType", "sha256") == "sha256" && it.has("apkName") && it.has("hash") }
            .maxByOrNull { it.optLong("versionCode") }
            ?.let { Release(it.optLong("versionCode"), it.optString("versionName"), it.getString("apkName"), it.getString("hash").lowercase(), it.optLong("size")) }
    }

    /** The release to offer: only when it is newer than what is installed. */
    fun offer(newest: Release?, installedCode: Long): Release? = newest?.takeIf { it.versionCode > installedCode }

    /** Check at most every [everyMs] (default 12 h), unless asked by hand. */
    fun due(lastCheck: Long, now: Long, everyMs: Long = 12 * 3_600_000L): Boolean = now - lastCheck >= everyMs || now < lastCheck

    fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    // ---------- Android ----------

    private fun prefs(c: Context) = c.getSharedPreferences("update", Context.MODE_PRIVATE)
    private fun repo(c: Context) = c.getString(R.string.update_repo).trimEnd('/')

    fun enabled(c: Context) = repo(c).isNotEmpty()

    fun installedCode(c: Context): Long {
        val info = c.packageManager.getPackageInfo(c.packageName, 0)
        return if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode.toLong()
    }

    fun installedName(c: Context): String = c.packageManager.getPackageInfo(c.packageName, 0).versionName ?: ""

    /** Asks the repo for a newer version (network: call off the main thread). Null = up to date or no answer. */
    fun fetch(c: Context, force: Boolean = false): Release? {
        if (!enabled(c)) return null
        val p = prefs(c)
        val now = System.currentTimeMillis()
        if (!force && !due(p.getLong("lastCheck", 0), now)) return offer(cached(c), installedCode(c))
        val text = get(URL(repo(c) + "/index-v1.json")).use { it.readBytes().decodeToString() }
        val release = newest(text, c.packageName)
        p.edit().putLong("lastCheck", now).putString("cached", release?.let { "${it.versionCode}|${it.versionName}|${it.apkName}|${it.sha256}|${it.size}" }).apply()
        return offer(release, installedCode(c))
    }

    private fun cached(c: Context): Release? = prefs(c).getString("cached", null)?.split("|")?.takeIf { it.size == 5 }
        ?.let { Release(it[0].toLong(), it[1], it[2], it[3], it[4].toLong()) }

    /** "Later" for this version: no reminder for it until tomorrow. */
    fun snooze(c: Context, r: Release) { prefs(c).edit().putLong("snoozeCode", r.versionCode).putLong("snoozeUntil", System.currentTimeMillis() + 20 * 3_600_000L).apply() }
    fun snoozed(c: Context, r: Release): Boolean = prefs(c).let { it.getLong("snoozeCode", -1) == r.versionCode && System.currentTimeMillis() < it.getLong("snoozeUntil", 0) }

    /** Android's "install unknown apps" switch for this app (asked once, the first time). */
    fun canInstall(c: Context): Boolean = Build.VERSION.SDK_INT < 26 || c.packageManager.canRequestPackageInstalls()

    fun installPermissionIntent(c: Context): Intent =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + c.packageName)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** Downloads [r], verifies hash, package and version. [progress] gets 0…1. Returns the file (network: off the main thread). */
    fun download(c: Context, r: Release, progress: (Float) -> Unit): File {
        val dir = File(c.cacheDir, "update").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val out = File(dir, "update.apk")
        val digest = MessageDigest.getInstance("SHA-256")
        get(URL(repo(c) + "/" + r.apkName)).use { input ->
            out.outputStream().use { o ->
                val buf = ByteArray(64 * 1024)
                var done = 0L
                while (true) {
                    val n = input.read(buf); if (n < 0) break
                    o.write(buf, 0, n); digest.update(buf, 0, n); done += n
                    if (r.size > 0) progress((done.toFloat() / r.size).coerceIn(0f, 1f))
                }
            }
        }
        check(hex(digest.digest()) == r.sha256) { out.delete(); "checksum mismatch" }
        val info = c.packageManager.getPackageArchiveInfo(out.path, 0)
        val code = info?.let { if (Build.VERSION.SDK_INT >= 28) it.longVersionCode else @Suppress("DEPRECATION") it.versionCode.toLong() }
        check(info?.packageName == c.packageName && code == r.versionCode) { out.delete(); "not this app" }
        return out
    }

    /** Hands the verified APK to Android. Android shows its own "Update?" screen when it needs the user. */
    fun install(c: Context, apk: File) {
        val installer = c.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(c.packageName)
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = installer.createSession(params)
        installer.openSession(id).use { s ->
            s.openWrite("app.apk", 0, apk.length()).use { o -> apk.inputStream().use { it.copyTo(o) }; s.fsync(o) }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            val done = PendingIntent.getBroadcast(c, 7, Intent(c, UpdateReceiver::class.java).setAction(ACTION), flags)
            s.commit(done.intentSender)
        }
    }

    private fun get(url: URL) = (url.openConnection() as HttpURLConnection).run {
        connectTimeout = 10_000; readTimeout = 30_000; instanceFollowRedirects = true
        setRequestProperty("User-Agent", "app-updater")
        if (responseCode != 200) { disconnect(); error("HTTP $responseCode") }
        inputStream
    }

    const val ACTION = "com.rpauyll.notified.UPDATE_STATUS"
}

/** Android reports the install here; when it needs the user to confirm, show its confirmation screen. */
class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -1) != PackageInstaller.STATUS_PENDING_USER_ACTION) return
        val confirm = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
        else @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_INTENT)
        confirm?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)?.let(context::startActivity)
    }
}

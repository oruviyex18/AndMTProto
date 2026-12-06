package io.github.oruviyex18.andmtproto

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.edit
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URISyntaxException
import java.net.URL
import java.util.concurrent.TimeUnit

/**
 * Daily check for a newer GitHub release. Runs as a periodic [JobScheduler] job
 * (persisted across reboots, only with network) and notifies once per new version.
 */
object UpdateCheck {
    private const val TAG = "UpdateCheck"
    private const val JOB_ID = 1001
    private const val NOTIFICATION_ID = 2
    private const val LATEST_URL =
        "https://api.github.com/repos/oruviyex18/AndMTProto/releases/latest"
    private const val TAG_PREFIX = "android-v"
    private const val REPO_PATH = "/oruviyex18/AndMTProto/"
    private const val RELEASES_PAGE = "https://github.com/oruviyex18/AndMTProto/releases/latest"
    private const val PREFS = "update_check"
    private const val KEY_NOTIFIED = "notified_version"
    private const val KEY_LATEST = "latest_version"
    private const val KEY_LATEST_URL = "latest_url"
    private const val KEY_LATEST_APK = "latest_apk_url"
    private const val KEY_DISMISSED = "dismissed_version"

    /**
     * A newer release found by the last check, for the main screen: its page [url]
     * and the APK's download link [apkUrl] (empty if unknown; the page then).
     */
    data class Available(val version: String, val url: String, val apkUrl: String)

    /** The latest release: its version, page, and the APK attached to it ([apkUrl] is empty if none). */
    data class Release(val version: String, val pageUrl: String, val apkUrl: String)

    /** The newer release from the last check, unless installed meanwhile or dismissed. */
    fun available(context: Context): Available? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val version = prefs.getString(KEY_LATEST, null) ?: return null
        if (!isNewer(version, BuildConfig.VERSION_NAME)) return null
        if (prefs.getString(KEY_DISMISSED, null) == version) return null
        return Available(
            version,
            // Checked again here: older versions saved the links unchecked.
            ownLink(prefs.getString(KEY_LATEST_URL, null).orEmpty()).ifEmpty { RELEASES_PAGE },
            ownLink(prefs.getString(KEY_LATEST_APK, null).orEmpty()),
        )
    }

    /**
     * Keeps [release] as the newest known one. [dismissed] false (the user asked
     * for an update) shows it again even if "Later" hid it before.
     */
    fun remember(context: Context, release: Release, dismissed: Boolean = true) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
            putString(KEY_LATEST, release.version).putString(KEY_LATEST_URL, release.pageUrl)
                .putString(KEY_LATEST_APK, release.apkUrl)
            if (!dismissed) remove(KEY_DISMISSED)
        }
    }

    fun dismiss(context: Context, version: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putString(KEY_DISMISSED, version) }
    }

    /**
     * Starts the daily job, or cancels it when [enabled] is false. Called from
     * App.onCreate and SettingsStore.save, so a JobScheduler failure is logged instead
     * of crashing the app; the job itself also checks the setting (see [run]).
     */
    fun schedule(context: Context, enabled: Boolean) {
        try {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            if (!enabled) {
                scheduler.cancel(JOB_ID)
                return
            }
            // Rescheduling would restart the period, so keep an existing job.
            if (scheduler.getPendingJob(JOB_ID) != null) return
            val job = JobInfo.Builder(JOB_ID, ComponentName(context, UpdateCheckJob::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPeriodic(TimeUnit.DAYS.toMillis(1))
                .setPersisted(true)
                .build()
            if (scheduler.schedule(job) != JobScheduler.RESULT_SUCCESS) {
                Log.w(TAG, "The system refused to schedule the update check")
            }
        } catch (e: RuntimeException) {
            // E.g. the SecurityException Android 14+ throws for this job without
            // ACCESS_NETWORK_STATE, or an OEM JobScheduler quirk; never crash on start.
            Log.w(TAG, "Could not schedule the update check", e)
        }
    }

    /** Fetches the latest release and notifies if it is newer; throws [IOException] on network errors. */
    fun run(context: Context) {
        // If cancelling the job failed when the check was turned off, stop here.
        if (!SettingsStore(context).load().checkUpdates) {
            schedule(context, false)
            return
        }
        val release = fetchLatest() ?: return
        val version = release.version
        if (!isNewer(version, BuildConfig.VERSION_NAME)) return
        remember(context, release)
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getString(KEY_NOTIFIED, null) == version) return
        Log.i(TAG, "New version $version available")
        context.getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildNotification(context, version))
        prefs.edit { putString(KEY_NOTIFIED, version) }
    }

    /** The latest release, or null if its tag isn't ours; throws [IOException] on network errors. */
    fun fetchLatest(): Release? {
        val conn = URL(LATEST_URL).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 15_000
            conn.readTimeout = 15_000
            conn.setRequestProperty("Accept", "application/vnd.github+json")
            conn.setRequestProperty("User-Agent", "AndMTProto/${BuildConfig.VERSION_NAME}")
            if (conn.responseCode != HttpURLConnection.HTTP_OK) {
                throw IOException("HTTP ${conn.responseCode}")
            }
            val o = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            val tag = o.optString("tag_name")
            if (!tag.startsWith(TAG_PREFIX)) return null
            val assets = o.optJSONArray("assets")
            val apk = (0 until (assets?.length() ?: 0)).map { assets!!.getJSONObject(it) }
                .firstOrNull { it.optString("name").endsWith(".apk") }
            return Release(
                version = tag.removePrefix(TAG_PREFIX),
                pageUrl = ownLink(o.optString("html_url")).ifEmpty { RELEASES_PAGE },
                apkUrl = ownLink(apk?.optString("browser_download_url").orEmpty()),
            )
        } finally {
            conn.disconnect()
        }
    }

    /**
     * [url] if it leads into this project on GitHub, else empty. The update card
     * opens the release page and the APK link from GitHub's answer in the browser,
     * so nothing else gets opened as "the update".
     */
    internal fun ownLink(url: String): String {
        val uri = try {
            URI(url).normalize()
        } catch (_: URISyntaxException) {
            return ""
        }
        val ours = uri.scheme == "https" && uri.host == "github.com" && uri.port == -1 &&
            uri.userInfo == null && uri.path.orEmpty().startsWith(REPO_PATH) &&
            ".." !in uri.path // also an encoded "%2e%2e", which normalize() leaves
        return if (ours) url else ""
    }

    /** True if [candidate] is a later "1.11.4-android.3"-style version than [current]. */
    fun isNewer(candidate: String, current: String): Boolean {
        val a = parse(candidate) ?: return false
        val b = parse(current) ?: return false
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    /** "1.11.4-android.3" -> [1, 11, 4, 3]; the android revision sorts after the core version. */
    private fun parse(version: String): List<Int>? {
        val m = Regex("""^(\d+(?:\.\d+)*)-android\.(\d+)$""").matchEntire(version.trim()) ?: return null
        val core = m.groupValues[1].split('.').map { it.toInt() }
        // Pad the core to a fixed length so "1.12" and "1.11.4" compare by position.
        return core + List(maxOf(0, 4 - core.size)) { 0 } + m.groupValues[2].toInt()
    }

    /** Opens the app, whose main screen shows the update card with "Update". */
    private fun buildNotification(context: Context, version: String): Notification {
        val open = PendingIntent.getActivity(
            context, 3, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(context, App.UPDATES_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.update_available_title, version))
            .setContentText(context.getString(R.string.update_available_text, BuildConfig.VERSION_NAME))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
    }
}

class UpdateCheckJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        Thread({
            val retry = try {
                UpdateCheck.run(applicationContext)
                false
            } catch (e: Exception) {
                // Network errors and unexpected replies; the scheduler retries with backoff.
                Log.w("UpdateCheck", "Update check failed", e)
                e is IOException
            }
            jobFinished(params, retry)
        }, "update-check").start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean = true
}

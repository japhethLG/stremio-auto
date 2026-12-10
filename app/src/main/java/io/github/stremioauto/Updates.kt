package io.github.stremioauto

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.github.stremioauto.data.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** A release's version.json (published next to the APK by .github/workflows/release.yml). */
@Serializable
data class ReleaseInfo(
    val versionCode: Int,
    val versionName: String,
    val size: Long,
    val sha256: String,
    val apk: String,
    val notes: List<String> = emptyList(),
)

/**
 * Over-the-air updates from this repository's GitHub releases, found as soon as possible: every
 * time the app is opened, and every BACKGROUND_EVERY_MIN minutes in the background (UpdateWorker),
 * which posts a notification once per release.
 *
 * The app only finds, downloads and checks the new APK; KingInstaller installs it. A self-install
 * would make this app the recorded installer, and Android Auto hides navigation apps that the Play
 * Store didn't install (see InstallCheck); "Install as king" keeps com.android.vending as installer.
 */
object Updates {
    const val REPO = "japhethLG/stremio-auto"

    /** The latest release's version.json: a plain download (no API rate limit), redirected by GitHub. */
    const val LATEST_INFO_URL = "https://github.com/$REPO/releases/latest/download/version.json"
    const val RELEASES_PAGE = "https://github.com/$REPO/releases/latest"
    /** Every open checks, but not twice within this gap (switching apps back and forth). */
    const val FOREGROUND_GAP_MS = 60L * 1000

    /** WorkManager's shortest period; Android may stretch it while the phone sleeps (Doze). */
    const val BACKGROUND_EVERY_MIN = 15L

    private val json = Json { ignoreUnknownKeys = true }
    private val SHA256 = Regex("[0-9a-f]{64}")

    /** The release a version.json describes, or null when it isn't one. */
    fun parse(raw: String?): ReleaseInfo? {
        if (raw.isNullOrBlank()) return null
        val info = runCatching { json.decodeFromString<ReleaseInfo>(raw) }.getOrNull() ?: return null
        val sane = info.versionCode > 0 && info.size > 0 && info.versionName.isNotBlank() &&
            SHA256.matches(info.sha256) && info.apk.isNotBlank() && !info.apk.contains('/')
        return info.takeIf { sane }
    }

    /** The APK of that very release (its tag is v<versionName>), not "latest": a newer one may land meanwhile. */
    fun apkUrl(info: ReleaseInfo): String = "https://github.com/$REPO/releases/download/v${info.versionName}/${info.apk}"

    fun shouldOffer(info: ReleaseInfo?, currentCode: Int, skippedCode: Int): Boolean =
        info != null && info.versionCode > currentCode && info.versionCode != skippedCode

    /** Due when the last check is at least gapMs old (or the clock went back). */
    fun dueForCheck(now: Long, checkedAt: Long, gapMs: Long = FOREGROUND_GAP_MS): Boolean =
        now - checkedAt >= gapMs || now < checkedAt

    /** A notification is posted once per release, and not for one the user skipped. */
    fun shouldNotify(info: ReleaseInfo, notifiedCode: Int): Boolean = info.versionCode != notifiedCode

    fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * The release to offer, if any. Asks GitHub unless the last check is younger than gapMs; any
     * failure is quiet (the last answer stands). Once nothing is on offer, old downloads and the
     * notification go.
     */
    suspend fun check(
        app: AppGraph.Container,
        currentCode: Int = BuildConfig.VERSION_CODE,
        gapMs: Long = FOREGROUND_GAP_MS,
    ): ReleaseInfo? =
        withContext(Dispatchers.IO) {
            val settings = app.settings
            val now = System.currentTimeMillis()
            if (dueForCheck(now, settings.updateCheckedAt, gapMs)) {
                settings.updateCheckedAt = now
                fetchLatest(app.http)?.let { settings.updateFound = it }
            }
            val offer = parse(settings.updateFound)?.takeIf { shouldOffer(it, currentCode, settings.updateSkippedCode) }
            if (offer == null) {
                File(app.context.cacheDir, DIR).deleteRecursively()
                cancelNotification(app.context)
            }
            offer
        }

    /** What "Check for updates" in Settings found. */
    sealed interface ManualResult {
        data class Available(val info: ReleaseInfo) : ManualResult
        data class UpToDate(val latest: ReleaseInfo) : ManualResult
        data object Failed : ManualResult
    }

    /**
     * "Check for updates": asks GitHub now, whatever the last check was. A release the user had
     * dismissed is offered again (asking is changing their mind), so the home banner returns too.
     */
    suspend fun checkNow(app: AppGraph.Container, currentCode: Int = BuildConfig.VERSION_CODE): ManualResult =
        withContext(Dispatchers.IO) {
            val settings = app.settings
            val raw = fetchLatest(app.http) ?: return@withContext ManualResult.Failed
            settings.updateCheckedAt = System.currentTimeMillis()
            settings.updateFound = raw
            val info = parse(raw) ?: return@withContext ManualResult.Failed
            if (info.versionCode > currentCode) {
                if (settings.updateSkippedCode == info.versionCode) settings.updateSkippedCode = 0
                ManualResult.Available(info)
            } else {
                ManualResult.UpToDate(info)
            }
        }

    /** The latest release's version.json as GitHub serves it, or null when unreachable or not valid. */
    private fun fetchLatest(http: OkHttpClient): String? = runCatching {
        val request = Request.Builder().url(LATEST_INFO_URL).header("Accept", "application/json").build()
        http.newCall(request).execute().use { resp ->
            val body = if (resp.isSuccessful) resp.body?.string() else null
            body?.takeIf { parse(it) != null }
        }
    }.getOrNull()

    /** Starts the background check (kept across restarts by WorkManager; KEEP leaves a running one). */
    fun schedule(ctx: Context) {
        val request = PeriodicWorkRequestBuilder<UpdateWorker>(BACKGROUND_EVERY_MIN, TimeUnit.MINUTES)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        WorkManager.getInstance(ctx).enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, request)
    }

    /** "Stremio Auto 0.N is available", once per release; tapping it opens the app, where the banner is. */
    fun notify(ctx: Context, settings: Settings, info: ReleaseInfo) {
        if (!shouldNotify(info, settings.updateNotifiedCode)) return
        runCatching {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            // Not allowed (yet): don't count it as announced, so it's posted once they are.
            if (!nm.areNotificationsEnabled()) return
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "App updates", NotificationManager.IMPORTANCE_DEFAULT),
            )
            val open = PendingIntent.getActivity(
                ctx,
                NOTIFICATION_ID,
                Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val text = info.notes.firstOrNull()?.let { "New: $it" } ?: "Tap to update with KingInstaller."
            nm.notify(
                NOTIFICATION_ID,
                Notification.Builder(ctx, CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setContentTitle("Stremio Auto ${info.versionName} is available")
                    .setContentText(text)
                    .setStyle(Notification.BigTextStyle().bigText(text))
                    .setContentIntent(open)
                    .setAutoCancel(true)
                    .build(),
            )
            settings.updateNotifiedCode = info.versionCode
        }
    }

    fun cancelNotification(ctx: Context) {
        runCatching { ctx.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID) }
    }

    /** Downloads the release's APK into the cache and checks its size and SHA-256 against version.json. */
    suspend fun download(cacheDir: File, http: OkHttpClient, info: ReleaseInfo): File = withContext(Dispatchers.IO) {
        val dir = File(cacheDir, DIR).apply { deleteRecursively(); mkdirs() }
        val part = File(dir, "StremioAuto-${info.versionCode}.apk.part")
        val request = Request.Builder().url(apkUrl(info)).header("Accept", "application/octet-stream").build()
        http.newCall(request).execute().use { resp ->
            check(resp.isSuccessful) { "download failed: HTTP ${resp.code}" }
            val body = checkNotNull(resp.body) { "download failed: empty answer" }
            body.byteStream().use { input -> part.outputStream().use { input.copyTo(it) } }
        }
        check(part.length() == info.size) { "download is ${part.length()} bytes, the release says ${info.size}" }
        check(sha256Hex(part) == info.sha256) { "download doesn't match the release's SHA-256" }
        File(dir, part.name.removeSuffix(".part")).also { check(part.renameTo(it)) { "couldn't keep the download" } }
    }

    /** Hands the APK to KingInstaller; false when it isn't there to take it. */
    fun openInKingInstaller(activity: Activity, apk: File): Boolean {
        val uri = FileProvider.getUriForFile(activity, "${activity.packageName}$AUTHORITY_SUFFIX", apk)
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .setPackage(InstallCheck.KING_PACKAGE)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (intent.resolveActivity(activity.packageManager) == null) return false
        return runCatching { activity.startActivity(intent) }.isSuccess
    }

    private var installing = false

    /**
     * Downloads the update and hands it to KingInstaller, whose "Install as king" keeps the app
     * visible in Android Auto. Without KingInstaller (or when anything fails) the release page opens.
     * Call on the main thread; a second tap while downloading does nothing.
     */
    suspend fun install(activity: Activity, app: AppGraph.Container, info: ReleaseInfo) {
        if (installing) return
        val releasePage = Intent(Intent.ACTION_VIEW, Uri.parse(RELEASES_PAGE))
        if (!InstallCheck.isKingInstalled(activity)) {
            runCatching { activity.startActivity(releasePage) }
            return
        }
        installing = true
        try {
            Toast.makeText(activity, "Downloading Stremio Auto ${info.versionName}…", Toast.LENGTH_SHORT).show()
            val apk = runCatching { download(activity.cacheDir, app.http, info) }.getOrNull()
            if (apk == null || !openInKingInstaller(activity, apk)) {
                Toast.makeText(activity, "Couldn't get the update to KingInstaller: opening the release page", Toast.LENGTH_LONG).show()
                runCatching { activity.startActivity(releasePage) }
            }
        } finally {
            installing = false
        }
    }

    private const val DIR = "updates"
    private const val WORK_NAME = "update-check"
    private const val CHANNEL_ID = "updates"
    private const val NOTIFICATION_ID = 102

    /** The FileProvider's authority after the package name (AndroidManifest.xml, res/xml/update_paths.xml). */
    const val AUTHORITY_SUFFIX = ".updates"
}

/** The background check (Updates.schedule): finds a new release while the app is closed and announces it. */
class UpdateWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        if (BuildConfig.DEBUG) return Result.success()
        val app = AppGraph.get(applicationContext)
        Updates.check(app, gapMs = 0)?.let { Updates.notify(applicationContext, app.settings, it) }
        return Result.success()
    }
}

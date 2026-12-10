package io.github.stremioauto

import android.app.Activity
import android.content.Intent
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.security.MessageDigest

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
 * Over-the-air updates from this repository's GitHub releases.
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
    const val CHECK_EVERY_MS = 6L * 60 * 60 * 1000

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

    /** Due when the last check is older than CHECK_EVERY_MS (or the clock went back). */
    fun dueForCheck(now: Long, checkedAt: Long): Boolean = now - checkedAt >= CHECK_EVERY_MS || now < checkedAt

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
     * The release to offer, if any. Asks GitHub at most every CHECK_EVERY_MS; any failure is quiet
     * (the last answer stands). Old downloads are removed once nothing is on offer.
     */
    suspend fun check(app: AppGraph.Container, currentCode: Int = BuildConfig.VERSION_CODE): ReleaseInfo? =
        withContext(Dispatchers.IO) {
            val settings = app.settings
            val now = System.currentTimeMillis()
            if (dueForCheck(now, settings.updateCheckedAt)) {
                settings.updateCheckedAt = now
                runCatching {
                    val request = Request.Builder().url(LATEST_INFO_URL).header("Accept", "application/json").build()
                    app.http.newCall(request).execute().use { resp ->
                        val body = if (resp.isSuccessful) resp.body?.string() else null
                        if (parse(body) != null) settings.updateFound = body
                    }
                }
            }
            val offer = parse(settings.updateFound)?.takeIf { shouldOffer(it, currentCode, settings.updateSkippedCode) }
            if (offer == null) File(app.context.cacheDir, DIR).deleteRecursively()
            offer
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

    private const val DIR = "updates"

    /** The FileProvider's authority after the package name (AndroidManifest.xml, res/xml/update_paths.xml). */
    const val AUTHORITY_SUFFIX = ".updates"
}

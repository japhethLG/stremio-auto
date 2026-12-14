package io.github.stremioauto.data

import android.content.Context
import android.os.Build
import io.github.stremioauto.AppGraph
import io.github.stremioauto.BuildConfig
import io.github.stremioauto.offline.formatBytesShort
import io.github.stremioauto.server.BuiltInServerController
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Exports a sanitized diagnostics report (version, device info, non-secret settings,
 * built-in torrent server stats, offline download summary, and recent app logcat) for debugging.
 */
object DiagnosticsExporter {
    fun writeReportFile(context: Context, app: AppGraph.Container): File {
        val dir = File(context.applicationContext.cacheDir, "diagnostics").apply { mkdirs() }
        // Keep only the last 3 reports so cache never grows unbounded
        dir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(2)?.forEach { runCatching { it.delete() } }

        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val outFile = File(dir, "stremio-auto-diag-$stamp.txt")
        outFile.writeText(buildReportText(app))
        return outFile
    }

    fun buildReportText(app: AppGraph.Container): String {
        val s = app.settings
        val sb = StringBuilder()
        sb.appendLine("=== Stremio Auto Diagnostics ===")
        sb.appendLine("Generated: ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(Date())}")
        sb.appendLine("Version: ${BuildConfig.VERSION_NAME} (code=${BuildConfig.VERSION_CODE}, debug=${BuildConfig.DEBUG})")
        sb.appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE}, API ${Build.VERSION.SDK_INT})")
        sb.appendLine()

        sb.appendLine("--- Settings (sanitized) ---")
        sb.appendLine("Signed in: ${app.account.isSignedIn}")
        sb.appendLine("Aspect: ${s.aspect.key}, AudioLang: ${s.preferredAudioLang}, SubLang: ${s.preferredSubtitleLang}")
        sb.appendLine("SubStyle: size=${s.subtitleSize.key}, color=${s.subtitleColor.key}, bg=${s.subtitleBgOpacity.key}, edge=${s.subtitleEdge.key}")
        sb.appendLine("AutoPick: enabled=${s.autoPickStreamEnabled}, maxRes=${s.autoPickMaxResolution}, maxSizeGb=${s.autoPickMaxSizeGb}, preferDebrid=${s.autoPickPreferDebrid}, minSeeds=${s.autoPickMinSeeders}")
        sb.appendLine("Playback: autoFailover=${s.autoFailoverEnabled}, audioOnlyCar=${s.audioOnlyDriveModeInCar}, skipIntro=${s.skipIntroEnabled}, autoSkipIntro=${s.autoSkipIntro}, autoplayNext=${s.autoplayNext}, limitCar720p=${s.limitCarVideo720p}")
        sb.appendLine("Torrent: windowed=${s.torrentWindowedStreaming}")
        sb.appendLine("Offline: wifiOnly=${s.downloadWifiOnly}, pauseWhileStreaming=${s.pauseDownloadsWhileStreaming}, thermal=${s.downloadThermalProtection}, autoDeleteWatched=${s.autoDeleteWatchedDownloads}, storageLimit=${formatBytesShort(s.downloadStorageLimitBytes)}")
        sb.appendLine("HomeRows: hidden=${s.hiddenHomeRows.size}, customOrder=${s.homeRowOrder.size}, searchHistory=${s.searchHistory().size}")
        sb.appendLine()

        sb.appendLine("--- Built-in Streaming Server ---")
        val srv = BuiltInServerController.activeServer()
        if (srv == null) {
            sb.appendLine("Server: not started")
        } else {
            sb.appendLine("Server: running at ${srv.baseUrl}, activeEngines=${srv.activeEngineCount()}, pinned=${BuiltInServerController.pinnedInfoHashes().size}")
            for (ih in srv.activeInfoHashes()) {
                val eng = srv.getEngine(ih)
                val stats = runCatching { eng?.statsJson()?.toString() }.getOrNull()
                sb.appendLine("  Engine $ih: ${stats ?: "unavailable"}")
            }
        }
        sb.appendLine()

        sb.appendLine("--- Offline Downloads ---")
        val dls = app.downloads.all()
        sb.appendLine("Total: ${dls.size}, Used: ${formatBytesShort(app.downloads.usedSpaceBytes())}, Free: ${formatBytesShort(app.downloads.availableSpaceBytes())}")
        for (rec in dls) {
            sb.appendLine("  [${rec.status}] ${rec.name} ${rec.episodeLabel.orEmpty()} (${rec.sourceKind}, ${rec.progressPercent}%, ${formatBytesShort(rec.bytesDownloaded)}/${formatBytesShort(rec.totalBytes)}, subs=${rec.subtitles.size}, err=${rec.errorMessage.orEmpty()})")
        }
        sb.appendLine()

        sb.appendLine("--- Recent App Logcat (last 200 lines) ---")
        val logs = runCatching {
            val proc = ProcessBuilder("logcat", "-d", "-t", "200", "-v", "time").redirectErrorStream(true).start()
            val text = proc.inputStream.bufferedReader().use { it.readText() }
            proc.waitFor()
            text.lineSequence()
                .filter { line ->
                    !line.contains("authKey", ignoreCase = true) &&
                        !line.contains("password", ignoreCase = true) &&
                        !line.contains("Authorization:", ignoreCase = true)
                }
                .take(200)
                .joinToString("\n")
        }.getOrElse { "(logcat unavailable: ${it.message})" }
        sb.appendLine(logs)
        return sb.toString()
    }
}

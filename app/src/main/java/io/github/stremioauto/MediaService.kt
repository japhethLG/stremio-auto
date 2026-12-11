package io.github.stremioauto

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaDescription
import android.media.browse.MediaBrowser
import android.os.Bundle
import android.service.media.MediaBrowserService
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/**
 * Exposes the shared MediaSession token and a Continue Watching browse tree to Android Auto's
 * media card and steering-wheel controls, and runs as a `mediaPlayback` foreground service while
 * playback is active so Android 15+'s Audio Focus Hardening (`AS.HardeningEnforcer`) grants
 * `AUDIOFOCUS_GAIN` when the phone screen is off or backgrounded in Android Auto.
 */
class MediaService : MediaBrowserService() {
    override fun onCreate() {
        super.onCreate()
        sessionToken = CarLink.mediaSession(this).sessionToken
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_FOREGROUND -> {
                isForeground = false
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            else -> {
                val title = intent?.getStringExtra(EXTRA_TITLE)?.takeIf { it.isNotBlank() }
                    ?: getString(R.string.app_name)
                val subtitle = intent?.getStringExtra(EXTRA_SUBTITLE).orEmpty()
                val notif = buildPlaybackNotification(title, subtitle)
                ServiceCompat.startForeground(
                    this,
                    NOTIF_ID,
                    notif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
                )
                isForeground = true
                CarLink.onForegroundServiceActive()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        isForeground = false
        super.onDestroy()
    }

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val existing = nm.getNotificationChannel(CHANNEL_ID)
        if (existing != null) return
        val ch = NotificationChannel(
            CHANNEL_ID,
            "Media Playback",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
        }
        nm.createNotificationChannel(ch)
    }

    private fun buildPlaybackNotification(title: String, subtitle: String): Notification {
        val session = CarLink.mediaSession(this)
        val style = Notification.MediaStyle().setMediaSession(session.sessionToken)
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_play_arrow)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setStyle(style)
            .build()
    }

    override fun onGetRoot(clientPackageName: String, clientUid: Int, rootHints: Bundle?): BrowserRoot {
        if (InstallCheck.notifyInstall(clientPackageName, InstallCheck.shouldWarnNow(this))) {
            InstallCheck.notifyWrongInstall(this)
        }
        return BrowserRoot(ROOT_ID, null)
    }

    override fun onLoadChildren(parentId: String, result: Result<MutableList<MediaBrowser.MediaItem>>) {
        when (parentId) {
            ROOT_ID -> {
                val continueFolder = MediaBrowser.MediaItem(
                    MediaDescription.Builder()
                        .setMediaId(CONTINUE_ID)
                        .setTitle(getString(R.string.continue_watching))
                        .build(),
                    MediaBrowser.MediaItem.FLAG_BROWSABLE,
                )
                val downloadsFolder = MediaBrowser.MediaItem(
                    MediaDescription.Builder()
                        .setMediaId(DOWNLOADS_ID)
                        .setTitle("Downloads")
                        .build(),
                    MediaBrowser.MediaItem.FLAG_BROWSABLE,
                )
                result.sendResult(mutableListOf(continueFolder, downloadsFolder))
            }
            CONTINUE_ID -> {
                val entries = AppGraph.get(this).progress.localEntries()
                val items = entries.map { entry ->
                    MediaBrowser.MediaItem(
                        MediaDescription.Builder()
                            .setMediaId(entry.videoId)
                            .setTitle(entry.name)
                            .setSubtitle(entry.episodeLabel ?: entry.addonName ?: "")
                            .build(),
                        MediaBrowser.MediaItem.FLAG_PLAYABLE,
                    )
                }.toMutableList()
                result.sendResult(items)
            }
            DOWNLOADS_ID -> {
                val downloaded = AppGraph.get(this).downloads.completed()
                val items = downloaded.map { rec ->
                    MediaBrowser.MediaItem(
                        MediaDescription.Builder()
                            .setMediaId(rec.videoId)
                            .setTitle(rec.name)
                            .setSubtitle(listOfNotNull(rec.episodeLabel, "Offline").joinToString(" · "))
                            .build(),
                        MediaBrowser.MediaItem.FLAG_PLAYABLE,
                    )
                }.toMutableList()
                result.sendResult(items)
            }
            else -> result.sendResult(mutableListOf())
        }
    }

    companion object {
        const val ROOT_ID = "root"
        const val CONTINUE_ID = "continue_watching"
        const val DOWNLOADS_ID = "downloads"

        const val ACTION_START_FOREGROUND = "io.github.stremioauto.START_PLAYBACK_FGS"
        const val ACTION_STOP_FOREGROUND = "io.github.stremioauto.STOP_PLAYBACK_FGS"
        const val EXTRA_TITLE = "title"
        const val EXTRA_SUBTITLE = "subtitle"
        const val CHANNEL_ID = "stremio_playback"
        const val NOTIF_ID = 2001

        @Volatile
        var isForeground: Boolean = false
            private set

        fun startPlaybackForeground(ctx: Context, title: String, subtitle: String) {
            val appCtx = ctx.applicationContext
            val intent = Intent(appCtx, MediaService::class.java).apply {
                action = ACTION_START_FOREGROUND
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_SUBTITLE, subtitle)
            }
            runCatching { ContextCompat.startForegroundService(appCtx, intent) }
        }

        fun stopPlaybackForeground(ctx: Context) {
            if (!isForeground) return
            val appCtx = ctx.applicationContext
            val intent = Intent(appCtx, MediaService::class.java).apply {
                action = ACTION_STOP_FOREGROUND
            }
            runCatching { appCtx.startService(intent) }
        }
    }
}

package io.github.stremioauto.offline

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import io.github.stremioauto.AppGraph
import io.github.stremioauto.MainActivity
import io.github.stremioauto.R

/**
 * Android 15-safe `dataSync` foreground service keeping background offline downloads alive.
 * Implements `onTimeout(startId, fgsType)` to cleanly checkpoint and pause downloads instead of
 * crashing when Android 15's 6-hour `dataSync` FGS quota is reached.
 */
class DownloadService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                isRunning = false
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            ACTION_PAUSE -> {
                val id = intent.getStringExtra(EXTRA_DOWNLOAD_ID)
                if (!id.isNullOrBlank()) {
                    AppGraph.get(this).downloads.pause(id)
                }
            }
            ACTION_CANCEL -> {
                val id = intent.getStringExtra(EXTRA_DOWNLOAD_ID)
                if (!id.isNullOrBlank()) {
                    AppGraph.get(this).downloads.delete(id)
                }
            }
            else -> {
                val id = intent?.getStringExtra(EXTRA_DOWNLOAD_ID).orEmpty()
                val title = intent?.getStringExtra(EXTRA_TITLE)?.takeIf { it.isNotBlank() } ?: "Downloading…"
                val subtitle = intent?.getStringExtra(EXTRA_SUBTITLE).orEmpty()
                val progress = intent?.getIntExtra(EXTRA_PROGRESS, -1) ?: -1
                val notif = buildNotification(id, title, subtitle, progress)
                val started = runCatching {
                    ServiceCompat.startForeground(
                        this,
                        NOTIF_ID,
                        notif,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                    )
                }.isSuccess
                if (started) {
                    isRunning = true
                } else {
                    stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        // Android 15 (API 35) 6-hour dataSync FGS timeout: checkpoint & pause cleanly
        runCatching { AppGraph.get(this).downloads.onForegroundServiceTimeout() }
        isRunning = false
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        stopSelf(startId)
    }

    override fun onDestroy() {
        isRunning = false
        super.onDestroy()
    }

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val ch = NotificationChannel(
            CHANNEL_ID,
            "Offline Downloads",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
        }
        nm.createNotificationChannel(ch)
    }

    private fun buildNotification(downloadId: String, title: String, subtitle: String, progress: Int): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPi = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPi)
        if (progress in 0..100) {
            builder.setProgress(100, progress, false)
        } else {
            builder.setProgress(0, 0, true)
        }
        if (downloadId.isNotBlank()) {
            val pausePi = PendingIntent.getService(
                this,
                1,
                Intent(this, DownloadService::class.java).apply {
                    action = ACTION_PAUSE
                    putExtra(EXTRA_DOWNLOAD_ID, downloadId)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(
                Notification.Action.Builder(null, "Pause", pausePi).build(),
            )
        }
        return builder.build()
    }

    companion object {
        const val CHANNEL_ID = "stremio_downloads"
        const val NOTIF_ID = 2002

        const val ACTION_UPDATE = "io.github.stremioauto.DOWNLOAD_UPDATE"
        const val ACTION_STOP = "io.github.stremioauto.DOWNLOAD_STOP"
        const val ACTION_PAUSE = "io.github.stremioauto.DOWNLOAD_PAUSE"
        const val ACTION_CANCEL = "io.github.stremioauto.DOWNLOAD_CANCEL"

        const val EXTRA_DOWNLOAD_ID = "download_id"
        const val EXTRA_TITLE = "title"
        const val EXTRA_SUBTITLE = "subtitle"
        const val EXTRA_PROGRESS = "progress"

        @Volatile
        var isRunning: Boolean = false
            private set

        fun startOrUpdate(ctx: Context, downloadId: String, title: String, subtitle: String, progress: Int) {
            val appCtx = ctx.applicationContext
            val intent = Intent(appCtx, DownloadService::class.java).apply {
                action = ACTION_UPDATE
                putExtra(EXTRA_DOWNLOAD_ID, downloadId)
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_SUBTITLE, subtitle)
                putExtra(EXTRA_PROGRESS, progress)
            }
            runCatching { ContextCompat.startForegroundService(appCtx, intent) }
        }

        fun stop(ctx: Context) {
            if (!isRunning) return
            val appCtx = ctx.applicationContext
            val intent = Intent(appCtx, DownloadService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { appCtx.startService(intent) }
        }
    }
}

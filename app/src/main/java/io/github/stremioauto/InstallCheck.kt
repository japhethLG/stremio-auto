package io.github.stremioauto

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import io.github.stremioauto.data.Settings

/**
 * Play Store installer verification adapted from yt-auto (MIT, Evandro Begati).
 * Android Auto hides navigation apps whose recorded installer is not com.android.vending.
 */
object InstallCheck {
    const val KING_PACKAGE = "com.example.kinginstaller"
    const val KING_RELEASES = "https://github.com/fcaronte/KingInstaller/releases"
    const val PLAY_STORE_PACKAGE = "com.android.vending"
    const val ANDROID_AUTO_PACKAGE = "com.google.android.projection.gearhead"

    enum class KingAction { OPEN, DOWNLOAD }

    fun installWarning(installer: String?, updatedAt: Long, ignoredAt: Long): Boolean =
        installer != PLAY_STORE_PACKAGE && ignoredAt != updatedAt

    fun kingAction(kingInstalled: Boolean): KingAction =
        if (kingInstalled) KingAction.OPEN else KingAction.DOWNLOAD

    fun notifyInstall(clientPackage: String, warning: Boolean): Boolean =
        warning && clientPackage == ANDROID_AUTO_PACKAGE

    fun notifyOnSession(warning: Boolean): Boolean = warning

    fun notifyDue(nowMs: Long, lastMs: Long): Boolean = nowMs - lastMs >= 600_000L

    private var lastNotifiedAt: Long = Long.MIN_VALUE / 2

    fun isKingInstalled(ctx: Context): Boolean =
        ctx.packageManager.getLaunchIntentForPackage(KING_PACKAGE) != null

    fun installedAt(ctx: Context): Long =
        runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).lastUpdateTime }.getOrDefault(0L)

    fun installerPackage(ctx: Context): String? = runCatching {
        if (Build.VERSION.SDK_INT >= 30) {
            ctx.packageManager.getInstallSourceInfo(ctx.packageName).installingPackageName
        } else {
            @Suppress("DEPRECATION")
            ctx.packageManager.getInstallerPackageName(ctx.packageName)
        }
    }.getOrNull()

    fun shouldWarnNow(ctx: Context, settings: Settings = Settings(ctx)): Boolean =
        installWarning(installerPackage(ctx), installedAt(ctx), settings.installIgnoredAt)

    fun notifyWrongInstall(ctx: Context) {
        val now = SystemClock.uptimeMillis()
        if (!notifyDue(now, lastNotifiedAt)) return
        lastNotifiedAt = now
        val kingInstalled = isKingInstalled(ctx)
        val title = if (kingInstalled) {
            "Stremio Auto isn't registered as from Play Store"
        } else {
            "Reinstall with KingInstaller"
        }
        val text = if (kingInstalled) {
            "Android Auto may hide the video screen. Reinstall via KingInstaller using Shizuku or Root, or enable Unknown sources in Android Auto."
        } else {
            "Android Auto hides sideloaded video apps. Install via KingInstaller or enable Unknown sources in Android Auto."
        }
        runCatching {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel("install", "Install check", NotificationManager.IMPORTANCE_HIGH),
            )
            val open = PendingIntent.getActivity(
                ctx,
                0,
                Intent(ctx, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            nm.notify(
                101,
                Notification.Builder(ctx, "install")
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setStyle(Notification.BigTextStyle().bigText(text))
                    .setContentIntent(open)
                    .setAutoCancel(true)
                    .build(),
            )
        }
    }
}

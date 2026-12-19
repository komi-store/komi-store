package zed.rainxch.core.data.services

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import co.touchlab.kermit.Logger
import zed.rainxch.core.domain.model.installation.InstalledApp

// Shared notification feed for discovered updates. UpdateCheckWorker and AutoUpdateWorker's
// silent-backend fallback must use the exact same id/channel/structure so they replace each other
// instead of leaving duplicate "updates available" cards.
internal object UpdateNotificationHelper {
    const val NOTIFICATION_ID = 1001
    const val UPDATES_CHANNEL_ID = "app_updates"

    @SuppressLint("MissingPermission")
    @Suppress("ReturnCount")
    fun showUpdatesAvailable(
        context: Context,
        appsWithUpdates: List<InstalledApp>,
        tag: String,
    ): Boolean {
        if (appsWithUpdates.isEmpty()) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted =
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS,
                ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                Logger.w { "$tag: POST_NOTIFICATIONS permission not granted, skipping notification" }
                return false
            }
        }

        val title =
            if (appsWithUpdates.size == 1) {
                "${appsWithUpdates.first().appName} update available"
            } else {
                "${appsWithUpdates.size} app updates available"
            }
        val text =
            if (appsWithUpdates.size == 1) {
                val app = appsWithUpdates.first()
                "${app.installedVersion} → ${app.latestVersion}"
            } else {
                appsWithUpdates.joinToString(", ") { it.appName }
            }
        val launchIntent =
            context.packageManager
                .getLaunchIntentForPackage(context.packageName)
                ?.apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                }
        val pendingIntent =
            launchIntent?.let {
                PendingIntent.getActivity(
                    context,
                    0,
                    it,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            }
        val notification =
            NotificationCompat
                .Builder(context, UPDATES_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(title)
                .setContentText(text)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .build()

        NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
        Logger.i { "$tag: Showed notification for ${appsWithUpdates.size} updates" }
        return true
    }
}

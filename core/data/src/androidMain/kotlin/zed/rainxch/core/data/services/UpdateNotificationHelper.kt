package zed.rainxch.core.data.services

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.PendingIntentCompat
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
        if (!context.canPostNotificationsCompat()) {
            Logger.w { "$tag: Notifications not permitted, skipping notification" }
            return false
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
                "${app.installedVersion} to ${app.latestVersion}"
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
                PendingIntentCompat.getActivity(
                    context,
                    0,
                    it,
                    PendingIntent.FLAG_UPDATE_CURRENT,
                    false,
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

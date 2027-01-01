package zed.rainxch.core.data.services

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.PendingIntentCompat
import androidx.core.net.toUri
import zed.rainxch.core.domain.system.PendingInstallNotice
import zed.rainxch.core.domain.system.PendingInstallNotifier

class AndroidPendingInstallNotifier(
    private val context: Context,
) : PendingInstallNotifier {
    @SuppressLint("MissingPermission")
    override fun notifyPending(notice: PendingInstallNotice) {
        if (!hasNotificationPermission()) return

        val safeOwner = sanitizeForUri(notice.repoOwner)
        val safeRepo = sanitizeForUri(notice.repoName)
        // Links to a repo only reach GitHub, so an app from another forge opens in the Library.
        val uri =
            if (notice.sourceHost == null && safeOwner.isNotEmpty() && safeRepo.isNotEmpty()) {
                "githubstore://repo/$safeOwner/$safeRepo"
            } else {
                FALLBACK_URI
            }
        val deepLinkIntent =
            context.packageManager
                .getLaunchIntentForPackage(context.packageName)
                ?.apply {
                    action = Intent.ACTION_VIEW
                    data = uri.toUri()
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                } ?: return
        val pendingIntent =
            PendingIntentCompat.getActivity(
                context,
                notice.packageName.hashCode(),
                deepLinkIntent,
                PendingIntent.FLAG_UPDATE_CURRENT,
                false,
            )

        val notification =
            NotificationCompat
                .Builder(context, UPDATES_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(notice.appName)
                .setContentText(notice.versionTag)
                .setSubText(SUBTEXT)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .build()

        NotificationManagerCompat
            .from(context)
            .notify(notificationIdFor(notice.packageName), notification)
    }

    override fun clearPending(packageName: String) {
        NotificationManagerCompat
            .from(context)
            .cancel(notificationIdFor(packageName))
    }

    private fun hasNotificationPermission(): Boolean = context.canPostNotificationsCompat()

    private fun notificationIdFor(packageName: String): Int = NOTIFICATION_ID_BASE + (packageName.hashCode() and 0x00FFFFFF)

    private fun sanitizeForUri(input: String): String {
        if (input.isBlank()) return ""
        return input.filter { ch ->
            ch.isLetterOrDigit() || ch == '-' || ch == '.' || ch == '_'
        }
    }

    private companion object {
        const val UPDATES_CHANNEL_ID = "app_updates"
        const val FALLBACK_URI = "githubstore://apps"
        const val SUBTEXT = "Ready to install"

        const val NOTIFICATION_ID_BASE = 2000
    }
}

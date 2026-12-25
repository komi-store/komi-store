@file:Suppress("LongParameterList")

package zed.rainxch.core.data.services

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.ServiceCompat
import co.touchlab.kermit.Logger
import org.koin.core.component.KoinComponent

class DownloadForegroundService :
    Service(),
    KoinComponent {
    @Volatile
    private var detachNotificationOnStop = false

    override fun onBind(intent: Intent?): IBinder? = null

    @Suppress("DEPRECATION")
    override fun onTimeout(startId: Int) {
        handleQuotaTimeout(startId)
    }

    override fun onTimeout(
        startId: Int,
        fgsType: Int,
    ) {
        handleQuotaTimeout(startId)
    }

    private fun handleQuotaTimeout(startId: Int) {
        Logger.w {
            "DownloadForegroundService: dataSync time limit reached, stopping the guard " +
                "(the download continues with its plain notification)"
        }
        detachNotificationOnStop = true
        val _ = runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_DETACH) }
        notifyQuotaExhausted()
        val _ = runCatching { stopSelf(startId) }
    }

    private fun notifyQuotaExhausted() {
        val _ =
            runCatching {
                getKoin().getOrNull<DownloadForegroundController>()?.onForegroundQuotaExhausted()
            }
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        if (detachNotificationOnStop || intent == null) {
            val _ = runCatching { stopSelf(startId) }
            return START_NOT_STICKY
        }

        val notificationId =
            intent.getIntExtra(EXTRA_NOTIFICATION_ID, DownloadNotificationFactory.FOREGROUND_NOTIFICATION_ID)
        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { appLabel() }
        val text = intent.getStringExtra(EXTRA_TEXT).orEmpty()
        val percent = intent.getIntExtra(EXTRA_PERCENT, NO_PERCENT).takeIf { it != NO_PERCENT }
        val cancelPackageName = intent.getStringExtra(EXTRA_CANCEL_PACKAGE)

        // A throw here kills the app: the platform launched us with startForegroundService and
        // treats an unanswered dataSync timeout as fatal. The notification build is guarded too,
        // since creating PendingIntents is what is likeliest to throw.
        val started =
            runCatching {
                val notification =
                    DownloadNotificationFactory.buildNotification(
                        context = this,
                        title = title,
                        text = text,
                        percent = percent,
                        cancelPackageName = cancelPackageName,
                    )
                ServiceCompat.startForeground(this, notificationId, notification, FOREGROUND_SERVICE_TYPE)
            }
        if (started.isFailure) {
            Logger.w(started.exceptionOrNull()) {
                "DownloadForegroundService: startForeground failed, stopping the guard " +
                    "(the download continues with its plain notification)"
            }
            detachNotificationOnStop = true
            notifyQuotaExhausted()
            val _ = runCatching { stopSelf(startId) }
        }

        return START_NOT_STICKY
    }

    override fun onDestroy() {
        val flag =
            if (detachNotificationOnStop) {
                ServiceCompat.STOP_FOREGROUND_DETACH
            } else {
                ServiceCompat.STOP_FOREGROUND_REMOVE
            }
        val _ = runCatching { ServiceCompat.stopForeground(this, flag) }
        super.onDestroy()
    }

    private fun appLabel(): String =
        runCatching { applicationInfo.loadLabel(packageManager).toString() }
            .getOrNull()
            .orEmpty()
            .ifBlank { packageName }

    companion object {
        private const val NO_PERCENT = -1
        private const val EXTRA_NOTIFICATION_ID = "zed.rainxch.githubstore.extra.FGS_NOTIFICATION_ID"
        private const val EXTRA_TITLE = "zed.rainxch.githubstore.extra.FGS_TITLE"
        private const val EXTRA_TEXT = "zed.rainxch.githubstore.extra.FGS_TEXT"
        private const val EXTRA_PERCENT = "zed.rainxch.githubstore.extra.FGS_PERCENT"
        private const val EXTRA_CANCEL_PACKAGE = "zed.rainxch.githubstore.extra.FGS_CANCEL_PACKAGE"

        private val FOREGROUND_SERVICE_TYPE: Int =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            } else {
                0
            }

        fun startIntent(
            context: Context,
            notificationId: Int,
            title: String,
            text: String,
            percent: Int?,
            cancelPackageName: String?,
        ): Intent =
            Intent(context, DownloadForegroundService::class.java).apply {
                putExtra(EXTRA_NOTIFICATION_ID, notificationId)
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_TEXT, text)
                putExtra(EXTRA_PERCENT, percent ?: NO_PERCENT)
                putExtra(EXTRA_CANCEL_PACKAGE, cancelPackageName)
            }
    }
}

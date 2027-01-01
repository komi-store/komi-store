package zed.rainxch.core.data.services

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import co.touchlab.kermit.Logger
import kotlinx.coroutines.flow.first
import java.util.concurrent.TimeUnit

object UpdateScheduler {
    private const val DEFAULT_INTERVAL_HOURS = 12L

    fun schedule(
        context: Context,
        intervalHours: Long = DEFAULT_INTERVAL_HOURS,
    ) = reschedule(context, intervalHours)

    fun reschedule(
        context: Context,
        intervalHours: Long,
    ) {
        val constraints =
            Constraints
                .Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

        val request =
            PeriodicWorkRequestBuilder<UpdateCheckWorker>(
                repeatInterval = intervalHours,
                repeatIntervalTimeUnit = TimeUnit.HOURS,
            ).setConstraints(constraints)
                .setBackoffCriteria(
                    BackoffPolicy.EXPONENTIAL,
                    30,
                    TimeUnit.MINUTES,
                ).build()

        WorkManager
            .getInstance(context)
            .enqueueUniquePeriodicWork(
                uniqueWorkName = UpdateCheckWorker.WORK_NAME,
                existingPeriodicWorkPolicy = ExistingPeriodicWorkPolicy.UPDATE,
                request = request,
            )

        Logger.i { "UpdateScheduler: Rescheduled periodic update check to every ${intervalHours}h" }
    }

    fun scheduleAutoUpdate(
        context: Context,
        allowMetered: Boolean = false,
    ) = enqueueAutoUpdate(context, allowMetered, ExistingWorkPolicy.KEEP)

    // The network rule is part of the queued work, so a changed switch reaches it only by queueing it again.
    suspend fun applyAutoUpdateNetworkRule(
        context: Context,
        allowMetered: Boolean,
    ) {
        val isAffected =
            WorkManager
                .getInstance(context)
                .getWorkInfosForUniqueWorkFlow(AutoUpdateWorker.WORK_NAME)
                .first()
                .any { it.state == WorkInfo.State.ENQUEUED || (it.state == WorkInfo.State.RUNNING && !allowMetered) }
        if (isAffected) enqueueAutoUpdate(context, allowMetered, ExistingWorkPolicy.REPLACE)
    }

    private fun enqueueAutoUpdate(
        context: Context,
        allowMetered: Boolean,
        policy: ExistingWorkPolicy,
    ) {
        val networkType = if (allowMetered) NetworkType.CONNECTED else NetworkType.UNMETERED
        val constraints =
            Constraints
                .Builder()
                .setRequiredNetworkType(networkType)
                .build()

        val request =
            OneTimeWorkRequestBuilder<AutoUpdateWorker>()
                .setConstraints(constraints)
                .setBackoffCriteria(
                    BackoffPolicy.EXPONENTIAL,
                    15,
                    TimeUnit.MINUTES,
                ).build()

        WorkManager
            .getInstance(context)
            .enqueueUniqueWork(
                AutoUpdateWorker.WORK_NAME,
                policy,
                request,
            )

        Logger.i { "UpdateScheduler: Scheduled auto-update worker (networkType=$networkType)" }
    }

    fun cancel(context: Context) {
        WorkManager
            .getInstance(context)
            .cancelUniqueWork(UpdateCheckWorker.WORK_NAME)
        WorkManager
            .getInstance(context)
            .cancelUniqueWork(AutoUpdateWorker.WORK_NAME)
        Logger.i { "UpdateScheduler: Cancelled all update work" }
    }
}

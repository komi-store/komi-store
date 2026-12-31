package zed.rainxch.core.data.services

import android.content.Context
import androidx.work.Configuration
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import kotlinx.coroutines.runBlocking
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
class UpdateSchedulerPolicyTest {
    private val context: Context
        get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        val config =
            Configuration
                .Builder()
                .setExecutor(SynchronousExecutor())
                .build()
        WorkManagerTestInitHelper.initializeTestWorkManager(context, config)
    }

    @Test
    fun existingUnfinishedAutoUpdateChainIsNotAppended() {
        UpdateScheduler.scheduleAutoUpdate(context)
        val workManager = WorkManager.getInstance(context)
        val first = workManager.getWorkInfosForUniqueWork(AutoUpdateWorker.WORK_NAME).get()
        assertEquals(1, first.size)
        assertEquals(WorkInfo.State.ENQUEUED, first.single().state)

        UpdateScheduler.scheduleAutoUpdate(context)

        val second = workManager.getWorkInfosForUniqueWork(AutoUpdateWorker.WORK_NAME).get()
        assertEquals(1, second.size, "ExistingWorkPolicy.KEEP must not append a second auto-update worker")
        assertEquals(WorkInfo.State.ENQUEUED, second.single().state)
    }

    @Test
    fun changingTheMobileDataSwitchReachesQueuedWork() {
        UpdateScheduler.scheduleAutoUpdate(context, allowMetered = false)

        runBlocking { UpdateScheduler.applyAutoUpdateNetworkRule(context, allowMetered = true) }

        val queued =
            WorkManager
                .getInstance(context)
                .getWorkInfosForUniqueWork(AutoUpdateWorker.WORK_NAME)
                .get()
                .single { it.state == WorkInfo.State.ENQUEUED }
        assertEquals(NetworkType.CONNECTED, queued.constraints.requiredNetworkType)
    }

    @Test
    fun changingTheMobileDataSwitchQueuesNothingNew() {
        runBlocking { UpdateScheduler.applyAutoUpdateNetworkRule(context, allowMetered = true) }

        val infos = WorkManager.getInstance(context).getWorkInfosForUniqueWork(AutoUpdateWorker.WORK_NAME).get()
        assertTrue(infos.isEmpty())
    }

    @Test
    fun newAutoUpdateChainCanStartAfterThePreviousOneFinished() {
        UpdateScheduler.scheduleAutoUpdate(context)
        val workManager = WorkManager.getInstance(context)
        workManager.cancelUniqueWork(AutoUpdateWorker.WORK_NAME).result.get()
        val cancelled = workManager.getWorkInfosForUniqueWork(AutoUpdateWorker.WORK_NAME).get()
        assertTrue(cancelled.isNotEmpty())
        assertTrue(cancelled.all { it.state == WorkInfo.State.CANCELLED })

        UpdateScheduler.scheduleAutoUpdate(context)

        val next = workManager.getWorkInfosForUniqueWork(AutoUpdateWorker.WORK_NAME).get()
        assertEquals(1, next.count { it.state == WorkInfo.State.ENQUEUED })
    }
}

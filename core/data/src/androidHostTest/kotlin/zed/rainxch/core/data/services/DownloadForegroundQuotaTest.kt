package zed.rainxch.core.data.services

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import zed.rainxch.core.domain.system.DownloadStage
import zed.rainxch.core.domain.system.InstallPolicy
import zed.rainxch.core.domain.system.OrchestratedDownload
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Suppress("MagicNumber")
class DownloadForegroundQuotaTest {
    private val context: Context
        get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        stopKoin()
        shadowOf(context as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    @After
    fun tearDown() {
        stopKoin()
    }

    @Test
    fun timeoutDetachesNotificationMarksControllerDegradedAndGuardsLateCommands() {
        val controller = DownloadForegroundController(context)
        startKoin {
            modules(
                module {
                    single { controller }
                },
            )
        }
        val active = listOf(sampleDownload("com.example.large"))
        controller.ensureRunning(active)
        val startedIntent = shadowOf(context as Application).nextStartedService
        assertNotNull(startedIntent)

        val notificationId = DownloadNotificationFactory.notificationIdFor("com.example.large")
        val notificationManager = context.getSystemService(NotificationManager::class.java)
        notificationManager.notify(
            notificationId,
            Notification.Builder(context, DownloadNotificationFactory.DOWNLOADS_CHANNEL_ID).build(),
        )

        val serviceController = Robolectric.buildService(DownloadForegroundService::class.java, startedIntent)
        val service = serviceController.create().startCommand(0, 1).get()
        val shadowService = shadowOf(service)
        assertEquals(notificationId, shadowService.lastForegroundNotificationId)

        service.onTimeout(1, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

        assertTrue(shadowService.isForegroundStopped)
        assertFalse(shadowService.notificationShouldRemoved, "timeout must detach without removing notification")
        assertTrue(controller.isDegraded)
        assertNull(controller.activeForegroundPackage)

        // Late queued onStartCommand must bail out without re-entering foreground.
        service.onStartCommand(startedIntent, 0, 2)
        assertTrue(shadowService.isStoppedBySelf)

        // Observer ticks while degraded must not re-start the foreground service.
        controller.ensureRunning(active)
        assertNull(shadowOf(context as Application).nextStartedService)

        // Final stop must leave the detached plain notification intact and reset degraded for the next round.
        controller.stop()
        assertNotNull(shadowOf(notificationManager).getNotification(notificationId))
        assertFalse(controller.isDegraded)

        // A fresh download cycle can request FGS again once degraded resets.
        controller.ensureRunning(active)
        assertNotNull(shadowOf(context as Application).nextStartedService)
        serviceController.destroy()
    }

    @Test
    fun api34OnTimeoutOverloadAlsoDetachesAndNotifiesController() {
        val controller = DownloadForegroundController(context)
        startKoin {
            modules(
                module {
                    single { controller }
                },
            )
        }
        val intent =
            DownloadForegroundService.startIntent(
                context = context,
                notificationId = DownloadNotificationFactory.notificationIdFor("com.example.api34"),
                title = "App",
                text = "10%",
                percent = 10,
                cancelPackageName = "com.example.api34",
            )
        val serviceController = Robolectric.buildService(DownloadForegroundService::class.java, intent)
        val service = serviceController.create().startCommand(0, 1).get()

        @Suppress("DEPRECATION")
        service.onTimeout(1)

        assertTrue(shadowOf(service).isForegroundStopped)
        assertFalse(shadowOf(service).notificationShouldRemoved)
        assertTrue(controller.isDegraded)
        assertNull(controller.activeForegroundPackage)
        serviceController.destroy()
    }

    @Test
    fun aDownloadKeepsItsServiceWhenNotificationsAreNotAllowed() {
        shadowOf(context as Application).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)

        DownloadForegroundController(context).ensureRunning(listOf(sampleDownload("com.example.silent")))

        assertNotNull(shadowOf(context as Application).nextStartedService)
    }

    private fun sampleDownload(pkg: String): OrchestratedDownload =
        OrchestratedDownload(
            id = "dl-$pkg",
            packageName = pkg,
            repoOwner = "acme",
            repoName = "large",
            displayAppName = "Large App",
            assetName = "large.apk",
            assetSize = 10_000L,
            downloadUrl = "https://example.invalid/large.apk",
            releaseTag = "v1.0.0",
            filePath = null,
            installPolicy = InstallPolicy.AlwaysInstall,
            stage = DownloadStage.Downloading,
            progressPercent = 40,
            bytesDownloaded = 4_000L,
            totalBytes = 10_000L,
        )
}

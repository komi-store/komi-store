@file:Suppress("MagicNumber")

package zed.rainxch.core.data.services

import android.app.Application
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.os.Looper
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import zed.rainxch.core.domain.model.apk.ApkPackageInfo
import zed.rainxch.core.domain.system.InstallFailedException
import zed.rainxch.core.domain.system.InstallFailureReason
import zed.rainxch.core.domain.system.InstallOutcome
import zed.rainxch.core.domain.system.InstallerInfoExtractor
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@Suppress("MagicNumber", "TooManyFunctions")
class AndroidInstallerSessionTest {
    private val context: Context
        get() = RuntimeEnvironment.getApplication()

    @After
    fun tearDown() {
        PackageInstallerSessionRegistry.clearForTests()
    }

    @Test
    fun sessionParamsAndMutableCallbackIntentConfigureStoreAttributionAndFlags() {
        val installer = createInstaller("com.example.storeapp")
        val params = installer.buildSessionParams(apkSizeBytes = 2_048L, targetPackageName = "com.example.storeapp")
        val packageInstaller = context.packageManager.packageInstaller
        val sessionId = packageInstaller.createSession(params)
        val info = packageInstaller.getSessionInfo(sessionId)

        assertNotNull(info)
        assertEquals("com.example.storeapp", info.appPackageName)
        assertEquals(PackageInstaller.PACKAGE_SOURCE_STORE, info.packageSource)

        val pendingIntent = installer.buildCallbackPendingIntent(sessionId = sessionId)
        val shadowPending = shadowOf(pendingIntent)
        assertTrue(shadowPending.isBroadcast)
        assertEquals(sessionId, shadowPending.requestCode)
        assertTrue(
            shadowPending.flags and PendingIntent.FLAG_MUTABLE != 0,
            "PackageInstaller status callback PendingIntent must be mutable",
        )
        assertEquals(PackageInstallerSessionReceiver.ACTION_SESSION_INSTALL_RESULT, shadowPending.savedIntent.action)
        assertEquals(
            PackageInstallerSessionReceiver::class.java.name,
            shadowPending.savedIntent.component?.className,
        )

        packageInstaller.abandonSession(sessionId)
    }

    @Test
    fun installReturnsCompletedOnStatusSuccessAndClearsRegistry() =
        runBlocking<Unit> {
            shadowOf(context.packageManager).setCanRequestPackageInstalls(true)
            val apk = tempApk("silent-success.apk")
            val installer = createInstaller("com.example.silent")

            val installJob = async { installer.install(apk.absolutePath, "apk", allowUserActionPrompt = false) }
            val sessionId = awaitTrackedSessionId("com.example.silent")

            deliverSessionBroadcast(
                Intent(PackageInstallerSessionReceiver.ACTION_SESSION_INSTALL_RESULT)
                    .putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_SUCCESS)
                    .putExtra(PackageInstaller.EXTRA_SESSION_ID, sessionId)
                    .putExtra(PackageInstaller.EXTRA_PACKAGE_NAME, "com.example.silent"),
            )

            val outcome = withTimeout(3_000L) { installJob.await() }
            assertEquals(InstallOutcome.COMPLETED, outcome)
            assertFalse(PackageInstallerSessionRegistry.isTracked(sessionId))
        }

    @Test
    fun foregroundPendingUserActionLaunchesConfirmationAndKeepsSessionTracked() =
        runBlocking<Unit> {
            shadowOf(context.packageManager).setCanRequestPackageInstalls(true)
            val apk = tempApk("fg-confirm.apk")
            val installer = createInstaller("com.example.fg")

            val installJob = async { installer.install(apk.absolutePath, "apk", allowUserActionPrompt = true) }
            val sessionId = awaitTrackedSessionId("com.example.fg")
            val confirmIntent = Intent("android.content.pm.action.CONFIRM_INSTALL")

            deliverSessionBroadcast(
                Intent(PackageInstallerSessionReceiver.ACTION_SESSION_INSTALL_RESULT)
                    .putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_PENDING_USER_ACTION)
                    .putExtra(PackageInstaller.EXTRA_SESSION_ID, sessionId)
                    .putExtra(PackageInstaller.EXTRA_PACKAGE_NAME, "com.example.fg")
                    .putExtra(Intent.EXTRA_INTENT, confirmIntent),
            )

            val outcome = withTimeout(3_000L) { installJob.await() }
            assertEquals(InstallOutcome.DELEGATED_TO_SYSTEM, outcome)
            val launched = shadowOf(context as Application).nextStartedActivity
            assertNotNull(launched)
            assertEquals("android.content.pm.action.CONFIRM_INSTALL", launched.action)
            assertTrue(launched.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
            assertTrue(
                PackageInstallerSessionRegistry.isTracked(sessionId),
                "session must stay tracked after confirmation prompt to observe terminal result",
            )
            assertTrue(installer.hasActiveInstallSession("com.example.fg"))
        }

    @Test
    fun reinstallAbandonsPreviousPendingSessionForSamePackage() =
        runBlocking<Unit> {
            shadowOf(context.packageManager).setCanRequestPackageInstalls(true)
            val apk = tempApk("reinstall.apk")
            val installer = createInstaller("com.example.reinstall")
            val packageInstaller = context.packageManager.packageInstaller

            val staleId =
                packageInstaller.createSession(
                    installer.buildSessionParams(apk.length(), "com.example.reinstall"),
                )
            PackageInstallerSessionRegistry.register(staleId, "com.example.reinstall")
            assertNotNull(packageInstaller.getSessionInfo(staleId))

            val installJob = async { installer.install(apk.absolutePath, "apk", allowUserActionPrompt = false) }
            val newId =
                withTimeout(3_000L) {
                    while (true) {
                        val active =
                            PackageInstallerSessionRegistry
                                .activeSessionIds()
                                .firstOrNull { id ->
                                    id != staleId &&
                                        PackageInstallerSessionRegistry.get(id)?.packageName == "com.example.reinstall"
                                }
                        if (active != null) return@withTimeout active
                        delay(10L)
                    }
                    error("unreachable")
                }

            assertNotEquals(staleId, newId)
            assertNull(packageInstaller.getSessionInfo(staleId), "stale session for same package must be abandoned")
            assertFalse(PackageInstallerSessionRegistry.isTracked(staleId))
            assertTrue(PackageInstallerSessionRegistry.isAbandoned(staleId), "its late result must not touch the new install")
            assertFalse(PackageInstallerSessionRegistry.isAbandoned(newId))

            deliverSessionBroadcast(
                Intent(PackageInstallerSessionReceiver.ACTION_SESSION_INSTALL_RESULT)
                    .putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_SUCCESS)
                    .putExtra(PackageInstaller.EXTRA_SESSION_ID, newId)
                    .putExtra(PackageInstaller.EXTRA_PACKAGE_NAME, "com.example.reinstall"),
            )

            assertEquals(InstallOutcome.COMPLETED, withTimeout(3_000L) { installJob.await() })
        }

    @Test
    fun missingSessionAfterTimeoutFallsBackToLastUpdateTimeCompleted() =
        runBlocking<Unit> {
            shadowOf(context.packageManager).setCanRequestPackageInstalls(true)
            val apk = tempApk("timeout-completed.apk")
            val installer = createTestInstaller(context, "com.example.missed", timeoutMs = 250L)
            val packageInstaller = context.packageManager.packageInstaller

            val installJob = async { installer.install(apk.absolutePath, "apk", allowUserActionPrompt = false) }
            val sessionId = awaitTrackedSessionId("com.example.missed")
            val createdAt = requireNotNull(PackageInstallerSessionRegistry.get(sessionId)).createdAtMs

            // Simulate ROM installing the APK and tearing down the session without delivering the broadcast.
            packageInstaller.abandonSession(sessionId)
            val installedInfo =
                PackageInfo().apply {
                    packageName = "com.example.missed"
                    lastUpdateTime = createdAt + 50L
                }
            shadowOf(context.packageManager).installPackage(installedInfo)

            val outcome = withTimeout(3_000L) { installJob.await() }
            assertEquals(InstallOutcome.COMPLETED, outcome)
            assertFalse(PackageInstallerSessionRegistry.isTracked(sessionId))
        }

    @Test
    fun backgroundPendingUserActionAbandonsSessionWithoutLaunchingActivity() =
        runBlocking<Unit> {
            shadowOf(context.packageManager).setCanRequestPackageInstalls(true)
            val apk = tempApk("bg-pending.apk")
            val installer = createInstaller("com.example.bg")
            val packageInstaller = context.packageManager.packageInstaller

            val installJob = async { installer.install(apk.absolutePath, "apk", allowUserActionPrompt = false) }
            val sessionId = awaitTrackedSessionId("com.example.bg")
            val confirmIntent = Intent("android.content.pm.action.CONFIRM_INSTALL")

            deliverSessionBroadcast(
                Intent(PackageInstallerSessionReceiver.ACTION_SESSION_INSTALL_RESULT)
                    .putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_PENDING_USER_ACTION)
                    .putExtra(PackageInstaller.EXTRA_SESSION_ID, sessionId)
                    .putExtra(PackageInstaller.EXTRA_PACKAGE_NAME, "com.example.bg")
                    .putExtra(Intent.EXTRA_INTENT, confirmIntent),
            )

            val outcome = withTimeout(3_000L) { installJob.await() }
            assertEquals(InstallOutcome.USER_ACTION_REQUIRED, outcome)
            assertNull(
                shadowOf(context as Application).nextStartedActivity,
                "background auto-update must never launch a confirmation Activity",
            )
            assertNull(
                packageInstaller.getSessionInfo(sessionId),
                "background pending session must be abandoned to avoid leaking active session quota",
            )
            assertFalse(PackageInstallerSessionRegistry.isTracked(sessionId))
        }

    @Test
    fun backgroundWithoutUnknownSourcesPermissionReturnsUserActionRequiredWithoutPrompt() =
        runBlocking<Unit> {
            shadowOf(context.packageManager).setCanRequestPackageInstalls(false)
            val apk = tempApk("bg-noperm.apk")
            val installer = createInstaller("com.example.noperm")

            val outcome = installer.install(apk.absolutePath, "apk", allowUserActionPrompt = false)

            assertEquals(InstallOutcome.USER_ACTION_REQUIRED, outcome)
            assertNull(shadowOf(context as Application).nextStartedActivity)
            assertTrue(
                context.packageManager.packageInstaller.allSessions
                    .isEmpty(),
            )
        }

    @Test
    fun statusFailureThrowsAndClearsRegistry() =
        runBlocking<Unit> {
            shadowOf(context.packageManager).setCanRequestPackageInstalls(true)
            val apk = tempApk("fail.apk")
            val installer = createInstaller("com.example.fail")

            supervisorScope {
                val installJob = async { installer.install(apk.absolutePath, "apk", allowUserActionPrompt = false) }
                val sessionId = awaitTrackedSessionId("com.example.fail")

                deliverSessionBroadcast(
                    Intent(PackageInstallerSessionReceiver.ACTION_SESSION_INSTALL_RESULT)
                        .putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE_STORAGE)
                        .putExtra(PackageInstaller.EXTRA_STATUS_MESSAGE, "no space")
                        .putExtra(PackageInstaller.EXTRA_SESSION_ID, sessionId),
                )

                val error = assertFailsWith<InstallFailedException> { withTimeout(3_000L) { installJob.await() } }
                assertEquals(InstallFailureReason.STORAGE, error.reason)
                assertTrue(error.message.orEmpty().contains("no space"))
                assertFalse(PackageInstallerSessionRegistry.isTracked(sessionId))
            }
        }

    private fun createInstaller(packageName: String): AndroidInstaller = createTestInstaller(context, packageName)

    private fun tempApk(name: String): File = createTempApk(context, name)

    private fun deliverSessionBroadcast(intent: Intent) {
        PackageInstallerSessionReceiver().onReceive(context, intent)
        shadowOf(Looper.getMainLooper()).idle()
    }
}

private fun createTestInstaller(
    context: Context,
    packageName: String,
    timeoutMs: Long = 5_000L,
): AndroidInstaller =
    AndroidInstaller(
        context = context,
        installerInfoExtractor =
            object : InstallerInfoExtractor {
                override suspend fun extractPackageInfo(filePath: String): ApkPackageInfo =
                    ApkPackageInfo(
                        packageName = packageName,
                        versionName = "2.0.0",
                        versionCode = 200L,
                        appName = "Sample",
                        signingFingerprint = "AA:BB",
                    )
            },
        sessionCallbackTimeoutMs = timeoutMs,
    )

private fun createTempApk(
    context: Context,
    name: String,
): File =
    File(context.cacheDir, name).apply {
        parentFile?.mkdirs()
        writeBytes("fake-apk-payload".toByteArray())
    }

private suspend fun awaitTrackedSessionId(packageName: String): Int =
    withTimeout(3_000L) {
        while (true) {
            val match =
                PackageInstallerSessionRegistry
                    .activeSessionIds()
                    .firstOrNull { id -> PackageInstallerSessionRegistry.get(id)?.packageName == packageName }
            if (match != null) return@withTimeout match
            delay(10L)
        }
        error("unreachable")
    }

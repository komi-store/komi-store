package zed.rainxch.core.data.services

import android.app.Application
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Looper
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import zed.rainxch.core.domain.model.apk.ApkPackageInfo
import zed.rainxch.core.domain.system.InstallOutcome
import zed.rainxch.core.domain.system.InstallerInfoExtractor
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@Suppress("MagicNumber")
class AndroidInstallerSessionTest {
    private val context: Context
        get() = RuntimeEnvironment.getApplication()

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

        val action = "${AndroidInstaller.ACTION_SESSION_INSTALL_PREFIX}.unit"
        val pendingIntent = installer.buildCallbackPendingIntent(sessionId = sessionId, callbackAction = action)
        val shadowPending = shadowOf(pendingIntent)
        assertTrue(shadowPending.isBroadcast)
        assertEquals(sessionId, shadowPending.requestCode)
        assertTrue(
            shadowPending.flags and PendingIntent.FLAG_MUTABLE != 0,
            "PackageInstaller status callback PendingIntent must be mutable",
        )
        assertEquals(action, shadowPending.savedIntent.action)
        assertEquals(context.packageName, shadowPending.savedIntent.`package`)

        packageInstaller.abandonSession(sessionId)
    }

    @Test
    fun installReturnsCompletedOnStatusSuccessAndUnregistersReceiver() =
        runBlocking<Unit> {
            shadowOf(context.packageManager).setCanRequestPackageInstalls(true)
            val apk = tempApk("silent-success.apk")
            val installer = createInstaller("com.example.silent")

            val installJob = async { installer.install(apk.absolutePath, "apk", allowUserActionPrompt = false) }
            val action = awaitSessionReceiverAction()
            val sessionId =
                context.packageManager.packageInstaller.allSessions
                    .last()
                    .sessionId

            context.sendBroadcast(
                Intent(action)
                    .setPackage(context.packageName)
                    .putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_SUCCESS)
                    .putExtra(PackageInstaller.EXTRA_SESSION_ID, sessionId),
            )
            shadowOf(Looper.getMainLooper()).idle()

            val outcome = withTimeout(3_000L) { installJob.await() }
            assertEquals(InstallOutcome.COMPLETED, outcome)
            assertTrue(sessionReceivers().isEmpty(), "dynamic session receiver must be unregistered after completion")
        }

    @Test
    fun foregroundPendingUserActionLaunchesConfirmationAndReturnsDelegated() =
        runBlocking<Unit> {
            shadowOf(context.packageManager).setCanRequestPackageInstalls(true)
            val apk = tempApk("fg-confirm.apk")
            val installer = createInstaller("com.example.fg")

            val installJob = async { installer.install(apk.absolutePath, "apk", allowUserActionPrompt = true) }
            val action = awaitSessionReceiverAction()
            val sessionId =
                context.packageManager.packageInstaller.allSessions
                    .last()
                    .sessionId
            val confirmIntent = Intent("android.content.pm.action.CONFIRM_INSTALL")

            context.sendBroadcast(
                Intent(action)
                    .setPackage(context.packageName)
                    .putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_PENDING_USER_ACTION)
                    .putExtra(PackageInstaller.EXTRA_SESSION_ID, sessionId)
                    .putExtra(Intent.EXTRA_INTENT, confirmIntent),
            )
            shadowOf(Looper.getMainLooper()).idle()

            val outcome = withTimeout(3_000L) { installJob.await() }
            assertEquals(InstallOutcome.DELEGATED_TO_SYSTEM, outcome)
            val launched = shadowOf(context as Application).nextStartedActivity
            assertNotNull(launched)
            assertEquals("android.content.pm.action.CONFIRM_INSTALL", launched.action)
            assertTrue(launched.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
            assertTrue(sessionReceivers().isEmpty())
        }

    @Test
    fun backgroundPendingUserActionAbandonsSessionWithoutLaunchingActivity() =
        runBlocking<Unit> {
            shadowOf(context.packageManager).setCanRequestPackageInstalls(true)
            val apk = tempApk("bg-pending.apk")
            val installer = createInstaller("com.example.bg")
            val packageInstaller = context.packageManager.packageInstaller
            // Create a live session whose id is passed via EXTRA_SESSION_ID so we prove abandonSession() ran.
            val livePendingSessionId =
                packageInstaller.createSession(
                    installer.buildSessionParams(apk.length(), "com.example.bg"),
                )
            assertNotNull(packageInstaller.getSessionInfo(livePendingSessionId))

            val installJob = async { installer.install(apk.absolutePath, "apk", allowUserActionPrompt = false) }
            val action = awaitSessionReceiverAction()
            val confirmIntent = Intent("android.content.pm.action.CONFIRM_INSTALL")

            context.sendBroadcast(
                Intent(action)
                    .setPackage(context.packageName)
                    .putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_PENDING_USER_ACTION)
                    .putExtra(PackageInstaller.EXTRA_SESSION_ID, livePendingSessionId)
                    .putExtra(Intent.EXTRA_INTENT, confirmIntent),
            )
            shadowOf(Looper.getMainLooper()).idle()

            val outcome = withTimeout(3_000L) { installJob.await() }
            assertEquals(InstallOutcome.USER_ACTION_REQUIRED, outcome)
            assertNull(
                shadowOf(context as Application).nextStartedActivity,
                "background auto-update must never launch a confirmation Activity",
            )
            assertNull(
                packageInstaller.getSessionInfo(livePendingSessionId),
                "background pending session must be abandoned to avoid leaking active session quota",
            )
            assertTrue(sessionReceivers().isEmpty())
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
    fun statusFailureThrowsAndUnregistersReceiver() =
        runBlocking<Unit> {
            shadowOf(context.packageManager).setCanRequestPackageInstalls(true)
            val apk = tempApk("fail.apk")
            val installer = createInstaller("com.example.fail")

            supervisorScope {
                val installJob = async { installer.install(apk.absolutePath, "apk", allowUserActionPrompt = false) }
                val action = awaitSessionReceiverAction()
                val sessionId =
                    context.packageManager.packageInstaller.allSessions
                        .last()
                        .sessionId

                context.sendBroadcast(
                    Intent(action)
                        .setPackage(context.packageName)
                        .putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE_ABORTED)
                        .putExtra(PackageInstaller.EXTRA_STATUS_MESSAGE, "user cancelled")
                        .putExtra(PackageInstaller.EXTRA_SESSION_ID, sessionId),
                )
                shadowOf(Looper.getMainLooper()).idle()

                val error = assertFailsWith<IllegalStateException> { withTimeout(3_000L) { installJob.await() } }
                assertTrue(error.message.orEmpty().contains("user cancelled"))
                assertTrue(sessionReceivers().isEmpty())
            }
        }

    private fun createInstaller(packageName: String): AndroidInstaller =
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
            sessionCallbackTimeoutMs = 5_000L,
        )

    private fun tempApk(name: String): File =
        File(context.cacheDir, name).apply {
            parentFile?.mkdirs()
            writeBytes("fake-apk-payload".toByteArray())
        }

    private fun sessionReceivers() =
        shadowOf(context as Application)
            .registeredReceivers
            .filter { wrapper ->
                (0 until wrapper.intentFilter.countActions()).any { idx ->
                    wrapper.intentFilter.getAction(idx).startsWith(AndroidInstaller.ACTION_SESSION_INSTALL_PREFIX)
                }
            }

    private suspend fun awaitSessionReceiverAction(): String =
        withTimeout(3_000L) {
            while (true) {
                val match = sessionReceivers().lastOrNull()
                if (match != null) {
                    return@withTimeout match.intentFilter.getAction(0)
                }
                delay(10L)
            }
            error("unreachable")
        }
}

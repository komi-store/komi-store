@file:Suppress("MagicNumber")

package zed.rainxch.core.data.services

import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import zed.rainxch.core.data.services.AndroidInstaller.Companion.OrphanSessionCandidate
import zed.rainxch.core.domain.system.InstallFailureReason
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private const val TEST_NOW_MS = 1_000_000L
private const val RECENT_AGE_MS = 1_000L

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidInstallerSessionPolicyTest {
    private val context: Context
        get() = RuntimeEnvironment.getApplication()

    @Test
    fun onlyNonSystemThirdPartyApkHandlerUsesActionView() {
        val selfPkg = "zed.rainxch.githubstore"
        val userThirdParty =
            ActivityInfo().apply {
                packageName = "com.example.apkinstaller"
                name = "com.example.apkinstaller.InstallActivity"
                applicationInfo = ApplicationInfo().apply { flags = 0 }
            }
        val oemSystemInstaller =
            ActivityInfo().apply {
                packageName = "com.miui.packageinstaller"
                name = "com.android.packageinstaller.PackageInstallerActivity"
                applicationInfo = ApplicationInfo().apply { flags = ApplicationInfo.FLAG_SYSTEM }
            }
        val updatedSystemInstaller =
            ActivityInfo().apply {
                packageName = "com.google.android.packageinstaller"
                name = "com.android.packageinstaller.InstallStaging"
                applicationInfo = ApplicationInfo().apply { flags = ApplicationInfo.FLAG_UPDATED_SYSTEM_APP }
            }
        val resolverActivity =
            ActivityInfo().apply {
                packageName = "android"
                name = "com.android.internal.app.ResolverActivity"
                applicationInfo = ApplicationInfo().apply { flags = 0 }
            }
        val selfHandler =
            ActivityInfo().apply {
                packageName = selfPkg
                name = "zed.rainxch.githubstore.MainActivity"
                applicationInfo = ApplicationInfo().apply { flags = 0 }
            }

        assertTrue(AndroidInstaller.isUserInstalledThirdPartyApkHandler(userThirdParty, selfPkg))
        assertFalse(AndroidInstaller.isUserInstalledThirdPartyApkHandler(oemSystemInstaller, selfPkg))
        assertFalse(AndroidInstaller.isUserInstalledThirdPartyApkHandler(updatedSystemInstaller, selfPkg))
        assertFalse(AndroidInstaller.isUserInstalledThirdPartyApkHandler(resolverActivity, selfPkg))
        assertFalse(AndroidInstaller.isUserInstalledThirdPartyApkHandler(selfHandler, selfPkg))
    }

    @Test
    fun orphanSessionCleanupPreservesActiveSealedAndRecentTrackedSessions() {
        val unsealed =
            OrphanSessionCandidate(
                1,
                "com.example.app",
                isActive = false,
                isSealed = false,
                createdMillis = TEST_NOW_MS - RECENT_AGE_MS,
            )
        val activeOld =
            OrphanSessionCandidate(
                2,
                "com.example.app",
                isActive = true,
                isSealed = false,
                createdMillis = TEST_NOW_MS - AndroidInstaller.ORPHAN_SESSION_AGE_MS - 1L,
            )
        val sealedRecent =
            OrphanSessionCandidate(
                3,
                "com.example.app",
                isActive = false,
                isSealed = true,
                createdMillis = TEST_NOW_MS - RECENT_AGE_MS,
            )
        val sealedStale =
            OrphanSessionCandidate(
                4,
                "com.example.stale",
                isActive = false,
                isSealed = true,
                createdMillis = TEST_NOW_MS - AndroidInstaller.ORPHAN_SESSION_AGE_MS,
            )

        assertTrue(AndroidInstaller.shouldAbandonOrphanSession(unsealed, TEST_NOW_MS, setOf("com.example.app"), setOf(1)))
        assertFalse(AndroidInstaller.shouldAbandonOrphanSession(activeOld, TEST_NOW_MS, setOf("com.example.app"), emptySet()))
        assertFalse(AndroidInstaller.shouldAbandonOrphanSession(sealedRecent, TEST_NOW_MS, emptySet(), emptySet()))
        assertTrue(AndroidInstaller.shouldAbandonOrphanSession(sealedStale, TEST_NOW_MS, emptySet(), emptySet()))
    }

    @Test
    fun isPackageUpdatedSinceUsesLastUpdateTimeFallback() {
        val pkg = "com.example.updated"
        val info =
            PackageInfo().apply {
                packageName = pkg
                lastUpdateTime = 50_000L
            }
        shadowOf(context.packageManager).installPackage(info)

        assertTrue(AndroidInstaller.isPackageUpdatedSince(context, pkg, sinceMillis = 49_000L))
        assertTrue(AndroidInstaller.isPackageUpdatedSince(context, pkg, sinceMillis = 50_000L))
        assertFalse(AndroidInstaller.isPackageUpdatedSince(context, pkg, sinceMillis = 50_001L))
        assertFalse(AndroidInstaller.isPackageUpdatedSince(context, "com.example.missing", sinceMillis = 1L))
    }

    @Test
    fun mapsPackageInstallerFailureCodesToLocalizedReasons() {
        assertEquals(
            InstallFailureReason.CONFLICT,
            PackageInstallerSessionReceiver.mapPackageInstallerFailureReason(PackageInstaller.STATUS_FAILURE_CONFLICT),
        )
        assertEquals(
            InstallFailureReason.STORAGE,
            PackageInstallerSessionReceiver.mapPackageInstallerFailureReason(PackageInstaller.STATUS_FAILURE_STORAGE),
        )
        assertEquals(
            InstallFailureReason.INCOMPATIBLE,
            PackageInstallerSessionReceiver.mapPackageInstallerFailureReason(PackageInstaller.STATUS_FAILURE_INCOMPATIBLE),
        )
        assertEquals(
            InstallFailureReason.BLOCKED,
            PackageInstallerSessionReceiver.mapPackageInstallerFailureReason(PackageInstaller.STATUS_FAILURE_BLOCKED),
        )
        assertEquals(
            InstallFailureReason.INVALID,
            PackageInstallerSessionReceiver.mapPackageInstallerFailureReason(PackageInstaller.STATUS_FAILURE_INVALID),
        )
    }
}

package zed.rainxch.core.data.services

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.Build
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Suppress("MagicNumber")
class ArchivedPackageCompatTest {
    private val context: Context
        get() = RuntimeEnvironment.getApplication()

    @Test
    fun archivedPackagesFlagUsesFull64BitMaskOnApi35AndAbove() {
        assertEquals(
            0x100000000L,
            archivedPackagesFlag(includeArchived = true, sdkInt = Build.VERSION_CODES.VANILLA_ICE_CREAM),
        )
        assertEquals(
            0L,
            archivedPackagesFlag(includeArchived = false, sdkInt = Build.VERSION_CODES.VANILLA_ICE_CREAM),
        )
        assertEquals(
            0L,
            archivedPackagesFlag(includeArchived = true, sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE),
        )
    }

    @Test
    @Config(sdk = [35])
    fun archivedPackageClearsStubApkPathAndSizeInPackageMonitor() =
        runBlocking {
            val pkg = "com.example.archived.stub"
            val appInfo =
                ApplicationInfo().apply {
                    packageName = pkg
                    sourceDir = "/data/app/$pkg/stub-base.apk"
                    isArchived = true
                }
            val pkgInfo =
                PackageInfo().apply {
                    packageName = pkg
                    versionName = "2.1.0"
                    longVersionCode = 210L
                    lastUpdateTime = 9_000L
                    applicationInfo = appInfo
                }
            shadowOf(context.packageManager).installPackage(pkgInfo)

            val monitor = AndroidPackageMonitor(context)
            val resolved = monitor.getInstalledPackageInfo(pkg)

            assertTrue(resolved != null, "archived package must still be resolved as installed")
            assertTrue(resolved.isArchived)
            assertNull(resolved.apkPath, "archived stub APK path must be stripped to prevent bogus digest probing")
            assertNull(resolved.apkSizeBytes)
        }
}

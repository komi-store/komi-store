package zed.rainxch.core.data.services

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import co.touchlab.kermit.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import zed.rainxch.core.domain.model.installation.DeviceApp
import zed.rainxch.core.domain.model.installation.SystemPackageInfo
import zed.rainxch.core.domain.system.PackageMonitor
import java.io.File

class AndroidPackageMonitor(
    context: Context,
) : PackageMonitor {
    private val packageManager: PackageManager = context.packageManager

    override suspend fun isPackageInstalled(packageName: String): Boolean = getInstalledPackageInfo(packageName) != null

    override fun canEnumerateInstalledPackages(): Boolean = true

    override suspend fun getInstalledPackageInfo(packageName: String): SystemPackageInfo? =
        withContext(Dispatchers.IO) {
            runCatching {
                val packageInfo =
                    packageManager.getPackageInfoCompat(
                        packageName = packageName,
                        flags = signingFlagsCompat(),
                        includeArchived = true,
                    )
                val versionCode = PackageInfoCompat.getLongVersionCode(packageInfo)

                val signingFingerprint = SigningFingerprint.fromPackageInfo(packageInfo)

                val appInfo = packageInfo.applicationInfo
                val isArchived =
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM &&
                        appInfo?.isArchived == true
                // Never expose an archived stub APK path or size to downstream digest probing.
                val isSplitApk = !isArchived && !appInfo?.splitSourceDirs.isNullOrEmpty()
                val apkPath = if (isArchived) null else appInfo?.sourceDir
                val apkSizeBytes =
                    if (!isArchived && !isSplitApk && !apkPath.isNullOrBlank()) {
                        File(apkPath).length().takeIf { it > 0L }
                    } else {
                        null
                    }

                SystemPackageInfo(
                    packageName = packageInfo.packageName,
                    versionName = packageInfo.versionName ?: SystemPackageInfo.UNKNOWN_VERSION_NAME,
                    versionCode = versionCode,
                    isInstalled = true,
                    signingFingerprint = signingFingerprint,
                    lastUpdateTime = packageInfo.lastUpdateTime,
                    apkPath = apkPath,
                    apkSizeBytes = apkSizeBytes,
                    isSplitApk = isSplitApk,
                    isArchived = isArchived,
                )
            }.getOrElse { e ->
                // null means ONLY "positively not installed" (NameNotFoundException). Any other
                // failure (SecurityException, transient PackageManager error) is rethrown so the
                // caller never mistakes an ambiguous lookup for proof of uninstall and deletes data.
                if (e is PackageManager.NameNotFoundException) {
                    null
                } else {
                    Logger.w(e) { "getInstalledPackageInfo($packageName) failed: ${e.message}" }
                    throw e
                }
            }
        }

    override suspend fun getAllInstalledPackageNames(): Set<String> =
        withContext(Dispatchers.IO) {
            packageManager.getInstalledPackagesCompat(flags = 0, includeArchived = true).map { it.packageName }.toSet()
        }

    override suspend fun getAllInstalledApps(): List<DeviceApp> =
        withContext(Dispatchers.IO) {
            packageManager
                .getInstalledPackagesCompat(flags = 0, includeArchived = true)
                .filter { pkg ->
                    val isSystemApp = (pkg.applicationInfo?.flags ?: 0) and ApplicationInfo.FLAG_SYSTEM != 0
                    val isUpdatedSystem = (pkg.applicationInfo?.flags ?: 0) and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP != 0
                    !isSystemApp || isUpdatedSystem
                }.map { pkg ->
                    val versionCode = PackageInfoCompat.getLongVersionCode(pkg)

                    val installer = resolveInstallerPackageName(pkg.packageName)
                    val isUpdatedSystem =
                        (pkg.applicationInfo?.flags ?: 0) and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP != 0
                    val isArchived =
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM &&
                            pkg.applicationInfo?.isArchived == true
                    DeviceApp(
                        packageName = pkg.packageName,
                        appName = pkg.applicationInfo?.loadLabel(packageManager)?.toString() ?: pkg.packageName,
                        versionName = pkg.versionName,
                        versionCode = versionCode,
                        signingFingerprint = null,
                        installerPackageName = installer,
                        isUpdatedSystemApp = isUpdatedSystem,
                        isArchived = isArchived,
                    )
                }.sortedBy { it.appName.lowercase() }
        }

    private fun resolveInstallerPackageName(pkg: String): String? =
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                packageManager.getInstallSourceInfo(pkg).installingPackageName
            } else {
                @Suppress("DEPRECATION")
                packageManager.getInstallerPackageName(pkg)
            }
        }.getOrNull()
}

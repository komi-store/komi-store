package zed.rainxch.core.data.services

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import androidx.core.content.pm.PackageInfoCompat
import co.touchlab.kermit.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import zed.rainxch.core.domain.model.apk.ApkPackageInfo
import zed.rainxch.core.domain.model.installation.SystemPackageInfo
import zed.rainxch.core.domain.system.InstallerInfoExtractor
import java.io.File

class AndroidInstallerInfoExtractor(
    private val context: Context,
) : InstallerInfoExtractor {
    override suspend fun extractPackageInfo(filePath: String): ApkPackageInfo? =
        withContext(Dispatchers.IO) {
            try {
                val packageManager = context.packageManager

                val packageInfo = parseApk(packageManager, filePath)

                if (packageInfo == null) {
                    Logger.e {
                        "Failed to parse APK at $filePath, file exists: ${
                            File(filePath).exists()
                        }, size: ${File(filePath).length()}"
                    }
                    return@withContext null
                }

                val appInfo = packageInfo.applicationInfo
                appInfo?.sourceDir = filePath
                appInfo?.publicSourceDir = filePath

                val appName = appInfo?.let { packageManager.getApplicationLabel(it) }.toString()
                val versionCode = PackageInfoCompat.getLongVersionCode(packageInfo)
                val fingerprint =
                    SigningFingerprint.fromPackageInfo(packageInfo)
                        ?: packageManager
                            .getPackageArchiveInfoCompat(filePath, signingFlagsCompat())
                            ?.let(SigningFingerprint::fromPackageInfo)

                ApkPackageInfo(
                    appName = appName,
                    packageName = packageInfo.packageName,
                    versionName = packageInfo.versionName ?: SystemPackageInfo.UNKNOWN_VERSION_NAME,
                    versionCode = versionCode,
                    signingFingerprint = fingerprint,
                )
            } catch (e: Exception) {
                Logger.e { "Failed to extract APK info: ${e.message}, file: $filePath" }
                null
            }
        }

    private fun parseApk(
        packageManager: PackageManager,
        filePath: String,
    ): PackageInfo? {
        val fullFlags =
            PackageManager.GET_META_DATA or
                PackageManager.GET_ACTIVITIES or
                signingFlagsCompat()
        return packageManager.getPackageArchiveInfoCompat(filePath, fullFlags)
            ?: run {
                Logger.w { "Full-flag parse failed for $filePath, retrying with minimal flags" }
                packageManager.getPackageArchiveInfoCompat(filePath, PackageManager.GET_META_DATA)
            }
            ?: run {
                Logger.w { "Minimal-flag parse also failed for $filePath, retrying with zero flags" }
                packageManager.getPackageArchiveInfoCompat(filePath, 0)
            }
    }
}

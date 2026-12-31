package zed.rainxch.core.data.services

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.annotation.ChecksSdkIntAtLeast
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.net.toUri

@Suppress("DEPRECATION")
internal fun signingFlagsCompat(): Int =
    when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> {
            PackageManager.GET_SIGNING_CERTIFICATES
        }

        Build.VERSION.SDK_INT >= Build.VERSION_CODES.P -> {
            PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES
        }

        else -> {
            PackageManager.GET_SIGNATURES
        }
    }

// MATCH_ARCHIVED_PACKAGES is a compile-time inlined constant; sdkInt gates API 35+ callers.
@SuppressLint("InlinedApi")
internal fun archivedPackagesFlag(
    includeArchived: Boolean,
    sdkInt: Int = Build.VERSION.SDK_INT,
): Long =
    if (includeArchived && sdkInt >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
        PackageManager.MATCH_ARCHIVED_PACKAGES
    } else {
        0L
    }

internal fun PackageManager.getPackageInfoCompat(
    packageName: String,
    flags: Int = 0,
    includeArchived: Boolean = true,
): PackageInfo =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        getPackageInfo(
            packageName,
            PackageManager.PackageInfoFlags.of(flags.toLong() or archivedPackagesFlag(includeArchived)),
        )
    } else {
        @Suppress("DEPRECATION")
        getPackageInfo(packageName, flags)
    }

internal fun PackageManager.getInstalledPackagesCompat(
    flags: Int = 0,
    includeArchived: Boolean = true,
): List<PackageInfo> =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        getInstalledPackages(
            PackageManager.PackageInfoFlags.of(flags.toLong() or archivedPackagesFlag(includeArchived)),
        )
    } else {
        @Suppress("DEPRECATION")
        getInstalledPackages(flags)
    }

internal fun PackageManager.getPackageArchiveInfoCompat(
    filePath: String,
    flags: Int = 0,
): PackageInfo? =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        getPackageArchiveInfo(filePath, PackageManager.PackageInfoFlags.of(flags.toLong()))
    } else {
        @Suppress("DEPRECATION")
        getPackageArchiveInfo(filePath, flags)
    }

internal fun Context.canPostNotificationsCompat(): Boolean =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
    } else {
        NotificationManagerCompat.from(this).areNotificationsEnabled()
    }

@ChecksSdkIntAtLeast(api = Build.VERSION_CODES.S)
internal fun Context.canScheduleUnattendedDefaultUpdates(): Boolean =
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
        runCatching { packageManager.canRequestPackageInstalls() }.getOrDefault(false)

// Unattended PackageInstaller.Session updates only succeed when this store is the active
// installer or (API 34+) update owner of the target package; initiatingPackageName is not enough.
// A user who made another app the default APK installer decides there, so nothing runs unattended.
internal fun Context.ownsUnattendedUpdateFor(packageName: String): Boolean =
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
        canScheduleUnattendedDefaultUpdates() &&
        !hasUserDefaultApkInstaller() &&
        runCatching { packageManager.getInstallSourceInfo(packageName) }
            .getOrNull()
            ?.let { sourceInfo ->
                val self = this.packageName
                val isInstaller = sourceInfo.installingPackageName == self
                val isUpdateOwner =
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                        sourceInfo.updateOwnerPackageName == self
                isInstaller || isUpdateOwner
            } == true

// The uri only has to look like a Komi download: Android picks the app by scheme and type.
private fun Context.hasUserDefaultApkInstaller(): Boolean =
    userDefaultApkInstaller("content://$packageName.fileprovider/update.apk".toUri()) != null

internal fun Context.userDefaultApkInstaller(apkUri: Uri): ActivityInfo? {
    val intent = Intent(Intent.ACTION_VIEW).apply { setDataAndType(apkUri, AndroidInstaller.APK_MIME_TYPE) }
    return runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager
                .resolveActivity(
                    intent,
                    PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()),
                )?.activityInfo
        } else {
            @Suppress("DEPRECATION")
            packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo
        }
    }.getOrNull()?.takeIf { AndroidInstaller.isUserInstalledThirdPartyApkHandler(it, packageName) }
}

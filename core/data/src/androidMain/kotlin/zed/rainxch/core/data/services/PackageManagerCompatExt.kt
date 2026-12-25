package zed.rainxch.core.data.services

import android.Manifest
import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

@Suppress("DEPRECATION")
internal fun signingFlagsCompat(): Int =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        PackageManager.GET_SIGNING_CERTIFICATES
    } else {
        PackageManager.GET_SIGNATURES
    }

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

internal fun Context.canScheduleUnattendedDefaultUpdates(sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
    sdkInt >= Build.VERSION_CODES.S &&
        runCatching { packageManager.canRequestPackageInstalls() }.getOrDefault(false)

// Unattended PackageInstaller.Session updates only succeed when this store is the active
// installer or (API 34+) update owner of the target package; initiatingPackageName is not enough.
internal fun Context.ownsUnattendedUpdateFor(
    packageName: String,
    sdkInt: Int = Build.VERSION.SDK_INT,
): Boolean =
    canScheduleUnattendedDefaultUpdates(sdkInt) &&
        runCatching { packageManager.getInstallSourceInfo(packageName) }
            .getOrNull()
            ?.let { sourceInfo ->
                val self = this.packageName
                val isInstaller = sourceInfo.installingPackageName == self
                val isUpdateOwner =
                    sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                        sourceInfo.updateOwnerPackageName == self
                isInstaller || isUpdateOwner
            } == true

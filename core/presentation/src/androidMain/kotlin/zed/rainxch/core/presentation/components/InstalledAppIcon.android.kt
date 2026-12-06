package zed.rainxch.core.presentation.components

import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.compose.foundation.Image
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap

private const val TAG = "InstalledAppIcon"
private val MaxIconSize = 96.dp

@Composable
actual fun InstalledAppIcon(
    packageName: String,
    appName: String,
    modifier: Modifier,
    apkFilePath: String?,
    avatarFallbackUrl: String?,
) {
    val packageManager = LocalContext.current.packageManager
    val iconSizePx = with(LocalDensity.current) { MaxIconSize.roundToPx() }
    val iconBitmap =
        remember(packageName, apkFilePath, packageManager, iconSizePx) {
            resolveInstalledIcon(packageManager, packageName, iconSizePx)
                ?: apkFilePath?.let { resolveApkIcon(packageManager, it, iconSizePx) }
        }

    if (iconBitmap != null) {
        Image(
            bitmap = iconBitmap,
            contentDescription = appName,
            modifier = modifier,
        )
    } else {
        FallbackAppIcon(appName = appName, avatarFallbackUrl = avatarFallbackUrl, modifier = modifier)
    }
}

internal fun resolveInstalledIcon(
    packageManager: PackageManager,
    packageName: String,
    sizePx: Int,
): ImageBitmap? =
    try {
        packageManager
            .getApplicationIcon(packageName)
            .toBitmap(sizePx, sizePx)
            .asImageBitmap()
    } catch (t: Throwable) {
        Log.w(TAG, "failed to load installed icon for $packageName", t)
        null
    }

private fun resolveApkIcon(
    packageManager: PackageManager,
    apkFilePath: String,
    sizePx: Int,
): ImageBitmap? =
    try {
        val info = getPackageArchiveInfoCompat(packageManager, apkFilePath)
        val appInfo = info?.applicationInfo ?: return null
        appInfo.sourceDir = apkFilePath
        appInfo.publicSourceDir = apkFilePath
        appInfo
            .loadIcon(packageManager)
            ?.toBitmap(sizePx, sizePx)
            ?.asImageBitmap()
    } catch (t: Throwable) {
        Log.w(TAG, "failed to load icon from APK at $apkFilePath", t)
        null
    }

private fun getPackageArchiveInfoCompat(
    packageManager: PackageManager,
    apkFilePath: String,
) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
    packageManager.getPackageArchiveInfo(
        apkFilePath,
        PackageManager.PackageInfoFlags.of(0L),
    )
} else {
    @Suppress("DEPRECATION")
    packageManager.getPackageArchiveInfo(apkFilePath, 0)
}

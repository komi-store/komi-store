package zed.rainxch.core.presentation.components

import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import zed.rainxch.core.presentation.locals.LocalPersonality
import zed.rainxch.core.presentation.utils.AppIconCacheKey
import java.io.File

private const val TAG = "InstalledAppIcon"
private const val DEFAULT_ICON_DP = 48
private const val MIN_ICON_PX = 24
private const val MAX_ICON_PX = 256

private sealed interface IconRenderState {
    data object Loading : IconRenderState

    data class Ready(
        val bitmap: ImageBitmap,
    ) : IconRenderState

    data object Missing : IconRenderState
}

@Composable
actual fun InstalledAppIcon(
    packageName: String,
    appName: String,
    modifier: Modifier,
    apkFilePath: String?,
    avatarFallbackUrl: String?,
) {
    val context = LocalContext.current
    val packageManager = context.packageManager
    val defaultTargetPx = with(LocalDensity.current) { DEFAULT_ICON_DP.dp.roundToPx() }.coerceIn(MIN_ICON_PX, MAX_ICON_PX)
    var targetPx by remember(packageName, apkFilePath, defaultTargetPx) {
        mutableStateOf(defaultTargetPx)
    }

    val syncHit =
        remember(packageName, apkFilePath, targetPx) {
            AndroidAppIconCache.peekSync(packageName, apkFilePath, targetPx)
        }

    var renderState by remember(packageName, apkFilePath, targetPx) {
        mutableStateOf<IconRenderState>(
            if (syncHit != null) IconRenderState.Ready(syncHit) else IconRenderState.Loading,
        )
    }

    LaunchedEffect(packageName, apkFilePath, targetPx, packageManager) {
        val loaded =
            withContext(Dispatchers.IO) {
                resolveInstalledIcon(packageManager, packageName, targetPx)
                    ?: apkFilePath?.let { resolveApkIcon(packageManager, it, targetPx) }
            }
        renderState = if (loaded != null) IconRenderState.Ready(loaded) else IconRenderState.Missing
    }

    val measuredModifier =
        modifier.onSizeChanged { size ->
            val measured = maxOf(size.width, size.height)
            if (measured > 0) {
                val clamped = measured.coerceIn(MIN_ICON_PX, MAX_ICON_PX)
                if (clamped != targetPx) {
                    targetPx = clamped
                }
            }
        }

    val motion = LocalPersonality.current.motion
    val placeholderColor = LocalPersonality.current.colors.surfaceContainerHigh

    Crossfade(
        targetState = renderState,
        animationSpec = motion.short(),
        label = "installed-app-icon",
    ) { current ->
        when (current) {
            is IconRenderState.Ready -> {
                Image(
                    bitmap = current.bitmap,
                    contentDescription = appName,
                    modifier = measuredModifier,
                )
            }

            IconRenderState.Loading -> {
                Box(modifier = measuredModifier.background(placeholderColor))
            }

            IconRenderState.Missing -> {
                FallbackAppIcon(
                    appName = appName,
                    avatarFallbackUrl = avatarFallbackUrl,
                    modifier = measuredModifier,
                )
            }
        }
    }
}

@Suppress("TooGenericExceptionCaught", "ReturnCount")
internal fun resolveInstalledIcon(
    packageManager: PackageManager,
    packageName: String,
    targetPx: Int = MAX_ICON_PX,
): ImageBitmap? {
    val clampedPx = targetPx.coerceIn(MIN_ICON_PX, MAX_ICON_PX)
    return try {
        val pkgInfo = getPackageInfoCompat(packageManager, packageName)
        if (pkgInfo == null) {
            AndroidAppIconCache.invalidateInstalled(packageName, clampedPx)
            return null
        }
        val key =
            AppIconCacheKey.Installed(
                packageName = packageName,
                lastUpdateTimeMs = pkgInfo.lastUpdateTime,
                targetPx = clampedPx,
            )
        AndroidAppIconCache.get(key)?.let { return it }
        val bitmap =
            packageManager
                .getApplicationIcon(packageName)
                .toBitmap(width = clampedPx, height = clampedPx)
                .asImageBitmap()
        AndroidAppIconCache.put(key, bitmap)
        bitmap
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "failed to load installed icon for $packageName", e)
        null
    }
}

@Suppress("TooGenericExceptionCaught", "ReturnCount")
private fun resolveApkIcon(
    packageManager: PackageManager,
    apkFilePath: String,
    targetPx: Int,
): ImageBitmap? {
    val clampedPx = targetPx.coerceIn(MIN_ICON_PX, MAX_ICON_PX)
    return try {
        val file = File(apkFilePath)
        if (!file.exists()) {
            AndroidAppIconCache.invalidateApk(apkFilePath, clampedPx)
            return null
        }
        val key =
            AppIconCacheKey.ApkFile(
                apkFilePath = apkFilePath,
                lastModifiedMs = file.lastModified(),
                fileSizeBytes = file.length(),
                targetPx = clampedPx,
            )
        AndroidAppIconCache.get(key)?.let { return it }
        val info = getPackageArchiveInfoCompat(packageManager, apkFilePath)
        val appInfo = info?.applicationInfo ?: return null
        appInfo.sourceDir = apkFilePath
        appInfo.publicSourceDir = apkFilePath
        val bitmap =
            appInfo
                .loadIcon(packageManager)
                ?.toBitmap(width = clampedPx, height = clampedPx)
                ?.asImageBitmap()
                ?: return null
        AndroidAppIconCache.put(key, bitmap)
        bitmap
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "failed to load icon from APK at $apkFilePath", e)
        null
    }
}

private fun getPackageInfoCompat(
    packageManager: PackageManager,
    packageName: String,
): PackageInfo? =
    try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.getPackageInfo(
                packageName,
                PackageManager.PackageInfoFlags.of(0L),
            )
        } else {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, 0)
        }
    } catch (_: PackageManager.NameNotFoundException) {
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

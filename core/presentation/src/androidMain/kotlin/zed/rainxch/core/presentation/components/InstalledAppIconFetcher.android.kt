package zed.rainxch.core.presentation.components

import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.graphics.drawable.toBitmap
import coil3.ComponentRegistry
import coil3.ImageLoader
import coil3.asImage
import coil3.decode.DataSource
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.ImageFetchResult
import coil3.key.Keyer
import coil3.request.Options
import coil3.size.Dimension
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

private const val TAG = "InstalledAppIcon"
private const val MIN_ICON_PX = 24
private const val MAX_ICON_PX = 256
private const val DEFAULT_ICON_PX = 96

internal actual fun ComponentRegistry.Builder.addPlatformCoilComponents() {
    add(InstalledAppIconKeyer())
    add(InstalledAppIconFetcher.Factory())
}

// Pure in-memory invalidation counter so Keyer never performs PackageManager IPC or File.stat() on the main thread.
internal object InstalledAppIconGeneration {
    private val generations = ConcurrentHashMap<String, AtomicLong>()

    fun current(packageName: String): Long = generations[packageName]?.get() ?: 0L

    fun bump(packageName: String) {
        generations.computeIfAbsent(packageName) { AtomicLong(0L) }.incrementAndGet()
    }
}

internal class InstalledAppIconKeyer : Keyer<InstalledAppIconRequest> {
    override fun key(
        data: InstalledAppIconRequest,
        options: Options,
    ): String {
        val widthPx = (options.size.width as? Dimension.Pixels)?.px
        val heightPx = (options.size.height as? Dimension.Pixels)?.px
        return installedAppIconCacheKey(
            request = data,
            widthPx = widthPx,
            heightPx = heightPx,
            generation = InstalledAppIconGeneration.current(data.packageName),
        )
    }
}

internal class InstalledAppIconFetcher(
    private val data: InstalledAppIconRequest,
    private val options: Options,
) : Fetcher {
    override suspend fun fetch(): FetchResult? =
        withContext(Dispatchers.IO) {
            val packageManager = options.context.packageManager
            val targetPx = resolveTargetPx(options)
            val bitmap =
                loadInstalledBitmap(packageManager, data.packageName, targetPx)
                    ?: data.apkFilePath?.let { path -> loadApkBitmap(packageManager, path, targetPx) }
                    ?: return@withContext null
            ImageFetchResult(
                image = bitmap.asImage(),
                isSampled = false,
                dataSource = DataSource.DISK,
            )
        }

    class Factory : Fetcher.Factory<InstalledAppIconRequest> {
        override fun create(
            data: InstalledAppIconRequest,
            options: Options,
            imageLoader: ImageLoader,
        ): Fetcher = InstalledAppIconFetcher(data, options)
    }
}

private fun resolveTargetPx(options: Options): Int {
    val w = (options.size.width as? Dimension.Pixels)?.px ?: 0
    val h = (options.size.height as? Dimension.Pixels)?.px ?: 0
    val largest = maxOf(w, h)
    return (if (largest > 0) largest else DEFAULT_ICON_PX).coerceIn(MIN_ICON_PX, MAX_ICON_PX)
}

@Suppress("TooGenericExceptionCaught")
private fun loadInstalledBitmap(
    packageManager: PackageManager,
    packageName: String,
    targetPx: Int,
) = try {
    val exists = hasInstalledPackage(packageManager, packageName)
    if (!exists) {
        null
    } else {
        packageManager
            .getApplicationIcon(packageName)
            .toBitmap(width = targetPx, height = targetPx)
    }
} catch (ce: CancellationException) {
    throw ce
} catch (e: Exception) {
    Log.w(TAG, "failed to load installed icon for $packageName", e)
    null
}

@Suppress("TooGenericExceptionCaught")
private fun loadApkBitmap(
    packageManager: PackageManager,
    apkFilePath: String,
    targetPx: Int,
) = try {
    val file = File(apkFilePath)
    if (!file.exists()) {
        null
    } else {
        val info =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageArchiveInfo(apkFilePath, PackageManager.PackageInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageArchiveInfo(apkFilePath, 0)
            }
        val appInfo = info?.applicationInfo
        if (appInfo == null) {
            null
        } else {
            appInfo.sourceDir = apkFilePath
            appInfo.publicSourceDir = apkFilePath
            appInfo.loadIcon(packageManager)?.toBitmap(width = targetPx, height = targetPx)
        }
    }
} catch (ce: CancellationException) {
    throw ce
} catch (e: Exception) {
    Log.w(TAG, "failed to load icon from APK at $apkFilePath", e)
    null
}

private fun hasInstalledPackage(
    packageManager: PackageManager,
    packageName: String,
): Boolean =
    try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, 0)
        }
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

package zed.rainxch.core.presentation.components

import androidx.compose.runtime.Immutable
import coil3.ComponentRegistry

@Immutable
data class InstalledAppIconRequest(
    val packageName: String,
    val apkFilePath: String? = null,
    val versionStamp: Long = 0L,
)

internal expect fun ComponentRegistry.Builder.addPlatformCoilComponents()

internal fun installedAppIconCacheKey(
    request: InstalledAppIconRequest,
    widthPx: Int?,
    heightPx: Int?,
    generation: Long,
): String {
    val path = request.apkFilePath.orEmpty()
    val w = widthPx ?: 0
    val h = heightPx ?: 0
    return "installed_icon:${request.packageName}|$path|v${request.versionStamp}|g$generation|${w}x$h"
}

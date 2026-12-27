package zed.rainxch.search.data.utils

import zed.rainxch.core.domain.model.repository.DiscoveryPlatform

private val windowsMarker = Regex("""(^|[^a-z0-9])(windows|win|win32|win64)([^a-z0-9]|$)""")
private val auxiliaryMarker = Regex("""(^|[^a-z0-9])(src|sources?|symbols?|pdb|debug|checksums?)([^a-z0-9]|$)""")

// Details already saves archives. A search match must not make them eligible for installation.
internal fun matchesWindowsArchive(
    name: String,
    platform: DiscoveryPlatform,
): Boolean {
    val lower = name.lowercase()
    val includesWindows = platform == DiscoveryPlatform.Windows || platform == DiscoveryPlatform.All
    val isArchive = lower.endsWith(".zip") || lower.endsWith(".7z")
    val isApp = windowsMarker.containsMatchIn(lower) && !auxiliaryMarker.containsMatchIn(lower)
    return includesWindows && isArchive && isApp
}

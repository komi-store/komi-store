package zed.rainxch.search.data.utils

import zed.rainxch.core.domain.model.repository.DiscoveryPlatform

private val windowsMarker = Regex("""(^|[^a-z0-9])(windows|win|win32|win64)([^a-z0-9]|$)""")
private val auxiliaryMarker = Regex("""(^|[^a-z0-9])(src|sources?|symbols?|pdb|debug|checksums?)([^a-z0-9]|$)""")

// Details already saves archives. A search match must not make them eligible for installation.
internal fun matchesWindowsArchive(
    name: String,
    platform: DiscoveryPlatform,
): Boolean {
    if (platform != DiscoveryPlatform.Windows && platform != DiscoveryPlatform.All) return false
    if (!name.endsWith(".zip", ignoreCase = true) && !name.endsWith(".7z", ignoreCase = true)) return false
    val lower = name.lowercase()
    return windowsMarker.containsMatchIn(lower) && !auxiliaryMarker.containsMatchIn(lower)
}

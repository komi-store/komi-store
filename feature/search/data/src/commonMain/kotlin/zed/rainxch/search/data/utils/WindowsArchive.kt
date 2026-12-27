package zed.rainxch.search.data.utils

import zed.rainxch.core.domain.model.repository.DiscoveryPlatform

// A ZIP can hold anything, so its name is only a reason to ask the server, which opens the file.
internal fun mayHoldWindowsApp(
    assetNames: List<String>,
    platform: DiscoveryPlatform,
): Boolean {
    val includesWindows = platform == DiscoveryPlatform.Windows || platform == DiscoveryPlatform.All
    return includesWindows && assetNames.any { it.endsWith(".zip", ignoreCase = true) }
}

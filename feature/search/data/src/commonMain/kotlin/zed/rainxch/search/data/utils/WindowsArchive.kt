package zed.rainxch.search.data.utils

import zed.rainxch.core.domain.model.repository.DiscoveryPlatform

private val packageExtensions = listOf(".zip", ".msix", ".msixbundle")

// A ZIP can hold anything and an unsigned MSIX does not install, so a name is only a reason to ask the
// server, which opens the file.
internal fun mayHoldWindowsApp(
    assetNames: List<String>,
    platform: DiscoveryPlatform,
): Boolean {
    val includesWindows = platform == DiscoveryPlatform.Windows || platform == DiscoveryPlatform.All
    return includesWindows &&
        assetNames.any { name -> packageExtensions.any { name.endsWith(it, ignoreCase = true) } }
}

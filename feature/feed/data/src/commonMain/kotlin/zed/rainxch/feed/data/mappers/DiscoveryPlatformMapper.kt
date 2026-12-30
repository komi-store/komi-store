package zed.rainxch.feed.data.mappers

import zed.rainxch.core.domain.model.repository.DiscoveryPlatform

fun DiscoveryPlatform.toApiSlug(): String? =
    when (this) {
        DiscoveryPlatform.Android -> "android"
        DiscoveryPlatform.Windows -> "windows"
        DiscoveryPlatform.Macos -> "macos"
        DiscoveryPlatform.Linux -> "linux"
        DiscoveryPlatform.Ios -> "ios"
        DiscoveryPlatform.All -> null
    }

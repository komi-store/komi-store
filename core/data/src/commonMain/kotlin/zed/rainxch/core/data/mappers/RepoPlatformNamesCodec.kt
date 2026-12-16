package zed.rainxch.core.data.mappers

import zed.rainxch.core.domain.model.repository.DiscoveryPlatform

internal object RepoPlatformNamesCodec {
    fun encode(platforms: List<DiscoveryPlatform>): String? =
        platforms
            .distinct()
            .sorted()
            .joinToString(",") { it.name }
            .takeIf { it.isNotEmpty() }

    fun decode(value: String?): List<DiscoveryPlatform> =
        value
            ?.split(',')
            ?.mapNotNull { name -> DiscoveryPlatform.entries.firstOrNull { it.name == name } }
            ?.distinct()
            ?.sorted()
            .orEmpty()
}

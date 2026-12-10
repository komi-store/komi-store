package zed.rainxch.core.domain.model.repository

data class SeenRepoSnapshot(
    val stargazersCount: Int? = null,
    val platforms: List<DiscoveryPlatform> = emptyList(),
    val latestReleaseTag: String? = null,
)

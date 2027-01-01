package zed.rainxch.core.data.mappers

import zed.rainxch.core.data.local.db.entities.StarredRepositoryEntity
import zed.rainxch.core.domain.model.repository.StarredRepository

// In the table an empty release link without a version means: checked, nothing to install.
private const val NOTHING_TO_INSTALL = ""

fun StarredRepository.toEntity(): StarredRepositoryEntity =
    StarredRepositoryEntity(
        repoId = repoId,
        repoName = repoName,
        repoOwner = repoOwner,
        repoOwnerAvatarUrl = repoOwnerAvatarUrl,
        repoDescription = repoDescription,
        primaryLanguage = primaryLanguage,
        repoUrl = repoUrl,
        stargazersCount = stargazersCount,
        forksCount = forksCount,
        openIssuesCount = openIssuesCount,
        isInstalled = isInstalled,
        installedPackageName = installedPackageName,
        latestVersion = latestVersion,
        latestReleaseUrl = if (latestVersion == null && isReleaseChecked) NOTHING_TO_INSTALL else latestReleaseUrl,
        starredAt = starredAt,
        addedAt = addedAt,
        lastSyncedAt = lastSyncedAt,
        platformNames = RepoPlatformNamesCodec.encode(platforms),
    )

fun StarredRepositoryEntity.toDomain(): StarredRepository =
    StarredRepository(
        repoId = repoId,
        repoName = repoName,
        repoOwner = repoOwner,
        repoOwnerAvatarUrl = repoOwnerAvatarUrl,
        repoDescription = repoDescription,
        primaryLanguage = primaryLanguage,
        repoUrl = repoUrl,
        stargazersCount = stargazersCount,
        forksCount = forksCount,
        openIssuesCount = openIssuesCount,
        isInstalled = isInstalled,
        installedPackageName = installedPackageName,
        latestVersion = latestVersion,
        latestReleaseUrl = latestReleaseUrl?.takeIf { it != NOTHING_TO_INSTALL },
        starredAt = starredAt,
        addedAt = addedAt,
        lastSyncedAt = lastSyncedAt,
        platforms = RepoPlatformNamesCodec.decode(platformNames),
        isReleaseChecked = latestVersion != null || latestReleaseUrl == NOTHING_TO_INSTALL,
    )

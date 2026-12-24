package zed.rainxch.core.data.mappers

import zed.rainxch.core.data.dto.ReleaseNetwork
import zed.rainxch.core.domain.model.account.github.GithubRelease

// Drops drafts and orders newest first without discarding pre-releases, so all sub-packages
// sharing one repo can consume the same raw 50-release observation window.
fun List<ReleaseNetwork>.toRawReleaseWindow(): List<GithubRelease> =
    asSequence()
        .filter { it.draft != true }
        .sortedByDescending { it.publishedAt ?: it.createdAt ?: "" }
        .map { it.toDomain() }
        .toList()

fun List<GithubRelease>.toRawUpdateCheckWindow(limit: Int): List<GithubRelease> =
    asSequence()
        .sortedByDescending { it.publishedAt }
        .take(limit)
        .toList()

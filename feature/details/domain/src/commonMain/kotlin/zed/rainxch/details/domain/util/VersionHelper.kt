package zed.rainxch.details.domain.util

import zed.rainxch.core.domain.model.account.github.GithubRelease
import zed.rainxch.core.domain.utils.VersionMath

object VersionHelper {
    fun normalizeVersion(version: String?): String = VersionMath.normalizeVersion(version)

    fun isDowngradeVersion(
        candidate: String,
        current: String,
        allReleases: List<GithubRelease>,
    ): Boolean {
        val candidateRelease =
            allReleases.firstOrNull {
                VersionMath.isExactSameVersion(it.tagName, candidate) ||
                    VersionMath.isSameVersion(it.tagName, candidate)
            }
        val currentRelease =
            allReleases.firstOrNull {
                VersionMath.isExactSameVersion(it.tagName, current) ||
                    VersionMath.isSameVersion(it.tagName, current)
            }
        return VersionMath.isProvenVersionDowngrade(
            installedVersion = current,
            targetVersion = candidate,
            installedPublishedAt = currentRelease?.publishedAt,
            targetPublishedAt = candidateRelease?.publishedAt,
        )
    }
}

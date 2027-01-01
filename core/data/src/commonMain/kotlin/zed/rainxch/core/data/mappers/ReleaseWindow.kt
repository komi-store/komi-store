package zed.rainxch.core.data.mappers

import zed.rainxch.core.data.dto.ReleaseNetwork
import zed.rainxch.core.data.local.db.entities.InstalledAppEntity
import zed.rainxch.core.domain.model.account.github.GithubRelease
import zed.rainxch.core.domain.utils.VersionMath
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

// The backend refreshes its copy every hour, later while GitHub limits it. A stored release older
// than this that is missing from the copy was removed.
private val MAX_COPY_LAG = 24.hours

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

// Needs the list before the pre-release filter: a hidden beta is not a missing one.
internal fun List<GithubRelease>.predatesStoredLatest(
    app: InstalledAppEntity,
    now: Instant,
): Boolean {
    val storedAt = app.latestReleasePublishedAt
    val storedIsRecent = VersionMath.publishedAtAfter(storedAt, (now - MAX_COPY_LAG).toString())
    val endsBeforeStored = VersionMath.publishedAtAfter(storedAt, maxOfOrNull { it.publishedAt })
    // By name, because a replaced file gets a new id. The tag has to match too: a download can move
    // latestVersion and latestAssetName to another release while latestReleaseId stays.
    val lacksStoredAsset =
        any { release ->
            release.id == app.latestReleaseId &&
                release.tagName == app.latestVersion &&
                release.assets.none { it.name == app.latestAssetName }
        }
    return app.sourceHost == null && storedIsRecent && (endsBeforeStored || lacksStoredAsset)
}

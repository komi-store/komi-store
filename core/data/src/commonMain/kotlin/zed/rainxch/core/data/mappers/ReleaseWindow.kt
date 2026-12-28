package zed.rainxch.core.data.mappers

import zed.rainxch.core.data.dto.ReleaseNetwork
import zed.rainxch.core.data.local.db.entities.InstalledAppEntity
import zed.rainxch.core.domain.model.account.github.GithubRelease
import zed.rainxch.core.domain.model.account.github.isEffectivelyPreRelease
import zed.rainxch.core.domain.utils.VersionMath
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

// The backend refreshes its copy every hour, later while GitHub limits it. A stored release older
// than this that is missing from the copy was removed.
private val MAX_COPY_LAG = 24.hours

fun List<ReleaseNetwork>.toReleaseWindow(includePreReleases: Boolean): List<GithubRelease> =
    asSequence()
        .filter { it.draft != true }
        .sortedByDescending { it.publishedAt ?: it.createdAt ?: "" }
        .map { it.toDomain() }
        .filter { includePreReleases || !it.isEffectivelyPreRelease() }
        .toList()

// Capped before the pre-release filter, like the fetch path's per_page, so a longer fed list
// cannot reach releases the fetched check would never see.
fun List<GithubRelease>.toUpdateCheckWindow(
    includePreReleases: Boolean,
    limit: Int,
): List<GithubRelease> =
    asSequence()
        .sortedByDescending { it.publishedAt }
        .take(limit)
        .filter { includePreReleases || !it.isEffectivelyPreRelease() }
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

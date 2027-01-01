package zed.rainxch.core.data.repository

import co.touchlab.kermit.Logger
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import zed.rainxch.core.data.dto.GitHubStarredResponseWithTimestamp
import zed.rainxch.core.data.dto.ReleaseNetwork
import zed.rainxch.core.data.local.db.entities.InstalledAppEntity
import zed.rainxch.core.data.network.BackendApiClient
import zed.rainxch.core.data.network.GatewayNetworkRunner
import zed.rainxch.core.data.network.HttpStatusException
import zed.rainxch.core.data.network.shouldFallbackToGithubOrRethrow
import zed.rainxch.core.data.scheduling.NetworkSource
import zed.rainxch.core.data.scheduling.NetworkTrafficClass
import zed.rainxch.core.domain.model.error.ActionNotAllowedException
import zed.rainxch.core.domain.model.error.RateLimitException
import zed.rainxch.core.domain.model.error.RateLimitInfo
import zed.rainxch.core.domain.model.system.Platform
import zed.rainxch.core.domain.scheduling.GatewayAccessDeniedException
import zed.rainxch.core.domain.scheduling.TaskDemand
import zed.rainxch.core.domain.utils.isAndroidApk
import zed.rainxch.core.domain.utils.isLinuxInstaller
import zed.rainxch.core.domain.utils.isWindowsInstaller
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Instant
import zed.rainxch.core.domain.model.repository.StarredRepository as StarredRepoModel

private const val STARRED_VALIDATOR_OWNER = "StarredRepository"
private const val RELEASE_CHECK_PER_PAGE = 10
private const val RELEASE_CHECK_TIMEOUT_MS = 15_000L

@Serializable
internal data class GithubReleaseNetworkModel(
    val assets: List<AssetNetworkModel>,
    val draft: Boolean? = null,
    val prerelease: Boolean? = null,
    @SerialName("tag_name") val tagName: String? = null,
    @SerialName("html_url") val htmlUrl: String? = null,
    @SerialName("published_at") val publishedAt: String? = null,
)

@Serializable
internal data class AssetNetworkModel(
    val name: String,
)

internal fun matchesStarredPlatformAsset(
    platform: Platform,
    assetName: String,
): Boolean {
    val name = assetName.lowercase()
    return when (platform) {
        Platform.ANDROID -> isAndroidApk(assetName)
        Platform.WINDOWS -> isWindowsInstaller(name)
        Platform.MACOS -> name.endsWith(".dmg") || name.endsWith(".pkg")
        Platform.LINUX -> isLinuxInstaller(name) || (name.endsWith(".apk") && !isAndroidApk(assetName))
    }
}

internal fun matchesAnyPlatformInstallerAsset(assetName: String): Boolean {
    val name = assetName.lowercase()
    return name.endsWith(".apk") ||
        isWindowsInstaller(name) ||
        name.endsWith(".dmg") ||
        name.endsWith(".pkg") ||
        isLinuxInstaller(name)
}

@Suppress("LongParameterList")
internal suspend fun checkStarredRepoValidAssets(
    owner: String,
    repo: String,
    signedIn: Boolean,
    networkRunner: GatewayNetworkRunner,
    backendApiClient: BackendApiClient,
    httpClient: HttpClient,
    matcher: (String) -> Boolean,
): StarredReleaseCheck? {
    val backendResult =
        networkRunner.runBackendResult(
            owner = STARRED_VALIDATOR_OWNER,
            operationId = "starred-rel:$owner/$repo",
            source = NetworkSource.Browse,
            trafficClass = NetworkTrafficClass.BatchScan,
            demand = TaskDemand.SpareCapacityOnly,
            userInitiated = false,
            hasNextHop = signedIn,
        ) {
            backendApiClient.getReleases(owner, repo, perPage = RELEASE_CHECK_PER_PAGE)
        }
    if (backendResult.isSuccess) {
        return StarredReleaseCheck(pickValidStableFromBackend(backendResult.getOrThrow(), matcher))
    }
    val backendError = backendResult.exceptionOrNull()
    val canFallback = backendError == null || shouldFallbackToGithubOrRethrow(backendError, signedIn)
    return if (canFallback) {
        checkStarredRepoValidAssetsFromGithub(owner, repo, signedIn, networkRunner, httpClient, matcher)
    } else {
        null
    }
}

@Suppress("LongParameterList", "TooGenericExceptionCaught")
private suspend fun checkStarredRepoValidAssetsFromGithub(
    owner: String,
    repo: String,
    signedIn: Boolean,
    networkRunner: GatewayNetworkRunner,
    httpClient: HttpClient,
    matcher: (String) -> Boolean,
): StarredReleaseCheck? =
    try {
        val allReleases =
            networkRunner.runGithubHttp(
                owner = STARRED_VALIDATOR_OWNER,
                operationId = "starred-rel-gh:$owner/$repo",
                source = NetworkSource.Browse,
                trafficClass = NetworkTrafficClass.BatchScan,
                demand = TaskDemand.SpareCapacityOnly,
                userInitiated = false,
                isSignedInOverride = signedIn,
                request = {
                    httpClient.get("/repos/$owner/$repo/releases") {
                        header("Accept", "application/vnd.github.v3+json")
                        parameter("per_page", RELEASE_CHECK_PER_PAGE)
                        timeout {
                            requestTimeoutMillis = RELEASE_CHECK_TIMEOUT_MS
                            socketTimeoutMillis = RELEASE_CHECK_TIMEOUT_MS
                        }
                    }
                },
                decode = { response ->
                    if (!response.status.isSuccess()) null else response.body<List<GithubReleaseNetworkModel>>()
                },
            )
        allReleases?.let { releases ->
            val stableRelease = releases.firstOrNull { it.draft != true && it.prerelease != true }
            val hasMatch = stableRelease != null && stableRelease.assets.any { asset -> matcher(asset.name) }
            StarredReleaseCheck(
                if (hasMatch) StableReleaseInfo(version = stableRelease.tagName, url = stableRelease.htmlUrl) else null,
            )
        }
    } catch (e: GatewayAccessDeniedException) {
        throw e
    } catch (e: RateLimitException) {
        throw e
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Logger.w(e) { "Failed to check valid assets for $owner/$repo" }
        null
    }

internal fun buildStarredRepository(
    wrapped: GitHubStarredResponseWithTimestamp,
    installedApps: List<InstalledAppEntity>,
    existing: StarredRepoModel?,
    addedAt: Long,
    now: Long,
): StarredRepoModel {
    val repo = wrapped.repo
    val firstInstalled = installedApps.firstOrNull { !it.isPendingInstall }
    return StarredRepoModel(
        repoId = repo.id,
        repoName = repo.name,
        repoOwner = repo.owner.login,
        repoOwnerAvatarUrl = repo.owner.avatarUrl,
        repoDescription = repo.description,
        primaryLanguage = repo.language,
        repoUrl = repo.htmlUrl,
        stargazersCount = repo.stargazersCount,
        forksCount = repo.forksCount,
        openIssuesCount = repo.openIssuesCount,
        isInstalled = firstInstalled != null,
        installedPackageName = firstInstalled?.packageName,
        latestVersion = existing?.latestVersion,
        latestReleaseUrl = existing?.latestReleaseUrl,
        starredAt = wrapped.starredAt.toEpochMillisecondsOrNull(),
        addedAt = addedAt,
        lastSyncedAt = now,
        isReleaseChecked = existing?.isReleaseChecked == true,
    )
}

internal data class StarredPagePayload(
    val page: Int,
    val repositories: List<StarredRepoModel>,
    val hasMore: Boolean,
    val repoIds: List<Long>,
)

// No check at all (null) means that the releases could not be read.
internal data class StarredReleaseCheck(
    val release: StableReleaseInfo?,
)

internal data class StableReleaseInfo(
    val version: String?,
    val url: String?,
)

internal fun HttpStatusException.toRateLimitException(): RateLimitException =
    RateLimitException(
        rateLimitInfo =
            RateLimitInfo(
                limit = limit ?: 0,
                remaining = remaining ?: 0,
                resetTimestamp = resetEpochSeconds ?: 0L,
                resource = "starred",
                retryAfterSeconds = retryAfterSeconds,
                serverDateHeader = httpDateHeader,
                retryAfterHeader = retryAfterHeader,
            ),
    )

internal fun pickValidStableFromBackend(
    releases: List<ReleaseNetwork>,
    matcher: (String) -> Boolean,
): StableReleaseInfo? {
    val stable = releases.firstOrNull { it.draft != true && it.prerelease != true }
    val hasMatch = stable != null && stable.assets.any { asset -> matcher(asset.name) }
    return if (hasMatch) StableReleaseInfo(version = stable.tagName, url = stable.htmlUrl) else null
}

// A malformed starred_at would otherwise cancel the sync's coroutineScope; it costs only the
// entry's ordering hint.
internal fun String?.toEpochMillisecondsOrNull(): Long? {
    val raw = this ?: return null
    return try {
        Instant.parse(raw).toEpochMilliseconds()
    } catch (e: IllegalArgumentException) {
        Logger.w(e) { "Unparsable starred_at '$raw'; treating the entry as oldest" }
        null
    }
}

internal fun starChangeResultOf(status: HttpStatusCode): Result<Unit> =
    when {
        status.isSuccess() -> Result.success(Unit)
        status == HttpStatusCode.Unauthorized -> Result.failure(Exception("Authentication required. Please sign in with GitHub."))
        status == HttpStatusCode.Forbidden -> Result.failure(ActionNotAllowedException())
        else -> Result.failure(Exception("Failed to update star: ${status.description}"))
    }

// Any other answer (signed out, rate limited, server error) leaves the state unknown.
internal fun starStateOf(status: HttpStatusCode): Boolean? =
    when (status) {
        HttpStatusCode.NoContent -> true
        HttpStatusCode.NotFound -> false
        else -> null
    }

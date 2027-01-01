package zed.rainxch.core.data.download

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import zed.rainxch.core.data.data_source.TokenStore
import zed.rainxch.core.data.dto.ReleaseNetwork
import zed.rainxch.core.data.mappers.toDomain
import zed.rainxch.core.data.network.BackendApiClient
import zed.rainxch.core.data.network.ForgejoClientRegistry
import zed.rainxch.core.data.network.GatewayNetworkRunner
import zed.rainxch.core.data.network.GatewayRefusedException
import zed.rainxch.core.data.network.GatewaySwitchHopException
import zed.rainxch.core.data.network.GitHubClientProvider
import zed.rainxch.core.data.network.GithubAssetAuth
import zed.rainxch.core.data.network.executeRequest
import zed.rainxch.core.data.network.isBackgroundRequestActive
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.data.scheduling.NetworkSource
import zed.rainxch.core.data.scheduling.NetworkTrafficClass
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.model.account.github.GithubRelease
import zed.rainxch.core.domain.model.installation.ArtifactDigest
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.GatewayAccessDeniedException
import zed.rainxch.core.domain.scheduling.RequestResidency
import zed.rainxch.core.domain.scheduling.RequestResidencyElement
import zed.rainxch.core.domain.scheduling.TaskDemand
import zed.rainxch.core.domain.system.DownloadSpec
import zed.rainxch.core.domain.utils.VersionMath
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException

@Suppress("LongParameterList")
class DefaultAssetSourceRefetcher internal constructor(
    private val httpClient: () -> HttpClient,
    private val logger: KomiStoreLogger,
    gateway: NetworkGateway?,
    tokenStore: TokenStore? = null,
    private val backendApiClient: BackendApiClient? = null,
    private val forgejoClientRegistry: ForgejoClientRegistry? = null,
) : AssetSourceRefetcher {
    constructor(
        clientProvider: GitHubClientProvider,
        logger: KomiStoreLogger,
        gateway: NetworkGateway? = null,
        tokenStore: TokenStore? = null,
        backendApiClient: BackendApiClient? = null,
        forgejoClientRegistry: ForgejoClientRegistry? = null,
    ) : this(
        httpClient = { clientProvider.client },
        logger = logger,
        gateway = gateway,
        tokenStore = tokenStore,
        backendApiClient = backendApiClient,
        forgejoClientRegistry = forgejoClientRegistry,
    )

    private val gatewayRunner = GatewayNetworkRunner(gateway, tokenStore)

    override suspend fun refetch(spec: DownloadSpec): DownloadSpec? = (refetchOutcome(spec) as? AssetRefetchOutcome.Moved)?.spec

    override suspend fun refetchOutcome(spec: DownloadSpec): AssetRefetchOutcome {
        val hasExplicitResidency = currentCoroutineContext()[RequestResidencyElement] != null
        return if (hasExplicitResidency) {
            refetchOutcomeInResidency(spec)
        } else {
            withContext(RequestResidencyElement(RequestResidency.BackgroundResident)) {
                refetchOutcomeInResidency(spec)
            }
        }
    }

    // Reads the host through NetworkGateway (InteractiveUi or BatchScan), bypassing stale
    // backend caches while still respecting rate-limit cooldowns and Narrow Gate 1 signals.
    @Suppress("ReturnCount")
    private suspend fun refetchOutcomeInResidency(spec: DownloadSpec): AssetRefetchOutcome {
        val isBackground = currentCoroutineContext().isBackgroundRequestActive()
        val trafficClass =
            if (isBackground) NetworkTrafficClass.BatchScan else NetworkTrafficClass.InteractiveUi
        val demand =
            if (isBackground) TaskDemand.SpareCapacityOnly else TaskDemand.ForegroundNeeded
        val source =
            if (isBackground) NetworkSource.UpdateCheck else NetworkSource.Details
        val routeParams = RefetchRouteParams(source, trafficClass, demand, userInitiated = !isBackground)

        val forgejoHost =
            spec.sourceHost
                ?.trim()
                ?.lowercase()
                ?.takeIf { it.isNotEmpty() }
        if (forgejoHost != null && forgejoClientRegistry != null) {
            return refetchFromForgejo(spec, forgejoHost, routeParams)
        }
        if (!GithubAssetAuth.isGithubHost(spec.asset.downloadUrl)) {
            return AssetRefetchOutcome.Unchanged
        }

        val githubAttempt = fetchGithubReleases(spec, routeParams)
        val githubReleases = githubAttempt.releases
        if (githubReleases != null) {
            return listedOutcomeFor(spec, githubReleases.filter { it.draft != true }.map { it.toDomain() })
        }
        val primaryFailure = githubAttempt.failure!!
        if (backendApiClient != null) {
            val signedOut = primaryFailure.failureCode == FailureCode.AuthRequired
            askBackend(spec, routeParams, signedOut)?.let { return it }
        }
        return primaryFailure
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun fetchGithubReleases(
        spec: DownloadSpec,
        route: RefetchRouteParams,
    ): ReleaseFetchResult =
        try {
            val result =
                gatewayRunner.runGithubResult(
                    owner = OWNER,
                    operationId = "refetch:${spec.repoOwner}/${spec.repoName}:${spec.asset.name}",
                    source = route.source,
                    trafficClass = route.trafficClass,
                    demand = route.demand,
                    userInitiated = route.userInitiated,
                ) {
                    httpClient().executeRequest<List<ReleaseNetwork>> {
                        get("/repos/${spec.repoOwner}/${spec.repoName}/releases") {
                            header(HttpHeaders.Accept, "application/vnd.github+json")
                            parameter("per_page", RELEASE_WINDOW)
                        }
                    }
                }
            val releases = result.getOrNull()
            if (releases != null) {
                ReleaseFetchResult(releases = releases)
            } else {
                val error = result.exceptionOrNull()
                logger.error("Asset refetch failed for ${spec.repoOwner}/${spec.repoName}: ${error?.message}")
                ReleaseFetchResult(failure = mapErrorToUnverifiable(error))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logRefetchException(spec, e)
            ReleaseFetchResult(failure = mapErrorToUnverifiable(e))
        }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun refetchFromForgejo(
        spec: DownloadSpec,
        host: String,
        route: RefetchRouteParams,
    ): AssetRefetchOutcome =
        try {
            val result =
                gatewayRunner.runForgejoResult(
                    host = host,
                    owner = OWNER,
                    operationId = "refetch-fj:$host/${spec.repoOwner}/${spec.repoName}:${spec.asset.name}",
                    source = route.source,
                    trafficClass = route.trafficClass,
                    demand = route.demand,
                    userInitiated = route.userInitiated,
                ) {
                    forgejoClientRegistry!!
                        .clientFor(host)
                        .getReleases(spec.repoOwner, spec.repoName, perPage = RELEASE_WINDOW)
                }
            val releases = result.getOrNull()
            if (releases != null) {
                listedOutcomeFor(spec, releases.filter { it.draft != true }.map { it.toDomain() })
            } else {
                val error = result.exceptionOrNull()
                logger.error("Forgejo asset refetch failed for ${spec.repoOwner}/${spec.repoName}: ${error?.message}")
                mapErrorToUnverifiable(error)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logRefetchException(spec, e)
            mapErrorToUnverifiable(e)
        }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun askBackend(
        spec: DownloadSpec,
        route: RefetchRouteParams,
        signedOut: Boolean,
    ): AssetRefetchOutcome? =
        try {
            val releases =
                gatewayRunner
                    .runBackendResult(
                        owner = OWNER,
                        operationId = "refetch-be:${spec.repoOwner}/${spec.repoName}:${spec.asset.name}",
                        source = route.source,
                        trafficClass = route.trafficClass,
                        demand = route.demand,
                        userInitiated = route.userInitiated,
                        hasNextHop = false,
                    ) {
                        backendApiClient!!.getReleases(
                            owner = spec.repoOwner,
                            name = spec.repoName,
                            perPage = RELEASE_WINDOW,
                        )
                    }.getOrNull()
                    ?: return null
            val window = releases.filter { it.draft != true }.map { it.toDomain() }
            if (signedOut) {
                signedOutBackendOutcomeFor(spec, window)
            } else {
                monotonicBackendReplacementFor(spec, window)?.let(AssetRefetchOutcome::Moved)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn("Backend asset refetch fallback failed for ${spec.repoOwner}/${spec.repoName}: ${e.message}")
            null
        }

    private fun logRefetchException(
        spec: DownloadSpec,
        e: Exception,
    ) {
        when (e) {
            is GatewayAccessDeniedException -> {
                logger.warn("Asset refetch blocked by gateway for ${spec.repoOwner}/${spec.repoName}: ${e.reason}")
            }

            is GatewaySwitchHopException -> {
                logger.warn("Asset refetch refused by gateway for ${spec.repoOwner}/${spec.repoName}: ${e.reason}")
            }

            is GatewayRefusedException -> {
                logger.warn("Asset refetch refused by gateway for ${spec.repoOwner}/${spec.repoName}: ${e.reason}")
            }

            is IOException -> {
                logger.error("Asset refetch failed for ${spec.repoOwner}/${spec.repoName}: ${e.message}")
            }

            else -> {
                logger.error("Asset refetch failed for ${spec.repoOwner}/${spec.repoName}: ${e.message}")
            }
        }
    }

    private fun mapErrorToUnverifiable(error: Throwable?): AssetRefetchOutcome.Unverifiable =
        when (error) {
            is GatewayAccessDeniedException -> AssetRefetchOutcome.Unverifiable(error.failureCode, error.reason)
            is GatewaySwitchHopException -> AssetRefetchOutcome.Unverifiable(error.failureCode, error.reason)
            is GatewayRefusedException -> AssetRefetchOutcome.Unverifiable(error.failureCode, error.reason)
            else -> AssetRefetchOutcome.Unverifiable(FailureCode.NetworkUnreachable, error?.message)
        }

    private data class RefetchRouteParams(
        val source: NetworkSource,
        val trafficClass: NetworkTrafficClass,
        val demand: TaskDemand,
        val userInitiated: Boolean,
    )

    private class ReleaseFetchResult(
        val releases: List<ReleaseNetwork>? = null,
        val failure: AssetRefetchOutcome.Unverifiable? = null,
    )

    private companion object {
        const val OWNER = "asset-refetch"
        const val RELEASE_WINDOW = 10
    }
}

private fun hasAssetMoved(
    current: GithubAsset,
    candidate: GithubAsset,
    currentReleaseId: Long?,
    candidateReleaseId: Long,
): Boolean =
    candidate.downloadUrl != current.downloadUrl ||
        releaseIdChanged(currentReleaseId, candidateReleaseId) ||
        positiveLongChanged(current.id, candidate.id) ||
        digestMoved(current.digest, candidate.digest) ||
        positiveLongChanged(current.size, candidate.size)

private fun releaseIdChanged(
    currentReleaseId: Long?,
    candidateReleaseId: Long,
): Boolean = currentReleaseId != null && candidateReleaseId > 0L && candidateReleaseId != currentReleaseId

private fun positiveLongChanged(
    current: Long,
    candidate: Long,
): Boolean = current > 0L && candidate > 0L && candidate != current

private fun digestMoved(
    currentRaw: String?,
    candidateRaw: String?,
): Boolean {
    val current = ArtifactDigest.normalize(currentRaw)
    val candidate = ArtifactDigest.normalize(candidateRaw)
    return candidate != null && candidate != current
}

private fun sameReleaseIn(
    spec: DownloadSpec,
    window: List<GithubRelease>,
): GithubRelease? {
    val specReleaseId = spec.releaseId
    return window.firstOrNull { release ->
        (specReleaseId != null && release.id == specReleaseId) ||
            release.tagName == spec.releaseTag
    }
}

private fun listedOutcomeFor(
    spec: DownloadSpec,
    window: List<GithubRelease>,
): AssetRefetchOutcome {
    val replacement = assetReplacementFor(spec, window)
    val sameRelease = sameReleaseIn(spec, window)
    return when {
        replacement != null -> AssetRefetchOutcome.Moved(replacement)
        sameRelease != null && sameRelease.assets.none { it.name == spec.asset.name } -> AssetRefetchOutcome.Removed
        else -> AssetRefetchOutcome.Unchanged
    }
}

// Signed out, GitHub can't be asked, so our server has the last word on this release. Its list can lag
// behind, though: the file we already know, or an older one, says nothing and leaves the failure standing.
internal fun signedOutBackendOutcomeFor(
    spec: DownloadSpec,
    window: List<GithubRelease>,
): AssetRefetchOutcome? {
    val sameRelease = sameReleaseIn(spec, window)
    val candidate = sameRelease?.assets?.firstOrNull { it.name == spec.asset.name }
    return when {
        sameRelease == null -> {
            null
        }

        candidate == null -> {
            AssetRefetchOutcome.Removed
        }

        candidate.id in 1L until spec.asset.id -> {
            null
        }

        hasAssetMoved(spec.asset, candidate, spec.releaseId, sameRelease.id) -> {
            AssetRefetchOutcome.Moved(spec.replacedBy(sameRelease, candidate))
        }

        else -> {
            null
        }
    }
}

// Backend caches can lag behind GitHub; only accept a replacement when the same release's
// matching asset strictly moved forward (monotonic assetId or digest progression).
internal fun monotonicBackendReplacementFor(
    spec: DownloadSpec,
    window: List<GithubRelease>,
): DownloadSpec? {
    val sameRelease = sameReleaseIn(spec, window)
    val candidate = sameRelease?.assets?.firstOrNull { it.name == spec.asset.name }
    val movedForward =
        sameRelease != null &&
            candidate != null &&
            isMonotonicAssetAdvance(spec, sameRelease.id, candidate)
    return if (movedForward) {
        spec.replacedBy(sameRelease, candidate)
    } else {
        null
    }
}

private fun isMonotonicAssetAdvance(
    spec: DownloadSpec,
    candidateReleaseId: Long,
    candidate: GithubAsset,
): Boolean {
    val specReleaseId = spec.releaseId
    val idAdvanced = spec.asset.id > 0L && candidate.id > spec.asset.id
    val releaseIdAdvanced =
        specReleaseId != null &&
            candidateReleaseId > specReleaseId &&
            ArtifactDigest.contradicts(spec.asset.digest, candidate.digest)
    val idlessDigestMoved =
        (spec.asset.id <= 0L || candidate.id <= 0L) &&
            ArtifactDigest.contradicts(spec.asset.digest, candidate.digest)
    return idAdvanced || releaseIdAdvanced || idlessDigestMoved
}

// Same release first, then the newest release carrying an asset of the same name. A different
// name would be a different download, not a retry. Pre-releases count, since a test build is one.
// Null means nothing moved.
internal fun assetReplacementFor(
    spec: DownloadSpec,
    window: List<GithubRelease>,
): DownloadSpec? {
    val sameRelease = window.firstOrNull { it.tagName == spec.releaseTag }
    val inSameRelease = sameRelease?.assets?.firstOrNull { it.name == spec.asset.name }
    if (sameRelease != null && inSameRelease != null) {
        return if (hasAssetMoved(spec.asset, inSameRelease, spec.releaseId, sameRelease.id)) {
            spec.replacedBy(sameRelease, inSameRelease)
        } else {
            null
        }
    }

    val replacementRelease =
        window
            .sortedByDescending { it.publishedAt }
            .firstOrNull { release -> release.assets.any { it.name == spec.asset.name } }
            ?: return null
    val replacement = replacementRelease.assets.first { it.name == spec.asset.name }
    if (!hasAssetMoved(spec.asset, replacement, spec.releaseId, replacementRelease.id)) return null

    return spec.replacedBy(replacementRelease, replacement)
}

private fun DownloadSpec.replacedBy(
    release: GithubRelease,
    replacement: GithubAsset,
): DownloadSpec =
    copy(
        asset = replacement,
        releaseTag = release.tagName,
        releaseId = release.id,
        releasePublishedAt =
            VersionMath.resolveEffectivePublishedAt(
                tagName = release.tagName,
                releasePublishedAt = release.publishedAt,
                assetUpdatedAt = replacement.updatedAt,
                assetCreatedAt = replacement.createdAt,
            ),
    )

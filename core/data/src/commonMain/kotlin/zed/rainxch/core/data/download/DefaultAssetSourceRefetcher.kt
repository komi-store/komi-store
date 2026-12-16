package zed.rainxch.core.data.download

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.currentCoroutineContext
import zed.rainxch.core.data.dto.ReleaseNetwork
import zed.rainxch.core.data.mappers.toDomain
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
import zed.rainxch.core.domain.model.account.github.GithubRelease
import zed.rainxch.core.domain.scheduling.GatewayAccessDeniedException
import zed.rainxch.core.domain.scheduling.TaskDemand
import zed.rainxch.core.domain.system.DownloadSpec
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException

class DefaultAssetSourceRefetcher internal constructor(
    private val httpClient: () -> HttpClient,
    private val logger: KomiStoreLogger,
    gateway: NetworkGateway?,
) : AssetSourceRefetcher {
    constructor(
        clientProvider: GitHubClientProvider,
        logger: KomiStoreLogger,
        gateway: NetworkGateway? = null,
    ) : this(
        httpClient = { clientProvider.client },
        logger = logger,
        gateway = gateway,
    )

    private val gatewayRunner = GatewayNetworkRunner(gateway)

    // Reads the host through NetworkGateway (InteractiveUi or BatchScan), bypassing stale
    // backend caches while still respecting rate-limit cooldowns and Narrow Gate 1 signals.
    @Suppress("ReturnCount")
    override suspend fun refetch(spec: DownloadSpec): DownloadSpec? {
        if (!GithubAssetAuth.isGithubHost(spec.asset.downloadUrl)) return null
        val isBackground = currentCoroutineContext().isBackgroundRequestActive()
        val trafficClass =
            if (isBackground) NetworkTrafficClass.BatchScan else NetworkTrafficClass.InteractiveUi
        val demand =
            if (isBackground) TaskDemand.SpareCapacityOnly else TaskDemand.ForegroundNeeded
        val source =
            if (isBackground) NetworkSource.UpdateCheck else NetworkSource.Details

        val releases =
            try {
                gatewayRunner
                    .runGithubResult(
                        owner = "asset-refetch",
                        operationId = "refetch:${spec.repoOwner}/${spec.repoName}:${spec.asset.name}",
                        source = source,
                        trafficClass = trafficClass,
                        demand = demand,
                        userInitiated = !isBackground,
                    ) {
                        httpClient().executeRequest<List<ReleaseNetwork>> {
                            get("/repos/${spec.repoOwner}/${spec.repoName}/releases") {
                                header(HttpHeaders.Accept, "application/vnd.github+json")
                                parameter("per_page", RELEASE_WINDOW)
                            }
                        }
                    }.onFailure { e ->
                        logger.error(
                            "Asset refetch failed for ${spec.repoOwner}/${spec.repoName}: ${e.message}",
                        )
                    }.getOrNull()
                    ?: return null
            } catch (e: CancellationException) {
                throw e
            } catch (e: GatewayAccessDeniedException) {
                logger.warn("Asset refetch blocked by gateway for ${spec.repoOwner}/${spec.repoName}: ${e.reason}")
                return null
            } catch (e: GatewaySwitchHopException) {
                logger.warn("Asset refetch refused by gateway for ${spec.repoOwner}/${spec.repoName}: ${e.reason}")
                return null
            } catch (e: GatewayRefusedException) {
                logger.warn("Asset refetch refused by gateway for ${spec.repoOwner}/${spec.repoName}: ${e.reason}")
                return null
            } catch (e: IOException) {
                logger.error(
                    "Asset refetch failed for ${spec.repoOwner}/${spec.repoName}: ${e.message}",
                )
                return null
            }

        val window = releases.filter { it.draft != true }.map { it.toDomain() }
        return assetReplacementFor(spec, window)
    }

    private companion object {
        const val RELEASE_WINDOW = 10
    }
}

// Same release first, then the newest release carrying an asset of the same name. A different
// name would be a different download, not a retry. Pre-releases count, since a test build is one.
// Null means nothing moved.
internal fun assetReplacementFor(
    spec: DownloadSpec,
    window: List<GithubRelease>,
): DownloadSpec? {
    val inSameRelease =
        window
            .firstOrNull { it.tagName == spec.releaseTag }
            ?.assets
            ?.firstOrNull { it.name == spec.asset.name }
    if (inSameRelease != null) {
        return if (inSameRelease.downloadUrl == spec.asset.downloadUrl) {
            null
        } else {
            spec.copy(asset = inSameRelease)
        }
    }

    val replacementRelease =
        window
            .sortedByDescending { it.publishedAt }
            .firstOrNull { release -> release.assets.any { it.name == spec.asset.name } }
            ?: return null
    val replacement = replacementRelease.assets.first { it.name == spec.asset.name }
    if (replacement.downloadUrl == spec.asset.downloadUrl) return null

    return spec.copy(
        asset = replacement,
        releaseTag = replacementRelease.tagName,
        releaseId = replacementRelease.id,
    )
}

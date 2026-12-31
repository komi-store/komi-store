package zed.rainxch.core.data.repository

import co.touchlab.kermit.Logger
import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import zed.rainxch.core.data.dto.GitHubStarredResponse
import zed.rainxch.core.data.local.db.dao.StarredRepoDao
import zed.rainxch.core.data.network.BackendApiClient
import zed.rainxch.core.data.network.GatewayNetworkRunner
import zed.rainxch.core.domain.model.error.RateLimitException
import zed.rainxch.core.domain.model.system.Platform
import zed.rainxch.core.domain.scheduling.GatewayAccessDeniedException
import zed.rainxch.core.domain.scheduling.GatewayAccessNotice
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Clock

internal class StarredReleaseValidator(
    private val starredRepoDao: StarredRepoDao,
    private val platform: Platform,
    private val backendApiClient: BackendApiClient,
    private val networkRunner: GatewayNetworkRunner,
    private val httpClientProvider: () -> HttpClient,
    private val scopeProvider: () -> CoroutineScope,
) {
    private val inFlight = MutableStateFlow(0)

    @Suppress("TooGenericExceptionCaught")
    fun schedule(
        targets: List<GitHubStarredResponse>,
        signedIn: Boolean,
    ) {
        if (targets.isEmpty()) return
        inFlight.update { it + 1 }
        scopeProvider().launch {
            try {
                validateBatch(targets, signedIn)
            } catch (e: CancellationException) {
                throw e
            } catch (e: GatewayAccessDeniedException) {
                Logger.w(e) { "Starred release validation stopped (${e.notice})" }
            } catch (e: Exception) {
                Logger.w(e) { "Starred release validation failed" }
            } finally {
                inFlight.update { it - 1 }
            }
        }
    }

    suspend fun awaitIdle() {
        inFlight.first { it == 0 }
    }

    private suspend fun validateBatch(
        targets: List<GitHubStarredResponse>,
        signedIn: Boolean,
    ) {
        val semaphore = Semaphore(networkRunner.batchConcurrencyCap())
        val aborted = AtomicBoolean(false)
        coroutineScope {
            targets
                .map { repo ->
                    async {
                        semaphore.withPermit {
                            if (aborted.get()) return@withPermit
                            try {
                                validateSingle(repo, signedIn)
                            } catch (e: CancellationException) {
                                aborted.set(true)
                                throw e
                            } catch (e: GatewayAccessDeniedException) {
                                if (e.notice == GatewayAccessNotice.AuthRequired) {
                                    aborted.set(true)
                                }
                                throw e
                            }
                        }
                    }
                }.awaitAll()
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun validateSingle(
        repo: GitHubStarredResponse,
        signedIn: Boolean,
    ) {
        val check =
            try {
                checkStarredRepoValidAssets(
                    owner = repo.owner.login,
                    repo = repo.name,
                    signedIn = signedIn,
                    networkRunner = networkRunner,
                    backendApiClient = backendApiClient,
                    httpClient = httpClientProvider(),
                    matcher = { assetName -> matchesStarredPlatformAsset(platform, assetName) },
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: GatewayAccessDeniedException) {
                if (e.notice == GatewayAccessNotice.AuthRequired) throw e
                Logger.w(e) { "Starred release validation denied for ${repo.owner.login}/${repo.name}" }
                null
            } catch (e: RateLimitException) {
                Logger.w(e) { "Starred release validation rate limited for ${repo.owner.login}/${repo.name}" }
                null
            } catch (e: Exception) {
                Logger.w(e) { "Failed to validate starred release for ${repo.owner.login}/${repo.name}" }
                null
            }
        val release = check?.release
        if (check != null && release == null) {
            starredRepoDao.markNothingToInstall(repo.id)
        } else if (release != null) {
            starredRepoDao.updateLatestVersion(
                repoId = repo.id,
                version = release.version,
                releaseUrl = release.url,
                timestamp = Clock.System.now().toEpochMilliseconds(),
            )
        }
    }
}

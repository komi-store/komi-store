package zed.rainxch.devprofile.data.repository

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.headers
import io.ktor.client.request.parameter
import io.ktor.client.request.url
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import zed.rainxch.core.data.data_source.TokenStore
import zed.rainxch.core.data.network.BackendApiClient
import zed.rainxch.core.data.network.GatewayNetworkRunner
import zed.rainxch.core.data.network.GitHubClientProvider
import zed.rainxch.core.data.network.HttpStatusException
import zed.rainxch.core.data.network.shouldFallbackToGithubOrRethrow
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.data.scheduling.NetworkSource
import zed.rainxch.core.data.scheduling.NetworkTrafficClass
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.error.RateLimitException
import zed.rainxch.core.domain.model.error.RateLimitInfo
import zed.rainxch.core.domain.model.installation.isReallyInstalled
import zed.rainxch.core.domain.model.system.Platform
import zed.rainxch.core.domain.repository.FavouritesRepository
import zed.rainxch.core.domain.repository.InstalledAppsRepository
import zed.rainxch.core.domain.scheduling.GatewayAccessDeniedException
import zed.rainxch.core.domain.scheduling.TaskDemand
import zed.rainxch.core.domain.utils.isLinuxInstaller
import zed.rainxch.core.domain.utils.isWindowsInstaller
import zed.rainxch.devprofile.data.dto.ContributionsResponse
import zed.rainxch.devprofile.data.dto.GitHubRepoResponse
import zed.rainxch.devprofile.data.dto.GitHubUserResponse
import zed.rainxch.devprofile.data.mappers.toDeveloperProfile
import zed.rainxch.devprofile.data.mappers.toDomain
import zed.rainxch.devprofile.data.mappers.toGitHubRepoResponse
import zed.rainxch.devprofile.domain.model.ContributionCalendar
import zed.rainxch.devprofile.domain.model.ContributionDay
import zed.rainxch.devprofile.domain.model.DeveloperProfile
import zed.rainxch.devprofile.domain.model.DeveloperRepositories
import zed.rainxch.devprofile.domain.model.DeveloperRepository
import zed.rainxch.devprofile.domain.repository.DeveloperProfileRepository

class DeveloperProfileRepositoryImpl(
    private val clientProvider: GitHubClientProvider,
    private val backendApiClient: BackendApiClient,
    private val platform: Platform,
    private val installedAppsRepository: InstalledAppsRepository,
    private val favouritesRepository: FavouritesRepository,
    private val logger: KomiStoreLogger,
    gateway: NetworkGateway? = null,
    private val tokenStore: TokenStore? = null,
) : DeveloperProfileRepository {
    private val httpClient: HttpClient get() = clientProvider.client
    private val networkRunner = GatewayNetworkRunner(gateway)

    private suspend fun isSignedIn(): Boolean =
        try {
            tokenStore
                ?.currentToken()
                ?.accessToken
                ?.trim()
                ?.isNotEmpty() == true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }

    override suspend fun getDeveloperProfile(username: String): Result<DeveloperProfile> {
        return withContext(Dispatchers.IO) {
            val signedIn = isSignedIn()
            val backendResult =
                networkRunner.runBackendResult(
                    owner = OWNER,
                    operationId = "dev-profile:$username",
                    source = NetworkSource.Details,
                    trafficClass = NetworkTrafficClass.InteractiveUi,
                    demand = TaskDemand.ForegroundNeeded,
                    hasNextHop = signedIn,
                ) {
                    backendApiClient.getUser(username)
                }
            backendResult.fold(
                onSuccess = { return@withContext Result.success(it.toDeveloperProfile()) },
                onFailure = { error ->
                    if (!shouldFallbackToGithubOrRethrow(error, isSignedIn = signedIn)) {
                        return@withContext Result.failure(error)
                    }
                },
            )

            try {
                networkRunner.runGithubHttp(
                    owner = OWNER,
                    operationId = "dev-profile-gh:$username",
                    source = NetworkSource.Details,
                    trafficClass = NetworkTrafficClass.InteractiveUi,
                    demand = TaskDemand.ForegroundNeeded,
                    request = { httpClient.get("/users/$username") },
                    decode = { response ->
                        if (!response.status.isSuccess()) {
                            HttpStatusException
                                .fromResponse(response)
                                .toRateLimitExceptionOrNull()
                                ?.let { throw it }
                            Result.failure(
                                Exception("Failed to fetch developer profile: ${response.status.description}"),
                            )
                        } else {
                            val userResponse: GitHubUserResponse = response.body()
                            Result.success(userResponse.toDomain())
                        }
                    },
                )
            } catch (e: RateLimitException) {
                throw e
            } catch (e: CancellationException) {
                throw e
            } catch (e: GatewayAccessDeniedException) {
                throw e
            } catch (e: Exception) {
                logger.error("Failed to fetch developer profile for $username")
                Result.failure(e)
            }
        }
    }

    override suspend fun getContributionCalendar(username: String): Result<ContributionCalendar> =
        withContext(Dispatchers.IO) {
            try {
                networkRunner.runHostHttp(
                    host = CONTRIBUTIONS_HOST,
                    credentialGroup = "contributions:$CONTRIBUTIONS_HOST",
                    sourceKey = "contributions:$CONTRIBUTIONS_HOST",
                    owner = OWNER,
                    operationId = "dev-contrib:$username",
                    source = NetworkSource.Details,
                    trafficClass = NetworkTrafficClass.InteractiveUi,
                    demand = TaskDemand.NormalProgress,
                    request = {
                        httpClient.get {
                            url("https://$CONTRIBUTIONS_HOST/v4/$username?y=last")
                            headers { remove("X-GitHub-Token") }
                        }
                    },
                    decode = { response ->
                        if (!response.status.isSuccess()) {
                            Result.failure(
                                Exception("Failed to fetch contributions: ${response.status.description}"),
                            )
                        } else {
                            val body: ContributionsResponse = response.body()
                            val days =
                                body.contributions.map {
                                    ContributionDay(date = it.date, count = it.count, level = it.level)
                                }
                            val total = body.total["lastYear"] ?: body.total.values.firstOrNull() ?: 0
                            Result.success(ContributionCalendar(totalLastYear = total, days = days))
                        }
                    },
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warn("Failed to fetch contributions for $username: ${e.message}")
                Result.failure(e)
            }
        }

    override suspend fun getDeveloperRepositories(username: String): Result<DeveloperRepositories> {
        return withContext(Dispatchers.IO) {
            val signedIn = isSignedIn()
            try {
                val allRepos = mutableListOf<GitHubRepoResponse>()
                var page = 1
                val perPage = 100
                var useBackend = true

                while (true) {
                    val pageRepos: List<GitHubRepoResponse> =
                        if (useBackend) {
                            val backendResult =
                                networkRunner.runBackendResult(
                                    owner = OWNER,
                                    operationId = "dev-repos:$username:$page",
                                    source = NetworkSource.Details,
                                    trafficClass = NetworkTrafficClass.InteractiveUi,
                                    demand = TaskDemand.ForegroundNeeded,
                                    hasNextHop = signedIn,
                                ) {
                                    backendApiClient.getUserRepos(
                                        username = username,
                                        page = page,
                                        perPage = perPage,
                                        sort = "updated",
                                        type = "owner",
                                    )
                                }
                            val mapped =
                                backendResult.fold(
                                    onSuccess = { it.map { repo -> repo.toGitHubRepoResponse() } },
                                    onFailure = { error ->
                                        if (!shouldFallbackToGithubOrRethrow(error, isSignedIn = signedIn)) {
                                            return@withContext Result.failure(error)
                                        }
                                        useBackend = false
                                        null
                                    },
                                )
                            if (mapped != null) {
                                mapped
                            } else {
                                continue
                            }
                        } else {
                            val fetched =
                                networkRunner.runGithubHttp(
                                    owner = OWNER,
                                    operationId = "dev-repos-gh:$username:$page",
                                    source = NetworkSource.Details,
                                    trafficClass = NetworkTrafficClass.InteractiveUi,
                                    demand = TaskDemand.ForegroundNeeded,
                                    request = {
                                        httpClient.get("/users/$username/repos") {
                                            parameter("per_page", perPage)
                                            parameter("page", page)
                                            parameter("type", "owner")
                                            parameter("sort", "updated")
                                            parameter("direction", "desc")
                                        }
                                    },
                                    decode = { response ->
                                        if (!response.status.isSuccess()) {
                                            HttpStatusException
                                                .fromResponse(response)
                                                .toRateLimitExceptionOrNull()
                                                ?.let { throw it }
                                            Result.failure<List<GitHubRepoResponse>>(
                                                Exception("Failed to fetch repositories: ${response.status.description}"),
                                            )
                                        } else {
                                            Result.success(response.body<List<GitHubRepoResponse>>())
                                        }
                                    },
                                )
                            fetched.getOrElse { return@withContext Result.failure(it) }
                        }

                    if (pageRepos.isEmpty()) break

                    allRepos.addAll(pageRepos.filter { !it.archived && !it.fork })

                    if (pageRepos.size < perPage) break
                    page++
                }

                val allFavorites = favouritesRepository.getAllFavorites().first()
                val favoriteIds = allFavorites.map { it.repoId }.toSet()

                val processedRepos =
                    coroutineScope {
                        val semaphore = Semaphore(networkRunner.batchConcurrencyCap())
                        val deferredResults =
                            allRepos.mapIndexed { index, repo ->
                                async {
                                    semaphore.withPermit {
                                        processRepository(repo, favoriteIds, isReleaseChecked = index < MAX_RELEASE_CHECKS)
                                    }
                                }
                            }
                        deferredResults.awaitAll()
                    }

                Result.success(
                    DeveloperRepositories(
                        repositories = processedRepos.map { it.repository },
                        refusal = processedRepos.firstNotNullOfOrNull { it.refusal },
                    ),
                )
            } catch (e: RateLimitException) {
                throw e
            } catch (e: CancellationException) {
                throw e
            } catch (e: GatewayAccessDeniedException) {
                throw e
            } catch (e: Exception) {
                logger.error("Failed to fetch repositories for $username")
                Result.failure(e)
            }
        }
    }

    private suspend fun processRepository(
        repo: GitHubRepoResponse,
        favoriteIds: Set<Long>,
        isReleaseChecked: Boolean,
    ): ProcessedRepository {
        val installedApps = installedAppsRepository.getAppsByRepoId(repo.id)
        val isFavorite = favoriteIds.contains(repo.id)

        var refusal: Exception? = null
        val info =
            try {
                if (isReleaseChecked) {
                    checkReleaseInfo(
                        owner = repo.fullName.split("/")[0],
                        repoName = repo.name,
                    )
                } else {
                    ReleaseInfo.EMPTY
                }
            } catch (e: RateLimitException) {
                refusal = e
                ReleaseInfo.EMPTY
            } catch (e: GatewayAccessDeniedException) {
                refusal = e
                ReleaseInfo.EMPTY
            }

        return ProcessedRepository(
            repository =
                repo.toDomain(
                    hasReleases = info.hasReleases,
                    hasInstallableAssets = info.hasInstallable,
                    isInstalled = installedApps.any { isReallyInstalled(it.isPendingInstall, it.installedVersion) },
                    isFavorite = isFavorite,
                    latestVersion = info.latestVersion,
                    latestReleaseAt = info.publishedAt,
                ),
            refusal = refusal,
        )
    }

    private class ProcessedRepository(
        val repository: DeveloperRepository,
        val refusal: Exception?,
    )

    private data class ReleaseInfo(
        val hasReleases: Boolean,
        val hasInstallable: Boolean,
        val latestVersion: String?,
        val publishedAt: String?,
    ) {
        companion object {
            val EMPTY = ReleaseInfo(false, false, null, null)
        }
    }

    @Suppress("LongMethod", "CyclomaticComplexMethod", "ReturnCount", "ThrowsCount")
    private suspend fun checkReleaseInfo(
        owner: String,
        repoName: String,
    ): ReleaseInfo {
        val signedIn = isSignedIn()
        val backendResult =
            networkRunner.runBackendResult(
                owner = OWNER,
                operationId = "dev-rel:$owner/$repoName",
                source = NetworkSource.Details,
                trafficClass = NetworkTrafficClass.BatchScan,
                demand = TaskDemand.SpareCapacityOnly,
                hasNextHop = signedIn,
            ) {
                backendApiClient.getReleases(owner, repoName, perPage = 10)
            }
        backendResult.fold(
            onSuccess = { releases ->
                val stableRelease = releases.firstOrNull { it.draft != true && it.prerelease != true }
                if (stableRelease == null) {
                    return ReleaseInfo(releases.isNotEmpty(), false, null, null)
                }
                val hasInstallable =
                    stableRelease.assets.any { asset ->
                        val name = asset.name.lowercase()
                        when (platform) {
                            Platform.ANDROID -> {
                                name.endsWith(".apk")
                            }

                            Platform.WINDOWS -> {
                                isWindowsInstaller(name)
                            }

                            Platform.MACOS -> {
                                name.endsWith(".dmg") || name.endsWith(".pkg")
                            }

                            Platform.LINUX -> {
                                isLinuxInstaller(name)
                            }
                        }
                    }
                return ReleaseInfo(
                    hasReleases = true,
                    hasInstallable = hasInstallable,
                    latestVersion = stableRelease.tagName,
                    publishedAt = stableRelease.publishedAt,
                )
            },
            onFailure = { error ->
                if (!shouldFallbackToGithubOrRethrow(error, isSignedIn = signedIn)) {
                    return ReleaseInfo.EMPTY
                }
            },
        )

        return try {
            val releases =
                networkRunner.runGithubHttp(
                    owner = OWNER,
                    operationId = "dev-rel-gh:$owner/$repoName",
                    source = NetworkSource.Details,
                    trafficClass = NetworkTrafficClass.BatchScan,
                    demand = TaskDemand.SpareCapacityOnly,
                    request = {
                        httpClient.get("/repos/$owner/$repoName/releases") {
                            parameter("per_page", 10)
                        }
                    },
                    decode = { response ->
                        if (!response.status.isSuccess()) {
                            HttpStatusException
                                .fromResponse(response)
                                .toRateLimitExceptionOrNull()
                                ?.let { throw it }
                            null
                        } else {
                            response.body<List<ReleaseNetworkModel>>()
                        }
                    },
                ) ?: return ReleaseInfo.EMPTY

            val stableRelease =
                releases.firstOrNull {
                    it.draft != true && it.prerelease != true
                }

            if (stableRelease == null) {
                return ReleaseInfo(releases.isNotEmpty(), false, null, null)
            }

            val hasInstallableAssets =
                stableRelease.assets.any { asset ->
                    val name = asset.name.lowercase()
                    when (platform) {
                        Platform.ANDROID -> {
                            name.endsWith(".apk")
                        }

                        Platform.WINDOWS -> {
                            isWindowsInstaller(name)
                        }

                        Platform.MACOS -> {
                            name.endsWith(".dmg") || name.endsWith(".pkg")
                        }

                        Platform.LINUX -> {
                            isLinuxInstaller(name)
                        }
                    }
                }

            ReleaseInfo(
                hasReleases = true,
                hasInstallable = hasInstallableAssets,
                latestVersion = stableRelease.tagName,
                publishedAt = stableRelease.publishedAt,
            )
        } catch (e: RateLimitException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: GatewayAccessDeniedException) {
            throw e
        } catch (e: Exception) {
            logger.warn("Failed to check releases for $owner/$repoName : ${e.message}")
            ReleaseInfo.EMPTY
        }
    }

    @Serializable
    private data class ReleaseNetworkModel(
        val assets: List<AssetNetworkModel>,
        val draft: Boolean? = null,
        val prerelease: Boolean? = null,
        @SerialName("tag_name") val tagName: String,
        @SerialName("published_at") val publishedAt: String? = null,
    )

    @Serializable
    private data class AssetNetworkModel(
        val name: String,
    )

    private companion object {
        const val OWNER = "DeveloperProfileRepository"
        const val CONTRIBUTIONS_HOST = "github-contributions-api.jogruber.de"

        // A large organisation has more repos than the backend answers in a minute, and the list comes last updated first.
        const val MAX_RELEASE_CHECKS = 100
    }
}

private fun HttpStatusException.toRateLimitExceptionOrNull(): RateLimitException? {
    if (!isRateLimitedResponse) return null
    return RateLimitException(
        rateLimitInfo =
            RateLimitInfo(
                limit = limit ?: 0,
                remaining = remaining ?: 0,
                resetTimestamp = resetEpochSeconds ?: 0L,
                resource = "dev-profile",
                retryAfterSeconds = retryAfterSeconds,
                serverDateHeader = httpDateHeader,
                retryAfterHeader = retryAfterHeader,
            ),
    )
}

@file:OptIn(ExperimentalTime::class)

package zed.rainxch.core.data.repository

import co.touchlab.kermit.Logger
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.put
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import zed.rainxch.core.data.data_source.TokenStore
import zed.rainxch.core.data.dto.GitHubStarredResponse
import zed.rainxch.core.data.dto.GitHubStarredResponseWithTimestamp
import zed.rainxch.core.data.dto.parseStarredPage
import zed.rainxch.core.data.local.db.dao.InstalledAppDao
import zed.rainxch.core.data.local.db.dao.StarredRepoDao
import zed.rainxch.core.data.local.db.entities.InstalledAppEntity
import zed.rainxch.core.data.mappers.toDomain
import zed.rainxch.core.data.mappers.toEntity
import zed.rainxch.core.data.network.BackendApiClient
import zed.rainxch.core.data.network.GatewayNetworkRunner
import zed.rainxch.core.data.network.GitHubClientProvider
import zed.rainxch.core.data.network.HttpStatusException
import zed.rainxch.core.data.network.gitHubJson
import zed.rainxch.core.data.network.shouldFallbackToGithubOrRethrow
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.data.scheduling.NetworkSource
import zed.rainxch.core.data.scheduling.NetworkTrafficClass
import zed.rainxch.core.domain.model.error.RateLimitException
import zed.rainxch.core.domain.model.error.RateLimitInfo
import zed.rainxch.core.domain.model.repository.StarredPage
import zed.rainxch.core.domain.model.system.Platform
import zed.rainxch.core.domain.repository.StarredRepository
import zed.rainxch.core.domain.scheduling.GatewayAccessDeniedException
import zed.rainxch.core.domain.scheduling.GatewayAccessNotice
import zed.rainxch.core.domain.scheduling.TaskDemand
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.time.ExperimentalTime
import kotlin.time.Instant
import zed.rainxch.core.domain.model.repository.StarredRepository as StarredRepoModel

@Suppress("TooManyFunctions")
class StarredRepositoryImpl(
    private val starredRepoDao: StarredRepoDao,
    private val installedAppsDao: InstalledAppDao,
    private val platform: Platform,
    private val clientProvider: GitHubClientProvider? = null,
    private val backendApiClient: BackendApiClient,
    gateway: NetworkGateway? = null,
    private val tokenStore: TokenStore? = null,
    private val httpClientOverride: HttpClient? = null,
    private val validationScope: CoroutineScope? = null,
) : StarredRepository {
    private val httpClient: HttpClient
        get() =
            httpClientOverride ?: clientProvider?.client
                ?: error("StarredRepositoryImpl requires a clientProvider or an httpClientOverride")

    private val networkRunner = GatewayNetworkRunner(gateway)
    private val ownedValidationScope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.IO) }
    private val releaseValidationInFlight = MutableStateFlow(0)
    private val streamingRoundLock = Mutex()
    private val streamingSeenRepoIds = mutableSetOf<Long>()
    private var streamingRoundActive = false

    companion object {
        private const val OWNER = "StarredRepository"
        private const val SYNC_THRESHOLD_MS = 24 * 60 * 60 * 1000L
        private const val STARRED_MEDIA_TYPE = "application/vnd.github.star+json"
        private const val STARRED_PAGE_SIZE = 50
    }

    override fun getAllStarred(): Flow<List<StarredRepoModel>> =
        starredRepoDao
            .getAllStarred()
            .map { it.map { entity -> entity.toDomain() } }

    override suspend fun isStarred(repoId: Long): Boolean = starredRepoDao.isStarred(repoId)

    override suspend fun setStarred(
        owner: String,
        repo: String,
        starred: Boolean,
    ): Result<Unit> =
        withContext(Dispatchers.IO) {
            try {
                networkRunner.runGithubHttp(
                    owner = OWNER,
                    operationId = "starred-set:$owner/$repo",
                    source = NetworkSource.Details,
                    trafficClass = NetworkTrafficClass.InteractiveUi,
                    demand = TaskDemand.ForegroundNeeded,
                    userInitiated = true,
                    request = {
                        if (starred) {
                            httpClient.put("/user/starred/$owner/$repo") {
                                header("Content-Length", "0")
                            }
                        } else {
                            httpClient.delete("/user/starred/$owner/$repo")
                        }
                    },
                    decode = { response ->
                        when {
                            response.status.isSuccess() -> {
                                Result.success(Unit)
                            }

                            response.status.value == 401 -> {
                                Result.failure(Exception("Authentication required. Please sign in with GitHub."))
                            }

                            else -> {
                                Result.failure(Exception("Failed to update star: ${response.status.description}"))
                            }
                        }
                    },
                )
            } catch (e: RateLimitException) {
                Result.failure(e)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    override suspend fun syncStarredPage(
        page: Int,
        forceRefresh: Boolean,
    ): Result<StarredPage> =
        withContext(Dispatchers.IO) {
            try {
                val pageToLoad = page.coerceAtLeast(1)
                val signedIn = isSignedIn()
                val payload =
                    fetchSelfPage(pageToLoad, forceRefresh, signedIn).getOrElse {
                        return@withContext Result.failure(it)
                    }
                Result.success(
                    StarredPage(
                        page = payload.page,
                        repositories = payload.repositories,
                        hasMore = payload.hasMore,
                    ),
                )
            } catch (e: RateLimitException) {
                Result.failure(e)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.e(e) { "Failed to fetch starred page $page" }
                Result.failure(e)
            }
        }

    override suspend fun fetchStarredForUsername(username: String): Result<List<StarredRepoModel>> =
        withContext(Dispatchers.IO) {
            try {
                val sanitized = username.trim().trimStart('@')
                if (sanitized.isEmpty()) {
                    return@withContext Result.failure(IllegalArgumentException("Username is empty"))
                }
                val signedIn = isSignedIn()
                val allRepos = mutableListOf<StarredRepoModel>()
                var page = 1
                while (true) {
                    val payload =
                        fetchUserPage(sanitized, page, signedIn).getOrElse {
                            return@withContext Result.failure(it)
                        }
                    allRepos.addAll(payload.repositories)
                    if (!payload.hasMore) break
                    page++
                }
                Result.success(allRepos)
            } catch (e: RateLimitException) {
                Result.failure(e)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.e(e) { "Failed to fetch starred for username" }
                Result.failure(e)
            }
        }

    override suspend fun fetchStarredPageForUsername(
        username: String,
        page: Int,
    ): Result<StarredPage> =
        withContext(Dispatchers.IO) {
            try {
                val sanitized = username.trim().trimStart('@')
                if (sanitized.isEmpty()) {
                    return@withContext Result.failure(IllegalArgumentException("Username is empty"))
                }
                val pageToLoad = page.coerceAtLeast(1)
                val payload =
                    fetchUserPage(sanitized, pageToLoad, isSignedIn()).getOrElse {
                        return@withContext Result.failure(it)
                    }
                Result.success(
                    StarredPage(
                        page = payload.page,
                        repositories = payload.repositories,
                        hasMore = payload.hasMore,
                    ),
                )
            } catch (e: RateLimitException) {
                Result.failure(e)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.e(e) { "Failed to fetch starred page for username" }
                Result.failure(e)
            }
        }

    override suspend fun getLastSyncTime(): Long? = starredRepoDao.getLastSyncTime()

    override suspend fun needsSync(): Boolean {
        val lastSync = getLastSyncTime() ?: return true
        val now = Clock.System.now().toEpochMilliseconds()
        return (now - lastSync) > SYNC_THRESHOLD_MS
    }

    override suspend fun syncStarredRepos(forceRefresh: Boolean): Result<Unit> =
        withContext(Dispatchers.IO) {
            try {
                if (!forceRefresh && !needsSync()) {
                    return@withContext Result.success(Unit)
                }

                val signedIn = isSignedIn()
                val seenRepoIds = mutableSetOf<Long>()
                var page = 1
                while (true) {
                    val payload =
                        fetchSelfPage(page, forceRefresh, signedIn).getOrElse {
                            return@withContext Result.failure(it)
                        }
                    seenRepoIds.addAll(payload.repoIds)
                    if (!payload.hasMore) break
                    page++
                }

                // Keep the streaming rows written by each page; only prune rows that are no
                // longer starred once the full compatibility sync has seen every page.
                if (seenRepoIds.isEmpty()) {
                    starredRepoDao.clearAll()
                } else {
                    val staleIds =
                        starredRepoDao
                            .getAllStarred()
                            .firstOrNull()
                            .orEmpty()
                            .map { it.repoId }
                            .filter { it !in seenRepoIds }
                    staleIds.forEach { staleId -> starredRepoDao.deleteStarredById(staleId) }
                }
                Result.success(Unit)
            } catch (e: RateLimitException) {
                Result.failure(e)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.e(e) { "Failed to sync starred repos" }
                Result.failure(e)
            }
        }

    private suspend fun fetchSelfPage(
        page: Int,
        forceRefresh: Boolean,
        signedIn: Boolean,
    ): Result<StarredPagePayload> {
        val rawResult =
            fetchStarredPageRows(
                path = "/user/starred",
                operationId = "starred-sync:$page",
                page = page,
                userInitiated = forceRefresh && page == 1,
                signedIn = signedIn,
            )
        val raw = rawResult.getOrElse { return Result.failure(it) }
        val payload = persistSelfPage(page, raw, signedIn)
        payload.onSuccess { pagePayload ->
            recordStreamingPage(page, pagePayload.repoIds, pagePayload.hasMore)
        }
        return payload
    }

    private suspend fun recordStreamingPage(
        page: Int,
        repoIds: List<Long>,
        hasMore: Boolean,
    ) {
        streamingRoundLock.withLock {
            if (page == 1) {
                streamingSeenRepoIds.clear()
                streamingRoundActive = true
            }
            if (!streamingRoundActive) return@withLock
            streamingSeenRepoIds.addAll(repoIds)
            if (!hasMore) {
                pruneStarredNotIn(streamingSeenRepoIds)
                streamingSeenRepoIds.clear()
                streamingRoundActive = false
            }
        }
    }

    private suspend fun pruneStarredNotIn(seenRepoIds: Set<Long>) {
        if (seenRepoIds.isEmpty()) {
            starredRepoDao.clearAll()
            return
        }
        val staleIds =
            starredRepoDao
                .getAllStarred()
                .firstOrNull()
                .orEmpty()
                .map { it.repoId }
                .filter { it !in seenRepoIds }
        staleIds.forEach { staleId -> starredRepoDao.deleteStarredById(staleId) }
    }

    private suspend fun fetchUserPage(
        username: String,
        page: Int,
        signedIn: Boolean,
    ): Result<StarredPagePayload> {
        val rawResult =
            fetchStarredPageRows(
                path = "/users/$username/starred",
                operationId = "starred-user:$username:$page",
                page = page,
                userInitiated = false,
                signedIn = signedIn,
            )
        val raw = rawResult.getOrElse { return Result.failure(it) }
        val now = Clock.System.now().toEpochMilliseconds()
        val repositories = raw.map { wrapped -> buildUserRepository(wrapped, now) }
        return Result.success(
            StarredPagePayload(
                page = page,
                repositories = repositories,
                hasMore = raw.size >= STARRED_PAGE_SIZE,
                repoIds = repositories.map { it.repoId },
            ),
        )
    }

    @Suppress("LongParameterList")
    private suspend fun fetchStarredPageRows(
        path: String,
        operationId: String,
        page: Int,
        userInitiated: Boolean,
        signedIn: Boolean,
    ): Result<List<GitHubStarredResponseWithTimestamp>> =
        try {
            val rows =
                networkRunner.runGithubHttp(
                    owner = OWNER,
                    operationId = operationId,
                    source = NetworkSource.Browse,
                    trafficClass = NetworkTrafficClass.BatchScan,
                    demand = TaskDemand.NormalProgress,
                    userInitiated = userInitiated,
                    isSignedInOverride = signedIn,
                    request = {
                        httpClient.get(path) {
                            header(HttpHeaders.Accept, STARRED_MEDIA_TYPE)
                            parameter("per_page", STARRED_PAGE_SIZE)
                            parameter("page", page)
                        }
                    },
                    decode = { response ->
                        if (!response.status.isSuccess()) {
                            val statusError = HttpStatusException.fromResponse(response)
                            if (statusError.isRateLimitedResponse) {
                                throw statusError.toRateLimitException()
                            }
                            throw statusError
                        }
                        parseStarredPage(gitHubJson, response.body())
                    },
                )
            Result.success(rows)
        } catch (e: CancellationException) {
            throw e
        } catch (e: RateLimitException) {
            Result.failure(e)
        } catch (e: HttpStatusException) {
            Result.failure(e)
        } catch (e: Exception) {
            Result.failure(e)
        }

    private suspend fun persistSelfPage(
        page: Int,
        raw: List<GitHubStarredResponseWithTimestamp>,
        signedIn: Boolean,
    ): Result<StarredPagePayload> {
        val now = Clock.System.now().toEpochMilliseconds()
        val existingById =
            if (raw.isEmpty()) {
                emptyMap()
            } else {
                raw
                    .map { it.repo.id }
                    .distinct()
                    .associateWith { repoId -> starredRepoDao.getStarredById(repoId) }
            }
        val repositories = mutableListOf<StarredRepoModel>()
        val validationTargets = mutableListOf<GitHubStarredResponse>()
        for (wrapped in raw) {
            val repo = wrapped.repo
            val existing = existingById[repo.id]
            val repoUpdatedAt =
                repo.updatedAt.toEpochMillisecondsOrNull() ?: repo.pushedAt.toEpochMillisecondsOrNull()
            val cacheReusable =
                existing != null && (repoUpdatedAt == null || repoUpdatedAt <= existing.lastSyncedAt)
            val hasCachedRelease =
                existing != null && (existing.latestVersion != null || existing.latestReleaseUrl != null)
            val reuseCached = cacheReusable && hasCachedRelease
            val model =
                buildStarredRepository(
                    wrapped = wrapped,
                    installedApps = installedAppsDao.getAppsByRepoId(repo.id),
                    latestVersion = if (cacheReusable) existing.latestVersion else null,
                    latestReleaseUrl = if (cacheReusable) existing.latestReleaseUrl else null,
                    addedAt = existing?.addedAt ?: now,
                    now = now,
                )
            repositories += model
            if (!reuseCached) {
                validationTargets += repo
            }
        }
        if (repositories.isNotEmpty()) {
            starredRepoDao.insertAllStarred(repositories.map { it.toEntity() })
        }
        scheduleReleaseValidation(validationTargets, signedIn)
        return Result.success(
            StarredPagePayload(
                page = page,
                repositories = repositories,
                hasMore = raw.size >= STARRED_PAGE_SIZE,
                repoIds = repositories.map { it.repoId },
            ),
        )
    }

    private suspend fun buildUserRepository(
        wrapped: GitHubStarredResponseWithTimestamp,
        now: Long,
    ): StarredRepoModel =
        buildStarredRepository(
            wrapped = wrapped,
            installedApps = installedAppsDao.getAppsByRepoId(wrapped.repo.id),
            latestVersion = null,
            latestReleaseUrl = null,
            addedAt = now,
            now = now,
        )

    private fun scheduleReleaseValidation(
        targets: List<GitHubStarredResponse>,
        signedIn: Boolean,
    ) {
        if (targets.isEmpty()) return
        val scope = validationScope ?: ownedValidationScope
        releaseValidationInFlight.update { it + 1 }
        scope.launch {
            try {
                validateReleaseBatch(targets, signedIn)
            } catch (e: CancellationException) {
                throw e
            } catch (e: GatewayAccessDeniedException) {
                Logger.w(e) { "Starred release validation stopped (${e.notice})" }
            } catch (e: Exception) {
                Logger.w(e) { "Starred release validation failed" }
            } finally {
                releaseValidationInFlight.update { it - 1 }
            }
        }
    }

    internal suspend fun awaitReleaseValidation() {
        releaseValidationInFlight.first { it == 0 }
    }

    private suspend fun validateReleaseBatch(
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
                                validateRelease(repo, signedIn)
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

    private suspend fun validateRelease(
        repo: GitHubStarredResponse,
        signedIn: Boolean,
    ) {
        val release =
            try {
                checkForValidAssets(repo.owner.login, repo.name, signedIn)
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
        if (release != null) {
            starredRepoDao.updateLatestVersion(
                repoId = repo.id,
                version = release.version,
                releaseUrl = release.url,
                timestamp = Clock.System.now().toEpochMilliseconds(),
            )
        }
    }

    private suspend fun isSignedIn(): Boolean =
        try {
            tokenStore?.currentToken()?.accessToken?.isNotBlank() == true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }

    private fun matchesPlatform(assetName: String): Boolean {
        val name = assetName.lowercase()
        return when (platform) {
            Platform.ANDROID -> {
                name.endsWith(".apk")
            }

            Platform.WINDOWS -> {
                name.endsWith(".msi") || name.endsWith(".exe")
            }

            Platform.MACOS -> {
                name.endsWith(".dmg") || name.endsWith(".pkg")
            }

            Platform.LINUX -> {
                name.endsWith(".appimage") || name.endsWith(".deb") ||
                    name.endsWith(".rpm") || name.endsWith(".pkg.tar.zst")
            }
        }
    }

    private suspend fun checkForValidAssets(
        owner: String,
        repo: String,
        signedIn: Boolean,
        matcher: (String) -> Boolean = ::matchesPlatform,
    ): StableReleaseInfo? {
        val backendResult =
            networkRunner.runBackendResult(
                owner = OWNER,
                operationId = "starred-rel:$owner/$repo",
                source = NetworkSource.Browse,
                trafficClass = NetworkTrafficClass.BatchScan,
                demand = TaskDemand.SpareCapacityOnly,
                userInitiated = false,
                hasNextHop = signedIn,
            ) {
                backendApiClient.getReleases(owner, repo, perPage = 10)
            }
        if (backendResult.isSuccess) {
            return pickValidStableFromBackend(backendResult.getOrThrow(), matcher)
        }
        val backendError = backendResult.exceptionOrNull()
        val canFallback =
            backendError == null || shouldFallbackToGithubOrRethrow(backendError, signedIn)
        return if (canFallback) {
            checkForValidAssetsFromGithub(owner, repo, signedIn, matcher)
        } else {
            null
        }
    }

    private suspend fun checkForValidAssetsFromGithub(
        owner: String,
        repo: String,
        signedIn: Boolean,
        matcher: (String) -> Boolean,
    ): StableReleaseInfo? =
        try {
            val allReleases =
                networkRunner.runGithubHttp(
                    owner = OWNER,
                    operationId = "starred-rel-gh:$owner/$repo",
                    source = NetworkSource.Browse,
                    trafficClass = NetworkTrafficClass.BatchScan,
                    demand = TaskDemand.SpareCapacityOnly,
                    userInitiated = false,
                    isSignedInOverride = signedIn,
                    request = {
                        httpClient.get("/repos/$owner/$repo/releases") {
                            header("Accept", "application/vnd.github.v3+json")
                            parameter("per_page", 10)
                        }
                    },
                    decode = { response ->
                        if (!response.status.isSuccess()) null else response.body<List<GithubReleaseNetworkModel>>()
                    },
                )
            val stableRelease = allReleases?.firstOrNull { it.draft != true && it.prerelease != true }
            val hasMatch = stableRelease != null && stableRelease.assets.any { asset -> matcher(asset.name) }
            if (hasMatch) {
                StableReleaseInfo(version = stableRelease.tagName, url = stableRelease.htmlUrl)
            } else {
                null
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
}

@Serializable
private data class GithubReleaseNetworkModel(
    val assets: List<AssetNetworkModel>,
    val draft: Boolean? = null,
    val prerelease: Boolean? = null,
    @SerialName("tag_name") val tagName: String? = null,
    @SerialName("html_url") val htmlUrl: String? = null,
    @SerialName("published_at") val publishedAt: String? = null,
)

@Serializable
private data class AssetNetworkModel(
    val name: String,
)

@Suppress("LongParameterList")
private fun buildStarredRepository(
    wrapped: GitHubStarredResponseWithTimestamp,
    installedApps: List<InstalledAppEntity>,
    latestVersion: String?,
    latestReleaseUrl: String?,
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
        latestVersion = latestVersion,
        latestReleaseUrl = latestReleaseUrl,
        starredAt = wrapped.starredAt.toEpochMillisecondsOrNull(),
        addedAt = addedAt,
        lastSyncedAt = now,
    )
}

private data class StarredPagePayload(
    val page: Int,
    val repositories: List<StarredRepoModel>,
    val hasMore: Boolean,
    val repoIds: List<Long>,
)

private data class StableReleaseInfo(
    val version: String?,
    val url: String?,
)

private fun HttpStatusException.toRateLimitException(): RateLimitException =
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

private fun pickValidStableFromBackend(
    releases: List<zed.rainxch.core.data.dto.ReleaseNetwork>,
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

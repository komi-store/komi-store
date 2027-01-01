package zed.rainxch.core.data.repository

import co.touchlab.kermit.Logger
import eu.anifantakis.lib.ksafe.KSafe
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.timeout
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.put
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import zed.rainxch.core.data.data_source.TokenStore
import zed.rainxch.core.data.dto.GitHubStarredResponse
import zed.rainxch.core.data.dto.GitHubStarredResponseWithTimestamp
import zed.rainxch.core.data.dto.parseStarredPage
import zed.rainxch.core.data.local.db.dao.InstalledAppDao
import zed.rainxch.core.data.local.db.dao.StarredRepoDao
import zed.rainxch.core.data.mappers.toDomain
import zed.rainxch.core.data.mappers.toEntity
import zed.rainxch.core.data.network.BackendApiClient
import zed.rainxch.core.data.network.BackgroundRequest
import zed.rainxch.core.data.network.GatewayNetworkRunner
import zed.rainxch.core.data.network.GitHubClientProvider
import zed.rainxch.core.data.network.HttpStatusException
import zed.rainxch.core.data.network.gitHubJson
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.data.scheduling.NetworkSource
import zed.rainxch.core.data.scheduling.NetworkTrafficClass
import zed.rainxch.core.data.secure.safeDelete
import zed.rainxch.core.data.secure.safeGet
import zed.rainxch.core.data.secure.safePut
import zed.rainxch.core.domain.model.error.ActionNotAllowedException
import zed.rainxch.core.domain.model.error.RateLimitException
import zed.rainxch.core.domain.model.error.UserNotFoundException
import zed.rainxch.core.domain.model.repository.StarredPage
import zed.rainxch.core.domain.model.system.Platform
import zed.rainxch.core.domain.repository.StarredRepository
import zed.rainxch.core.domain.scheduling.GatewayAccessDeniedException
import zed.rainxch.core.domain.scheduling.TaskDemand
import kotlin.concurrent.Volatile
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import zed.rainxch.core.domain.model.repository.StarredRepository as StarredRepoModel

@Suppress("TooManyFunctions", "LongParameterList")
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
    private val ksafe: KSafe? = null,
) : StarredRepository {
    private val httpClient: HttpClient
        get() =
            httpClientOverride ?: clientProvider?.client
                ?: error("StarredRepositoryImpl requires a clientProvider or an httpClientOverride")

    private val networkRunner = GatewayNetworkRunner(gateway)
    private val ownedValidationScope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.IO) }
    private val releaseValidator =
        StarredReleaseValidator(
            starredRepoDao = starredRepoDao,
            platform = platform,
            backendApiClient = backendApiClient,
            networkRunner = networkRunner,
            httpClientProvider = { httpClient },
            scopeProvider = { validationScope ?: ownedValidationScope },
        )
    private val streamingRoundLock = Mutex()
    private val streamingSeenRepoIds = mutableSetOf<Long>()
    private var streamingRoundActive = false
    private var streamingExpectedNextPage = 1
    private var streamingLastPageAtMs = 0L
    private var currentRoundGeneration = 0L
    private var streamingRoundGeneration = 0L
    private var backgroundWalkJob: Job? = null

    @Volatile
    private var lastFullSyncAtMs: Long? = null

    @Volatile
    private var lastFullSyncFoundNone: Boolean? = null
    private var starsAccount: Long? = null

    private val userCursorLock = Mutex()
    private var lastUserCursorKey: String? = null
    private val userCursorsByPage = mutableMapOf<Int, String?>()

    init {
        tokenStore?.let { store ->
            (validationScope ?: ownedValidationScope).launch {
                store.tokenFlow().filterNotNull().collect { replaceStarsOfAnotherAccount() }
            }
        }
    }

    companion object {
        private const val OWNER = "StarredRepository"
        private const val SYNC_THRESHOLD_MS = 24 * 60 * 60 * 1000L

        // Stars added or removed on the website shift the pages, so an old unfinished round starts over.
        private const val ROUND_RESUME_LIMIT_MS = 60 * 60 * 1000L
        private const val STARRED_MEDIA_TYPE = "application/vnd.github.star+json"
        private const val STARRED_PAGE_SIZE = 50
        private const val STARRED_PAGE_TIMEOUT_MS = 30_000L
        private const val DELETE_BATCH_SIZE = 500
        private const val K_FULL_SYNC_AT_MS = "starred_full_sync_completed_at_ms"
        private const val K_FULL_SYNC_FOUND_NONE = "starred_full_sync_found_none"
        private const val K_STARS_ACCOUNT = "starred_account"
        private const val HTTP_UNAUTHORIZED = 401
    }

    override fun getAllStarred(): Flow<List<StarredRepoModel>> =
        starredRepoDao
            .getAllStarred()
            .map { it.map { entity -> entity.toDomain() } }

    override suspend fun isStarred(repoId: Long): Boolean = starredRepoDao.isStarred(repoId)

    override suspend fun verifyStarred(
        owner: String,
        repo: String,
    ): Boolean? =
        withContext(Dispatchers.IO + BackgroundRequest()) {
            try {
                starStateOf(httpClient.get("/user/starred/$owner/$repo").status)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.w(e) { "Failed to verify star state for $owner/$repo" }
                null
            }
        }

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

                            response.status.value == HTTP_UNAUTHORIZED -> {
                                Result.failure(Exception("Authentication required. Please sign in with GitHub."))
                            }

                            response.status == HttpStatusCode.Forbidden -> {
                                Result.failure(ActionNotAllowedException())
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
                var cursor: String? = null
                var page = 1
                while (true) {
                    val fetched =
                        fetchUserStarredGraphQlPage(
                            httpClient = httpClient,
                            networkRunner = networkRunner,
                            installedAppsDao = installedAppsDao,
                            username = sanitized,
                            cursor = cursor,
                            page = page,
                            signedIn = signedIn,
                        ).getOrElse {
                            return@withContext Result.failure(it)
                        }
                    allRepos.addAll(fetched.repositories)
                    if (!fetched.hasMore || fetched.nextCursor == null || fetched.nextCursor == cursor) break
                    cursor = fetched.nextCursor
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
            val sanitized = username.trim().trimStart('@')
            if (sanitized.isEmpty()) {
                return@withContext Result.failure(IllegalArgumentException("Username is empty"))
            }
            val pageToLoad = page.coerceAtLeast(1)
            val cursor =
                userCursorLock.withLock {
                    if (pageToLoad == 1 || lastUserCursorKey != sanitized.lowercase()) {
                        lastUserCursorKey = sanitized.lowercase()
                        userCursorsByPage.clear()
                        null
                    } else {
                        userCursorsByPage[pageToLoad]
                    }
                }
            val result = fetchStarredPageByCursorForUsername(sanitized, cursor, pageToLoad)
            result.onSuccess { fetched ->
                userCursorLock.withLock {
                    if (lastUserCursorKey == sanitized.lowercase() && fetched.nextCursor != null) {
                        userCursorsByPage[pageToLoad + 1] = fetched.nextCursor
                    }
                }
            }
            result
        }

    override suspend fun fetchStarredPageByCursorForUsername(
        username: String,
        cursor: String?,
        page: Int,
    ): Result<StarredPage> =
        withContext(Dispatchers.IO) {
            val sanitized = username.trim().trimStart('@')
            if (sanitized.isEmpty()) {
                return@withContext Result.failure(IllegalArgumentException("Username is empty"))
            }
            fetchUserStarredGraphQlPage(
                httpClient = httpClient,
                networkRunner = networkRunner,
                installedAppsDao = installedAppsDao,
                username = sanitized,
                cursor = cursor,
                page = page.coerceAtLeast(1),
                signedIn = isSignedIn(),
            )
        }

    override suspend fun getLastSyncTime(): Long? = lastFullSyncTime() ?: starredRepoDao.getLastSyncTime()

    private suspend fun lastFullSyncTime(): Long? =
        lastFullSyncAtMs
            ?: ksafe
                ?.let { store ->
                    try {
                        store.safeGet<Long?>(K_FULL_SYNC_AT_MS, null)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                }?.takeIf { it > 0L }
                ?.also { lastFullSyncAtMs = it }

    override suspend fun needsSync(): Boolean {
        startOverForAnotherAccount()
        val now = Clock.System.now().toEpochMilliseconds()
        val unfinishedRoundAt =
            streamingRoundLock.withLock {
                streamingLastPageAtMs.takeIf { streamingRoundActive && streamingExpectedNextPage > 1 }
            }
        val syncAgainAt = unfinishedRoundAt?.plus(ROUND_RESUME_LIMIT_MS) ?: lastFullSyncTime()?.plus(SYNC_THRESHOLD_MS)
        return syncAgainAt == null || now > syncAgainAt || hasLostStars()
    }

    // The time of the last sync outlives a rebuilt database. An empty table is right only when that sync found no stars.
    private suspend fun hasLostStars(): Boolean =
        starredRepoDao.getCount() == 0 &&
            !(lastFullSyncFoundNone ?: (ksafe?.safeGet(K_FULL_SYNC_FOUND_NONE, false) == true))

    // Home, Search and the app page read the stored stars without asking for a sync.
    private suspend fun replaceStarsOfAnotherAccount() {
        try {
            if (startOverForAnotherAccount()) {
                val _ = syncStarredRepos()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.e(e) { "Failed to replace the stars of the previous account" }
        }
    }

    // The stored stars, the last sync and the round belong to one account. Every sign-in brings a new token.
    private suspend fun startOverForAnotherAccount(): Boolean {
        val account = accessToken()?.hashCode()?.toLong() ?: return false
        return streamingRoundLock.withLock {
            if (account == starsAccount) return@withLock false
            val previous = starsAccount ?: ksafe?.safeGet<Long?>(K_STARS_ACCOUNT, null)
            val isAnotherAccount = previous != null && previous != account
            if (isAnotherAccount) clearAll()
            starsAccount = account
            val _ = ksafe?.safePut(K_STARS_ACCOUNT, account)
            isAnotherAccount
        }
    }

    private suspend fun clearAll() {
        streamingRoundActive = false
        streamingExpectedNextPage = 1
        streamingSeenRepoIds.clear()
        starredRepoDao.clearAll()
        lastFullSyncAtMs = null
        val _ = ksafe?.safeDelete(K_FULL_SYNC_AT_MS)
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
                pruneStarredNotIn(seenRepoIds)
                recordFullSyncCompleted(Clock.System.now().toEpochMilliseconds())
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

    override fun startBackgroundFullSync() {
        val scope = validationScope ?: ownedValidationScope
        scope.launch {
            streamingRoundLock.withLock {
                if (!streamingRoundActive || streamingExpectedNextPage < 2) return@launch
                if (backgroundWalkJob?.isActive == true && streamingRoundGeneration == currentRoundGeneration) {
                    return@launch
                }
                backgroundWalkJob?.cancel()
                val targetGen = streamingRoundGeneration
                val startPage = streamingExpectedNextPage
                backgroundWalkJob =
                    scope.launch {
                        runBackgroundWalk(startPage, targetGen)
                    }
            }
        }
    }

    override suspend fun probeHasInstallableRelease(
        owner: String,
        repo: String,
    ): Boolean? =
        withContext(Dispatchers.IO + BackgroundRequest()) {
            try {
                val signedIn = isSignedIn()
                val check =
                    checkStarredRepoValidAssets(
                        owner = owner,
                        repo = repo,
                        signedIn = signedIn,
                        networkRunner = networkRunner,
                        backendApiClient = backendApiClient,
                        httpClient = httpClient,
                        matcher = { assetName -> matchesStarredPlatformAsset(platform, assetName) },
                    )
                check?.let { it.release != null }
            } catch (e: CancellationException) {
                throw e
            } catch (e: GatewayAccessDeniedException) {
                Logger.w(e) { "Starred probe denied for $owner/$repo (${e.notice})" }
                null
            } catch (e: RateLimitException) {
                Logger.w(e) { "Starred probe rate limited for $owner/$repo" }
                null
            } catch (e: Exception) {
                Logger.w(e) { "Starred probe failed for $owner/$repo" }
                null
            }
        }

    internal suspend fun awaitReleaseValidation() {
        releaseValidator.awaitIdle()
    }

    private suspend fun runBackgroundWalk(
        startPage: Int,
        roundGeneration: Long,
    ) {
        val signedIn = isSignedIn()
        var page = startPage
        var keepWalking = true
        while (keepWalking) {
            val stillCurrent =
                streamingRoundLock.withLock {
                    streamingRoundActive && streamingRoundGeneration == roundGeneration
                }
            if (!stillCurrent) {
                keepWalking = false
            } else {
                val payload =
                    fetchSelfPage(
                        page = page,
                        forceRefresh = false,
                        signedIn = signedIn,
                        expectedRoundGeneration = roundGeneration,
                    ).getOrElse {
                        Logger.w(it) { "Background starred walk stopped on page $page" }
                        keepWalking = false
                        null
                    }
                if (payload == null || !payload.hasMore) {
                    keepWalking = false
                } else {
                    page += 1
                }
            }
        }
    }

    private suspend fun fetchSelfPage(
        page: Int,
        forceRefresh: Boolean,
        signedIn: Boolean,
        expectedRoundGeneration: Long? = null,
    ): Result<StarredPagePayload> {
        startOverForAnotherAccount()
        val assignedRound =
            if (page == 1) {
                streamingRoundLock.withLock {
                    backgroundWalkJob?.cancel()
                    backgroundWalkJob = null
                    currentRoundGeneration += 1L
                    streamingRoundGeneration = currentRoundGeneration
                    streamingSeenRepoIds.clear()
                    streamingRoundActive = true
                    streamingExpectedNextPage = 1
                    currentRoundGeneration
                }
            } else {
                expectedRoundGeneration
            }
        val rawResult =
            fetchStarredPageRows(
                path = "/user/starred",
                operationId = "starred-sync:$page",
                page = page,
                userInitiated = forceRefresh && page == 1,
                signedIn = signedIn,
            )
        val raw =
            rawResult.getOrElse { error ->
                val mapped =
                    if (error is HttpStatusException && error.statusCode == HttpStatusCode.NotFound.value) {
                        UserNotFoundException()
                    } else {
                        error
                    }
                return Result.failure(mapped)
            }
        val payload = persistSelfPage(page, raw, signedIn)
        payload.onSuccess { pagePayload ->
            recordStreamingPage(page, pagePayload.repoIds, pagePayload.hasMore, assignedRound)
        }
        return payload
    }

    private suspend fun recordStreamingPage(
        page: Int,
        repoIds: List<Long>,
        hasMore: Boolean,
        roundGeneration: Long? = null,
    ) {
        var completedFullRound = false
        streamingRoundLock.withLock {
            if (roundGeneration != null && roundGeneration != streamingRoundGeneration) {
                return@withLock
            }
            // "Load more" asks for pages on its own: the next page joins the round, any other leaves it alone.
            if (!streamingRoundActive || page != streamingExpectedNextPage) return@withLock
            streamingSeenRepoIds.addAll(repoIds)
            streamingExpectedNextPage = page + 1
            streamingLastPageAtMs = Clock.System.now().toEpochMilliseconds()
            if (!hasMore) {
                pruneStarredNotIn(streamingSeenRepoIds)
                streamingSeenRepoIds.clear()
                streamingRoundActive = false
                completedFullRound = true
            }
        }
        if (completedFullRound) {
            recordFullSyncCompleted(Clock.System.now().toEpochMilliseconds())
        }
    }

    private suspend fun recordFullSyncCompleted(timestamp: Long) {
        val foundNone = starredRepoDao.getCount() == 0
        lastFullSyncFoundNone = foundNone
        lastFullSyncAtMs = timestamp
        val _ = ksafe?.safePut(K_FULL_SYNC_FOUND_NONE, foundNone)
        val _ = ksafe?.safePut(K_FULL_SYNC_AT_MS, timestamp)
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
        staleIds.chunked(DELETE_BATCH_SIZE).forEach { batch ->
            starredRepoDao.deleteStarredByIds(batch)
        }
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
                            timeout {
                                requestTimeoutMillis = STARRED_PAGE_TIMEOUT_MS
                                socketTimeoutMillis = STARRED_PAGE_TIMEOUT_MS
                            }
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
            // Publishing a GitHub release does not bump repo.updated_at, so never skip release
            // validation based on updated_at; preserve existing release metadata until refreshed.
            val model =
                buildStarredRepository(
                    wrapped = wrapped,
                    installedApps = installedAppsDao.getAppsByRepoId(repo.id),
                    existing = existing?.toDomain(),
                    addedAt = existing?.addedAt ?: now,
                    now = now,
                )
            repositories += model
            validationTargets += repo
        }
        if (repositories.isNotEmpty()) {
            starredRepoDao.insertAllStarred(repositories.map { it.toEntity() })
        }
        releaseValidator.schedule(validationTargets, signedIn)
        return Result.success(
            StarredPagePayload(
                page = page,
                repositories = repositories,
                hasMore = raw.size >= STARRED_PAGE_SIZE,
                repoIds = repositories.map { it.repoId },
            ),
        )
    }

    private suspend fun isSignedIn(): Boolean = accessToken() != null

    private suspend fun accessToken(): String? =
        try {
            tokenStore?.currentToken()?.accessToken?.takeIf { it.isNotBlank() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
}

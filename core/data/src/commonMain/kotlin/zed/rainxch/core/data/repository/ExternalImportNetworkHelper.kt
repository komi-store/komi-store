package zed.rainxch.core.data.repository

import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import zed.rainxch.core.data.dto.ExternalMatchRequest
import zed.rainxch.core.data.dto.SigningFingerprintSeedResponse
import zed.rainxch.core.data.mappers.toRepoMatchResults
import zed.rainxch.core.data.mappers.toRequestItem
import zed.rainxch.core.data.network.BackendApiClient
import zed.rainxch.core.data.network.ExternalMatchApi
import zed.rainxch.core.data.network.ForgejoClientRegistry
import zed.rainxch.core.data.network.GatewayNetworkRunner
import zed.rainxch.core.data.network.GatewayRefusedException
import zed.rainxch.core.data.network.GatewaySwitchHopException
import zed.rainxch.core.data.network.RateLimitedException
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.data.scheduling.NetworkSource
import zed.rainxch.core.data.scheduling.NetworkTrafficClass
import zed.rainxch.core.domain.model.error.RateLimitException
import zed.rainxch.core.domain.repository.TweaksRepository
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.GatewayAccessDeniedException
import zed.rainxch.core.domain.scheduling.TaskDemand
import zed.rainxch.core.domain.system.ExternalAppCandidate
import zed.rainxch.core.domain.system.RepoMatchResult
import zed.rainxch.core.domain.system.RepoMatchSource
import zed.rainxch.core.domain.system.RepoMatchSuggestion
import java.io.IOException

internal data class ExternalBatchMatchOutcome(
    val results: Map<String, List<RepoMatchSuggestion>>,
    val failure: Throwable? = null,
)

internal data class ExternalForgejoSearchTask(
    val packageName: String,
    val host: String,
    val query: String,
)

internal data class ExternalForgejoSearchOutcome(
    val hitsByPackage: Map<String, List<RepoMatchSuggestion>>,
    val failedTasks: List<ExternalForgejoSearchTask>,
    val failure: Throwable? = null,
)

private const val MAX_CAUSE_DEPTH = 5

private val DEFAULT_FORGEJO_SEARCH_HOSTS = setOf("codeberg.org", "gitea.com", "git.disroot.org")

internal fun isDefaultForgejoSearchHost(host: String): Boolean = host.trim().lowercase() in DEFAULT_FORGEJO_SEARCH_HOSTS

// A single default-host search failure may degrade by skipping that slow source, but rate limits,
// gateway refusals and user-custom failures keep their original park/retry semantics.
@Suppress("ReturnCount")
internal fun Throwable.isSlowDefaultForgejoSearchFailure(): Boolean {
    var current: Throwable? = this
    var hasIo = false
    repeat(MAX_CAUSE_DEPTH) {
        when (current) {
            null -> return hasIo

            is RateLimitException,
            is RateLimitedException,
            is GatewayAccessDeniedException,
            is GatewayRefusedException,
            is GatewaySwitchHopException,
            -> return false

            is IOException -> hasIo = true
        }
        current = current.cause
    }
    return hasIo
}

@Suppress("ReturnCount")
internal fun Throwable.isRetryableExternalImportFailure(): Boolean {
    var current: Throwable? = this
    repeat(MAX_CAUSE_DEPTH) {
        when (current) {
            null -> return false

            is GatewayRefusedException,
            is GatewayAccessDeniedException,
            is RateLimitException,
            is RateLimitedException,
            is GatewaySwitchHopException,
            is IOException,
            -> return true
        }
        current = current.cause
    }
    return false
}

internal fun Throwable.toExternalMatchFailureCode(): FailureCode =
    when (this) {
        is GatewayRefusedException -> failureCode
        is GatewaySwitchHopException -> failureCode
        is GatewayAccessDeniedException -> failureCode
        is RateLimitException, is RateLimitedException -> FailureCode.CooldownActive
        is IOException -> FailureCode.NetworkUnreachable
        else -> FailureCode.Unexpected
    }

@Suppress("TooGenericExceptionCaught", "TooManyFunctions")
internal class ExternalImportNetworkHelper(
    private val externalMatchApi: ExternalMatchApi,
    private val backendClient: BackendApiClient,
    private val forgejoClientRegistry: ForgejoClientRegistry,
    private val tweaksRepository: TweaksRepository,
    gateway: NetworkGateway?,
) {
    private val runner = GatewayNetworkRunner(gateway)

    suspend fun matchExternalBatches(candidates: List<ExternalAppCandidate>): Map<String, MutableList<RepoMatchSuggestion>> {
        val backendResults = mutableMapOf<String, MutableList<RepoMatchSuggestion>>()
        for ((index, batch) in candidates.chunked(MATCH_BATCH_SIZE).withIndex()) {
            val outcome = matchExternalBatch(batch, index)
            outcome.failure?.let { throw it }
            outcome.results.forEach { (packageName, suggestions) ->
                backendResults.getOrPut(packageName) { mutableListOf() }.addAll(suggestions)
            }
        }
        return backendResults
    }

    @Suppress("ReturnCount")
    suspend fun matchExternalBatch(
        batch: List<ExternalAppCandidate>,
        batchIndex: Int,
    ): ExternalBatchMatchOutcome {
        val request =
            ExternalMatchRequest(
                platform = "android",
                candidates = batch.map { it.toRequestItem() },
            )
        val result =
            try {
                runner.runBackendResult(
                    owner = OWNER,
                    operationId = "ext-match:$batchIndex",
                    source = NetworkSource.Browse,
                    trafficClass = NetworkTrafficClass.BatchScan,
                    demand = TaskDemand.SpareCapacityOnly,
                ) {
                    externalMatchApi.match(request)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        val failure = result.exceptionOrNull()
        if (failure != null) {
            if (failure.isRetryableExternalImportFailure()) {
                return ExternalBatchMatchOutcome(emptyMap(), failure)
            }
            Logger.w(failure) { "external-match batch failed permanently; continuing" }
            return ExternalBatchMatchOutcome(emptyMap())
        }
        val results = mutableMapOf<String, MutableList<RepoMatchSuggestion>>()
        result.getOrThrow().toRepoMatchResults().forEach { match ->
            results.getOrPut(match.packageName) { mutableListOf() }.addAll(match.suggestions)
        }
        return ExternalBatchMatchOutcome(results)
    }

    suspend fun searchForgejoCandidates(
        candidates: List<ExternalAppCandidate>,
        fingerprintHits: Map<String, RepoMatchSuggestion>,
        backendResults: Map<String, List<RepoMatchSuggestion>>,
    ): Map<String, MutableList<RepoMatchSuggestion>> {
        val forgejoHits = mutableMapOf<String, MutableList<RepoMatchSuggestion>>()
        val tasks = prepareForgejoSearchTasks(candidates, fingerprintHits, backendResults)
        if (tasks.isEmpty()) return forgejoHits
        val outcome = searchForgejoTasks(tasks)
        outcome.failure?.let { throw it }
        outcome.hitsByPackage.forEach { (packageName, suggestions) ->
            forgejoHits.getOrPut(packageName) { mutableListOf() }.addAll(suggestions)
        }
        return forgejoHits
    }

    suspend fun prepareForgejoSearchTasks(
        candidates: List<ExternalAppCandidate>,
        fingerprintHits: Map<String, RepoMatchSuggestion>,
        backendResults: Map<String, List<RepoMatchSuggestion>>,
    ): List<ExternalForgejoSearchTask> =
        buildForgejoSearchTasks(candidates, fingerprintHits, backendResults)
            .map { task -> ExternalForgejoSearchTask(task.packageName, task.host, task.query) }
            .distinct()

    suspend fun searchForgejoTasks(tasks: List<ExternalForgejoSearchTask>): ExternalForgejoSearchOutcome {
        if (tasks.isEmpty()) return ExternalForgejoSearchOutcome(emptyMap(), emptyList())
        val sem = Semaphore(runner.batchConcurrencyCap(FORGEJO_SEARCH_CONCURRENCY))
        val outcomes =
            coroutineScope {
                tasks
                    .map { task ->
                        async {
                            sem.withPermit {
                                val attempt =
                                    withTimeoutOrNull(FORGEJO_SEARCH_PER_CALL_TIMEOUT_MS) {
                                        try {
                                            ExternalForgejoSearchAttempt.Hits(
                                                searchForgejoHostForSuggestions(task.host, task.query),
                                            )
                                        } catch (e: CancellationException) {
                                            throw e
                                        } catch (e: Exception) {
                                            if (e.isRetryableExternalImportFailure()) {
                                                ExternalForgejoSearchAttempt.Retryable(e)
                                            } else {
                                                Logger.d {
                                                    "Forgejo search on ${task.host} for '${task.query}' failed " +
                                                        "permanently: ${e.message}"
                                                }
                                                ExternalForgejoSearchAttempt.Hits(emptyList())
                                            }
                                        }
                                    } ?: ExternalForgejoSearchAttempt.Retryable(
                                        IOException("Forgejo search timed out on ${task.host}"),
                                    )
                                task to attempt
                            }
                        }
                    }.awaitAll()
            }
        val hitsByPackage = mutableMapOf<String, MutableList<RepoMatchSuggestion>>()
        val failedTasks = mutableListOf<ExternalForgejoSearchTask>()
        var firstFailure: Throwable? = null
        outcomes.forEach { (task, attempt) ->
            when (attempt) {
                is ExternalForgejoSearchAttempt.Hits -> {
                    if (attempt.hits.isNotEmpty()) {
                        hitsByPackage
                            .getOrPut(task.packageName) { mutableListOf() }
                            .addAll(attempt.hits)
                    }
                }

                is ExternalForgejoSearchAttempt.Retryable -> {
                    failedTasks += task
                    if (firstFailure == null) {
                        firstFailure = attempt.error
                    }
                }
            }
        }
        return ExternalForgejoSearchOutcome(hitsByPackage, failedTasks, firstFailure)
    }

    private suspend fun buildForgejoSearchTasks(
        candidates: List<ExternalAppCandidate>,
        fingerprintHits: Map<String, RepoMatchSuggestion>,
        backendResults: Map<String, List<RepoMatchSuggestion>>,
    ): List<SearchTask> {
        val forgejoHostList = forgejoSearchHosts()
        if (forgejoHostList.isEmpty()) return emptyList()
        val hasUserHosts =
            try {
                tweaksRepository.getCustomForgeHosts().first().isNotEmpty()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
        val totalBudget =
            if (hasUserHosts) FORGEJO_SEARCH_CANDIDATE_BUDGET * 2 else FORGEJO_SEARCH_CANDIDATE_BUDGET
        val eligible =
            candidates
                .asSequence()
                .filter { candidate ->
                    val existing =
                        listOfNotNull(
                            candidate.manifestHint?.confidence,
                            fingerprintHits[candidate.packageName]?.confidence,
                            backendResults[candidate.packageName]?.maxOfOrNull { it.confidence },
                        ).maxOrNull() ?: 0.0
                    existing < FORGEJO_SEARCH_SKIP_THRESHOLD
                }.mapNotNull { candidate ->
                    val query = candidate.appLabel.trim().takeIf { it.isNotEmpty() }
                    if (query == null) null else candidate to query
                }.take(totalBudget)
                .toList()
        return eligible.flatMap { (candidate, query) ->
            forgejoHostList.map { host -> SearchTask(candidate.packageName, host, query) }
        }
    }

    suspend fun dropSuggestionsWithoutReleases(results: List<RepoMatchResult>): List<RepoMatchResult> {
        val unique =
            results
                .flatMap { it.suggestions }
                .filterNot { it.source in RELEASE_VERIFY_SKIP_SOURCES }
                .associateBy { suggestionKey(it) }
                .values
        if (unique.size > RELEASE_VERIFY_BUDGET) {
            Logger.d { "release verify budget hit: ${unique.size} repos, capping at $RELEASE_VERIFY_BUDGET" }
        }
        val toVerify = unique.take(RELEASE_VERIFY_BUDGET)
        if (toVerify.isEmpty()) return results

        val sem = Semaphore(runner.batchConcurrencyCap(FORGEJO_SEARCH_CONCURRENCY))
        val verdicts =
            coroutineScope {
                toVerify
                    .map { suggestion ->
                        async {
                            sem.withPermit {
                                val ok =
                                    withTimeoutOrNull(RELEASE_VERIFY_TIMEOUT_MS) {
                                        try {
                                            hasInstallableRelease(
                                                suggestion.sourceHost,
                                                suggestion.owner,
                                                suggestion.repo,
                                            )
                                        } catch (e: CancellationException) {
                                            throw e
                                        } catch (_: Exception) {
                                            true
                                        }
                                    } ?: true
                                suggestionKey(suggestion) to ok
                            }
                        }
                    }.awaitAll()
                    .toMap()
            }

        return results.map { result ->
            result.copy(
                suggestions = result.suggestions.filter { verdicts[suggestionKey(it)] != false },
            )
        }
    }

    suspend fun searchRepos(
        query: String,
        userInitiated: Boolean = false,
    ): Result<List<RepoMatchSuggestion>> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return Result.success(emptyList())
        val capped =
            if (trimmed.length > MAX_SEARCH_QUERY_LEN) {
                trimmed.substring(0, MAX_SEARCH_QUERY_LEN)
            } else {
                trimmed
            }
        return runner
            .runBackendResult(
                owner = OWNER,
                operationId = "ext-search:$capped",
                source = NetworkSource.Search,
                trafficClass = NetworkTrafficClass.InteractiveUi,
                demand = TaskDemand.ForegroundNeeded,
                userInitiated = userInitiated,
            ) {
                backendClient.search(query = capped, platform = "android", limit = SEARCH_LIMIT)
            }.map { response ->
                response.items.map { item ->
                    RepoMatchSuggestion(
                        owner = item.owner.login,
                        repo = item.name,
                        confidence = SEARCH_OVERRIDE_CONFIDENCE,
                        source = RepoMatchSource.SEARCH,
                        stars = item.stargazersCount,
                        description = item.description,
                    )
                }
            }
    }

    suspend fun getSigningSeedsPage(
        since: Long?,
        cursor: String?,
        page: Int,
    ): Result<SigningFingerprintSeedResponse> =
        runner.runBackendResult(
            owner = OWNER,
            operationId = "ext-seeds:$page",
            source = NetworkSource.Browse,
            trafficClass = NetworkTrafficClass.BatchScan,
            demand = TaskDemand.SpareCapacityOnly,
        ) {
            backendClient.getSigningSeeds(since = since, cursor = cursor)
        }

    fun suggestionKey(suggestion: RepoMatchSuggestion): String =
        "${suggestion.sourceHost ?: "github"}|${suggestion.owner}/${suggestion.repo}"

    private suspend fun hasInstallableRelease(
        host: String?,
        owner: String,
        repo: String,
    ): Boolean {
        val releases =
            if (host == null) {
                runner.runBackendResult(
                    owner = OWNER,
                    operationId = "ext-rel:$owner/$repo",
                    source = NetworkSource.Browse,
                    trafficClass = NetworkTrafficClass.BatchScan,
                    demand = TaskDemand.SpareCapacityOnly,
                ) {
                    backendClient.getReleases(owner, repo, perPage = RELEASE_VERIFY_PAGE_SIZE)
                }
            } else {
                val client = forgejoClientRegistry.clientFor(host)
                runner.runForgejoResult(
                    host = host,
                    owner = OWNER,
                    operationId = "ext-rel-fj:$host/$owner/$repo",
                    source = NetworkSource.Browse,
                    trafficClass = NetworkTrafficClass.BatchScan,
                    demand = TaskDemand.SpareCapacityOnly,
                ) {
                    client.getReleases(owner, repo, perPage = RELEASE_VERIFY_PAGE_SIZE)
                }
            }
        return releases.fold(
            onSuccess = { list ->
                list.any { release ->
                    release.draft != true &&
                        release.prerelease != true &&
                        release.assets.any { it.name.endsWith(".apk", ignoreCase = true) }
                }
            },
            onFailure = { true },
        )
    }

    private suspend fun forgejoSearchHosts(): List<String> {
        val canonical = listOf("codeberg.org", "gitea.com", "git.disroot.org")
        val user =
            try {
                tweaksRepository.getCustomForgeHosts().first()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
        return (canonical + user).distinct().take(FORGEJO_SEARCH_MAX_HOSTS)
    }

    private suspend fun searchForgejoHostForSuggestions(
        host: String,
        query: String,
    ): List<RepoMatchSuggestion> =
        try {
            val client = forgejoClientRegistry.clientFor(host)
            val response =
                runner
                    .runForgejoResult(
                        host = host,
                        owner = OWNER,
                        operationId = "ext-fj-search:$host",
                        source = NetworkSource.Browse,
                        trafficClass = NetworkTrafficClass.BatchScan,
                        demand = TaskDemand.SpareCapacityOnly,
                    ) {
                        client.searchRepositories(
                            query = query,
                            page = 1,
                            limit = FORGEJO_SEARCH_LIMIT,
                            repeatOnFailure = false,
                        )
                    }.getOrThrow()
            response.data
                .take(FORGEJO_SEARCH_LIMIT)
                .mapIndexed { index, repo ->
                    val confidence =
                        FORGEJO_SEARCH_BASE_CONFIDENCE -
                            (index * FORGEJO_SEARCH_RANK_DECAY)
                    RepoMatchSuggestion(
                        owner = repo.owner.login,
                        repo = repo.name,
                        confidence = confidence.coerceAtLeast(MIN_FORGEJO_CONFIDENCE),
                        source = RepoMatchSource.FORGEJO_SEARCH,
                        stars = repo.starsCount,
                        description = repo.description,
                        sourceHost = host,
                    )
                }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (e.isRetryableExternalImportFailure()) throw e
            Logger.d { "Forgejo search on $host for '$query' failed permanently: ${e.message}" }
            emptyList()
        }

    private sealed interface ExternalForgejoSearchAttempt {
        data class Hits(
            val hits: List<RepoMatchSuggestion>,
        ) : ExternalForgejoSearchAttempt

        data class Retryable(
            val error: Throwable,
        ) : ExternalForgejoSearchAttempt
    }

    private data class SearchTask(
        val packageName: String,
        val host: String,
        val query: String,
    )

    companion object {
        const val FORGEJO_SEARCH_SKIP_THRESHOLD = 0.7
        private const val OWNER = "ExternalImportRepository"
        private const val FORGEJO_SEARCH_MAX_HOSTS = 5
        private const val FORGEJO_SEARCH_LIMIT = 5
        private const val FORGEJO_SEARCH_CANDIDATE_BUDGET = 12
        private const val FORGEJO_SEARCH_CONCURRENCY = 8
        private const val FORGEJO_SEARCH_PER_CALL_TIMEOUT_MS = 4_000L
        private const val FORGEJO_SEARCH_BASE_CONFIDENCE = 0.55
        private const val FORGEJO_SEARCH_RANK_DECAY = 0.08
        private const val MIN_FORGEJO_CONFIDENCE = 0.05
        private const val RELEASE_VERIFY_BUDGET = 60
        private const val RELEASE_VERIFY_TIMEOUT_MS = 5_000L
        private const val RELEASE_VERIFY_PAGE_SIZE = 10
        const val MATCH_BATCH_SIZE = 25
        private const val SEARCH_OVERRIDE_CONFIDENCE = 0.5
        private const val SEARCH_LIMIT = 10
        private const val MAX_SEARCH_QUERY_LEN = 100

        private val RELEASE_VERIFY_SKIP_SOURCES =
            setOf(
                RepoMatchSource.STARRED,
                RepoMatchSource.MANIFEST,
                RepoMatchSource.FINGERPRINT,
            )
    }
}

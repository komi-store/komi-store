package zed.rainxch.details.data.repository

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import zed.rainxch.core.data.dto.ForgejoRepoNetworkModel
import zed.rainxch.core.data.dto.RepoByIdNetwork
import zed.rainxch.core.data.dto.UserProfileNetwork
import zed.rainxch.core.data.network.BackendException
import zed.rainxch.core.data.network.GatewayNetworkRunner
import zed.rainxch.core.data.network.RateLimitedException
import zed.rainxch.core.data.network.RefreshBudgetExhaustedException
import zed.rainxch.core.data.network.RefreshCooldownException
import zed.rainxch.core.data.network.RepoArchivedException
import zed.rainxch.core.data.network.RepoNotFoundException
import zed.rainxch.core.data.scheduling.AdapterSignal
import zed.rainxch.core.data.scheduling.NetworkAttemptContext
import zed.rainxch.core.data.scheduling.NetworkEgress
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.data.scheduling.NetworkSource
import zed.rainxch.core.data.scheduling.NetworkTrafficClass
import zed.rainxch.core.domain.model.account.github.GithubRepoSummary
import zed.rainxch.core.domain.model.account.github.GithubUser
import zed.rainxch.core.domain.model.account.github.GithubUserProfile
import zed.rainxch.core.domain.model.error.RefreshError
import zed.rainxch.core.domain.model.error.RefreshException
import zed.rainxch.core.domain.scheduling.GatewayAccessDeniedException
import zed.rainxch.core.domain.scheduling.TaskDemand
import zed.rainxch.core.domain.utils.RepoIdCodec
import kotlin.time.TimeSource

internal class DetailsRefreshCooldownGate(
    private val cooldownMs: Long = DEFAULT_TERMINAL_COOLDOWN_MS,
    private val clockNowMs: () -> Long,
) {
    private val mutex = Mutex()
    private var lastObservedMs: Long = 0L
    private val cooldownUntilByRepo = mutableMapOf<String, Long>()

    private fun monotonicNowLocked(): Long {
        val sample = clockNowMs()
        if (sample > lastObservedMs) {
            lastObservedMs = sample
        }
        return lastObservedMs
    }

    suspend fun checkAllowed(repoKey: String) {
        val remainingMs =
            mutex.withLock {
                val now = monotonicNowLocked()
                val until = cooldownUntilByRepo[repoKey] ?: return@withLock 0L
                (until - now).coerceAtLeast(0L)
            }
        if (remainingMs > 0L) {
            val remainingSec = ((remainingMs + MILLIS_PER_SECOND - 1L) / MILLIS_PER_SECOND).coerceAtLeast(1L)
            throw RefreshException(RefreshError.COOLDOWN, remainingSec)
        }
    }

    suspend fun recordTerminal(repoKey: String) {
        mutex.withLock {
            val now = monotonicNowLocked()
            cooldownUntilByRepo[repoKey] = now + cooldownMs
        }
    }

    companion object {
        const val DEFAULT_TERMINAL_COOLDOWN_MS = 4_000L
        private const val MILLIS_PER_SECOND = 1_000L
    }
}

internal class DetailsGatewayHelper(
    gateway: NetworkGateway?,
    monotonicNowMs: (() -> Long)? = null,
) {
    private val runner = GatewayNetworkRunner(gateway)
    private val fallbackOrigin = TimeSource.Monotonic.markNow()

    val refreshGate =
        DetailsRefreshCooldownGate(
            clockNowMs =
                monotonicNowMs ?: {
                    val gwNow = runner.currentMonotonicMs()
                    if (gwNow > 0L) gwNow else fallbackOrigin.elapsedNow().inWholeMilliseconds
                },
        )

    suspend fun <T> backend(
        operationId: String,
        demand: TaskDemand = TaskDemand.ForegroundNeeded,
        userInitiated: Boolean = false,
        hasNextHop: Boolean = false,
        block: suspend () -> Result<T>,
    ): Result<T> =
        runner.runBackendResult(
            owner = OWNER,
            operationId = operationId,
            source = NetworkSource.Details,
            trafficClass = NetworkTrafficClass.InteractiveUi,
            demand = demand,
            userInitiated = userInitiated,
            hasNextHop = hasNextHop,
            block = block,
        )

    suspend fun <T> backendProbe(
        operationId: String,
        demand: TaskDemand = TaskDemand.ForegroundNeeded,
        hasNextHop: Boolean = false,
        classifyResult: (T) -> AdapterSignal,
        block: suspend () -> T,
    ): T =
        runner.execute(
            egress =
                NetworkEgress(
                    host = GatewayNetworkRunner.BACKEND_HOST,
                    credentialGroup = GatewayNetworkRunner.BACKEND_GROUP,
                    trafficClass = NetworkTrafficClass.InteractiveUi,
                    source = NetworkSource.Details,
                    sourceKey = GatewayNetworkRunner.BACKEND_GROUP,
                ),
            context =
                NetworkAttemptContext(
                    operationId = operationId,
                    owner = OWNER,
                    demand = demand,
                    hasNextHop = hasNextHop,
                ),
            classifyResult = classifyResult,
            block = block,
        )

    suspend fun <T> github(
        operationId: String,
        trafficClass: NetworkTrafficClass = NetworkTrafficClass.InteractiveUi,
        demand: TaskDemand = GatewayNetworkRunner.defaultDemandFor(trafficClass),
        userInitiated: Boolean = false,
        isSignedIn: Boolean? = null,
        block: suspend () -> Result<T>,
    ): Result<T> =
        runner.runGithubResult(
            owner = OWNER,
            operationId = operationId,
            source = NetworkSource.Details,
            trafficClass = trafficClass,
            demand = demand,
            userInitiated = userInitiated,
            isSignedInOverride = isSignedIn,
            block = block,
        )

    suspend fun <T> githubProbe(
        operationId: String,
        trafficClass: NetworkTrafficClass = NetworkTrafficClass.InteractiveUi,
        demand: TaskDemand = GatewayNetworkRunner.defaultDemandFor(trafficClass),
        isSignedIn: Boolean? = null,
        classifyResult: (T) -> AdapterSignal,
        block: suspend () -> T,
    ): T =
        runner.runGithub(
            owner = OWNER,
            operationId = operationId,
            source = NetworkSource.Details,
            trafficClass = trafficClass,
            demand = demand,
            isSignedInOverride = isSignedIn,
            classifyResult = classifyResult,
            block = block,
        )

    suspend fun <T> forgejo(
        host: String,
        operationId: String,
        trafficClass: NetworkTrafficClass = NetworkTrafficClass.InteractiveUi,
        demand: TaskDemand = GatewayNetworkRunner.defaultDemandFor(trafficClass),
        userInitiated: Boolean = false,
        block: suspend () -> Result<T>,
    ): Result<T> =
        runner.runForgejoResult(
            host = host,
            owner = OWNER,
            operationId = operationId,
            source = NetworkSource.Details,
            trafficClass = trafficClass,
            demand = demand,
            userInitiated = userInitiated,
            block = block,
        )

    suspend fun <T> raw(
        url: String,
        operationId: String,
        isSignedIn: Boolean,
        block: suspend () -> Result<T>,
    ): Result<T> {
        val host = GatewayNetworkRunner.extractHost(url, GatewayNetworkRunner.RAW_GITHUB_HOST)
        val egress =
            zed.rainxch.core.data.scheduling.NetworkEgress(
                host = host,
                credentialGroup = "raw:$host",
                trafficClass = NetworkTrafficClass.InteractiveUi,
                source = NetworkSource.Details,
                sourceKey = "raw:$host",
            )
        val context =
            zed.rainxch.core.data.scheduling.NetworkAttemptContext(
                operationId = operationId,
                owner = OWNER,
                demand = TaskDemand.NormalProgress,
                hasNextHop = isSignedIn,
            )
        return runner.execute(
            egress = egress,
            context = context,
            classifyResult = GatewayNetworkRunner::classifyResultSignal,
            block = block,
        )
    }

    private companion object {
        const val OWNER = "DetailsRepository"
    }
}

private const val HTTP_SERVER_ERROR_MIN = 500
private const val HTTP_SERVER_ERROR_MAX = 599

internal fun Throwable.toDetailsRefreshException(): Throwable =
    when (this) {
        is CancellationException -> {
            this
        }

        is GatewayAccessDeniedException -> {
            this
        }

        is RefreshCooldownException -> {
            RefreshException(RefreshError.COOLDOWN, retryAfterSeconds)
        }

        is RefreshBudgetExhaustedException -> {
            RefreshException(RefreshError.BUDGET_EXHAUSTED, retryAfterSeconds)
        }

        is RateLimitedException -> {
            RefreshException(RefreshError.COOLDOWN, retryAfterSeconds)
        }

        is RepoArchivedException -> {
            RefreshException(RefreshError.ARCHIVED)
        }

        is RepoNotFoundException -> {
            RefreshException(RefreshError.NOT_FOUND)
        }

        is BackendException -> {
            RefreshException(
                if (statusCode in HTTP_SERVER_ERROR_MIN..HTTP_SERVER_ERROR_MAX) {
                    RefreshError.UPSTREAM
                } else {
                    RefreshError.GENERIC
                },
            )
        }

        else -> {
            RefreshException(RefreshError.GENERIC)
        }
    }

internal fun ForgejoRepoNetworkModel.toDetailsForgejoSummary(sourceHost: String): GithubRepoSummary =
    GithubRepoSummary(
        id = RepoIdCodec.encode(sourceHost, id),
        name = name,
        fullName = fullName ?: "${owner.login}/$name",
        owner =
            GithubUser(
                id = owner.id,
                login = owner.login,
                avatarUrl = owner.avatarUrl,
                htmlUrl = owner.htmlUrl,
            ),
        description = description,
        htmlUrl = htmlUrl,
        stargazersCount = starsCount,
        forksCount = forksCount,
        language = language,
        topics = null,
        releasesUrl = "$htmlUrl/releases",
        updatedAt = updatedAt ?: "",
        pushedAt = pushedAt,
        defaultBranch = defaultBranch ?: "main",
        sourceHost = sourceHost,
    )

internal fun RepoByIdNetwork.toDetailsGithubRepoSummary(): GithubRepoSummary =
    GithubRepoSummary(
        id = id,
        name = name,
        fullName = fullName,
        owner =
            GithubUser(
                id = owner.id,
                login = owner.login,
                avatarUrl = owner.avatarUrl,
                htmlUrl = owner.htmlUrl,
            ),
        description = description,
        htmlUrl = htmlUrl,
        stargazersCount = stars,
        forksCount = forks,
        language = language,
        topics = topics,
        releasesUrl = "https://api.github.com/repos/${owner.login}/$name/releases{/id}",
        updatedAt = updatedAt,
        pushedAt = pushedAt,
        defaultBranch = defaultBranch,
    )

internal fun UserProfileNetwork.toDetailsDomainProfile(): GithubUserProfile =
    GithubUserProfile(
        id = id,
        login = login,
        name = name,
        bio = bio,
        avatarUrl = avatarUrl,
        htmlUrl = htmlUrl,
        followers = followers,
        following = following,
        publicRepos = publicRepos,
        location = location,
        company = company,
        blog = blog,
        twitterUsername = twitterUsername,
    )

private data class SpdxRule(
    val id: String,
    val matches: (String) -> Boolean,
)

private val SPDX_RULES: List<SpdxRule> =
    listOf(
        SpdxRule("AGPL-3.0") { it.contains("GNU AFFERO GENERAL PUBLIC LICENSE") && it.contains("VERSION 3") },
        SpdxRule("LGPL-3.0") { it.contains("GNU LESSER GENERAL PUBLIC LICENSE") && it.contains("VERSION 3") },
        SpdxRule("LGPL-2.1") { it.contains("GNU LESSER GENERAL PUBLIC LICENSE") && it.contains("VERSION 2.1") },
        SpdxRule("GPL-3.0") { it.contains("GNU GENERAL PUBLIC LICENSE") && it.contains("VERSION 3") },
        SpdxRule("GPL-2.0") { it.contains("GNU GENERAL PUBLIC LICENSE") && it.contains("VERSION 2") },
        SpdxRule("Apache-2.0") { it.contains("APACHE LICENSE") && it.contains("VERSION 2.0") },
        SpdxRule("MIT") { it.contains("MIT LICENSE") || (it.startsWith("MIT ") && it.contains("PERMISSION")) },
        SpdxRule("BSD-3-Clause") { it.contains("BSD 3-CLAUSE") || it.contains("BSD-3-CLAUSE") },
        SpdxRule("BSD-2-Clause") { it.contains("BSD 2-CLAUSE") || it.contains("BSD-2-CLAUSE") },
        SpdxRule("MPL-2.0") { it.contains("MOZILLA PUBLIC LICENSE") && it.contains("VERSION 2.0") },
        SpdxRule("Unlicense") { it.contains("THE UNLICENSE") || it.contains("UNLICENSE") },
        SpdxRule("CC0-1.0") { it.contains("CREATIVE COMMONS") && it.contains("CC0") },
        SpdxRule("EUPL-1.2") { it.contains("EUROPEAN UNION PUBLIC LICENCE") },
    )

internal fun spdxFromLicenseHeader(text: String): String? {
    val upper = text.uppercase()
    return SPDX_RULES.firstOrNull { rule -> rule.matches(upper) }?.id
}

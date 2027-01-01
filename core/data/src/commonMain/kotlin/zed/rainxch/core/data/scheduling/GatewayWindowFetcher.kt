@file:Suppress("TooManyFunctions")

package zed.rainxch.core.data.scheduling

import io.ktor.client.HttpClient
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import zed.rainxch.core.data.dto.ReleaseNetwork
import zed.rainxch.core.data.local.db.entities.InstalledAppEntity
import zed.rainxch.core.data.mappers.toRawReleaseWindow
import zed.rainxch.core.data.network.BackendApiClient
import zed.rainxch.core.data.network.ForgejoClientRegistry
import zed.rainxch.core.data.network.GatewayNetworkRunner
import zed.rainxch.core.data.repository.GithubWindowResponse
import zed.rainxch.core.data.repository.fetchGithubReleaseWindowDetailed
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.account.github.GithubRelease
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.TaskFailure
import zed.rainxch.core.domain.scheduling.TaskWaitReason
import zed.rainxch.core.domain.update.SourceKind
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock

private const val RELEASE_WINDOW = 50

// Must stay below the 45 seconds without progress after which the whole update check gives up.
private const val FORGEJO_CHECK_TIMEOUT_MS = 35_000L

// Executes the full route inside one call for a lightweight repo target, returning the raw
// non-draft 50-release window so callers can share observations across channel policies.
@Suppress("TooGenericExceptionCaught", "LongParameterList")
internal class GatewayWindowFetcher(
    private val backendApiClient: BackendApiClient,
    private val githubClient: () -> HttpClient,
    private val forgejoClientRegistry: ForgejoClientRegistry,
    private val gateway: NetworkGateway,
    private val updateEgress: UpdateEgress,
    private val logger: KomiStoreLogger,
    private val smartOverflowEnabled: Boolean = false,
    private val backendFetch: suspend (RepoWindowTarget) -> Result<List<ReleaseNetwork>> = { target ->
        backendApiClient.getReleases(
            owner = target.owner,
            name = target.repo,
            perPage = RELEASE_WINDOW,
        )
    },
    private val githubFetch: suspend (RepoWindowTarget) -> GithubWindowResponse = { target ->
        fetchGithubReleaseWindowDetailed(
            client = githubClient(),
            owner = target.owner,
            repo = target.repo,
            perPage = RELEASE_WINDOW,
        )
    },
    private val forgejoFetch: suspend (String, RepoWindowTarget) -> Result<List<ReleaseNetwork>> = { host, target ->
        forgejoClientRegistry
            .clientFor(host)
            .getReleases(target.owner, target.repo, perPage = RELEASE_WINDOW, singleAttemptTimeoutMs = FORGEJO_CHECK_TIMEOUT_MS)
    },
) : UpdateWindowFetcher {
    override fun routeFor(target: RepoWindowTarget): List<UpdateHop> =
        when {
            target.sourceHost != null -> {
                listOf(UpdateHop(UpdateHopKind.Forgejo, target.sourceHost.trim().lowercase()))
            }

            target.directGithubOnly -> {
                listOf(UpdateHop(UpdateHopKind.GitHub, UpdateEgress.GITHUB_HOST))
            }

            else -> {
                listOf(
                    UpdateHop(UpdateHopKind.Backend, UpdateEgress.BACKEND_HOST),
                    UpdateHop(UpdateHopKind.GitHub, UpdateEgress.GITHUB_HOST),
                )
            }
        }

    override suspend fun fetchWindow(
        app: InstalledAppEntity,
        context: NetworkAttemptContext,
        onHostSelected: (String) -> Unit,
    ): WindowFetchResult =
        fetchRawWindowWithCallbacks(
            target = RepoWindowTarget.fromApp(app),
            context = context,
            onHostSelected = onHostSelected,
        )

    override suspend fun fetchWindowWithCallbacks(
        app: InstalledAppEntity,
        context: NetworkAttemptContext,
        onHostSelected: (String) -> Unit,
        onWait: (TaskWaitReason) -> Unit,
        onGranted: () -> Unit,
        beforeNetwork: suspend () -> Boolean,
    ): WindowFetchResult =
        fetchRawWindowWithCallbacks(
            target = RepoWindowTarget.fromApp(app),
            context = context,
            onHostSelected = onHostSelected,
            onWait = onWait,
            onGranted = onGranted,
            beforeNetwork = beforeNetwork,
        )

    @Suppress("ReturnCount", "LongParameterList")
    override suspend fun fetchRawWindowWithCallbacks(
        target: RepoWindowTarget,
        context: NetworkAttemptContext,
        onHostSelected: (String) -> Unit,
        onWait: (TaskWaitReason) -> Unit,
        onGranted: () -> Unit,
        beforeNetwork: suspend () -> Boolean,
    ): WindowFetchResult {
        val hops = routeFor(target)
        if (hops.isEmpty()) {
            return WindowFetchResult.TerminalFailure(
                TaskFailure(FailureCode.NetworkUnreachable, detail = "routeExhausted"),
            )
        }
        val overflowResults = mutableMapOf<Int, HopResult>()
        var priorSwitchHop: HopResult.SwitchHop? = null
        for ((hopIndex, hop) in hops.withIndex()) {
            val hasNextHop = hopIndex + 1 < hops.size
            val egress = egressFor(hop, target.allowAnonGithubDirect)
            val attemptContext =
                context.copy(
                    attemptId = "${context.attemptId ?: "hop"}-$hopIndex-${hop.kind.name.lowercase()}",
                    hasNextHop = hasNextHop,
                )
            val hopResult =
                overflowResults.remove(hopIndex)
                    ?: executeHopWithAdmission(
                        target = target,
                        hops = hops,
                        hopIndex = hopIndex,
                        hop = hop,
                        hasNextHop = hasNextHop,
                        egress = egress,
                        context = attemptContext,
                        onHostSelected = onHostSelected,
                        onWait = onWait,
                        onGranted = onGranted,
                        beforeNetwork = beforeNetwork,
                        overflowResults = overflowResults,
                    )
            val terminal = mapHopResultOrNull(hopResult, hasNextHop, priorSwitchHop, onWait)
            if (terminal != null) return terminal
            if (hopResult is HopResult.SwitchHop) priorSwitchHop = hopResult
        }
        return WindowFetchResult.TerminalFailure(
            TaskFailure(FailureCode.NetworkUnreachable, detail = "routeExhausted"),
        )
    }

    private fun mapHopResultOrNull(
        hopResult: HopResult,
        hasNextHop: Boolean,
        priorSwitchHop: HopResult.SwitchHop?,
        onWait: (TaskWaitReason) -> Unit,
    ): WindowFetchResult? =
        when (hopResult) {
            is HopResult.Releases -> {
                WindowFetchResult.Releases(hopResult.releases, hopResult.sourceKind, hopResult.sourceHost)
            }

            is HopResult.TerminalFailure -> {
                val preserveCooldown =
                    priorSwitchHop?.code == FailureCode.CooldownActive &&
                        hopResult.failure.code == FailureCode.AuthRequired
                if (preserveCooldown) {
                    WindowFetchResult.TerminalFailure(TaskFailure(priorSwitchHop.code, priorSwitchHop.retryAfterMs))
                } else {
                    WindowFetchResult.TerminalFailure(hopResult.failure)
                }
            }

            HopResult.CheckDisabled -> {
                WindowFetchResult.CheckDisabled
            }

            is HopResult.SwitchHop -> {
                if (!hasNextHop) {
                    WindowFetchResult.TerminalFailure(TaskFailure(hopResult.code, hopResult.retryAfterMs))
                } else {
                    onWait(TaskWaitReason.RetryingHop)
                    null
                }
            }
        }

    private fun hasEligibleOverflowHop(
        hops: List<UpdateHop>,
        primaryIndex: Int,
    ): Boolean {
        for (candidateIndex in (primaryIndex + 1) until hops.size) {
            val candidate = hops[candidateIndex]
            if (candidate.kind != UpdateHopKind.GitHub || updateEgress.isGithubAuthenticated()) {
                return true
            }
        }
        return false
    }

    @Suppress("CyclomaticComplexMethod", "LongMethod", "ReturnCount")
    private suspend fun executeHopWithAdmission(
        target: RepoWindowTarget,
        hops: List<UpdateHop>,
        hopIndex: Int,
        hop: UpdateHop,
        hasNextHop: Boolean,
        egress: NetworkEgress,
        context: NetworkAttemptContext,
        onHostSelected: (String) -> Unit,
        onWait: (TaskWaitReason) -> Unit,
        onGranted: () -> Unit,
        beforeNetwork: suspend () -> Boolean,
        overflowResults: MutableMap<Int, HopResult>,
    ): HopResult {
        if (smartOverflowEnabled && hasEligibleOverflowHop(hops, hopIndex)) {
            when (val admission = gateway.admit(egress, context)) {
                is NetworkGateway.Admission.Grant -> {
                    onHostSelected(hop.host)
                    return executeUnderLease(egress, context) {
                        gateway.useGrantedLease(admission.lease, onGranted) {
                            executeHopRequest(target, hop, hasNextHop)
                        }
                    }
                }

                is NetworkGateway.Admission.WaitSignal -> {
                    trySmartOverflow(
                        target = target,
                        hops = hops,
                        primaryIndex = hopIndex,
                        context = context,
                        onHostSelected = onHostSelected,
                        onGranted = onGranted,
                        overflowResults = overflowResults,
                    )?.let { return it }
                }

                is NetworkGateway.Admission.DeferUntil -> {
                    // Fall through to primary withLease queueing; overflow only handles slot saturation.
                }

                is NetworkGateway.Admission.FailFast -> {
                    return HopResult.TerminalFailure(
                        TaskFailure(admission.code, admission.retryAfterMs, admission.reason),
                    )
                }

                is NetworkGateway.Admission.SwitchHop -> {
                    return HopResult.SwitchHop(admission.code, admission.retryAfterMs)
                }
            }
        }

        var queued = false
        var granted = false
        val outcome =
            try {
                gateway.withLease(
                    egress = egress,
                    context = context,
                    onWait = { reason ->
                        queued = true
                        onWait(reason)
                    },
                    onGranted = {
                        granted = true
                        onGranted()
                    },
                ) {
                    if (queued && !beforeNetwork()) {
                        null
                    } else {
                        onHostSelected(hop.host)
                        executeHopRequest(target, hop, hasNextHop)
                    }
                }
            } catch (e: CancellationException) {
                if (granted) reportCleanCancelled(egress, context)
                throw e
            }
        return when (outcome) {
            is NetworkGateway.LeaseOutcome.Refused -> mapRefusal(outcome.admission)
            is NetworkGateway.LeaseOutcome.Executed -> settleHopOutcome(egress, context, outcome.value)
        }
    }

    private suspend fun trySmartOverflow(
        target: RepoWindowTarget,
        hops: List<UpdateHop>,
        primaryIndex: Int,
        context: NetworkAttemptContext,
        onHostSelected: (String) -> Unit,
        onGranted: () -> Unit,
        overflowResults: MutableMap<Int, HopResult>,
    ): HopResult? {
        val primaryHost = hops[primaryIndex].host
        val githubEligible = updateEgress.isGithubAuthenticated()
        for (candidateIndex in (primaryIndex + 1) until hops.size) {
            val candidateHop = hops[candidateIndex]
            if (candidateHop.kind == UpdateHopKind.GitHub && !githubEligible) continue
            val candidateHasNext = candidateIndex + 1 < hops.size
            val candidateEgress = egressFor(candidateHop, target.allowAnonGithubDirect)
            val candidateContext =
                context.copy(
                    attemptId = "${context.attemptId ?: "hop"}-$candidateIndex-${candidateHop.kind.name.lowercase()}-overflow",
                    hasNextHop = candidateHasNext,
                )
            val candidateAdmission = gateway.admit(candidateEgress, candidateContext)
            if (candidateAdmission is NetworkGateway.Admission.Grant) {
                onHostSelected(candidateHop.host)
                val result =
                    executeUnderLease(candidateEgress, candidateContext) {
                        gateway.useGrantedLease(candidateAdmission.lease, onGranted) {
                            executeHopRequest(target, candidateHop, candidateHasNext)
                        }
                    }
                if (result is HopResult.Releases) return result
                overflowResults[candidateIndex] = result
                onHostSelected(primaryHost)
            }
        }
        return null
    }

    private suspend fun executeUnderLease(
        egress: NetworkEgress,
        context: NetworkAttemptContext,
        block: suspend () -> HopOutcome,
    ): HopResult {
        val outcome =
            try {
                block()
            } catch (e: CancellationException) {
                reportCleanCancelled(egress, context)
                throw e
            }
        return settleHopOutcome(egress, context, outcome)
    }

    private suspend fun settleHopOutcome(
        egress: NetworkEgress,
        context: NetworkAttemptContext,
        outcome: HopOutcome?,
    ): HopResult {
        if (outcome == null) return HopResult.CheckDisabled
        gateway.reportSignal(egress = egress, signal = outcome.signal, context = context)
        return outcome.result
    }

    private suspend fun reportCleanCancelled(
        egress: NetworkEgress,
        context: NetworkAttemptContext,
    ) {
        withContext(NonCancellable) {
            gateway.reportSignal(
                egress = egress,
                signal = AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.CleanCancelled),
                context = context,
            )
        }
    }

    private fun mapRefusal(admission: NetworkGateway.Admission): HopResult =
        when (admission) {
            is NetworkGateway.Admission.FailFast -> {
                HopResult.TerminalFailure(TaskFailure(admission.code, admission.retryAfterMs, admission.reason))
            }

            is NetworkGateway.Admission.SwitchHop -> {
                HopResult.SwitchHop(admission.code, admission.retryAfterMs)
            }

            is NetworkGateway.Admission.WaitSignal -> {
                HopResult.TerminalFailure(TaskFailure(FailureCode.ResourceStuck, detail = admission.reason))
            }

            is NetworkGateway.Admission.DeferUntil -> {
                HopResult.TerminalFailure(TaskFailure(FailureCode.CooldownActive, detail = admission.reason))
            }

            is NetworkGateway.Admission.Grant -> {
                HopResult.TerminalFailure(TaskFailure(FailureCode.Unexpected, detail = "queuedGrantRefused"))
            }
        }

    private suspend fun executeHopRequest(
        target: RepoWindowTarget,
        hop: UpdateHop,
        hasNextHop: Boolean,
    ): HopOutcome =
        when (hop.kind) {
            UpdateHopKind.Backend -> runBackendHop(target, hasNextHop)
            UpdateHopKind.GitHub -> classifyGithubResponse(githubFetch(target))
            UpdateHopKind.Forgejo -> runForgejoHop(hop.host, target)
        }

    private suspend fun runBackendHop(
        target: RepoWindowTarget,
        hasNextHop: Boolean,
    ): HopOutcome {
        val result =
            try {
                backendFetch(target)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        val releases = result.getOrNull()
        if (releases != null) {
            return HopOutcome(
                AdapterSignal.Ok,
                HopResult.Releases(
                    releases = releases.toRawReleaseWindow(),
                    sourceKind = SourceKind.KOMI_BACKEND,
                    sourceHost = UpdateEgress.BACKEND_HOST,
                ),
            )
        }
        val error = result.exceptionOrNull()
        val signal =
            if (error != null) {
                GatewayNetworkRunner.classifyBackendThrowableSignal(
                    error = error,
                    hasNextHop = hasNextHop,
                    isSignedIn = updateEgress.isGithubAuthenticated(),
                )
            } else {
                AdapterSignal.HardFail(reason = "backendError", isConnectivityError = false)
            }
        if (error != null && signal is AdapterSignal.HardFail && signal.isConnectivityError) {
            logger.warn("Backend update-check request failed", error)
        }
        return HopOutcome(signal, mapSignalToHopResult(signal, hasNextHop = hasNextHop))
    }

    private suspend fun runForgejoHop(
        host: String,
        target: RepoWindowTarget,
    ): HopOutcome {
        val result =
            try {
                forgejoFetch(host, target)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        val releases = result.getOrNull()
        if (releases != null) {
            return HopOutcome(
                AdapterSignal.Ok,
                HopResult.Releases(
                    releases = releases.toRawReleaseWindow(),
                    sourceKind = SourceKind.FORGEJO,
                    sourceHost = host,
                ),
            )
        }
        val error = result.exceptionOrNull()
        val signal =
            if (error != null) {
                GatewayNetworkRunner.classifyThrowableSignal(error)
            } else {
                AdapterSignal.HardFail(reason = "forgejoError", isConnectivityError = false)
            }
        if (error != null && signal is AdapterSignal.HardFail && signal.isConnectivityError) {
            logger.warn("Forgejo update-check request failed for $host", error)
        }
        return HopOutcome(signal, mapSignalToHopResult(signal, hasNextHop = false))
    }

    private fun egressFor(
        hop: UpdateHop,
        allowAnonGithubDirect: Boolean,
    ): NetworkEgress {
        val source = if (allowAnonGithubDirect) NetworkSource.UpdateCheck else NetworkSource.Browse
        return when (hop.kind) {
            UpdateHopKind.Backend -> updateEgress.backend(source)
            UpdateHopKind.GitHub -> updateEgress.github(source)
            UpdateHopKind.Forgejo -> updateEgress.forgejo(hop.host, source)
        }
    }
}

private sealed interface HopResult {
    data class Releases(
        val releases: List<GithubRelease>,
        val sourceKind: SourceKind,
        val sourceHost: String?,
    ) : HopResult

    data class SwitchHop(
        val code: FailureCode,
        val retryAfterMs: Long? = null,
    ) : HopResult

    data class TerminalFailure(
        val failure: TaskFailure,
    ) : HopResult

    data object CheckDisabled : HopResult
}

private class HopOutcome(
    val signal: AdapterSignal,
    val result: HopResult,
)

private fun mapSignalToHopResult(
    signal: AdapterSignal,
    hasNextHop: Boolean,
): HopResult =
    when (signal) {
        is AdapterSignal.RateLimited -> {
            val retryMs = resolveRateLimitCooldownMs(signal)
            if (hasNextHop) {
                HopResult.SwitchHop(FailureCode.CooldownActive, retryAfterMs = retryMs)
            } else {
                HopResult.TerminalFailure(TaskFailure(FailureCode.CooldownActive, retryAfterMs = retryMs))
            }
        }

        is AdapterSignal.TargetTerminal -> {
            val code =
                when (signal.kind) {
                    AdapterSignal.TerminalKind.TargetNotFound -> FailureCode.TargetNotFound

                    AdapterSignal.TerminalKind.Unauthorized,
                    AdapterSignal.TerminalKind.Forbidden,
                    -> FailureCode.AuthRequired

                    AdapterSignal.TerminalKind.AssetLinkExpired -> FailureCode.AssetExpired

                    AdapterSignal.TerminalKind.CleanCancelled -> FailureCode.Unexpected
                }
            HopResult.TerminalFailure(TaskFailure(code))
        }

        is AdapterSignal.SoftGlitch -> {
            if (hasNextHop) {
                val code = if (signal.reason == "hopMissFallbackable") FailureCode.TargetNotFound else FailureCode.NetworkUnreachable
                HopResult.SwitchHop(code)
            } else {
                HopResult.TerminalFailure(TaskFailure(FailureCode.NetworkUnreachable, detail = signal.reason))
            }
        }

        is AdapterSignal.HardFail -> {
            if (hasNextHop) {
                HopResult.SwitchHop(FailureCode.NetworkUnreachable)
            } else {
                HopResult.TerminalFailure(TaskFailure(FailureCode.NetworkUnreachable, detail = signal.reason))
            }
        }

        AdapterSignal.Ok,
        is AdapterSignal.ZombieChanged,
        -> {
            HopResult.TerminalFailure(TaskFailure(FailureCode.Unexpected))
        }
    }

private fun classifyGithubResponse(response: GithubWindowResponse): HopOutcome =
    when (response) {
        is GithubWindowResponse.Success -> {
            HopOutcome(
                AdapterSignal.Ok,
                HopResult.Releases(
                    releases = response.releases,
                    sourceKind = SourceKind.GITHUB_DIRECT,
                    sourceHost = UpdateEgress.GITHUB_HOST,
                ),
            )
        }

        GithubWindowResponse.NotFound -> {
            terminalOutcome(AdapterSignal.TerminalKind.TargetNotFound, FailureCode.TargetNotFound)
        }

        GithubWindowResponse.Unauthorized -> {
            terminalOutcome(AdapterSignal.TerminalKind.Unauthorized, FailureCode.AuthRequired)
        }

        GithubWindowResponse.Forbidden -> {
            terminalOutcome(AdapterSignal.TerminalKind.Forbidden, FailureCode.AuthRequired)
        }

        is GithubWindowResponse.RateLimited -> {
            val signal =
                AdapterSignal.RateLimited(
                    retryAfterHeader = response.retryAfterHeader,
                    resetEpochSeconds = response.resetEpochSeconds,
                    httpDateHeader = response.httpDateHeader,
                )
            val retryMs = resolveRateLimitCooldownMs(signal, maxCooldownMs = RateLimitDurationResolver.GITHUB_MAX_COOLDOWN_MS)
            HopOutcome(signal, HopResult.TerminalFailure(TaskFailure(FailureCode.CooldownActive, retryAfterMs = retryMs)))
        }

        is GithubWindowResponse.FakeOkHtmlHijack -> {
            hardFailOutcome("fake200HtmlHijack", isConnectivity = false)
        }

        is GithubWindowResponse.ServerError -> {
            hardFailOutcome("http${response.statusCode}", isConnectivity = false)
        }

        is GithubWindowResponse.NetworkFailure -> {
            hardFailOutcome(response.detail ?: "networkFailure", isConnectivity = response.isConnectivityError)
        }
    }

private fun terminalOutcome(
    kind: AdapterSignal.TerminalKind,
    code: FailureCode,
): HopOutcome = HopOutcome(AdapterSignal.TargetTerminal(kind), HopResult.TerminalFailure(TaskFailure(code)))

private fun hardFailOutcome(
    reason: String,
    isConnectivity: Boolean,
): HopOutcome =
    HopOutcome(
        AdapterSignal.HardFail(reason = reason, isConnectivityError = isConnectivity),
        HopResult.TerminalFailure(TaskFailure(FailureCode.NetworkUnreachable, detail = reason)),
    )

private fun resolveRateLimitCooldownMs(
    signal: AdapterSignal.RateLimited,
    maxCooldownMs: Long = RateLimitDurationResolver.OTHER_MAX_COOLDOWN_MS,
): Long =
    RateLimitDurationResolver
        .resolve(
            retryAfterHeader = signal.retryAfterHeader,
            retryAfterSeconds = signal.retryAfterSeconds,
            resetEpochSeconds = signal.resetEpochSeconds,
            httpDateHeader = signal.httpDateHeader,
            localWallNowMs = Clock.System.now().toEpochMilliseconds(),
            maxCooldownMs = maxCooldownMs,
        ).durationMs

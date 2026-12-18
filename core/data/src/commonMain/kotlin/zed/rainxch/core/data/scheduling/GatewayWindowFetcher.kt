@file:Suppress("TooManyFunctions")

package zed.rainxch.core.data.scheduling

import io.ktor.client.HttpClient
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import zed.rainxch.core.data.dto.ReleaseNetwork
import zed.rainxch.core.data.local.db.entities.InstalledAppEntity
import zed.rainxch.core.data.mappers.toReleaseWindow
import zed.rainxch.core.data.network.BackendApiClient
import zed.rainxch.core.data.network.ForgejoClientRegistry
import zed.rainxch.core.data.network.GatewayNetworkRunner
import zed.rainxch.core.data.repository.GithubWindowResponse
import zed.rainxch.core.data.repository.fetchGithubReleaseWindowDetailed
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.TaskFailure
import zed.rainxch.core.domain.scheduling.TaskWaitReason
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock

private const val RELEASE_WINDOW = 50

// Executes the full route inside one call. Each hop is admitted by the gateway, the hop request
// finishes before the lease is released, and AdapterSignal is reported before the next hop starts.
@Suppress("TooGenericExceptionCaught", "LongParameterList")
internal class GatewayWindowFetcher(
    private val backendApiClient: BackendApiClient,
    private val githubClient: () -> HttpClient,
    private val forgejoClientRegistry: ForgejoClientRegistry,
    private val gateway: NetworkGateway,
    private val updateEgress: UpdateEgress,
    private val logger: KomiStoreLogger,
    private val smartOverflowEnabled: Boolean = false,
    private val backendFetch: suspend (InstalledAppEntity) -> Result<List<ReleaseNetwork>> = { app ->
        backendApiClient.getReleases(
            owner = app.repoOwner,
            name = app.repoName,
            perPage = RELEASE_WINDOW,
        )
    },
    private val githubFetch: suspend (InstalledAppEntity) -> GithubWindowResponse = { app ->
        fetchGithubReleaseWindowDetailed(
            client = githubClient(),
            owner = app.repoOwner,
            repo = app.repoName,
            includePreReleases = app.includePreReleases,
            perPage = RELEASE_WINDOW,
            installedVersion = app.installedVersion,
        )
    },
    private val forgejoFetch: suspend (String, InstalledAppEntity) -> Result<List<ReleaseNetwork>> = { host, app ->
        forgejoClientRegistry
            .clientFor(host)
            .getReleases(app.repoOwner, app.repoName, perPage = RELEASE_WINDOW)
    },
) : UpdateWindowFetcher {
    override fun routeFor(app: InstalledAppEntity): List<UpdateHop> =
        if (app.sourceHost != null) {
            listOf(UpdateHop(UpdateHopKind.Forgejo, app.sourceHost.trim().lowercase()))
        } else {
            listOf(
                UpdateHop(UpdateHopKind.Backend, UpdateEgress.BACKEND_HOST),
                UpdateHop(UpdateHopKind.GitHub, UpdateEgress.GITHUB_HOST),
            )
        }

    override suspend fun fetchWindow(
        app: InstalledAppEntity,
        context: NetworkAttemptContext,
        onHostSelected: (String) -> Unit,
    ): WindowFetchResult =
        fetchWindowWithCallbacks(
            app = app,
            context = context,
            onHostSelected = onHostSelected,
            onWait = {},
            onGranted = {},
            beforeNetwork = { true },
        )

    @Suppress("ReturnCount", "LongParameterList")
    override suspend fun fetchWindowWithCallbacks(
        app: InstalledAppEntity,
        context: NetworkAttemptContext,
        onHostSelected: (String) -> Unit,
        onWait: (TaskWaitReason) -> Unit,
        onGranted: () -> Unit,
        beforeNetwork: suspend () -> Boolean,
    ): WindowFetchResult {
        val hops = routeFor(app)
        if (hops.isEmpty()) {
            return WindowFetchResult.TerminalFailure(
                TaskFailure(FailureCode.NetworkUnreachable, detail = "routeExhausted"),
            )
        }
        val overflowResults = mutableMapOf<Int, HopResult>()
        for ((hopIndex, hop) in hops.withIndex()) {
            val hasNextHop = hopIndex + 1 < hops.size
            val egress = egressFor(hop)
            val attemptContext =
                context.copy(
                    attemptId = "${context.attemptId ?: "hop"}-$hopIndex-${hop.kind.name.lowercase()}",
                    hasNextHop = hasNextHop,
                )
            val hopResult =
                overflowResults.remove(hopIndex)
                    ?: executeHopWithAdmission(
                        app = app,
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
            when (hopResult) {
                is HopResult.Releases -> {
                    return WindowFetchResult.Releases(hopResult.releases)
                }

                is HopResult.TerminalFailure -> {
                    return WindowFetchResult.TerminalFailure(hopResult.failure)
                }

                HopResult.CheckDisabled -> {
                    return WindowFetchResult.CheckDisabled
                }

                is HopResult.SwitchHop -> {
                    if (!hasNextHop) {
                        return WindowFetchResult.TerminalFailure(
                            TaskFailure(hopResult.code, hopResult.retryAfterMs),
                        )
                    }
                    onWait(TaskWaitReason.RetryingHop)
                }
            }
        }
        return WindowFetchResult.TerminalFailure(
            TaskFailure(FailureCode.NetworkUnreachable, detail = "routeExhausted"),
        )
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
        app: InstalledAppEntity,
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
                            executeHopRequest(app, hop, hasNextHop)
                        }
                    }
                }

                is NetworkGateway.Admission.WaitSignal -> {
                    trySmartOverflow(
                        app = app,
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
                        executeHopRequest(app, hop, hasNextHop)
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

    // Overflow probes subsequent eligible idle hops when the primary healthy hop is slot-saturated.
    private suspend fun trySmartOverflow(
        app: InstalledAppEntity,
        hops: List<UpdateHop>,
        primaryIndex: Int,
        context: NetworkAttemptContext,
        onHostSelected: (String) -> Unit,
        onGranted: () -> Unit,
        overflowResults: MutableMap<Int, HopResult>,
    ): HopResult? {
        val primaryHost = hops[primaryIndex].host
        for (candidateIndex in (primaryIndex + 1) until hops.size) {
            val candidateHop = hops[candidateIndex]
            if (candidateHop.kind == UpdateHopKind.GitHub && !updateEgress.isGithubAuthenticated()) continue
            val candidateHasNext = candidateIndex + 1 < hops.size
            val candidateEgress = egressFor(candidateHop)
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
                            executeHopRequest(app, candidateHop, candidateHasNext)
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
        app: InstalledAppEntity,
        hop: UpdateHop,
        hasNextHop: Boolean,
    ): HopOutcome =
        when (hop.kind) {
            UpdateHopKind.Backend -> runBackendHop(app, hasNextHop)
            UpdateHopKind.GitHub -> classifyGithubResponse(githubFetch(app))
            UpdateHopKind.Forgejo -> runForgejoHop(hop.host, app)
        }

    private suspend fun runBackendHop(
        app: InstalledAppEntity,
        hasNextHop: Boolean,
    ): HopOutcome {
        val result =
            try {
                backendFetch(app)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        val releases = result.getOrNull()
        if (releases != null) {
            return HopOutcome(
                AdapterSignal.Ok,
                HopResult.Releases(releases.toReleaseWindow(app.includePreReleases, app.installedVersion)),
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
        app: InstalledAppEntity,
    ): HopOutcome {
        val result =
            try {
                forgejoFetch(host, app)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        val releases = result.getOrNull()
        if (releases != null) {
            return HopOutcome(
                AdapterSignal.Ok,
                HopResult.Releases(releases.toReleaseWindow(app.includePreReleases, app.installedVersion)),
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

    private fun egressFor(hop: UpdateHop): NetworkEgress =
        when (hop.kind) {
            UpdateHopKind.Backend -> updateEgress.backend()
            UpdateHopKind.GitHub -> updateEgress.github()
            UpdateHopKind.Forgejo -> updateEgress.forgejo(hop.host)
        }
}

private sealed interface HopResult {
    data class Releases(
        val releases: List<zed.rainxch.core.domain.model.account.github.GithubRelease>,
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
            HopOutcome(AdapterSignal.Ok, HopResult.Releases(response.releases))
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

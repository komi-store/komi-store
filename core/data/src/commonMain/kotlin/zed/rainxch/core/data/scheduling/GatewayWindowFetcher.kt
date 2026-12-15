@file:Suppress("TooManyFunctions")

package zed.rainxch.core.data.scheduling

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.util.network.UnresolvedAddressException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import zed.rainxch.core.data.dto.ReleaseNetwork
import zed.rainxch.core.data.local.db.entities.InstalledAppEntity
import zed.rainxch.core.data.mappers.toReleaseWindow
import zed.rainxch.core.data.network.BackendApiClient
import zed.rainxch.core.data.network.BackendException
import zed.rainxch.core.data.network.ForgejoClientRegistry
import zed.rainxch.core.data.network.HttpStatusException
import zed.rainxch.core.data.network.RateLimitedException
import zed.rainxch.core.data.repository.GithubWindowResponse
import zed.rainxch.core.data.repository.fetchGithubReleaseWindowDetailed
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.error.RateLimitException
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.TaskFailure
import zed.rainxch.core.domain.scheduling.TaskWaitReason
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock

private const val RELEASE_WINDOW = 50
private const val HTTP_UNAUTHORIZED = 401
private const val HTTP_FORBIDDEN = 403
private const val HTTP_NOT_FOUND = 404
private const val HTTP_TOO_MANY_REQUESTS = 429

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

    @Suppress("ReturnCount")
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
        if (smartOverflowEnabled && hasNextHop) {
            when (val admission = gateway.admit(egress, context)) {
                is NetworkGateway.Admission.Grant -> {
                    // Keep the admitted lease: releasing it and re-entering withLease would
                    // charge the bucket twice (and burn the overflow coupon twice).
                    onHostSelected(hop.host)
                    return executeAdmittedHop(
                        app = app,
                        hop = hop,
                        hasNextHop = hasNextHop,
                        egress = egress,
                        context = context,
                        lease = admission.lease,
                        onGranted = onGranted,
                    )
                }

                is NetworkGateway.Admission.WaitSignal -> {
                    val overflow =
                        trySmartOverflow(
                            app = app,
                            hops = hops,
                            primaryIndex = hopIndex,
                            context = context,
                            onHostSelected = onHostSelected,
                            onGranted = onGranted,
                            overflowResults = overflowResults,
                        )
                    if (overflow != null) return overflow
                }

                is NetworkGateway.Admission.DeferUntil -> {
                    // Let withLease queue the primary hop; overflow is only used for slot saturation.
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
                if (granted) {
                    withContext(NonCancellable) {
                        gateway.reportSignal(
                            egress = egress,
                            signal = AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.CleanCancelled),
                            context = context,
                        )
                    }
                }
                throw e
            }
        return when (outcome) {
            is NetworkGateway.LeaseOutcome.Refused -> {
                when (val admission = outcome.admission) {
                    is NetworkGateway.Admission.FailFast -> {
                        HopResult.TerminalFailure(
                            TaskFailure(admission.code, admission.retryAfterMs, admission.reason),
                        )
                    }

                    is NetworkGateway.Admission.SwitchHop -> {
                        HopResult.SwitchHop(admission.code, admission.retryAfterMs)
                    }

                    is NetworkGateway.Admission.WaitSignal -> {
                        HopResult.TerminalFailure(
                            TaskFailure(FailureCode.ResourceStuck, detail = admission.reason),
                        )
                    }

                    is NetworkGateway.Admission.DeferUntil -> {
                        HopResult.TerminalFailure(
                            TaskFailure(FailureCode.CooldownActive, detail = admission.reason),
                        )
                    }

                    is NetworkGateway.Admission.Grant -> {
                        HopResult.TerminalFailure(
                            TaskFailure(FailureCode.Unexpected, detail = "queuedGrantRefused"),
                        )
                    }
                }
            }

            is NetworkGateway.LeaseOutcome.Executed -> {
                val hopOutcome = outcome.value
                if (hopOutcome == null) {
                    HopResult.CheckDisabled
                } else {
                    gateway.reportSignal(egress = egress, signal = hopOutcome.signal, context = context)
                    hopOutcome.result
                }
            }
        }
    }

    // Overflow probes subsequent healthy idle hops when the primary healthy hop is slot-saturated.
    // Updates selected host before network I/O for accurate attribution; if an overflow hop fails,
    // restores primary host and falls back to primary withLease queueing.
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
                    executeAdmittedHop(
                        app = app,
                        hop = candidateHop,
                        hasNextHop = candidateHasNext,
                        egress = candidateEgress,
                        context = candidateContext,
                        lease = candidateAdmission.lease,
                        onGranted = onGranted,
                    )
                if (result is HopResult.Releases) {
                    return result
                }
                overflowResults[candidateIndex] = result
                onHostSelected(primaryHost)
            }
        }
        return null
    }

    private suspend fun executeAdmittedHop(
        app: InstalledAppEntity,
        hop: UpdateHop,
        hasNextHop: Boolean,
        egress: NetworkEgress,
        context: NetworkAttemptContext,
        lease: NetworkGateway.Lease,
        onGranted: () -> Unit,
    ): HopResult {
        val outcome: HopOutcome =
            try {
                gateway.useGrantedLease(lease, onGranted) {
                    executeHopRequest(app, hop, hasNextHop)
                }
            } catch (e: CancellationException) {
                withContext(NonCancellable) {
                    gateway.reportSignal(
                        egress = egress,
                        signal = AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.CleanCancelled),
                        context = context,
                    )
                }
                throw e
            }

        gateway.reportSignal(egress = egress, signal = outcome.signal, context = context)
        return outcome.result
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
        return if (releases != null) {
            HopOutcome(AdapterSignal.Ok, HopResult.Releases(releases.toReleaseWindow(app.includePreReleases)))
        } else {
            classifyBackendFailure(
                error = result.exceptionOrNull(),
                hasNextHop = hasNextHop,
                isSignedIn = updateEgress.isGithubAuthenticated(),
                logger = logger,
            )
        }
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
        return if (releases != null) {
            HopOutcome(AdapterSignal.Ok, HopResult.Releases(releases.toReleaseWindow(app.includePreReleases)))
        } else {
            classifyForgejoFailure(host, result.exceptionOrNull(), logger)
        }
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

private fun classifyBackendFailure(
    error: Throwable?,
    hasNextHop: Boolean,
    isSignedIn: Boolean,
    logger: KomiStoreLogger,
): HopOutcome =
    when (error) {
        is RateLimitedException -> {
            val retryMs =
                resolveRateLimitCooldownMs(
                    retryAfterHeader = error.retryAfterHeader,
                    retryAfterSeconds = error.retryAfterSeconds,
                    resetEpochSeconds = error.resetEpochSeconds,
                    httpDateHeader = error.httpDateHeader,
                )
            val signal =
                AdapterSignal.RateLimited(
                    retryAfterHeader = error.retryAfterHeader,
                    retryAfterSeconds = error.retryAfterSeconds,
                    resetEpochSeconds = error.resetEpochSeconds,
                    httpDateHeader = error.httpDateHeader,
                )
            val hopResult =
                if (hasNextHop) {
                    HopResult.SwitchHop(FailureCode.CooldownActive, retryAfterMs = retryMs)
                } else {
                    HopResult.TerminalFailure(TaskFailure(FailureCode.CooldownActive, retryAfterMs = retryMs))
                }
            HopOutcome(signal, hopResult)
        }

        is BackendException -> {
            classifyBackendHttpStatus(error.statusCode, hasNextHop, isSignedIn)
        }

        is HttpStatusException -> {
            classifyBackendHttpStatus(error.statusCode, hasNextHop, isSignedIn)
        }

        else -> {
            val connectivity = isConnectivityThrowable(error)
            if (error != null) logger.warn("Backend update-check request failed", error)
            val reason = error?.let { it::class.simpleName } ?: "backendError"
            val hopResult =
                if (hasNextHop) {
                    HopResult.SwitchHop(FailureCode.NetworkUnreachable)
                } else {
                    HopResult.TerminalFailure(TaskFailure(FailureCode.NetworkUnreachable, detail = reason))
                }
            HopOutcome(AdapterSignal.HardFail(reason = reason, isConnectivityError = connectivity), hopResult)
        }
    }

private fun classifyBackendHttpStatus(
    statusCode: Int,
    hasNextHop: Boolean,
    isSignedIn: Boolean,
): HopOutcome =
    when (statusCode) {
        HTTP_NOT_FOUND -> {
            if (isSignedIn && hasNextHop) {
                HopOutcome(
                    AdapterSignal.SoftGlitch("hopMissFallbackable"),
                    HopResult.SwitchHop(FailureCode.TargetNotFound),
                )
            } else {
                HopOutcome(
                    AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.TargetNotFound),
                    HopResult.TerminalFailure(TaskFailure(FailureCode.TargetNotFound)),
                )
            }
        }

        HTTP_UNAUTHORIZED -> {
            HopOutcome(
                AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.Unauthorized),
                HopResult.TerminalFailure(TaskFailure(FailureCode.AuthRequired)),
            )
        }

        HTTP_FORBIDDEN -> {
            HopOutcome(
                AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.Forbidden),
                HopResult.TerminalFailure(TaskFailure(FailureCode.AuthRequired)),
            )
        }

        else -> {
            val result =
                if (hasNextHop) {
                    HopResult.SwitchHop(FailureCode.NetworkUnreachable)
                } else {
                    HopResult.TerminalFailure(TaskFailure(FailureCode.NetworkUnreachable, detail = "http$statusCode"))
                }
            HopOutcome(AdapterSignal.HardFail(reason = "http$statusCode", isConnectivityError = false), result)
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
            githubRateLimitedOutcome(response)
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

private fun githubRateLimitedOutcome(response: GithubWindowResponse.RateLimited): HopOutcome {
    val retryAfterMs =
        resolveRateLimitCooldownMs(
            retryAfterHeader = response.retryAfterHeader,
            resetEpochSeconds = response.resetEpochSeconds,
            httpDateHeader = response.httpDateHeader,
            maxCooldownMs = RateLimitDurationResolver.GITHUB_MAX_COOLDOWN_MS,
        )
    return HopOutcome(
        AdapterSignal.RateLimited(
            retryAfterHeader = response.retryAfterHeader,
            resetEpochSeconds = response.resetEpochSeconds,
            httpDateHeader = response.httpDateHeader,
        ),
        HopResult.TerminalFailure(TaskFailure(FailureCode.CooldownActive, retryAfterMs = retryAfterMs)),
    )
}

@Suppress("ReturnCount")
private fun classifyForgejoFailure(
    host: String,
    error: Throwable?,
    logger: KomiStoreLogger,
): HopOutcome {
    if (error is RateLimitException) {
        val info = error.rateLimitInfo
        val retryAfterMs =
            resolveRateLimitCooldownMs(
                retryAfterHeader = info.retryAfterHeader,
                retryAfterSeconds = info.retryAfterSeconds,
                resetEpochSeconds = info.resetTimestamp.takeIf { it > 0L },
                httpDateHeader = info.serverDateHeader,
            )
        return HopOutcome(
            AdapterSignal.RateLimited(
                retryAfterHeader = info.retryAfterHeader,
                retryAfterSeconds = info.retryAfterSeconds,
                resetEpochSeconds = info.resetTimestamp.takeIf { it > 0L },
                httpDateHeader = info.serverDateHeader,
            ),
            HopResult.TerminalFailure(TaskFailure(FailureCode.CooldownActive, retryAfterMs = retryAfterMs)),
        )
    }
    if (error is HttpStatusException && error.isRateLimitedResponse) {
        val retryAfterMs =
            resolveRateLimitCooldownMs(
                retryAfterHeader = error.retryAfterHeader,
                retryAfterSeconds = error.retryAfterSeconds,
                resetEpochSeconds = error.resetEpochSeconds,
                httpDateHeader = error.httpDateHeader,
            )
        return HopOutcome(
            AdapterSignal.RateLimited(
                retryAfterHeader = error.retryAfterHeader,
                retryAfterSeconds = error.retryAfterSeconds,
                resetEpochSeconds = error.resetEpochSeconds,
                httpDateHeader = error.httpDateHeader,
            ),
            HopResult.TerminalFailure(TaskFailure(FailureCode.CooldownActive, retryAfterMs = retryAfterMs)),
        )
    }
    val httpCode =
        when (error) {
            is BackendException -> error.statusCode
            is HttpStatusException -> error.statusCode
            else -> parseHttpStatusFromMessage(error?.message)
        }
    return if (httpCode != null) {
        classifyForgejoHttpStatus(httpCode)
    } else {
        val connectivity = isConnectivityThrowable(error)
        if (error != null) logger.warn("Forgejo update-check request failed for $host", error)
        val reason = error?.let { it::class.simpleName } ?: "forgejoError"
        HopOutcome(
            AdapterSignal.HardFail(reason = reason, isConnectivityError = connectivity),
            HopResult.TerminalFailure(TaskFailure(FailureCode.NetworkUnreachable, detail = reason)),
        )
    }
}

private fun classifyForgejoHttpStatus(httpCode: Int): HopOutcome =
    when (httpCode) {
        HTTP_NOT_FOUND -> {
            HopOutcome(
                AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.TargetNotFound),
                HopResult.TerminalFailure(TaskFailure(FailureCode.TargetNotFound)),
            )
        }

        HTTP_UNAUTHORIZED -> {
            HopOutcome(
                AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.Unauthorized),
                HopResult.TerminalFailure(TaskFailure(FailureCode.AuthRequired)),
            )
        }

        HTTP_FORBIDDEN -> {
            HopOutcome(
                AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.Forbidden),
                HopResult.TerminalFailure(TaskFailure(FailureCode.AuthRequired)),
            )
        }

        HTTP_TOO_MANY_REQUESTS -> {
            HopOutcome(
                AdapterSignal.RateLimited(),
                HopResult.TerminalFailure(
                    TaskFailure(FailureCode.CooldownActive, retryAfterMs = RateLimitDurationResolver.MIN_COOLDOWN_MS),
                ),
            )
        }

        else -> {
            HopOutcome(
                AdapterSignal.HardFail(reason = "http$httpCode", isConnectivityError = false),
                HopResult.TerminalFailure(TaskFailure(FailureCode.NetworkUnreachable, detail = "http$httpCode")),
            )
        }
    }

private fun resolveRateLimitCooldownMs(
    retryAfterHeader: String? = null,
    retryAfterSeconds: Long? = null,
    resetEpochSeconds: Long? = null,
    httpDateHeader: String? = null,
    maxCooldownMs: Long = RateLimitDurationResolver.OTHER_MAX_COOLDOWN_MS,
): Long =
    RateLimitDurationResolver
        .resolve(
            retryAfterHeader = retryAfterHeader,
            retryAfterSeconds = retryAfterSeconds,
            resetEpochSeconds = resetEpochSeconds,
            httpDateHeader = httpDateHeader,
            localWallNowMs = Clock.System.now().toEpochMilliseconds(),
            maxCooldownMs = maxCooldownMs,
        ).durationMs

private fun isConnectivityThrowable(error: Throwable?): Boolean =
    error is HttpRequestTimeoutException ||
        error is UnresolvedAddressException ||
        error is IOException

private fun parseHttpStatusFromMessage(message: String?): Int? {
    if (message == null || !message.startsWith("HTTP ")) return null
    return message
        .removePrefix("HTTP ")
        .substringBefore(':')
        .trim()
        .toIntOrNull()
}

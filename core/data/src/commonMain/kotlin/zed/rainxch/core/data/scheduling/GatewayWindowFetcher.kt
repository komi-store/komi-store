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
import zed.rainxch.core.data.network.RateLimitedException
import zed.rainxch.core.data.repository.GithubWindowResponse
import zed.rainxch.core.data.repository.fetchGithubReleaseWindowDetailed
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.error.RateLimitException
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.TaskFailure
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException

private const val RELEASE_WINDOW = 50
private const val MILLIS_PER_SECOND = 1_000L
private const val HTTP_UNAUTHORIZED = 401
private const val HTTP_FORBIDDEN = 403
private const val HTTP_NOT_FOUND = 404
private const val HTTP_TOO_MANY_REQUESTS = 429

// Executes one hop at a time: admits -> runs request -> releases lease in finally -> reports
// Narrow Gate 1 signal -> returns Narrow Gate 2 / hop verdict to the coordinator.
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
    override suspend fun fetchHop(
        app: InstalledAppEntity,
        hopIndex: Int,
        context: NetworkAttemptContext,
        onHostSelected: (String) -> Unit,
    ): WindowHopResult {
        val hops = routeFor(app)
        if (hopIndex !in hops.indices) {
            return WindowHopResult.TerminalFailure(
                TaskFailure(FailureCode.NetworkUnreachable, detail = "routeExhausted"),
            )
        }
        val hop = hops[hopIndex]
        val hasNextHop = hopIndex + 1 < hops.size
        val egress = egressFor(hop)
        val attemptContext =
            context.copy(
                attemptId = "${context.attemptId ?: "hop"}-$hopIndex-${hop.kind.name.lowercase()}",
                hasNextHop = hasNextHop,
            )

        return when (val admission = gateway.admit(egress, attemptContext)) {
            is NetworkGateway.Admission.FailFast -> {
                WindowHopResult.TerminalFailure(
                    TaskFailure(admission.code, admission.retryAfterMs, admission.reason),
                )
            }

            is NetworkGateway.Admission.SwitchHop -> {
                WindowHopResult.SwitchHop(admission.code, admission.retryAfterMs)
            }

            is NetworkGateway.Admission.DeferUntil -> {
                WindowHopResult.DeferUntil(admission.monotonicAtMs, admission.reason)
            }

            is NetworkGateway.Admission.WaitSignal -> {
                if (smartOverflowEnabled && hasNextHop) {
                    trySmartOverflow(
                        app = app,
                        hops = hops,
                        primaryIndex = hopIndex,
                        context = context,
                        onHostSelected = onHostSelected,
                    ) ?: WindowHopResult.WaitSignal(admission.bucketId, admission.reason)
                } else {
                    WindowHopResult.WaitSignal(admission.bucketId, admission.reason)
                }
            }

            is NetworkGateway.Admission.Grant -> {
                onHostSelected(hop.host)
                executeAdmittedHop(app, hop, hasNextHop, egress, attemptContext, admission.lease)
            }
        }
    }

    // Overflow probes subsequent healthy idle hops when the primary healthy hop is slot-saturated.
    // Updates selected host before network I/O for accurate zombie attribution; if an overflow hop
    // fails, restores primary host and falls back to primary WaitSignal instead of failing the task.
    private suspend fun trySmartOverflow(
        app: InstalledAppEntity,
        hops: List<UpdateHop>,
        primaryIndex: Int,
        context: NetworkAttemptContext,
        onHostSelected: (String) -> Unit,
    ): WindowHopResult? {
        val primaryHost = hops[primaryIndex].host
        for (candidateIndex in (primaryIndex + 1) until hops.size) {
            val candidateHop = hops[candidateIndex]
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
                    )
                if (result is WindowHopResult.Releases) {
                    return result
                }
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
    ): WindowHopResult {
        var released = false
        val outcome: HopOutcome =
            try {
                when (hop.kind) {
                    UpdateHopKind.Backend -> runBackendHop(app, hasNextHop)
                    UpdateHopKind.GitHub -> classifyGithubResponse(githubFetch(app))
                    UpdateHopKind.Forgejo -> runForgejoHop(hop.host, app)
                }
            } catch (e: CancellationException) {
                withContext(NonCancellable) {
                    if (!released) {
                        released = true
                        gateway.release(lease)
                    }
                    gateway.reportSignal(
                        egress = egress,
                        signal = AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.CleanCancelled),
                        context = context,
                    )
                }
                throw e
            } finally {
                if (!released) {
                    released = true
                    gateway.release(lease)
                }
            }

        gateway.reportSignal(egress = egress, signal = outcome.signal, context = context)
        return outcome.result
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
            HopOutcome(AdapterSignal.Ok, WindowHopResult.Releases(releases.toReleaseWindow(app.includePreReleases)))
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
            HopOutcome(AdapterSignal.Ok, WindowHopResult.Releases(releases.toReleaseWindow(app.includePreReleases)))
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

private class HopOutcome(
    val signal: AdapterSignal,
    val result: WindowHopResult,
)

private fun classifyBackendFailure(
    error: Throwable?,
    hasNextHop: Boolean,
    isSignedIn: Boolean,
    logger: KomiStoreLogger,
): HopOutcome =
    when (error) {
        is RateLimitedException -> {
            val retryMs = error.retryAfterSeconds?.times(MILLIS_PER_SECOND)
            val signal =
                AdapterSignal.RateLimited(
                    retryAfterSeconds = error.retryAfterSeconds,
                    resetEpochSeconds = error.resetEpochSeconds,
                    httpDateHeader = error.httpDateHeader,
                )
            val hopResult =
                if (hasNextHop) {
                    WindowHopResult.SwitchHop(FailureCode.CooldownActive, retryAfterMs = retryMs)
                } else {
                    WindowHopResult.TerminalFailure(TaskFailure(FailureCode.CooldownActive, retryAfterMs = retryMs))
                }
            HopOutcome(signal, hopResult)
        }

        is BackendException -> {
            classifyBackendHttpStatus(error.statusCode, hasNextHop, isSignedIn)
        }

        else -> {
            val connectivity = isConnectivityThrowable(error)
            if (error != null) logger.warn("Backend update-check request failed", error)
            val reason = error?.let { it::class.simpleName } ?: "backendError"
            val hopResult =
                if (hasNextHop) {
                    WindowHopResult.SwitchHop(FailureCode.NetworkUnreachable)
                } else {
                    WindowHopResult.TerminalFailure(TaskFailure(FailureCode.NetworkUnreachable, detail = reason))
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
                    WindowHopResult.SwitchHop(FailureCode.TargetNotFound),
                )
            } else {
                HopOutcome(
                    AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.TargetNotFound),
                    WindowHopResult.TerminalFailure(TaskFailure(FailureCode.TargetNotFound)),
                )
            }
        }

        HTTP_UNAUTHORIZED -> {
            HopOutcome(
                AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.Unauthorized),
                WindowHopResult.TerminalFailure(TaskFailure(FailureCode.AuthRequired)),
            )
        }

        HTTP_FORBIDDEN -> {
            HopOutcome(
                AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.Forbidden),
                WindowHopResult.TerminalFailure(TaskFailure(FailureCode.AuthRequired)),
            )
        }

        else -> {
            val result =
                if (hasNextHop) {
                    WindowHopResult.SwitchHop(FailureCode.NetworkUnreachable)
                } else {
                    WindowHopResult.TerminalFailure(TaskFailure(FailureCode.NetworkUnreachable, detail = "http$statusCode"))
                }
            HopOutcome(AdapterSignal.HardFail(reason = "http$statusCode", isConnectivityError = false), result)
        }
    }

private fun classifyGithubResponse(response: GithubWindowResponse): HopOutcome =
    when (response) {
        is GithubWindowResponse.Success -> {
            HopOutcome(AdapterSignal.Ok, WindowHopResult.Releases(response.releases))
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
): HopOutcome = HopOutcome(AdapterSignal.TargetTerminal(kind), WindowHopResult.TerminalFailure(TaskFailure(code)))

private fun hardFailOutcome(
    reason: String,
    isConnectivity: Boolean,
): HopOutcome =
    HopOutcome(
        AdapterSignal.HardFail(reason = reason, isConnectivityError = isConnectivity),
        WindowHopResult.TerminalFailure(TaskFailure(FailureCode.NetworkUnreachable, detail = reason)),
    )

private fun githubRateLimitedOutcome(response: GithubWindowResponse.RateLimited): HopOutcome {
    val retryAfterMs =
        response.retryAfterHeader
            ?.trim()
            ?.toLongOrNull()
            ?.times(MILLIS_PER_SECOND)
            ?: RateLimitDurationResolver.MIN_COOLDOWN_MS
    return HopOutcome(
        AdapterSignal.RateLimited(
            retryAfterHeader = response.retryAfterHeader,
            resetEpochSeconds = response.resetEpochSeconds,
            httpDateHeader = response.httpDateHeader,
        ),
        WindowHopResult.TerminalFailure(TaskFailure(FailureCode.CooldownActive, retryAfterMs = retryAfterMs)),
    )
}

private fun classifyForgejoFailure(
    host: String,
    error: Throwable?,
    logger: KomiStoreLogger,
): HopOutcome {
    if (error is RateLimitException) {
        val info = error.rateLimitInfo
        val retryAfterMs = info.retryAfterSeconds?.times(MILLIS_PER_SECOND) ?: RateLimitDurationResolver.MIN_COOLDOWN_MS
        return HopOutcome(
            AdapterSignal.RateLimited(
                retryAfterSeconds = info.retryAfterSeconds,
                resetEpochSeconds = info.resetTimestamp.takeIf { it > 0L },
                httpDateHeader = info.serverDateHeader,
            ),
            WindowHopResult.TerminalFailure(TaskFailure(FailureCode.CooldownActive, retryAfterMs = retryAfterMs)),
        )
    }
    val httpCode = parseHttpStatusFromMessage(error?.message)
    return if (httpCode != null) {
        classifyForgejoHttpStatus(httpCode)
    } else {
        val connectivity = isConnectivityThrowable(error)
        if (error != null) logger.warn("Forgejo update-check request failed for $host", error)
        val reason = error?.let { it::class.simpleName } ?: "forgejoError"
        HopOutcome(
            AdapterSignal.HardFail(reason = reason, isConnectivityError = connectivity),
            WindowHopResult.TerminalFailure(TaskFailure(FailureCode.NetworkUnreachable, detail = reason)),
        )
    }
}

private fun classifyForgejoHttpStatus(httpCode: Int): HopOutcome =
    when (httpCode) {
        HTTP_NOT_FOUND -> {
            HopOutcome(
                AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.TargetNotFound),
                WindowHopResult.TerminalFailure(TaskFailure(FailureCode.TargetNotFound)),
            )
        }

        HTTP_UNAUTHORIZED -> {
            HopOutcome(
                AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.Unauthorized),
                WindowHopResult.TerminalFailure(TaskFailure(FailureCode.AuthRequired)),
            )
        }

        HTTP_FORBIDDEN -> {
            HopOutcome(
                AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.Forbidden),
                WindowHopResult.TerminalFailure(TaskFailure(FailureCode.AuthRequired)),
            )
        }

        HTTP_TOO_MANY_REQUESTS -> {
            HopOutcome(
                AdapterSignal.RateLimited(),
                WindowHopResult.TerminalFailure(
                    TaskFailure(FailureCode.CooldownActive, retryAfterMs = RateLimitDurationResolver.MIN_COOLDOWN_MS),
                ),
            )
        }

        else -> {
            HopOutcome(
                AdapterSignal.HardFail(reason = "http$httpCode", isConnectivityError = false),
                WindowHopResult.TerminalFailure(TaskFailure(FailureCode.NetworkUnreachable, detail = "http$httpCode")),
            )
        }
    }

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

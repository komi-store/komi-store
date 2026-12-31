package zed.rainxch.core.data.network

import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.isSuccess
import io.ktor.util.network.UnresolvedAddressException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import zed.rainxch.core.data.data_source.TokenStore
import zed.rainxch.core.data.mirror.RouteSelector
import zed.rainxch.core.data.scheduling.AdapterSignal
import zed.rainxch.core.data.scheduling.NetworkAttemptContext
import zed.rainxch.core.data.scheduling.NetworkEgress
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.data.scheduling.NetworkSource
import zed.rainxch.core.data.scheduling.NetworkTrafficClass
import zed.rainxch.core.domain.model.error.RateLimitException
import zed.rainxch.core.domain.model.reviews.ReviewError
import zed.rainxch.core.domain.model.reviews.ReviewException
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.GatewayAccessDeniedException
import zed.rainxch.core.domain.scheduling.GatewayAccessNotice
import zed.rainxch.core.domain.scheduling.GatewayFailure
import zed.rainxch.core.domain.scheduling.RequestResidency
import zed.rainxch.core.domain.scheduling.RequestResidencyElement
import zed.rainxch.core.domain.scheduling.TaskDemand
import zed.rainxch.core.domain.scheduling.UserRetry

class GatewayRefusedException(
    override val failureCode: FailureCode,
    val reason: String = failureCode.wireName,
) : Exception(reason),
    GatewayFailure

class GatewaySwitchHopException(
    override val failureCode: FailureCode,
    val retryAfterMs: Long? = null,
    val reason: String = failureCode.wireName,
) : Exception(reason),
    GatewayFailure

// Executes repository HTTP calls through NetworkGateway pools with automatic lease release on
// response completion, 6-signal classification, CancellationException rethrow, and FailFast notices.
@Suppress("TooGenericExceptionCaught", "LongParameterList", "TooManyFunctions")
class GatewayNetworkRunner(
    private val gateway: NetworkGateway? = null,
    private val tokenStore: TokenStore? = null,
) {
    // Shared signed-in check for backend -> api.github.com fallback decisions. Callers that have
    // no token store keep the previous anonymous behaviour.
    fun isGithubSignedIn(): Boolean {
        val store = tokenStore ?: return false
        return try {
            store.blockingCurrentToken()?.accessToken?.isNotBlank() == true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    fun batchConcurrencyCap(maxParallel: Int = DEFAULT_BATCH_PARALLEL): Int =
        gateway?.maxGlobalConcurrent?.coerceIn(1, maxParallel) ?: maxParallel

    fun currentMonotonicMs(): Long = gateway?.currentMonotonicMs() ?: 0L

    private suspend fun resolveAttemptContext(attempt: NetworkAttemptContext): NetworkAttemptContext {
        val ctx = currentCoroutineContext()
        val context = if (ctx[UserRetry] != null) attempt.copy(userTappedRetry = true) else attempt
        if (context.residency != RequestResidency.Unspecified) return context
        val resolved =
            ctx[RequestResidencyElement]?.residency
                ?: if (ctx.isBackgroundRequestActive()) RequestResidency.BackgroundResident else RequestResidency.Unspecified
        return if (resolved == RequestResidency.Unspecified) context else context.copy(residency = resolved)
    }

    @Suppress("ThrowsCount")
    suspend fun <T> execute(
        egress: NetworkEgress,
        context: NetworkAttemptContext,
        classifyResult: (T) -> AdapterSignal = { AdapterSignal.Ok },
        classifyError: (Throwable) -> AdapterSignal = ::classifyThrowableSignal,
        block: suspend () -> T,
    ): T {
        val activeGateway = gateway ?: return block()
        val effectiveContext = resolveAttemptContext(context)
        var granted = false
        var signal: AdapterSignal = AdapterSignal.Ok
        val outcome =
            try {
                activeGateway.withLease(
                    egress = egress,
                    context = effectiveContext,
                    onGranted = { granted = true },
                ) {
                    val value = block()
                    signal = classifyResult(value)
                    value
                }
            } catch (e: CancellationException) {
                if (granted) {
                    withContext(NonCancellable) {
                        activeGateway.reportSignal(
                            egress = egress,
                            signal = AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.CleanCancelled),
                            context = effectiveContext,
                        )
                    }
                }
                throw e
            } catch (e: Exception) {
                if (granted) {
                    val errorSignal = classifyError(e)
                    withContext(NonCancellable) {
                        activeGateway.reportSignal(egress = egress, signal = errorSignal, context = effectiveContext)
                    }
                }
                throw e
            }
        return when (outcome) {
            is NetworkGateway.LeaseOutcome.Refused -> {
                throw refusalException(outcome.admission)
            }

            is NetworkGateway.LeaseOutcome.Executed -> {
                activeGateway.reportSignal(egress = egress, signal = signal, context = effectiveContext)
                outcome.value
            }
        }
    }

    suspend fun <T> runHttpResponse(
        egress: NetworkEgress,
        context: NetworkAttemptContext,
        request: suspend () -> HttpResponse,
        decode: suspend (HttpResponse) -> T,
    ): T {
        var capturedSignal: AdapterSignal = AdapterSignal.Ok
        return execute(
            egress = egress,
            context = context,
            classifyResult = { capturedSignal },
            block = {
                val response = request()
                capturedSignal = classifyHttpResponseSignal(response)
                try {
                    decode(response)
                } finally {
                    val _ = runCatching { response.bodyAsChannel().cancel(null) }
                }
            },
        )
    }

    suspend fun <T> runBackendResult(
        owner: String,
        operationId: String,
        source: NetworkSource,
        trafficClass: NetworkTrafficClass = NetworkTrafficClass.InteractiveUi,
        demand: TaskDemand = defaultDemandFor(trafficClass),
        userInitiated: Boolean = false,
        userTappedRetry: Boolean = false,
        hasNextHop: Boolean = false,
        block: suspend () -> Result<T>,
    ): Result<T> {
        val egress =
            NetworkEgress(
                host = BACKEND_HOST,
                credentialGroup = BACKEND_GROUP,
                trafficClass = trafficClass,
                source = source,
                sourceKey = BACKEND_GROUP,
            )
        val context =
            NetworkAttemptContext(
                operationId = operationId,
                owner = owner,
                demand = demand,
                userInitiated = userInitiated,
                userTappedRetry = userTappedRetry,
                hasNextHop = hasNextHop,
            )
        val signedIn = isGithubSignedIn()
        return try {
            execute(
                egress = egress,
                context = context,
                classifyResult = { result -> classifyBackendResultSignal(result, hasNextHop, isSignedIn = signedIn) },
                classifyError = { error -> classifyBackendThrowableSignal(error, hasNextHop, isSignedIn = signedIn) },
                block = block,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: GatewayAccessDeniedException) {
            Result.failure(e)
        } catch (e: GatewaySwitchHopException) {
            Result.failure(e)
        } catch (e: GatewayRefusedException) {
            Result.failure(e)
        }
    }

    suspend fun <T> runGithub(
        owner: String,
        operationId: String,
        source: NetworkSource,
        trafficClass: NetworkTrafficClass = NetworkTrafficClass.InteractiveUi,
        demand: TaskDemand = defaultDemandFor(trafficClass),
        userInitiated: Boolean = false,
        userTappedRetry: Boolean = false,
        isSignedInOverride: Boolean? = null,
        classifyResult: (T) -> AdapterSignal = { AdapterSignal.Ok },
        block: suspend () -> T,
    ): T =
        execute(
            egress = githubEgress(source, trafficClass, isSignedInOverride),
            context =
                NetworkAttemptContext(
                    operationId = operationId,
                    owner = owner,
                    demand = demand,
                    userInitiated = userInitiated,
                    userTappedRetry = userTappedRetry,
                ),
            classifyResult = classifyResult,
            block = block,
        )

    suspend fun <T> runGithubResult(
        owner: String,
        operationId: String,
        source: NetworkSource,
        trafficClass: NetworkTrafficClass = NetworkTrafficClass.InteractiveUi,
        demand: TaskDemand = defaultDemandFor(trafficClass),
        userInitiated: Boolean = false,
        userTappedRetry: Boolean = false,
        isSignedInOverride: Boolean? = null,
        block: suspend () -> Result<T>,
    ): Result<T> =
        execute(
            egress = githubEgress(source, trafficClass, isSignedInOverride),
            context =
                NetworkAttemptContext(
                    operationId = operationId,
                    owner = owner,
                    demand = demand,
                    userInitiated = userInitiated,
                    userTappedRetry = userTappedRetry,
                ),
            classifyResult = ::classifyResultSignal,
            block = block,
        )

    suspend fun <T> runGithubHttp(
        owner: String,
        operationId: String,
        source: NetworkSource,
        trafficClass: NetworkTrafficClass = NetworkTrafficClass.InteractiveUi,
        demand: TaskDemand = defaultDemandFor(trafficClass),
        userInitiated: Boolean = false,
        userTappedRetry: Boolean = false,
        isSignedInOverride: Boolean? = null,
        request: suspend () -> HttpResponse,
        decode: suspend (HttpResponse) -> T,
    ): T =
        runHttpResponse(
            egress = githubEgress(source, trafficClass, isSignedInOverride),
            context =
                NetworkAttemptContext(
                    operationId = operationId,
                    owner = owner,
                    demand = demand,
                    userInitiated = userInitiated,
                    userTappedRetry = userTappedRetry,
                ),
            request = request,
            decode = decode,
        )

    suspend fun <T> runForgejoResult(
        host: String,
        owner: String,
        operationId: String,
        source: NetworkSource,
        trafficClass: NetworkTrafficClass = NetworkTrafficClass.InteractiveUi,
        demand: TaskDemand = defaultDemandFor(trafficClass),
        userInitiated: Boolean = false,
        userTappedRetry: Boolean = false,
        block: suspend () -> Result<T>,
    ): Result<T> {
        val normalized = host.trim().lowercase()
        val credentialGroup = gateway?.forgejoCredentialGroup(normalized) ?: "forgejo:$normalized:anon"
        val egress =
            NetworkEgress(
                host = normalized,
                credentialGroup = credentialGroup,
                trafficClass = trafficClass,
                source = source,
                sourceKey = "forgejo:$normalized",
            )
        val context =
            NetworkAttemptContext(
                operationId = operationId,
                owner = owner,
                demand = demand,
                userInitiated = userInitiated,
                userTappedRetry = userTappedRetry,
            )
        return try {
            execute(
                egress = egress,
                context = context,
                classifyResult = ::classifyResultSignal,
                block = block,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: GatewayAccessDeniedException) {
            Result.failure(e)
        } catch (e: GatewaySwitchHopException) {
            Result.failure(e)
        } catch (e: GatewayRefusedException) {
            Result.failure(e)
        }
    }

    suspend fun <T> runHostHttp(
        host: String,
        credentialGroup: String,
        sourceKey: String,
        owner: String,
        operationId: String,
        source: NetworkSource,
        trafficClass: NetworkTrafficClass = NetworkTrafficClass.InteractiveUi,
        demand: TaskDemand = defaultDemandFor(trafficClass),
        userInitiated: Boolean = false,
        userTappedRetry: Boolean = false,
        request: suspend () -> HttpResponse,
        decode: suspend (HttpResponse) -> T,
    ): T =
        runHttpResponse(
            egress =
                NetworkEgress(
                    host = host,
                    credentialGroup = credentialGroup,
                    trafficClass = trafficClass,
                    source = source,
                    sourceKey = sourceKey,
                ),
            context =
                NetworkAttemptContext(
                    operationId = operationId,
                    owner = owner,
                    demand = demand,
                    userInitiated = userInitiated,
                    userTappedRetry = userTappedRetry,
                ),
            request = request,
            decode = decode,
        )

    @Suppress("LongParameterList")
    suspend fun <T> runRawGithubHttp(
        rawUrl: String,
        sourcePrefix: String,
        owner: String,
        operationId: String,
        source: NetworkSource,
        trafficClass: NetworkTrafficClass = NetworkTrafficClass.InteractiveUi,
        demand: TaskDemand = defaultDemandFor(trafficClass),
        userInitiated: Boolean = false,
        finalHopTimeoutMs: Long = RouteSelector.FINAL_README_HOP_TTFB_MS,
        requestWithTimeout: (suspend (String, Long) -> HttpResponse)? = null,
        request: suspend (String) -> HttpResponse = { url ->
            requireNotNull(requestWithTimeout)(url, finalHopTimeoutMs)
        },
        decode: suspend (HttpResponse) -> T,
    ): T =
        RouteSelector.executeRawGithubHttp(
            runner = this,
            gateway = gateway,
            rawUrl = rawUrl,
            sourcePrefix = sourcePrefix,
            owner = owner,
            operationId = operationId,
            source = source,
            trafficClass = trafficClass,
            demand = demand,
            userInitiated = userInitiated,
            request = request,
            decode = decode,
            finalHopTimeoutMs = finalHopTimeoutMs,
            requestWithTimeout = requestWithTimeout,
        )

    private fun githubEgress(
        source: NetworkSource,
        trafficClass: NetworkTrafficClass,
        isSignedInOverride: Boolean?,
    ): NetworkEgress {
        val baseGroup = gateway?.githubCredentialGroup() ?: GITHUB_ANON_GROUP
        val group =
            when (isSignedInOverride) {
                true -> if (baseGroup.endsWith(ANON_SUFFIX)) GITHUB_AUTH_FALLBACK_GROUP else baseGroup
                false -> GITHUB_ANON_GROUP
                null -> baseGroup
            }
        return NetworkEgress(
            host = GITHUB_HOST,
            credentialGroup = group,
            trafficClass = trafficClass,
            source = source,
            sourceKey = GITHUB_HOST,
        )
    }

    private fun refusalException(admission: NetworkGateway.Admission): Exception =
        when (admission) {
            is NetworkGateway.Admission.FailFast -> {
                mapFailFast(admission)
            }

            is NetworkGateway.Admission.SwitchHop -> {
                GatewaySwitchHopException(
                    failureCode = admission.code,
                    retryAfterMs = admission.retryAfterMs,
                    reason = admission.reason,
                )
            }

            else -> {
                GatewayRefusedException(FailureCode.ResourceStuck, "unexpectedRefusal")
            }
        }

    private fun mapFailFast(admission: NetworkGateway.Admission.FailFast): Exception =
        when (admission.code) {
            FailureCode.AuthRequired -> {
                GatewayAccessDeniedException(
                    notice = GatewayAccessNotice.AuthRequired,
                    failureCode = admission.code,
                    reason = admission.reason,
                )
            }

            FailureCode.CooldownActive -> {
                GatewayAccessDeniedException(
                    notice = GatewayAccessNotice.CooldownActive(admission.retryAfterMs ?: 0L),
                    failureCode = admission.code,
                    reason = admission.reason,
                )
            }

            else -> {
                GatewayRefusedException(
                    failureCode = admission.code,
                    reason = admission.reason,
                )
            }
        }

    companion object {
        const val GITHUB_HOST = "api.github.com"
        const val RAW_GITHUB_HOST = "raw.githubusercontent.com"
        const val BACKEND_GROUP = "backend"
        val BACKEND_HOST: String =
            BACKEND_ORIGIN
                .removePrefix("https://")
                .removePrefix("http://")
                .substringBefore('/')

        private const val GITHUB_ANON_GROUP = "github-core:anon"
        private const val GITHUB_AUTH_FALLBACK_GROUP = "github-core:auth#live"
        private const val ANON_SUFFIX = ":anon"
        private const val DEFAULT_BATCH_PARALLEL = 6
        private const val HTTP_UNAUTHORIZED = 401
        private const val HTTP_FORBIDDEN = 403
        private const val HTTP_NOT_FOUND = 404
        private const val HTTP_GONE = 410
        private const val HTTP_TOO_MANY_REQUESTS = 429
        private const val HTTP_SERVER_MIN = 500
        private const val HTTP_SERVER_MAX = 599

        fun defaultDemandFor(trafficClass: NetworkTrafficClass): TaskDemand =
            when (trafficClass) {
                NetworkTrafficClass.InteractiveUi,
                NetworkTrafficClass.AuthControl,
                -> TaskDemand.ForegroundNeeded

                NetworkTrafficClass.BatchScan -> TaskDemand.SpareCapacityOnly

                NetworkTrafficClass.MediaProbe,
                NetworkTrafficClass.Metadata,
                NetworkTrafficClass.BulkTransfer,
                -> TaskDemand.NormalProgress
            }

        fun extractHost(
            url: String,
            fallback: String,
        ): String {
            if (!url.contains("://")) return fallback
            val authority =
                url
                    .substringAfter("://")
                    .substringBefore('?')
                    .substringBefore('#')
                    .substringBefore('/')
                    .substringAfterLast('@')
            return authorityHost(authority, fallback)
        }

        // Diagnostic host fields may come either from a URL or from a bare source key
        // ("github", "js:dynamic", host:port). Keep those identifiers usable while stripping
        // URL credentials, query/fragment/path data and numeric ports.
        fun sanitizeDiagnosticHost(raw: String): String {
            val trimmed = raw.trim()
            val authority =
                trimmed
                    .substringBefore('?')
                    .substringBefore('#')
                    .substringBefore('/')
                    .substringAfterLast('@')
            return when {
                trimmed.isEmpty() -> ""
                trimmed.contains("://") -> extractHost(trimmed, fallback = "")
                authority.startsWith("js:") -> authority.lowercase().ifBlank { "" }
                else -> authorityHost(authority, fallback = "")
            }
        }

        private fun authorityHost(
            authority: String,
            fallback: String,
        ): String {
            val colon = authority.lastIndexOf(':')
            val port = if (colon > 0) authority.substring(colon + 1) else ""
            val host =
                if (port.isNotEmpty() && port.all { it.isDigit() }) {
                    authority.substring(0, colon)
                } else {
                    authority
                }
            return host.lowercase().ifBlank { fallback }
        }

        fun classifyResultSignal(result: Result<*>): AdapterSignal =
            if (result.isSuccess) {
                AdapterSignal.Ok
            } else {
                classifyThrowableSignal(result.exceptionOrNull() ?: IllegalStateException("unknown"))
            }

        fun classifyBackendResultSignal(
            result: Result<*>,
            hasNextHop: Boolean,
            isSignedIn: Boolean = true,
        ): AdapterSignal =
            if (result.isSuccess) {
                AdapterSignal.Ok
            } else {
                classifyBackendThrowableSignal(
                    error = result.exceptionOrNull() ?: IllegalStateException("unknown"),
                    hasNextHop = hasNextHop,
                    isSignedIn = isSignedIn,
                )
            }

        fun classifyBackendThrowableSignal(
            error: Throwable,
            hasNextHop: Boolean,
            isSignedIn: Boolean = true,
        ): AdapterSignal =
            if (isSignedIn && hasNextHop && httpStatusCodeOf(error) == HTTP_NOT_FOUND) {
                AdapterSignal.SoftGlitch("hopMissFallbackable")
            } else {
                classifyThrowableSignal(error)
            }

        @Suppress("ReturnCount")
        fun classifyHttpResponseSignal(response: HttpResponse): AdapterSignal {
            val code = response.status.value
            if (response.status.isSuccess()) return AdapterSignal.Ok
            val retryAfter = response.headers["Retry-After"]
            val resetEpoch = response.headers["X-RateLimit-Reset"]?.toLongOrNull()
            val remaining = response.headers["X-RateLimit-Remaining"]?.toIntOrNull()
            val httpDate = response.headers["Date"]
            if (isRateLimitResponse(code, remaining, retryAfter)) {
                return AdapterSignal.RateLimited(
                    retryAfterHeader = retryAfter,
                    resetEpochSeconds = resetEpoch,
                    httpDateHeader = httpDate,
                    remaining = remaining,
                )
            }
            return classifyHttpStatusCode(code)
        }

        private fun isRateLimitResponse(
            code: Int,
            remaining: Int?,
            retryAfter: String?,
        ): Boolean = code == HTTP_TOO_MANY_REQUESTS || (code == HTTP_FORBIDDEN && (remaining == 0 || retryAfter != null))

        fun classifyThrowableSignal(error: Throwable): AdapterSignal =
            classifyRateLimitThrowable(error)
                ?: when (error) {
                    is BackendException -> {
                        classifyHttpStatusCode(error.statusCode)
                    }

                    is HttpStatusException -> {
                        classifyHttpStatusException(error)
                    }

                    is RefreshCooldownException -> {
                        // Per-repo refresh cooldown must never put the shared backend host into global cooldown.
                        AdapterSignal.SoftGlitch("repoRefreshCooldown")
                    }

                    is RepoNotFoundException, is RepoArchivedException -> {
                        AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.TargetNotFound)
                    }

                    is ReviewException -> {
                        classifyReviewException(error)
                    }

                    else -> {
                        classifyGenericThrowable(error)
                    }
                }

        private fun classifyRateLimitThrowable(error: Throwable): AdapterSignal.RateLimited? =
            when (error) {
                is RateLimitedException -> {
                    AdapterSignal.RateLimited(
                        retryAfterHeader = error.retryAfterHeader,
                        retryAfterSeconds = error.retryAfterSeconds,
                        resetEpochSeconds = error.resetEpochSeconds,
                        httpDateHeader = error.httpDateHeader,
                    )
                }

                is RefreshBudgetExhaustedException -> {
                    AdapterSignal.RateLimited(retryAfterSeconds = error.retryAfterSeconds)
                }

                is RateLimitException -> {
                    val info = error.rateLimitInfo
                    AdapterSignal.RateLimited(
                        retryAfterHeader = info.retryAfterHeader,
                        retryAfterSeconds = info.retryAfterSeconds,
                        resetEpochSeconds = info.resetTimestamp.takeIf { it > 0L },
                        httpDateHeader = info.serverDateHeader,
                        remaining = info.remaining,
                    )
                }

                else -> {
                    null
                }
            }

        private fun classifyGenericThrowable(error: Throwable): AdapterSignal {
            val parsedStatus = parseHttpStatusFromMessage(error.message)
            return when {
                error is SerializationException -> {
                    AdapterSignal.HardFail(
                        reason = "invalidPayload",
                        isConnectivityError = false,
                    )
                }

                parsedStatus != null -> {
                    classifyHttpStatusCode(parsedStatus)
                }

                else -> {
                    val name = error::class.simpleName.orEmpty()
                    AdapterSignal.HardFail(
                        reason = name.ifEmpty { "httpError" },
                        isConnectivityError = isConnectivityThrowable(error, name),
                    )
                }
            }
        }

        private fun isConnectivityThrowable(
            error: Throwable,
            simpleName: String,
        ): Boolean =
            error is HttpRequestTimeoutException ||
                error is UnresolvedAddressException ||
                listOf("IOException", "Socket", "Timeout", "Connect").any { keyword -> simpleName.contains(keyword) }

        private fun classifyReviewException(error: ReviewException): AdapterSignal =
            when (error.kind) {
                ReviewError.RATE_LIMITED -> {
                    AdapterSignal.RateLimited(retryAfterSeconds = error.retryAfterSeconds)
                }

                ReviewError.AUTH_REQUIRED, ReviewError.AUTH_INVALID -> {
                    AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.Unauthorized)
                }

                ReviewError.REPO_NOT_FOUND, ReviewError.REVIEW_NOT_FOUND -> {
                    AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.TargetNotFound)
                }

                ReviewError.NETWORK -> {
                    AdapterSignal.HardFail("reviewNetwork", isConnectivityError = true)
                }

                ReviewError.UNAVAILABLE -> {
                    AdapterSignal.HardFail("reviewUnavailable", isConnectivityError = false)
                }

                else -> {
                    AdapterSignal.Ok
                }
            }

        fun classifyHttpStatusCode(code: Int): AdapterSignal =
            when (code) {
                HTTP_UNAUTHORIZED -> AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.Unauthorized)
                HTTP_FORBIDDEN -> AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.Forbidden)
                HTTP_NOT_FOUND, HTTP_GONE -> AdapterSignal.TargetTerminal(AdapterSignal.TerminalKind.TargetNotFound)
                HTTP_TOO_MANY_REQUESTS -> AdapterSignal.RateLimited()
                in HTTP_SERVER_MIN..HTTP_SERVER_MAX -> AdapterSignal.HardFail("http$code", isConnectivityError = false)
                else -> AdapterSignal.SoftGlitch("http$code")
            }

        private fun classifyHttpStatusException(error: HttpStatusException): AdapterSignal =
            if (error.isRateLimitedResponse) {
                AdapterSignal.RateLimited(
                    retryAfterHeader = error.retryAfterHeader,
                    retryAfterSeconds = error.retryAfterSeconds,
                    resetEpochSeconds = error.resetEpochSeconds,
                    httpDateHeader = error.httpDateHeader,
                    remaining = error.remaining,
                )
            } else {
                classifyHttpStatusCode(error.statusCode)
            }

        private fun parseHttpStatusFromMessage(message: String?): Int? {
            if (message == null || !message.startsWith("HTTP ")) return null
            return message
                .removePrefix("HTTP ")
                .substringBefore(':')
                .trim()
                .toIntOrNull()
        }

        private fun httpStatusCodeOf(error: Throwable): Int? =
            when (error) {
                is BackendException -> error.statusCode
                is HttpStatusException -> error.statusCode
                else -> null
            }
    }
}

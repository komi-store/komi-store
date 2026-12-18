package zed.rainxch.auth.data.network

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.timeout
import io.ktor.client.request.accept
import io.ktor.client.request.forms.FormDataContent
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import zed.rainxch.auth.domain.repository.RejectedKind
import zed.rainxch.core.data.dto.GithubDeviceStartDto
import zed.rainxch.core.data.dto.GithubDeviceTokenErrorDto
import zed.rainxch.core.data.dto.GithubDeviceTokenSuccessDto
import zed.rainxch.core.data.network.createPlatformHttpClient
import zed.rainxch.core.data.scheduling.AdapterSignal
import zed.rainxch.core.data.scheduling.GatewayHttpExecutor
import zed.rainxch.core.data.scheduling.NetworkAttemptContext
import zed.rainxch.core.data.scheduling.NetworkEgress
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.data.scheduling.NetworkSource
import zed.rainxch.core.data.scheduling.NetworkTrafficClass
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.scheduling.RequestResidency
import zed.rainxch.core.domain.scheduling.TaskDemand

private const val HEADER_REQUEST_ID = "X-Request-ID"
private const val REQUEST_TIMEOUT_MS = 60_000L

class GitHubAuthApi(
    proxyConfigFlow: StateFlow<ProxyConfig>,
    appScope: CoroutineScope,
    private val gateway: NetworkGateway? = null,
) {
    private val json =
        Json {
            ignoreUnknownKeys = true
            isLenient = true
        }

    private val rebuildMutex = Mutex()
    private val gatewayExecutor: GatewayHttpExecutor? = gateway?.let { GatewayHttpExecutor(it) }

    @Volatile
    private var currentHttp: HttpClient = buildHttp(proxyConfigFlow.value)

    @Volatile
    private var currentValidationHttp: HttpClient = buildValidationHttp(proxyConfigFlow.value)

    init {
        proxyConfigFlow
            .drop(1)
            .distinctUntilChanged()
            .onEach { config ->
                rebuildMutex.withLock {
                    val previousHttp = currentHttp
                    val previousValidationHttp = currentValidationHttp
                    currentHttp = buildHttp(config)
                    currentValidationHttp = buildValidationHttp(config)
                    previousHttp.close()
                    previousValidationHttp.close()
                }
            }.launchIn(appScope)
    }

    val http: HttpClient get() = currentHttp

    private val validationHttp: HttpClient get() = currentValidationHttp

    private fun buildHttp(proxyConfig: ProxyConfig): HttpClient =
        createPlatformHttpClient(proxyConfig).config {
            install(ContentNegotiation) { json(json) }

            install(HttpTimeout) {
                requestTimeoutMillis = REQUEST_TIMEOUT_MS
                connectTimeoutMillis = 30_000
                socketTimeoutMillis = 30_000
            }
        }

    private fun buildValidationHttp(proxyConfig: ProxyConfig): HttpClient =
        createPlatformHttpClient(proxyConfig).config {
            install(ContentNegotiation) { json(json) }
            install(HttpTimeout) {
                requestTimeoutMillis = 10_000
                connectTimeoutMillis = 10_000
                socketTimeoutMillis = 10_000
            }
        }

    suspend fun startDeviceFlowDirect(clientId: String): GithubDeviceStartDto =
        executeAuthCall(host = "github.com", operationId = "auth-device-start-direct") {
            val res =
                http.post("https://github.com/login/device/code") {
                    accept(ContentType.Application.Json)
                    headers.append(HttpHeaders.UserAgent, "GithubStore/1.0 (DeviceFlow)")
                    contentType(ContentType.Application.FormUrlEncoded)
                    setBody(
                        FormDataContent(
                            Parameters.build {
                                append("client_id", clientId)
                                append("scope", "repo")
                            },
                        ),
                    )
                }
            val status = res.status
            val text = res.bodyAsText()

            if (status !in HttpStatusCode.OK..HttpStatusCode.MultipleChoices) {
                throw BackendHttpException(
                    statusCode = status.value,
                    message =
                        buildString {
                            append("GitHub device/code HTTP ")
                            append(status.value)
                            append(" ")
                            append(status.description)
                            append(". Body: ")
                            append(text.take(300))
                        },
                    signal = classifyAuthHttpResponse(status.value, res.headers),
                )
            }

            val startDto =
                try {
                    json.decodeFromString(GithubDeviceStartDto.serializer(), text)
                } catch (_: Throwable) {
                    null
                }
            if (startDto != null) {
                return@executeAuthCall startDto
            }
            val protocolError =
                try {
                    json.decodeFromString(GithubDeviceTokenErrorDto.serializer(), text)
                } catch (_: Throwable) {
                    null
                }
            if (protocolError != null) {
                throw OAuthProtocolException(protocolError.error, protocolError.errorDescription)
            }
            throw BackendHttpException(
                statusCode = status.value,
                message = "Unexpected response from GitHub: $text",
                signal = AdapterSignal.SoftGlitch("unexpectedResponse"),
            )
        }

    suspend fun pollDeviceTokenDirect(
        clientId: String,
        deviceCode: String,
    ): Result<GithubDeviceTokenSuccessDto> =
        try {
            executeAuthCall(
                host = "github.com",
                operationId = "auth-device-poll-direct",
                classifyResult = { result -> authResultSignal(result) },
            ) {
                val res =
                    http.post("https://github.com/login/oauth/access_token") {
                        accept(ContentType.Application.Json)
                        headers.append(HttpHeaders.UserAgent, "GithubStore/1.0 (DeviceFlow)")
                        contentType(ContentType.Application.FormUrlEncoded)

                        timeout {
                            socketTimeoutMillis = 30_000
                        }

                        setBody(
                            FormDataContent(
                                Parameters.build {
                                    append("client_id", clientId)
                                    append("device_code", deviceCode)
                                    append("grant_type", "urn:ietf:params:oauth:grant-type:device_code")
                                },
                            ),
                        )
                    }
                val status = res.status
                val text = res.bodyAsText()

                if (status !in HttpStatusCode.OK..HttpStatusCode.MultipleChoices) {
                    Result.failure(
                        BackendHttpException(
                            statusCode = status.value,
                            message = "GitHub access_token HTTP ${status.value} ${status.description}",
                            signal = classifyAuthHttpResponse(status.value, res.headers),
                        ),
                    )
                } else {
                    try {
                        val ok = json.decodeFromString(GithubDeviceTokenSuccessDto.serializer(), text)
                        Result.success(ok)
                    } catch (_: Throwable) {
                        val err = json.decodeFromString(GithubDeviceTokenErrorDto.serializer(), text)
                        Result.failure(OAuthProtocolException(err.error, err.errorDescription))
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }

    suspend fun startDeviceFlowViaBackend(backendOrigin: String): GithubDeviceStartDto =
        executeAuthCall(host = extractHost(backendOrigin), operationId = "auth-device-start-backend") {
            val res =
                http.post("$backendOrigin/v1/auth/device/start") {
                    accept(ContentType.Application.Json)
                    headers.append(HttpHeaders.UserAgent, "GithubStore/1.0 (DeviceFlow)")
                    timeout {
                        requestTimeoutMillis = 10_000
                        socketTimeoutMillis = 10_000
                    }
                }
            val status = res.status
            val requestId = res.headers[HEADER_REQUEST_ID]
            val text = res.bodyAsText()
            if (!status.isSuccessLike()) {
                throw BackendHttpException(
                    statusCode = status.value,
                    message =
                        "Backend device/start HTTP ${status.value} " +
                            "${requestId.asRequestIdTag()}. Body: ${text.take(300)}",
                    signal = classifyAuthHttpResponse(status.value, res.headers),
                )
            }
            val startDto =
                try {
                    json.decodeFromString(GithubDeviceStartDto.serializer(), text)
                } catch (_: Throwable) {
                    null
                }
            if (startDto != null) {
                return@executeAuthCall startDto
            }
            val protocolError =
                try {
                    json.decodeFromString(GithubDeviceTokenErrorDto.serializer(), text)
                } catch (_: Throwable) {
                    null
                }
            if (protocolError != null) {
                throw OAuthProtocolException(
                    errorCode = protocolError.error,
                    errorDescription =
                        listOfNotNull(protocolError.errorDescription, requestId.asRequestIdTag())
                            .joinToString(" "),
                )
            }
            throw BackendHttpException(
                statusCode = status.value,
                message =
                    "Unexpected response from backend device/start " +
                        "${requestId.asRequestIdTag()}: ${text.take(300)}",
                signal = AdapterSignal.SoftGlitch("unexpectedResponse"),
            )
        }

    suspend fun pollDeviceTokenViaBackend(
        backendOrigin: String,
        deviceCode: String,
    ): Result<GithubDeviceTokenSuccessDto> =
        try {
            executeAuthCall(
                host = extractHost(backendOrigin),
                operationId = "auth-device-poll-backend",
                classifyResult = { result -> authResultSignal(result) },
            ) {
                val res =
                    http.post("$backendOrigin/v1/auth/device/poll") {
                        accept(ContentType.Application.Json)
                        headers.append(HttpHeaders.UserAgent, "GithubStore/1.0 (DeviceFlow)")
                        contentType(ContentType.Application.FormUrlEncoded)
                        timeout {
                            socketTimeoutMillis = 30_000
                        }
                        setBody(
                            FormDataContent(
                                Parameters.build {
                                    append("device_code", deviceCode)
                                },
                            ),
                        )
                    }
                val status = res.status
                val requestId = res.headers[HEADER_REQUEST_ID]
                val text = res.bodyAsText()

                if (!status.isSuccessLike()) {
                    Result.failure(
                        BackendHttpException(
                            statusCode = status.value,
                            message =
                                "Backend device/poll HTTP ${status.value} " +
                                    "${status.description} ${requestId.asRequestIdTag()}",
                            signal = classifyAuthHttpResponse(status.value, res.headers),
                        ),
                    )
                } else {
                    try {
                        Result.success(json.decodeFromString(GithubDeviceTokenSuccessDto.serializer(), text))
                    } catch (_: Throwable) {
                        val err = json.decodeFromString(GithubDeviceTokenErrorDto.serializer(), text)
                        Result.failure(
                            OAuthProtocolException(
                                errorCode = err.error,
                                errorDescription =
                                    listOfNotNull(err.errorDescription, requestId.asRequestIdTag())
                                        .joinToString(" "),
                            ),
                        )
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }

    suspend fun validatePersonalAccessToken(token: String): PatValidation =
        try {
            executeAuthCall(
                host = "api.github.com",
                operationId = "auth-pat-validate",
                classifyResult = { validation ->
                    when (validation) {
                        PatValidation.Valid -> AdapterSignal.Ok
                        is PatValidation.Rejected -> validation.signal
                        is PatValidation.Unreachable -> validation.signal
                    }
                },
            ) {
                val res =
                    validationHttp.get("https://api.github.com/user") {
                        accept(ContentType.Application.Json)
                        header(HttpHeaders.Authorization, "Bearer $token")
                        header(HttpHeaders.UserAgent, "GithubStore/1.0 (PAT-validate)")
                    }
                val status = res.status
                val signal = classifyAuthHttpResponse(status.value, res.headers)
                when {
                    status.isSuccessLike() -> {
                        PatValidation.Valid
                    }

                    status == HttpStatusCode.Unauthorized -> {
                        PatValidation.Rejected(RejectedKind.BadCredentials, signal)
                    }

                    status == HttpStatusCode.Forbidden -> {
                        PatValidation.Rejected(RejectedKind.InsufficientScope, signal)
                    }

                    signal is AdapterSignal.TargetTerminal -> {
                        PatValidation.Rejected(RejectedKind.Other(status.value), signal)
                    }

                    else -> {
                        PatValidation.Unreachable("HTTP ${status.value}", signal)
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            PatValidation.Unreachable(
                reason = e.message ?: "network error",
                signal = authSignalForThrowable(e),
            )
        }

    private suspend fun <T> executeAuthCall(
        host: String,
        operationId: String,
        classifyResult: (T) -> AdapterSignal = { AdapterSignal.Ok },
        block: suspend () -> T,
    ): T {
        val executor = gatewayExecutor ?: return block()
        val egress =
            NetworkEgress(
                host = host,
                credentialGroup = "auth:$host",
                trafficClass = NetworkTrafficClass.AuthControl,
                source = NetworkSource.Auth,
                sourceKey = host,
            )
        val context =
            NetworkAttemptContext(
                operationId = operationId,
                owner = "GitHubAuthApi",
                demand = TaskDemand.ForegroundNeeded,
                userInitiated = true,
                residency = RequestResidency.BackgroundResident,
            )
        return when (
            val exec =
                executor.execute(
                    egress = egress,
                    context = context,
                    classifyResult = classifyResult,
                    classifyError = ::classifyAuthError,
                ) { block() }
        ) {
            is GatewayHttpExecutor.Execution.Completed -> {
                exec.value
            }

            is GatewayHttpExecutor.Execution.Failed -> {
                throw exec.error
            }

            is GatewayHttpExecutor.Execution.Refused -> {
                error("Auth request refused: ${exec.admission}")
            }
        }
    }

    private fun HttpStatusCode.isSuccessLike(): Boolean = this in HttpStatusCode.OK..HttpStatusCode.MultipleChoices

    private fun String?.asRequestIdTag(): String = if (this.isNullOrBlank()) "(X-Request-ID=<none>)" else "(X-Request-ID=$this)"
}

private fun extractHost(origin: String): String =
    origin
        .substringAfter("://", origin)
        .substringBefore('/')
        .substringBefore(':')
        .lowercase()
        .ifBlank { "backend" }

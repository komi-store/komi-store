package zed.rainxch.core.data.repository

import eu.anifantakis.lib.ksafe.KSafe
import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.accept
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess
import io.ktor.util.network.UnresolvedAddressException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import zed.rainxch.core.data.scheduling.AuthControlSignalClassifier
import zed.rainxch.core.data.scheduling.GatewayHttpExecutor
import zed.rainxch.core.data.scheduling.NetworkAttemptContext
import zed.rainxch.core.data.scheduling.NetworkEgress
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.data.scheduling.NetworkSource
import zed.rainxch.core.data.scheduling.NetworkTrafficClass
import zed.rainxch.core.domain.model.account.HostNames
import zed.rainxch.core.domain.model.account.HostToken
import zed.rainxch.core.domain.model.account.TokenValidation
import zed.rainxch.core.domain.model.error.TokenValidationException
import zed.rainxch.core.domain.repository.HostTokenRepository
import zed.rainxch.core.domain.scheduling.RequestResidency
import zed.rainxch.core.domain.scheduling.RequestResidencyElement
import zed.rainxch.core.domain.scheduling.TaskDemand
import java.io.IOException
import kotlin.concurrent.Volatile
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock

class HostTokenRepositoryImpl(
    private val ksafe: KSafe,
    private val httpClientProvider: () -> HttpClient,
    gateway: NetworkGateway? = null,
    private val gatewayProvider: () -> NetworkGateway? = { gateway },
) : HostTokenRepository {
    constructor(
        ksafe: KSafe,
        httpClient: HttpClient,
        gateway: NetworkGateway? = null,
    ) : this(
        ksafe = ksafe,
        httpClientProvider = { httpClient },
        gateway = gateway,
    )

    private val initScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val rmwLock = Mutex()
    private val validationLock = Mutex()
    private val inFlightValidations = mutableMapOf<String, MutableSet<Job>>()
    private val deleteGenerations = mutableMapOf<String, Long>()
    private val cache = MutableStateFlow<List<HostToken>>(emptyList())
    private val loadOnce = Mutex()
    private val gatewayExecutor: GatewayHttpExecutor? by lazy {
        gatewayProvider()?.let { GatewayHttpExecutor(it) }
    }

    @Volatile
    private var loaded = false

    private val json = Json { ignoreUnknownKeys = true }

    init {
        initScope.launch {
            try {
                ensureLoaded()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Best-effort preload; observeAll/get will retry on demand.
            }
        }
    }

    override fun observeAll(): Flow<List<HostToken>> = cache.asStateFlow().onStart { ensureLoaded() }

    override suspend fun get(host: String): HostToken? {
        ensureLoaded()
        val key = HostNames.normalize(host)
        return cache.value.firstOrNull { it.host == key }
    }

    override suspend fun set(
        host: String,
        token: String,
        displayName: String?,
    ) {
        val key = HostNames.normalize(host)
        if (key.isBlank() || token.isBlank()) return
        rmwLock.withLock {
            ensureLoadedLocked()
            val now = Clock.System.now().toEpochMilliseconds()
            val updated =
                HostToken(
                    host = key,
                    token = token,
                    displayName = displayName?.trim()?.takeIf { it.isNotEmpty() },
                    createdAtEpochMillis = now,
                )
            val next = cache.value.filterNot { it.host == key } + updated
            persistOrThrow(next)
        }
    }

    override suspend fun delete(host: String) {
        val key = HostNames.normalize(host)
        cancelInFlightValidations(key)
        rmwLock.withLock {
            ensureLoadedLocked()
            val before = cache.value
            val after = before.filterNot { it.host == key }
            if (after.size == before.size) return@withLock
            persistOrThrow(after)
        }
    }

    override suspend fun validate(
        host: String,
        token: String,
    ): Result<TokenValidation> {
        val key = HostNames.normalize(host)
        if (key.isBlank()) return Result.failure(IllegalArgumentException("blank host"))
        return coroutineScope {
            val validationTask =
                async(start = CoroutineStart.LAZY) {
                    executeValidation(key, token)
                }
            val registeredGen =
                validationLock.withLock {
                    inFlightValidations.getOrPut(key) { mutableSetOf() }.add(validationTask)
                    deleteGenerations[key] ?: 0L
                }
            validationTask.start()
            try {
                val result = validationTask.await()
                val currentGen = validationLock.withLock { deleteGenerations[key] ?: 0L }
                if (currentGen != registeredGen) {
                    throw CancellationException("Host token deleted during validation")
                }
                result
            } finally {
                withContext(NonCancellable) {
                    validationLock.withLock {
                        inFlightValidations[key]?.let { jobs ->
                            jobs.remove(validationTask)
                            if (jobs.isEmpty()) inFlightValidations.remove(key)
                        }
                    }
                }
            }
        }
    }

    private suspend fun cancelInFlightValidations(key: String) {
        val jobs =
            validationLock.withLock {
                deleteGenerations[key] = (deleteGenerations[key] ?: 0L) + 1L
                inFlightValidations.remove(key)?.toList().orEmpty()
            }
        for (job in jobs) {
            job.cancel()
        }
    }

    private suspend fun executeValidation(
        key: String,
        token: String,
    ): Result<TokenValidation> =
        try {
            val validation =
                runValidationRequest(
                    executor = gatewayExecutor,
                    httpClientProvider = httpClientProvider,
                    key = key,
                    token = token,
                )
            Result.success(validation)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: IOException) {
            Result.failure(TokenValidationException.Unreachable(e))
        } catch (e: UnresolvedAddressException) {
            Result.failure(TokenValidationException.Unreachable(e))
        } catch (t: Throwable) {
            Result.failure(t)
        }

    private suspend fun ensureLoaded() {
        if (loaded) return
        loadOnce.withLock {
            if (loaded) return
            ensureLoadedLocked()
        }
    }

    private suspend fun ensureLoadedLocked() {
        if (loaded) return
        val raw =
            try {
                ksafe.get(KEY_TOKENS_JSON, "")
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                ""
            }
        val list =
            if (raw.isBlank()) {
                emptyList()
            } else {
                try {
                    json.decodeFromString(ListSerializer(HostToken.serializer()), raw)
                } catch (_: Exception) {
                    emptyList()
                }
            }
        cache.value = list
        loaded = true
    }

    private suspend fun persistOrThrow(list: List<HostToken>) {
        val previous = cache.value
        val encoded = json.encodeToString(ListSerializer(HostToken.serializer()), list)
        try {
            ksafe.put(KEY_TOKENS_JSON, encoded)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            cache.value = previous
            throw t
        }
        cache.value = list
    }

    private companion object {
        const val KEY_TOKENS_JSON = "host_tokens_v1"
    }
}

private const val VALIDATE_TIMEOUT_MS = 5_000L
private const val GITHUB_API_HOST = "api.github.com"

@Serializable
private data class ForgeUserDto(
    val login: String? = null,
)

private val FORGE_USER_JSON = Json { ignoreUnknownKeys = true }

private suspend fun runValidationRequest(
    executor: GatewayHttpExecutor?,
    httpClientProvider: () -> HttpClient,
    key: String,
    token: String,
): TokenValidation {
    if (executor == null) {
        return fetchAndMapValidation(httpClientProvider, key, token)
    }
    val targetHost = if (key == HostNames.GITHUB) GITHUB_API_HOST else key
    val egress =
        NetworkEgress(
            host = targetHost,
            credentialGroup = "auth:$targetHost",
            trafficClass = NetworkTrafficClass.AuthControl,
            source = NetworkSource.Auth,
            sourceKey = targetHost,
        )
    val residency = currentCoroutineContext()[RequestResidencyElement]?.residency ?: RequestResidency.BackgroundResident
    val context =
        NetworkAttemptContext(
            operationId = "host-token-validate:$key",
            owner = "HostTokenRepository",
            demand = TaskDemand.ForegroundNeeded,
            userInitiated = true,
            residency = residency,
        )
    return when (
        val exec =
            executor.execute(
                egress = egress,
                context = context,
                classifyError = AuthControlSignalClassifier::classifyThrowable,
            ) {
                fetchAndMapValidation(httpClientProvider, key, token)
            }
    ) {
        is GatewayHttpExecutor.Execution.Completed -> exec.value
        is GatewayHttpExecutor.Execution.Failed -> throw exec.error
        is GatewayHttpExecutor.Execution.Refused -> throw IOException("Validation refused: ${exec.admission}")
    }
}

private suspend fun fetchAndMapValidation(
    httpClientProvider: () -> HttpClient,
    key: String,
    token: String,
): TokenValidation {
    val url =
        when (key) {
            HostNames.GITHUB -> "https://api.github.com/user"
            else -> "https://$key/api/v1/user"
        }
    val response =
        httpClientProvider().get(url) {
            timeout {
                requestTimeoutMillis = VALIDATE_TIMEOUT_MS
                connectTimeoutMillis = VALIDATE_TIMEOUT_MS
                socketTimeoutMillis = VALIDATE_TIMEOUT_MS
            }
            accept(ContentType.Application.Json)
            header(HttpHeaders.Authorization, "token $token")
            header(HttpHeaders.UserAgent, "GithubStore/1.0 (host-token-validate)")
        }
    return mapValidationResponse(response)
}

private suspend fun mapValidationResponse(response: HttpResponse): TokenValidation {
    val status = response.status
    if (!status.isSuccess()) {
        val retryAfterHeader = response.headers[HttpHeaders.RetryAfter]
        throw TokenValidationException.HttpStatus(
            status = status.value,
            retryAfterHeader = retryAfterHeader,
            retryAfterSeconds = retryAfterHeader?.trim()?.toLongOrNull(),
            resetEpochSeconds = response.headers["X-RateLimit-Reset"]?.toLongOrNull(),
            httpDateHeader = response.headers[HttpHeaders.Date],
        )
    }
    val login =
        try {
            val text = response.bodyAsText()
            FORGE_USER_JSON.decodeFromString(ForgeUserDto.serializer(), text).login?.takeIf { it.isNotBlank() }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            null
        }
    val scopesHeader = response.headers["X-OAuth-Scopes"].orEmpty()
    val scopes =
        if (scopesHeader.isBlank()) {
            emptyList()
        } else {
            scopesHeader.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        }
    val remaining = response.headers["X-RateLimit-Remaining"]?.toIntOrNull()
    return TokenValidation(login = login, scopes = scopes, rateLimitRemaining = remaining)
}

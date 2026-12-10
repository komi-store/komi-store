package zed.rainxch.core.data.scheduling

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import zed.rainxch.core.data.data_source.TokenStore
import zed.rainxch.core.data.dto.GithubDeviceTokenSuccessDto
import zed.rainxch.core.data.local.db.entities.InstalledAppEntity
import zed.rainxch.core.domain.diagnostics.DiagnosticEvent
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.model.account.HostNames
import zed.rainxch.core.domain.model.account.HostToken
import zed.rainxch.core.domain.model.account.TokenValidation
import zed.rainxch.core.domain.model.error.RateLimitInfo
import zed.rainxch.core.domain.repository.HostTokenRepository
import zed.rainxch.core.domain.repository.RateLimitRepository
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.TaskFailure

// Shared test doubles for scheduling and repository tests to avoid per-file duplicates.
internal class FakeMonotonicClock(
    initialMonotonicMs: Long = 0L,
    initialWallMs: Long = 1_760_000_000_000L,
) : MonotonicClock {
    private var monotonicMs = initialMonotonicMs
    private var wallMs = initialWallMs
    private var lastJumpDelta = 0L
    private val _sleepWakeGeneration = MutableStateFlow(0L)

    override val sleepWakeGeneration: StateFlow<Long> = _sleepWakeGeneration.asStateFlow()

    override fun nowMs(): Long = monotonicMs

    override fun wallNowMs(): Long = wallMs

    override fun lastSleepCompensationDeltaMs(): Long = lastJumpDelta

    fun advanceMs(deltaMs: Long) {
        monotonicMs += deltaMs
        wallMs += deltaMs
    }

    fun setWallMs(newWallMs: Long) {
        wallMs = newWallMs
    }

    fun triggerSleepWake(deltaMs: Long) {
        monotonicMs += deltaMs
        wallMs += deltaMs
        lastJumpDelta = deltaMs
        _sleepWakeGeneration.value += 1L
    }
}

internal class RecordingDiagnosticReporter : DiagnosticReporter {
    private val lock = Any()
    private val recorded = mutableListOf<DiagnosticEvent>()

    val events: List<DiagnosticEvent>
        get() = synchronized(lock) { recorded.toList() }

    override fun report(event: DiagnosticEvent) {
        synchronized(lock) { recorded += event }
    }

    fun clear() {
        synchronized(lock) { recorded.clear() }
    }
}

internal class FakeRateLimitRepository(
    initial: RateLimitInfo? = null,
) : RateLimitRepository {
    private val _rateLimitState = MutableStateFlow(initial)
    override val rateLimitState: StateFlow<RateLimitInfo?> = _rateLimitState.asStateFlow()
    override val rateLimitExhaustedEvent: SharedFlow<RateLimitInfo> = MutableSharedFlow(extraBufferCapacity = 8)

    var info: RateLimitInfo?
        get() = _rateLimitState.value
        set(value) {
            _rateLimitState.value = value
        }

    override fun updateRateLimit(
        rateLimitInfo: RateLimitInfo?,
        notifyExhausted: Boolean,
    ) {
        _rateLimitState.value = rateLimitInfo
    }

    override fun getCurrentRateLimit(): RateLimitInfo? = _rateLimitState.value

    override fun isCurrentlyLimited(): Boolean = _rateLimitState.value?.isCurrentlyLimited() == true

    override fun clear() {
        _rateLimitState.value = null
    }
}

internal class FakeTokenStore(
    initialToken: String? = null,
) : TokenStore {
    private val flow =
        MutableStateFlow(
            initialToken?.let { GithubDeviceTokenSuccessDto(accessToken = it, tokenType = "bearer") },
        )

    fun setToken(token: String?) {
        flow.value = token?.let { GithubDeviceTokenSuccessDto(accessToken = it, tokenType = "bearer") }
    }

    override fun tokenFlow(): Flow<GithubDeviceTokenSuccessDto?> = flow

    override suspend fun currentToken(): GithubDeviceTokenSuccessDto? = flow.value

    override fun blockingCurrentToken(): GithubDeviceTokenSuccessDto? = flow.value

    override suspend fun save(token: GithubDeviceTokenSuccessDto) {
        flow.value = token
    }

    override suspend fun clear() {
        flow.value = null
    }

    override suspend fun isTokenExpired(): Boolean = false
}

internal class FakeHostTokenRepository : HostTokenRepository {
    private val tokens = MutableStateFlow<List<HostToken>>(emptyList())

    override fun observeAll(): Flow<List<HostToken>> = tokens

    override suspend fun get(host: String): HostToken? {
        val normalized = HostNames.normalize(host)
        return tokens.value.firstOrNull { it.host == normalized }
    }

    override suspend fun set(
        host: String,
        token: String,
        displayName: String?,
    ) {
        val normalized = HostNames.normalize(host)
        tokens.value =
            tokens.value.filterNot { it.host == normalized } +
            HostToken(host = normalized, token = token, displayName = displayName, createdAtEpochMillis = 0L)
    }

    override suspend fun delete(host: String) {
        val normalized = HostNames.normalize(host)
        tokens.value = tokens.value.filterNot { it.host == normalized }
    }

    override suspend fun validate(
        host: String,
        token: String,
    ): Result<TokenValidation> =
        Result.success(
            TokenValidation(login = null, scopes = emptyList(), rateLimitRemaining = null),
        )
}

internal class FakeWindowFetcher(
    private val onFetch: suspend (InstalledAppEntity, Int, NetworkAttemptContext) -> WindowHopResult = { _, _, _ ->
        WindowHopResult.TerminalFailure(TaskFailure(FailureCode.NetworkUnreachable))
    },
) : UpdateWindowFetcher {
    val calls = mutableListOf<String>()
    val contexts = mutableListOf<NetworkAttemptContext>()

    override fun routeFor(app: InstalledAppEntity): List<UpdateHop> =
        if (app.sourceHost != null) {
            listOf(UpdateHop(UpdateHopKind.Forgejo, app.sourceHost.trim().lowercase()))
        } else {
            listOf(
                UpdateHop(UpdateHopKind.Backend, UpdateEgress.BACKEND_HOST),
                UpdateHop(UpdateHopKind.GitHub, UpdateEgress.GITHUB_HOST),
            )
        }

    override suspend fun fetchHop(
        app: InstalledAppEntity,
        hopIndex: Int,
        context: NetworkAttemptContext,
        onHostSelected: (String) -> Unit,
    ): WindowHopResult {
        synchronized(this) {
            calls += app.packageName
            contexts += context
        }
        return onFetch(app, hopIndex, context)
    }
}

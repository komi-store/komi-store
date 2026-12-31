package zed.rainxch.feed.data.repository

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import zed.rainxch.core.data.cache.CacheManager
import zed.rainxch.core.data.data_source.TokenStore
import zed.rainxch.core.data.dto.BackendFeedCandidatesResponse
import zed.rainxch.core.data.dto.BackendFeedTopicsResponse
import zed.rainxch.core.data.dto.GithubDeviceTokenSuccessDto
import zed.rainxch.core.data.local.db.dao.CacheDao
import zed.rainxch.core.data.local.db.entities.CacheEntryEntity
import zed.rainxch.core.data.network.BackendApiClient
import zed.rainxch.core.data.network.DiscoveryAuxClientProvider
import zed.rainxch.core.data.scheduling.AdapterSignal
import zed.rainxch.core.data.scheduling.AuthFreezeLease
import zed.rainxch.core.data.scheduling.NetworkAttemptContext
import zed.rainxch.core.data.scheduling.NetworkEgress
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.data.scheduling.NetworkGatewayConfig
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.repository.DiscoveryPlatform
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.scheduling.GatewayUiStatus
import zed.rainxch.feed.data.source.PersonalFeedSource
import zed.rainxch.feed.domain.model.FeedTaste
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertTrue

class FeedOfflineFake200SignalTest {
    private class InMemoryCacheDao : CacheDao {
        private val rows = mutableMapOf<String, CacheEntryEntity>()

        override suspend fun getValid(
            key: String,
            now: Long,
        ): CacheEntryEntity? = rows[key]?.takeIf { it.expiresAt > now }

        override suspend fun getAny(key: String): CacheEntryEntity? = rows[key]

        override suspend fun getValidByPrefix(
            prefix: String,
            now: Long,
        ): List<CacheEntryEntity> = rows.values.filter { it.key.startsWith(prefix) && it.expiresAt > now }

        override suspend fun put(entry: CacheEntryEntity) {
            rows[entry.key] = entry
        }

        override suspend fun delete(key: String) {
            rows.remove(key)
        }

        override suspend fun deleteIfMatches(
            key: String,
            cachedAt: Long,
        ) {
            if (rows[key]?.cachedAt == cachedAt) rows.remove(key)
        }

        override suspend fun deleteByPrefix(prefix: String) {
            rows.keys.removeAll { it.startsWith(prefix) }
        }

        override suspend fun deleteExpired(now: Long) {
            rows.entries.removeAll { it.value.expiresAt <= now }
        }

        override suspend fun deleteAll() {
            rows.clear()
        }
    }

    private class RecordingGateway : NetworkGateway {
        override val config = NetworkGatewayConfig()
        override val availabilitySignals = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        override val statusFlow = MutableStateFlow(GatewayUiStatus())
        override val networkGeneration = 0L

        val signals = CopyOnWriteArrayList<Pair<NetworkEgress, AdapterSignal>>()
        private val nextLeaseId = AtomicLong(1L)

        override suspend fun admit(
            egress: NetworkEgress,
            context: NetworkAttemptContext,
        ): NetworkGateway.Admission {
            val ctor = NetworkGateway.Lease::class.java.getDeclaredConstructor(Long::class.javaPrimitiveType)
            ctor.isAccessible = true
            return NetworkGateway.Admission.Grant(ctor.newInstance(nextLeaseId.getAndIncrement()))
        }

        override suspend fun release(lease: NetworkGateway.Lease) = Unit

        override suspend fun reportSignal(
            egress: NetworkEgress,
            signal: AdapterSignal,
            context: NetworkAttemptContext?,
        ) {
            signals += egress to signal
        }

        override suspend fun acquireAuthFreeze(
            scope: AuthFreezeLease.Scope,
            timeoutMs: Long,
        ): AuthFreezeLease = throw UnsupportedOperationException()

        override suspend fun onNetworkGenerationChanged() = Unit

        override suspend fun resetSoftState() = Unit

        override suspend fun updateConfig(config: NetworkGatewayConfig): Boolean = false
    }

    @Test
    fun offlineFallbackFake200HtmlReportsHardFailInsteadOfOk() =
        runBlocking {
            val failingBackendClient =
                HttpClient(
                    MockEngine {
                        respond("backend error", HttpStatusCode.InternalServerError)
                    },
                )
            val backendApiClient = BackendApiClient.fixed(failingBackendClient, NoOpTokenStore)

            val fakeHtmlClient =
                HttpClient(
                    MockEngine {
                        respond(
                            content = "<html><body>Captive Portal</body></html>",
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, ContentType.Text.Html.toString()),
                        )
                    },
                )
            val gateway = RecordingGateway()
            try {
                val fakeCacheManager = CacheManager(InMemoryCacheDao())
                val repo =
                    FeedRepositoryImpl(
                        backendApiClient = backendApiClient,
                        personalFeedSource =
                            PersonalFeedSource(
                                fetchCandidates = { Result.failure(IllegalStateException("offline")) },
                                fetchTopics = { Result.failure(IllegalStateException("offline")) },
                                loadTaste = { FeedTaste(emptyList(), emptySet()) },
                                cacheManager = fakeCacheManager,
                                logger = NoOpLogger,
                            ),
                        cacheManager = fakeCacheManager,
                        auxClientProvider = DiscoveryAuxClientProvider.fixed(fakeHtmlClient),
                        logger = NoOpLogger,
                        gateway = gateway,
                    )
                val result = repo.getFeed(DiscoveryPlatform.Android, page = 1, forceRefresh = true)
                assertTrue(result.isFailure)

                val offlineSignals = gateway.signals.filter { it.first.credentialGroup.startsWith("offline:") }
                assertTrue(offlineSignals.isNotEmpty(), "Expected offline fallback signal")
                assertTrue(offlineSignals.none { it.second == AdapterSignal.Ok })
                assertTrue(
                    offlineSignals.all { entry ->
                        val hardFail = entry.second as? AdapterSignal.HardFail
                        hardFail != null && hardFail.reason == "invalidPayload"
                    },
                )
            } finally {
                fakeHtmlClient.close()
                failingBackendClient.close()
                backendApiClient.close()
            }
        }

    private object NoOpTokenStore : TokenStore {
        override suspend fun save(token: GithubDeviceTokenSuccessDto) = Unit

        override suspend fun currentToken(): GithubDeviceTokenSuccessDto? = null

        override fun blockingCurrentToken(): GithubDeviceTokenSuccessDto? = null

        override suspend fun clear() = Unit

        override fun tokenFlow(): Flow<GithubDeviceTokenSuccessDto?> = emptyFlow()

        override suspend fun isTokenExpired(): Boolean = false
    }

    private object NoOpLogger : KomiStoreLogger {
        override fun debug(message: String) = Unit

        override fun info(message: String) = Unit

        override fun warn(
            message: String,
            throwable: Throwable?,
        ) = Unit

        override fun error(
            message: String,
            throwable: Throwable?,
        ) = Unit
    }
}

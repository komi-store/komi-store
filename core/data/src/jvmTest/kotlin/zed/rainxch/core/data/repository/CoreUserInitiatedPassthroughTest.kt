package zed.rainxch.core.data.repository

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import eu.anifantakis.lib.ksafe.KSafe
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.data.dto.MirrorListResponse
import zed.rainxch.core.data.mirror.MirrorLatencyProbeImpl
import zed.rainxch.core.data.mirror.MirrorRepositoryImpl
import zed.rainxch.core.data.network.BackendApiClient
import zed.rainxch.core.data.network.ExternalMatchApi
import zed.rainxch.core.data.network.ForgejoClientRegistry
import zed.rainxch.core.data.network.MirrorApiClient
import zed.rainxch.core.data.scheduling.AdapterSignal
import zed.rainxch.core.data.scheduling.AuthFreezeLease
import zed.rainxch.core.data.scheduling.FakeHostTokenRepository
import zed.rainxch.core.data.scheduling.FakeTokenStore
import zed.rainxch.core.data.scheduling.NetworkAttemptContext
import zed.rainxch.core.data.scheduling.NetworkEgress
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.data.scheduling.NetworkGatewayConfig
import zed.rainxch.core.data.services.LocalizationManager
import zed.rainxch.core.domain.model.mirror.MirrorConfig
import zed.rainxch.core.domain.model.mirror.MirrorStatus
import zed.rainxch.core.domain.model.mirror.MirrorType
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.network.MirrorLatencyProbe
import zed.rainxch.core.domain.repository.AnnouncementsCacheStore
import zed.rainxch.core.domain.repository.TweaksRepository
import zed.rainxch.core.domain.scheduling.GatewayUiStatus
import zed.rainxch.core.domain.system.AppVersionInfo
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CoreUserInitiatedPassthroughTest {
    @Test
    fun announcements_refresh_forwards_user_initiated_to_the_network_runner() =
        runBlocking {
            val gateway = PassthroughRecordingGateway()
            val backend = PassthroughBackendMock("""{"version":1,"fetchedAt":null,"items":[]}""")
            try {
                val cache =
                    object : AnnouncementsCacheStore {
                        private val payload = MutableStateFlow<String?>(null)

                        override fun getCachedPayload(): Flow<String?> = payload

                        override suspend fun setCachedPayload(payload: String?) {
                            this.payload.value = payload
                        }
                    }
                val tweaks =
                    object : TweaksRepository by unsupported(TweaksRepository::class.java) {
                        override suspend fun setAnnouncementsLastFetchedAt(epochMillis: Long) = Unit
                    }
                val localization =
                    object : LocalizationManager {
                        override fun getCurrentLanguageCode(): String = "en"

                        override fun getPrimaryLanguageCode(): String = "en"

                        override fun getSystemLanguageTag(): String = "en-US"

                        override fun setActiveLanguageTag(tag: String?) = Unit
                    }
                val appVersion =
                    object : AppVersionInfo {
                        override val versionCode: Int = 1

                        override val versionName: String = "1.0.0"
                    }
                val repository =
                    AnnouncementsRepositoryImpl(
                        backendApiClient = backend.client,
                        tweaksRepository = tweaks,
                        cacheStore = cache,
                        localizationManager = localization,
                        appVersionInfo = appVersion,
                        gateway = gateway,
                    )

                assertTrue(repository.refreshAnnouncements(userInitiated = true).isSuccess)
                assertLastContext(gateway, "announcements-refresh", expectedUserInitiated = true)

                assertTrue(repository.refreshAnnouncements(userInitiated = false).isSuccess)
                assertLastContext(gateway, "announcements-refresh", expectedUserInitiated = false)

                assertTrue(repository.refresh().isSuccess)
                assertLastContext(gateway, "announcements-refresh", expectedUserInitiated = false)
            } finally {
                backend.close()
            }
        }

    @Test
    fun external_import_search_forwards_user_initiated_to_the_network_runner() =
        runBlocking {
            val gateway = PassthroughRecordingGateway()
            val backend =
                PassthroughBackendMock("""{"items":[],"totalHits":0,"processingTimeMs":1}""")
            val forgejo =
                ForgejoClientRegistry(
                    proxyConfigFlow = MutableStateFlow(ProxyConfig.None),
                    hostTokenRepository = FakeHostTokenRepository(),
                )
            try {
                val helper =
                    ExternalImportNetworkHelper(
                        externalMatchApi = unsupported(ExternalMatchApi::class.java),
                        backendClient = backend.client,
                        forgejoClientRegistry = forgejo,
                        tweaksRepository = unsupported(TweaksRepository::class.java),
                        gateway = gateway,
                    )

                assertTrue(helper.searchRepos("query", userInitiated = true).isSuccess)
                assertLastContext(gateway, "ext-search:query", expectedUserInitiated = true)

                assertTrue(helper.searchRepos("query", userInitiated = false).isSuccess)
                assertLastContext(gateway, "ext-search:query", expectedUserInitiated = false)
            } finally {
                forgejo.close()
                backend.close()
            }
        }

    @Test
    fun mirror_latency_probe_forwards_user_initiated_to_the_gateway_context() =
        runBlocking {
            val gateway = PassthroughRecordingGateway()
            val client = HttpClient(MockEngine { respond("ok", HttpStatusCode.OK) })
            try {
                val probe = MirrorLatencyProbeImpl(client = client, gateway = gateway)
                val mirror =
                    MirrorConfig(
                        id = "m1",
                        name = "Mirror 1",
                        urlTemplate = "https://mirror.example/{url}",
                        type = MirrorType.COMMUNITY,
                        status = MirrorStatus.UNKNOWN,
                        latencyMs = null,
                        lastCheckedAt = null,
                    )

                probe.probe(listOf(mirror), userInitiated = false)
                assertLastContext(gateway, "mirror-probe:mirror.example", expectedUserInitiated = false)

                probe.probe(listOf(mirror), userInitiated = true)
                assertLastContext(gateway, "mirror-probe:mirror.example", expectedUserInitiated = true)
            } finally {
                client.close()
            }
        }

    @Test
    fun mirror_repository_forwards_user_initiated_to_catalog_and_latency_requests() =
        runBlocking {
            val gateway = PassthroughRecordingGateway()
            val tempDir = Files.createTempDirectory("mirror-user-initiated").toFile()
            val dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val backend = BackendApiClient(MutableStateFlow(ProxyConfig.None), FakeTokenStore())
            try {
                val dataStore =
                    PreferenceDataStoreFactory.create(
                        scope = dataStoreScope,
                        produceFile = { File(tempDir, "prefs.preferences_pb") },
                    )
                val probe =
                    object : MirrorLatencyProbe {
                        val userInitiatedCalls = mutableListOf<Boolean>()

                        override suspend fun probe(mirrors: List<MirrorConfig>): Map<String, Int> = emptyMap()

                        override suspend fun probe(
                            mirrors: List<MirrorConfig>,
                            userInitiated: Boolean,
                        ): Map<String, Int> {
                            userInitiatedCalls += userInitiated
                            return emptyMap()
                        }
                    }
                val api =
                    object : MirrorApiClient(backend) {
                        override suspend fun fetchList(): Result<MirrorListResponse> =
                            Result.failure(IllegalStateException("stop after gateway admission"))
                    }
                val repository =
                    MirrorRepositoryImpl(
                        ksafe = KSafe(fileName = "mirror_user_initiated", baseDir = tempDir),
                        legacyDataStore = dataStore,
                        apiClient = api,
                        latencyProbe = probe,
                        appScope = appScope,
                        gateway = gateway,
                    )

                repository.refreshCatalog(userInitiated = true)
                assertLastContext(gateway, "mirrors-list", expectedUserInitiated = true)
                repository.refreshCatalog()
                assertLastContext(gateway, "mirrors-list", expectedUserInitiated = false)

                assertTrue(withTimeout(3_000L) { repository.measureLatencies(userInitiated = true) }.isSuccess)
                assertTrue(withTimeout(3_000L) { repository.measureLatencies() }.isSuccess)
                assertEquals(listOf(true, false), probe.userInitiatedCalls)
            } finally {
                appScope.cancel()
                dataStoreScope.cancel()
                backend.close()
                tempDir.deleteRecursively()
            }
        }

    private fun assertLastContext(
        gateway: PassthroughRecordingGateway,
        operationId: String,
        expectedUserInitiated: Boolean,
    ) {
        val context = gateway.admitted.last { it.second.operationId == operationId }.second
        assertEquals(expectedUserInitiated, context.userInitiated, "userInitiated for $operationId")
    }
}

private class PassthroughBackendMock(
    private val body: String,
) : AutoCloseable {
    val client =
        BackendApiClient(
            proxyConfigFlow = MutableStateFlow(ProxyConfig.None),
            tokenStore = FakeTokenStore(),
            clientFactory = {
                HttpClient(
                    MockEngine {
                        respond(
                            content = body,
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                        )
                    },
                )
            },
        )

    override fun close() {
        client.close()
    }
}

private class PassthroughRecordingGateway : NetworkGateway {
    override val config = NetworkGatewayConfig()
    override val availabilitySignals = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
    override val statusFlow = MutableStateFlow(GatewayUiStatus())
    override val networkGeneration = 0L
    val admitted = CopyOnWriteArrayList<Pair<NetworkEgress, NetworkAttemptContext>>()
    private val nextLeaseId = AtomicLong(1L)

    override suspend fun admit(
        egress: NetworkEgress,
        context: NetworkAttemptContext,
    ): NetworkGateway.Admission {
        admitted += egress to context
        return NetworkGateway.Admission.Grant(NetworkGateway.Lease(nextLeaseId.getAndIncrement()))
    }

    override suspend fun release(lease: NetworkGateway.Lease) = Unit

    override suspend fun reportSignal(
        egress: NetworkEgress,
        signal: AdapterSignal,
        context: NetworkAttemptContext?,
    ) = Unit

    override suspend fun acquireAuthFreeze(
        scope: AuthFreezeLease.Scope,
        timeoutMs: Long,
    ): AuthFreezeLease = throw UnsupportedOperationException()

    override suspend fun onNetworkGenerationChanged() = Unit

    override suspend fun resetSoftState() = Unit

    override suspend fun updateConfig(config: NetworkGatewayConfig): Boolean = false
}

private fun <T : Any> unsupported(interfaceType: Class<T>): T =
    requireNotNull(
        interfaceType.cast(
            Proxy.newProxyInstance(
                interfaceType.classLoader,
                arrayOf(interfaceType),
            ) { proxy, method, _ ->
                when (method.name) {
                    "toString" -> "unsupported ${interfaceType.simpleName}"

                    "hashCode" -> System.identityHashCode(proxy)

                    "equals" -> false

                    else -> throw UnsupportedOperationException(
                        "${interfaceType.simpleName}.${method.name} is outside this fixture",
                    )
                }
            },
        ),
    )

package zed.rainxch.core.data.mirror

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import eu.anifantakis.lib.ksafe.KSafe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.data.dto.MirrorListResponse
import zed.rainxch.core.data.network.BackendApiClient
import zed.rainxch.core.data.network.MirrorApiClient
import zed.rainxch.core.data.network.ProxyManager
import zed.rainxch.core.data.scheduling.FakeTokenStore
import zed.rainxch.core.data.secure.safePut
import zed.rainxch.core.domain.model.mirror.MirrorConfig
import zed.rainxch.core.domain.model.mirror.TrafficKind
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.network.MirrorLatencyProbe
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

class MirrorColdStartTest {
    @Test
    fun cold_start_bootstrap_applies_the_persisted_mirror_without_catalog_or_probe_network() =
        runBlocking {
            val tempDir = Files.createTempDirectory("mirror-cold-start").toFile()
            val dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val backend = BackendApiClient(MutableStateFlow(ProxyConfig.None), FakeTokenStore())
            val apiClient = CountingMirrorApiClient(backend)
            val probe = CountingMirrorLatencyProbe()
            val ksafe = KSafe(fileName = "mirror_cold", baseDir = tempDir)
            val savedSnapshot = ProxyManager.captureTestSnapshot()
            try {
                val dataStore =
                    PreferenceDataStoreFactory.create(
                        scope = dataStoreScope,
                        produceFile = { File(tempDir, "prefs.preferences_pb") },
                    )
                ProxyManager.setRoutePlan(RoutePlanSnapshot())
                ksafe.safePut("mirror_preferred_id", "__custom__")
                ksafe.safePut("mirror_custom_template", "https://mirror.example/{url}")
                // Stale cache must no longer trigger an eager catalog refresh during construction.
                ksafe.safePut("mirror_cached_list_at", 0L)

                val repository =
                    MirrorRepositoryImpl(
                        ksafe = ksafe,
                        legacyDataStore = dataStore,
                        apiClient = apiClient,
                        latencyProbe = probe,
                        appScope = appScope,
                    )
                ProxyManager.bootstrapMirror(repository, appScope)

                withTimeout(3_000L) {
                    while (ProxyManager.allowedRoutes(TrafficKind.RELEASE_ASSET).firstOrNull()?.urlTemplate == null) {
                        delay(10L)
                    }
                }
                assertEquals(
                    "https://mirror.example/{url}",
                    ProxyManager.allowedRoutes(TrafficKind.RELEASE_ASSET).firstOrNull()?.urlTemplate,
                )
                assertEquals(0, apiClient.fetchCalls, "cold start must not fetch the remote mirror catalog")
                assertEquals(0, probe.calls, "cold start must not measure mirror latency")
                delay(100L)
                assertEquals(0, apiClient.fetchCalls)
                assertEquals(0, probe.calls)
            } finally {
                appScope.coroutineContext[Job]?.cancelAndJoin()
                dataStoreScope.coroutineContext[Job]?.cancelAndJoin()
                ProxyManager.restoreTestSnapshot(savedSnapshot)
                backend.close()
                tempDir.deleteRecursively()
            }
        }

    private class CountingMirrorApiClient(
        backend: BackendApiClient,
    ) : MirrorApiClient(backend) {
        var fetchCalls: Int = 0

        override suspend fun fetchList(): Result<MirrorListResponse> {
            fetchCalls += 1
            return Result.failure(IllegalStateException("network must not be used during cold start"))
        }
    }

    private class CountingMirrorLatencyProbe : MirrorLatencyProbe {
        var calls: Int = 0

        override suspend fun probe(mirrors: List<MirrorConfig>): Map<String, Int> {
            calls += 1
            return emptyMap()
        }
    }
}

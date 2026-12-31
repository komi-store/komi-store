package zed.rainxch.core.data.mirror

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import eu.anifantakis.lib.ksafe.KSafe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import zed.rainxch.core.data.dto.MirrorEntry
import zed.rainxch.core.data.dto.MirrorListResponse
import zed.rainxch.core.data.network.BackendApiClient
import zed.rainxch.core.data.network.MirrorApiClient
import zed.rainxch.core.data.scheduling.FakeTokenStore
import zed.rainxch.core.data.secure.safeGet
import zed.rainxch.core.data.secure.safePut
import zed.rainxch.core.domain.model.mirror.MirrorConfig
import zed.rainxch.core.domain.model.mirror.MirrorPreference
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.network.MirrorLatencyProbe
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MirrorDeprecatedCleanupTest {
    private val deadIds = setOf("ghfast_top", "moeyy_xyz", "ghps_cc", "gh_99988866_xyz")

    @Test
    fun bundled_catalog_no_longer_contains_dead_mirrors() {
        val bundledIds = BundledMirrors.ALL.map { it.id }
        assertTrue(bundledIds.none { it in deadIds }, "dead mirrors must be removed from BundledMirrors: $bundledIds")
    }

    @Test
    fun cached_catalog_filters_out_deprecated_mirror_ids() =
        runBlocking {
            withMirrorFixture(
                prepare = { ksafe ->
                    ksafe.safePut(
                        "mirror_cached_list_json",
                        cachedCatalogJson(
                            listOf(
                                entry("direct", "Direct GitHub", "official"),
                                entry("ghfast_top", "ghfast.top"),
                                entry("moeyy_xyz", "github.moeyy.xyz"),
                                entry("ghps_cc", "ghps.cc"),
                                entry("gh_99988866_xyz", "gh.api.99988866.xyz"),
                                entry("gh_proxy_com", "gh-proxy.com"),
                            ),
                        ),
                    )
                },
            ) { repository, _ ->
                val catalog = withTimeout(3_000L) { repository.observeCatalog().first { it.isNotEmpty() } }
                val ids = catalog.map { it.id }

                assertTrue(ids.none { it in deadIds }, "deprecated cached mirrors must be filtered: $ids")
                assertTrue("direct" in ids)
                assertTrue("gh_proxy_com" in ids)
            }
        }

    @Test
    fun deprecated_preferred_is_reset_to_direct_with_removed_notice_and_no_residue() =
        runBlocking {
            withMirrorFixture(
                prepare = { ksafe ->
                    ksafe.safePut("mirror_preferred_id", "moeyy_xyz")
                    ksafe.safePut("mirror_custom_template", "https://old.custom/{owner}/{repo}")
                    ksafe.safePut(
                        "mirror_cached_list_json",
                        cachedCatalogJson(
                            listOf(
                                entry("direct", "Direct GitHub", "official"),
                                entry("gh_proxy_com", "gh-proxy.com"),
                                entry("moeyy_xyz", "github.moeyy.xyz"),
                            ),
                        ),
                    )
                },
            ) { repository, ksafe ->
                val notice = withTimeout(3_000L) { repository.observeRemovedNotices().first() }
                val preference =
                    withTimeout(3_000L) {
                        repository.observePreference().first { it == MirrorPreference.DirectOnly }
                    }
                val catalog = withTimeout(3_000L) { repository.observeCatalog().first { it.isNotEmpty() } }

                assertEquals("github.moeyy.xyz", notice.displayName)
                assertEquals(MirrorPreference.DirectOnly, preference)
                assertEquals("direct", ksafe.safeGet("mirror_preferred_id", ""))
                assertEquals("https://old.custom/{owner}/{repo}", ksafe.safeGet("mirror_custom_template", ""))
                assertFalse("moeyy_xyz" in catalog.map { it.id })
                assertFalse(ksafe.safeGet("mirror_preferred_id", "") in deadIds)
            }
        }

    @Test
    fun ghfast_chosen_in_an_older_version_moves_to_direct_and_the_notice_waits_until_it_was_shown() =
        runBlocking {
            withMirrorFixture(
                prepare = { ksafe -> ksafe.safePut("mirror_preferred_id", "ghfast_top") },
            ) { repository, ksafe ->
                val notice = withTimeout(3_000L) { repository.observeRemovedNotices().first() }

                assertEquals("ghfast.top", notice.displayName)
                assertEquals(MirrorPreference.DirectOnly, repository.observePreference().first())
                assertEquals("direct", ksafe.safeGet("mirror_preferred_id", ""))
                assertEquals(notice, withTimeout(3_000L) { repository.observeRemovedNotices().first() })
                assertEquals(listOf("ghfast.top"), ksafe.safeGet<List<String>>("mirror_removed_notices", emptyList()))

                repository.markRemovedNoticeShown(notice)

                assertNull(withTimeoutOrNull(200L) { repository.observeRemovedNotices().first() })
            }
        }

    @Test
    fun a_dead_mirror_that_was_pinned_before_the_auto_pool_leaves_the_pool_alone() =
        runBlocking {
            withMirrorFixture(
                prepare = { ksafe ->
                    ksafe.safePut("mirror_routing_mode", "auto_pool")
                    ksafe.safePut("mirror_auto_pool_ids", "direct,gh_proxy_com")
                    ksafe.safePut("mirror_preferred_id", "ghfast_top")
                },
            ) { repository, ksafe ->
                val _ = withTimeout(3_000L) { repository.observeCatalog().first { it.isNotEmpty() } }

                assertEquals(MirrorPreference.AutoPool(setOf("direct", "gh_proxy_com")), repository.observePreference().first())
                assertEquals("direct", ksafe.safeGet("mirror_preferred_id", ""))
                assertNull(withTimeoutOrNull(200L) { repository.observeRemovedNotices().first() })
            }
        }

    @Test
    fun a_custom_mirror_on_a_dead_host_is_reset_with_a_notice() =
        runBlocking {
            for (host in listOf("ghfast.top", "github.moeyy.xyz", "ghps.cc", "gh.api.99988866.xyz")) {
                withMirrorFixture(
                    prepare = { ksafe ->
                        ksafe.safePut("mirror_preferred_id", MirrorConfig.CUSTOM_ID)
                        ksafe.safePut("mirror_custom_template", "https://$host/{url}")
                    },
                ) { repository, ksafe ->
                    val notice = withTimeout(3_000L) { repository.observeRemovedNotices().first() }

                    assertEquals(host, notice.displayName)
                    assertEquals(MirrorPreference.DirectOnly, repository.observePreference().first())
                    assertEquals("direct", ksafe.safeGet("mirror_preferred_id", ""))
                    assertEquals("", ksafe.safeGet("mirror_custom_template", ""))
                }
            }
        }

    @Test
    fun fresh_refresh_filters_dead_mirrors_before_cache_and_latency_probe() =
        runBlocking {
            withMirrorFixture(
                apiResponse =
                    MirrorListResponse(
                        mirrors =
                            listOf(
                                entry("direct", "Direct GitHub", "official"),
                                entry("ghfast_top", "ghfast.top"),
                                entry("moeyy_xyz", "github.moeyy.xyz"),
                                entry("ghps_cc", "ghps.cc"),
                                entry("gh_99988866_xyz", "gh.api.99988866.xyz"),
                                entry("gh_proxy_com", "gh-proxy.com"),
                            ),
                        generatedAt = "2026-01-01T00:00:00Z",
                    ),
                expectedFetchCalls = 1,
                expectedProbeCalls = 1,
                prepare = {},
                inspect = { probe, _ ->
                    assertTrue(probe.lastMirrors.none { it.id in deadIds })
                    assertTrue("gh_proxy_com" in probe.lastMirrors.map { it.id })
                },
            ) { repository, ksafe ->
                repository.refreshCatalog().getOrThrow()
                val catalog = withTimeout(3_000L) { repository.observeCatalog().first { it.isNotEmpty() } }
                assertTrue(catalog.none { it.id in deadIds }, "fresh refresh must filter dead mirrors: ${catalog.map { it.id }}")
                assertTrue("gh_proxy_com" in catalog.map { it.id })
                val cached =
                    Json.decodeFromString(
                        MirrorListResponse.serializer(),
                        ksafe.safeGet("mirror_cached_list_json", ""),
                    )
                assertTrue(cached.mirrors.none { it.id in deadIds }, "cached JSON must not persist dead mirrors")
                repository.setPreference(MirrorPreference.AutoPool(setOf("direct", "gh_proxy_com")))
                val _ = repository.measureLatencies().getOrThrow()
            }
        }

    private suspend fun withMirrorFixture(
        prepare: suspend (KSafe) -> Unit,
        apiResponse: MirrorListResponse? = null,
        expectedFetchCalls: Int = 0,
        expectedProbeCalls: Int = 0,
        inspect: (suspend (CountingMirrorLatencyProbe, CountingMirrorApiClient) -> Unit)? = null,
        block: suspend (MirrorRepositoryImpl, KSafe) -> Unit,
    ) {
        val tempDir = Files.createTempDirectory("mirror-deprecated-cleanup").toFile()
        val dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val backend = BackendApiClient(MutableStateFlow(ProxyConfig.None), FakeTokenStore())
        val apiClient = CountingMirrorApiClient(backend)
        val probe = CountingMirrorLatencyProbe()
        apiClient.response = apiResponse?.let { Result.success(it) }
        val ksafe = KSafe(fileName = "mirror_cleanup", baseDir = tempDir)
        try {
            val dataStore =
                PreferenceDataStoreFactory.create(
                    scope = dataStoreScope,
                    produceFile = { File(tempDir, "prefs.preferences_pb") },
                )
            prepare(ksafe)
            val repository =
                MirrorRepositoryImpl(
                    ksafe = ksafe,
                    legacyDataStore = dataStore,
                    apiClient = apiClient,
                    latencyProbe = probe,
                    appScope = appScope,
                )
            block(repository, ksafe)
            inspect?.invoke(probe, apiClient)
            assertEquals(expectedFetchCalls, apiClient.fetchCalls)
            assertEquals(expectedProbeCalls, probe.calls)
        } finally {
            appScope.cancel()
            dataStoreScope.cancel()
            backend.close()
            ksafe.close()
            tempDir.deleteRecursively()
        }
    }

    private fun cachedCatalogJson(entries: List<MirrorEntry>): String =
        Json.encodeToString(
            MirrorListResponse.serializer(),
            MirrorListResponse(mirrors = entries, generatedAt = "2025-01-01T00:00:00Z"),
        )

    private fun entry(
        id: String,
        name: String,
        type: String = "community",
    ): MirrorEntry =
        MirrorEntry(
            id = id,
            name = name,
            urlTemplate = "https://$name/{url}",
            type = type,
            status = "ok",
        )

    private class CountingMirrorApiClient(
        backend: BackendApiClient,
    ) : MirrorApiClient(backend) {
        var fetchCalls: Int = 0
        var response: Result<MirrorListResponse>? = null

        override suspend fun fetchList(): Result<MirrorListResponse> {
            fetchCalls += 1
            return response ?: Result.failure(IllegalStateException("network must not be used during cold start"))
        }
    }

    private class CountingMirrorLatencyProbe : MirrorLatencyProbe {
        var calls: Int = 0
        var lastMirrors: List<MirrorConfig> = emptyList()

        override suspend fun probe(mirrors: List<MirrorConfig>): Map<String, Int> {
            calls += 1
            lastMirrors = mirrors
            return emptyMap()
        }
    }
}

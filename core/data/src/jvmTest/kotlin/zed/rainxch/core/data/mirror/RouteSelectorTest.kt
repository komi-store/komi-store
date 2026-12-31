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
import zed.rainxch.core.data.dto.MirrorListResponse
import zed.rainxch.core.data.network.BackendApiClient
import zed.rainxch.core.data.network.CustomTemplateValidationError
import zed.rainxch.core.data.network.MirrorApiClient
import zed.rainxch.core.data.network.MirrorRewriter
import zed.rainxch.core.data.scheduling.AdapterSignal
import zed.rainxch.core.data.scheduling.ChannelGate
import zed.rainxch.core.data.scheduling.FakeMonotonicClock
import zed.rainxch.core.data.scheduling.FakeTokenStore
import zed.rainxch.core.data.scheduling.NetworkAttemptContext
import zed.rainxch.core.data.scheduling.NetworkEgress
import zed.rainxch.core.data.scheduling.NetworkSource
import zed.rainxch.core.data.scheduling.NetworkTrafficClass
import zed.rainxch.core.data.scheduling.createInMemoryNetworkGateway
import zed.rainxch.core.data.secure.safePut
import zed.rainxch.core.domain.model.mirror.MirrorConfig
import zed.rainxch.core.domain.model.mirror.MirrorPreference
import zed.rainxch.core.domain.model.mirror.MirrorStatus
import zed.rainxch.core.domain.model.mirror.MirrorType
import zed.rainxch.core.domain.model.mirror.TrafficKind
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.network.MirrorLatencyProbe
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RouteSelectorTest {
    private val secondMirror =
        MirrorConfig(
            id = "second_mirror",
            name = "second.test",
            urlTemplate = "https://second.test/{url}",
            type = MirrorType.COMMUNITY,
            status = MirrorStatus.OK,
            latencyMs = null,
            lastCheckedAt = null,
        )

    @Test
    fun validate_custom_template_and_supported_kinds_are_consistent() {
        assertEquals(CustomTemplateValidationError.MUST_USE_HTTPS, MirrorRewriter.validateCustomTemplate("http://m.test/{url}"))
        assertEquals(CustomTemplateValidationError.INVALID_TEMPLATE, MirrorRewriter.validateCustomTemplate("https://m.test/no-placeholder"))
        assertEquals(
            CustomTemplateValidationError.INVALID_TEMPLATE,
            MirrorRewriter.validateCustomTemplate("https://m.test/{url}/{url}"),
        )
        assertEquals(
            CustomTemplateValidationError.INVALID_TEMPLATE,
            MirrorRewriter.validateCustomTemplate("https://m.test/{owner}/{repo}"),
        )

        val fullTemplate = "https://mirror.custom.test/{url}"
        assertNull(MirrorRewriter.validateCustomTemplate(fullTemplate))
        assertEquals(
            setOf(TrafficKind.RELEASE_ASSET, TrafficKind.RAW_FILE),
            MirrorRewriter.supportedTrafficKinds(fullTemplate),
        )
        assertEquals("mirror.custom.test", MirrorRewriter.extractHost(fullTemplate))

        val rawOnlyTemplate = "https://cdn.custom.test/gh/{owner}/{repo}@{ref}/{path}"
        assertNull(MirrorRewriter.validateCustomTemplate(rawOnlyTemplate))
        assertEquals(setOf(TrafficKind.RAW_FILE), MirrorRewriter.supportedTrafficKinds(rawOnlyTemplate))
        assertEquals("cdn.custom.test", MirrorRewriter.extractHost(rawOnlyTemplate))
    }

    @Test
    fun direct_only_and_pinned_single_enforce_strict_routes_with_no_implicit_fallback() {
        val directSnapshot = RoutePlanSnapshot(preference = MirrorPreference.DirectOnly)
        val directAssetRoutes = RouteSelector.compileAllowedRoutes(directSnapshot, TrafficKind.RELEASE_ASSET)
        assertEquals(listOf(MirrorConfig.DIRECT_ID), directAssetRoutes.map { it.id })
        assertEquals(listOf("github.com", "objects.githubusercontent.com"), directAssetRoutes.single().healthHosts)

        val pinnedWithFallback = RoutePlanSnapshot(preference = MirrorPreference.PinnedSingle("gh_proxy_com"))
        assertEquals(
            listOf("gh_proxy_com", MirrorConfig.DIRECT_ID),
            RouteSelector.compileAllowedRoutes(pinnedWithFallback, TrafficKind.RELEASE_ASSET).map { it.id },
        )

        val pinnedSnapshot =
            RoutePlanSnapshot(preference = MirrorPreference.PinnedSingle("gh_proxy_com", onlyThisMirror = true))
        val pinnedAssetRoutes = RouteSelector.compileAllowedRoutes(pinnedSnapshot, TrafficKind.RELEASE_ASSET)
        assertEquals(listOf("gh_proxy_com"), pinnedAssetRoutes.map { it.id })
        assertFalse(pinnedAssetRoutes.any { it.isDirect }, "onlyThisMirror PinnedSingle must never append Direct fallback")

        assertFalse(
            RouteSelector.hasValidReleaseAssetRoute(
                MirrorPreference.PinnedSingle("fastly_jsdelivr"),
                BundledMirrors.ALL,
                "",
            ),
            "RAW_FILE-only mirror must not be allowed as PinnedSingle",
        )
    }

    @Test
    fun a_pinned_mirror_without_raw_files_reads_them_from_github_unless_it_is_the_only_one_allowed() {
        val releasesOnly = BundledMirrors.ALL.first { it.id == "gh_proxy_com" }.copy(trafficKinds = setOf(TrafficKind.RELEASE_ASSET))
        val snapshot =
            RoutePlanSnapshot(preference = MirrorPreference.PinnedSingle("gh_proxy_com"), catalog = listOf(releasesOnly))
        assertEquals(
            listOf(MirrorConfig.DIRECT_ID),
            RouteSelector.compileAllowedRoutes(snapshot, TrafficKind.RAW_FILE).map { it.id },
        )

        val onlyThisMirror = snapshot.copy(preference = MirrorPreference.PinnedSingle("gh_proxy_com", onlyThisMirror = true))
        assertTrue(RouteSelector.compileAllowedRoutes(onlyThisMirror, TrafficKind.RAW_FILE).isEmpty())
    }

    @Test
    fun auto_pool_physically_excludes_unchecked_routes_and_orders_sticky_healthy_and_suspended() =
        runBlocking {
            val clock = FakeMonotonicClock(initialMonotonicMs = 10_000L)
            val gateway = createInMemoryNetworkGateway(clock)
            val snapshot =
                RoutePlanSnapshot(
                    preference = MirrorPreference.AutoPool(setOf("second_mirror", "gh_proxy_com", "direct")),
                    catalog = BundledMirrors.ALL + secondMirror,
                    measuredLatencies =
                        mapOf(
                            "direct" to 120,
                            "second_mirror" to 260,
                            "gh_proxy_com" to 80,
                        ),
                )

            // Tier 0: sticky healthy route stays first even when another healthy route has lower latency.
            val stickyFirst =
                RouteSelector.compileAllowedRoutes(
                    snapshot = snapshot,
                    kind = TrafficKind.RELEASE_ASSET,
                    gateway = gateway,
                    stickyRouteId = "second_mirror",
                )
            assertEquals(listOf("second_mirror", "gh_proxy_com", "direct"), stickyFirst.map { it.id })

            // Suspend objects.githubusercontent.com -> Direct RELEASE_ASSET drops to Tier 2.
            val objectsEgress =
                NetworkEgress(
                    host = "objects.githubusercontent.com",
                    credentialGroup = "download:objects.githubusercontent.com",
                    trafficClass = NetworkTrafficClass.BulkTransfer,
                    source = NetworkSource.Details,
                    sourceKey = "objects.githubusercontent.com",
                )
            repeat(ChannelGate.HARD_FAIL_TRIP_THRESHOLD) { idx ->
                gateway.reportSignal(
                    objectsEgress,
                    AdapterSignal.HardFail("http502", isConnectivityError = false),
                    NetworkAttemptContext(operationId = "trip-obj-$idx", owner = "test"),
                )
            }
            val withUnhealthyDirect =
                RouteSelector.compileAllowedRoutes(
                    snapshot = snapshot,
                    kind = TrafficKind.RELEASE_ASSET,
                    gateway = gateway,
                    stickyRouteId = "direct",
                )
            assertEquals(listOf("gh_proxy_com", "second_mirror", "direct"), withUnhealthyDirect.map { it.id })

            // Physical exclusion: unchecking direct and gh_proxy_com leaves only second_mirror.
            val restricted =
                snapshot.copy(
                    preference = MirrorPreference.AutoPool(setOf("second_mirror")),
                )
            val onlyAllowed = RouteSelector.compileAllowedRoutes(restricted, TrafficKind.RELEASE_ASSET, gateway)
            assertEquals(listOf("second_mirror"), onlyAllowed.map { it.id })
        }

    @Test
    @Suppress("LongMethod")
    fun repository_migrates_legacy_keys_preserves_custom_template_guards_last_release_route_and_filters_probes() =
        runBlocking {
            val tempDir = Files.createTempDirectory("route-repo-test").toFile()
            val dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val backend = BackendApiClient(MutableStateFlow(ProxyConfig.None), FakeTokenStore())
            val apiClient =
                object : MirrorApiClient(backend) {
                    override suspend fun fetchList(): Result<MirrorListResponse> = Result.failure(IllegalStateException("offline"))
                }
            val probedIds = mutableListOf<List<String>>()
            val probe =
                object : MirrorLatencyProbe {
                    override suspend fun probe(mirrors: List<MirrorConfig>): Map<String, Int> {
                        probedIds += mirrors.map { it.id }
                        return mirrors.associate { it.id to 50 }
                    }
                }
            val ksafe = KSafe(fileName = "route_repo", baseDir = tempDir)
            try {
                val dataStore =
                    PreferenceDataStoreFactory.create(
                        scope = dataStoreScope,
                        produceFile = { File(tempDir, "prefs.preferences_pb") },
                    )
                // Legacy KSafe state: Pinned gh_proxy_com + saved custom template.
                ksafe.safePut("mirror_preferred_id", "gh_proxy_com")
                ksafe.safePut("mirror_custom_template", "https://my.mirror.test/{url}")

                val repo =
                    MirrorRepositoryImpl(
                        ksafe = ksafe,
                        legacyDataStore = dataStore,
                        apiClient = apiClient,
                        latencyProbe = probe,
                        appScope = appScope,
                    )

                assertEquals(
                    MirrorPreference.PinnedSingle("gh_proxy_com"),
                    withTimeout(3_000L) { repo.observePreference().first() },
                )
                assertEquals(
                    "https://my.mirror.test/{url}",
                    withTimeout(3_000L) { repo.observeCustomTemplate().first() },
                )

                // Switching to DirectOnly must NOT erase custom template, and measureLatencies probes all effective mirrors.
                repo.setPreference(MirrorPreference.DirectOnly)
                assertEquals(
                    MirrorPreference.DirectOnly,
                    withTimeout(3_000L) { repo.observePreference().first { it == MirrorPreference.DirectOnly } },
                )
                assertEquals("https://my.mirror.test/{url}", repo.observeCustomTemplate().first())
                val _ = repo.measureLatencies(userInitiated = true).getOrThrow()
                assertTrue(MirrorConfig.DIRECT_ID in probedIds.last())
                assertTrue("gh_proxy_com" in probedIds.last())
                assertTrue(MirrorConfig.CUSTOM_ID in probedIds.last())

                // AutoPool measureLatencies ("Pick fastest") probes all effective mirrors so the user can pick the fastest.
                repo.setPreference(MirrorPreference.AutoPool(setOf("gh_proxy_com", MirrorConfig.CUSTOM_ID)))
                assertEquals(
                    MirrorPreference.AutoPool(setOf("gh_proxy_com", MirrorConfig.CUSTOM_ID)),
                    withTimeout(3_000L) {
                        repo.observePreference().first { it is MirrorPreference.AutoPool }
                    },
                )
                val _ = repo.measureLatencies(userInitiated = true).getOrThrow()
                assertTrue("gh_proxy_com" in probedIds.last())
                assertTrue(MirrorConfig.CUSTOM_ID in probedIds.last())
                assertTrue(MirrorConfig.DIRECT_ID in probedIds.last())

                // Attempting to remove the last RELEASE_ASSET route (keeping only RAW_FILE fastly_jsdelivr) must be rejected.
                repo.setPreference(MirrorPreference.AutoPool(setOf("fastly_jsdelivr")))
                assertEquals(
                    MirrorPreference.AutoPool(setOf("gh_proxy_com", MirrorConfig.CUSTOM_ID)),
                    repo.observePreference().first(),
                )
            } finally {
                appScope.cancel()
                dataStoreScope.cancel()
                backend.close()
                ksafe.close()
                tempDir.deleteRecursively()
            }
        }
}

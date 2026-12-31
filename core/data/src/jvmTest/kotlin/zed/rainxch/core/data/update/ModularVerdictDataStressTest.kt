package zed.rainxch.core.data.update

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import zed.rainxch.core.data.local.db.DatabaseTestFixtures.inMemoryDatabase
import zed.rainxch.core.data.network.BackendApiClient
import zed.rainxch.core.data.network.BackendException
import zed.rainxch.core.data.network.ForgejoClientRegistry
import zed.rainxch.core.data.network.createPlatformHttpClient
import zed.rainxch.core.data.repository.FakeDigestVerifier
import zed.rainxch.core.data.repository.FakePackageMonitor
import zed.rainxch.core.data.repository.GithubWindowResponse
import zed.rainxch.core.data.repository.NoopLogger
import zed.rainxch.core.data.repository.OFFLINE_PROXY
import zed.rainxch.core.data.repository.testApp
import zed.rainxch.core.data.repository.testAsset
import zed.rainxch.core.data.repository.testPackageInfo
import zed.rainxch.core.data.repository.testRelease
import zed.rainxch.core.data.repository.testRepository
import zed.rainxch.core.data.scheduling.ActiveCooldown
import zed.rainxch.core.data.scheduling.AdapterSignal
import zed.rainxch.core.data.scheduling.AuthFreezeLease
import zed.rainxch.core.data.scheduling.CredentialGenerationTracker
import zed.rainxch.core.data.scheduling.DefaultNetworkGateway
import zed.rainxch.core.data.scheduling.EgressCooldownSource
import zed.rainxch.core.data.scheduling.FakeHostTokenRepository
import zed.rainxch.core.data.scheduling.FakeMonotonicClock
import zed.rainxch.core.data.scheduling.FakeTokenStore
import zed.rainxch.core.data.scheduling.GatewayWindowFetcher
import zed.rainxch.core.data.scheduling.NetworkAttemptContext
import zed.rainxch.core.data.scheduling.NetworkEgress
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.data.scheduling.NetworkGatewayConfig
import zed.rainxch.core.data.scheduling.RepoWindowTarget
import zed.rainxch.core.data.scheduling.UpdateEgress
import zed.rainxch.core.data.scheduling.UpdateWindowFetcher
import zed.rainxch.core.data.scheduling.WindowFetchResult
import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.model.system.SystemArchitecture
import zed.rainxch.core.domain.model.update.UpdateAvailability
import zed.rainxch.core.domain.model.update.UpdateCheckResult
import zed.rainxch.core.domain.model.update.UpdateReason
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.RequestResidency
import zed.rainxch.core.domain.scheduling.SceneSlot
import zed.rainxch.core.domain.scheduling.SceneTicket
import zed.rainxch.core.domain.scheduling.TaskDemand
import zed.rainxch.core.domain.scheduling.TaskWaitReason
import zed.rainxch.core.domain.system.InstallOutcome
import zed.rainxch.core.domain.system.Installer
import zed.rainxch.core.domain.system.InstallerInfoExtractor
import zed.rainxch.core.domain.update.ObservationFetchOptions
import zed.rainxch.core.domain.update.ObservationFetchOutcome
import zed.rainxch.core.domain.update.RepoObservationTarget
import zed.rainxch.core.domain.update.SourceContractProfile
import zed.rainxch.core.domain.update.SourceKind
import zed.rainxch.core.domain.update.UpdateAdvisory
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ModularVerdictDataStressTest {
    @Test
    fun six_subpackages_same_repo_share_single_http_flight_and_respect_ttl() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val clock = FakeMonotonicClock()
                val calls = AtomicInteger(0)
                val gate = CompletableDeferred<Unit>()
                val fetcher =
                    object : UpdateWindowFetcher {
                        override suspend fun fetchRawWindowWithCallbacks(
                            target: RepoWindowTarget,
                            context: NetworkAttemptContext,
                            onHostSelected: (String) -> Unit,
                            onWait: (TaskWaitReason) -> Unit,
                            onGranted: () -> Unit,
                            beforeNetwork: suspend () -> Boolean,
                        ): WindowFetchResult {
                            calls.incrementAndGet()
                            gate.await()
                            return WindowFetchResult.Releases(
                                releases = listOf(testRelease(id = 10L, tag = "2.0.0", publishedAt = "2026-12-01T00:00:00Z")),
                                sourceKind = SourceKind.GITHUB_DIRECT,
                            )
                        }
                    }
                val ingress = SourceObservationIngress(fetcher, RecordingGateway(), clock, scope)
                val target = RepoObservationTarget(owner = "fongmi", repo = "tv")

                val jobs =
                    (1..6).map { idx ->
                        async {
                            val demand = if (idx == 6) TaskDemand.ForegroundNeeded else TaskDemand.NormalProgress
                            ingress.fetchWindow(target, ObservationFetchOptions(demand = demand))
                        }
                    }
                delay(50L)
                gate.complete(Unit)
                val results = jobs.awaitAll()
                assertEquals(6, results.count { it is ObservationFetchOutcome.Success })
                assertEquals(1, calls.get())

                clock.advanceMs(14_999L)
                assertIs<ObservationFetchOutcome.Success>(ingress.fetchWindow(target))
                assertEquals(1, calls.get())

                clock.advanceMs(1L)
                assertIs<ObservationFetchOutcome.Success>(ingress.fetchWindow(target))
                assertEquals(2, calls.get())

                assertIs<ObservationFetchOutcome.Success>(ingress.fetchWindow(target, ObservationFetchOptions(userInitiated = true)))
                assertEquals(3, calls.get())
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun cancelling_scene_bound_waiter_does_not_cancel_background_peer_and_all_cancel_aborts_flight() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val clock = FakeMonotonicClock()
                val gateway = RecordingGateway()
                val started = CompletableDeferred<Unit>()
                val releaseGate = CompletableDeferred<Unit>()
                val cancelled = AtomicBoolean(false)
                var capturedContext: NetworkAttemptContext? = null
                val fetcher =
                    object : UpdateWindowFetcher {
                        override suspend fun fetchRawWindowWithCallbacks(
                            target: RepoWindowTarget,
                            context: NetworkAttemptContext,
                            onHostSelected: (String) -> Unit,
                            onWait: (TaskWaitReason) -> Unit,
                            onGranted: () -> Unit,
                            beforeNetwork: suspend () -> Boolean,
                        ): WindowFetchResult {
                            capturedContext = context
                            started.complete(Unit)
                            try {
                                releaseGate.await()
                            } catch (e: CancellationException) {
                                cancelled.set(true)
                                throw e
                            }
                            return WindowFetchResult.Releases(
                                releases = listOf(testRelease(id = 1L, tag = "1.0.0", publishedAt = "2026-12-01T00:00:00Z")),
                            )
                        }
                    }
                val ingress = SourceObservationIngress(fetcher, gateway, clock, scope)
                val target = RepoObservationTarget(owner = "o", repo = "r")
                val scene = RequestResidency.SceneBound(SceneTicket(SceneSlot.DetailPane, "o/r"))
                val sceneJob = async { ingress.fetchWindow(target, ObservationFetchOptions(residency = scene)) }
                started.await()
                val bgJob =
                    async {
                        ingress.fetchWindow(
                            target,
                            ObservationFetchOptions(
                                demand = TaskDemand.ForegroundNeeded,
                                residency = RequestResidency.BackgroundResident,
                            ),
                        )
                    }
                delay(50L)
                assertTrue(gateway.reevaluations.get() >= 1)
                assertEquals(RequestResidency.BackgroundResident, capturedContext?.residencyProvider?.invoke())

                sceneJob.cancel()
                delay(50L)
                assertFalse(cancelled.get(), "cancelling SceneBound waiter must not kill BackgroundResident peer")

                releaseGate.complete(Unit)
                assertIs<ObservationFetchOutcome.Success>(bgJob.await())

                val started2 = CompletableDeferred<Unit>()
                val cancelled2 = AtomicBoolean(false)
                val neverDone = CompletableDeferred<Unit>()
                val fetcher2 =
                    object : UpdateWindowFetcher {
                        override suspend fun fetchRawWindowWithCallbacks(
                            target: RepoWindowTarget,
                            context: NetworkAttemptContext,
                            onHostSelected: (String) -> Unit,
                            onWait: (TaskWaitReason) -> Unit,
                            onGranted: () -> Unit,
                            beforeNetwork: suspend () -> Boolean,
                        ): WindowFetchResult {
                            started2.complete(Unit)
                            try {
                                neverDone.await()
                            } catch (e: CancellationException) {
                                cancelled2.set(true)
                                throw e
                            }
                            return WindowFetchResult.CheckDisabled
                        }
                    }
                val ingress2 = SourceObservationIngress(fetcher2, gateway, clock, scope)
                val solo = async { ingress2.fetchWindow(target, ObservationFetchOptions(residency = scene)) }
                started2.await()
                solo.cancel()
                delay(50L)
                assertTrue(cancelled2.get(), "flight must cancel once last waiter detaches")
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun anonymous_browse_and_update_check_flights_do_not_share_key_or_cache() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val calls = AtomicInteger(0)
                val fetcher =
                    object : UpdateWindowFetcher {
                        override suspend fun fetchRawWindowWithCallbacks(
                            target: RepoWindowTarget,
                            context: NetworkAttemptContext,
                            onHostSelected: (String) -> Unit,
                            onWait: (TaskWaitReason) -> Unit,
                            onGranted: () -> Unit,
                            beforeNetwork: suspend () -> Boolean,
                        ): WindowFetchResult {
                            calls.incrementAndGet()
                            return WindowFetchResult.Releases(
                                releases = listOf(testRelease(id = 1L, tag = "1.0.0", publishedAt = "2026-12-01T00:00:00Z")),
                            )
                        }
                    }
                val ingress = SourceObservationIngress(fetcher, RecordingGateway(), FakeMonotonicClock(), scope)
                assertIs<ObservationFetchOutcome.Success>(
                    ingress.fetchWindow(RepoObservationTarget(owner = "o", repo = "r", allowAnonGithubDirect = true)),
                )
                assertIs<ObservationFetchOutcome.Success>(
                    ingress.fetchWindow(RepoObservationTarget(owner = "o", repo = "r", allowAnonGithubDirect = false)),
                )
                assertEquals(2, calls.get())

                val authedGateway = RecordingGateway(githubGroup = "github-core:u_1")
                val authedIngress = SourceObservationIngress(fetcher, authedGateway, FakeMonotonicClock(), scope)
                assertIs<ObservationFetchOutcome.Success>(
                    authedIngress.fetchWindow(RepoObservationTarget(owner = "o", repo = "r", allowAnonGithubDirect = true)),
                )
                assertIs<ObservationFetchOutcome.Success>(
                    authedIngress.fetchWindow(RepoObservationTarget(owner = "o", repo = "r", allowAnonGithubDirect = false)),
                )
                assertEquals(3, calls.get(), "signed-in UpdateCheck and Browse must share one flight and TTL cache")
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun anonymous_update_check_falls_back_to_github_while_browse_is_denied_and_isolated() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val clock = FakeMonotonicClock()
            val githubClient = createPlatformHttpClient(OFFLINE_PROXY)
            try {
                val cooldownSource =
                    object : EgressCooldownSource {
                        override fun activeCooldownFor(
                            egress: NetworkEgress,
                            nowMonotonicMs: Long,
                        ): ActiveCooldown? = null
                    }
                val gateway = DefaultNetworkGateway(cooldownSource = cooldownSource, monotonicClock = clock, scope = scope)
                val tokenStore = FakeTokenStore(initialToken = null)
                val tracker = CredentialGenerationTracker(tokenStore, FakeHostTokenRepository())
                val githubCalls = AtomicInteger(0)
                val fetcher =
                    GatewayWindowFetcher(
                        backendApiClient = BackendApiClient(MutableStateFlow(OFFLINE_PROXY), tokenStore),
                        githubClient = { githubClient },
                        forgejoClientRegistry = ForgejoClientRegistry(MutableStateFlow(OFFLINE_PROXY), FakeHostTokenRepository()),
                        gateway = gateway,
                        updateEgress = UpdateEgress(tracker),
                        logger = NoopLogger,
                        backendFetch = { Result.failure(BackendException(503)) },
                        githubFetch = {
                            githubCalls.incrementAndGet()
                            GithubWindowResponse.Success(
                                listOf(testRelease(id = 11L, tag = "1.0.0", publishedAt = "2026-12-01T00:00:00Z")),
                            )
                        },
                    )
                val ingress = SourceObservationIngress(fetcher, gateway, clock, scope)
                val browseTarget = RepoObservationTarget(owner = "o", repo = "r", allowAnonGithubDirect = false)
                val updateTarget = RepoObservationTarget(owner = "o", repo = "r", allowAnonGithubDirect = true)

                val browseDenied = assertIs<ObservationFetchOutcome.Failed>(ingress.fetchWindow(browseTarget))
                assertEquals(FailureCode.AuthRequired, browseDenied.failure.code)
                assertEquals(0, githubCalls.get())

                val updateFallback = assertIs<ObservationFetchOutcome.Success>(ingress.fetchWindow(updateTarget))
                assertEquals(1, updateFallback.batch.releases.size)
                assertEquals(1, githubCalls.get())

                val browseStillIsolated = assertIs<ObservationFetchOutcome.Failed>(ingress.fetchWindow(browseTarget))
                assertEquals(FailureCode.AuthRequired, browseStillIsolated.failure.code)
                assertEquals(1, githubCalls.get())
            } finally {
                githubClient.close()
                scope.cancel()
            }
        }

    @Test
    fun all_four_policy_writes_keep_the_known_update_and_last_checked_at_and_overwrite_clears_advisory() =
        runBlocking {
            val db = inMemoryDatabase()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val store = UpdateStore(db)
                val baseCheckedAt = 123_456L
                val advisoryJson =
                    UpdateCheckMetadataCodec.encode(
                        UpdateCheckResult(UpdateAvailability.UpToDate, UpdateReason.UP_TO_DATE, UpdateAdvisory.LOCAL_AHEAD_OF_REMOTE),
                    )

                suspend fun seedApp() {
                    db.installedAppDao.insertApp(
                        testApp().copy(
                            latestVersion = "2.0.0",
                            latestReleaseId = 200L,
                            latestAssetId = 2000L,
                            isUpdateAvailable = true,
                            lastCheckedAt = baseCheckedAt,
                            updateCheckMetadataJson = advisoryJson,
                        ),
                    )
                }

                val ops: List<suspend () -> Boolean> =
                    listOf(
                        { store.setIncludePreReleases("com.example.app", true) },
                        { store.setAssetFilter("com.example.app", ".*arm64.*", false) },
                        { store.setPreferredVariant("com.example.app", "universal", "universal", null, 0, 2) },
                        { store.setDetectAssetRebuildsInRelease("com.example.app", false) },
                    )
                for ((idx, op) in ops.withIndex()) {
                    seedApp()
                    assertTrue(op(), "policy op #$idx should report changed")
                    val row = assertNotNull(db.installedAppDao.getAppByPackage("com.example.app"))
                    assertEquals(baseCheckedAt, row.lastCheckedAt, "policy op #$idx must not mutate lastCheckedAt")
                    assertEquals("2.0.0", row.latestVersion)
                    assertEquals(200L, row.latestReleaseId)
                    assertEquals(2000L, row.latestAssetId)
                    assertEquals(advisoryJson, row.updateCheckMetadataJson)
                    assertTrue(row.isUpdateAvailable)
                }

                seedApp()
                db.installedAppDao.updateInstalledVersion("com.example.app", "3.0.0", "3.0.0", 300L, false)
                assertNull(assertNotNull(db.installedAppDao.getAppByPackage("com.example.app")).updateCheckMetadataJson)
            } finally {
                db.close()
            }
        }

    @Test
    fun claiming_universal_variant_on_older_release_renarrows_latest_match_in_one_cas_commit() =
        runBlocking {
            val db = inMemoryDatabase()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val store = UpdateStore(db)
                val app = testApp(installed = "1.0.0", installedCode = 100L)
                db.installedAppDao.insertApp(app)
                val universalDigest = "sha256:ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
                val probe =
                    LocalProbePort(
                        packageMonitor = FakePackageMonitor(testPackageInfo().copy(apkSizeBytes = 3072L)),
                        digestVerifier = FakeDigestVerifier(universalDigest),
                    )
                val gateway = UpdateGateway(probe, PreferFirstApkInstaller, store, NoopLogger)
                val ingress = SourceObservationIngress(disabledFetcher(), null, FakeMonotonicClock(), scope)
                val batch =
                    assertNotNull(
                        ingress.admitMemoryReleases(
                            universalClaimReleases(universalDigest),
                            SourceContractProfile.githubDirect(),
                            10L,
                        ),
                    )
                val snap = assertNotNull(store.snapshot(app.packageName))
                val result = gateway.check(snap, batch, recordUnmatched = true, operationId = "op-claim-renarrow")

                assertEquals(UpdateAvailability.UpdateAvailable, result.availability)
                val row = assertNotNull(db.installedAppDao.getAppByPackage(app.packageName))
                assertEquals(100L, row.installedReleaseId)
                assertEquals(1002L, row.installedAssetId)
                assertEquals("universal", row.preferredAssetVariant)
                assertEquals(200L, row.latestReleaseId)
                assertEquals("app-2.0.0-universal.apk", row.latestAssetName)
                assertEquals(1L, db.updateFenceDao.revisionOf(app.packageName))
            } finally {
                scope.cancel()
                db.close()
            }
        }

    @Test
    fun claiming_rolling_nightly_slot_backfills_asset_effective_time_and_pipe_tokens() =
        runBlocking {
            val db = inMemoryDatabase()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val store = UpdateStore(db)
                val app = testApp(installed = "1.0.0", installedCode = 100L).copy(includePreReleases = true)
                db.installedAppDao.insertApp(app)
                val fossDigest = "sha256:ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
                val probe =
                    LocalProbePort(
                        packageMonitor = FakePackageMonitor(testPackageInfo().copy(apkSizeBytes = 3072L)),
                        digestVerifier = FakeDigestVerifier(fossDigest),
                    )
                val gateway = UpdateGateway(probe, PreferFirstApkInstaller, store, NoopLogger)
                val ingress = SourceObservationIngress(disabledFetcher(), null, FakeMonotonicClock(), scope)
                val assetUpdatedAt = "2026-12-20T12:00:00Z"
                val releases =
                    listOf(
                        testRelease(
                            id = 300L,
                            tag = "nightly",
                            publishedAt = "2024-01-01T00:00:00Z",
                            assets =
                                listOf(
                                    testAsset(id = 3001L, tag = "nightly", name = "app-nightly-arm64-play.apk", size = 2048L)
                                        .copy(updatedAt = assetUpdatedAt),
                                    testAsset(
                                        id = 3002L,
                                        tag = "nightly",
                                        name = "app-nightly-universal-foss.apk",
                                        digest = fossDigest,
                                        size = 3072L,
                                    ).copy(updatedAt = assetUpdatedAt),
                                ),
                        ),
                    )
                val batch =
                    assertNotNull(
                        ingress.admitMemoryReleases(releases, SourceContractProfile.githubDirect(), 10L),
                    )
                val snap = assertNotNull(store.snapshot(app.packageName))
                val result = gateway.check(snap, batch, recordUnmatched = true, operationId = "op-nightly-claim")

                assertEquals(UpdateAvailability.UpToDate, result.availability)
                val row = assertNotNull(db.installedAppDao.getAppByPackage(app.packageName))
                assertEquals(300L, row.installedReleaseId)
                assertEquals(3002L, row.installedAssetId)
                assertEquals(assetUpdatedAt, row.installedReleasePublishedAt)
                assertEquals("foss|nightly|universal", row.preferredAssetTokens)
                assertEquals("app-nightly-universal-foss.apk", row.latestAssetName)

                val snap2 = assertNotNull(store.snapshot(app.packageName))
                val secondResult = gateway.check(snap2, batch, recordUnmatched = true, operationId = "op-nightly-second")
                assertEquals(UpdateAvailability.UpToDate, secondResult.availability)
                val row2 = assertNotNull(db.installedAppDao.getAppByPackage(app.packageName))
                assertEquals(assetUpdatedAt, row2.installedReleasePublishedAt)
            } finally {
                scope.cancel()
                db.close()
            }
        }

    @Test
    fun stale_backend_window_without_stable_or_missing_timestamp_keeps_known_update() =
        runBlocking {
            val db = inMemoryDatabase()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val store = UpdateStore(db)
                val knownUpdate = knownMorpheUpdateApp()
                db.installedAppDao.insertApp(knownUpdate)
                val gateway =
                    UpdateGateway(
                        LocalProbePort(FakePackageMonitor(testPackageInfo()), FakeDigestVerifier(null)),
                        PreferFirstApkInstaller,
                        store,
                        NoopLogger,
                        nowMs = { MORPHE_TEST_NOW_MS },
                    )
                val ingress = SourceObservationIngress(disabledFetcher(), null, FakeMonotonicClock(), scope)

                val staleDevBatch =
                    assertNotNull(
                        ingress.admitMemoryReleases(
                            listOf(
                                testRelease(
                                    id = 2115L,
                                    tag = "v2.12.0-dev.6",
                                    publishedAt = "2026-12-18T00:00:00Z",
                                    isPrerelease = true,
                                    assets = listOf(testAsset(id = 21151L, tag = "v2.12.0-dev.6", name = "app-dev.apk")),
                                ),
                            ),
                            SourceContractProfile.komiBackend(),
                            10L,
                        ),
                    )
                val staleRes = gateway.check(assertNotNull(store.snapshot(knownUpdate.packageName)), staleDevBatch, true, "op-1381-null")
                assertEquals(UpdateAvailability.UpdateAvailable, staleRes.availability)
                assertTrue(assertNotNull(db.installedAppDao.getAppByPackage(knownUpdate.packageName)).isUpdateAvailable)

                db.installedAppDao.insertApp(knownUpdate.copy(latestReleasePublishedAt = null))
                val olderStableBatch =
                    assertNotNull(
                        ingress.admitMemoryReleases(
                            listOf(
                                testRelease(
                                    id = 2110L,
                                    tag = "v2.11.0",
                                    publishedAt = "2026-12-10T00:00:00Z",
                                    assets = listOf(testAsset(id = 21101L, tag = "v2.11.0", name = "app-2.11.0.apk")),
                                ),
                            ),
                            SourceContractProfile.komiBackend(),
                            11L,
                        ),
                    )
                val noTsRes = gateway.check(assertNotNull(store.snapshot(knownUpdate.packageName)), olderStableBatch, true, "op-1381-nots")
                assertEquals(UpdateAvailability.UpdateAvailable, noTsRes.availability)
            } finally {
                scope.cancel()
                db.close()
            }
        }

    @Test
    fun authoritative_manual_github_refresh_allows_retraction_to_clear_known_update() =
        runBlocking {
            val db = inMemoryDatabase()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val store = UpdateStore(db)
                val knownUpdate = knownMorpheUpdateApp()
                db.installedAppDao.insertApp(knownUpdate)
                val gateway =
                    UpdateGateway(
                        LocalProbePort(FakePackageMonitor(testPackageInfo()), FakeDigestVerifier(null)),
                        PreferFirstApkInstaller,
                        store,
                        NoopLogger,
                        nowMs = { MORPHE_TEST_NOW_MS },
                    )
                val ingress = SourceObservationIngress(disabledFetcher(), null, FakeMonotonicClock(), scope)
                val githubRetractedBatch =
                    assertNotNull(
                        ingress.admitMemoryReleases(
                            listOf(
                                testRelease(
                                    id = 2110L,
                                    tag = "v2.11.0",
                                    publishedAt = "2026-12-10T00:00:00Z",
                                    assets = listOf(testAsset(id = 21101L, tag = "v2.11.0", name = "app-2.11.0.apk")),
                                ),
                            ),
                            SourceContractProfile.githubDirect(),
                            12L,
                        ),
                    )
                val manualRes =
                    gateway.check(
                        snapshot = assertNotNull(store.snapshot(knownUpdate.packageName)),
                        batch = githubRetractedBatch,
                        recordUnmatched = true,
                        operationId = "op-1381-manual",
                        userInitiated = true,
                    )
                assertEquals(UpdateAvailability.UpToDate, manualRes.availability)
                assertEquals(false, assertNotNull(db.installedAppDao.getAppByPackage(knownUpdate.packageName)).isUpdateAvailable)
            } finally {
                scope.cancel()
                db.close()
            }
        }

    private fun knownMorpheUpdateApp() =
        testApp(installed = "2.11.0", installedCode = 211L).copy(
            latestVersion = "v2.12.0",
            latestReleaseId = 2120L,
            latestReleasePublishedAt = "2026-12-20T00:00:00Z",
            isUpdateAvailable = true,
            includePreReleases = false,
        )

    @Test
    fun update_lists_exclude_disabled_and_pending_install_apps_and_fingerprint_confidence_blocks_owner_collision() =
        runBlocking {
            val db = inMemoryDatabase()
            try {
                val repo = testRepository(db)
                db.installedAppDao.insertApp(testApp(packageName = "com.active.update").copy(isUpdateAvailable = true))
                db.installedAppDao.insertApp(
                    testApp(packageName = "com.disabled.update").copy(isUpdateAvailable = true, updateCheckEnabled = false),
                )
                db.installedAppDao.insertApp(
                    testApp(packageName = "com.pending.update").copy(
                        isUpdateAvailable = true,
                        isPendingInstall = true,
                        latestVersion = "2.0.0",
                        pendingInstallVersion = "2.0.0",
                    ),
                )
                db.installedAppDao.insertApp(
                    testApp(packageName = "com.pending.placeholder", installed = "").copy(
                        isUpdateAvailable = true,
                        isPendingInstall = true,
                        latestVersion = "2.1.0",
                        pendingInstallVersion = "2.0.0",
                    ),
                )
                assertEquals(
                    listOf("com.active.update"),
                    repo
                        .getAppsWithUpdates()
                        .first()
                        .map { it.packageName },
                )
                assertEquals(1, repo.getUpdateCount().first())

                db.installedAppDao.insertApp(
                    testApp(packageName = "com.pending.update").copy(
                        isUpdateAvailable = true,
                        isPendingInstall = true,
                        latestVersion = "2.1.0",
                        pendingInstallVersion = "2.0.0",
                    ),
                )
                assertEquals(
                    setOf("com.active.update", "com.pending.update"),
                    repo
                        .getAppsWithUpdates()
                        .first()
                        .map { it.packageName }
                        .toSet(),
                )
                assertEquals(2, repo.getUpdateCount().first())

                val obtainX =
                    zed.rainxch.core.domain.system.ExternalAppCandidate(
                        packageName = "dev.bikram.obtainx",
                        appLabel = "ObtainX",
                        versionName = "1.0.0",
                        versionCode = 1L,
                        signingFingerprint = "AA:BB",
                        installerKind = zed.rainxch.core.domain.system.InstallerKind.UNKNOWN,
                        manifestHint = null,
                        firstSeenAt = 1L,
                    )
                val filePipe = obtainX.copy(packageName = "dev.bikram.filepipe.gh", appLabel = "FilePipe")
                assertEquals(
                    0.65,
                    zed.rainxch.core.data.repository
                        .resolveFingerprintConfidence(obtainX, "FilePipe"),
                )
                assertEquals(
                    0.92,
                    zed.rainxch.core.data.repository
                        .resolveFingerprintConfidence(filePipe, "FilePipe"),
                )
                assertEquals(
                    0.65,
                    zed.rainxch.core.data.repository
                        .resolveFingerprintConfidence(obtainX, "Android-App"),
                )
            } finally {
                db.close()
            }
        }

    private fun universalClaimReleases(universalDigest: String) =
        listOf(
            testRelease(
                id = 200L,
                tag = "2.0.0",
                publishedAt = "2026-12-20T00:00:00Z",
                assets =
                    listOf(
                        testAsset(id = 2001L, tag = "2.0.0", name = "app-2.0.0-arm64-v8a.apk", size = 2048L),
                        testAsset(id = 2002L, tag = "2.0.0", name = "app-2.0.0-universal.apk", size = 4096L),
                    ),
            ),
            testRelease(
                id = 100L,
                tag = "1.0.0",
                publishedAt = "2026-11-01T00:00:00Z",
                assets =
                    listOf(
                        testAsset(id = 1001L, tag = "1.0.0", name = "app-1.0.0-arm64-v8a.apk", size = 2048L),
                        testAsset(
                            id = 1002L,
                            tag = "1.0.0",
                            name = "app-1.0.0-universal.apk",
                            digest = universalDigest,
                            size = 3072L,
                        ),
                    ),
            ),
        )

    private fun disabledFetcher(): UpdateWindowFetcher =
        object : UpdateWindowFetcher {
            override suspend fun fetchRawWindowWithCallbacks(
                target: RepoWindowTarget,
                context: NetworkAttemptContext,
                onHostSelected: (String) -> Unit,
                onWait: (TaskWaitReason) -> Unit,
                onGranted: () -> Unit,
                beforeNetwork: suspend () -> Boolean,
            ): WindowFetchResult = WindowFetchResult.CheckDisabled
        }

    private fun assertFalse(
        condition: Boolean,
        message: String,
    ) {
        assertEquals(false, condition, message)
    }

    private class RecordingGateway(
        private val githubGroup: String = "github-core:anon",
    ) : NetworkGateway {
        val reevaluations = AtomicInteger(0)
        override val config = NetworkGatewayConfig()
        override val availabilitySignals = MutableSharedFlow<Unit>()
        override val statusFlow =
            MutableStateFlow(
                zed.rainxch.core.domain.scheduling
                    .GatewayUiStatus(),
            )
        override val networkGeneration = 0L

        override fun githubCredentialGroup(): String = githubGroup

        override suspend fun admit(
            egress: NetworkEgress,
            context: NetworkAttemptContext,
        ): NetworkGateway.Admission = NetworkGateway.Admission.Grant(NetworkGateway.Lease(1L))

        override suspend fun release(lease: NetworkGateway.Lease) = Unit

        override suspend fun reportSignal(
            egress: NetworkEgress,
            signal: AdapterSignal,
            context: NetworkAttemptContext?,
        ) = Unit

        override suspend fun reevaluateWaiters() {
            reevaluations.incrementAndGet()
        }

        override suspend fun acquireAuthFreeze(
            scope: AuthFreezeLease.Scope,
            timeoutMs: Long,
        ): AuthFreezeLease = throw UnsupportedOperationException()

        override suspend fun onNetworkGenerationChanged() = Unit

        override suspend fun resetSoftState() = Unit

        override suspend fun updateConfig(config: NetworkGatewayConfig): Boolean = true
    }

    private object PreferFirstApkInstaller : Installer {
        override suspend fun isSupported(extOrMime: String): Boolean = true

        override suspend fun ensurePermissionsOrThrow(extOrMime: String) = Unit

        override suspend fun install(
            filePath: String,
            extOrMime: String,
            allowUserActionPrompt: Boolean,
        ): InstallOutcome = InstallOutcome.COMPLETED

        override fun uninstall(packageName: String) = Unit

        override fun isAssetInstallable(assetName: String): Boolean = assetName.endsWith(".apk", ignoreCase = true)

        override fun choosePrimaryAsset(assets: List<GithubAsset>): GithubAsset? = assets.firstOrNull()

        override fun detectSystemArchitecture(): SystemArchitecture = SystemArchitecture.AARCH64

        override fun isObtainiumInstalled(): Boolean = false

        override fun openInObtainium(
            repoUrl: String,
            onOpenInstaller: () -> Unit,
        ) = Unit

        override fun isAppManagerInstalled(): Boolean = false

        override fun openInAppManager(
            filePath: String,
            onOpenInstaller: () -> Unit,
        ) = Unit

        override fun getApkInfoExtractor(): InstallerInfoExtractor =
            object : InstallerInfoExtractor {
                override suspend fun extractPackageInfo(filePath: String) = null
            }

        override fun openApp(packageName: String): Boolean = false

        override fun openWithExternalInstaller(filePath: String) = Unit
    }
}

private const val MORPHE_TEST_NOW_MS = 1_797_746_400_000L

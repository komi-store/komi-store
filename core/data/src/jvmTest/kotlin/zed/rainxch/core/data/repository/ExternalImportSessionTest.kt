package zed.rainxch.core.data.repository

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import eu.anifantakis.lib.ksafe.KSafe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.data.dto.ExternalMatchRequest
import zed.rainxch.core.data.dto.ExternalMatchResponse
import zed.rainxch.core.data.local.db.DatabaseTestFixtures
import zed.rainxch.core.data.local.db.entities.SigningFingerprintEntity
import zed.rainxch.core.data.network.BackendApiClient
import zed.rainxch.core.data.network.ExternalMatchApi
import zed.rainxch.core.data.network.ForgejoClientRegistry
import zed.rainxch.core.data.network.GatewayRefusedException
import zed.rainxch.core.data.scheduling.FakeHostTokenRepository
import zed.rainxch.core.data.scheduling.FakeMonotonicClock
import zed.rainxch.core.data.scheduling.FakeTokenStore
import zed.rainxch.core.data.scheduling.NetworkAttemptContext
import zed.rainxch.core.data.scheduling.NetworkEgress
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.data.scheduling.NetworkSource
import zed.rainxch.core.data.scheduling.NetworkTrafficClass
import zed.rainxch.core.data.scheduling.RecordingDiagnosticReporter
import zed.rainxch.core.data.scheduling.createInMemoryNetworkGateway
import zed.rainxch.core.domain.model.installation.ManifestHint
import zed.rainxch.core.domain.model.installation.ManifestHintSource
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.repository.ExternalMatchSessionStatus
import zed.rainxch.core.domain.repository.StarredRepository
import zed.rainxch.core.domain.repository.TweaksRepository
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.SchedulingFallbackEvent
import zed.rainxch.core.domain.scheduling.TaskDemand
import zed.rainxch.core.domain.scheduling.UserRetry
import zed.rainxch.core.domain.system.ExternalAppCandidate
import zed.rainxch.core.domain.system.ExternalAppScanner
import zed.rainxch.core.domain.system.ExternalLinkState
import zed.rainxch.core.domain.system.InstallerKind
import zed.rainxch.core.domain.system.RepoMatchResult
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ExternalImportSessionTest {
    @Test
    @Suppress("LongMethod")
    fun forgejo_search_failure_parks_until_network_generation_changes() =
        runBlocking {
            val reporter = RecordingDiagnosticReporter()
            val env = fixture(reporter = reporter, customForgeHosts = setOf("custom.forgejo.invalid"))
            try {
                val session = async { env.repository.startMatchSession(candidates(3, withHints = false)) }
                withTimeout(5_000L) {
                    env.repository.matchSession.first {
                        it.status == ExternalMatchSessionStatus.WAITING_FOR_NETWORK
                    }
                }
                withTimeout(2_000L) {
                    while (
                        reporter.events
                            .filterIsInstance<SchedulingFallbackEvent>()
                            .none { it.fallbackKind == "ExternalMatchParked" }
                    ) {
                        delay(5L)
                    }
                }
                val parked =
                    reporter.events
                        .filterIsInstance<SchedulingFallbackEvent>()
                        .first { it.fallbackKind == "ExternalMatchParked" }
                assertEquals(FailureCode.NetworkUnreachable.wireName, parked.detailCode)

                val mediaEgress =
                    NetworkEgress(
                        host = "media-resume.example",
                        credentialGroup = "media:media-resume.example",
                        trafficClass = NetworkTrafficClass.MediaProbe,
                        source = NetworkSource.Browse,
                        sourceKey = "media:media-resume.example",
                    )
                val mediaContext =
                    NetworkAttemptContext(
                        operationId = "media-resume",
                        owner = "tests",
                        demand = TaskDemand.NormalProgress,
                    )
                val grant = assertIs<NetworkGateway.Admission.Grant>(env.gateway.admit(mediaEgress, mediaContext))
                env.gateway.release(grant.lease)
                delay(200L)
                assertTrue(
                    reporter.events
                        .filterIsInstance<SchedulingFallbackEvent>()
                        .none { it.fallbackKind == "ExternalMatchResumed" },
                    "an unrelated availability signal must not wake a cap-blocked Forgejo session",
                )
                assertEquals(
                    ExternalMatchSessionStatus.WAITING_FOR_NETWORK,
                    env.repository.matchSession.value.status,
                )

                env.gateway.notifyNetworkChanged("proxyChanged")
                withTimeout(3_000L) {
                    while (
                        reporter.events
                            .filterIsInstance<SchedulingFallbackEvent>()
                            .none { it.fallbackKind == "ExternalMatchResumed" }
                    ) {
                        delay(5L)
                    }
                }
                val resumed =
                    reporter.events
                        .filterIsInstance<SchedulingFallbackEvent>()
                        .first { it.fallbackKind == "ExternalMatchResumed" }
                assertEquals("availability", resumed.detailCode)
            } finally {
                env.repository.closeMatchSession()
                env.close()
            }
        }

    @Test
    fun default_forgejo_slow_failures_are_skipped_when_backend_batches_completed() =
        runBlocking {
            val env = fixture()
            try {
                val results =
                    withTimeout(8_000L) {
                        env.repository.startMatchSession(candidates(3, withHints = false))
                    }
                assertEquals(3, results.size)
                assertEquals(ExternalMatchSessionStatus.COMPLETED, env.repository.matchSession.value.status)
            } finally {
                env.close()
            }
        }

    @Test
    fun single_package_rescan_merges_into_a_running_session_without_replacing_it() =
        runBlocking {
            val sessionCandidates = candidates(30)
            val env = fixture(singleCandidate = sessionCandidates.first())
            try {
                var calls = 0
                env.api.handler = { request ->
                    calls += 1
                    if (request.candidates.size == 1) {
                        Result.success(successResponse(request))
                    } else if (calls == 2) {
                        Result.failure(GatewayRefusedException(FailureCode.NetworkUnreachable))
                    } else {
                        Result.success(successResponse(request))
                    }
                }
                val session = async { env.repository.startMatchSession(sessionCandidates) }
                withTimeout(3_000L) {
                    env.repository.matchSession.first {
                        it.status == ExternalMatchSessionStatus.WAITING_FOR_NETWORK
                    }
                }
                val before = env.repository.matchSession.value
                assertEquals(ExternalMatchSessionStatus.WAITING_FOR_NETWORK, before.status)

                val rescanned =
                    withTimeout(3_000L) {
                        env.repository.rescanSinglePackage("com.example.match0")
                    }
                assertEquals("com.example.match0", rescanned?.packageName)
                val during = env.repository.matchSession.value
                assertEquals(before.sessionId, during.sessionId)
                assertEquals(before.candidates, during.candidates)
                assertEquals(ExternalMatchSessionStatus.WAITING_FOR_NETWORK, during.status)
                assertTrue(during.results.any { it.packageName == "com.example.match0" })

                env.repository.retryMatchSession()
                val finalResults = withTimeout(5_000L) { session.await() }
                assertEquals(30, finalResults.size)
                assertEquals(30, env.repository.matchSession.value.results.size)
            } finally {
                env.close()
            }
        }

    @Test
    fun park_and_auto_resume_emit_external_match_diagnostics() =
        runBlocking {
            val reporter = RecordingDiagnosticReporter()
            val env = fixture(reporter = reporter)
            try {
                val candidates = candidates(30)
                var calls = 0
                env.api.handler = { request ->
                    calls += 1
                    if (calls == 2) {
                        Result.failure(GatewayRefusedException(FailureCode.NetworkUnreachable))
                    } else {
                        Result.success(successResponse(request))
                    }
                }
                val session = async { env.repository.startMatchSession(candidates) }
                withTimeout(3_000L) {
                    env.repository.matchSession.first {
                        it.status == ExternalMatchSessionStatus.WAITING_FOR_NETWORK
                    }
                }

                env.gateway.notifyNetworkChanged("proxyChanged")
                withTimeout(3_000L) { session.await() }

                val kinds =
                    reporter.events
                        .filterIsInstance<SchedulingFallbackEvent>()
                        .map { it.fallbackKind }
                        .filter { it == "ExternalMatchParked" || it == "ExternalMatchResumed" }
                assertEquals(listOf("ExternalMatchParked", "ExternalMatchResumed"), kinds)
                val events = reporter.events.filterIsInstance<SchedulingFallbackEvent>()
                assertEquals("external-import-match", events.first { it.fallbackKind == "ExternalMatchParked" }.stage)
                assertEquals(
                    "availability",
                    events.first { it.fallbackKind == "ExternalMatchResumed" }.detailCode,
                )
            } finally {
                env.close()
            }
        }

    @Test
    fun aRetryableBatchFailureParksWithCachedBatchesAndAutoResumesOnlyTheUnfinishedBatch() =
        runBlocking {
            val env = fixture()
            try {
                val candidates = candidates(30)
                val firstBatchCalls = mutableSetOf<String>()
                var calls = 0
                env.api.handler = { request ->
                    calls += 1
                    if (calls == 2) {
                        Result.failure(GatewayRefusedException(FailureCode.NetworkUnreachable))
                    } else {
                        if (calls == 1) request.candidates.forEach { firstBatchCalls += it.packageName }
                        Result.success(successResponse(request))
                    }
                }
                val session = async { env.repository.startMatchSession(candidates) }
                val waiting =
                    withTimeout(3_000L) {
                        env.repository.matchSession.first { it.status == ExternalMatchSessionStatus.WAITING_FOR_NETWORK }
                    }

                assertEquals(30, waiting.candidates.size, "parking must keep the original candidate list")
                assertEquals(5, waiting.pendingPackageNames.size, "only the failed backend batch stays pending")
                assertEquals(25, waiting.results.size, "successful batch results must stay cached")
                assertEquals(2, env.api.requests.size)

                env.gateway.notifyNetworkChanged("network-recovered")
                val results = withTimeout(3_000L) { session.await() }

                assertEquals(30, results.size)
                assertEquals(3, calls, "resume must request only the unfinished batch")
                val resumed =
                    env.api.requests
                        .last()
                        .candidates
                        .map { it.packageName }
                        .toSet()
                assertTrue(firstBatchCalls.none { it in resumed }, "the completed batch must not be requested again")
                assertEquals(ExternalMatchSessionStatus.COMPLETED, env.repository.matchSession.value.status)
            } finally {
                env.close()
            }
        }

    @Test
    fun uiRetryResumesFromTheRemainingBatch() =
        runBlocking {
            val env = fixture()
            try {
                val candidates = candidates(30)
                var calls = 0
                val retries = mutableListOf<Boolean>()
                env.api.handler = { request ->
                    calls += 1
                    retries += currentCoroutineContext()[UserRetry] != null
                    if (calls == 2) {
                        Result.failure(GatewayRefusedException(FailureCode.NetworkUnreachable))
                    } else {
                        Result.success(successResponse(request))
                    }
                }
                val session = async { env.repository.startMatchSession(candidates) }
                withTimeout(3_000L) {
                    env.repository.matchSession.first {
                        it.status == ExternalMatchSessionStatus.WAITING_FOR_NETWORK
                    }
                }

                env.repository.retryMatchSession()

                assertEquals(30, withTimeout(3_000L) { session.await() }.size)
                assertEquals(3, calls)
                assertEquals(listOf(false, false, true), retries)
            } finally {
                env.close()
            }
        }

    @Test
    fun closingTheImportFlowSettlesTheParkedSessionWithItsPartialResults() =
        runBlocking {
            val env = fixture()
            try {
                val candidates = candidates(30)
                var calls = 0
                env.api.handler = { request ->
                    calls += 1
                    if (calls == 2) {
                        Result.failure(GatewayRefusedException(FailureCode.NetworkUnreachable))
                    } else {
                        Result.success(successResponse(request))
                    }
                }
                val session = async { env.repository.startMatchSession(candidates) }
                withTimeout(3_000L) {
                    env.repository.matchSession.first {
                        it.status == ExternalMatchSessionStatus.WAITING_FOR_NETWORK
                    }
                }

                env.repository.closeMatchSession()

                val partial = withTimeout(3_000L) { session.await() }
                assertEquals(25, partial.size)
                assertEquals(ExternalMatchSessionStatus.CLOSED, env.repository.matchSession.value.status)
                assertEquals(2, calls, "closing must not issue another network request")
            } finally {
                env.close()
            }
        }

    @Test
    fun a_key_match_that_shares_the_app_name_still_asks_first() =
        runBlocking {
            val candidate =
                candidates(1, withHints = false).single().copy(appLabel = "Repo", signingFingerprint = "AA:BB")
            val env =
                fixture(
                    signingFingerprints =
                        listOf(
                            SigningFingerprintEntity(
                                fingerprint = "AA:BB",
                                repoOwner = "owner",
                                repoName = "repo",
                                source = "backend_seed",
                                observedAt = 1L,
                            ),
                        ),
                )
            try {
                val results = withTimeout(8_000L) { env.repository.startMatchSession(listOf(candidate)) }

                val match = results.single().topSuggestion
                assertEquals("owner/repo", "${match?.owner}/${match?.repo}")
                assertEquals(FINGERPRINT_ONLY_CONFIDENCE, match?.confidence)
            } finally {
                env.close()
            }
        }

    @Test
    fun only_a_scan_the_user_starts_offers_a_removed_app_again() =
        runBlocking {
            val candidate = candidates(1).single()
            val env = fixture(singleCandidate = candidate)
            try {
                env.repository.markRemoved(candidate.packageName)

                assertEquals(0, env.repository.runDeltaScan(setOf(candidate.packageName)).pendingReview)
                val scan = env.repository.runFullScan(includeUnverified = true)
                assertEquals(listOf(candidate), scan.removedCandidates)
                assertEquals(0, scan.pendingReview, "a removed app must not count as waiting for review")

                env.repository.skipPackage(candidate.packageName)
                assertEquals(ExternalLinkState.REMOVED, env.repository.snapshotDecision(candidate.packageName)?.state)

                env.repository.skipPackage(candidate.packageName, neverAsk = true)
                assertTrue(
                    env.repository
                        .runFullScan(includeUnverified = true)
                        .removedCandidates
                        .isEmpty(),
                )
            } finally {
                env.close()
            }
        }

    @Test
    fun a_removed_app_of_another_store_is_offered_again() =
        runBlocking {
            val candidate = candidates(1).single().copy(installerKind = InstallerKind.STORE_PLAY)
            val env = fixture(singleCandidate = candidate)
            try {
                assertEquals(0, env.repository.runFullScan(includeUnverified = true).totalCandidates)

                env.repository.markRemoved(candidate.packageName)

                assertEquals(listOf(candidate), env.repository.runFullScan(includeUnverified = true).removedCandidates)
            } finally {
                env.close()
            }
        }

    private fun scannerFor(singleCandidate: ExternalAppCandidate?): ExternalAppScanner =
        object : ExternalAppScanner {
            override suspend fun isPermissionGranted(): Boolean = true

            override suspend fun visiblePackageCountEstimate() =
                zed.rainxch.core.domain.system.VisiblePackageEstimate(
                    visibleCount = 0,
                    invisibleEstimate = 0,
                    permissionGranted = true,
                )

            override suspend fun snapshot(): List<ExternalAppCandidate> =
                listOfNotNull(singleCandidate).filterNot { it.installerKind == InstallerKind.STORE_PLAY }

            override suspend fun snapshotSingle(packageName: String): ExternalAppCandidate? =
                singleCandidate?.takeIf { it.packageName == packageName }
        }

    private suspend fun fixture(
        reporter: zed.rainxch.core.domain.diagnostics.DiagnosticReporter? = null,
        singleCandidate: ExternalAppCandidate? = null,
        customForgeHosts: Set<String> = emptySet(),
        signingFingerprints: List<SigningFingerprintEntity> = emptyList(),
    ): Fixture {
        val tempDir = Files.createTempDirectory("external-session-test").toFile()
        val dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dataStore =
            PreferenceDataStoreFactory.create(
                scope = dataStoreScope,
                produceFile = { File(tempDir, "prefs.preferences_pb") },
            )
        val db = DatabaseTestFixtures.inMemoryDatabase()
        db.signingFingerprintDao.upsertAll(signingFingerprints)
        val backend = BackendApiClient(MutableStateFlow(ProxyConfig.Http("127.0.0.1", 9)), FakeTokenStore())
        val hostTokens = FakeHostTokenRepository()
        val forgejo =
            ForgejoClientRegistry(
                proxyConfigFlow = MutableStateFlow(ProxyConfig.Http("127.0.0.1", 9)),
                hostTokenRepository = hostTokens,
            )
        val api = FakeExternalMatchApi()
        val tweaks =
            object : TweaksRepository by unsupported(TweaksRepository::class.java) {
                override fun getCustomForgeHosts() = flowOf(customForgeHosts)
            }
        val starred =
            object : StarredRepository by unsupported(StarredRepository::class.java) {
                override fun getAllStarred() = flowOf(emptyList<zed.rainxch.core.domain.model.repository.StarredRepository>())
            }
        val gateway = createInMemoryNetworkGateway(FakeMonotonicClock())
        val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val repository =
            ExternalImportRepositoryImpl(
                scanner = scannerFor(singleCandidate),
                externalLinkDao = db.externalLinkDao,
                installedAppDao = db.installedAppDao,
                signingFingerprintDao = db.signingFingerprintDao,
                ksafe = KSafe(fileName = "external_session", baseDir = tempDir),
                legacyDataStore = dataStore,
                externalMatchApi = api,
                backendClient = backend,
                forgejoClientRegistry = forgejo,
                tweaksRepository = tweaks,
                starredRepository = starred,
                gateway = gateway,
                appScope = appScope,
                reporter = reporter ?: zed.rainxch.core.domain.diagnostics.NoOpDiagnosticReporter,
            )
        return Fixture(
            repository = repository,
            api = api,
            gateway = gateway,
            closeAction = {
                appScope.cancel()
                dataStoreScope.cancel()
                backend.close()
                forgejo.close()
                db.close()
                tempDir.deleteRecursively()
            },
        )
    }

    private class Fixture(
        val repository: ExternalImportRepositoryImpl,
        val api: FakeExternalMatchApi,
        val gateway: zed.rainxch.core.data.scheduling.NetworkGateway,
        private val closeAction: suspend () -> Unit,
    ) {
        suspend fun close() = closeAction()
    }

    private class FakeExternalMatchApi : ExternalMatchApi {
        val requests = mutableListOf<ExternalMatchRequest>()
        var handler: suspend (ExternalMatchRequest) -> Result<ExternalMatchResponse> = {
            Result.success(successResponse(it))
        }

        override suspend fun match(request: ExternalMatchRequest): Result<ExternalMatchResponse> {
            requests += request
            return handler(request)
        }
    }

    private fun candidates(
        count: Int,
        withHints: Boolean = true,
    ): List<ExternalAppCandidate> =
        (0 until count).map { index ->
            ExternalAppCandidate(
                packageName = "com.example.match$index",
                appLabel = "Match $index",
                versionName = "1.0.0",
                versionCode = 100L,
                signingFingerprint = null,
                installerKind = InstallerKind.UNKNOWN,
                manifestHint =
                    if (withHints) {
                        ManifestHint(
                            owner = "owner",
                            repo = "repo$index",
                            source = ManifestHintSource.META_APP_REPO_URL,
                            confidence = 0.9,
                        )
                    } else {
                        null
                    },
                firstSeenAt = 1L,
            )
        }
}

private fun successResponse(request: ExternalMatchRequest): ExternalMatchResponse =
    ExternalMatchResponse(
        matches =
            request.candidates.map { item ->
                ExternalMatchResponse.MatchEntry(
                    packageName = item.packageName,
                    candidates =
                        listOf(
                            ExternalMatchResponse.MatchCandidate(
                                owner = "owner",
                                repo = "repo",
                                confidence = 0.5,
                                source = "manifest",
                            ),
                        ),
                )
            },
    )

private fun <T : Any> unsupported(interfaceType: Class<T>): T =
    requireNotNull(
        interfaceType.cast(
            Proxy.newProxyInstance(interfaceType.classLoader, arrayOf<Class<*>>(interfaceType)) { proxy, method, args ->
                when (method.name) {
                    "toString" -> "unsupported ${interfaceType.simpleName}"

                    "hashCode" -> System.identityHashCode(proxy)

                    "equals" -> proxy === args?.firstOrNull()

                    else -> throw UnsupportedOperationException(
                        "${interfaceType.simpleName}.${method.name} is outside this fixture",
                    )
                }
            },
        ),
    ) {
        "the proxy for ${interfaceType.name} must implement the interface it was created for"
    }

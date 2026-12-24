package zed.rainxch.core.data.repository

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.data.local.db.AppDatabase
import zed.rainxch.core.data.local.db.DatabaseTestFixtures.inMemoryDatabase
import zed.rainxch.core.data.network.BackgroundRequest
import zed.rainxch.core.data.scheduling.CredentialGenerationTracker
import zed.rainxch.core.data.scheduling.DefaultEgressCooldownSource
import zed.rainxch.core.data.scheduling.DefaultNetworkGateway
import zed.rainxch.core.data.scheduling.FakeHostTokenRepository
import zed.rainxch.core.data.scheduling.FakeMonotonicClock
import zed.rainxch.core.data.scheduling.FakeRateLimitRepository
import zed.rainxch.core.data.scheduling.FakeTokenStore
import zed.rainxch.core.data.scheduling.FakeWindowFetcher
import zed.rainxch.core.data.scheduling.NetworkAttemptContext
import zed.rainxch.core.data.scheduling.NetworkEgress
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.data.scheduling.NetworkGatewayConfig
import zed.rainxch.core.data.scheduling.NetworkSource
import zed.rainxch.core.data.scheduling.NetworkTrafficClass
import zed.rainxch.core.data.scheduling.RecordingDiagnosticReporter
import zed.rainxch.core.data.scheduling.UpdateWindowFetcher
import zed.rainxch.core.data.scheduling.WindowFetchResult
import zed.rainxch.core.domain.network.DigestVerifier
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.NetworkAdmissionOutcome
import zed.rainxch.core.domain.scheduling.TaskDemand
import zed.rainxch.core.domain.scheduling.TaskFailure
import zed.rainxch.core.domain.scheduling.TaskOutcome
import zed.rainxch.core.domain.scheduling.UpdateSummary
import zed.rainxch.core.domain.scheduling.UpdateTaskOutcomeEvent
import zed.rainxch.core.domain.system.PackageMonitor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class InstalledAppsCheckAllTest {
    @Test
    fun enabled_update_target_query_filters_disabled_rows_and_projects_package_and_source_host() =
        withRepo(fetcher = releasesFetcher()) { _, db ->
            db.installedAppDao.insertApp(testApp(packageName = PKG_A))
            db.installedAppDao.insertApp(testApp(packageName = PKG_B).copy(sourceHost = "codeberg.org"))
            db.installedAppDao.insertApp(testApp(packageName = PKG_DISABLED).copy(updateCheckEnabled = false))

            val targets = db.installedAppDao.getEnabledUpdateTargets()

            assertEquals(setOf(PKG_A, PKG_B), targets.map { it.packageName }.toSet())
            assertEquals("codeberg.org", targets.single { it.packageName == PKG_B }.sourceHost)
            assertEquals(null, targets.single { it.packageName == PKG_A }.sourceHost)
            assertEquals(
                3,
                db.installedAppDao
                    .getAllInstalledApps()
                    .first()
                    .size,
            )
        }

    @Test
    fun check_all_checks_each_enabled_package_and_reports_a_real_summary() =
        withRepo(fetcher = releasesFetcher()) { repo, db ->
            db.installedAppDao.insertApp(testApp(packageName = PKG_A))
            db.installedAppDao.insertApp(testApp(packageName = PKG_B))
            db.installedAppDao.insertApp(testApp(packageName = PKG_DISABLED).copy(updateCheckEnabled = false))

            val summary =
                repo.scheduledUpdates
                    .checkAll()
                    .await()
                    .awaitSummary()

            assertEquals(2, summary.total)
            assertEquals(2, summary.completed)
            assertEquals(2, summary.updated)
            assertEquals(0, summary.failed)
            assertEquals(0, summary.cancelled)
            listOf(PKG_A, PKG_B).forEach { packageName ->
                val row = assertNotNull(db.installedAppDao.getAppByPackage(packageName))
                assertTrue(row.isUpdateAvailable)
                assertEquals("2.0.0", row.latestVersion)
                assertTrue(row.lastCheckedAt > 0L)
            }
            val disabled = assertNotNull(db.installedAppDao.getAppByPackage(PKG_DISABLED))
            assertFalse(disabled.isUpdateAvailable)
            assertEquals(0L, disabled.lastCheckedAt)
        }

    @Test
    fun a_failed_package_is_kept_as_a_failure_not_as_an_empty_success() =
        withRepo(
            fetcher =
                FakeWindowFetcher { app, _ ->
                    if (app.repoName == "repo-b") {
                        WindowFetchResult.TerminalFailure(TaskFailure(FailureCode.NetworkUnreachable))
                    } else {
                        WindowFetchResult.Releases(updateWindow())
                    }
                },
        ) { repo, db ->
            db.installedAppDao.insertApp(testApp(packageName = PKG_A).copy(repoId = 1L, repoName = "repo-a"))
            db.installedAppDao.insertApp(testApp(packageName = PKG_B).copy(repoId = 2L, repoName = "repo-b"))

            val summary =
                repo.scheduledUpdates
                    .checkAll()
                    .await()
                    .awaitSummary()

            assertEquals(2, summary.total)
            assertEquals(1, summary.completed)
            assertEquals(1, summary.failed)
            val failed = summary.results.single { it.packageName == PKG_B }
            assertIs<TaskOutcome.Failed>(failed.outcome)
            val row = assertNotNull(db.installedAppDao.getAppByPackage(PKG_B))
            assertFalse(row.isUpdateAvailable)
            assertEquals(0L, row.lastCheckedAt, "a transient network failure must not look like a completed check")
        }

    @Test
    fun a_terminal_failure_still_records_that_the_package_was_checked() =
        withRepo(
            fetcher =
                FakeWindowFetcher { app, _ ->
                    if (app.repoName == "repo-b") {
                        WindowFetchResult.TerminalFailure(TaskFailure(FailureCode.TargetNotFound))
                    } else {
                        WindowFetchResult.Releases(updateWindow())
                    }
                },
        ) { repo, db ->
            db.installedAppDao.insertApp(testApp(packageName = PKG_A).copy(repoId = 1L, repoName = "repo-a"))
            db.installedAppDao.insertApp(testApp(packageName = PKG_B).copy(repoId = 2L, repoName = "repo-b"))

            val summary =
                repo.scheduledUpdates
                    .checkAll()
                    .await()
                    .awaitSummary()

            assertEquals(1, summary.failed)
            val failed = assertNotNull(db.installedAppDao.getAppByPackage(PKG_B))
            assertTrue(failed.lastCheckedAt > 0L, "a terminal target failure still proves the fetch happened")
        }

    @Test
    fun two_library_checks_for_one_package_share_one_execution() {
        val fetchStarted = CompletableDeferred<Unit>()
        val fetchRelease = CompletableDeferred<Unit>()
        val fetcher =
            FakeWindowFetcher { _, _ ->
                fetchStarted.complete(Unit)
                fetchRelease.await()
                WindowFetchResult.Releases(updateWindow())
            }
        withRepo(fetcher = fetcher) { repo, db ->
            db.installedAppDao.insertApp(testApp(packageName = PKG_A))

            val results =
                withContext(Dispatchers.IO) {
                    val first = async { repo.checkForUpdatesResult(PKG_A) }
                    fetchStarted.await()
                    val second = async { repo.checkForUpdatesResult(PKG_A) }
                    fetchRelease.complete(Unit)
                    listOf(first, second).awaitAll()
                }

            assertEquals(1, fetcher.calls.size)
            assertTrue(results.all { it.isUpdateAvailable })
        }
    }

    @Test
    fun check_for_updates_derives_demand_from_an_active_background_request_and_keeps_explicit_arguments() {
        val fetcher =
            FakeWindowFetcher { _, _ ->
                WindowFetchResult.Releases(updateWindow())
            }
        withRepo(fetcher = fetcher) { repo, db ->
            listOf(
                PKG_A to "repo-a",
                PKG_B to "repo-b",
                PKG_C to "repo-c",
                PKG_D to "repo-d",
            ).forEachIndexed { idx, (packageName, repoName) ->
                db.installedAppDao.insertApp(
                    testApp(packageName = packageName).copy(repoId = (idx + 1).toLong(), repoName = repoName),
                )
            }

            withContext(BackgroundRequest()) {
                repo.checkForUpdatesResult(PKG_A)
            }
            withContext(BackgroundRequest { false }) {
                repo.checkForUpdatesResult(PKG_B)
            }
            repo.checkForUpdates(PKG_C, demand = TaskDemand.ForegroundNeeded, userInitiated = true)
            withContext(BackgroundRequest()) {
                repo.checkForUpdatesResult(
                    packageName = PKG_D,
                    demand = TaskDemand.SpareCapacityOnly,
                    userInitiated = true,
                )
            }

            val contextsByTarget = fetcher.calls.zip(fetcher.contexts).toMap()
            val backgroundContext = assertNotNull(contextsByTarget["repo::owner/repo-a"])
            assertEquals(TaskDemand.NormalProgress, backgroundContext.demand)
            assertFalse(backgroundContext.userInitiated)
            val inactiveBackgroundContext = assertNotNull(contextsByTarget["repo::owner/repo-b"])
            assertEquals(TaskDemand.ForegroundNeeded, inactiveBackgroundContext.demand)
            assertFalse(inactiveBackgroundContext.userInitiated)
            val explicitForegroundContext = assertNotNull(contextsByTarget["repo::owner/repo-c"])
            assertEquals(TaskDemand.ForegroundNeeded, explicitForegroundContext.demand)
            assertTrue(explicitForegroundContext.userInitiated)
            val explicitSpareContext = assertNotNull(contextsByTarget["repo::owner/repo-d"])
            assertEquals(TaskDemand.SpareCapacityOnly, explicitSpareContext.demand)
            assertTrue(explicitSpareContext.userInitiated)
        }
    }

    @Test
    fun the_network_permit_is_released_before_hashing_and_parent_operation_id_flows_to_gateway() =
        runBlocking {
            val db = inMemoryDatabase()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val clock = FakeMonotonicClock()
            val reporter = RecordingDiagnosticReporter()
            val gateway = singleSlotGateway(clock, reporter, scope)
            val egress = NetworkEgress("api.github.com", "github-core:anon", NetworkTrafficClass.Metadata, NetworkSource.UpdateCheck)
            val probeGranted = CompletableDeferred<Boolean>()
            val fetcher =
                FakeWindowFetcher { _, context ->
                    val granted = assertIs<NetworkGateway.Admission.Grant>(gateway.admit(egress, context))
                    try {
                        WindowFetchResult.Releases(sameVersionWindow())
                    } finally {
                        gateway.release(granted.lease)
                    }
                }
            val verifier =
                FakeDigestVerifier(digest = "sha256:0967115f2813a3541eaef77de9d9d5773f1c0c04314b0bbfe4ff3b3b1c55b5d5").apply {
                    onCompute = {
                        val probe = gateway.admit(egress, NetworkAttemptContext("op-hash", "tests", "probe"))
                        probeGranted.complete(probe is NetworkGateway.Admission.Grant)
                        (probe as? NetworkGateway.Admission.Grant)?.let { gateway.release(it.lease) }
                    }
                }
            val repo =
                testRepository(
                    db = db,
                    packageMonitor = FakePackageMonitor(info = testPackageInfo(packageName = PKG_A, apkPath = "/tmp/app.apk")),
                    digestVerifier = verifier,
                    windowFetcher = fetcher,
                    applicationScope = scope,
                    monotonicClock = clock,
                    gateway = gateway,
                    diagnosticReporter = reporter,
                )
            try {
                db.installedAppDao.insertApp(
                    testApp(packageName = PKG_A).copy(
                        installedAssetId = 999L,
                        installedAssetDigest = null,
                        installedReleasePublishedAt = "2026-09-01T00:00:00Z",
                    ),
                )
                val summary =
                    repo.scheduledUpdates
                        .checkAll()
                        .await()
                        .awaitSummary()
                assertEquals(1, summary.completed)
                assertPermitReleasedAndParentPropagated(probeGranted, reporter)
            } finally {
                scope.cancel()
                db.close()
            }
        }

    private suspend fun assertPermitReleasedAndParentPropagated(
        probeGranted: CompletableDeferred<Boolean>,
        reporter: RecordingDiagnosticReporter,
    ) {
        assertTrue(withTimeout(2_000L) { probeGranted.await() }, "hash must run after permit release")
        val checkAllEvent = reporter.events.filterIsInstance<UpdateTaskOutcomeEvent>().single { it.taskKey == "update-check-all" }
        val admissionEvent = reporter.events.filterIsInstance<NetworkAdmissionOutcome>().first { it.operationId != "op-hash" }
        assertEquals(checkAllEvent.operationId, admissionEvent.parentOperationId)
    }

    private fun singleSlotGateway(
        clock: FakeMonotonicClock,
        reporter: RecordingDiagnosticReporter,
        scope: CoroutineScope,
    ): DefaultNetworkGateway {
        val tracker = CredentialGenerationTracker(FakeTokenStore(), FakeHostTokenRepository())
        return DefaultNetworkGateway(
            cooldownSource = DefaultEgressCooldownSource(FakeRateLimitRepository(), tracker, clock),
            monotonicClock = clock,
            reporter = reporter,
            scope = scope,
            initialConfig = NetworkGatewayConfig(1, 1, 1, 1, 1, 1),
        )
    }

    private fun releasesFetcher(): UpdateWindowFetcher = FakeWindowFetcher { _, _ -> WindowFetchResult.Releases(updateWindow()) }

    private fun TaskOutcome<UpdateSummary>.awaitSummary(): UpdateSummary =
        when (this) {
            is TaskOutcome.Completed -> value
            else -> error("expected a completed check-all run but was $this")
        }

    private fun updateWindow() = listOf(testRelease(id = 200L, tag = "2.0.0", publishedAt = OCT_1))

    private fun sameVersionWindow() =
        listOf(
            testRelease(
                id = 100L,
                tag = "1.0.0",
                publishedAt = OCT_1,
                assets =
                    listOf(
                        testAsset(
                            id = 1000L,
                            tag = "1.0.0",
                            digest = "sha256:0967115f2813a3541eaef77de9d9d5773f1c0c04314b0bbfe4ff3b3b1c55b5d5",
                        ),
                    ),
            ),
        )

    private fun withRepo(
        fetcher: UpdateWindowFetcher,
        packageMonitor: PackageMonitor = FakePackageMonitor(),
        digestVerifier: DigestVerifier = FakeDigestVerifier(),
        block: suspend (InstalledAppsRepositoryImpl, AppDatabase) -> Unit,
    ) = runBlocking {
        val db = inMemoryDatabase()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            block(
                testRepository(
                    db = db,
                    packageMonitor = packageMonitor,
                    digestVerifier = digestVerifier,
                    windowFetcher = fetcher,
                    applicationScope = scope,
                ),
                db,
            )
        } finally {
            scope.cancel()
            db.close()
        }
    }

    private companion object {
        const val PKG_A = "com.example.a"
        const val PKG_B = "com.example.b"
        const val PKG_C = "com.example.c"
        const val PKG_D = "com.example.d"
        const val PKG_DISABLED = "com.example.disabled"
        const val OCT_1 = "2026-10-01T00:00:00Z"
    }
}

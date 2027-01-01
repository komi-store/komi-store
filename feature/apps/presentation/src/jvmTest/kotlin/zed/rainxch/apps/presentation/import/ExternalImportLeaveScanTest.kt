package zed.rainxch.apps.presentation.import

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zed.rainxch.apps.domain.repository.AppsRepository
import zed.rainxch.apps.presentation.import.model.ImportPhase
import zed.rainxch.core.domain.repository.ExternalImportRepository
import zed.rainxch.core.domain.system.ExternalAppCandidate
import zed.rainxch.core.domain.system.ExternalDecisionSnapshot
import zed.rainxch.core.domain.system.InstallerKind
import zed.rainxch.core.domain.system.RepoMatchResult
import zed.rainxch.core.domain.system.RepoMatchSource
import zed.rainxch.core.domain.system.RepoMatchSuggestion
import zed.rainxch.core.domain.system.ScanResult
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ExternalImportLeaveScanTest {
    private val repository = FakeExternalImportRepository()
    private val appsRepositoryCalls = CopyOnWriteArrayList<String>()
    private val viewModel = viewModel(repository)

    private fun viewModel(repository: ExternalImportRepository) =
        ExternalImportViewModel(
            externalImportRepository = repository,
            appsRepository =
                proxy<AppsRepository> { name ->
                    appsRepositoryCalls += name
                    null
                },
            installedAppsRepository = proxy { null },
            logger = proxy { null },
            tweaksRepository = proxy { null },
        )

    @Test
    fun leaving_during_the_search_links_nothing_and_closes_the_session() =
        runBlocking {
            startScan()

            viewModel.onAction(ExternalImportAction.OnExit)
            val event = withTimeout(TIMEOUT_MS) { viewModel.events.first() }
            delay(100L)

            assertEquals(ExternalImportEvent.NavigateBack, event)
            assertTrue(repository.closed.isCompleted)
            assertEquals(emptyList(), appsRepositoryCalls.toList())
        }

    @Test
    fun skipping_the_search_links_nothing_and_closes_the_session() =
        runBlocking {
            startScan()

            viewModel.onAction(ExternalImportAction.OnSkipLongScan)
            withTimeout(TIMEOUT_MS) { repository.closed.await() }
            delay(100L)

            assertEquals(emptyList(), appsRepositoryCalls.toList())
        }

    @Test
    fun a_removed_app_is_asked_about_and_never_linked_by_itself() =
        runBlocking {
            val repository = FakeExternalImportRepository(isRemoved = true)
            val viewModel = viewModel(repository)

            viewModel.onAction(ExternalImportAction.OnStart)
            withTimeout(TIMEOUT_MS) { repository.searching.await() }
            repository.finishSearch()

            val review = withTimeout(TIMEOUT_MS) { viewModel.state.first { it.phase == ImportPhase.AwaitingReview } }
            assertEquals(listOf(PACKAGE_NAME), review.cards.map { it.packageName })
            assertEquals(
                "alpha",
                review.cards
                    .single()
                    .preselectedSuggestion
                    ?.repo,
                "the best match is ready to confirm",
            )
            assertEquals(emptyList(), appsRepositoryCalls.toList())
        }

    private suspend fun startScan() {
        viewModel.onAction(ExternalImportAction.OnStart)
        withTimeout(TIMEOUT_MS) { repository.searching.await() }
    }

    private class FakeExternalImportRepository(
        private val isRemoved: Boolean = false,
    ) : ExternalImportRepository {
        val searching = CompletableDeferred<Unit>()
        val closed = CompletableDeferred<Unit>()
        private val results = CompletableDeferred<List<RepoMatchResult>>()

        private val candidate =
            ExternalAppCandidate(
                packageName = PACKAGE_NAME,
                appLabel = "Alpha",
                versionName = "1.0",
                versionCode = 1L,
                signingFingerprint = null,
                installerKind = InstallerKind.SIDELOAD,
                manifestHint = null,
                firstSeenAt = 0L,
            )

        override fun pendingCandidatesFlow(): Flow<List<ExternalAppCandidate>> = flowOf(listOfNotNull(candidate.takeUnless { isRemoved }))

        override suspend fun startMatchSession(candidates: List<ExternalAppCandidate>): List<RepoMatchResult> {
            searching.complete(Unit)
            return results.await()
        }

        override suspend fun closeMatchSession() {
            // Like the real session: whoever waits for it gets what was found so far.
            finishSearch()
            closed.complete(Unit)
        }

        fun finishSearch() {
            results.complete(
                listOf(
                    RepoMatchResult(
                        packageName = PACKAGE_NAME,
                        suggestions = listOf(RepoMatchSuggestion("acme", "alpha", confidence = 0.95, source = RepoMatchSource.MANIFEST)),
                    ),
                ),
            )
        }

        override suspend fun runFullScan(includeUnverified: Boolean): ScanResult =
            ScanResult(
                totalCandidates = 1,
                newCandidates = 1,
                autoLinked = 0,
                pendingReview = 1,
                durationMillis = 0L,
                permissionGranted = true,
                removedCandidates = listOfNotNull(candidate.takeIf { isRemoved }),
            )

        override suspend fun runDeltaScan(changedPackageNames: Set<String>): ScanResult = runFullScan(includeUnverified = false)

        override fun pendingCandidateCountFlow(): Flow<Int> = flowOf(1)

        override suspend fun scheduleInitialScanIfNeeded() = Unit

        override suspend fun linkManually(
            packageName: String,
            owner: String,
            repo: String,
            source: String,
        ): Result<Unit> = Result.success(Unit)

        override suspend fun skipPackage(
            packageName: String,
            neverAsk: Boolean,
        ) = Unit

        override suspend fun markRemoved(packageName: String) = Unit

        override suspend fun unlink(packageName: String) = Unit

        override suspend fun snapshotDecision(packageName: String): ExternalDecisionSnapshot? = null

        override suspend fun restoreDecision(snapshot: ExternalDecisionSnapshot) = Unit

        override suspend fun rescanSinglePackage(packageName: String): RepoMatchResult? = null

        override suspend fun candidateFor(packageName: String): ExternalAppCandidate? = null

        override suspend fun searchRepos(query: String): Result<List<RepoMatchSuggestion>> = Result.success(emptyList())

        override suspend fun syncSigningFingerprintSeed() = Unit

        override suspend fun pruneExpiredSkips() = Unit

        override suspend fun isPermissionGranted(): Boolean = true
    }

    private companion object {
        const val TIMEOUT_MS = 5_000L
        const val PACKAGE_NAME = "com.acme.alpha"

        inline fun <reified T : Any> proxy(crossinline answer: (methodName: String) -> Any?): T =
            Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ -> answer(method.name) } as T
    }
}

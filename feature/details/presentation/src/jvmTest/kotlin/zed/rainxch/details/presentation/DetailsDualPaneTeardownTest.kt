package zed.rainxch.details.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.CreationExtras
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.domain.helpers.BrowserHelper
import zed.rainxch.core.domain.helpers.ShareManager
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.account.SessionSnapshot
import zed.rainxch.core.domain.model.account.UserProfile
import zed.rainxch.core.domain.model.account.github.GithubRelease
import zed.rainxch.core.domain.model.account.github.GithubRepoSummary
import zed.rainxch.core.domain.model.account.github.GithubUser
import zed.rainxch.core.domain.model.account.github.GithubUserProfile
import zed.rainxch.core.domain.model.apk.ApkInspection
import zed.rainxch.core.domain.model.installation.DeviceApp
import zed.rainxch.core.domain.model.installation.InstallSource
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.installation.SystemPackageInfo
import zed.rainxch.core.domain.model.reviews.ModerationDecision
import zed.rainxch.core.domain.model.reviews.ModerationPage
import zed.rainxch.core.domain.model.reviews.ModerationStatus
import zed.rainxch.core.domain.model.reviews.MyReviewState
import zed.rainxch.core.domain.model.reviews.RatingSummary
import zed.rainxch.core.domain.model.reviews.RepoRating
import zed.rainxch.core.domain.model.reviews.ReportReason
import zed.rainxch.core.domain.model.reviews.Review
import zed.rainxch.core.domain.model.reviews.ReviewDraft
import zed.rainxch.core.domain.model.reviews.ReviewReply
import zed.rainxch.core.domain.model.reviews.ReviewSort
import zed.rainxch.core.domain.model.reviews.ReviewTarget
import zed.rainxch.core.domain.model.reviews.ReviewVote
import zed.rainxch.core.domain.model.reviews.ReviewsPage
import zed.rainxch.core.domain.model.system.Platform
import zed.rainxch.core.domain.model.system.SystemArchitecture
import zed.rainxch.core.domain.repository.ExternalImportRepository
import zed.rainxch.core.domain.repository.FavouritesRepository
import zed.rainxch.core.domain.repository.InstalledAppsRepository
import zed.rainxch.core.domain.repository.ReviewsRepository
import zed.rainxch.core.domain.repository.SeenReposRepository
import zed.rainxch.core.domain.repository.StarredRepository
import zed.rainxch.core.domain.repository.TweaksRepository
import zed.rainxch.core.domain.repository.UserSessionRepository
import zed.rainxch.core.domain.scheduling.SceneCancelRegistration
import zed.rainxch.core.domain.scheduling.SceneLifecycleStage
import zed.rainxch.core.domain.scheduling.SceneRegistry
import zed.rainxch.core.domain.scheduling.SceneSlot
import zed.rainxch.core.domain.scheduling.SceneTicket
import zed.rainxch.core.domain.scheduling.WriteSubmissionRunner
import zed.rainxch.core.domain.system.ApkInspector
import zed.rainxch.core.domain.system.DownloadOrchestrator
import zed.rainxch.core.domain.system.DownloadSpec
import zed.rainxch.core.domain.system.Installer
import zed.rainxch.core.domain.system.OrchestratedDownload
import zed.rainxch.core.domain.system.PackageMonitor
import zed.rainxch.core.domain.system.SystemInstallSerializer
import zed.rainxch.core.domain.use_cases.SyncInstalledAppsUseCase
import zed.rainxch.details.domain.model.CachedReleases
import zed.rainxch.details.domain.model.RepoStats
import zed.rainxch.details.domain.model.TranslationResult
import zed.rainxch.details.domain.model.WindowsZip
import zed.rainxch.details.domain.repository.DetailsRepository
import zed.rainxch.details.domain.repository.LanguageCode
import zed.rainxch.details.domain.repository.ReadmeContent
import zed.rainxch.details.domain.repository.ReadmePath
import zed.rainxch.details.domain.repository.TranslationRepository
import zed.rainxch.details.domain.system.AttestationVerifier
import zed.rainxch.details.domain.system.InstallationManager
import zed.rainxch.details.presentation.about.DetailsAboutViewModel
import zed.rainxch.details.presentation.whatsnew.DetailsWhatsNewViewModel
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger
import kotlin.reflect.KClass
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import zed.rainxch.core.domain.model.repository.StarredRepository as StarredRepoModel

@Suppress("LongMethod", "CyclomaticComplexMethod")
class DetailsDualPaneTeardownTest {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterTest
    fun tearDown() {
        appScope.cancel()
    }

    private class DualPaneSceneRegistry : SceneRegistry {
        private val activeBySlot = mutableMapOf<SceneSlot, SceneTicket>()
        private val callbacks = mutableMapOf<SceneTicket, MutableList<() -> Unit>>()

        @Synchronized
        override fun enterVisible(ticket: SceneTicket) {
            val previous = activeBySlot[ticket.slot]
            if (previous != null && previous != ticket) {
                callbacks.remove(previous)?.forEach { it() }
            }
            activeBySlot[ticket.slot] = ticket
        }

        @Synchronized
        override fun markInvisibleBackable(ticket: SceneTicket) = Unit

        @Synchronized
        override fun park(ticket: SceneTicket) {
            callbacks.remove(ticket)?.forEach { it() }
        }

        @Synchronized
        override fun close(ticket: SceneTicket) {
            if (activeBySlot[ticket.slot] == ticket) {
                activeBySlot.remove(ticket.slot)
            }
            callbacks.remove(ticket)?.forEach { it() }
        }

        @Synchronized
        override fun stageOf(ticket: SceneTicket): SceneLifecycleStage =
            if (activeBySlot[ticket.slot] == ticket) SceneLifecycleStage.Visible else SceneLifecycleStage.Closed

        @Synchronized
        override fun activeTicket(slot: SceneSlot): SceneTicket? = activeBySlot[slot]

        override fun markDirty(slot: SceneSlot) = Unit

        override fun consumeDirty(slot: SceneSlot): Boolean = false

        override fun isDirty(slot: SceneSlot): Boolean = false

        @Synchronized
        override fun registerCancellation(
            ticket: SceneTicket,
            onCancel: () -> Unit,
        ): SceneCancelRegistration {
            callbacks.getOrPut(ticket) { mutableListOf() }.add(onCancel)
            return SceneCancelRegistration {
                synchronized(this) {
                    callbacks[ticket]?.remove(onCancel)
                }
            }
        }
    }

    private open class StubDetailsRepository(
        private val onGetRepo: suspend () -> GithubRepoSummary = { sampleRepo() },
        private val onGetReadme: suspend () -> Triple<ReadmeContent, LanguageCode?, ReadmePath>? = {
            Triple("# Readme", "en", "README.md")
        },
        private val onGetAllReleases: suspend (Boolean) -> List<GithubRelease> = { emptyList() },
        private val onGetCachedReleases: suspend () -> CachedReleases? = { null },
    ) : DetailsRepository {
        override suspend fun getRepositoryById(id: Long): GithubRepoSummary = onGetRepo()

        override suspend fun getRepositoryByOwnerAndName(
            owner: String,
            name: String,
            sourceHost: String?,
        ): GithubRepoSummary = onGetRepo()

        override suspend fun refreshRepository(
            owner: String,
            name: String,
        ): GithubRepoSummary = onGetRepo()

        override suspend fun getLatestPublishedRelease(
            owner: String,
            repo: String,
            defaultBranch: String,
            sourceHost: String?,
        ): GithubRelease? = null

        override suspend fun getAllReleases(
            owner: String,
            repo: String,
            defaultBranch: String,
            sourceHost: String?,
            bypassCache: Boolean,
            allowStale: Boolean,
            preferDirectSource: Boolean,
        ): List<GithubRelease> = onGetAllReleases(bypassCache)

        override suspend fun getWindowsZip(
            owner: String,
            repo: String,
        ): Result<WindowsZip?> = Result.success(null)

        override suspend fun getCachedReleases(
            owner: String,
            repo: String,
            sourceHost: String?,
        ): CachedReleases? = onGetCachedReleases()

        override suspend fun getReadme(
            owner: String,
            repo: String,
            defaultBranch: String,
            sourceHost: String?,
        ): Triple<ReadmeContent, LanguageCode?, ReadmePath>? = onGetReadme()

        override suspend fun getRepoStats(
            owner: String,
            repo: String,
            sourceHost: String?,
        ): RepoStats = RepoStats(0, 0, 0)

        override suspend fun getUserProfile(username: String): GithubUserProfile = throw UnsupportedOperationException()

        override suspend fun checkAttestations(
            owner: String,
            repo: String,
            sha256Digest: String,
        ): Boolean = false

        override suspend fun fetchRawMarkdown(url: String): String? = "# Doc"
    }

    private class StubTranslationRepository(
        private val onTranslate: suspend (String, String) -> TranslationResult = { text, _ ->
            TranslationResult(translatedText = text, detectedSourceLanguage = "en")
        },
    ) : TranslationRepository {
        override suspend fun translate(
            text: String,
            targetLanguage: String,
            sourceLanguage: String,
        ): TranslationResult = onTranslate(text, targetLanguage)

        override fun getDeviceLanguageCode(): String = "en"
    }

    @Test
    fun detailPaneSwitchCancelsExclusiveReadsWithoutCancellingDownloadsAndResumesOnReenter() =
        runBlocking {
            val detailsCalls = AtomicInteger(0)
            val detailsEntered = CompletableDeferred<Unit>()
            val detailsCancelled = CompletableDeferred<Boolean>()
            val detailsReloaded = CompletableDeferred<Unit>()

            val aboutEntered = CompletableDeferred<Unit>()
            val aboutCancelled = CompletableDeferred<Boolean>()
            val whatsNewEntered = CompletableDeferred<Unit>()
            val whatsNewCancelled = CompletableDeferred<Boolean>()

            val orchestratorCancelCount = AtomicInteger(0)

            val detailsRepo =
                StubDetailsRepository(
                    onGetRepo = {
                        val call = detailsCalls.incrementAndGet()
                        if (call == 1) {
                            detailsEntered.complete(Unit)
                            try {
                                delay(60_000L)
                            } catch (e: CancellationException) {
                                detailsCancelled.complete(true)
                                throw e
                            }
                        }
                        detailsReloaded.complete(Unit)
                        sampleRepo()
                    },
                )
            val aboutRepo =
                StubDetailsRepository(
                    onGetReadme = {
                        aboutEntered.complete(Unit)
                        try {
                            delay(60_000L)
                        } catch (e: CancellationException) {
                            aboutCancelled.complete(true)
                            throw e
                        }
                        Triple("# Readme", "en", "README.md")
                    },
                )
            val whatsNewRepo =
                StubDetailsRepository(
                    onGetAllReleases = { _ ->
                        whatsNewEntered.complete(Unit)
                        try {
                            delay(60_000L)
                        } catch (e: CancellationException) {
                            whatsNewCancelled.complete(true)
                            throw e
                        }
                        emptyList()
                    },
                )

            val orchestrator =
                object : DownloadOrchestrator {
                    override val downloads: StateFlow<Map<String, OrchestratedDownload>> = MutableStateFlow(emptyMap())

                    override fun observe(packageName: String): Flow<OrchestratedDownload?> = MutableStateFlow(null)

                    override suspend fun enqueue(spec: DownloadSpec): String = spec.packageName

                    override suspend fun downgradeToDeferred(packageName: String) = Unit

                    override suspend fun cancel(packageName: String) {
                        orchestratorCancelCount.incrementAndGet()
                    }

                    override suspend fun resume(packageName: String) = Unit

                    override suspend fun retry(packageName: String) = Unit

                    override suspend fun discard(packageName: String) = Unit

                    override suspend fun installPending(packageName: String) = null

                    override fun dismiss(packageName: String) = Unit
                }

            val registry = DualPaneSceneRegistry()
            val detailsVm = createDetailsViewModel(detailsRepo = detailsRepo, orchestrator = orchestrator)
            val aboutVm = DetailsAboutViewModel(42L, "acme", "app", null, aboutRepo, StubTranslationRepository())
            val whatsNewVm = DetailsWhatsNewViewModel(42L, "acme", "app", null, whatsNewRepo, StubTranslationRepository())

            val store1 = attachToStore(detailsVm)
            val store2 = attachToStore(aboutVm)
            val store3 = attachToStore(whatsNewVm)
            val collectJob = launch { detailsVm.state.collect {} }
            try {
                val ticketA = SceneTicket(SceneSlot.DetailPane, "main:acme/app")
                registry.enterVisible(ticketA)
                registry.registerCancellation(ticketA) { detailsVm.cancelExclusiveReads() }

                withTimeout(5_000L) { detailsEntered.await() }
                val ticketB = SceneTicket(SceneSlot.DetailPane, "main:other/repo")
                registry.enterVisible(ticketB)
                assertTrue(withTimeout(5_000L) { detailsCancelled.await() })
                assertEquals(0, orchestratorCancelCount.get(), "Detail pane teardown must never cancel application downloads")

                detailsVm.onSceneEntered()
                withTimeout(5_000L) { detailsReloaded.await() }
                assertEquals(2, detailsCalls.get())

                val aboutTicket = SceneTicket(SceneSlot.DetailPane, "about:acme/app")
                registry.enterVisible(aboutTicket)
                registry.registerCancellation(aboutTicket) { aboutVm.cancelExclusiveReads() }
                withTimeout(5_000L) { aboutEntered.await() }
                registry.close(aboutTicket)
                assertTrue(withTimeout(5_000L) { aboutCancelled.await() })

                val whatsNewTicket = SceneTicket(SceneSlot.DetailPane, "whatsnew:acme/app")
                registry.enterVisible(whatsNewTicket)
                registry.registerCancellation(whatsNewTicket) { whatsNewVm.cancelExclusiveReads() }
                withTimeout(5_000L) { whatsNewEntered.await() }
                registry.close(whatsNewTicket)
                assertTrue(withTimeout(5_000L) { whatsNewCancelled.await() })
            } finally {
                collectJob.cancel()
                store1.clear()
                store2.clear()
                store3.clear()
            }
        }

    @Test
    fun apkInspectSheetDismissCancelsInFlightInspectionJob() =
        runBlocking {
            val inspectStarted = CompletableDeferred<Unit>()
            val inspectCancelled = CompletableDeferred<Boolean>()
            val apkInspector =
                object : ApkInspector {
                    override suspend fun inspectFile(filePath: String): ApkInspection? = null

                    override suspend fun inspectInstalled(packageName: String): ApkInspection? {
                        inspectStarted.complete(Unit)
                        try {
                            delay(60_000L)
                        } catch (e: CancellationException) {
                            inspectCancelled.complete(true)
                            throw e
                        }
                        return null
                    }
                }
            val vm =
                createDetailsViewModel(
                    detailsRepo = StubDetailsRepository(),
                    installedApps = listOf(sampleInstalledApp()),
                    apkInspector = apkInspector,
                )
            val store = attachToStore(vm)
            val collectJob = launch { vm.state.collect {} }
            try {
                withTimeout(5_000L) {
                    vm.state.first { it.installedApp != null }
                }
                vm.onAction(DetailsAction.OnInspectApk)
                withTimeout(5_000L) { inspectStarted.await() }

                vm.onAction(DetailsAction.OnDismissApkInspect)
                assertTrue(withTimeout(5_000L) { inspectCancelled.await() })
                val settled =
                    withTimeout(5_000L) {
                        vm.state.first { !it.isApkInspectSheetVisible && !it.isApkInspectLoading }
                    }
                assertFalse(settled.isApkInspectSheetVisible)
                assertFalse(settled.isApkInspectLoading)
            } finally {
                collectJob.cancel()
                store.clear()
            }
        }

    @Test
    fun toggleStarUsesWriteSubmissionRunnerSurvivesPageCloseWithZeroRetryAndRollsBackOnFailure() =
        runBlocking {
            val writeCalls = AtomicInteger(0)
            val writeEntered = CompletableDeferred<Unit>()
            val releaseWrite = CompletableDeferred<Unit>()
            val writeFinished = CompletableDeferred<Boolean>()
            var shouldFail = false

            val starredRepo =
                object : StarredRepository {
                    override fun getAllStarred(): Flow<List<StarredRepoModel>> = flowOf(emptyList())

                    override suspend fun isStarred(repoId: Long): Boolean = false

                    override suspend fun verifyStarred(
                        owner: String,
                        repo: String,
                    ): Boolean? = null

                    override suspend fun setStarred(
                        owner: String,
                        repo: String,
                        starred: Boolean,
                    ): Result<Unit> {
                        val call = writeCalls.incrementAndGet()
                        if (call == 1) {
                            writeEntered.complete(Unit)
                            releaseWrite.await()
                            writeFinished.complete(true)
                            return Result.success(Unit)
                        }
                        return if (shouldFail) {
                            Result.failure(IllegalStateException("star write failed"))
                        } else {
                            Result.success(Unit)
                        }
                    }

                    override suspend fun syncStarredRepos(forceRefresh: Boolean): Result<Unit> = Result.success(Unit)

                    override suspend fun fetchStarredForUsername(username: String): Result<List<StarredRepoModel>> =
                        Result.success(emptyList())

                    override suspend fun getLastSyncTime(): Long? = null

                    override suspend fun needsSync(): Boolean = false
                }

            val runner = WriteSubmissionRunner(scope = appScope, timeoutMs = 5_000L)
            val vm1 =
                createDetailsViewModel(
                    detailsRepo = StubDetailsRepository(),
                    starredRepo = starredRepo,
                    loggedIn = true,
                    writeSubmissionRunner = runner,
                )
            val store1 = attachToStore(vm1)
            val collect1 = launch { vm1.state.collect {} }
            try {
                withTimeout(5_000L) {
                    while (vm1.state.value.repository == null) delay(10L)
                }
                vm1.onAction(DetailsAction.OnToggleStar)
                withTimeout(5_000L) { writeEntered.await() }

                collect1.cancel()
                store1.clear()
                releaseWrite.complete(Unit)
                assertTrue(withTimeout(5_000L) { writeFinished.await() })
                assertEquals(1, writeCalls.get(), "Star write must complete without retry after page teardown")
            } finally {
                collect1.cancel()
                store1.clear()
            }

            shouldFail = true
            val vm2 =
                createDetailsViewModel(
                    detailsRepo = StubDetailsRepository(),
                    starredRepo = starredRepo,
                    loggedIn = true,
                    writeSubmissionRunner = runner,
                )
            val store2 = attachToStore(vm2)
            val collect2 = launch { vm2.state.collect {} }
            try {
                withTimeout(5_000L) {
                    while (vm2.state.value.repository == null) delay(10L)
                }
                assertFalse(vm2.state.value.isStarred)
                vm2.onAction(DetailsAction.OnToggleStar)
                withTimeout(5_000L) {
                    while (writeCalls.get() < 2) delay(10L)
                }
                val rolledBack =
                    withTimeout(5_000L) {
                        vm2.state.first { !it.isStarred && writeCalls.get() >= 2 }
                    }
                assertEquals(2, writeCalls.get(), "Failed star write must not auto-retry")
                assertFalse(rolledBack.isStarred, "Failed star write must roll back optimistic state")
            } finally {
                collect2.cancel()
                store2.clear()
            }
        }

    @Test
    fun detailsMidFlightCancelAfterRepoPopulatedResetsLoadingAndResumesOnReenter() =
        runBlocking {
            val releaseCalls = AtomicInteger(0)
            val firstReleasesEntered = CompletableDeferred<Unit>()
            val firstReleasesCancelled = CompletableDeferred<Boolean>()
            val secondReleasesDone = CompletableDeferred<Unit>()

            val detailsRepo =
                StubDetailsRepository(
                    onGetAllReleases = { _ ->
                        if (releaseCalls.incrementAndGet() == 1) {
                            firstReleasesEntered.complete(Unit)
                            try {
                                delay(60_000L)
                            } catch (e: CancellationException) {
                                firstReleasesCancelled.complete(true)
                                throw e
                            }
                            emptyList()
                        } else {
                            secondReleasesDone.complete(Unit)
                            listOf(sampleRelease("v2.0.0"))
                        }
                    },
                )

            val vm = createDetailsViewModel(detailsRepo = detailsRepo)
            val store = attachToStore(vm)
            val collectJob = launch { vm.state.collect {} }
            try {
                withTimeout(5_000L) { firstReleasesEntered.await() }
                withTimeout(5_000L) { vm.state.first { it.repository != null && it.isLoading } }

                vm.cancelExclusiveReads()
                assertTrue(withTimeout(5_000L) { firstReleasesCancelled.await() })
                val paused = withTimeout(5_000L) { vm.state.first { !it.isLoading } }
                assertFalse(paused.isLoading, "Mid-flight cancel must reset isLoading even after repository is populated")

                vm.onSceneEntered()
                withTimeout(5_000L) { secondReleasesDone.await() }
                val resumed =
                    withTimeout(5_000L) {
                        vm.state.first { !it.isLoading && it.selectedRelease?.tagName == "v2.0.0" }
                    }
                assertEquals("v2.0.0", resumed.selectedRelease?.tagName)
                assertEquals(2, releaseCalls.get())
            } finally {
                collectJob.cancel()
                store.clear()
            }
        }

    @Test
    fun revalidateReleasesAndAutoTranslateCancelWhenDetailPaneTearsDown() =
        runBlocking {
            val revalidateCalls = AtomicInteger(0)
            val translateCalls = AtomicInteger(0)
            val revalidateEntered = CompletableDeferred<Unit>()
            val revalidateCancelled = CompletableDeferred<Boolean>()
            val translateEntered = CompletableDeferred<Unit>()
            val translateCancelled = CompletableDeferred<Boolean>()

            val staleCached =
                CachedReleases(
                    releases = listOf(sampleRelease("v1.0.0")),
                    cachedAtEpochMs = 1_000L,
                )
            val detailsRepo =
                StubDetailsRepository(
                    onGetReadme = { Triple("# Detailed documentation in English", "en", "README.md") },
                    onGetCachedReleases = { staleCached },
                    onGetAllReleases = { bypassCache ->
                        if (bypassCache) {
                            revalidateCalls.incrementAndGet()
                            revalidateEntered.complete(Unit)
                            try {
                                delay(60_000L)
                            } catch (e: CancellationException) {
                                revalidateCancelled.complete(true)
                                throw e
                            }
                        }
                        staleCached.releases
                    },
                )
            val translationRepo =
                StubTranslationRepository(
                    onTranslate = { text, _ ->
                        translateCalls.incrementAndGet()
                        translateEntered.complete(Unit)
                        try {
                            delay(60_000L)
                        } catch (e: CancellationException) {
                            translateCancelled.complete(true)
                            throw e
                        }
                        TranslationResult(translatedText = text, detectedSourceLanguage = "en")
                    },
                )

            val vm =
                createDetailsViewModel(
                    detailsRepo = detailsRepo,
                    autoTranslateEnabled = true,
                    translationRepo = translationRepo,
                )
            val store = attachToStore(vm)
            val collectJob = launch { vm.state.collect {} }
            try {
                withTimeout(5_000L) { revalidateEntered.await() }
                withTimeout(5_000L) { translateEntered.await() }

                vm.cancelExclusiveReads()
                assertTrue(withTimeout(5_000L) { revalidateCancelled.await() })
                assertTrue(withTimeout(5_000L) { translateCancelled.await() })

                delay(50L)
                val translateCallsBeforeReturn = translateCalls.get()
                vm.onSceneEntered()
                withTimeout(5_000L) {
                    while (revalidateCalls.get() < 2 || translateCalls.get() == translateCallsBeforeReturn) delay(10L)
                }
            } finally {
                collectJob.cancel()
                store.clear()
            }
        }

    @Test
    fun toggleStarDoubleTapDuringAuthCheckSuspendDoesNotTearOptimisticState() =
        runBlocking {
            val authCheckEntered = CompletableDeferred<Unit>()
            val releaseAuthCheck = CompletableDeferred<Unit>()
            val writeCalls = AtomicInteger(0)
            val writeEntered = CompletableDeferred<Unit>()
            val releaseWrite = CompletableDeferred<Unit>()
            val writeDone = CompletableDeferred<Unit>()

            val suspendingSession =
                object : UserSessionRepository {
                    override fun isUserLoggedIn(): Flow<Boolean> = MutableStateFlow(true)

                    override fun getUser(): Flow<UserProfile?> = MutableStateFlow(null)

                    override suspend fun isCurrentlyUserLoggedIn(): Boolean {
                        authCheckEntered.complete(Unit)
                        releaseAuthCheck.await()
                        return true
                    }

                    override val lastKnownSession: SessionSnapshot? = null

                    override suspend fun primeSession() = Unit

                    override fun clearLastKnownSession() = Unit

                    override val sessionExpiredEvent = MutableSharedFlow<Unit>()

                    override suspend fun notifySessionExpired(tokenKey: String?) = Unit

                    override suspend fun notifyRequestSucceeded(tokenKey: String?) = Unit

                    override suspend fun logout() = Unit
                }

            val starredRepo =
                object : StarredRepository {
                    override fun getAllStarred(): Flow<List<StarredRepoModel>> = flowOf(emptyList())

                    override suspend fun isStarred(repoId: Long): Boolean = false

                    override suspend fun verifyStarred(
                        owner: String,
                        repo: String,
                    ): Boolean? = null

                    override suspend fun setStarred(
                        owner: String,
                        repo: String,
                        starred: Boolean,
                    ): Result<Unit> {
                        writeCalls.incrementAndGet()
                        writeEntered.complete(Unit)
                        releaseWrite.await()
                        writeDone.complete(Unit)
                        return Result.success(Unit)
                    }

                    override suspend fun syncStarredRepos(forceRefresh: Boolean): Result<Unit> = Result.success(Unit)

                    override suspend fun fetchStarredForUsername(username: String): Result<List<StarredRepoModel>> =
                        Result.success(emptyList())

                    override suspend fun getLastSyncTime(): Long? = null

                    override suspend fun needsSync(): Boolean = false
                }

            val runner = WriteSubmissionRunner(scope = appScope, timeoutMs = 5_000L)
            val vm =
                createDetailsViewModel(
                    detailsRepo = StubDetailsRepository(),
                    starredRepo = starredRepo,
                    loggedIn = true,
                    writeSubmissionRunner = runner,
                    sessionRepoOverride = suspendingSession,
                )
            val store = attachToStore(vm)
            val collectJob = launch { vm.state.collect {} }
            try {
                withTimeout(5_000L) { vm.state.first { it.repository != null } }
                assertFalse(vm.state.value.isStarred)

                vm.onAction(DetailsAction.OnToggleStar)
                withTimeout(5_000L) { authCheckEntered.await() }
                // Second tap arrives inside the suspend window before writeRunner.submit claims the key.
                vm.onAction(DetailsAction.OnToggleStar)

                releaseAuthCheck.complete(Unit)
                withTimeout(5_000L) { writeEntered.await() }
                // Third tap arrives while the write is actively in flight.
                vm.onAction(DetailsAction.OnToggleStar)

                releaseWrite.complete(Unit)
                withTimeout(5_000L) { writeDone.await() }
                withTimeout(5_000L) {
                    while (runner.isInFlight("star:acme/app")) delay(10L)
                }
                val settled = withTimeout(5_000L) { vm.state.first { it.isStarred } }
                assertEquals(1, writeCalls.get(), "Concurrent star taps must only trigger one write")
                assertTrue(settled.isStarred, "Optimistic starred state must stay true without flip-flop tearing")
            } finally {
                collectJob.cancel()
                store.clear()
            }
        }

    @Suppress("LongParameterList")
    private fun createDetailsViewModel(
        detailsRepo: DetailsRepository,
        installedApps: List<InstalledApp> = emptyList(),
        starredRepo: StarredRepository? = null,
        loggedIn: Boolean = false,
        orchestrator: DownloadOrchestrator? = null,
        apkInspector: ApkInspector? = null,
        writeSubmissionRunner: WriteSubmissionRunner? = null,
        autoTranslateEnabled: Boolean = false,
        translationRepo: TranslationRepository = StubTranslationRepository(),
        sessionRepoOverride: UserSessionRepository? = null,
    ): DetailsViewModel {
        val installedRepo =
            Proxy.newProxyInstance(
                InstalledAppsRepository::class.java.classLoader,
                arrayOf(InstalledAppsRepository::class.java),
            ) { _, method, _ ->
                when (method.name) {
                    "getAllInstalledApps" -> flowOf(installedApps)
                    "getAppsByRepoIdAsFlow" -> flowOf(installedApps)
                    "getAppByRepoIdAsFlow" -> flowOf(installedApps.firstOrNull())
                    "getAppsByRepoId" -> installedApps
                    "getAppByRepoId" -> installedApps.firstOrNull()
                    "getAppByPackage" -> installedApps.firstOrNull()
                    else -> null
                }
            } as InstalledAppsRepository

        val favRepo =
            Proxy.newProxyInstance(
                FavouritesRepository::class.java.classLoader,
                arrayOf(FavouritesRepository::class.java),
            ) { _, method, _ ->
                when (method.name) {
                    "isFavorite" -> flowOf(false)
                    "getAllFavorites" -> flowOf(emptyList<Any>())
                    else -> null
                }
            } as FavouritesRepository

        val resolvedStarredRepo =
            starredRepo
                ?: Proxy.newProxyInstance(
                    StarredRepository::class.java.classLoader,
                    arrayOf(StarredRepository::class.java),
                ) { _, method, _ ->
                    when (method.name) {
                        "getAllStarred" -> flowOf(emptyList<Any>())
                        "isStarred" -> false
                        else -> null
                    }
                } as StarredRepository

        val tweaksRepo =
            Proxy.newProxyInstance(
                TweaksRepository::class.java.classLoader,
                arrayOf(TweaksRepository::class.java),
            ) { _, method, _ ->
                when (method.name) {
                    "getAutoTranslateEnabled" -> flowOf(autoTranslateEnabled)
                    "getAutoTranslateTargetLang" -> flowOf("zh")
                    "getAppLanguage" -> flowOf("zh")
                    "getShowPreReleases" -> flowOf(false)
                    "getShowAllPlatforms" -> flowOf(false)
                    "getDetailAutoLoadSections" -> flowOf(true)
                    else -> emptyFlow<Any>()
                }
            } as TweaksRepository

        val seenRepo =
            Proxy.newProxyInstance(
                SeenReposRepository::class.java.classLoader,
                arrayOf(SeenReposRepository::class.java),
            ) { _, method, _ ->
                when (method.name) {
                    "getAllSeenRepoIds" -> flowOf(emptySet<Long>())
                    else -> null
                }
            } as SeenReposRepository

        val externalImportRepo =
            Proxy.newProxyInstance(
                ExternalImportRepository::class.java.classLoader,
                arrayOf(ExternalImportRepository::class.java),
            ) { _, method, _ ->
                when (method.name) {
                    "pendingCandidateCountFlow" -> flowOf(0)
                    else -> null
                }
            } as ExternalImportRepository

        val reviewsRepo: ReviewsRepository = FakeReviewsRepository()

        val sessionRepo =
            sessionRepoOverride
                ?: object : UserSessionRepository {
                    override fun isUserLoggedIn(): Flow<Boolean> = MutableStateFlow(loggedIn)

                    override fun getUser(): Flow<UserProfile?> = MutableStateFlow(null)

                    override suspend fun isCurrentlyUserLoggedIn(): Boolean = loggedIn

                    override val lastKnownSession: SessionSnapshot? = null

                    override suspend fun primeSession() = Unit

                    override fun clearLastKnownSession() = Unit

                    override val sessionExpiredEvent = MutableSharedFlow<Unit>()

                    override suspend fun notifySessionExpired(tokenKey: String?) = Unit

                    override suspend fun notifyRequestSucceeded(tokenKey: String?) = Unit

                    override suspend fun logout() = Unit
                }

        val resolvedOrchestrator =
            orchestrator
                ?: object : DownloadOrchestrator {
                    override val downloads: StateFlow<Map<String, OrchestratedDownload>> = MutableStateFlow(emptyMap())

                    override fun observe(packageName: String): Flow<OrchestratedDownload?> = MutableStateFlow(null)

                    override suspend fun enqueue(spec: DownloadSpec): String = spec.packageName

                    override suspend fun downgradeToDeferred(packageName: String) = Unit

                    override suspend fun cancel(packageName: String) = Unit

                    override suspend fun resume(packageName: String) = Unit

                    override suspend fun retry(packageName: String) = Unit

                    override suspend fun discard(packageName: String) = Unit

                    override suspend fun installPending(packageName: String) = null

                    override fun dismiss(packageName: String) = Unit
                }

        val packageMonitor =
            object : PackageMonitor {
                override suspend fun isPackageInstalled(packageName: String): Boolean = installedApps.any { it.packageName == packageName }

                override suspend fun getInstalledPackageInfo(packageName: String): SystemPackageInfo? = null

                override suspend fun getAllInstalledPackageNames(): Set<String> = installedApps.map { it.packageName }.toSet()

                override suspend fun getAllInstalledApps(): List<DeviceApp> = emptyList()

                override fun canEnumerateInstalledPackages(): Boolean = true
            }

        val logger =
            object : KomiStoreLogger {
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

        val serializer =
            object : SystemInstallSerializer {
                override suspend fun awaitFreeAndMarkPending(
                    packageName: String,
                    timeoutMs: Long,
                ) = Unit

                override fun markCompleted(packageName: String) = Unit

                override fun onAppResumed() = Unit
            }

        val installer =
            Proxy.newProxyInstance(
                Installer::class.java.classLoader,
                arrayOf(Installer::class.java),
            ) { _, method, _ ->
                when (method.name) {
                    "detectSystemArchitecture" -> SystemArchitecture.AARCH64

                    "isObtainiumInstalled",
                    "isAppManagerInstalled",
                    "isAssetInstallable",
                    "openApp",
                    -> false

                    else -> null
                }
            } as Installer
        val browserHelper =
            Proxy.newProxyInstance(
                BrowserHelper::class.java.classLoader,
                arrayOf(BrowserHelper::class.java),
            ) { _, _, _ -> Unit } as BrowserHelper
        val shareManager =
            Proxy.newProxyInstance(
                ShareManager::class.java.classLoader,
                arrayOf(ShareManager::class.java),
            ) { _, _, _ -> Unit } as ShareManager
        val installationManager =
            Proxy.newProxyInstance(
                InstallationManager::class.java.classLoader,
                arrayOf(InstallationManager::class.java),
            ) { _, _, _ -> null } as InstallationManager
        val attestationVerifier =
            Proxy.newProxyInstance(
                AttestationVerifier::class.java.classLoader,
                arrayOf(AttestationVerifier::class.java),
            ) { _, _, _ -> null } as AttestationVerifier
        val resolvedApkInspector =
            apkInspector
                ?: object : ApkInspector {
                    override suspend fun inspectFile(filePath: String): ApkInspection? = null

                    override suspend fun inspectInstalled(packageName: String): ApkInspection? = null
                }

        return DetailsViewModel(
            repositoryId = 42L,
            ownerParam = "acme",
            repoParam = "app",
            sourceHostParam = null,
            detailsRepository = detailsRepo,
            installer = installer,
            platform = Platform.ANDROID,
            helper = browserHelper,
            shareManager = shareManager,
            installedAppsRepository = installedRepo,
            favouritesRepository = favRepo,
            starredRepository = resolvedStarredRepo,
            packageMonitor = packageMonitor,
            syncInstalledAppsUseCase = SyncInstalledAppsUseCase(packageMonitor, installedRepo, Platform.ANDROID, logger),
            translationRepository = translationRepo,
            logger = logger,
            isComingFromUpdate = false,
            tweaksRepository = tweaksRepo,
            seenReposRepository = seenRepo,
            installationManager = installationManager,
            attestationVerifier = attestationVerifier,
            downloadOrchestrator = resolvedOrchestrator,
            externalImportRepository = externalImportRepo,
            apkInspector = resolvedApkInspector,
            systemInstallSerializer = serializer,
            userSessionRepository = sessionRepo,
            reviewsRepository = reviewsRepo,
            appScope = appScope,
            packageNameParam = null,
            gatewayStatusObserver = null,
            writeSubmissionRunner = writeSubmissionRunner,
        )
    }

    private fun attachToStore(vm: ViewModel): ViewModelStore {
        val store = ViewModelStore()
        val factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(
                    modelClass: KClass<T>,
                    extras: CreationExtras,
                ): T = vm as T
            }
        ViewModelProvider.create(store, factory)[vm::class]
        return store
    }

    private companion object {
        fun sampleRepo(): GithubRepoSummary =
            GithubRepoSummary(
                id = 42L,
                name = "app",
                fullName = "acme/app",
                owner = GithubUser(1L, "acme", "https://example.invalid/a.png", "https://github.com/acme"),
                description = "demo",
                defaultBranch = "main",
                htmlUrl = "https://github.com/acme/app",
                stargazersCount = 10,
                forksCount = 1,
                language = "Kotlin",
                topics = emptyList(),
                releasesUrl = "",
                updatedAt = "2026-01-01T00:00:00Z",
            )

        fun sampleInstalledApp(): InstalledApp =
            InstalledApp(
                packageName = "com.acme.app",
                repoId = 42L,
                repoName = "app",
                repoOwner = "acme",
                repoOwnerAvatarUrl = "https://example.invalid/a.png",
                repoDescription = "demo",
                primaryLanguage = "Kotlin",
                repoUrl = "https://github.com/acme/app",
                installedVersion = "1.0.0",
                installedAssetName = "app.apk",
                installedAssetUrl = "https://example.invalid/app.apk",
                latestVersion = "1.0.0",
                latestAssetName = "app.apk",
                latestAssetUrl = "https://example.invalid/app.apk",
                latestAssetSize = 1024L,
                appName = "Acme App",
                installSource = InstallSource.THIS_APP,
                installedAt = 1L,
                lastCheckedAt = 1L,
                lastUpdatedAt = 1L,
                isUpdateAvailable = false,
                signingFingerprint = null,
                systemArchitecture = "arm64-v8a",
                fileExtension = "apk",
            )

        fun sampleRelease(tagName: String): GithubRelease =
            GithubRelease(
                id = tagName.hashCode().toLong(),
                tagName = tagName,
                name = tagName,
                publishedAt = "2026-01-01T00:00:00Z",
                description = "Release notes for $tagName",
                assets = emptyList(),
                tarballUrl = "",
                zipballUrl = "",
                htmlUrl = "https://github.com/acme/app/releases/tag/$tagName",
            )
    }
}

private class FakeReviewsRepository : ReviewsRepository {
    override val changes: Flow<ReviewTarget> = emptyFlow()

    override suspend fun getReviews(
        target: ReviewTarget,
        sort: ReviewSort,
        rating: Int?,
        page: Int,
    ): Result<ReviewsPage> =
        Result.success(
            ReviewsPage(
                summary = RatingSummary(average = null, count = 0, histogram = emptyMap()),
                reviews = emptyList(),
                page = page,
                hasMore = false,
            ),
        )

    override suspend fun getSummaries(targets: List<ReviewTarget>): Result<Map<ReviewTarget, RepoRating>> = Result.success(emptyMap())

    override suspend fun getMine(target: ReviewTarget): Result<MyReviewState> =
        Result.success(
            MyReviewState(
                review = null,
                votes = emptyMap(),
                canReview = false,
                cannotReviewReason = null,
                canReply = false,
                isModerator = false,
            ),
        )

    override suspend fun submit(
        target: ReviewTarget,
        draft: ReviewDraft,
    ): Result<Review> = Result.failure(UnsupportedOperationException())

    override suspend fun deleteMine(target: ReviewTarget): Result<Unit> = Result.success(Unit)

    override suspend fun setVote(
        reviewId: String,
        vote: ReviewVote?,
    ): Result<Unit> = Result.success(Unit)

    override suspend fun report(
        reviewId: String,
        reason: ReportReason,
        note: String?,
    ): Result<Unit> = Result.success(Unit)

    override suspend fun reply(
        reviewId: String,
        text: String,
    ): Result<ReviewReply> = Result.failure(UnsupportedOperationException())

    override suspend fun deleteReply(reviewId: String): Result<Unit> = Result.success(Unit)

    override suspend fun getModerationQueue(
        status: ModerationStatus,
        page: Int,
    ): Result<ModerationPage> = Result.success(ModerationPage(items = emptyList(), page = page, hasMore = false))

    override suspend fun moderate(
        reviewId: String,
        decision: ModerationDecision,
    ): Result<Unit> = Result.success(Unit)

    override suspend fun setBanned(
        githubId: Long,
        banned: Boolean,
    ): Result<Unit> = Result.success(Unit)
}

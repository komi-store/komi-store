package zed.rainxch.apps.presentation

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zed.rainxch.apps.domain.model.GithubRepoInfo
import zed.rainxch.apps.domain.model.ImportResult
import zed.rainxch.apps.domain.repository.AppsRepository
import zed.rainxch.apps.presentation.mappers.toUi
import zed.rainxch.core.domain.helpers.ShareManager
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.model.account.github.GithubRelease
import zed.rainxch.core.domain.model.announcement.AnnouncementCategory
import zed.rainxch.core.domain.model.apk.ApkPackageInfo
import zed.rainxch.core.domain.model.appearance.AccentId
import zed.rainxch.core.domain.model.appearance.AppPersonality
import zed.rainxch.core.domain.model.appearance.AppTheme
import zed.rainxch.core.domain.model.appearance.ContentWidth
import zed.rainxch.core.domain.model.appearance.FontTheme
import zed.rainxch.core.domain.model.appearance.MangaPaperId
import zed.rainxch.core.domain.model.installation.DeviceApp
import zed.rainxch.core.domain.model.installation.DownloadProgress
import zed.rainxch.core.domain.model.installation.InstallSource
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.installation.InstallerAttribution
import zed.rainxch.core.domain.model.installation.InstallerType
import zed.rainxch.core.domain.model.installation.ParkedInstallDisposal
import zed.rainxch.core.domain.model.installation.SystemPackageInfo
import zed.rainxch.core.domain.model.repository.DiscoveryPlatform
import zed.rainxch.core.domain.model.reviews.ModerationDecision
import zed.rainxch.core.domain.model.reviews.ModerationPage
import zed.rainxch.core.domain.model.reviews.ModerationStatus
import zed.rainxch.core.domain.model.reviews.MyReviewState
import zed.rainxch.core.domain.model.reviews.RepoRating
import zed.rainxch.core.domain.model.reviews.ReportReason
import zed.rainxch.core.domain.model.reviews.Review
import zed.rainxch.core.domain.model.reviews.ReviewDraft
import zed.rainxch.core.domain.model.reviews.ReviewReply
import zed.rainxch.core.domain.model.reviews.ReviewSort
import zed.rainxch.core.domain.model.reviews.ReviewTarget
import zed.rainxch.core.domain.model.reviews.ReviewVote
import zed.rainxch.core.domain.model.reviews.ReviewsPage
import zed.rainxch.core.domain.model.settings.TranslationProvider
import zed.rainxch.core.domain.model.smart_detect.MatchingPreview
import zed.rainxch.core.domain.model.system.Platform
import zed.rainxch.core.domain.model.system.SystemArchitecture
import zed.rainxch.core.domain.network.AssetIdentity
import zed.rainxch.core.domain.network.Downloader
import zed.rainxch.core.domain.repository.ExternalImportRepository
import zed.rainxch.core.domain.repository.InstalledAppsRepository
import zed.rainxch.core.domain.repository.ReviewsRepository
import zed.rainxch.core.domain.repository.TweaksRepository
import zed.rainxch.core.domain.system.DownloadOrchestrator
import zed.rainxch.core.domain.system.DownloadSpec
import zed.rainxch.core.domain.system.ExternalAppCandidate
import zed.rainxch.core.domain.system.ExternalDecisionSnapshot
import zed.rainxch.core.domain.system.InstallOutcome
import zed.rainxch.core.domain.system.Installer
import zed.rainxch.core.domain.system.InstallerInfoExtractor
import zed.rainxch.core.domain.system.OrchestratedDownload
import zed.rainxch.core.domain.system.PackageMonitor
import zed.rainxch.core.domain.system.RepoMatchResult
import zed.rainxch.core.domain.system.RepoMatchSuggestion
import zed.rainxch.core.domain.system.ScanResult
import zed.rainxch.core.domain.system.SystemInstallSerializer
import zed.rainxch.core.domain.use_cases.SyncInstalledAppsUseCase
import zed.rainxch.core.domain.utils.ResolvedRelease
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AppsUnlinkViewModelTest {
    @Test
    fun requesting_unlink_sets_pending_app_without_deleting_or_uninstalling() =
        runBlocking {
            val h = createHarness()
            val collectJob = launch(Dispatchers.Default) { h.viewModel.state.collect {} }
            try {
                val app = sampleApp().toUi()
                h.viewModel.onAction(AppsAction.OnUnlinkApp(app))

                awaitCondition { h.viewModel.state.value.appPendingUnlink == app }
                assertEquals(app, h.viewModel.state.value.appPendingUnlink)
                assertTrue(h.installedAppsRepo.deletedPackages.isEmpty())
                assertTrue(h.externalImportRepo.unlinkedPackages.isEmpty())
                assertTrue(h.installer.uninstalledPackages.isEmpty())
            } finally {
                collectJob.cancel()
                h.close()
            }
        }

    @Test
    fun dismissing_unlink_dialog_clears_pending_app_without_unlinking() =
        runBlocking {
            val h = createHarness()
            val collectJob = launch(Dispatchers.Default) { h.viewModel.state.collect {} }
            try {
                val app = sampleApp().toUi()
                h.viewModel.onAction(AppsAction.OnUnlinkApp(app))
                awaitCondition { h.viewModel.state.value.appPendingUnlink == app }

                h.viewModel.onAction(AppsAction.OnDismissUnlinkDialog)

                awaitCondition { h.viewModel.state.value.appPendingUnlink == null }
                assertNull(h.viewModel.state.value.appPendingUnlink)
                assertTrue(h.installedAppsRepo.deletedPackages.isEmpty())
                assertTrue(h.externalImportRepo.unlinkedPackages.isEmpty())
                assertTrue(h.installer.uninstalledPackages.isEmpty())
            } finally {
                collectJob.cancel()
                h.close()
            }
        }

    @Test
    fun confirming_unlink_removes_tracking_without_uninstalling_system_package() =
        runBlocking {
            val systemPackage = sampleApp(packageName = "com.android.packageinstaller")
            val h = createHarness(initialApps = listOf(systemPackage))
            try {
                val collectJob = launch { h.viewModel.state.collect {} }
                awaitCondition {
                    h.viewModel.state.value.apps
                        .any { it.installedApp.packageName == systemPackage.packageName }
                }

                val uiApp = systemPackage.toUi()
                h.viewModel.onAction(AppsAction.OnUnlinkApp(uiApp))
                h.viewModel.onAction(AppsAction.OnUnlinkConfirmed(uiApp))

                val event = withTimeout(5_000L) { h.viewModel.events.first() }
                assertIs<AppsEvent.ShowSuccess>(event)
                assertNull(h.viewModel.state.value.appPendingUnlink)
                assertEquals(listOf(systemPackage.packageName), h.orchestrator.discardedPackages)
                assertEquals(listOf(systemPackage.packageName), h.externalImportRepo.unlinkedPackages)
                assertEquals(listOf(systemPackage.packageName), h.installedAppsRepo.deletedPackages)
                assertTrue(h.installer.uninstalledPackages.isEmpty())
                assertTrue(h.installedAppsRepo.transactionCount > 0)

                awaitCondition {
                    h.viewModel.state.value.apps
                        .none { it.installedApp.packageName == systemPackage.packageName }
                }
                collectJob.cancel()
            } finally {
                h.close()
            }
        }

    @Test
    fun confirming_unlink_discards_parked_file_when_pending_path_is_present() =
        runBlocking {
            val parkedPath = "/tmp/test-parked.apk"
            val app = sampleApp(pendingInstallFilePath = parkedPath)
            val h = createHarness(initialApps = listOf(app))
            try {
                val uiApp = app.toUi()
                h.viewModel.onAction(AppsAction.OnUnlinkConfirmed(uiApp))

                val event = withTimeout(5_000L) { h.viewModel.events.first() }
                assertIs<AppsEvent.ShowSuccess>(event)
                val expected: List<Pair<String, String?>> = listOf(app.packageName to parkedPath)
                assertEquals(
                    expected,
                    h.installedAppsRepo.discardedParkedCalls,
                )
                assertEquals(listOf(app.packageName), h.installedAppsRepo.deletedPackages)
            } finally {
                h.close()
            }
        }

    @Test
    fun confirming_unlink_emits_error_when_repository_delete_fails() =
        runBlocking {
            val app = sampleApp()
            val h = createHarness(initialApps = listOf(app))
            h.installedAppsRepo.throwOnDelete = true
            try {
                val uiApp = app.toUi()
                h.viewModel.onAction(AppsAction.OnUnlinkConfirmed(uiApp))

                val event = withTimeout(5_000L) { h.viewModel.events.first() }
                assertIs<AppsEvent.ShowError>(event)
                assertNull(h.viewModel.state.value.appPendingUnlink)
                assertTrue(h.installer.uninstalledPackages.isEmpty())
            } finally {
                h.close()
            }
        }

    private suspend fun awaitCondition(condition: () -> Boolean) {
        withTimeout(5_000L) {
            while (!condition()) {
                delay(10L)
            }
        }
    }

    private fun sampleApp(
        packageName: String = "com.example.systemapp",
        pendingInstallFilePath: String? = null,
    ) = InstalledApp(
        packageName = packageName,
        repoId = 42L,
        repoName = "app-repo",
        repoOwner = "owner",
        repoOwnerAvatarUrl = "",
        repoDescription = null,
        primaryLanguage = null,
        repoUrl = "https://github.com/owner/app-repo",
        installedVersion = "1.0.0",
        installedAssetName = "app.apk",
        installedAssetUrl = null,
        latestVersion = "2.0.0",
        latestAssetName = "app.apk",
        latestAssetUrl = "https://github.com/owner/app-repo/releases/download/2.0.0/app.apk",
        latestAssetSize = 1024L,
        appName = "System App",
        installSource = InstallSource.THIS_APP,
        installedAt = 100L,
        lastCheckedAt = System.currentTimeMillis(),
        lastUpdatedAt = 100L,
        isUpdateAvailable = true,
        signingFingerprint = null,
        systemArchitecture = "arm64-v8a",
        fileExtension = "apk",
        pendingInstallFilePath = pendingInstallFilePath,
    )

    private class Harness(
        val viewModel: AppsViewModel,
        val installedAppsRepo: FakeInstalledAppsRepository,
        val externalImportRepo: FakeExternalImportRepository,
        val installer: FakeInstaller,
        val orchestrator: FakeDownloadOrchestrator,
        private val scope: CoroutineScope,
    ) {
        fun close() {
            scope.cancel()
        }
    }

    private fun createHarness(initialApps: List<InstalledApp> = emptyList()): Harness {
        val appsFlow = MutableStateFlow(initialApps)
        val installedAppsRepo = FakeInstalledAppsRepository(appsFlow)
        val appsRepo = FakeAppsRepository(appsFlow)
        val externalImportRepo = FakeExternalImportRepository()
        val installer = FakeInstaller()
        val orchestrator = FakeDownloadOrchestrator()
        val packageMonitor = FakePackageMonitor(initialApps.map { it.packageName }.toSet())
        val logger = FakeLogger()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val syncUseCase =
            SyncInstalledAppsUseCase(
                packageMonitor = packageMonitor,
                installedAppsRepository = installedAppsRepo,
                platform = Platform.ANDROID,
                logger = logger,
            )
        val vm =
            AppsViewModel(
                appsRepository = appsRepo,
                installer = installer,
                downloader = FakeDownloader(),
                installedAppsRepository = installedAppsRepo,
                syncInstalledAppsUseCase = syncUseCase,
                logger = logger,
                shareManager = FakeShareManager(),
                tweaksRepository = FakeTweaksRepository(),
                downloadOrchestrator = orchestrator,
                externalImportRepository = externalImportRepo,
                systemInstallSerializer = FakeSystemInstallSerializer(),
                reviewsRepository = FakeReviewsRepository(),
                appScope = scope,
            )
        return Harness(vm, installedAppsRepo, externalImportRepo, installer, orchestrator, scope)
    }

    private class FakeInstalledAppsRepository(
        private val appsFlow: MutableStateFlow<List<InstalledApp>>,
    ) : InstalledAppsRepository {
        val deletedPackages = mutableListOf<String>()
        val discardedParkedCalls = mutableListOf<Pair<String, String?>>()
        var transactionCount = 0
        var throwOnDelete = false

        override fun getAllInstalledApps(): Flow<List<InstalledApp>> = appsFlow

        override fun getAppsWithUpdates(): Flow<List<InstalledApp>> = emptyFlow()

        override fun getUpdateCount(): Flow<Int> = flowOf(0)

        override suspend fun getAppByPackage(packageName: String): InstalledApp? =
            appsFlow.value.firstOrNull { it.packageName == packageName }

        override suspend fun getAppByRepoId(repoId: Long): InstalledApp? = null

        override fun getAppByRepoIdAsFlow(repoId: Long): Flow<InstalledApp?> = flowOf(null)

        override suspend fun getAppsByRepoId(repoId: Long): List<InstalledApp> = emptyList()

        override fun getAppsByRepoIdAsFlow(repoId: Long): Flow<List<InstalledApp>> = emptyFlow()

        override suspend fun isAppInstalled(repoId: Long): Boolean = false

        override suspend fun saveInstalledApp(app: InstalledApp) = Unit

        override suspend fun deleteInstalledApp(packageName: String) {
            if (throwOnDelete) error("Simulated delete failure")
            deletedPackages += packageName
            appsFlow.value = appsFlow.value.filterNot { it.packageName == packageName }
        }

        override suspend fun checkForUpdates(packageName: String): Boolean = false

        override suspend fun checkForUpdatesWithReleases(
            packageName: String,
            releases: List<GithubRelease>,
        ): Boolean = false

        override suspend fun resolveTrackedRelease(packageName: String): ResolvedRelease? = null

        override suspend fun checkAllForUpdates() = Unit

        override suspend fun updateAppVersion(
            packageName: String,
            newTag: String,
            newReleaseId: Long?,
            newAssetId: Long?,
            newAssetDigest: String?,
            newReleasePublishedAt: String?,
            newAssetName: String?,
            newAssetUrl: String?,
            newVersionName: String,
            newVersionCode: Long,
            signingFingerprint: String?,
            isPendingInstall: Boolean,
        ) = Unit

        override suspend fun clearInstallBinding(packageName: String) = Unit

        override suspend fun updateApp(app: InstalledApp) = Unit

        override suspend fun updateInstalledVersion(
            packageName: String,
            installedVersion: String,
            installedVersionName: String?,
            installedVersionCode: Long,
            isUpdateAvailable: Boolean,
        ) = Unit

        override suspend fun updateSigningFingerprint(
            packageName: String,
            signingFingerprint: String,
        ) = Unit

        override suspend fun updatePendingStatus(
            packageName: String,
            isPending: Boolean,
        ) = Unit

        override suspend fun setIncludePreReleases(
            packageName: String,
            enabled: Boolean,
        ) = Unit

        override suspend fun setUpdateCheckEnabled(
            packageName: String,
            enabled: Boolean,
        ) = Unit

        override suspend fun setAssetFilter(
            packageName: String,
            regex: String?,
            fallbackToOlderReleases: Boolean,
        ) = Unit

        override suspend fun setPreferredVariant(
            packageName: String,
            variant: String?,
            tokens: String?,
            glob: String?,
            pickedIndex: Int?,
            siblingCount: Int?,
        ) = Unit

        override suspend fun clearPreferredVariant(packageName: String) = Unit

        override suspend fun setSkippedReleaseTag(
            packageName: String,
            tag: String?,
        ) = Unit

        override fun getAppsWithSkippedReleaseTag(): Flow<List<InstalledApp>> = emptyFlow()

        override suspend fun setPendingInstallFilePath(
            packageName: String,
            path: String?,
            version: String?,
            assetName: String?,
        ) = Unit

        override suspend fun markAwaitingInstall(
            packageName: String,
            path: String,
            version: String?,
            assetName: String?,
            releaseId: Long?,
            assetId: Long?,
            releasePublishedAt: String?,
            assetDigest: String?,
        ) = Unit

        override suspend fun discardParkedInstall(
            packageName: String,
            expectedPath: String?,
        ): ParkedInstallDisposal {
            discardedParkedCalls += packageName to expectedPath
            return ParkedInstallDisposal.Discarded
        }

        override suspend fun previewMatchingAssets(
            owner: String,
            repo: String,
            regex: String?,
            includePreReleases: Boolean,
            fallbackToOlderReleases: Boolean,
        ): MatchingPreview = MatchingPreview(release = null, matchedAssets = emptyList())

        override suspend fun <R> executeInTransaction(block: suspend () -> R): R {
            transactionCount++
            return block()
        }
    }

    private class FakeAppsRepository(
        private val appsFlow: Flow<List<InstalledApp>>,
    ) : AppsRepository {
        override suspend fun getApps(): Flow<List<InstalledApp>> = appsFlow

        override suspend fun openApp(
            installedApp: InstalledApp,
            onCantLaunchApp: () -> Unit,
        ) = Unit

        override suspend fun getLatestRelease(
            owner: String,
            repo: String,
            includePreReleases: Boolean,
            sourceHost: String?,
        ): GithubRelease? = null

        override suspend fun getDeviceApps(): List<DeviceApp> = emptyList()

        override suspend fun getTrackedPackageNames(): Set<String> = emptySet()

        override suspend fun fetchRepoInfo(
            owner: String,
            repo: String,
            sourceHost: String?,
        ): GithubRepoInfo? = null

        override suspend fun linkAppToRepo(
            deviceApp: DeviceApp,
            repoInfo: GithubRepoInfo,
            assetFilterRegex: String?,
            fallbackToOlderReleases: Boolean,
            pickedAssetName: String?,
            pickedAssetSiblingCount: Int,
            pickedAssetReleaseTag: String?,
            preferredAssetVariant: String?,
            preferredAssetTokens: String?,
            assetGlobPattern: String?,
            pickedAssetIndex: Int?,
            sourceHost: String?,
        ) = Unit

        override suspend fun exportApps(): String = "{}"

        override suspend fun exportObtainium(): String = "{}"

        override suspend fun importApps(json: String): ImportResult = ImportResult()
    }

    private class FakeExternalImportRepository : ExternalImportRepository {
        val unlinkedPackages = mutableListOf<String>()

        override fun pendingCandidatesFlow(): Flow<List<ExternalAppCandidate>> = flowOf(emptyList())

        override fun pendingCandidateCountFlow(): Flow<Int> = flowOf(0)

        override suspend fun scheduleInitialScanIfNeeded() = Unit

        override suspend fun runFullScan(includeUnverified: Boolean): ScanResult = ScanResult(0, 0, 0, 0, 0L, true)

        override suspend fun runDeltaScan(changedPackageNames: Set<String>): ScanResult = ScanResult(0, 0, 0, 0, 0L, true)

        override suspend fun resolveMatches(candidates: List<ExternalAppCandidate>): List<RepoMatchResult> = emptyList()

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

        override suspend fun unlink(packageName: String) {
            unlinkedPackages += packageName
        }

        override suspend fun snapshotDecision(packageName: String): ExternalDecisionSnapshot? = null

        override suspend fun restoreDecision(snapshot: ExternalDecisionSnapshot) = Unit

        override suspend fun rescanSinglePackage(packageName: String): RepoMatchResult? = null

        override suspend fun searchRepos(query: String): Result<List<RepoMatchSuggestion>> = Result.success(emptyList())

        override suspend fun syncSigningFingerprintSeed() = Unit

        override suspend fun pruneExpiredSkips() = Unit

        override suspend fun isPermissionGranted(): Boolean = true
    }

    private class FakeInstaller : Installer {
        val uninstalledPackages = mutableListOf<String>()

        override suspend fun isSupported(extOrMime: String): Boolean = true

        override suspend fun ensurePermissionsOrThrow(extOrMime: String) = Unit

        override suspend fun install(
            filePath: String,
            extOrMime: String,
        ): InstallOutcome = InstallOutcome.COMPLETED

        override fun uninstall(packageName: String) {
            uninstalledPackages += packageName
        }

        override fun isAssetInstallable(assetName: String): Boolean = assetName.endsWith(".apk")

        override fun choosePrimaryAsset(assets: List<GithubAsset>): GithubAsset? = assets.firstOrNull()

        override fun detectSystemArchitecture(): SystemArchitecture = SystemArchitecture.AARCH64

        override fun isObtainiumInstalled(): Boolean = false

        override fun openInObtainium(
            repoOwner: String,
            repoName: String,
            onOpenInstaller: () -> Unit,
        ) = Unit

        override fun isAppManagerInstalled(): Boolean = false

        override fun openInAppManager(
            filePath: String,
            onOpenInstaller: () -> Unit,
        ) = Unit

        override fun getApkInfoExtractor(): InstallerInfoExtractor =
            object : InstallerInfoExtractor {
                override suspend fun extractPackageInfo(filePath: String): ApkPackageInfo? = null
            }

        override fun openApp(packageName: String): Boolean = false

        override fun openWithExternalInstaller(filePath: String) = Unit
    }

    private class FakeDownloadOrchestrator : DownloadOrchestrator {
        val discardedPackages = mutableListOf<String>()
        override val downloads: StateFlow<Map<String, OrchestratedDownload>> =
            MutableStateFlow(emptyMap())

        override fun observe(packageName: String): Flow<OrchestratedDownload?> = flowOf(null)

        override suspend fun enqueue(spec: DownloadSpec): String = spec.packageName

        override suspend fun downgradeToDeferred(packageName: String) = Unit

        override suspend fun cancel(packageName: String) = Unit

        override suspend fun resume(packageName: String) = Unit

        override suspend fun retry(packageName: String) = Unit

        override suspend fun discard(packageName: String) {
            discardedPackages += packageName
        }

        override suspend fun installPending(packageName: String): InstallOutcome? = null

        override fun dismiss(packageName: String) = Unit
    }

    private class FakePackageMonitor(
        private val installed: Set<String>,
    ) : PackageMonitor {
        override suspend fun isPackageInstalled(packageName: String): Boolean = packageName in installed

        override suspend fun getInstalledPackageInfo(packageName: String): SystemPackageInfo? =
            if (packageName in installed) {
                SystemPackageInfo(
                    packageName = packageName,
                    versionName = "1.0.0",
                    versionCode = 1L,
                    isInstalled = true,
                    signingFingerprint = null,
                    apkPath = null,
                )
            } else {
                null
            }

        override suspend fun getAllInstalledPackageNames(): Set<String> = installed

        override suspend fun getAllInstalledApps(): List<DeviceApp> = emptyList()

        override fun canEnumerateInstalledPackages(): Boolean = true
    }

    private class FakeDownloader : Downloader {
        override fun download(
            url: String,
            suggestedFileName: String?,
            bypassMirror: Boolean,
            identity: AssetIdentity?,
        ): Flow<DownloadProgress> = emptyFlow()

        override suspend fun saveToFile(
            url: String,
            suggestedFileName: String?,
        ): String = ""

        override suspend fun getDownloadedFilePath(fileName: String): String? = null

        override suspend fun cancelDownload(fileName: String): Boolean = false

        override suspend fun discardPartial(fileName: String): Boolean = false

        override suspend fun reclaimOrphanedPartials(claimedNames: Set<String>): Int = 0
    }

    private class FakeShareManager : ShareManager {
        override val canPickDirectory: Boolean = false

        override fun shareText(text: String) = Unit

        override fun shareFile(
            fileName: String,
            content: String,
            mimeType: String,
        ) = Unit

        override fun pickFile(
            mimeType: String,
            onResult: (String?) -> Unit,
        ) = Unit

        override fun pickDirectory(
            title: String,
            onResult: (String?) -> Unit,
        ) = Unit
    }

    private class FakeSystemInstallSerializer : SystemInstallSerializer {
        override suspend fun awaitFreeAndMarkPending(
            packageName: String,
            timeoutMs: Long,
        ) = Unit

        override fun markCompleted(packageName: String) = Unit

        override fun onAppResumed() = Unit
    }

    private class FakeReviewsRepository : ReviewsRepository {
        override val changes: Flow<ReviewTarget> = emptyFlow()

        override suspend fun getReviews(
            target: ReviewTarget,
            sort: ReviewSort,
            rating: Int?,
            page: Int,
        ): Result<ReviewsPage> = Result.failure(UnsupportedOperationException())

        override suspend fun getSummaries(targets: List<ReviewTarget>): Result<Map<ReviewTarget, RepoRating>> = Result.success(emptyMap())

        override suspend fun getMine(target: ReviewTarget): Result<MyReviewState> = Result.failure(UnsupportedOperationException())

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
        ): Result<ModerationPage> = Result.failure(UnsupportedOperationException())

        override suspend fun moderate(
            reviewId: String,
            decision: ModerationDecision,
        ): Result<Unit> = Result.success(Unit)

        override suspend fun setBanned(
            githubId: Long,
            banned: Boolean,
        ): Result<Unit> = Result.success(Unit)
    }

    private class FakeLogger : KomiStoreLogger {
        override fun debug(message: String) = Unit

        override fun info(message: String) = Unit

        override fun warn(message: String) = Unit

        override fun error(
            message: String,
            throwable: Throwable?,
        ) = Unit
    }

    private class FakeTweaksRepository : TweaksRepository {
        override fun getThemeColor(): Flow<AppTheme> = flowOf(AppTheme.NORD)

        override suspend fun setThemeColor(theme: AppTheme) = Unit

        override fun getIsDarkTheme(): Flow<Boolean?> = flowOf(null)

        override suspend fun setDarkTheme(isDarkTheme: Boolean?) = Unit

        override fun getAmoledTheme(): Flow<Boolean> = flowOf(false)

        override suspend fun setAmoledTheme(enabled: Boolean) = Unit

        override fun getMangaPaper(): Flow<MangaPaperId> = flowOf(MangaPaperId.DAY)

        override suspend fun setMangaPaper(paper: MangaPaperId) = Unit

        override fun getFontTheme(): Flow<FontTheme> = flowOf(FontTheme.SYSTEM)

        override suspend fun setFontTheme(fontTheme: FontTheme) = Unit

        override fun getPersonality(): Flow<AppPersonality> = flowOf(AppPersonality.CLASSIC)

        override suspend fun setPersonality(personality: AppPersonality) = Unit

        override fun getAccentId(): Flow<AccentId> = flowOf(AccentId.MONO)

        override suspend fun setAccentId(accentId: AccentId) = Unit

        override fun getAutoDetectClipboardLinks(): Flow<Boolean> = flowOf(false)

        override suspend fun setAutoDetectClipboardLinks(enabled: Boolean) = Unit

        override fun getInstallerType(): Flow<InstallerType> = flowOf(InstallerType.DEFAULT)

        override suspend fun setInstallerType(type: InstallerType) = Unit

        override fun getExternalInstallerPackage(): Flow<String> = flowOf("")

        override suspend fun setExternalInstallerPackage(packageName: String) = Unit

        override fun getInstallerAttribution(): Flow<InstallerAttribution> = flowOf(InstallerAttribution.SystemDefault)

        override suspend fun setInstallerAttribution(attribution: InstallerAttribution) = Unit

        override fun getAutoUpdateEnabled(): Flow<Boolean> = flowOf(false)

        override suspend fun setAutoUpdateEnabled(enabled: Boolean) = Unit

        override fun getUpdateCheckEnabled(): Flow<Boolean> = flowOf(false)

        override suspend fun setUpdateCheckEnabled(enabled: Boolean) = Unit

        override fun getUpdateCheckInterval(): Flow<Long> = flowOf(24L)

        override suspend fun setUpdateCheckInterval(hours: Long) = Unit

        override fun getIncludePreReleases(): Flow<Boolean> = flowOf(false)

        override suspend fun setIncludePreReleases(enabled: Boolean) = Unit

        override fun getHideSeenEnabled(): Flow<Boolean> = flowOf(false)

        override suspend fun setHideSeenEnabled(enabled: Boolean) = Unit

        override fun getDiscoveryPlatforms(): Flow<Set<DiscoveryPlatform>> = flowOf(emptySet())

        override suspend fun setDiscoveryPlatforms(platforms: Set<DiscoveryPlatform>) = Unit

        override fun getScrollbarEnabled(): Flow<Boolean> = flowOf(false)

        override suspend fun setScrollbarEnabled(enabled: Boolean) = Unit

        override fun getDisplayModeId(): Flow<Int> = flowOf(0)

        override suspend fun setDisplayModeId(modeId: Int) = Unit

        override fun getContentWidth(): Flow<ContentWidth> = flowOf(ContentWidth.COMPACT)

        override suspend fun setContentWidth(width: ContentWidth) = Unit

        override fun getTranslationProvider(): Flow<TranslationProvider> = flowOf(TranslationProvider.GOOGLE)

        override suspend fun setTranslationProvider(provider: TranslationProvider) = Unit

        override fun getYoudaoAppKey(): Flow<String> = flowOf("")

        override suspend fun setYoudaoAppKey(appKey: String) = Unit

        override fun getYoudaoAppSecret(): Flow<String> = flowOf("")

        override suspend fun setYoudaoAppSecret(appSecret: String) = Unit

        override fun getLibreTranslateBaseUrl(): Flow<String> = flowOf("")

        override suspend fun setLibreTranslateBaseUrl(url: String) = Unit

        override fun getLibreTranslateApiKey(): Flow<String> = flowOf("")

        override suspend fun setLibreTranslateApiKey(apiKey: String) = Unit

        override fun getDeeplAuthKey(): Flow<String> = flowOf("")

        override suspend fun setDeeplAuthKey(authKey: String) = Unit

        override fun getMicrosoftTranslatorKey(): Flow<String> = flowOf("")

        override suspend fun setMicrosoftTranslatorKey(key: String) = Unit

        override fun getMicrosoftTranslatorRegion(): Flow<String> = flowOf("")

        override suspend fun setMicrosoftTranslatorRegion(region: String) = Unit

        override fun getAppLanguage(): Flow<String?> = flowOf(null)

        override suspend fun setAppLanguage(tag: String?) = Unit

        override fun getAutoTranslateEnabled(): Flow<Boolean> = flowOf(false)

        override suspend fun setAutoTranslateEnabled(enabled: Boolean) = Unit

        override fun getAutoTranslateTargetLang(): Flow<String?> = flowOf(null)

        override suspend fun setAutoTranslateTargetLang(tag: String?) = Unit

        override fun getExternalImportEnabled(): Flow<Boolean> = flowOf(true)

        override suspend fun setExternalImportEnabled(enabled: Boolean) = Unit

        override fun getExternalMatchSearchEnabled(): Flow<Boolean> = flowOf(true)

        override suspend fun setExternalMatchSearchEnabled(enabled: Boolean) = Unit

        override fun getExternalImportBannerDismissedAtCount(): Flow<Int> = flowOf(0)

        override suspend fun setExternalImportBannerDismissedAtCount(count: Int) = Unit

        override fun getApkInspectCoachmarkShown(): Flow<Boolean> = flowOf(false)

        override suspend fun setApkInspectCoachmarkShown(shown: Boolean) = Unit

        override fun getChannelChipCoachmarkShown(): Flow<Boolean> = flowOf(false)

        override suspend fun setChannelChipCoachmarkShown(shown: Boolean) = Unit

        override fun getShowAllPlatforms(): Flow<Boolean> = flowOf(false)

        override suspend fun setShowAllPlatforms(enabled: Boolean) = Unit

        override fun getRepoGridLayout(): Flow<Boolean> = flowOf(false)

        override suspend fun setRepoGridLayout(enabled: Boolean) = Unit

        override fun getBatteryOptimizationPromptDismissed(): Flow<Boolean> = flowOf(false)

        override suspend fun setBatteryOptimizationPromptDismissed(dismissed: Boolean) = Unit

        override fun getLastSeenWhatsNewVersionCode(): Flow<Int?> = flowOf(null)

        override suspend fun setLastSeenWhatsNewVersionCode(versionCode: Int) = Unit

        override fun getAnnouncementsDismissedIds(): Flow<Set<String>> = flowOf(emptySet())

        override suspend fun addAnnouncementDismissedId(id: String) = Unit

        override fun getAnnouncementsAcknowledgedIds(): Flow<Set<String>> = flowOf(emptySet())

        override suspend fun addAnnouncementAcknowledgedId(id: String) = Unit

        override fun getAnnouncementsMutedCategories(): Flow<Set<AnnouncementCategory>> = flowOf(emptySet())

        override suspend fun setAnnouncementCategoryMuted(
            category: AnnouncementCategory,
            muted: Boolean,
        ) = Unit

        override fun getAnnouncementsLastFetchedAt(): Flow<Long> = flowOf(0L)

        override suspend fun setAnnouncementsLastFetchedAt(epochMillis: Long) = Unit

        override fun getAppsSortRule(): Flow<String?> = flowOf(null)

        override suspend fun setAppsSortRule(name: String) = Unit

        override fun getStarredSortRule(): Flow<String?> = flowOf(null)

        override suspend fun setStarredSortRule(name: String) = Unit

        override fun getFavouritesSortRule(): Flow<String?> = flowOf(null)

        override suspend fun setFavouritesSortRule(name: String) = Unit

        override fun getCustomForgeHosts(): Flow<Set<String>> = flowOf(emptySet())

        override suspend fun addCustomForgeHost(host: String) = Unit

        override suspend fun removeCustomForgeHost(host: String) = Unit

        override fun getDownloadDirectory(): Flow<String?> = flowOf(null)

        override suspend fun setDownloadDirectory(path: String?) = Unit

        override fun getDetailsSeedColorsEnabled(): Flow<Boolean> = flowOf(false)

        override suspend fun setDetailsSeedColorsEnabled(enabled: Boolean) = Unit
    }
}

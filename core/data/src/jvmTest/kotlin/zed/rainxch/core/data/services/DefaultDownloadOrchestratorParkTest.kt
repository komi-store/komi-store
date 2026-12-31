package zed.rainxch.core.data.services

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.data.data_source.TokenStore
import zed.rainxch.core.data.download.AssetSourceRefetcher
import zed.rainxch.core.data.dto.GithubDeviceTokenSuccessDto
import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.model.apk.ApkPackageInfo
import zed.rainxch.core.domain.model.installation.DownloadProgress
import zed.rainxch.core.domain.model.installation.InstallSource
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.installation.ParkedInstallDisposal
import zed.rainxch.core.domain.model.smart_detect.MatchingPreview
import zed.rainxch.core.domain.model.system.SystemArchitecture
import zed.rainxch.core.domain.network.AssetIdentity
import zed.rainxch.core.domain.network.DigestVerifier
import zed.rainxch.core.domain.network.Downloader
import zed.rainxch.core.domain.repository.InstalledAppsRepository
import zed.rainxch.core.domain.system.DownloadSpec
import zed.rainxch.core.domain.system.DownloadStage
import zed.rainxch.core.domain.system.InstallOutcome
import zed.rainxch.core.domain.system.InstallPolicy
import zed.rainxch.core.domain.system.Installer
import zed.rainxch.core.domain.system.InstallerInfoExtractor
import zed.rainxch.core.domain.system.MultiSourceDownloader
import zed.rainxch.core.domain.system.OrchestratedDownload
import zed.rainxch.core.domain.system.PendingInstallNotice
import zed.rainxch.core.domain.system.PendingInstallNotifier
import zed.rainxch.core.domain.system.SystemInstallSerializer
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DefaultDownloadOrchestratorParkTest {
    private val parkedPath: String = "/tmp/komi-orchestrator-park-test.apk"

    private fun spec(policy: InstallPolicy) =
        DownloadSpec(
            packageName = "net.cozic.joplin",
            repoOwner = "laurent22",
            repoName = "joplin",
            asset =
                GithubAsset(
                    id = 42L,
                    name = "joplin-3.4.1.apk",
                    contentType = "application/vnd.android.package-archive",
                    size = 1_000L,
                    downloadUrl = "https://github.com/laurent22/joplin/releases/download/v3.4.1/joplin-3.4.1.apk",
                    digest = null,
                ),
            displayAppName = "Joplin",
            installPolicy = policy,
            releaseTag = "v3.4.1",
        )

    private fun archiveSpec() = spec(InstallPolicy.SaveOnly).let { it.copy(asset = it.asset.copy(name = "joplin-3.4.1.zip")) }

    private fun orchestrator(
        repository: InstalledAppsRepository,
        scope: CoroutineScope,
        notifier: PendingInstallNotifier = RecordingPendingInstallNotifier(),
        installer: Installer = FakeInstaller,
        serializer: SystemInstallSerializer = FakeSystemInstallSerializer,
        downloadedPath: String = parkedPath,
    ) = DefaultDownloadOrchestrator(
        downloader = FakeDownloader(downloadedPath),
        multiSourceDownloader = FakeMultiSourceDownloader,
        assetSourceRefetcher = StubAssetSourceRefetcher,
        digestVerifier = FakeDigestVerifier,
        installer = installer,
        installedAppsRepository = repository,
        pendingInstallNotifier = notifier,
        appScope = scope,
        systemInstallSerializer = serializer,
        tokenStore = FakeTokenStore,
    )

    private suspend fun DefaultDownloadOrchestrator.awaitStage(stage: DownloadStage): OrchestratedDownload =
        withTimeout(AWAIT_PARK_MS) {
            downloads.mapNotNull { it["net.cozic.joplin"] }.first { it.stage == stage }
        }

    @Test
    fun parking_a_finished_download_goes_through_the_combined_write_only() =
        runBlocking {
            val repository = RecordingInstalledAppsRepository()
            val notifier = RecordingPendingInstallNotifier()
            val orchestrator = orchestrator(repository, scope = this, notifier = notifier)

            orchestrator.enqueue(spec(InstallPolicy.InstallWhileForeground))
            withTimeout(AWAIT_PARK_MS) { repository.parked.await() }

            assertEquals(1, repository.awaitingInstallWrites.size)
            val write = repository.awaitingInstallWrites.single()
            assertEquals("net.cozic.joplin", write.packageName)
            assertEquals(parkedPath, write.path)
            assertEquals("v3.4.1", write.version)
            assertEquals("joplin-3.4.1.apk", write.assetName)
            assertEquals(null, write.releaseId)
            assertEquals(42L, write.assetId)
            assertEquals(null, write.releasePublishedAt)

            assertTrue(
                repository.pendingInstallFilePathWrites.isEmpty(),
                "parking must not go through the path-only write, got " +
                    repository.pendingInstallFilePathWrites,
            )
            assertTrue(
                repository.discardedParks.isEmpty(),
                "parking must not discard the park, got " + repository.discardedParks,
            )

            assertTrue(
                notifier.notified.isEmpty(),
                "this policy must not notify, got " + notifier.notified,
            )
        }

    @Test
    fun the_download_only_policy_parks_the_same_way() =
        runBlocking {
            val repository = RecordingInstalledAppsRepository()
            val notifier = RecordingPendingInstallNotifier()
            val orchestrator = orchestrator(repository, scope = this, notifier = notifier)

            orchestrator.enqueue(spec(InstallPolicy.DeferUntilUserAction))
            withTimeout(AWAIT_PARK_MS) { repository.parked.await() }

            assertEquals(listOf(parkedPath), repository.awaitingInstallWrites.map { it.path })
            assertTrue(repository.pendingInstallFilePathWrites.isEmpty())
            assertTrue(
                repository.discardedParks.isEmpty(),
                "the download-only policy must not discard the park, got " + repository.discardedParks,
            )

            assertEquals(listOf("net.cozic.joplin"), notifier.notified)
        }

    @Test
    fun the_ready_to_install_notification_knows_the_forge() =
        runBlocking {
            val repository = RecordingInstalledAppsRepository()
            val notifier = RecordingPendingInstallNotifier()
            val orchestrator = orchestrator(repository, scope = this, notifier = notifier)

            orchestrator.enqueue(spec(InstallPolicy.InstallWhileForeground).copy(sourceHost = "codeberg.org"))
            orchestrator.awaitStage(DownloadStage.AwaitingInstall)
            orchestrator.downgradeToDeferred("net.cozic.joplin")

            assertEquals(listOf<String?>("codeberg.org"), notifier.hosts)
        }

    @Test
    fun a_delegated_install_settles_the_card_and_adopts_the_untracked_app() =
        runBlocking {
            val repository = RecordingInstalledAppsRepository()
            val orchestrator =
                orchestrator(
                    repository,
                    scope = this,
                    installer = SettlingInstaller(InstallOutcome.DELEGATED_TO_SYSTEM),
                    serializer = SettledSystemInstallSerializer,
                )

            orchestrator.enqueue(
                spec(InstallPolicy.DeferUntilUserAction).copy(repoId = 4242L, sourceHost = "github.com"),
            )
            withTimeout(AWAIT_PARK_MS) { repository.parked.await() }

            orchestrator.installPending("net.cozic.joplin")

            val entry = orchestrator.downloads.value.getValue("net.cozic.joplin")
            assertEquals(DownloadStage.Completed, entry.stage)
            assertEquals(InstallOutcome.DELEGATED_TO_SYSTEM, entry.installOutcome)

            val adopted = repository.savedApps.single()
            assertEquals("net.cozic.joplin", adopted.packageName)
            assertEquals(4242L, adopted.repoId)
            assertEquals("github.com", adopted.sourceHost)
            assertTrue(adopted.isPendingInstall)
            assertEquals(parkedPath, adopted.pendingInstallFilePath)
            assertEquals("v3.4.1", adopted.installedVersion)
            assertEquals("joplin-3.4.1.apk", adopted.installedAssetName)
        }

    @Test
    fun a_download_keyed_by_its_repository_is_adopted_under_the_apk_package() =
        runBlocking {
            val repository = RecordingInstalledAppsRepository()
            val orchestrator =
                orchestrator(
                    repository,
                    scope = this,
                    installer = SettlingInstaller(InstallOutcome.DELEGATED_TO_SYSTEM),
                    serializer = SettledSystemInstallSerializer,
                )

            orchestrator.enqueue(
                spec(InstallPolicy.DeferUntilUserAction)
                    .copy(packageName = "laurent22/joplin", repoId = 4242L, sourceHost = "github.com"),
            )
            withTimeout(AWAIT_PARK_MS) { repository.parked.await() }

            orchestrator.installPending("laurent22/joplin")

            assertEquals("net.cozic.joplin", repository.savedApps.single().packageName)
        }

    @Test
    fun a_tracked_app_is_not_adopted_again() =
        runBlocking {
            val repository = RecordingInstalledAppsRepository()
            repository.tracked = trackedRow()
            val orchestrator =
                orchestrator(
                    repository,
                    scope = this,
                    installer = SettlingInstaller(InstallOutcome.DELEGATED_TO_SYSTEM),
                    serializer = SettledSystemInstallSerializer,
                )

            orchestrator.enqueue(
                spec(InstallPolicy.DeferUntilUserAction).copy(repoId = 4242L, sourceHost = "github.com"),
            )
            withTimeout(AWAIT_PARK_MS) { repository.parked.await() }

            orchestrator.installPending("net.cozic.joplin")

            assertTrue(
                repository.savedApps.isEmpty(),
                "adoption must not run for a tracked app, saved " + repository.savedApps,
            )
            assertEquals(
                DownloadStage.Completed,
                orchestrator.downloads.value
                    .getValue("net.cozic.joplin")
                    .stage,
            )
        }

    @Test
    fun a_silent_update_with_another_package_is_handed_back() = assertHandedBack(ForeignApkExtractor)

    @Test
    fun a_silent_update_signed_by_another_key_is_handed_back() = assertHandedBack(DifferentlySignedJoplinExtractor)

    @Test
    fun a_silent_update_that_matches_the_tracked_app_installs() =
        assertInstalledSilently(tracked = trackedRow(signingFingerprint = "BB"), extractor = DifferentlySignedJoplinExtractor)

    @Test
    fun a_silent_install_without_a_tracked_row_still_runs() = assertInstalledSilently(tracked = null, extractor = ForeignApkExtractor)

    // Details validates the parked file itself and offers "Install anyway".
    @Test
    fun a_foreground_update_signed_by_another_key_still_parks() =
        runBlocking {
            val repository = RecordingInstalledAppsRepository()
            repository.tracked = trackedRow(signingFingerprint = "AA")
            val installer = SettlingInstaller(InstallOutcome.COMPLETED, extractor = DifferentlySignedJoplinExtractor)
            val orchestrator = orchestrator(repository, scope = this, installer = installer)

            val entry = orchestrator.settle(InstallPolicy.InstallWhileForeground)

            assertEquals(DownloadStage.AwaitingInstall, entry.stage)
            assertEquals(listOf(parkedPath), repository.awaitingInstallWrites.map { it.path })
            assertEquals(0, installer.installCalls)
        }

    private fun assertHandedBack(extractor: InstallerInfoExtractor) =
        runBlocking {
            val repository = RecordingInstalledAppsRepository()
            repository.tracked = trackedRow(signingFingerprint = "AA")
            val notifier = RecordingPendingInstallNotifier()
            val installer = SettlingInstaller(InstallOutcome.COMPLETED, extractor)
            val orchestrator = orchestrator(repository, this, notifier, installer, SettledSystemInstallSerializer)

            val entry = orchestrator.settle(InstallPolicy.AlwaysInstall)

            assertEquals(DownloadStage.AwaitingInstall, entry.stage)
            assertEquals(parkedPath, entry.filePath)
            assertEquals(0, installer.installCalls)
            assertTrue(repository.awaitingInstallWrites.isEmpty(), "must not park, got " + repository.awaitingInstallWrites)
            assertTrue(notifier.notified.isEmpty(), "must not notify, got " + notifier.notified)
        }

    private fun assertInstalledSilently(
        tracked: InstalledApp?,
        extractor: InstallerInfoExtractor,
    ) = runBlocking {
        val repository = RecordingInstalledAppsRepository()
        repository.tracked = tracked
        val installer = SettlingInstaller(InstallOutcome.COMPLETED, extractor)
        val orchestrator =
            orchestrator(repository, scope = this, installer = installer, serializer = SettledSystemInstallSerializer)

        val entry = orchestrator.settle(InstallPolicy.AlwaysInstall)

        assertEquals(DownloadStage.Completed, entry.stage)
        assertEquals(1, installer.installCalls)
    }

    private suspend fun DefaultDownloadOrchestrator.settle(policy: InstallPolicy): OrchestratedDownload {
        enqueue(spec(policy))
        return withTimeout(AWAIT_PARK_MS) {
            downloads.mapNotNull { it["net.cozic.joplin"] }.first { it.stage in SETTLED_STAGES }
        }
    }

    private fun trackedRow(signingFingerprint: String? = null) =
        InstalledApp(
            packageName = "net.cozic.joplin",
            repoId = 4242L,
            repoName = "joplin",
            repoOwner = "laurent22",
            repoOwnerAvatarUrl = "",
            repoDescription = null,
            primaryLanguage = null,
            repoUrl = "https://github.com/laurent22/joplin",
            installedVersion = "v3.4.1",
            installedAssetName = "joplin-3.4.1.apk",
            installedAssetUrl = null,
            latestVersion = null,
            latestAssetName = null,
            latestAssetUrl = null,
            latestAssetSize = null,
            appName = "Joplin",
            installSource = InstallSource.THIS_APP,
            installedAt = 0L,
            lastCheckedAt = 0L,
            lastUpdatedAt = 0L,
            isUpdateAvailable = false,
            signingFingerprint = signingFingerprint,
            systemArchitecture = "UNKNOWN",
            fileExtension = "apk",
        )

    private object StubAssetSourceRefetcher : AssetSourceRefetcher {
        override suspend fun refetch(spec: DownloadSpec): DownloadSpec? = null
    }

    private companion object {
        const val AWAIT_PARK_MS = 10_000L
        val SETTLED_STAGES = setOf(DownloadStage.AwaitingInstall, DownloadStage.Completed, DownloadStage.Failed)
    }

    private fun trackedApp(
        latestReleaseId: Long,
        latestReleasePublishedAt: String,
    ): InstalledApp =
        InstalledApp(
            packageName = "net.cozic.joplin",
            repoId = 1L,
            repoName = "joplin",
            repoOwner = "laurent22",
            repoOwnerAvatarUrl = "",
            repoDescription = null,
            primaryLanguage = null,
            repoUrl = "",
            installedVersion = "v3.4.1",
            installedAssetName = "joplin-3.4.1.apk",
            installedAssetUrl = "",
            latestVersion = "v3.4.1",
            latestAssetName = "joplin-3.4.1.apk",
            latestAssetUrl = "",
            latestAssetSize = 1_000L,
            latestReleaseId = latestReleaseId,
            latestReleasePublishedAt = latestReleasePublishedAt,
            appName = "Joplin",
            installSource = InstallSource.THIS_APP,
            installedAt = 0L,
            lastCheckedAt = 0L,
            lastUpdatedAt = 0L,
            isUpdateAvailable = false,
            signingFingerprint = null,
            systemArchitecture = "arm64-v8a",
            fileExtension = "apk",
        )

    @Test
    fun a_park_records_the_timestamp_of_the_release_it_downloaded() =
        runBlocking {
            val repository = RecordingInstalledAppsRepository()
            repository.tracked =
                trackedApp(
                    latestReleaseId = 99L,
                    latestReleasePublishedAt = "2026-10-01T00:00:00Z",
                )
            val orchestrator = orchestrator(repository, scope = this)

            orchestrator.enqueue(spec(InstallPolicy.InstallWhileForeground).copy(releaseId = 99L))
            withTimeout(AWAIT_PARK_MS) { repository.parked.await() }

            val write = repository.awaitingInstallWrites.single()
            assertEquals(99L, write.releaseId)
            assertEquals("2026-10-01T00:00:00Z", write.releasePublishedAt)
        }

    @Test
    fun a_park_does_not_borrow_the_timestamp_of_a_different_release() =
        runBlocking {
            val repository = RecordingInstalledAppsRepository()
            repository.tracked =
                trackedApp(
                    latestReleaseId = 100L,
                    latestReleasePublishedAt = "2026-10-02T00:00:00Z",
                )
            val orchestrator = orchestrator(repository, scope = this)

            orchestrator.enqueue(spec(InstallPolicy.InstallWhileForeground).copy(releaseId = 99L))
            withTimeout(AWAIT_PARK_MS) { repository.parked.await() }

            val write = repository.awaitingInstallWrites.single()
            assertEquals(99L, write.releaseId)
            assertEquals(null, write.releasePublishedAt)
        }

    @Test
    fun a_saved_archive_is_moved_and_never_parked() =
        runBlocking {
            val repository = RecordingInstalledAppsRepository()
            val notifier = RecordingPendingInstallNotifier()
            val orchestrator = orchestrator(repository, scope = this, notifier = notifier)

            orchestrator.enqueue(archiveSpec())
            val entry = orchestrator.awaitStage(DownloadStage.Completed)

            assertEquals("/archives/joplin-3.4.1.zip", entry.filePath)
            assertTrue(repository.awaitingInstallWrites.isEmpty(), "an archive must not wait for an install")
            assertTrue(notifier.notified.isEmpty(), "an archive must not notify, got " + notifier.notified)
        }

    @Test
    fun leaving_the_page_does_not_turn_a_save_into_a_parked_install() =
        runBlocking {
            val repository = RecordingInstalledAppsRepository()
            val orchestrator = orchestrator(repository, scope = this)

            orchestrator.enqueue(archiveSpec())
            orchestrator.downgradeToDeferred("net.cozic.joplin")

            assertEquals(InstallPolicy.SaveOnly, orchestrator.awaitStage(DownloadStage.Completed).installPolicy)
            assertTrue(repository.awaitingInstallWrites.isEmpty())
        }

    @Test
    fun a_save_replaces_an_installer_that_is_still_parked() =
        runBlocking {
            val installer = File.createTempFile("komi-parked", ".exe")
            try {
                val orchestrator =
                    orchestrator(
                        RecordingInstalledAppsRepository(),
                        scope = this,
                        downloadedPath = installer.absolutePath,
                    )
                orchestrator.enqueue(spec(InstallPolicy.DeferUntilUserAction))
                orchestrator.awaitStage(DownloadStage.AwaitingInstall)

                orchestrator.enqueue(archiveSpec())

                assertEquals("joplin-3.4.1.zip", orchestrator.awaitStage(DownloadStage.Completed).assetName)
                assertTrue(installer.exists(), "the parked installer stays on disk for a later install")
            } finally {
                installer.delete()
            }
        }

    @Test
    fun a_save_does_not_take_over_an_installer_that_is_still_downloading() =
        runBlocking {
            val orchestrator = orchestrator(RecordingInstalledAppsRepository(), scope = this)

            val installId = orchestrator.enqueue(spec(InstallPolicy.DeferUntilUserAction))
            val saveId = orchestrator.enqueue(archiveSpec())

            assertEquals(installId, saveId)
            assertEquals("joplin-3.4.1.apk", orchestrator.awaitStage(DownloadStage.AwaitingInstall).assetName)
        }

    @Test
    fun an_install_request_does_not_run_an_archive_that_is_being_saved() =
        runBlocking {
            val orchestrator = orchestrator(RecordingInstalledAppsRepository(), scope = this)

            orchestrator.enqueue(archiveSpec())
            orchestrator.enqueue(spec(InstallPolicy.AlwaysInstall))

            assertEquals("joplin-3.4.1.zip", orchestrator.awaitStage(DownloadStage.Completed).assetName)
        }

    @Test
    fun install_while_foreground_parks_and_notifies_when_app_is_already_backgrounded() =
        runBlocking {
            val repository = RecordingInstalledAppsRepository()
            val notifier = RecordingPendingInstallNotifier()
            val orchestrator =
                orchestrator(
                    repository = repository,
                    scope = this,
                    notifier = notifier,
                    serializer = FakeSystemInstallSerializer,
                )
            orchestrator.setAppInForeground(false)

            orchestrator.enqueue(spec(InstallPolicy.InstallWhileForeground))

            val parked = orchestrator.awaitStage(DownloadStage.AwaitingInstall)
            assertEquals(InstallPolicy.DeferUntilUserAction, parked.installPolicy)
            assertEquals(1, repository.awaitingInstallWrites.size)
            assertEquals(listOf("net.cozic.joplin"), notifier.notified)
        }

    @Test
    fun backgrounding_app_downgrades_in_flight_install_while_foreground_to_deferred() =
        runBlocking {
            val repository = RecordingInstalledAppsRepository()
            val notifier = RecordingPendingInstallNotifier()
            val orchestrator =
                orchestrator(
                    repository = repository,
                    scope = this,
                    notifier = notifier,
                    serializer = FakeSystemInstallSerializer,
                )

            orchestrator.enqueue(spec(InstallPolicy.InstallWhileForeground))
            orchestrator.setAppInForeground(false)

            val parked = orchestrator.awaitStage(DownloadStage.AwaitingInstall)
            assertEquals(InstallPolicy.DeferUntilUserAction, parked.installPolicy)
            assertEquals(1, repository.awaitingInstallWrites.size)
            assertEquals(listOf("net.cozic.joplin"), notifier.notified)
        }

    private data class ParkWrite(
        val packageName: String,
        val path: String,
        val version: String?,
        val assetName: String?,
        val releaseId: Long?,
        val assetId: Long?,
        val releasePublishedAt: String?,
    )

    private class RecordingInstalledAppsRepository : InstalledAppsRepository {
        override suspend fun checkForUpdatesWithReleases(
            packageName: String,
            releases: List<zed.rainxch.core.domain.model.account.github.GithubRelease>,
        ): Boolean = false

        override suspend fun resolveTrackedRelease(packageName: String): zed.rainxch.core.domain.utils.ResolvedRelease? = null

        val awaitingInstallWrites = mutableListOf<ParkWrite>()
        val pendingInstallFilePathWrites = mutableListOf<String?>()
        val savedApps = mutableListOf<InstalledApp>()
        val parked = CompletableDeferred<Unit>()

        val discardedParks = mutableListOf<String>()

        override suspend fun markAwaitingInstall(
            packageName: String,
            path: String,
            version: String?,
            assetName: String?,
            releaseId: Long?,
            assetId: Long?,
            releasePublishedAt: String?,
            assetDigest: String?,
        ) {
            awaitingInstallWrites +=
                ParkWrite(
                    packageName = packageName,
                    path = path,
                    version = version,
                    assetName = assetName,
                    releaseId = releaseId,
                    assetId = assetId,
                    releasePublishedAt = releasePublishedAt,
                )
            parked.complete(Unit)
        }

        override suspend fun setPendingInstallFilePath(
            packageName: String,
            path: String?,
            version: String?,
            assetName: String?,
        ) {
            pendingInstallFilePathWrites += path
        }

        override suspend fun discardParkedInstall(
            packageName: String,
            expectedPath: String?,
        ): ParkedInstallDisposal {
            discardedParks += "$packageName (expected=$expectedPath)"
            return ParkedInstallDisposal.Discarded
        }

        override fun getAllInstalledApps(): Flow<List<InstalledApp>> = emptyFlow()

        override fun getAppsWithUpdates(): Flow<List<InstalledApp>> = emptyFlow()

        override fun getUpdateCount(): Flow<Int> = flowOf(0)

        var tracked: InstalledApp? = null

        override suspend fun getAppByPackage(packageName: String): InstalledApp? = tracked

        override suspend fun getAppByRepoId(repoId: Long): InstalledApp? = null

        override fun getAppByRepoIdAsFlow(repoId: Long): Flow<InstalledApp?> = flowOf(null)

        override suspend fun getAppsByRepoId(repoId: Long): List<InstalledApp> = emptyList()

        override fun getAppsByRepoIdAsFlow(repoId: Long): Flow<List<InstalledApp>> = emptyFlow()

        override suspend fun isAppInstalled(repoId: Long): Boolean = false

        override suspend fun saveInstalledApp(app: InstalledApp) {
            savedApps += app
        }

        override suspend fun deleteInstalledApp(packageName: String) = Unit

        override suspend fun checkForUpdates(packageName: String): Boolean = false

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

        override suspend fun previewMatchingAssets(
            owner: String,
            repo: String,
            regex: String?,
            includePreReleases: Boolean,
            fallbackToOlderReleases: Boolean,
        ): MatchingPreview = error("previewMatchingAssets is not part of the park path")

        override suspend fun <R> executeInTransaction(block: suspend () -> R): R = block()
    }

    private class FakeDownloader(
        private val filePath: String,
    ) : Downloader {
        override fun download(
            url: String,
            suggestedFileName: String?,
            bypassMirror: Boolean,
            identity: AssetIdentity?,
        ): Flow<DownloadProgress> = error("the single-source downloader is the fallback; the multi-source one succeeds")

        override suspend fun saveToFile(
            url: String,
            suggestedFileName: String?,
        ): String = error("saveToFile is not part of the park path")

        override suspend fun getDownloadedFilePath(fileName: String): String? = filePath

        override suspend fun moveToArchivesDir(
            filePath: String,
            originalName: String,
        ): String = "/archives/$originalName"

        override suspend fun cancelDownload(fileName: String): Boolean = false

        override suspend fun discardPartial(fileName: String): Boolean = error("the park path never discards a partial")

        override suspend fun reclaimOrphanedPartials(claimedNames: Set<String>): Int = 0
    }

    private object FakeMultiSourceDownloader : MultiSourceDownloader {
        override fun download(
            githubUrl: String,
            suggestedFileName: String?,
            identity: AssetIdentity?,
        ): Flow<DownloadProgress> =
            flowOf(
                DownloadProgress(bytesDownloaded = 1_000L, totalBytes = 1_000L, percent = 100),
            )
    }

    private object FakeDigestVerifier : DigestVerifier {
        override suspend fun verify(
            filePath: String,
            expectedDigest: String,
        ): String? = null

        override suspend fun computeSha256(filePath: String): String? = null
    }

    private object FakeInstaller : Installer {
        override suspend fun isSupported(extOrMime: String): Boolean = false

        override suspend fun ensurePermissionsOrThrow(extOrMime: String) = error("a parked policy must not install")

        override suspend fun install(
            filePath: String,
            extOrMime: String,
        ): InstallOutcome = error("a parked policy must not install")

        override fun uninstall(packageName: String) = Unit

        override fun isAssetInstallable(assetName: String): Boolean = false

        override fun choosePrimaryAsset(assets: List<GithubAsset>): GithubAsset? = null

        override fun detectSystemArchitecture(): SystemArchitecture = SystemArchitecture.UNKNOWN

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

        override fun getApkInfoExtractor(): InstallerInfoExtractor = NoOpInstallerInfoExtractor

        override fun openApp(packageName: String): Boolean = false

        override fun openWithExternalInstaller(filePath: String) = Unit
    }

    private class SettlingInstaller(
        private val outcome: InstallOutcome,
        private val extractor: InstallerInfoExtractor = JoplinApkExtractor,
    ) : Installer by FakeInstaller {
        var installCalls = 0

        override suspend fun ensurePermissionsOrThrow(extOrMime: String) = Unit

        override suspend fun install(
            filePath: String,
            extOrMime: String,
        ): InstallOutcome {
            installCalls++
            return outcome
        }

        override fun getApkInfoExtractor(): InstallerInfoExtractor = extractor
    }

    private object ForeignApkExtractor : InstallerInfoExtractor {
        override suspend fun extractPackageInfo(filePath: String): ApkPackageInfo =
            ApkPackageInfo(
                packageName = "dev.bikram.filepipe.gh",
                versionName = "3.14.0",
                versionCode = 3140L,
                appName = "FilePipe",
                signingFingerprint = null,
            )
    }

    private object DifferentlySignedJoplinExtractor : InstallerInfoExtractor {
        override suspend fun extractPackageInfo(filePath: String): ApkPackageInfo =
            ApkPackageInfo(
                packageName = "net.cozic.joplin",
                versionName = "3.4.1",
                versionCode = 3041L,
                appName = "Joplin",
                signingFingerprint = "BB",
            )
    }

    private object JoplinApkExtractor : InstallerInfoExtractor {
        override suspend fun extractPackageInfo(filePath: String): ApkPackageInfo =
            ApkPackageInfo(
                packageName = "net.cozic.joplin",
                versionName = "3.4.1",
                versionCode = 3041L,
                appName = "Joplin",
                signingFingerprint = null,
            )
    }

    private object SettledSystemInstallSerializer : SystemInstallSerializer {
        override suspend fun awaitFreeAndMarkPending(
            packageName: String,
            timeoutMs: Long,
        ) = Unit

        override fun markCompleted(packageName: String) = Unit

        override fun onAppResumed() = Unit
    }

    private object NoOpInstallerInfoExtractor : InstallerInfoExtractor {
        override suspend fun extractPackageInfo(filePath: String): ApkPackageInfo? = null
    }

    private class RecordingPendingInstallNotifier : PendingInstallNotifier {
        val notified = mutableListOf<String>()
        val hosts = mutableListOf<String?>()

        override fun notifyPending(notice: PendingInstallNotice) {
            notified += notice.packageName
            hosts += notice.sourceHost
        }

        override fun clearPending(packageName: String) = Unit
    }

    private object FakeSystemInstallSerializer : SystemInstallSerializer {
        override suspend fun awaitFreeAndMarkPending(
            packageName: String,
            timeoutMs: Long,
        ) = error("parkForUser must not serialize an install")

        override fun markCompleted(packageName: String) = Unit

        override fun onAppResumed() = Unit
    }

    private object FakeTokenStore : TokenStore {
        override fun tokenFlow(): Flow<GithubDeviceTokenSuccessDto?> = emptyFlow()

        override suspend fun currentToken(): GithubDeviceTokenSuccessDto? = null

        override fun blockingCurrentToken(): GithubDeviceTokenSuccessDto? = null

        override suspend fun save(token: GithubDeviceTokenSuccessDto) = Unit

        override suspend fun clear() = Unit

        override suspend fun isTokenExpired(): Boolean = false
    }
}

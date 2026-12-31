package zed.rainxch.apps.presentation

import zed.rainxch.apps.presentation.mappers.toUi
import zed.rainxch.apps.presentation.model.UpdateState
import zed.rainxch.core.domain.model.installation.InstallSource
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.system.DownloadStage
import zed.rainxch.core.domain.system.InstallFailureReason
import zed.rainxch.core.domain.system.InstallPolicy
import zed.rainxch.core.domain.system.OrchestratedDownload
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AppsDownloadMirrorTest {
    private fun entry(
        key: String,
        stage: DownloadStage,
        error: String? = null,
    ) = OrchestratedDownload(
        id = key,
        packageName = key,
        repoOwner = "owner",
        repoName = "name",
        displayAppName = "Name",
        assetName = "name.apk",
        assetSize = 10L,
        downloadUrl = "https://example.invalid/name.apk",
        releaseTag = "v1",
        filePath = null,
        installPolicy = InstallPolicy.DeferUntilUserAction,
        stage = stage,
        progressPercent = null,
        errorMessage = error,
    )

    @Test
    fun aDownloadTheLibraryHasNoRowForBecomesATransientCard() {
        val snapshot = mapOf("owner/name" to entry("owner/name", DownloadStage.Downloading))

        val transient = transientDownloads(snapshot, knownPackages = setOf("com.other"))

        assertEquals(listOf("owner/name"), transient.map { it.packageName })
    }

    @Test
    fun aDownloadWithARowMovesToTheCardToo() {
        val snapshot = mapOf("com.app" to entry("com.app", DownloadStage.Downloading))

        assertEquals(
            listOf("com.app"),
            transientDownloads(snapshot, knownPackages = setOf("com.app")).map { it.packageName },
        )
    }

    @Test
    fun aParkedDownloadWithARowStaysOnItsRowInsteadOfACard() {
        val snapshot = mapOf("com.app" to entry("com.app", DownloadStage.AwaitingInstall))

        assertTrue(transientDownloads(snapshot, knownPackages = setOf("com.app")).isEmpty())

        val fresh = mapOf("owner/name" to entry("owner/name", DownloadStage.AwaitingInstall))
        assertEquals(1, transientDownloads(fresh, knownPackages = emptySet()).size)
    }

    @Test
    fun aPausedDownloadIsACardForRowAndRowlessAlike() {
        val withRow = mapOf("com.app" to entry("com.app", DownloadStage.Paused))
        assertEquals(1, transientDownloads(withRow, knownPackages = setOf("com.app")).size)

        val rowless = mapOf("owner/name" to entry("owner/name", DownloadStage.Paused))
        assertEquals(1, transientDownloads(rowless, knownPackages = emptySet()).size)
    }

    @Test
    fun aSettledDownloadIsNotACard() {
        val snapshot =
            mapOf(
                "owner/name" to entry("owner/name", DownloadStage.Completed),
                "owner/second" to entry("owner/second", DownloadStage.Cancelled),
            )

        assertTrue(transientDownloads(snapshot, emptySet()).isEmpty())
    }

    @Test
    fun theDefaultCardStagesAreTheProductionSetItself() {
        val paused = mapOf("owner/name" to entry("owner/name", DownloadStage.Paused))
        assertEquals(1, transientDownloads(paused, knownPackages = emptySet()).size)

        val failed = mapOf("owner/name" to entry("owner/name", DownloadStage.Failed))
        assertEquals(1, transientDownloads(failed, knownPackages = emptySet()).size)

        val terminal =
            mapOf(
                "owner/name" to entry("owner/name", DownloadStage.Completed),
                "owner/second" to entry("owner/second", DownloadStage.Cancelled),
            )
        assertTrue(transientDownloads(terminal, knownPackages = emptySet()).isEmpty())
    }

    @Test
    fun rowsAreHiddenExactlyWhenTheirDownloadIsOnACard() {
        val known = setOf("com.app", "com.parked")
        val snapshot =
            mapOf(
                "com.app" to entry("com.app", DownloadStage.Downloading),
                "com.parked" to entry("com.parked", DownloadStage.AwaitingInstall),
                "owner/name" to entry("owner/name", DownloadStage.Downloading),
            )

        assertEquals(setOf("com.app"), hiddenRowPackages(snapshot, known))
    }

    @Test
    fun aRowAlreadyBackInAGroupIsNotHidden() {
        val known = setOf("com.app")
        val settled =
            mapOf(
                "com.app" to entry("com.app", DownloadStage.Completed),
            )
        assertTrue(hiddenRowPackages(settled, known).isEmpty())
    }

    @Test
    fun theVersionLineWarnsOnlyWhenTheDownloadGoesBackwards() {
        assertTrue(isVersionDowngrade(installedVersion = "v0.9.0", targetVersion = "v0.8.5"))
        assertFalse(isVersionDowngrade(installedVersion = "v0.9.0", targetVersion = "v0.9.1"))
        assertFalse(isVersionDowngrade(installedVersion = "v0.9.0", targetVersion = "v0.9.0"))
        assertFalse(
            isVersionDowngrade(
                installedVersion = "0.1.3-983-g22f241b71",
                targetVersion = "0.1.3-1001-gbb40a7307",
            ),
        )
        assertFalse(
            isVersionDowngrade(
                installedVersion = "4.22.6",
                targetVersion = "4.22.6-patch1",
                installedPublishedAt = "2026-10-01T10:06:50Z",
                targetPublishedAt = "2026-10-01T19:30:36Z",
            ),
        )
        assertFalse(
            isVersionDowngrade(
                installedVersion = "v5.3.5",
                targetVersion = "v5.3.5-nightly",
                installedPublishedAt = "2026-12-10T00:00:00Z",
                targetPublishedAt = "2026-12-20T00:00:00Z",
            ),
        )
        assertFalse(
            isVersionDowngrade(
                installedVersion = "2025.11.07",
                targetVersion = "26.05",
                installedPublishedAt = "2025-11-07T00:00:00Z",
                targetPublishedAt = "2026-05-30T00:00:00Z",
            ),
        )
        assertFalse(
            isVersionDowngrade(
                installedVersion = "0.1.3-12-g22f241b",
                targetVersion = "0.1.3-12-g9988776",
            ),
        )
    }

    @Test
    fun aFreshInstallHasNoInstalledVersionSoItIsNeverADowngrade() {
        assertFalse(isVersionDowngrade(installedVersion = null, targetVersion = "v0.8.5"))
        assertFalse(isVersionDowngrade(installedVersion = "", targetVersion = "v0.8.5"))
    }

    @Test
    fun aFailureKeepsItsOwnMessageAndFallsBackWhenItHasNone() {
        assertEquals(
            UpdateState.Error("disk full"),
            mirroredUpdateState(DownloadStage.Failed, errorMessage = "disk full", failedFallback = "fallback"),
        )
        assertEquals(
            UpdateState.Error("fallback"),
            mirroredUpdateState(DownloadStage.Failed, errorMessage = null, failedFallback = "fallback"),
        )
    }

    @Test
    fun aFailedInstallShowsItsReasonOnTheRowUntilItsEntryIsGone() {
        val waiting = installedApp().copy(isUpdateAvailable = true, isPendingInstall = true).toUi()
        val failed =
            entry("com.app", DownloadStage.Failed).copy(
                errorMessage = "INSTALL_FAILED_INSUFFICIENT_STORAGE",
                installFailureReason = InstallFailureReason.STORAGE,
            )
        val known = setOf("com.app")
        assertTrue(transientDownloads(mapOf("com.app" to failed), known).isEmpty())
        assertTrue(hiddenRowPackages(mapOf("com.app" to failed), known).isEmpty())

        val shown =
            resolveRowUpdateState(
                app = waiting,
                existingState = UpdateState.Idle,
                entry = failed,
                hasActiveLocalJob = false,
                failedFallback = "failed",
            )
        assertEquals(InstallFailureReason.STORAGE, (shown as UpdateState.Error).installFailureReason)
        assertEquals(
            UpdateState.Idle,
            resolveRowUpdateState(
                app = waiting,
                existingState = shown,
                entry = null,
                hasActiveLocalJob = false,
                failedFallback = "failed",
            ),
        )
    }

    @Test
    fun aFailedInstallLeavesTheRowOnceTheRowNoLongerOffersThatBuild() {
        val failed =
            entry("com.app", DownloadStage.Failed).copy(
                releaseTag = "v1.99",
                installFailureReason = InstallFailureReason.STORAGE,
            )
        val shown = UpdateState.Error("failed", InstallFailureReason.STORAGE)

        fun rowStateFor(app: InstalledApp) =
            resolveRowUpdateState(
                app = app.toUi(),
                existingState = shown,
                entry = failed,
                hasActiveLocalJob = false,
                failedFallback = "failed",
            )

        assertEquals(shown, rowStateFor(installedApp()))
        assertEquals(UpdateState.Idle, rowStateFor(installedApp().copy(isUpdateAvailable = false)), "updated elsewhere")
        assertEquals(UpdateState.Idle, rowStateFor(installedApp().copy(updateCheckEnabled = false)))
        assertEquals(UpdateState.Idle, rowStateFor(installedApp().copy(latestVersion = "v2.0")))
    }

    @Test
    fun aParkedDownloadLeavesTheRowIdleSoTheLibraryGroupCanOfferIt() {
        assertEquals(
            UpdateState.Idle,
            mirroredUpdateState(DownloadStage.AwaitingInstall, errorMessage = null, failedFallback = "f"),
        )
        assertEquals(
            UpdateState.Idle,
            mirroredUpdateState(DownloadStage.Completed, errorMessage = null, failedFallback = "f"),
        )
    }

    @Test
    fun liveAndInstallingStagesKeepTheirOwnRowStates() {
        assertEquals(
            UpdateState.Downloading,
            mirroredUpdateState(DownloadStage.Queued, errorMessage = null, failedFallback = "f"),
        )
        assertEquals(
            UpdateState.Downloading,
            mirroredUpdateState(DownloadStage.Downloading, errorMessage = null, failedFallback = "f"),
        )
        assertEquals(
            UpdateState.Installing,
            mirroredUpdateState(DownloadStage.Installing, errorMessage = null, failedFallback = "f"),
        )
    }

    @Test
    fun anUpdateIsRecordedAsTheReleaseTheOrchestratorDownloaded() {
        val recovered =
            entry("com.app", DownloadStage.AwaitingInstall).copy(
                assetId = 43L,
                assetDigest = "sha256:11507a0e2f5e69d5dfa40a62a1bd7b6ee57e6bcd85c67c9b8431b36fff21c437",
                downloadUrl = "https://example.invalid/v2/name.apk",
                releaseTag = "v2",
                releaseId = 99L,
            )

        val marked = installedApp().markDownloadedUpdate(recovered, versionName = null, versionCode = null)

        assertTrue(marked.isPendingInstall)
        assertEquals(99L, marked.pendingInstallReleaseId)
        assertEquals(43L, marked.pendingInstallAssetId)
        assertEquals("sha256:11507a0e2f5e69d5dfa40a62a1bd7b6ee57e6bcd85c67c9b8431b36fff21c437", marked.pendingInstallAssetDigest)
        assertEquals("v2", marked.latestVersion)
        assertEquals("https://example.invalid/v2/name.apk", marked.latestAssetUrl)
        assertEquals("v2", marked.latestVersionName)
    }

    @Test
    fun resolveRowUpdateStateClearsStaleDownloadingWhenDismissedAndPreservesLocalPrecheck() {
        val upToDate = installedApp().copy(isUpdateAvailable = false, isPendingInstall = false).toUi()
        val withUpdate = installedApp().copy(isUpdateAvailable = true, isPendingInstall = false).toUi()

        assertEquals(
            UpdateState.Idle,
            resolveRowUpdateState(
                app = upToDate,
                existingState = UpdateState.Downloading,
                entry = null,
                hasActiveLocalJob = false,
                failedFallback = "failed",
            ),
        )
        assertEquals(
            UpdateState.CheckingUpdate,
            resolveRowUpdateState(
                app = upToDate,
                existingState = UpdateState.CheckingUpdate,
                entry = null,
                hasActiveLocalJob = true,
                failedFallback = "failed",
            ),
        )
        assertEquals(
            UpdateState.Idle,
            resolveRowUpdateState(
                app = upToDate,
                existingState = UpdateState.Error("old"),
                entry = null,
                hasActiveLocalJob = false,
                failedFallback = "failed",
            ),
        )
        assertEquals(
            UpdateState.Error("retry me"),
            resolveRowUpdateState(
                app = withUpdate,
                existingState = UpdateState.Error("retry me"),
                entry = null,
                hasActiveLocalJob = false,
                failedFallback = "failed",
            ),
        )
        assertEquals(
            UpdateState.Idle,
            resolveRowUpdateState(
                app = withUpdate.copy(updateCheckEnabled = false),
                existingState = UpdateState.Error("no button left to retry"),
                entry = null,
                hasActiveLocalJob = false,
                failedFallback = "failed",
            ),
        )
    }

    @Test
    fun aFileThatIsGoneKeepsTheTechnicalErrorOffTheRow() {
        val failed = entry("com.app", DownloadStage.Failed, error = "Unexpected code 404")

        fun rowStateFor(entry: OrchestratedDownload) =
            resolveRowUpdateState(
                app = installedApp().toUi(),
                existingState = UpdateState.Idle,
                entry = entry,
                hasActiveLocalJob = false,
                failedFallback = "failed",
            )

        assertEquals(UpdateState.Error("Unexpected code 404"), rowStateFor(failed))
        assertEquals(UpdateState.Error("failed"), rowStateFor(failed.copy(failureCode = FailureCode.AssetExpired)))
    }

    @Test
    fun multiSubappRepoDoesNotSuppressSiblingAwaitingOrFailedTransientCard() {
        val subappA =
            installedApp()
                .copy(
                    packageName = "com.owner.app.a",
                    repoId = 77L,
                    installedVersion = "v1.0",
                    installedAssetName = "subapp-a.apk",
                    isUpdateAvailable = false,
                    isPendingInstall = false,
                ).toUi()
        val siblingAwaiting =
            entry("owner/name", DownloadStage.AwaitingInstall).copy(
                repoId = 77L,
                releaseTag = "v1.0",
                assetName = "subapp-b.apk",
            )
        val siblingFailed =
            entry("owner/name", DownloadStage.Failed, error = "bad apk").copy(
                repoId = 77L,
                releaseTag = "v1.0",
                assetName = "subapp-b.apk",
            )
        val adoptedSelfAwaiting =
            entry("owner/name", DownloadStage.AwaitingInstall).copy(
                repoId = 77L,
                releaseTag = "v1.0",
                assetName = "subapp-a.apk",
            )
        val adoptedSelfCompleted =
            entry("owner/name", DownloadStage.Completed).copy(
                repoId = 77L,
                releaseTag = "v1.0",
                assetName = "subapp-a.apk",
            )

        val known = setOf(subappA.packageName)
        assertEquals(
            listOf("owner/name"),
            transientDownloads(mapOf("owner/name" to siblingAwaiting), known, listOf(subappA)).map { it.packageName },
            "Sibling APK AwaitingInstall card must remain visible",
        )
        assertEquals(
            listOf("owner/name"),
            transientDownloads(mapOf("owner/name" to siblingFailed), known, listOf(subappA)).map { it.packageName },
            "Sibling APK Failed card must never be hidden",
        )
        assertTrue(
            transientDownloads(mapOf("owner/name" to adoptedSelfAwaiting), known, listOf(subappA)).isEmpty(),
            "Adopted matching asset AwaitingInstall alias must be suppressed to avoid duplicate card",
        )
        assertEquals(
            listOf("owner/name"),
            settledCompletedAliasKeys(mapOf("owner/name" to adoptedSelfCompleted), listOf(subappA)),
            "Settled matching Completed alias must be marked for automatic dismiss",
        )
    }

    private fun installedApp() =
        InstalledApp(
            packageName = "com.app",
            repoId = 1L,
            repoName = "name",
            repoOwner = "owner",
            repoOwnerAvatarUrl = "",
            repoDescription = null,
            primaryLanguage = null,
            repoUrl = "https://example.invalid/owner/name",
            installedVersion = "v1",
            installedAssetName = "name.apk",
            installedAssetUrl = null,
            latestVersion = "v1.99",
            latestAssetName = "name.apk",
            latestAssetUrl = "https://example.invalid/v1.99/name.apk",
            latestAssetSize = 10L,
            appName = "Name",
            installSource = InstallSource.THIS_APP,
            installedAt = 0L,
            lastCheckedAt = 0L,
            lastUpdatedAt = 0L,
            isUpdateAvailable = true,
            signingFingerprint = null,
            systemArchitecture = "arm64-v8a",
            fileExtension = "apk",
        )
}

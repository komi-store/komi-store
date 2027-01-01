package zed.rainxch.core.domain.model.installation

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DigestSovereigntySettlementTest {
    private val digestOld = "sha256:${"1".repeat(64)}"
    private val digestNew = "sha256:${"2".repeat(64)}"

    private fun sampleApp(
        installedVersion: String = "1.0.0",
        latestVersion: String? = "1.0.0",
        installedReleaseId: Long? = 100L,
        installedAssetId: Long? = 900L,
        installedDigest: String? = digestOld,
        latestReleaseId: Long? = 100L,
        latestAssetId: Long? = 900L,
        latestDigest: String? = digestOld,
        latestVersionCode: Long? = 10L,
        boundAt: Long? = 1_000L,
        isUpdateAvailable: Boolean = false,
    ): InstalledApp =
        InstalledApp(
            packageName = "com.example.digest",
            repoId = 42L,
            repoName = "app",
            repoOwner = "acme",
            repoOwnerAvatarUrl = "",
            repoDescription = null,
            primaryLanguage = "Kotlin",
            repoUrl = "https://github.com/acme/app",
            installedVersion = installedVersion,
            installedAssetName = "app.apk",
            installedAssetUrl = "https://github.com/acme/app/releases/download/1.0.0/app.apk",
            latestVersion = latestVersion,
            latestAssetName = "app.apk",
            latestAssetUrl = "https://github.com/acme/app/releases/download/1.0.0/app.apk",
            latestAssetSize = 1024L,
            appName = "Digest App",
            installSource = InstallSource.THIS_APP,
            installedAt = 500L,
            lastCheckedAt = 500L,
            lastUpdatedAt = 500L,
            isUpdateAvailable = isUpdateAvailable,
            updateCheckEnabled = true,
            releaseNotes = null,
            systemArchitecture = "ARM64",
            fileExtension = "apk",
            isPendingInstall = false,
            installedVersionName = installedVersion,
            installedVersionCode = 10L,
            latestVersionName = latestVersion,
            latestVersionCode = latestVersionCode,
            signingFingerprint = "SIGNER",
            installedReleaseId = installedReleaseId,
            installedAssetId = installedAssetId,
            installedAssetDigest = installedDigest,
            latestReleaseId = latestReleaseId,
            latestAssetId = latestAssetId,
            latestAssetDigest = latestDigest,
            boundAt = boundAt,
        )

    @Test
    fun confirmInstallAndSettleKeepUpdateWhenRemoteRebuiltMidInstall() {
        val base =
            sampleApp(
                latestAssetId = 901L,
                latestDigest = digestNew,
                latestVersionCode = 10L,
                isUpdateAvailable = true,
            )
        val confirmed =
            base.confirmInstall(
                tag = "1.0.0",
                releaseId = 100L,
                assetId = 900L,
                assetDigest = digestOld,
                assetName = "app.apk",
                assetUrl = base.installedAssetUrl,
                versionName = "1.0.0",
                versionCode = 10L,
                signingFingerprint = "SIGNER",
                at = 2_000L,
            )
        assertTrue(confirmed.isUpdateAvailable)

        val staged =
            base.stageInstall(
                releaseId = 100L,
                assetId = 900L,
                assetDigest = digestOld,
                startedAt = 1_500L,
                pendingInstallVersionCode = 10L,
            )
        val settled =
            staged.settleInstallFromSystem(
                PendingInstallResolution.Reached(
                    resolvedTag = "1.0.0",
                    versionName = "1.0.0",
                    versionCode = 10L,
                    installedAt = 2_500L,
                ),
            )
        assertTrue(settled.isUpdateAvailable)
        assertEquals(2_500L, settled.boundAt)
    }

    @Test
    fun confirmAndSettleWithNewerSelfHealedAssetAdvanceLatestAssetWithoutFalseUpdate() {
        val staleLatest =
            sampleApp(
                installedAssetId = 899L,
                installedDigest = digestOld,
                latestAssetId = 899L,
                latestDigest = digestOld,
                latestVersionCode = 10L,
            )
        val confirmed =
            staleLatest.confirmInstall(
                tag = "1.0.0",
                releaseId = 100L,
                assetId = 900L,
                assetDigest = digestNew,
                assetName = "app.apk",
                assetUrl = staleLatest.installedAssetUrl,
                versionName = "1.0.0",
                versionCode = 10L,
                signingFingerprint = "SIGNER",
                at = 3_000L,
            )
        assertFalse(confirmed.isUpdateAvailable)
        assertEquals(900L, confirmed.latestAssetId)
        assertEquals(digestNew, confirmed.latestAssetDigest)

        val staged =
            staleLatest.stageInstall(
                releaseId = 100L,
                assetId = 900L,
                assetDigest = digestNew,
                startedAt = 2_000L,
                pendingInstallVersionCode = 10L,
            )
        val settled =
            staged.settleInstallFromSystem(
                PendingInstallResolution.Reached(
                    resolvedTag = "1.0.0",
                    versionName = "1.0.0",
                    versionCode = 10L,
                    installedAt = 3_500L,
                ),
            )
        assertFalse(settled.isUpdateAvailable)
        assertEquals(900L, settled.latestAssetId)
        assertEquals(digestNew, settled.latestAssetDigest)
    }

    @Test
    fun consecutiveSameVersionExternalReinstallsKeepAdvancingBoundAtAnchor() {
        val initial = sampleApp(boundAt = 1_000L, isUpdateAvailable = true)
        val firstExternal =
            SystemPackageInfo(
                packageName = initial.packageName,
                versionName = "1.0.0",
                versionCode = 10L,
                isInstalled = true,
                signingFingerprint = "SIGNER",
                lastUpdateTime = 2_000L,
            )
        assertTrue(initial.isInstalledAfterBinding(firstExternal))
        val afterFirst =
            initial.observeExternalInstall(
                versionName = firstExternal.versionName,
                versionCode = firstExternal.versionCode,
                signingFingerprint = firstExternal.signingFingerprint,
                installedAt = firstExternal.lastUpdateTime,
            )
        assertNull(afterFirst.installedAssetDigest)
        assertEquals(2_000L, afterFirst.boundAt)
        assertFalse(afterFirst.isUpdateAvailable)
        assertFalse(afterFirst.isInstalledAfterBinding(firstExternal))

        val secondExternal = firstExternal.copy(lastUpdateTime = 3_000L)
        assertTrue(afterFirst.isInstalledAfterBinding(secondExternal))
        val afterSecond =
            afterFirst.observeExternalInstall(
                versionName = secondExternal.versionName,
                versionCode = secondExternal.versionCode,
                signingFingerprint = secondExternal.signingFingerprint,
                installedAt = secondExternal.lastUpdateTime,
            )
        assertEquals(3_000L, afterSecond.boundAt)
        assertFalse(afterSecond.isUpdateAvailable)
    }
}

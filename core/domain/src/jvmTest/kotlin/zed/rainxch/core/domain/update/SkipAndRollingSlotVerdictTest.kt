package zed.rainxch.core.domain.update

import zed.rainxch.core.domain.model.installation.InstallSource
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.installation.observeExternalInstall
import zed.rainxch.core.domain.model.installation.snapshotStillNamesNewerBuild
import zed.rainxch.core.domain.model.system.SystemArchitecture
import zed.rainxch.core.domain.model.update.UpdateAvailability
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SkipAndRollingSlotVerdictTest {
    @Test
    fun skipped_rolling_slot_stays_skipped_until_time_and_digest_both_advance() {
        val baseRelease = rollingCiRelease(assetId = 9101L, digest = DIGEST_B, updatedAt = "2026-03-10T12:00:00Z")
        val skippedApp = skippedRollingApp()
        val binding = bound(id = 910L, assetId = 9100L, publishedAt = "2026-03-01T00:00:00Z", digest = DIGEST_A)

        val sameCheck = decide(skippedApp, binding, listOf(baseRelease))
        assertEquals(UpdateAvailability.UpToDate, sameCheck.result.availability)
        assertFalse(sameCheck.skipBecameStale)

        val emptyBaselineCheck = decide(skippedApp.copy(latestReleasePublishedAt = null), binding, listOf(baseRelease))
        assertEquals(UpdateAvailability.UpToDate, emptyBaselineCheck.result.availability)
        assertFalse(emptyBaselineCheck.skipBecameStale)

        val sameBytesNewerTime = rollingCiRelease(assetId = 9101L, digest = DIGEST_B, updatedAt = "2026-03-11T12:00:00Z")
        val sameBytesCheck = decide(skippedApp, binding, listOf(sameBytesNewerTime))
        assertEquals(UpdateAvailability.UpToDate, sameBytesCheck.result.availability)
        assertFalse(sameBytesCheck.skipBecameStale)

        val rebuiltNewerTime = rollingCiRelease(assetId = 9102L, digest = DIGEST_C, updatedAt = "2026-03-12T12:00:00Z")
        val supersededCheck = decide(skippedApp, binding, listOf(rebuiltNewerTime))
        assertEquals(UpdateAvailability.UpdateAvailable, supersededCheck.result.availability)
        assertTrue(supersededCheck.skipBecameStale)
    }

    @Test
    fun skipped_fixed_tag_ignores_rebuilds_and_offline_sync_until_newer_version_published() {
        val skippedFixedApp = skippedFixedVersionApp()
        val binding = bound(id = 915L, assetId = 9151L, publishedAt = "2026-02-01T00:00:00Z", digest = DIGEST_B)
        val rebuiltSameTag =
            RawReleaseEntry(
                id = 921L,
                tagName = "v1.2.0",
                publishedAt = "2026-03-05T00:00:00Z",
                assets =
                    listOf(
                        RawAssetEntry(
                            id = 9211L,
                            name = "app-1.2.0-rebuilt.apk",
                            downloadUrl = "https://example.test/1.2.0-rebuilt.apk",
                            downloadSize = 8192L,
                            downloadDigest = DIGEST_C,
                        ),
                    ),
            )

        val staySkipped = decide(skippedFixedApp, binding, listOf(rebuiltSameTag))
        assertEquals(UpdateAvailability.UpToDate, staySkipped.result.availability)
        assertFalse(staySkipped.skipBecameStale)
        assertFalse(skippedFixedApp.snapshotStillNamesNewerBuild(installedCode = 110L, installedVersion = "v1.1.0"))

        val afterOfflineSync =
            skippedFixedApp.observeExternalInstall(
                versionName = "1.1.0",
                versionCode = 110L,
                installedAt = 500L,
            )
        assertFalse(afterOfflineSync.isUpdateAvailable)
        assertEquals("v1.2.0", afterOfflineSync.skippedReleaseTag)

        val release130 =
            RawReleaseEntry(
                id = 930L,
                tagName = "v1.3.0",
                publishedAt = "2026-04-01T00:00:00Z",
                assets = listOf(RawAssetEntry(id = 9301L, name = "app-1.3.0.apk", downloadUrl = "https://x/1.3.apk", downloadSize = 2048L)),
            )
        val supersededBy130 = decide(skippedFixedApp, binding, listOf(release130))
        assertEquals(UpdateAvailability.UpdateAvailable, supersededBy130.result.availability)
        assertTrue(supersededBy130.skipBecameStale)
    }

    @Test
    fun unbound_ci_ignores_local_install_time_and_bound_multi_apk_ci_avoids_false_sibling_rebuild() {
        val batch = admit(listOf(multiApkCiRelease()))
        for (localInstallMs in listOf(1_000L, 9_999_999_999_999L)) {
            val unboundInput =
                UpdateEvaluationInput(
                    app = domainApp(installedVersion = "CI", includePreReleases = true),
                    binding = InstallBindingState.Unbound,
                    systemVersionCode = 100L,
                    systemLastUpdateTimeMs = localInstallMs,
                    canReadInstalledFile = true,
                )
            val narrowed = ScopeNarrower.narrow(batch, unboundInput, ApkMatcher)
            assertIs<ArbiterDecision.NeedsLocalProbe>(UpdateArbiter.decide(narrowed, unboundInput))
            val unproven =
                assertIs<ArbiterDecision.Final>(
                    UpdateArbiter.decide(narrowed, unboundInput, LocalProbeResult(localDigest = DIGEST_C, localSize = 5000L)),
                )
            assertEquals(UpdateAvailability.UpdateAvailable, unproven.result.availability)
            assertNull(unproven.result.advisory)
        }

        val boundDefaultInput =
            UpdateEvaluationInput(
                app =
                    domainApp(installedVersion = "CI", includePreReleases = true).copy(
                        installedAssetName = "EhViewer-default-arm64-v8a.apk",
                        assetFilterRegex = "oss",
                        detectAssetRebuildsInRelease = true,
                    ),
                binding = bound(id = 940L, assetId = 9401L, publishedAt = "2026-03-20T10:00:00Z", digest = DIGEST_A),
                systemVersionCode = 100L,
                canReadInstalledFile = false,
            )
        val narrowedToSibling = ScopeNarrower.narrow(batch, boundDefaultInput, ApkMatcher)
        assertEquals("EhViewer-oss-arm64-v8a.apk", assertNotNull(narrowedToSibling.matchedTarget).asset.name)
        val siblingVerdict = assertIs<ArbiterDecision.Final>(UpdateArbiter.decide(narrowedToSibling, boundDefaultInput))
        assertEquals(UpdateAvailability.UpToDate, siblingVerdict.result.availability)
    }

    private fun decide(
        app: InstalledApp,
        binding: InstallBindingState,
        releases: List<RawReleaseEntry>,
    ): ArbiterDecision.Final {
        val batch = admit(releases)
        val input = UpdateEvaluationInput(app = app, binding = binding, systemVersionCode = app.installedVersionCode)
        val narrowed = ScopeNarrower.narrow(batch, input, ApkMatcher)
        return assertIs<ArbiterDecision.Final>(UpdateArbiter.decide(narrowed, input))
    }

    private fun admit(releases: List<RawReleaseEntry>): ObservationBatch =
        assertNotNull(
            IngressGate.admit(
                RawWindowInput(
                    batchId = "skip-rolling-batch",
                    observedAtMonotonicMs = 10L,
                    sourceProfile = SourceContractProfile.githubDirect(),
                    rawReleases = releases,
                ),
            ),
        )

    private fun rollingCiRelease(
        assetId: Long,
        digest: String,
        updatedAt: String,
    ): RawReleaseEntry =
        RawReleaseEntry(
            id = 910L,
            tagName = "CI",
            publishedAt = "2024-01-15T00:00:00Z",
            isPrerelease = true,
            assets =
                listOf(
                    RawAssetEntry(
                        id = assetId,
                        name = "EhViewer-arm64-v8a.apk",
                        downloadUrl = "https://example.test/eh-ci.apk",
                        downloadSize = 4096L,
                        downloadDigest = digest,
                        updatedAt = updatedAt,
                    ),
                ),
        )

    private fun multiApkCiRelease(): RawReleaseEntry =
        RawReleaseEntry(
            id = 940L,
            tagName = "CI",
            publishedAt = "2024-05-01T00:00:00Z",
            isPrerelease = true,
            assets =
                listOf(
                    RawAssetEntry(
                        id = 9401L,
                        name = "EhViewer-default-arm64-v8a.apk",
                        downloadUrl = "https://example.test/eh-default.apk",
                        downloadSize = 4096L,
                        downloadDigest = DIGEST_A,
                        updatedAt = "2026-03-20T10:00:00Z",
                    ),
                    RawAssetEntry(
                        id = 9402L,
                        name = "EhViewer-oss-arm64-v8a.apk",
                        downloadUrl = "https://example.test/eh-oss.apk",
                        downloadSize = 4200L,
                        downloadDigest = DIGEST_B,
                        updatedAt = "2026-03-20T10:05:00Z",
                    ),
                ),
        )

    private fun skippedRollingApp(): InstalledApp =
        domainApp(installedVersion = "CI", includePreReleases = true).copy(
            skippedReleaseTag = "ci",
            latestVersion = "CI",
            latestReleaseId = 910L,
            latestAssetId = 9101L,
            latestAssetDigest = DIGEST_B,
            latestAssetSize = 4096L,
            latestReleasePublishedAt = "2026-03-10T12:00:00Z",
            detectAssetRebuildsInRelease = true,
        )

    private fun skippedFixedVersionApp(): InstalledApp =
        domainApp(installedVersion = "v1.1.0", includePreReleases = false).copy(
            installedVersionCode = 110L,
            latestVersion = "v1.2.0",
            latestVersionCode = 120L,
            latestReleaseId = 920L,
            latestAssetId = 9201L,
            latestAssetDigest = DIGEST_A,
            latestAssetSize = 2048L,
            latestReleasePublishedAt = "2026-03-01T00:00:00Z",
            skippedReleaseTag = "v1.2.0",
            detectAssetRebuildsInRelease = true,
            isUpdateAvailable = false,
        )

    private fun bound(
        id: Long,
        assetId: Long,
        publishedAt: String,
        digest: String,
    ): InstallBindingState.VerifiedBound =
        InstallBindingState.VerifiedBound(
            releaseId = id,
            assetId = assetId,
            assetDigest = digest,
            releasePublishedAt = publishedAt,
            boundAt = 100L,
        )

    private fun domainApp(
        installedVersion: String,
        includePreReleases: Boolean,
    ): InstalledApp =
        InstalledApp(
            packageName = "com.example.ehviewer",
            repoId = 1L,
            repoName = "EhViewer",
            repoOwner = "FooIbar",
            repoOwnerAvatarUrl = "",
            repoDescription = null,
            primaryLanguage = "Kotlin",
            repoUrl = "https://github.com/FooIbar/EhViewer",
            installedVersion = installedVersion,
            installedAssetName = "EhViewer.apk",
            installedAssetUrl = "https://example.test/eh.apk",
            latestVersion = installedVersion,
            latestAssetName = "EhViewer.apk",
            latestAssetUrl = "https://example.test/eh.apk",
            latestAssetSize = 4096L,
            appName = "EhViewer",
            installSource = InstallSource.THIS_APP,
            installedAt = 100L,
            lastCheckedAt = 100L,
            lastUpdatedAt = 100L,
            isUpdateAvailable = false,
            signingFingerprint = null,
            updateCheckEnabled = true,
            releaseNotes = "",
            systemArchitecture = SystemArchitecture.AARCH64.name,
            fileExtension = ".apk",
            includePreReleases = includePreReleases,
            installedVersionName = installedVersion,
            installedVersionCode = 100L,
        )

    private object ApkMatcher : AssetPlatformMatcher {
        override fun isInstallable(assetName: String): Boolean = assetName.endsWith(".apk", ignoreCase = true)

        override fun choosePrimary(candidates: List<AssetCandidate>): AssetCandidate? = candidates.firstOrNull()
    }

    private companion object {
        const val DIGEST_A = "sha256:ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        const val DIGEST_B = "sha256:cba06b5736faf67e54b07b561eae94395e774c517a7d910a54369e1263ccfbd4"
        const val DIGEST_C = "sha256:61be55a8e2f6b4e172338bddf184d6dbee29c98853e0a0485ecee7f27b9af0b4"
    }
}

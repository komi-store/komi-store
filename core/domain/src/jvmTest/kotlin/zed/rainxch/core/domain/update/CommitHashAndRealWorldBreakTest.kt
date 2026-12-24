package zed.rainxch.core.domain.update

import zed.rainxch.core.domain.model.installation.InstallSource
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.system.SystemArchitecture
import zed.rainxch.core.domain.model.update.UpdateAvailability
import zed.rainxch.core.domain.utils.VersionMath
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CommitHashAndRealWorldBreakTest {
    @Test
    fun commitHashIdentityInvariantPreventsAllFourHashCollisionDeadCorners() {
        val descA = VersionCoordinate.classify("0.1.3-12-g22f241b")
        val descB = VersionCoordinate.classify("0.1.3-12-g9988776")
        val descALong = VersionCoordinate.classify("0.1.3-12-g22f241b71")
        assertNull(VersionCoordinate.compareSameSystem(descA, descB))
        assertFalse(VersionMath.isSameVersion("0.1.3-12-g22f241b", "0.1.3-12-g9988776"))
        assertFalse(VersionMath.isProvenVersionDowngrade("0.1.3-12-g22f241b", "0.1.3-12-g9988776"))
        assertEquals(0, VersionCoordinate.compareSameSystem(descA, descALong))
        assertTrue(VersionMath.isSameVersion("0.1.3-12-g22f241b", "0.1.3-12-g22f241b71"))
        assertEquals(
            1,
            VersionCoordinate.compareSameSystem(
                VersionCoordinate.classify("0.1.3-1001-gbb40a7307"),
                VersionCoordinate.classify("0.1.3-983-g22f241b71"),
            ),
        )
        assertFalse(VersionMath.isSameVersion("1.4.0-g22f241b", "1.4.0-g9988776"))

        assertNull(
            VersionCoordinate.compareSameSystem(
                VersionCoordinate.classify("1.4.0+4c51e23"),
                VersionCoordinate.classify("1.4.0+9a8b7c6"),
            ),
        )
        assertFalse(VersionMath.isSameVersion("1.4.0+4c51e23", "1.4.0+9a8b7c6"))
        assertFalse(VersionMath.isProvenVersionDowngrade("1.4.0+4c51e23", "1.4.0+9a8b7c6"))
        assertFalse(VersionMath.isSameVersion("1.4.0+4c51e23", "v1.4.0"))
        assertFalse(VersionMath.isSameVersion("1.4.0+20261201.4c51e23", "1.4.0+20261201.9a8b7c6"))
        assertTrue(VersionMath.isSameVersion("1.4.0+102", "v1.4.0"))
        assertTrue(VersionMath.isSameVersion("1.4.0+20261201", "v1.4.0"))

        assertFalse(VersionMath.isSameVersion("13.6.0.r1086.2650830c", "13.6.0.r1086.abcdef12"))
        assertTrue(VersionMath.normalizeVersion("13.6.0.r1086.2650830c") != VersionMath.normalizeVersion("13.6.0.r1086.abcdef12"))
        assertTrue(VersionMath.normalizeVersion("1.2.3.g4c51e23") != VersionMath.normalizeVersion("1.2.3.g9a8b7c6"))

        listOf("a1b2c3d", "b987654", "f4c51e23", "1.2.0-f4c51e2", "1.2.0-a1b2c3d").forEach { raw ->
            val coord = assertIs<VersionCoordinate.OpaqueOrRolling>(VersionCoordinate.classify(raw))
            assertFalse(coord.isMutableRollingSlot, "$raw must be immutable commit snapshot")
            assertNotNull(coord.commitHash, "$raw must retain commitHash")
            assertFalse(VersionCoordinate.isPreRelease(coord))
        }
        assertFalse(VersionMath.isSameVersion("1.12.2-g4c51e23", "v1.12.2"))
        assertNull(
            VersionCoordinate.compareSameSystem(
                VersionCoordinate.classify("4.22.6-patch2"),
                VersionCoordinate.classify("4.22.6-983-g22f241b"),
            ),
        )
    }

    @Test
    fun provenDowngradeAndFlavorEquivalenceGuardRealWorldUpgrades() {
        assertFalse(VersionMath.isProvenVersionDowngrade("4.22.6", "4.22.6-patch1"))
        assertFalse(VersionMath.isProvenVersionDowngrade("0.1.3-983-g22f241b71", "0.1.3-1001-gbb40a7307"))
        assertFalse(VersionMath.isProvenVersionDowngrade("5.3.5", "v5.3.5-nightly"))
        assertFalse(VersionMath.isProvenVersionDowngrade("2025.11.07", "26.05"))
        assertTrue(VersionMath.isProvenVersionDowngrade("2.1.0-rc1", "2.0.5"))
        assertTrue(
            VersionMath.isProvenVersionDowngrade("5.3.5", "v5.3.5-nightly", "2026-05-01T00:00:00Z", "2026-04-01T00:00:00Z"),
        )
        assertFalse(VersionMath.isSameVersion("32.56", "32.56s"))
        assertTrue(VersionMath.isSameVersion("1.8.6-f", "1.8.6"))
        assertTrue(VersionMath.isSameVersion("0.5", "0.5.0"))
        assertTrue(VersionMath.isSameVersion("1.8.6-foss-arm64-v8a", "1.8.6"))
        assertFalse(VersionMath.isSameVersion("1.8.6-f-m", "1.8.6"))
    }

    @Test
    fun immutableSnapshotThunderbirdShortPreAndMixedSystemAheadWorkCorrectly() {
        val snapBatch = admit(listOf(release(id = 801L, tag = "26.12.4c51e23", publishedAt = "2026-12-20T12:00:00Z")))
        val snapInput =
            UpdateEvaluationInput(
                app = domainApp(installedVersion = "26.12.4c51e23", includePreReleases = true),
                binding = InstallBindingState.Unbound,
                systemVersionCode = 100L,
                systemLastUpdateTimeMs = 1_000L,
                canReadInstalledFile = true,
            )
        val snapDecision =
            assertIs<ArbiterDecision.Final>(
                UpdateArbiter.decide(
                    ScopeNarrower.narrow(snapBatch, snapInput, ApkMatcher),
                    snapInput,
                    LocalProbeResult(isSplitApk = true),
                ),
            )
        assertEquals(UpdateAvailability.UpToDate, snapDecision.result.availability)

        assertTrue(VersionMath.isPreReleaseTag("THUNDERBIRD_25_0b1"))
        assertEquals("Beta", VersionMath.preReleaseMarkerLabel("THUNDERBIRD_25_0b1"))
        val tbBatch = admit(listOf(release(id = 802L, tag = "THUNDERBIRD_24_0", publishedAt = "2026-01-01T00:00:00Z")))
        val tbInput =
            UpdateEvaluationInput(
                app = domainApp(installedVersion = "THUNDERBIRD_25_0b1", includePreReleases = false),
                binding = InstallBindingState.Unbound,
                systemVersionCode = 100L,
                canReadInstalledFile = false,
            )
        val tbFinal = assertIs<ArbiterDecision.Final>(UpdateArbiter.decide(ScopeNarrower.narrow(tbBatch, tbInput, ApkMatcher), tbInput))
        assertEquals(UpdateAdvisory.DOWNGRADE_REQUIRED, tbFinal.result.advisory)

        val mixedBatch =
            admit(
                listOf(
                    release(id = 803L, tag = "26.10.cb9a24d", publishedAt = "2026-10-01T00:00:00Z"),
                    release(id = 804L, tag = "26.09", publishedAt = "2026-09-01T00:00:00Z"),
                ),
            )
        val mixedInput =
            UpdateEvaluationInput(
                app = domainApp(installedVersion = "26.11", includePreReleases = false),
                binding = InstallBindingState.Unbound,
                systemVersionCode = 100L,
                systemLastUpdateTimeMs = 1_800_000_000_000L,
                canReadInstalledFile = false,
            )
        val mixedFinal =
            assertIs<ArbiterDecision.Final>(
                UpdateArbiter.decide(ScopeNarrower.narrow(mixedBatch, mixedInput, ApkMatcher), mixedInput),
            )
        assertEquals(null, mixedFinal.result.advisory)
    }

    @Test
    fun ciAndContinuousPreReleaseMarkersAndPureSameSystemAheadWork() {
        assertTrue(VersionMath.isExactSameVersion("CI", "ci"))
        assertTrue(VersionMath.isExactSameVersion("v1.2.0", "V1.2.0"))
        assertTrue(VersionMath.isPreReleaseTag("CI"))
        assertEquals("CI", VersionMath.preReleaseMarkerLabel("CI"))
        assertTrue(VersionMath.isPreReleaseTag("continuous"))
        assertEquals("Continuous", VersionMath.preReleaseMarkerLabel("continuous"))

        val pureSameSystemBatch =
            admit(
                listOf(
                    release(id = 805L, tag = "26.10", publishedAt = "2026-10-01T00:00:00Z"),
                    release(id = 806L, tag = "26.09", publishedAt = "2026-09-01T00:00:00Z"),
                ),
            )
        val pureSameSystemInput =
            UpdateEvaluationInput(
                app = domainApp(installedVersion = "26.11", includePreReleases = false),
                binding = InstallBindingState.Unbound,
                systemVersionCode = 100L,
                systemLastUpdateTimeMs = 1_000L,
                canReadInstalledFile = false,
            )
        val pureSameSystemFinal =
            assertIs<ArbiterDecision.Final>(
                UpdateArbiter.decide(
                    ScopeNarrower.narrow(pureSameSystemBatch, pureSameSystemInput, ApkMatcher),
                    pureSameSystemInput,
                ),
            )
        assertEquals(UpdateAdvisory.LOCAL_AHEAD_OF_REMOTE, pureSameSystemFinal.result.advisory)
    }

    private fun admit(releases: List<RawReleaseEntry>): ObservationBatch =
        assertNotNull(
            IngressGate.admit(
                RawWindowInput(
                    batchId = "hash-break-batch",
                    observedAtMonotonicMs = 1_000L,
                    sourceProfile = SourceContractProfile.githubDirect(),
                    rawReleases = releases,
                ),
            ),
        )

    private fun release(
        id: Long,
        tag: String,
        publishedAt: String,
    ): RawReleaseEntry =
        RawReleaseEntry(
            id = id,
            tagName = tag,
            publishedAt = publishedAt,
            assets =
                listOf(
                    RawAssetEntry(
                        id = id * 10L,
                        name = "app-$tag.apk",
                        downloadUrl = "https://example.test/$tag/app.apk",
                        downloadSize = 1024L,
                    ),
                ),
        )

    private fun domainApp(
        installedVersion: String,
        includePreReleases: Boolean,
    ): InstalledApp =
        InstalledApp(
            packageName = "com.example.app",
            repoId = 1L,
            repoName = "repo",
            repoOwner = "owner",
            repoOwnerAvatarUrl = "",
            repoDescription = null,
            primaryLanguage = null,
            repoUrl = "https://example.test/owner/repo",
            installedVersion = installedVersion,
            installedAssetName = null,
            installedAssetUrl = null,
            latestVersion = null,
            latestAssetName = null,
            latestAssetUrl = null,
            latestAssetSize = null,
            appName = "App",
            installSource = InstallSource.THIS_APP,
            signingFingerprint = null,
            installedAt = 1L,
            lastCheckedAt = 1L,
            lastUpdatedAt = 1L,
            isUpdateAvailable = false,
            includePreReleases = includePreReleases,
            systemArchitecture = SystemArchitecture.AARCH64.name,
            fileExtension = "apk",
            installedVersionCode = 100L,
        )

    private object ApkMatcher : AssetPlatformMatcher {
        override fun isInstallable(assetName: String): Boolean = assetName.endsWith(".apk", ignoreCase = true)

        override fun choosePrimary(candidates: List<AssetCandidate>): AssetCandidate? = candidates.firstOrNull()
    }
}

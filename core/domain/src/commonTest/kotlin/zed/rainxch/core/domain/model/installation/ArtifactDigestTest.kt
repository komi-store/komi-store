package zed.rainxch.core.domain.model.installation

import zed.rainxch.core.domain.model.update.UpdateAvailability
import zed.rainxch.core.domain.update.ArbiterDecision
import zed.rainxch.core.domain.update.AssetCandidate
import zed.rainxch.core.domain.update.InstallBindingState
import zed.rainxch.core.domain.update.LocalProbeResult
import zed.rainxch.core.domain.update.NarrowedContext
import zed.rainxch.core.domain.update.ObservationBatch
import zed.rainxch.core.domain.update.ReleaseCandidate
import zed.rainxch.core.domain.update.SelectedAssetMatch
import zed.rainxch.core.domain.update.SourceContractProfile
import zed.rainxch.core.domain.update.UpdateArbiter
import zed.rainxch.core.domain.update.UpdateEvaluationInput
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ArtifactDigestTest {
    private val hexA = "a".repeat(64)
    private val hexB = "b".repeat(64)

    @Test
    fun normalizeAndCanonicalAcceptBareAndPrefixedValidSha256Only() {
        assertEquals(hexA, ArtifactDigest.normalize("sha256:$hexA"))
        assertEquals(hexA, ArtifactDigest.normalize("  SHA256: ${hexA.uppercase()}  "))
        assertEquals(hexA, ArtifactDigest.normalize(hexA.uppercase()))
        assertEquals("sha256:$hexA", ArtifactDigest.canonical(hexA.uppercase()))

        assertNull(ArtifactDigest.normalize(null))
        assertNull(ArtifactDigest.normalize("   "))
        assertNull(ArtifactDigest.normalize("sha256:abcd"))
        assertNull(ArtifactDigest.normalize("sha256:${"g".repeat(64)}"))
        assertNull(ArtifactDigest.normalize("md5:$hexA"))
        assertNull(ArtifactDigest.normalize("sha512:$hexA"))
    }

    @Test
    fun matchesAndContradictsIgnoreCorruptValues() {
        assertTrue(ArtifactDigest.matches("sha256:$hexA", hexA.uppercase()))
        assertFalse(ArtifactDigest.contradicts("sha256:$hexA", hexA.uppercase()))

        assertFalse(ArtifactDigest.matches("sha256:$hexA", "sha256:$hexB"))
        assertTrue(ArtifactDigest.contradicts("sha256:$hexA", "sha256:$hexB"))

        assertFalse(ArtifactDigest.matches("sha256:corrupt", "sha256:corrupt"))
        assertFalse(ArtifactDigest.contradicts("sha256:corrupt", "sha256:$hexA"))
        assertFalse(
            parkedBytesMatch(
                installedHash = "sha256:corrupt",
                parkedDigest = "sha256:corrupt",
                parkedFileHash = null,
                releaseDigest = null,
            ),
        )
    }

    @Test
    fun unboundAndBoundStatMismatchBehaveConsistentlyWithUpdateArbiter() {
        val narrowed = nightlyNarrowedContext()
        val app =
            testInstalledApp(
                installedVersion = "nightly",
                installedVersionCode = 1L,
                latestVersion = "nightly",
                isUpdateAvailable = false,
            )

        val unboundDecision =
            assertIs<ArbiterDecision.Final>(
                UpdateArbiter.decide(
                    narrowed = narrowed,
                    state = UpdateEvaluationInput(app, InstallBindingState.Unbound, 1L, canReadInstalledFile = false),
                    localProbe = LocalProbeResult(bytesProvenDifferent = true),
                ),
            )
        assertEquals(UpdateAvailability.UpdateAvailable, unboundDecision.result.availability)

        val boundDecision =
            assertIs<ArbiterDecision.Final>(
                UpdateArbiter.decide(
                    narrowed = narrowed,
                    state =
                        UpdateEvaluationInput(
                            app = app,
                            binding = InstallBindingState.VerifiedBound(10L, 10L, null, null, 1L),
                            systemVersionCode = 1L,
                            canReadInstalledFile = false,
                        ),
                    localProbe = LocalProbeResult(bytesProvenDifferent = true),
                ),
            )
        assertEquals(UpdateAvailability.UpdateAvailable, boundDecision.result.availability)
    }

    private fun nightlyNarrowedContext(): NarrowedContext {
        val asset =
            AssetCandidate(
                id = 20L,
                name = "app-nightly.apk",
                contentType = "application/vnd.android.package-archive",
                downloadUrl = "https://example.invalid/app-nightly.apk",
                downloadSize = 1000L,
                downloadDigest = "sha256:$hexB",
                artifactSize = 1000L,
                artifactDigest = "sha256:$hexB",
            )
        val release =
            ReleaseCandidate(
                id = 10L,
                tagName = "nightly",
                name = "nightly",
                description = null,
                isPrerelease = true,
                isEffectivelyPreRelease = true,
                effectivePublishedAt = null,
                effectivePublishedAtEpochMs = null,
                assets = listOf(asset),
            )
        val batch =
            ObservationBatch(
                batchId = "b-1",
                observedAtMonotonicMs = 1L,
                sourceProfile = SourceContractProfile.githubDirect(),
                releases = listOf(release),
            )
        return NarrowedContext(
            batch = batch,
            appOwnedReleases = listOf(release),
            installedAnchor = null,
            installedIsPreRelease = true,
            matchedTarget = SelectedAssetMatch(release, asset, false, null, null),
        )
    }
}

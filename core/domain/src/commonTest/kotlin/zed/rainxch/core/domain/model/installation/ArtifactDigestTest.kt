package zed.rainxch.core.domain.model.installation

import zed.rainxch.core.domain.update.UpdateEvidenceAssessment
import zed.rainxch.core.domain.update.UpdateVerdict
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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
    fun unboundAndBoundStatMismatchAvoidReleaseTimestampGap() {
        val unboundEvidence =
            UpdateVerdict.Evidence(
                installed = UpdateVerdict.InstalledRelease(tag = "nightly", versionCode = 1L),
                stored =
                    UpdateVerdict.StoredRelease(
                        latestTag = "nightly",
                        latestVersionCode = null,
                        publishedAt = null,
                        wasUpdateAvailable = false,
                    ),
                matched =
                    UpdateVerdict.MatchedRelease(
                        tag = "nightly",
                        publishedAt = null,
                        isPrerelease = true,
                        assetDigest = "sha256:$hexB",
                    ),
                skippedTag = null,
                unboundBytesDiffer = true,
            )
        assertTrue(UpdateEvidenceAssessment.gaps(unboundEvidence).isEmpty())
        // Unbound bytes only say the install came from somewhere else, not that the release moved.
        assertFalse(UpdateVerdict.decide(unboundEvidence).isUpdateAvailable)

        val boundEvidence =
            unboundEvidence.copy(
                unboundBytesDiffer = false,
                bound =
                    UpdateVerdict.BoundRelease(
                        assetId = 10L,
                        assetDigest = null,
                        releasePublishedAt = null,
                        bytesProvenDifferent = true,
                    ),
            )
        assertTrue(UpdateEvidenceAssessment.gaps(boundEvidence).isEmpty())
    }
}

package zed.rainxch.core.domain.update

import zed.rainxch.core.domain.model.update.EvidenceField
import zed.rainxch.core.domain.model.update.EvidenceGap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class UpdateEvidenceAssessmentTest {
    @Test
    fun a_normal_version_comparison_has_no_gaps() {
        assertTrue(UpdateEvidenceAssessment.gaps(evidence()).isEmpty())
    }

    @Test
    fun a_missing_matched_version_is_a_version_gap() {
        val gaps = UpdateEvidenceAssessment.gaps(evidence(matchedTag = ""))

        assertEquals(listOf(EvidenceGap(EvidenceField.VERSION)), gaps)
    }

    @Test
    fun a_completely_missing_installed_version_is_an_installed_gap() {
        val gaps =
            UpdateEvidenceAssessment.gaps(
                evidence(
                    installedTag = null,
                    installedVersionName = null,
                    installedVersionCode = 0L,
                ),
            )

        assertTrue(EvidenceGap(EvidenceField.INSTALLED_VERSION) in gaps)
    }

    @Test
    fun a_timestamp_tracked_tag_without_a_timestamp_cannot_be_compared() {
        val gaps = UpdateEvidenceAssessment.gaps(evidence(matchedTag = "nightly"))

        assertEquals(listOf(EvidenceGap(EvidenceField.RELEASE_TIMESTAMP)), gaps)
    }

    @Test
    fun a_timestamp_tracked_tag_with_a_timestamp_is_comparable() {
        val gaps =
            UpdateEvidenceAssessment.gaps(
                evidence(matchedTag = "nightly", matchedPublishedAt = "2026-11-29T00:00:00Z"),
            )

        assertTrue(gaps.isEmpty())
    }

    @Test
    fun a_timestamp_tracked_tag_without_a_timestamp_is_comparable_when_digests_are_present() {
        val gaps =
            UpdateEvidenceAssessment.gaps(
                evidence(
                    matchedTag = "nightly",
                    matchedPublishedAt = null,
                    matchedAssetDigest = "sha256:9834876dcfb05cb167a5c24953eba58c4ac89b1adf57f28f2f9d09af107ee8f0",
                    selfAttestedDigest = "sha256:9834876dcfb05cb167a5c24953eba58c4ac89b1adf57f28f2f9d09af107ee8f0",
                ),
            )

        assertTrue(gaps.isEmpty())
    }

    @Test
    fun an_unorderable_tag_without_timestamp_or_artifact_is_unknown() {
        val gaps = UpdateEvidenceAssessment.gaps(evidence(matchedTag = "main"))

        assertEquals(listOf(EvidenceGap(EvidenceField.ARTIFACT_DIGEST)), gaps)
    }

    @Test
    fun an_unorderable_tag_with_a_timestamp_is_comparable() {
        val gaps =
            UpdateEvidenceAssessment.gaps(
                evidence(
                    matchedTag = "main",
                    matchedPublishedAt = "2026-11-29T00:00:00Z",
                    installedPublishedAt = "2026-11-01T00:00:00Z",
                ),
            )

        assertTrue(gaps.isEmpty())
    }

    @Test
    fun a_distinct_unorderable_tag_without_an_installed_timestamp_is_a_timestamp_gap() {
        val gaps =
            UpdateEvidenceAssessment.gaps(
                evidence(
                    installedTag = "release-a",
                    matchedTag = "release-b",
                    matchedPublishedAt = "2026-11-29T00:00:00Z",
                ),
            )

        assertEquals(listOf(EvidenceGap(EvidenceField.RELEASE_TIMESTAMP)), gaps)
    }

    private fun evidence(
        installedTag: String? = "1.0.0",
        installedVersionName: String? = "1.0.0",
        installedVersionCode: Long = 100L,
        installedPublishedAt: String? = null,
        matchedTag: String = "2.0.0",
        matchedPublishedAt: String? = null,
        matchedAssetDigest: String? = null,
        selfAttestedDigest: String? = null,
    ): UpdateVerdict.Evidence =
        UpdateVerdict.Evidence(
            installed =
                UpdateVerdict.InstalledRelease(
                    tag = installedTag,
                    versionCode = installedVersionCode,
                    versionName = installedVersionName,
                    publishedAt = installedPublishedAt,
                ),
            stored =
                UpdateVerdict.StoredRelease(
                    latestTag = null,
                    latestVersionCode = null,
                    publishedAt = null,
                    wasUpdateAvailable = false,
                ),
            matched =
                UpdateVerdict.MatchedRelease(
                    tag = matchedTag,
                    publishedAt = matchedPublishedAt,
                    isPrerelease = false,
                    assetDigest = matchedAssetDigest,
                ),
            skippedTag = null,
            selfAttestedDigest = selfAttestedDigest,
        )
}

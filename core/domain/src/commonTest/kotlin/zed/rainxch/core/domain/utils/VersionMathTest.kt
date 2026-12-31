package zed.rainxch.core.domain.utils

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VersionMathTest {
    @Test
    fun underscore_delimited_preview_tags_stay_out_of_stable_updates() {
        assertTrue(VersionMath.isPreReleaseTag("v4.5.0_beta05"))
        assertTrue(VersionMath.isPreReleaseTag("nightly_20261227"))
        assertEquals("RC", VersionMath.preReleaseMarkerLabel("app_1.2_RC2_android"))
    }

    @Test
    fun marker_fragments_inside_words_are_not_previews() {
        assertFalse(VersionMath.isPreReleaseTag("alphabet_2.0"))
        assertFalse(VersionMath.isPreReleaseTag("v1.0_previewable"))
        assertEquals(null, VersionMath.preReleaseMarkerLabel("device_v1.0"))
    }

    @Test
    fun a_stored_timestamp_only_counts_while_it_parses() {
        assertEquals("2026-10-01T00:00:00Z", VersionMath.publishedAtOrNull("2026-10-01T00:00:00Z"))
        assertEquals(null, VersionMath.publishedAtOrNull("not-a-date"))
        assertEquals(null, VersionMath.publishedAtOrNull("   "))
        assertEquals(null, VersionMath.publishedAtOrNull(null))
    }

    @Test
    fun normalize_preserves_opaque_marker_tags() {
        assertEquals("nightly-a1b2c3d", VersionMath.normalizeVersion("nightly-a1b2c3d"))
        assertEquals("canary-deadbeef", VersionMath.normalizeVersion("canary-deadbeef"))
        assertEquals("nightly-abc123", VersionMath.normalizeVersion("vnightly-abc123"))
        assertEquals("nightly", VersionMath.normalizeVersion("nightly"))
        assertEquals("beta-x7z92", VersionMath.normalizeVersion("beta-x7z92"))
        assertEquals("rolling-abc123", VersionMath.normalizeVersion("rolling-abc123"))
        assertEquals("rolling", VersionMath.normalizeVersion("rolling"))
    }

    @Test
    fun normalize_extracts_digits_from_calver_nightly() {
        assertEquals("20260731", VersionMath.normalizeVersion("nightly-20260731"))
        assertEquals("20260801", VersionMath.normalizeVersion("nightly-20260801"))
        assertEquals("20260801", VersionMath.normalizeVersion("rolling-20260801"))
    }

    @Test
    fun normalize_semver_unaffected() {
        assertEquals("1.2.3", VersionMath.normalizeVersion("1.2.3"))
        assertEquals("1.2.3-beta", VersionMath.normalizeVersion("v1.2.3-beta"))
        assertEquals("2.0.9.1", VersionMath.normalizeVersion("2.0.9.1"))
    }

    @Test
    fun unparseable_hash_prereleases_are_not_reconcilable() {
        assertFalse(
            VersionMath.versionsReconcilable(
                "26.08.21fae85",
                "26.08.11f15e4",
            ),
        )
        assertFalse(
            VersionMath.versionsReconcilable(
                "26.08.ac0a687",
                "26.08.11f15e4",
            ),
        )
        assertFalse(
            VersionMath.versionsReconcilable(
                "1.2.3fabc",
                "1.2.4",
            ),
        )
    }

    @Test
    fun opaque_marker_detects_release_tag_alone() {
        assertTrue(VersionMath.isOpaqueMarker("nightly"))
        assertTrue(VersionMath.isOpaqueMarker("nightly-abc"))
        assertTrue(VersionMath.isOpaqueMarker("rolling"))
        assertFalse(VersionMath.isOpaqueMarker("1.0.0"))
        assertFalse(VersionMath.isOpaqueMarker("nightly-20260731"))
    }

    @Test
    fun marker_with_a_dotted_digit_suffix_stays_numerically_comparable() {
        assertFalse(VersionMath.isOpaqueMarker("beta-1.2.3"))
        assertFalse(VersionMath.isTimestampTrackedTag("beta-1.2.3"))
        assertFalse(VersionMath.isOpaqueMarker("rc-1.0.10"))
        assertFalse(VersionMath.isTimestampTrackedTag("rc-1.0.10"))
        assertTrue(VersionMath.isTimestampTrackedTag("nightly-2026.08.01"))
        assertFalse(VersionMath.versionsReconcilable("nightly-2026.08.01", "1.5.0"))
        assertTrue(VersionMath.isVersionNewer("beta-1.10.0", "beta-1.9.0"))
        assertTrue(VersionMath.isVersionNewer("rc-1.0.10", "rc-1.0.9"))
        assertFalse(VersionMath.isVersionNewer("beta-1.9.0", "beta-1.10.0"))
    }

    @Test
    fun timestamp_tracked_covers_opaque_and_hash_tails() {
        assertTrue(VersionMath.isTimestampTrackedTag("nightly"))
        assertTrue(VersionMath.isTimestampTrackedTag("rolling"))
        assertFalse(VersionMath.isOpaqueMarker("26.08.11f15e4"))
        assertTrue(VersionMath.isTimestampTrackedTag("26.08.11f15e4"))
        assertTrue(VersionMath.isTimestampTrackedTag("1.2.3fabc"))
        assertFalse(VersionMath.isTimestampTrackedTag("1.2.3"))
        assertFalse(VersionMath.isTimestampTrackedTag(null))
    }

    @Test
    fun versions_reconcilable_semver() {
        assertTrue(VersionMath.versionsReconcilable("1.2.3", "1.2.4"))
        assertTrue(VersionMath.versionsReconcilable("v1.2.3", "1.2.3"))
    }

    @Test
    fun versions_reconcilable_rejects_hash_mismatch() {
        assertFalse(VersionMath.versionsReconcilable("2.0.9.1", "2.0.9-1c19925b5"))
        assertFalse(VersionMath.versionsReconcilable("nightly-abc", "1.2.3"))
    }

    @Test
    fun calver_compares_within_year_calver_and_rolling_nightly_uses_timeline() {
        assertTrue(VersionMath.isTimestampTrackedTag("nightly-20260801"))
        assertFalse(VersionMath.versionsReconcilable("nightly-20260801", "1.5.0"))
        assertFalse(VersionMath.isVersionNewer("nightly-20260801", "1.5.0"))
        assertTrue(VersionMath.isVersionNewer("20260801", "20260731"))
        assertFalse(VersionMath.isVersionNewer("20260731", "20260801"))
        assertFalse(VersionMath.versionsReconcilable("20260801", "1.5.0"))
    }

    @Test
    fun semver_comparison_regression() {
        assertTrue(VersionMath.isVersionNewer("1.2.4", "1.2.3"))
        assertFalse(VersionMath.isVersionNewer("1.2.3", "1.2.4"))
        assertTrue(VersionMath.isVersionNewer("2.0.0", "1.9.9"))
        assertFalse(VersionMath.isVersionNewer("1.0.0-alpha", "1.0.0"))
    }

    @Test
    fun beta_release_comparison_detects_newer_build() {
        assertTrue(VersionMath.isVersionNewer("3.26.16-beta.20", "3.26.16-beta.19"))
        assertFalse(VersionMath.isVersionNewer("3.26.16-beta.19", "3.26.16-beta.20"))
        assertTrue(VersionMath.isVersionNewer("1.2.3-beta-10", "1.2.3-beta-9"))
        assertFalse(VersionMath.isVersionNewer("1.2.3-beta-9", "1.2.3-beta-10"))
    }

    @Test
    fun nightly_tags_with_a_version_are_ordered_by_number() {
        val older = "nightly-0.1.3-983-g22f241b71-20261212-064108"
        val newer = "nightly-0.1.3-1001-gbb40a7307-20261216-142454"

        assertTrue(VersionMath.isVersionNewer(newer, older))
        assertFalse(VersionMath.isVersionNewer(older, newer))
        assertTrue(VersionMath.isVersionNewer(newer, "0.1.3-983-g22f241b71"))
        assertFalse(VersionMath.isVersionNewer("0.1.3-983-g22f241b71", newer))
        assertTrue(VersionMath.isVersionNewer("0.1.4", newer))
        assertFalse(VersionMath.isVersionNewer(newer, "0.1.4"))
    }

    @Test
    fun nightly_tag_and_apk_name_of_the_same_commit_are_the_same_build() {
        val tag = "nightly-0.1.3-1001-gbb40a7307-20261216-142454"

        assertFalse(VersionMath.isVersionNewer(tag, "0.1.3-1001-gbb40a7307"))
        assertFalse(VersionMath.isVersionNewer("0.1.3-1001-gbb40a7307", tag))
        assertTrue(VersionMath.isSameVersion(tag, "0.1.3-1001-gbb40a7307"))
    }

    @Test
    fun nightly_ranks_after_the_release_it_is_named_after() {
        val tag = "nightly-0.1.3-1001-gbb40a7307-20261216-142454"

        assertTrue(VersionMath.isVersionNewer(tag, "0.1.3"))
        assertFalse(VersionMath.isVersionNewer("0.1.3", tag))
        assertTrue(VersionMath.isVersionNewer(tag, "0.1.3-beta.1"))
        assertTrue(VersionMath.isVersionNewer("nightly-v0.1.4-3-gabcdef1", "nightly-v0.1.4"))
        assertFalse(VersionMath.isVersionNewer("nightly-v0.1.4", "nightly-v0.1.4-3-gabcdef1"))
    }

    @Test
    fun nightly_tags_with_a_version_stay_on_publish_time() {
        val tag = "nightly-0.1.3-1001-gbb40a7307-20261216-142454"

        assertTrue(VersionMath.isTimestampTrackedTag(tag))
        assertFalse(VersionMath.versionsReconcilable("0.1.3-1001-gbb40a7307", tag))
        assertFalse(VersionMath.isExactSameVersion("0.1.3-1001-gbb40a7307", tag))
    }

    @Test
    fun nightly_date_and_commit_tags_are_not_read_as_versions() {
        assertTrue(VersionMath.isTimestampTrackedTag("nightly-2026-12-01"))
        assertTrue(VersionMath.isTimestampTrackedTag("nightly-12e4567"))
        assertEquals(VersionMath.Scheme.Unknown, VersionMath.detectScheme("nightly-2026-12-01"))
        assertEquals(VersionMath.Scheme.Unknown, VersionMath.detectScheme("nightly-20261201"))
        assertEquals(VersionMath.Scheme.Unknown, VersionMath.detectScheme("nightly-12e4567"))
        assertTrue(VersionMath.isVersionNewer("nightly-2026-12-02", "nightly-2026-12-01"))
        assertTrue(VersionMath.isVersionNewer("nightly-20261202", "nightly-20261201"))
        assertTrue(VersionMath.isVersionNewer("nightly-12e4567", "2.7.1"))
    }

    @Test
    fun nightly_is_prerelease_tag() {
        assertTrue(VersionMath.isPreReleaseTag("nightly"))
        assertTrue(VersionMath.isPreReleaseTag("nightly-abc"))
        assertTrue(VersionMath.isPreReleaseTag("nightly-20260731"))
        assertTrue(VersionMath.isPreReleaseTag("rolling"))
        assertTrue(VersionMath.isPreReleaseTag("rolling-abc"))
        assertFalse(VersionMath.isPreReleaseTag("v1.2.3"))
        assertFalse(VersionMath.isPreReleaseTag("1.2.3"))
    }

    @Test
    fun nightly_marker_label() {
        assertEquals("Nightly", VersionMath.preReleaseMarkerLabel("nightly"))
        assertEquals("Nightly", VersionMath.preReleaseMarkerLabel("nightly-abc"))
        assertEquals("Nightly", VersionMath.preReleaseMarkerLabel("v1.2.3-nightly"))
        assertEquals("Rolling", VersionMath.preReleaseMarkerLabel("rolling"))
        assertEquals("Rolling", VersionMath.preReleaseMarkerLabel("rolling-abc"))
    }

    @Test
    fun detect_scheme_for_nightly() {
        assertEquals(VersionMath.Scheme.Unknown, VersionMath.detectScheme("nightly"))
        assertEquals(VersionMath.Scheme.Unknown, VersionMath.detectScheme("nightly-abc"))
        assertEquals(VersionMath.Scheme.SemVer, VersionMath.detectScheme("v1.2.3-nightly"))
        assertEquals(VersionMath.Scheme.CalVer, VersionMath.detectScheme("2026-07-31"))
    }

    @Test
    fun published_at_parses_z_and_numeric_offsets_to_the_same_instant() {
        val utc = VersionMath.parsePublishedAtToInstant("2026-09-17T15:27:32Z")
        val plusTwo = VersionMath.parsePublishedAtToInstant("2026-09-17T17:27:32+02:00")
        val minusSeven = VersionMath.parsePublishedAtToInstant("2026-09-17T08:27:32-07:00")

        assertEquals(1789658852000L, utc?.toEpochMilliseconds())
        assertEquals(utc, plusTwo)
        assertEquals(utc, minusSeven)
    }

    @Test
    fun published_at_parse_failure_degrades_to_null() {
        assertEquals(null, VersionMath.parsePublishedAtToInstant(null))
        assertEquals(null, VersionMath.parsePublishedAtToInstant(""))
        assertEquals(null, VersionMath.parsePublishedAtToInstant("   "))
        assertEquals(null, VersionMath.parsePublishedAtToInstant("2026-09-17T15:27:32"))
        assertEquals(null, VersionMath.parsePublishedAtToInstant("refs/tags/nightly"))
        assertEquals(null, VersionMath.parsePublishedAtToInstant("not-a-time"))
    }

    @Test
    fun is_published_at_after_orders_absolute_time_not_lexicographic() {
        assertFalse(
            VersionMath.isPublishedAtAfter(
                "2026-09-17T17:27:32+02:00",
                "2026-09-17T15:27:32Z",
            ),
        )
        assertFalse(
            VersionMath.isPublishedAtAfter(
                "2026-09-17T17:27:32+02:00",
                "2026-09-17T16:00:00Z",
            ),
        )
        assertTrue(
            VersionMath.isPublishedAtAfter(
                "2026-09-17T18:27:32+02:00",
                "2026-09-17T15:27:32Z",
            ),
        )
        assertFalse(VersionMath.isPublishedAtAfter("not-a-time", "2026-09-17T15:27:32Z"))
        assertFalse(VersionMath.isPublishedAtAfter("2026-09-17T15:27:32Z", "not-a-time"))
    }

    @Test
    fun release_identity_says_nothing_without_both_sides() {
        assertTrue(
            VersionMath.releaseObjectChanged(
                matchedReleaseId = 900L,
                matchedAssetId = null,
                storedReleaseId = 800L,
                storedAssetId = null,
            ),
        )
        assertTrue(
            VersionMath.releaseObjectChanged(
                matchedReleaseId = null,
                matchedAssetId = 999L,
                storedReleaseId = null,
                storedAssetId = 901L,
            ),
        )
        assertFalse(
            VersionMath.releaseObjectChanged(
                matchedReleaseId = 900L,
                matchedAssetId = 901L,
                storedReleaseId = null,
                storedAssetId = null,
            ),
        )
        assertFalse(
            VersionMath.releaseObjectChanged(
                matchedReleaseId = null,
                matchedAssetId = null,
                storedReleaseId = 800L,
                storedAssetId = 801L,
            ),
        )
    }

    @Test
    fun asset_identity_falls_back_to_size_and_says_nothing_without_evidence() {
        assertTrue(
            VersionMath.assetIdentityChanged(
                matchedDigest = null,
                matchedSize = 2_000L,
                storedDigest = null,
                storedSize = 1_000L,
            ),
        )
        assertTrue(
            VersionMath.assetIdentityChanged(
                matchedDigest = "sha256:81cc5b17018674b401b42f35ba07bb79e211239c23bffe658da1577e3e646877",
                matchedSize = 1_000L,
                storedDigest = "sha256:61be55a8e2f6b4e172338bddf184d6dbee29c98853e0a0485ecee7f27b9af0b4",
                storedSize = 1_000L,
            ),
        )
        assertFalse(
            VersionMath.assetIdentityChanged(
                matchedDigest = null,
                matchedSize = null,
                storedDigest = null,
                storedSize = null,
            ),
        )
        assertFalse(
            VersionMath.assetIdentityChanged(
                matchedDigest = "sha256:61be55a8e2f6b4e172338bddf184d6dbee29c98853e0a0485ecee7f27b9af0b4",
                matchedSize = null,
                storedDigest = null,
                storedSize = null,
            ),
        )
    }

    @Test
    fun asset_version_in_name_ignores_the_path_prefix_and_strips_the_extension() {
        assertEquals("1.2.3", VersionMath.assetVersionInName("assets/app-1.2.3.apk"))
        assertEquals("1.2.3", VersionMath.assetVersionInName("app-v1.2.3.apk"))
        assertEquals("1.2.3", VersionMath.assetVersionInName("app-1.2.3.zip"))
        assertNull(VersionMath.assetVersionInName("app.apk"))
        assertNull(VersionMath.assetVersionInName(null))
    }

    @Test
    fun asset_version_in_name_keeps_a_numeric_tail() {
        assertEquals("1.2.3", VersionMath.assetVersionInName("app-1.2.3"))
        assertEquals("1.2.3.4", VersionMath.assetVersionInName("app-1.2.3.4"))
    }

    @Test
    fun asset_versions_compare_numerically_with_missing_parts_as_zero() {
        assertEquals(0, VersionMath.compareAssetVersions("1.0", "1.0.0"))
        assertTrue(VersionMath.compareAssetVersions("1.10", "1.2") > 0)
        assertTrue(VersionMath.compareAssetVersions("1.2", "1.10") < 0)
    }

    @Test
    fun normalize_preserves_plus_commit_hash_and_revision_hash_tails() {
        assertEquals("1.4.0+4c51e23", VersionMath.normalizeVersion("v1.4.0+4c51e23"))
        assertEquals("1.4.0", VersionMath.normalizeVersion("v1.4.0+102"))
        assertEquals("13.6.0.r1086.2650830c", VersionMath.normalizeVersion("13.6.0.r1086.2650830c"))
        assertEquals("13.6.0.r1086.abcdef12", VersionMath.normalizeVersion("13.6.0.r1086.abcdef12"))
        assertEquals("1.2.3.g4c51e23", VersionMath.normalizeVersion("1.2.3.g4c51e23"))
        assertEquals("32.56s", VersionMath.normalizeVersion("32.56s"))
        assertEquals("1.8.6", VersionMath.normalizeVersion("1.8.6-foss-arm64-v8a"))
    }
}

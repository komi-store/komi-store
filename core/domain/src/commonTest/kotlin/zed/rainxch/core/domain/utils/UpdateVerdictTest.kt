package zed.rainxch.core.domain.utils

import zed.rainxch.core.domain.model.installation.InstallSource
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.update.UpdateAvailability
import zed.rainxch.core.domain.update.ArbiterDecision
import zed.rainxch.core.domain.update.AssetCandidate
import zed.rainxch.core.domain.update.AssetPlatformMatcher
import zed.rainxch.core.domain.update.IngressGate
import zed.rainxch.core.domain.update.InstallBindingState
import zed.rainxch.core.domain.update.LocalProbeResult
import zed.rainxch.core.domain.update.RawAssetEntry
import zed.rainxch.core.domain.update.RawReleaseEntry
import zed.rainxch.core.domain.update.RawWindowInput
import zed.rainxch.core.domain.update.ScopeNarrower
import zed.rainxch.core.domain.update.SourceContractProfile
import zed.rainxch.core.domain.update.UpdateArbiter
import zed.rainxch.core.domain.update.UpdateEvaluationInput
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@Suppress("LargeClass")
class UpdateVerdictTest {
    private data class BoundInput(
        val releaseId: Long? = null,
        val assetId: Long?,
        val assetDigest: String?,
        val releasePublishedAt: String?,
    )

    private data class VerdictOutcome(
        val isUpdateAvailable: Boolean,
        val skipBecameStale: Boolean,
        val adoptedInstalledTag: String?,
        val adoptMatchedTag: Boolean,
    )

    // The id changed because the asset was re-uploaded, but the bytes did not: a locally
    // confirmed digest that equals the release's digest must keep the verdict at "no update".
    @Test
    fun a_confirmed_matching_digest_makes_a_republished_tag_a_non_update() {
        val result =
            decide(
                installedTag = "2.0.5",
                installedVersionName = "2.0.5",
                matchedTag = "v2.0.5",
                matchedPublishedAt = "2026-10-20T00:00:00Z",
                matchedAssetId = 900L,
                matchedAssetDigest = DIGEST_A,
                detectAssetRebuildsInRelease = true,
                bound =
                    BoundInput(
                        assetId = 899L,
                        assetDigest = DIGEST_A,
                        releasePublishedAt = "2026-10-01T00:00:00Z",
                    ),
            )

        assertFalse(result.isUpdateAvailable)
    }

    // A real device reports versionName "2.0.5" while the tag is "v2.0.5". That name match
    // must not short-circuit a bound rebuild check when per-app rebuild detection is enabled.
    @Test
    fun a_republished_stable_tag_the_device_reports_by_name_is_still_an_update() {
        val result =
            decide(
                installedTag = "2.0.5",
                installedVersionName = "2.0.5",
                matchedTag = "v2.0.5",
                matchedPublishedAt = "2026-10-20T00:00:00Z",
                matchedAssetId = 900L,
                detectAssetRebuildsInRelease = true,
                bound =
                    BoundInput(
                        assetId = 899L,
                        assetDigest = null,
                        releasePublishedAt = "2026-10-01T00:00:00Z",
                    ),
            )

        assertTrue(result.isUpdateAvailable)
    }

    // A re-released stable tag cannot be seen by the version comparison; different bytes plus a
    // later publish time is the signal that a rebuild happened when opt-in is enabled.
    @Test
    fun a_republished_stable_tag_with_new_bytes_and_a_later_time_is_an_update() {
        val result =
            decide(
                installedTag = "2.0.5",
                installedVersionCode = 205L,
                matchedTag = "2.0.5",
                matchedPublishedAt = "2026-10-20T00:00:00Z",
                matchedAssetId = 900L,
                detectAssetRebuildsInRelease = true,
                bound =
                    BoundInput(
                        assetId = 899L,
                        assetDigest = null,
                        releasePublishedAt = "2026-10-01T00:00:00Z",
                    ),
            )

        assertTrue(result.isUpdateAvailable)
    }

    @Test
    fun a_republished_stable_tag_stays_quiet_when_per_app_rebuild_detection_is_off() {
        val result =
            decide(
                installedTag = "2.0.5",
                installedVersionCode = 205L,
                matchedTag = "2.0.5",
                matchedPublishedAt = "2026-10-20T00:00:00Z",
                matchedAssetId = 900L,
                detectAssetRebuildsInRelease = false,
                bound =
                    BoundInput(
                        assetId = 899L,
                        assetDigest = null,
                        releasePublishedAt = "2026-10-01T00:00:00Z",
                    ),
            )

        assertFalse(result.isUpdateAvailable)
    }

    @Test
    fun a_republished_stable_tag_with_the_same_bytes_is_not_an_update() {
        val result =
            decide(
                installedTag = "2.0.5",
                matchedTag = "2.0.5",
                matchedPublishedAt = "2026-10-20T00:00:00Z",
                matchedAssetId = 899L,
                detectAssetRebuildsInRelease = true,
                bound =
                    BoundInput(
                        assetId = 899L,
                        assetDigest = null,
                        releasePublishedAt = "2026-10-01T00:00:00Z",
                    ),
            )

        assertFalse(result.isUpdateAvailable)
    }

    @Test
    fun a_republished_stable_tag_with_an_older_time_is_not_an_update() {
        val result =
            decide(
                installedTag = "2.0.5",
                matchedTag = "2.0.5",
                matchedPublishedAt = "2026-09-01T00:00:00Z",
                matchedAssetId = 900L,
                detectAssetRebuildsInRelease = true,
                bound =
                    BoundInput(
                        assetId = 899L,
                        assetDigest = null,
                        releasePublishedAt = "2026-10-01T00:00:00Z",
                    ),
            )

        assertFalse(result.isUpdateAvailable)
    }

    // The device runs a pre-release built after the stable it is being compared with. Once the
    // channel is stable the tag comparison decides, otherwise a newer stable release stays hidden.
    @Test
    fun a_newer_stable_tag_wins_over_a_bound_prerelease_timestamp() {
        val result =
            decide(
                installedTag = "2.0.4",
                installedVersionCode = 204L,
                storedLatestTag = "2.0.5",
                storedPublishedAt = "2026-09-01T00:00:00Z",
                matchedTag = "2.0.5",
                matchedPublishedAt = "2026-09-01T00:00:00Z",
                bound =
                    BoundInput(
                        assetId = 11L,
                        assetDigest = DIGEST_C,
                        releasePublishedAt = "2026-10-01T00:00:00Z",
                    ),
            )

        assertTrue(result.isUpdateAvailable)
    }

    // A nightly install cannot be ordered against a versioned tag, so its binding still decides:
    // a stable release published after the installed build is an update.
    @Test
    fun a_bound_nightly_still_sees_a_later_stable_release() {
        val result =
            decide(
                installedTag = "nightly",
                matchedTag = "v2.0.5",
                matchedPublishedAt = "2026-09-20T00:00:00Z",
                matchedAssetId = 22L,
                bound =
                    BoundInput(
                        assetId = 11L,
                        assetDigest = null,
                        releasePublishedAt = "2026-09-08T00:00:00Z",
                    ),
            )

        assertTrue(result.isUpdateAvailable)
    }

    // com.yunx.app: v1.2.8 was offered, installed another way, and the device reported 1.2.8 while
    // the stored tag stayed at 1.2.6. The arbiter must adopt the matched tag and stop reporting.
    @Test
    fun a_release_the_device_already_runs_is_not_an_update() {
        val result =
            decide(
                installedTag = "1.2.6",
                installedVersionCode = 12L,
                installedVersionName = "1.2.8",
                storedLatestTag = "v1.2.8",
                matchedTag = "v1.2.8",
                matchedPublishedAt = "2026-10-03T11:38:10Z",
            )
        assertFalse(result.isUpdateAvailable)
    }

    @Test
    fun a_release_the_device_already_runs_is_not_an_update_for_a_prerelease_too() {
        val result =
            decide(
                installedTag = "3.26.16-beta.42",
                installedVersionCode = 18503L,
                installedVersionName = "3.26.16-beta.44",
                storedLatestTag = "3.26.16-beta.44",
                matchedTag = "3.26.16-beta.44",
                matchedPublishedAt = "2026-10-02T17:31:28Z",
                matchedIsPrerelease = true,
            )
        assertFalse(result.isUpdateAvailable)
    }

    @Test
    fun a_version_the_device_does_not_report_is_still_an_update() {
        val result =
            decide(
                installedTag = "1.2.6",
                installedVersionCode = 10L,
                installedVersionName = "1.2.6",
                storedLatestTag = "v1.2.6",
                matchedTag = "v1.2.8",
                matchedPublishedAt = "2026-10-03T11:38:10Z",
            )
        assertTrue(result.isUpdateAvailable)
    }

    // The evidence has to be exact, not merely equal after normalisation: "1.2.8.0" and "1.2.8"
    // normalise alike, and treating that as proof would swallow a real update.
    @Test
    fun a_name_that_only_normalises_to_the_matched_tag_is_not_evidence() {
        val result =
            decide(
                installedTag = "1.2.7",
                installedVersionCode = 100L,
                installedVersionName = "1.2.8.0",
                storedLatestTag = "v1.2.7",
                matchedTag = "v1.2.8",
                matchedPublishedAt = "2026-10-03T11:38:10Z",
            )
        assertTrue(result.isUpdateAvailable)
    }

    // A "v" prefix is not a difference, so a device reporting "v1.2.8" is on release "v1.2.8".
    @Test
    fun a_leading_v_does_not_hide_that_the_device_runs_the_matched_release() {
        val result =
            decide(
                installedTag = "1.2.6",
                installedVersionCode = 12L,
                installedVersionName = "v1.2.8",
                storedLatestTag = "v1.2.8",
                matchedTag = "v1.2.8",
                matchedPublishedAt = "2026-10-03T11:38:10Z",
            )
        assertFalse(result.isUpdateAvailable)
    }

    @Test
    fun without_a_reported_name_the_tag_is_still_the_baseline() {
        val result =
            decide(
                installedTag = "1.2.6",
                installedVersionCode = 12L,
                installedVersionName = null,
                storedLatestTag = "v1.2.8",
                matchedTag = "v1.2.8",
                matchedPublishedAt = "2026-10-03T11:38:10Z",
            )
        assertTrue(result.isUpdateAvailable)
    }

    @Test
    fun the_stale_tag_is_adopted_when_the_device_runs_the_matched_release() {
        val result =
            decide(
                installedTag = "1.2.6",
                installedVersionCode = 12L,
                installedVersionName = "1.2.8",
                storedLatestTag = "v1.2.8",
                matchedTag = "v1.2.8",
                matchedPublishedAt = "2026-10-03T11:38:10Z",
            )
        assertFalse(result.isUpdateAvailable)
        assertEquals("v1.2.8", result.adoptedInstalledTag)
    }

    @Test
    fun a_rolling_tag_rebuild_is_an_update_even_when_the_name_matches_the_tag() {
        val result =
            decide(
                installedTag = "nightly",
                installedVersionName = "nightly",
                matchedTag = "nightly",
                storedLatestTag = "nightly",
                storedPublishedAt = "2026-08-01T00:00:00Z",
                matchedPublishedAt = "2026-08-02T00:00:00Z",
                matchedIsPrerelease = true,
            )
        assertTrue(result.isUpdateAvailable)
        assertEquals(null, result.adoptedInstalledTag)
    }

    @Test
    fun a_rolling_tag_reupload_is_an_update_even_when_the_name_matches_the_tag() {
        val result =
            decide(
                installedTag = "nightly",
                installedVersionName = "nightly",
                matchedTag = "nightly",
                storedLatestTag = "nightly",
                storedPublishedAt = "2026-08-01T00:00:00Z",
                matchedPublishedAt = "2026-08-01T00:00:00Z",
                storedAssetDigest = DIGEST_A,
                matchedAssetDigest = DIGEST_B,
                matchedIsPrerelease = true,
                selfAttestedDigest = DIGEST_A,
            )
        assertTrue(result.isUpdateAvailable)
    }

    @Test
    fun semver_newer_reports_update() {
        val result = decide(installedTag = "1.0.0", matchedTag = "1.1.0")
        assertTrue(result.isUpdateAvailable)
    }

    @Test
    fun semver_not_newer_stays_silent() {
        val result = decide(installedTag = "1.2.0", matchedTag = "1.1.0")
        assertFalse(result.isUpdateAvailable)
    }

    @Test
    fun beta_build_bump_reports_update() {
        val result =
            decide(
                installedTag = "3.26.16-beta.19",
                matchedTag = "3.26.16-beta.20",
                matchedIsPrerelease = true,
            )
        assertTrue(result.isUpdateAvailable)
    }

    @Test
    fun nightly_first_scan_after_install_is_quiet() {
        val result =
            decide(
                installedTag = "nightly",
                matchedTag = "nightly",
                matchedPublishedAt = "2026-08-01T00:00:00Z",
                storedPublishedAt = null,
                matchedIsPrerelease = true,
            )
        assertFalse(result.isUpdateAvailable)
    }

    @Test
    fun first_scan_still_reports_a_different_build_when_baseline_time_is_older() {
        val result =
            decide(
                installedTag = "26.09.01",
                matchedTag = "nightly",
                storedPublishedAt = "2026-07-01T00:00:00Z",
                matchedPublishedAt = "2026-08-01T00:00:00Z",
                matchedIsPrerelease = true,
            )
        assertTrue(result.isUpdateAvailable)
    }

    @Test
    fun nightly_newer_published_at_reports_update() {
        val result =
            decide(
                installedTag = "nightly",
                matchedTag = "nightly",
                storedLatestTag = "nightly",
                storedPublishedAt = "2026-08-01T00:00:00Z",
                matchedPublishedAt = "2026-08-02T00:00:00Z",
                matchedIsPrerelease = true,
            )
        assertTrue(result.isUpdateAvailable)
    }

    @Test
    fun nightly_same_timestamp_retains_update_until_installed() {
        val result =
            decide(
                installedTag = "nightly",
                matchedTag = "nightly",
                storedLatestTag = "nightly",
                storedPublishedAt = "2026-08-01T00:00:00Z",
                wasUpdateAvailable = true,
                matchedPublishedAt = "2026-08-01T00:00:00Z",
                matchedIsPrerelease = true,
            )
        assertTrue(result.isUpdateAvailable)
    }

    @Test
    fun nightly_same_timestamp_no_baseline_change_stays_silent() {
        val result =
            decide(
                installedTag = "nightly",
                matchedTag = "nightly",
                storedLatestTag = "nightly",
                storedPublishedAt = "2026-08-01T00:00:00Z",
                wasUpdateAvailable = false,
                matchedPublishedAt = "2026-08-01T00:00:00Z",
                matchedIsPrerelease = true,
            )
        assertFalse(result.isUpdateAvailable)
    }

    @Test
    fun nightly_null_matched_timestamp_is_silent() {
        val result =
            decide(
                installedTag = "nightly",
                matchedTag = "nightly",
                matchedPublishedAt = null,
                storedPublishedAt = "2026-08-01T00:00:00Z",
                matchedIsPrerelease = true,
            )
        assertFalse(result.isUpdateAvailable)
    }

    @Test
    fun installerx_older_hash_still_detected_when_baseline_advances() {
        val result =
            decide(
                installedTag = "26.08.21fae85",
                installedVersionCode = 1509L,
                matchedTag = "26.08.11f15e4",
                matchedPublishedAt = "2026-08-26T07:15:10Z",
                storedPublishedAt = "2026-08-01T00:00:00Z",
                matchedIsPrerelease = true,
            )
        assertTrue(result.isUpdateAvailable)
    }

    @Test
    fun installerx_hash_tail_routes_to_timestamp_without_the_prerelease_flag() {
        val result =
            decide(
                installedTag = "26.08.21fae85",
                matchedTag = "26.08.11f15e4",
                matchedPublishedAt = "2026-08-26T07:15:10Z",
                storedPublishedAt = "2026-08-01T00:00:00Z",
                matchedIsPrerelease = false,
            )
        assertTrue(result.isUpdateAvailable)
    }

    @Test
    fun installerx_reused_hash_tail_without_prerelease_flag_uses_timestamp_when_rebuild_enabled() {
        val result =
            decide(
                installedTag = "26.08.11f15e4",
                matchedTag = "26.08.11f15e4",
                matchedPublishedAt = "2026-08-26T07:15:10Z",
                storedPublishedAt = "2026-08-20T00:00:00Z",
                matchedIsPrerelease = false,
                detectAssetRebuildsInRelease = true,
            )
        assertTrue(result.isUpdateAvailable)
    }

    @Test
    fun codes_match_short_circuits_to_silent() {
        val result =
            decide(
                installedTag = "1.0.0",
                installedVersionCode = 100L,
                matchedVersionCode = 100L,
                matchedTag = "1.0.0",
            )
        assertFalse(result.isUpdateAvailable)
    }

    @Test
    fun skipped_nightly_is_offered_again_once_the_tag_is_rebuilt() {
        val result =
            decide(
                installedTag = "nightly",
                matchedTag = "nightly",
                skippedTag = "nightly",
                matchedPublishedAt = "2026-08-02T00:00:00Z",
                storedPublishedAt = "2026-08-01T00:00:00Z",
                matchedIsPrerelease = true,
            )
        assertTrue(result.skipBecameStale)
        assertTrue(result.isUpdateAvailable)
    }

    @Test
    fun skipped_nightly_is_released_when_the_asset_is_replaced_with_newer_time() {
        val result =
            decide(
                installedTag = "nightly",
                matchedTag = "nightly",
                skippedTag = "nightly",
                matchedPublishedAt = "2026-09-25T11:46:11Z",
                storedPublishedAt = "2026-09-24T11:46:11Z",
                matchedIsPrerelease = true,
                storedAssetId = 801L,
                matchedAssetId = 901L,
            )
        assertTrue(result.skipBecameStale)
        assertTrue(result.isUpdateAvailable)
    }

    @Test
    fun skipped_nightly_stays_skipped_while_the_build_is_unchanged() {
        val result =
            decide(
                installedTag = "nightly",
                matchedTag = "nightly",
                skippedTag = "nightly",
                matchedPublishedAt = "2026-08-01T00:00:00Z",
                storedPublishedAt = "2026-08-01T00:00:00Z",
                matchedIsPrerelease = true,
            )
        assertFalse(result.skipBecameStale)
        assertFalse(result.isUpdateAvailable)
    }

    @Test
    fun skipped_nightly_survives_a_missing_timestamp_baseline() {
        val result =
            decide(
                installedTag = "nightly",
                matchedTag = "nightly",
                skippedTag = "nightly",
                matchedPublishedAt = "2026-08-02T00:00:00Z",
                storedPublishedAt = null,
                matchedIsPrerelease = true,
            )
        assertFalse(result.skipBecameStale)
        assertFalse(result.isUpdateAvailable)
    }

    @Test
    fun skipped_plain_tag_outlives_a_republished_timestamp() {
        val result =
            decide(
                installedTag = "1.0.0",
                matchedTag = "1.1.0",
                skippedTag = "1.1.0",
                matchedPublishedAt = "2026-08-02T00:00:00Z",
                storedPublishedAt = "2026-08-01T00:00:00Z",
            )
        assertFalse(result.skipBecameStale)
        assertFalse(result.isUpdateAvailable)
    }

    @Test
    fun skipped_tag_is_silent() {
        val result = decide(skippedTag = "1.1.0", matchedTag = "1.1.0")
        assertFalse(result.isUpdateAvailable)
    }

    @Test
    fun skipped_tag_becomes_stale_when_newer_release_appears() {
        val result = decide(skippedTag = "1.1.0", matchedTag = "1.2.0")
        assertTrue(result.skipBecameStale)
        assertTrue(result.isUpdateAvailable)
    }

    @Test
    fun stable_vs_nightly_is_irreconcilable_and_silent() {
        val result =
            decide(
                installedTag = "nightly",
                matchedTag = "2.0.0",
                matchedIsPrerelease = false,
            )
        assertFalse(result.isUpdateAvailable)
    }

    @Test
    fun a_stable_release_with_other_bytes_is_not_an_update_for_a_nightly_without_a_known_date() {
        val measuredFile =
            decide(
                installedTag = "nightly",
                matchedTag = "2.0.0",
                matchedAssetDigest = DIGEST_B,
                selfAttestedDigest = DIGEST_A,
            )
        val recordedInstall =
            decide(
                installedTag = "nightly",
                matchedTag = "2.0.0",
                matchedAssetDigest = DIGEST_B,
                bound = BoundInput(releaseId = 400L, assetId = 401L, assetDigest = DIGEST_A, releasePublishedAt = null),
            )
        assertFalse(measuredFile.isUpdateAvailable)
        assertFalse(recordedInstall.isUpdateAvailable)
    }

    @Test
    fun an_older_stable_release_does_not_replace_the_nightly_update_that_was_offered() {
        val result =
            decide(
                installedTag = "nightly",
                storedLatestTag = "nightly",
                storedPublishedAt = "2026-08-20T00:00:00Z",
                wasUpdateAvailable = true,
                matchedTag = "2.0.0",
                matchedPublishedAt = "2026-08-01T00:00:00Z",
                matchedAssetDigest = DIGEST_B,
                selfAttestedDigest = DIGEST_A,
            )
        assertFalse(result.isUpdateAvailable)
    }

    @Test
    fun stable_vs_nightly_without_timeline_is_irreconcilable_and_silent() {
        val result =
            decide(
                installedTag = "nightly",
                matchedTag = "2.0.0",
                matchedIsPrerelease = false,
            )
        assertFalse(result.isUpdateAvailable)
    }

    @Test
    fun skipped_nightly_same_instant_in_offset_form_is_not_a_rebuild() {
        val result =
            decide(
                installedTag = "nightly",
                matchedTag = "nightly",
                skippedTag = "nightly",
                matchedPublishedAt = "2026-09-17T17:27:32+02:00",
                storedPublishedAt = "2026-09-17T15:27:32Z",
                matchedIsPrerelease = true,
            )
        assertFalse(result.skipBecameStale)
        assertFalse(result.isUpdateAvailable)
    }

    @Test
    fun skipped_nightly_genuinely_later_offset_timestamp_releases_the_skip() {
        val result =
            decide(
                installedTag = "nightly",
                matchedTag = "nightly",
                skippedTag = "nightly",
                matchedPublishedAt = "2026-09-17T18:27:32+02:00",
                storedPublishedAt = "2026-09-17T15:27:32Z",
                matchedIsPrerelease = true,
            )
        assertTrue(result.skipBecameStale)
        assertTrue(result.isUpdateAvailable)
    }

    @Test
    fun skipped_nightly_is_released_even_when_the_stored_code_already_matches_installed() {
        val result =
            decide(
                installedTag = "nightly",
                installedVersionCode = 500L,
                storedLatestTag = "nightly",
                storedLatestVersionCode = 500L,
                storedPublishedAt = "2026-08-01T00:00:00Z",
                skippedTag = "nightly",
                matchedTag = "nightly",
                matchedPublishedAt = "2026-08-02T00:00:00Z",
                matchedIsPrerelease = true,
            )
        assertTrue(result.skipBecameStale)
        assertTrue(result.isUpdateAvailable)
    }

    @Test
    fun skipped_nightly_stays_skipped_when_matching_codes_but_the_publish_time_did_not_move() {
        val result =
            decide(
                installedTag = "nightly",
                installedVersionCode = 500L,
                storedLatestTag = "nightly",
                storedLatestVersionCode = 500L,
                storedPublishedAt = "2026-08-01T00:00:00Z",
                skippedTag = "nightly",
                matchedTag = "nightly",
                matchedPublishedAt = "2026-08-01T00:00:00Z",
                matchedIsPrerelease = true,
            )
        assertFalse(result.skipBecameStale)
        assertFalse(result.isUpdateAvailable)
    }

    @Test
    fun stable_install_keeps_its_tag_when_a_newer_nightly_is_matched() {
        val result =
            decide(
                installedTag = "2.0.2",
                installedVersionCode = 202L,
                storedLatestTag = "2.0.2",
                storedLatestVersionCode = 202L,
                storedPublishedAt = "2026-08-01T00:00:00Z",
                matchedTag = "nightly",
                matchedPublishedAt = "2026-09-01T00:00:00Z",
                matchedIsPrerelease = true,
            )
        assertTrue(result.isUpdateAvailable)
        assertFalse(result.adoptMatchedTag)
    }

    @Test
    fun a_rebuilt_nightly_is_reported_from_its_bound_release_identity_alone() {
        val result =
            decide(
                installedTag = "nightly",
                installedVersionCode = 500L,
                matchedTag = "nightly",
                matchedPublishedAt = "2026-09-24T11:46:11Z",
                matchedIsPrerelease = true,
                matchedReleaseId = 900L,
                matchedAssetId = 901L,
                matchedAssetDigest = DIGEST_B,
                bound =
                    BoundInput(
                        releaseId = 800L,
                        assetId = 801L,
                        assetDigest = DIGEST_A,
                        releasePublishedAt = "2026-09-24T11:46:11Z",
                    ),
            )
        assertTrue(result.isUpdateAvailable)
    }

    @Test
    fun an_untouched_nightly_is_quiet_even_with_identities_recorded() {
        val result =
            decide(
                installedTag = "nightly",
                installedVersionCode = 500L,
                matchedTag = "nightly",
                matchedPublishedAt = "2026-09-24T11:46:11Z",
                matchedIsPrerelease = true,
                matchedReleaseId = 900L,
                matchedAssetId = 901L,
                matchedAssetDigest = DIGEST_A,
                matchedAssetSize = 1024L,
                bound =
                    BoundInput(
                        releaseId = 900L,
                        assetId = 901L,
                        assetDigest = DIGEST_A,
                        releasePublishedAt = "2026-09-24T11:46:11Z",
                    ),
            )
        assertFalse(result.isUpdateAvailable)
    }

    @Test
    fun a_nightly_whose_asset_was_swapped_is_reported_again() {
        val result =
            decide(
                installedTag = "nightly",
                installedVersionCode = 500L,
                matchedTag = "nightly",
                matchedPublishedAt = "2026-09-24T11:46:11Z",
                matchedIsPrerelease = true,
                matchedAssetDigest = DIGEST_B,
                matchedAssetSize = 70_543_755L,
                selfAttestedDigest = DIGEST_A,
            )
        assertTrue(result.isUpdateAvailable)
    }

    @Test
    fun a_nightly_that_was_not_rebuilt_anywhere_stays_quiet() {
        val result =
            decide(
                installedTag = "nightly",
                installedVersionCode = 500L,
                matchedTag = "nightly",
                matchedPublishedAt = "2026-09-24T11:46:11Z",
                matchedIsPrerelease = true,
                matchedAssetDigest = DIGEST_A,
                matchedAssetSize = 70_543_755L,
                selfAttestedDigest = DIGEST_A,
            )
        assertFalse(result.isUpdateAvailable)
    }

    @Test
    fun a_recreated_nightly_with_identical_bytes_is_vetoed_by_digest_match() {
        val result =
            decide(
                installedTag = "nightly",
                installedVersionCode = 500L,
                storedPublishedAt = "2026-09-24T11:46:11Z",
                matchedTag = "nightly",
                matchedPublishedAt = "2026-09-25T02:00:00Z",
                matchedIsPrerelease = true,
                matchedAssetDigest = DIGEST_A,
                matchedAssetSize = 70_543_755L,
                selfAttestedDigest = DIGEST_A,
            )
        assertFalse(result.isUpdateAvailable)
    }

    @Test
    fun a_later_release_with_a_different_file_is_an_update() {
        val result =
            decide(
                installedTag = "26.09.8",
                matchedTag = "26.09.8a",
                matchedPublishedAt = "2026-09-08T12:00:00Z",
                matchedAssetId = 22L,
                matchedAssetDigest = DIGEST_B,
                bound =
                    BoundInput(
                        releaseId = 10L,
                        assetId = 11L,
                        assetDigest = DIGEST_A,
                        releasePublishedAt = "2026-09-08T00:00:00Z",
                    ),
            )
        assertTrue(result.isUpdateAvailable)
    }

    @Test
    fun a_rebuilt_nightly_with_a_changed_file_is_an_update() {
        val result =
            decide(
                installedTag = "nightly",
                matchedTag = "nightly",
                matchedPublishedAt = "2026-09-25T02:00:00Z",
                matchedIsPrerelease = true,
                matchedReleaseId = 200L,
                matchedAssetId = 200L,
                bound =
                    BoundInput(
                        releaseId = 100L,
                        assetId = 100L,
                        assetDigest = null,
                        releasePublishedAt = "2026-09-24T11:46:11Z",
                    ),
            )
        assertTrue(result.isUpdateAvailable)
    }

    @Test
    fun the_same_asset_id_stays_quiet_even_when_the_tag_reads_differently() {
        val result =
            decide(
                installedTag = "nightly",
                matchedTag = "nightly-20260910",
                matchedPublishedAt = "2026-09-10T00:00:00Z",
                matchedIsPrerelease = true,
                matchedAssetId = 42L,
                bound =
                    BoundInput(
                        releaseId = 40L,
                        assetId = 42L,
                        assetDigest = null,
                        releasePublishedAt = "2026-09-01T00:00:00Z",
                    ),
            )
        assertFalse(result.isUpdateAvailable)
    }

    @Test
    fun a_matching_digest_beats_a_new_asset_id() {
        val result =
            decide(
                installedTag = "1.0.0",
                matchedTag = "1.1.0",
                matchedPublishedAt = "2026-09-10T00:00:00Z",
                matchedAssetId = 8L,
                matchedAssetDigest = DIGEST_A,
                bound =
                    BoundInput(
                        releaseId = 7L,
                        assetId = 7L,
                        assetDigest = DIGEST_A,
                        releasePublishedAt = "2026-09-01T00:00:00Z",
                    ),
            )
        assertFalse(result.isUpdateAvailable)
    }

    @Test
    fun a_different_file_from_an_earlier_release_is_not_an_update() {
        val result =
            decide(
                installedTag = "nightly",
                matchedTag = "nightly",
                matchedPublishedAt = "2026-08-01T00:00:00Z",
                matchedIsPrerelease = true,
                matchedReleaseId = 6L,
                matchedAssetId = 6L,
                matchedAssetDigest = DIGEST_B,
                bound =
                    BoundInput(
                        releaseId = 5L,
                        assetId = 5L,
                        assetDigest = DIGEST_A,
                        releasePublishedAt = "2026-09-01T00:00:00Z",
                    ),
            )
        assertFalse(result.isUpdateAvailable)
    }

    @Test
    fun a_skipped_release_stays_skipped_for_a_bound_record() {
        val result =
            decide(
                installedTag = "1.0.0",
                matchedTag = "1.1.0",
                matchedPublishedAt = "2026-08-01T00:00:00Z",
                matchedAssetId = 22L,
                skippedTag = "1.1.0",
                bound =
                    BoundInput(
                        assetId = 11L,
                        assetDigest = null,
                        releasePublishedAt = "2026-07-01T00:00:00Z",
                    ),
            )
        assertFalse(result.isUpdateAvailable)
    }

    @Test
    fun a_bound_record_on_the_matched_file_is_up_to_date_whatever_the_tags_say() {
        val unbound = decide(installedTag = "1.0.0", matchedTag = "1.1.0", matchedAssetId = 42L)
        assertTrue(unbound.isUpdateAvailable)

        val bound =
            decide(
                installedTag = "1.0.0",
                matchedTag = "1.1.0",
                matchedAssetId = 42L,
                matchedAssetDigest = DIGEST_A,
                bound =
                    BoundInput(
                        assetId = 42L,
                        assetDigest = DIGEST_A,
                        releasePublishedAt = "2026-07-01T00:00:00Z",
                    ),
            )
        assertFalse(bound.isUpdateAvailable)
    }

    @Test
    fun a_bound_record_reports_a_later_file_the_tags_cannot_tell_apart() {
        val unbound =
            decide(
                installedTag = "26.09.8",
                matchedTag = "26.09.8a",
                matchedPublishedAt = "2026-09-08T12:00:00Z",
                matchedAssetId = 22L,
            )
        assertFalse(unbound.isUpdateAvailable)

        val bound =
            decide(
                installedTag = "26.09.8",
                matchedTag = "26.09.8a",
                matchedPublishedAt = "2026-09-08T12:00:00Z",
                matchedAssetId = 22L,
                bound =
                    BoundInput(
                        assetId = 11L,
                        assetDigest = null,
                        releasePublishedAt = "2026-09-08T00:00:00Z",
                    ),
            )
        assertTrue(bound.isUpdateAvailable)
    }

    @Test
    fun an_asset_replaced_in_place_with_identical_bytes_is_not_a_new_build() {
        val result =
            decide(
                installedTag = "nightly",
                installedVersionCode = 500L,
                matchedTag = "nightly",
                matchedPublishedAt = "2026-09-24T11:46:11Z",
                matchedIsPrerelease = true,
                matchedAssetDigest = DIGEST_A,
                matchedAssetSize = 70_543_755L,
                matchedReleaseId = 700L,
                matchedAssetId = 901L,
                bound =
                    BoundInput(
                        releaseId = 700L,
                        assetId = 801L,
                        assetDigest = DIGEST_A,
                        releasePublishedAt = "2026-09-24T11:46:11Z",
                    ),
            )
        assertFalse(result.isUpdateAvailable)
    }

    @Test
    fun attested_gate_follows_the_tag_scheme() {
        assertEquals(
            VersionMath.Scheme.Unknown,
            VersionMath.detectScheme("testbuild-all-prs-20261007"),
        )
        assertEquals(VersionMath.Scheme.SemVer, VersionMath.detectScheme("1.0.0"))
    }

    @Test
    fun attested_bytes_report_a_rebuilt_rolling_tag() {
        val result =
            decide(
                installedTag = "nightly",
                matchedTag = "nightly",
                matchedIsPrerelease = true,
                matchedAssetDigest = DIGEST_B,
                selfAttestedDigest = DIGEST_A,
            )
        assertTrue(result.isUpdateAvailable)
    }

    @Test
    fun attested_same_bytes_keep_the_rebuild_quiet_even_when_the_window_moved() {
        val result =
            decide(
                installedTag = "nightly",
                matchedTag = "nightly",
                matchedIsPrerelease = true,
                matchedPublishedAt = "2026-10-08T00:00:00Z",
                storedPublishedAt = "2026-10-07T00:00:00Z",
                wasUpdateAvailable = true,
                storedLatestTag = "nightly",
                storedAssetDigest = DIGEST_A,
                matchedAssetDigest = DIGEST_A,
                selfAttestedDigest = DIGEST_A,
            )
        assertFalse(result.isUpdateAvailable)
    }

    // #1347: installed outside the store and linked by hand, so the stored installed tag never
    // named the release and there is no install binding.
    @Test
    fun a_hash_tag_the_device_reports_by_name_is_not_an_update() {
        val result =
            decide(
                installedTag = "26.09",
                installedVersionName = "26.12.4c51e23",
                storedLatestTag = "26.12.4c51e23",
                storedPublishedAt = "2026-12-14T00:00:00Z",
                wasUpdateAvailable = true,
                matchedTag = "26.12.4c51e23",
                matchedPublishedAt = "2026-12-15T16:16:35Z",
                matchedIsPrerelease = true,
            )
        assertFalse(result.isUpdateAvailable)
        assertEquals("26.12.4c51e23", result.adoptedInstalledTag)
    }

    // One release can carry several APKs, so the installed file may differ from the picked one.
    @Test
    fun another_apk_of_the_same_hash_tag_is_not_an_update() {
        val result =
            decide(
                installedTag = "26.12.4c51e23",
                installedVersionName = "26.12.4c51e23",
                matchedTag = "26.12.4c51e23",
                matchedAssetDigest = DIGEST_B,
                selfAttestedDigest = DIGEST_A,
            )
        assertFalse(result.isUpdateAvailable)
    }

    @Test
    fun a_newer_hash_tag_is_an_update_for_the_build_the_device_reports() {
        val result =
            decide(
                installedTag = "26.12.4c51e23",
                installedVersionName = "26.12.4c51e23",
                storedLatestTag = "26.12.4c51e23",
                storedPublishedAt = "2026-12-15T16:16:35Z",
                matchedTag = "26.12.9ab03de",
                matchedPublishedAt = "2026-12-20T00:00:00Z",
                matchedIsPrerelease = true,
            )
        assertTrue(result.isUpdateAvailable)
    }

    @Test
    fun a_later_stable_release_is_an_update_for_an_installed_hash_build() {
        val firstCheck =
            decide(
                installedTag = "26.12.4c51e23",
                installedVersionName = "26.12.4c51e23",
                storedLatestTag = "26.12.4c51e23",
                storedPublishedAt = "2026-12-15T16:16:35Z",
                matchedTag = "27.01",
                matchedPublishedAt = "2027-01-20T00:00:00Z",
            )
        val laterCheck =
            decide(
                installedTag = "26.12.4c51e23",
                installedVersionName = "26.12.4c51e23",
                storedLatestTag = "27.01",
                storedPublishedAt = "2027-01-20T00:00:00Z",
                wasUpdateAvailable = true,
                matchedTag = "27.01",
                matchedPublishedAt = "2027-01-20T00:00:00Z",
            )
        assertTrue(firstCheck.isUpdateAvailable)
        assertTrue(laterCheck.isUpdateAvailable)
    }

    @Test
    fun an_earlier_stable_release_is_not_an_update_for_an_installed_hash_build() {
        val result =
            decide(
                installedTag = "26.12.4c51e23",
                installedVersionName = "26.12.4c51e23",
                storedLatestTag = "26.12.4c51e23",
                storedPublishedAt = "2026-12-15T16:16:35Z",
                matchedTag = "26.09",
                matchedPublishedAt = "2026-09-30T05:04:25Z",
            )
        assertFalse(result.isUpdateAvailable)
    }

    @Test
    fun a_hash_build_released_again_with_other_bytes_is_an_update_for_a_bound_install() {
        val result =
            decide(
                installedTag = "26.12.4c51e23",
                installedVersionName = "26.12.4c51e23",
                matchedTag = "26.12.4c51e23",
                matchedPublishedAt = "2026-12-20T00:00:00Z",
                matchedAssetId = 900L,
                detectAssetRebuildsInRelease = true,
                bound =
                    BoundInput(
                        assetId = 899L,
                        assetDigest = null,
                        releasePublishedAt = "2026-12-15T16:16:35Z",
                    ),
            )
        assertTrue(result.isUpdateAvailable)
    }

    @Test
    fun a_skip_survives_an_in_place_replacement_of_identical_bytes() {
        val result =
            decide(
                installedTag = "nightly",
                installedVersionCode = 500L,
                storedLatestTag = "nightly",
                storedLatestVersionCode = 500L,
                storedPublishedAt = "2026-09-24T11:46:11Z",
                wasUpdateAvailable = false,
                skippedTag = "nightly",
                matchedTag = "nightly",
                matchedPublishedAt = "2026-09-24T11:46:11Z",
                matchedIsPrerelease = true,
                storedAssetDigest = DIGEST_A,
                storedAssetSize = 70_543_755L,
                matchedAssetDigest = DIGEST_A,
                matchedAssetSize = 70_543_755L,
                storedReleaseId = 700L,
                matchedReleaseId = 700L,
                storedAssetId = 801L,
                matchedAssetId = 901L,
            )
        assertFalse(result.isUpdateAvailable)
        assertFalse(result.skipBecameStale)
    }

    @Test
    fun a_skip_is_still_released_when_the_bytes_actually_change_with_newer_time() {
        val result =
            decide(
                installedTag = "nightly",
                installedVersionCode = 500L,
                storedLatestTag = "nightly",
                storedLatestVersionCode = 500L,
                storedPublishedAt = "2026-09-24T11:46:11Z",
                wasUpdateAvailable = false,
                skippedTag = "nightly",
                matchedTag = "nightly",
                matchedPublishedAt = "2026-09-25T11:46:11Z",
                matchedIsPrerelease = true,
                storedAssetDigest = DIGEST_A,
                storedAssetSize = 70_543_755L,
                matchedAssetDigest = DIGEST_B,
                matchedAssetSize = 70_543_755L,
                storedReleaseId = 700L,
                matchedReleaseId = 700L,
                storedAssetId = 801L,
                matchedAssetId = 801L,
            )
        assertTrue(result.isUpdateAvailable)
        assertTrue(result.skipBecameStale)
    }

    @Test
    fun a_one_sided_digest_falls_back_to_object_ids_on_bound_rolling_release() {
        val result =
            decide(
                installedTag = "nightly",
                installedVersionCode = 500L,
                matchedTag = "nightly",
                matchedPublishedAt = "2026-09-24T11:46:11Z",
                matchedIsPrerelease = true,
                matchedAssetDigest = DIGEST_A,
                matchedAssetSize = 70_543_755L,
                matchedReleaseId = 700L,
                matchedAssetId = 901L,
                bound =
                    BoundInput(
                        releaseId = 700L,
                        assetId = 801L,
                        assetDigest = null,
                        releasePublishedAt = "2026-09-24T11:46:11Z",
                    ),
            )
        assertTrue(result.isUpdateAvailable)
    }

    @Test
    fun attested_evidence_stays_out_of_reconcilable_tags_when_rebuild_opt_in_is_off() {
        val result =
            decide(
                installedTag = "1.0.0",
                matchedTag = "1.0.0",
                matchedAssetDigest = DIGEST_B,
                selfAttestedDigest = DIGEST_A,
                detectAssetRebuildsInRelease = false,
            )
        assertFalse(result.isUpdateAvailable)
    }

    @Test
    fun a_skipped_tag_outranks_attested_difference() {
        val result =
            decide(
                installedTag = "nightly",
                matchedTag = "nightly",
                matchedIsPrerelease = true,
                matchedAssetDigest = DIGEST_B,
                selfAttestedDigest = DIGEST_A,
                skippedTag = "nightly",
            )
        assertFalse(result.isUpdateAvailable)
    }

    @Suppress("LongParameterList", "LongMethod")
    private fun decide(
        installedTag: String = "1.0.0",
        installedVersionCode: Long = 100L,
        installedVersionName: String? = null,
        storedLatestTag: String? = null,
        storedLatestVersionCode: Long? = null,
        storedPublishedAt: String? = null,
        wasUpdateAvailable: Boolean = false,
        skippedTag: String? = null,
        matchedTag: String = "1.1.0",
        matchedPublishedAt: String? = "2026-08-01T00:00:00Z",
        matchedIsPrerelease: Boolean = false,
        matchedVersionCode: Long? = null,
        storedAssetDigest: String? = null,
        storedAssetSize: Long? = null,
        matchedAssetDigest: String? = null,
        matchedAssetSize: Long? = null,
        storedReleaseId: Long? = null,
        storedAssetId: Long? = null,
        matchedReleaseId: Long? = null,
        matchedAssetId: Long? = null,
        bound: BoundInput? = null,
        selfAttestedDigest: String? = null,
        detectAssetRebuildsInRelease: Boolean = false,
    ): VerdictOutcome {
        val app =
            InstalledApp(
                packageName = "com.example.app",
                repoId = 1L,
                repoName = "app",
                repoOwner = "owner",
                repoOwnerAvatarUrl = "",
                repoDescription = null,
                primaryLanguage = null,
                repoUrl = "https://github.com/owner/app",
                installedVersion = installedTag,
                installedVersionName = installedVersionName,
                installedVersionCode = installedVersionCode,
                installedAssetName = "app.apk",
                installedAssetUrl = null,
                installedReleaseId = bound?.releaseId,
                installedAssetId = bound?.assetId,
                installedAssetDigest = bound?.assetDigest,
                installedReleasePublishedAt =
                    bound?.releasePublishedAt
                        ?: storedPublishedAt.takeUnless { wasUpdateAvailable },
                boundAt = if (bound != null) 1_000L else null,
                latestVersion = storedLatestTag,
                latestVersionName = storedLatestTag,
                latestVersionCode = storedLatestVersionCode,
                latestAssetName = "app.apk",
                latestAssetUrl = null,
                latestAssetSize = storedAssetSize,
                latestReleaseId = storedReleaseId,
                latestAssetId = storedAssetId,
                latestAssetDigest = storedAssetDigest,
                latestReleasePublishedAt = storedPublishedAt,
                appName = "App",
                installSource = InstallSource.THIS_APP,
                installedAt = 1_000L,
                lastCheckedAt = 1_000L,
                lastUpdatedAt = 1_000L,
                isUpdateAvailable = wasUpdateAvailable,
                updateCheckEnabled = true,
                releaseNotes = "",
                systemArchitecture = "arm64-v8a",
                fileExtension = ".apk",
                signingFingerprint = null,
                includePreReleases = matchedIsPrerelease || VersionMath.isPreReleaseTag(matchedTag),
                skippedReleaseTag = skippedTag,
                detectAssetRebuildsInRelease = detectAssetRebuildsInRelease,
            )
        val binding =
            when {
                bound != null -> {
                    InstallBindingState.VerifiedBound(
                        releaseId = bound.releaseId,
                        assetId = bound.assetId,
                        assetDigest = bound.assetDigest,
                        releasePublishedAt = bound.releasePublishedAt,
                        boundAt = 1_000L,
                    )
                }

                selfAttestedDigest != null -> {
                    InstallBindingState.LocalDigestOnly(localDigest = selfAttestedDigest)
                }

                else -> {
                    InstallBindingState.Unbound
                }
            }
        val batch =
            IngressGate.admit(
                RawWindowInput(
                    batchId = "test-batch",
                    observedAtMonotonicMs = 1L,
                    sourceProfile = SourceContractProfile.githubDirect(),
                    rawReleases =
                        listOf(
                            RawReleaseEntry(
                                id = matchedReleaseId ?: 500L,
                                tagName = matchedTag,
                                publishedAt = matchedPublishedAt,
                                isPrerelease = matchedIsPrerelease,
                                assets =
                                    listOf(
                                        RawAssetEntry(
                                            id = matchedAssetId ?: 501L,
                                            name = "app.apk",
                                            downloadUrl = "https://example.test/$matchedTag/app.apk",
                                            downloadSize = matchedAssetSize ?: 1024L,
                                            downloadDigest = matchedAssetDigest,
                                            versionCode = matchedVersionCode,
                                        ),
                                    ),
                            ),
                        ),
                ),
            )!!
        val evalInput =
            UpdateEvaluationInput(
                app = app,
                binding = binding,
                systemVersionCode = installedVersionCode,
                canReadInstalledFile = false,
                systemVersionName = installedVersionName,
            )
        val narrowed = ScopeNarrower.narrow(batch, evalInput, ApkMatcher)
        val localProbe = selfAttestedDigest?.let { LocalProbeResult(localDigest = it) }
        val decision = assertIs<ArbiterDecision.Final>(UpdateArbiter.decide(narrowed, evalInput, localProbe))
        return VerdictOutcome(
            isUpdateAvailable = decision.result.availability == UpdateAvailability.UpdateAvailable,
            skipBecameStale = decision.skipBecameStale,
            adoptedInstalledTag = decision.adoptedInstalledTag,
            adoptMatchedTag = decision.adoptMatchedTag,
        )
    }

    private object ApkMatcher : AssetPlatformMatcher {
        override fun isInstallable(assetName: String): Boolean = assetName.endsWith(".apk", ignoreCase = true)

        override fun choosePrimary(candidates: List<AssetCandidate>): AssetCandidate? = candidates.firstOrNull()
    }

    private companion object {
        const val DIGEST_A = "sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        const val DIGEST_B = "sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        const val DIGEST_C = "sha256:cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc"
    }
}

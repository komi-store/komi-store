package zed.rainxch.core.domain.update

import zed.rainxch.core.domain.utils.VersionMath
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UpdateVerdictTest {
    // The id changed because the asset was re-uploaded, but the bytes did not: a locally
    // confirmed digest that equals the release's digest must keep the verdict at "no update".
    @Test
    fun a_confirmed_matching_digest_makes_a_republished_tag_a_non_update() {
        val digest = "sha256:61be55a8e2f6b4e172338bddf184d6dbee29c98853e0a0485ecee7f27b9af0b4"
        val result =
            decide(
                installedTag = "2.0.5",
                installedVersionName = "2.0.5",
                matchedTag = "v2.0.5",
                matchedPublishedAt = "2026-10-20T00:00:00Z",
                matchedAssetId = 900L,
                matchedAssetDigest = digest,
                bound =
                    UpdateVerdict.BoundRelease(
                        assetId = 899L,
                        assetDigest = digest,
                        releasePublishedAt = "2026-10-01T00:00:00Z",
                    ),
            )

        assertFalse(result.isUpdateAvailable)
    }

    // A real device reports versionName "2.0.5" while the tag is "v2.0.5". That name match
    // used to short-circuit the verdict before the re-release check could run.
    @Test
    fun a_republished_stable_tag_the_device_reports_by_name_is_still_an_update() {
        val result =
            decide(
                installedTag = "2.0.5",
                installedVersionName = "2.0.5",
                matchedTag = "v2.0.5",
                matchedPublishedAt = "2026-10-20T00:00:00Z",
                matchedAssetId = 900L,
                bound =
                    UpdateVerdict.BoundRelease(
                        assetId = 899L,
                        assetDigest = null,
                        releasePublishedAt = "2026-10-01T00:00:00Z",
                    ),
            )

        assertTrue(result.isUpdateAvailable)
    }

    // A re-released stable tag cannot be seen by the version comparison; different bytes plus a
    // later publish time is the one signal that a rebuild happened.
    @Test
    fun a_republished_stable_tag_with_new_bytes_and_a_later_time_is_an_update() {
        val result =
            decide(
                installedTag = "2.0.5",
                installedVersionCode = 205L,
                matchedTag = "2.0.5",
                matchedPublishedAt = "2026-10-20T00:00:00Z",
                matchedAssetId = 900L,
                bound =
                    UpdateVerdict.BoundRelease(
                        assetId = 899L,
                        assetDigest = null,
                        releasePublishedAt = "2026-10-01T00:00:00Z",
                    ),
            )

        assertTrue(result.isUpdateAvailable)
    }

    @Test
    fun a_republished_stable_tag_with_the_same_bytes_is_not_an_update() {
        val result =
            decide(
                installedTag = "2.0.5",
                matchedTag = "2.0.5",
                matchedPublishedAt = "2026-10-20T00:00:00Z",
                matchedAssetId = 899L,
                bound =
                    UpdateVerdict.BoundRelease(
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
                bound =
                    UpdateVerdict.BoundRelease(
                        assetId = 899L,
                        assetDigest = null,
                        releasePublishedAt = "2026-10-01T00:00:00Z",
                    ),
            )

        assertFalse(result.isUpdateAvailable)
    }

    // The device runs a pre-release built after the stable it is being compared with. While the
    // app was tracked as a rolling build that timestamp won; once the channel is stable the tag
    // comparison decides, otherwise a newer stable release stays hidden forever.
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
                    UpdateVerdict.BoundRelease(
                        assetId = 11L,
                        assetDigest = "sha256:45377eddb6a296c3d2fef847d8a94bdfd7c8837a3b15c15a95df28f8f06a34c1",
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
                    UpdateVerdict.BoundRelease(
                        assetId = 11L,
                        assetDigest = null,
                        releasePublishedAt = "2026-09-08T00:00:00Z",
                    ),
            )

        assertTrue(result.isUpdateAvailable)
    }

    @Test
    fun disabling_asset_rebuild_detection_ignores_same_version_digest_changes() {
        val enabled =
            decide(
                installedTag = "nightly",
                matchedTag = "nightly",
                matchedPublishedAt = "2026-08-01T00:00:00Z",
                storedPublishedAt = "2026-08-01T00:00:00Z",
                matchedAssetDigest = "sha256:11507a0e2f5e69d5dfa40a62a1bd7b6ee57e6bcd85c67c9b8431b36fff21c437",
                storedAssetDigest = "sha256:cba06b5736faf67e54b07b561eae94395e774c517a7d910a54369e1263ccfbd4",
            )
        val disabled =
            decide(
                installedTag = "nightly",
                matchedTag = "nightly",
                matchedPublishedAt = "2026-08-01T00:00:00Z",
                storedPublishedAt = "2026-08-01T00:00:00Z",
                matchedAssetDigest = "sha256:11507a0e2f5e69d5dfa40a62a1bd7b6ee57e6bcd85c67c9b8431b36fff21c437",
                storedAssetDigest = "sha256:cba06b5736faf67e54b07b561eae94395e774c517a7d910a54369e1263ccfbd4",
                detectAssetRebuildsInRelease = false,
            )

        assertTrue(enabled.isUpdateAvailable)
        assertFalse(disabled.isUpdateAvailable)
    }

    @Test
    fun a_distinct_unknown_tag_published_later_is_an_update() {
        val result =
            decide(
                installedTag = "testbuild-o",
                installedPublishedAt = "2026-10-24T00:00:00Z",
                matchedTag = "testbuild-r",
                matchedPublishedAt = "2026-10-25T00:00:00Z",
            )

        assertTrue(result.isUpdateAvailable)
    }

    // The Details refresh names a release but cannot read the installed file, so a same-tag
    // release without an installed identity has no proof the device runs different bytes.
    @Test
    fun an_unverifiable_same_tag_release_is_not_an_update() {
        val result =
            decide(
                installedTag = "nightly",
                installedVersionCode = 500L,
                storedLatestTag = "nightly",
                storedLatestVersionCode = 500L,
                storedPublishedAt = "2026-09-24T11:46:11Z",
                matchedTag = "nightly",
                matchedPublishedAt = "2026-09-25T11:46:11Z",
                matchedIsPrerelease = true,
                storedReleaseId = 800L,
                storedAssetId = 801L,
                matchedReleaseId = 900L,
                matchedAssetId = 901L,
                canReadInstalledFile = false,
            )
        assertFalse(result.isUpdateAvailable)
    }

    @Test
    fun an_installed_identity_keeps_an_unreadable_files_same_tag_update() {
        val result =
            decide(
                installedTag = "nightly",
                installedVersionCode = 500L,
                storedLatestTag = "nightly",
                storedLatestVersionCode = 500L,
                storedPublishedAt = "2026-09-24T11:46:11Z",
                matchedTag = "nightly",
                matchedPublishedAt = "2026-09-25T11:46:11Z",
                matchedIsPrerelease = true,
                storedReleaseId = 800L,
                storedAssetId = 801L,
                matchedReleaseId = 900L,
                matchedAssetId = 901L,
                bound =
                    UpdateVerdict.BoundRelease(
                        assetId = 801L,
                        assetDigest = null,
                        releasePublishedAt = "2026-09-24T11:46:11Z",
                    ),
                canReadInstalledFile = false,
            )
        assertTrue(result.isUpdateAvailable)
    }

    @Test
    fun a_contradicting_identity_blocks_the_tag_adoption() {
        assertTrue(
            UpdateVerdict.shouldAdoptMatchedTag(
                codesAlreadyMatch = true,
                installedTag = "1.0.0",
                matchedTag = "2.0.0",
            ),
        )
        assertFalse(
            UpdateVerdict.shouldAdoptMatchedTag(
                codesAlreadyMatch = true,
                installedTag = "1.0.0",
                matchedTag = "2.0.0",
                identityContradicts = true,
            ),
        )
    }

    // An asset rebuilt inside its own release keeps the tag, the release id and the publish time;
    // only the bytes and the asset id move. The switch decides whether that counts.
    private fun sameReleaseRebuild(detectAssetRebuildsInRelease: Boolean) =
        decide(
            installedTag = "2.0.5",
            installedReleaseId = 100L,
            installedAssetId = 899L,
            installedAssetName = "app-2.0.5.apk",
            matchedTag = "2.0.5",
            matchedPublishedAt = "2026-10-01T00:00:00Z",
            matchedReleaseId = 100L,
            matchedAssetId = 900L,
            matchedAssetDigest = "sha256:11507a0e2f5e69d5dfa40a62a1bd7b6ee57e6bcd85c67c9b8431b36fff21c437",
            matchedAssetName = "app-2.0.5.apk",
            bound =
                UpdateVerdict.BoundRelease(
                    assetId = 899L,
                    assetDigest = "sha256:cba06b5736faf67e54b07b561eae94395e774c517a7d910a54369e1263ccfbd4",
                    releasePublishedAt = "2026-10-01T00:00:00Z",
                ),
            detectAssetRebuildsInRelease = detectAssetRebuildsInRelease,
        )

    @Test
    fun detection_off_keeps_an_asset_rebuilt_at_the_same_time_quiet() {
        assertFalse(sameReleaseRebuild(detectAssetRebuildsInRelease = false).isUpdateAvailable)
    }

    @Test
    fun detection_on_reports_an_asset_rebuilt_at_the_same_time() {
        assertTrue(sameReleaseRebuild(detectAssetRebuildsInRelease = true).isUpdateAvailable)
    }

    @Test
    fun detection_off_keeps_the_publish_time_rule() {
        val result =
            decide(
                installedTag = "2.0.5",
                matchedTag = "2.0.5",
                matchedPublishedAt = "2026-10-20T00:00:00Z",
                matchedAssetId = 900L,
                bound =
                    UpdateVerdict.BoundRelease(
                        assetId = 899L,
                        assetDigest = null,
                        releasePublishedAt = "2026-10-01T00:00:00Z",
                    ),
                detectAssetRebuildsInRelease = false,
            )
        assertTrue(result.isUpdateAvailable)
    }

    @Test
    fun fongmi_changed_bytes_report_but_filename_only_renames_do_not() {
        val rebuilt =
            decide(
                installedTag = "module",
                installedReleaseId = 406516802L,
                installedAssetId = 762263546L,
                installedAssetName = "runtime-quickjs-1.0.7-arm64-v8a.apk",
                matchedTag = "module",
                matchedPublishedAt = "2026-10-08T07:07:40Z",
                matchedReleaseId = 406516802L,
                matchedAssetId = 826564966L,
                matchedAssetDigest = "sha256:11507a0e2f5e69d5dfa40a62a1bd7b6ee57e6bcd85c67c9b8431b36fff21c437",
                matchedAssetName = "runtime-quickjs-1.1.3-arm64-v8a.apk",
                bound =
                    UpdateVerdict.BoundRelease(
                        assetId = 762263546L,
                        assetDigest = "sha256:cba06b5736faf67e54b07b561eae94395e774c517a7d910a54369e1263ccfbd4",
                        releasePublishedAt = "2026-10-08T07:07:40Z",
                    ),
                detectAssetRebuildsInRelease = true,
            )
        val renamedOnly =
            decide(
                installedTag = "module",
                installedReleaseId = 406516802L,
                installedAssetId = 699101042L,
                installedAssetName = "runtime-nodejs-1.0.5-arm64-v8a.apk",
                matchedTag = "module",
                matchedPublishedAt = "2026-10-08T07:07:40Z",
                matchedReleaseId = 406516802L,
                matchedAssetId = 699101042L,
                matchedAssetDigest = "sha256:0967115f2813a3541eaef77de9d9d5773f1c0c04314b0bbfe4ff3b3b1c55b5d5",
                matchedAssetName = "runtime-nodejs-1.0.7-arm64-v8a.apk",
                bound =
                    UpdateVerdict.BoundRelease(
                        assetId = 699101042L,
                        assetDigest = "sha256:0967115f2813a3541eaef77de9d9d5773f1c0c04314b0bbfe4ff3b3b1c55b5d5",
                        releasePublishedAt = "2026-10-08T07:07:40Z",
                    ),
                detectAssetRebuildsInRelease = true,
            )

        assertTrue(rebuilt.isUpdateAvailable)
        assertFalse(renamedOnly.isUpdateAvailable)
    }

    @Test
    fun digest_change_outranks_a_regressed_filename() {
        val result =
            decide(
                installedTag = "2.0.5",
                installedReleaseId = 100L,
                installedAssetName = "app-2.0.6.apk",
                matchedTag = "2.0.5",
                matchedPublishedAt = "2026-10-01T00:00:00Z",
                matchedReleaseId = 100L,
                matchedAssetId = 900L,
                matchedAssetDigest = "sha256:11507a0e2f5e69d5dfa40a62a1bd7b6ee57e6bcd85c67c9b8431b36fff21c437",
                matchedAssetName = "app-2.0.5.apk",
                bound =
                    UpdateVerdict.BoundRelease(
                        assetId = 899L,
                        assetDigest = "sha256:cba06b5736faf67e54b07b561eae94395e774c517a7d910a54369e1263ccfbd4",
                        releasePublishedAt = "2026-10-01T00:00:00Z",
                    ),
                detectAssetRebuildsInRelease = true,
            )
        assertTrue(result.isUpdateAvailable)
    }

    @Test
    fun a_stored_latest_release_is_not_proof_of_the_installed_release() {
        val result =
            decide(
                installedTag = "2.0.5",
                installedReleaseId = 99L,
                matchedTag = "2.0.5",
                matchedPublishedAt = "2026-10-01T00:00:00Z",
                storedReleaseId = 100L,
                matchedReleaseId = 100L,
                matchedAssetId = 900L,
                matchedAssetDigest = "sha256:11507a0e2f5e69d5dfa40a62a1bd7b6ee57e6bcd85c67c9b8431b36fff21c437",
                bound =
                    UpdateVerdict.BoundRelease(
                        assetId = 899L,
                        assetDigest = "sha256:cba06b5736faf67e54b07b561eae94395e774c517a7d910a54369e1263ccfbd4",
                        releasePublishedAt = "2026-10-01T00:00:00Z",
                    ),
                detectAssetRebuildsInRelease = true,
            )
        assertFalse(result.isUpdateAvailable)
    }

    @Test
    fun detection_on_reports_a_newer_asset_id_in_the_same_release() {
        val result =
            decide(
                installedTag = "testbuild-b",
                installedReleaseId = 100L,
                installedAssetId = 899L,
                matchedTag = "testbuild-b",
                matchedPublishedAt = "2026-10-01T00:00:00Z",
                matchedReleaseId = 100L,
                matchedAssetId = 900L,
                bound =
                    UpdateVerdict.BoundRelease(
                        assetId = 899L,
                        assetDigest = null,
                        releasePublishedAt = "2026-10-01T00:00:00Z",
                    ),
            )
        assertTrue(result.isUpdateAvailable)
    }

    @Test
    fun detection_off_ignores_a_newer_asset_id_in_the_same_release() {
        val result =
            decide(
                installedTag = "testbuild-b",
                installedReleaseId = 100L,
                installedAssetId = 899L,
                matchedTag = "testbuild-b",
                matchedPublishedAt = "2026-10-01T00:00:00Z",
                matchedReleaseId = 100L,
                matchedAssetId = 900L,
                bound =
                    UpdateVerdict.BoundRelease(
                        assetId = 899L,
                        assetDigest = null,
                        releasePublishedAt = "2026-10-01T00:00:00Z",
                    ),
                detectAssetRebuildsInRelease = false,
            )
        assertFalse(result.isUpdateAvailable)
    }

    @Test
    fun a_filename_version_bump_on_the_same_tag_is_an_update() {
        val result =
            decide(
                installedTag = "1.0.6",
                installedAssetName = "runtime-nodejs-1.0.5-arm64-v8a.apk",
                matchedTag = "1.0.6",
                matchedPublishedAt = "2026-10-01T00:00:00Z",
                matchedAssetName = "runtime-nodejs-1.0.6-arm64-v8a.apk",
            )
        assertTrue(result.isUpdateAvailable)
    }

    @Test
    fun a_filename_version_downgrade_on_the_same_tag_is_not_an_update() {
        val result =
            decide(
                installedTag = "1.0.6",
                installedAssetName = "runtime-nodejs-1.0.6-arm64-v8a.apk",
                matchedTag = "1.0.6",
                matchedPublishedAt = "2026-10-01T00:00:00Z",
                matchedAssetName = "runtime-nodejs-1.0.5-arm64-v8a.apk",
            )
        assertFalse(result.isUpdateAvailable)
    }

    @Test
    fun detection_off_ignores_a_filename_version() {
        val result =
            decide(
                installedTag = "1.0.6",
                installedAssetName = "runtime-nodejs-1.0.5-arm64-v8a.apk",
                matchedTag = "1.0.6",
                matchedPublishedAt = "2026-10-01T00:00:00Z",
                matchedAssetName = "runtime-nodejs-1.0.6-arm64-v8a.apk",
                detectAssetRebuildsInRelease = false,
            )
        assertFalse(result.isUpdateAvailable)
    }

    // An unparseable name leaves the digest in charge: a different file still reports.
    @Test
    fun an_unparseable_filename_leaves_the_digest_in_charge() {
        val result =
            decide(
                installedTag = "1.0.6",
                installedReleaseId = 100L,
                installedAssetName = "app-arm64-v8a.apk",
                matchedTag = "1.0.6",
                matchedPublishedAt = "2026-10-01T00:00:00Z",
                matchedReleaseId = 100L,
                matchedAssetName = "runtime-1.0.6-arm64-v8a.apk",
                matchedAssetDigest = "sha256:11507a0e2f5e69d5dfa40a62a1bd7b6ee57e6bcd85c67c9b8431b36fff21c437",
                bound =
                    UpdateVerdict.BoundRelease(
                        assetId = 11L,
                        assetDigest = "sha256:cba06b5736faf67e54b07b561eae94395e774c517a7d910a54369e1263ccfbd4",
                        releasePublishedAt = "2026-10-01T00:00:00Z",
                    ),
            )
        assertTrue(result.isUpdateAvailable)
    }

    @Test
    fun equal_digests_outrank_an_advanced_filename_version() {
        val result =
            decide(
                installedTag = "1.0.6",
                installedAssetName = "runtime-nodejs-1.0.5-arm64-v8a.apk",
                matchedTag = "1.0.6",
                matchedPublishedAt = "2026-10-01T00:00:00Z",
                matchedAssetName = "runtime-nodejs-1.0.6-arm64-v8a.apk",
                matchedAssetDigest = "sha256:0967115f2813a3541eaef77de9d9d5773f1c0c04314b0bbfe4ff3b3b1c55b5d5",
                bound =
                    UpdateVerdict.BoundRelease(
                        assetId = 11L,
                        assetDigest = "sha256:0967115f2813a3541eaef77de9d9d5773f1c0c04314b0bbfe4ff3b3b1c55b5d5",
                        releasePublishedAt = "2026-10-01T00:00:00Z",
                    ),
            )
        assertFalse(result.isUpdateAvailable)
    }

    @Test
    fun a_filename_version_does_not_reorder_two_different_tags() {
        val result =
            decide(
                installedTag = "2.0.0",
                installedAssetName = "app-2.0.0.apk",
                matchedTag = "1.0.0",
                matchedPublishedAt = "2026-10-01T00:00:00Z",
                matchedAssetName = "app-3.0.0.apk",
            )
        assertFalse(result.isUpdateAvailable)
    }

    private fun decide(
        installedTag: String = "1.0.0",
        installedVersionCode: Long = 100L,
        installedVersionName: String? = null,
        installedPublishedAt: String? = null,
        installedReleaseId: Long? = null,
        installedAssetId: Long? = null,
        installedAssetName: String? = null,
        storedLatestTag: String? = null,
        storedLatestVersionCode: Long? = null,
        storedPublishedAt: String? = null,
        wasUpdateAvailable: Boolean = false,
        skippedTag: String? = null,
        matchedTag: String = "1.1.0",
        matchedPublishedAt: String? = "2026-08-01T00:00:00Z",
        matchedIsPrerelease: Boolean = false,
        storedAssetDigest: String? = null,
        storedAssetSize: Long? = null,
        matchedAssetDigest: String? = null,
        matchedAssetSize: Long? = null,
        matchedAssetName: String? = null,
        storedReleaseId: Long? = null,
        storedAssetId: Long? = null,
        matchedReleaseId: Long? = null,
        matchedAssetId: Long? = null,
        bound: UpdateVerdict.BoundRelease? = null,
        selfAttestedDigest: String? = null,
        unboundBytesDiffer: Boolean = false,
        canReadInstalledFile: Boolean = true,
        detectAssetRebuildsInRelease: Boolean = true,
    ): UpdateVerdict.Decision =
        UpdateVerdict.decide(
            UpdateVerdict.Evidence(
                installed =
                    UpdateVerdict.InstalledRelease(
                        tag = installedTag,
                        versionCode = installedVersionCode,
                        versionName = installedVersionName,
                        publishedAt = installedPublishedAt,
                        releaseId = installedReleaseId,
                        assetId = installedAssetId,
                        assetName = installedAssetName,
                    ),
                stored =
                    UpdateVerdict.StoredRelease(
                        latestTag = storedLatestTag,
                        latestVersionCode = storedLatestVersionCode,
                        publishedAt = storedPublishedAt,
                        wasUpdateAvailable = wasUpdateAvailable,
                        latestReleaseId = storedReleaseId,
                        latestAssetId = storedAssetId,
                        latestAssetDigest = storedAssetDigest,
                        latestAssetSize = storedAssetSize,
                    ),
                matched =
                    UpdateVerdict.MatchedRelease(
                        tag = matchedTag,
                        publishedAt = matchedPublishedAt,
                        isPrerelease = matchedIsPrerelease,
                        releaseId = matchedReleaseId,
                        assetId = matchedAssetId,
                        assetDigest = matchedAssetDigest,
                        assetSize = matchedAssetSize,
                        assetName = matchedAssetName,
                    ),
                skippedTag = skippedTag,
                bound = bound,
                selfAttestedDigest = selfAttestedDigest,
                unboundBytesDiffer = unboundBytesDiffer,
                canReadInstalledFile = canReadInstalledFile,
                detectAssetRebuildsInRelease = detectAssetRebuildsInRelease,
            ),
        )

    // com.yunx.app: v1.2.8 was offered, the install was blocked for want of installer
    // authorisation, and it was installed another way. The device then reported 1.2.8 while the
    // stored tag stayed at 1.2.6, so the verdict kept comparing that stale tag and reported an
    // update the device had already taken — until the app was downloaded again through the store.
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
        assertTrue(result.deviceRunsMatchedRelease)
        assertTrue(
            UpdateVerdict.shouldAdoptMatchedTag(
                codesAlreadyMatch = result.codesAlreadyMatch,
                installedTag = "1.2.6",
                matchedTag = "v1.2.8",
                deviceRunsMatchedRelease = result.deviceRunsMatchedRelease,
            ),
        )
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
        assertFalse(result.deviceRunsMatchedRelease)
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
                storedAssetDigest = "sha256:9834876dcfb05cb167a5c24953eba58c4ac89b1adf57f28f2f9d09af107ee8f0",
                matchedAssetDigest = "sha256:3e744b9dc39389baf0c5a0660589b8402f3dbb49b89b3e75f2c9355852a3c677",
                matchedIsPrerelease = true,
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
    fun first_scan_still_reports_a_different_build() {
        val result =
            decide(
                installedTag = "26.09.01",
                matchedTag = "nightly",
                matchedPublishedAt = "2026-08-01T00:00:00Z",
                storedPublishedAt = null,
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
    fun nightly_empty_matched_timestamp_counts_as_present() {
        val result =
            decide(
                installedTag = "26.09.01",
                matchedTag = "nightly",
                matchedPublishedAt = "",
                storedPublishedAt = null,
                matchedIsPrerelease = true,
            )
        assertTrue(result.isUpdateAvailable)
    }

    @Test
    fun installerx_unparseable_hash_prerelease_routes_to_timestamp() {
        val result =
            decide(
                installedTag = "26.08.21fae85",
                matchedTag = "26.08.11f15e4",
                matchedPublishedAt = "2026-08-26T07:15:10Z",
                storedPublishedAt = null,
                matchedIsPrerelease = true,
            )
        assertTrue(result.isUpdateAvailable)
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
                storedPublishedAt = null,
                matchedIsPrerelease = false,
            )
        assertTrue(result.isUpdateAvailable)
    }

    @Test
    fun installerx_reused_hash_tail_without_prerelease_flag_uses_timestamp() {
        val result =
            decide(
                installedTag = "26.08.11f15e4",
                matchedTag = "26.08.11f15e4",
                matchedPublishedAt = "2026-08-26T07:15:10Z",
                storedPublishedAt = "2026-08-20T00:00:00Z",
                matchedIsPrerelease = false,
            )
        assertTrue(result.isUpdateAvailable)
    }

    @Test
    fun installerx_matching_codes_and_tag_make_the_rewrite_gate_open() {
        val result =
            decide(
                installedTag = "26.08.21fae85",
                installedVersionCode = 100L,
                storedLatestTag = "26.08.11f15e4",
                storedLatestVersionCode = 100L,
                matchedTag = "26.08.11f15e4",
                matchedPublishedAt = "2026-08-26T07:15:10Z",
                storedPublishedAt = "2026-08-01T00:00:00Z",
                matchedIsPrerelease = false,
            )
        assertTrue(result.codesAlreadyMatch)
        assertTrue(result.isUpdateAvailable)
    }

    @Test
    fun codes_match_short_circuits_to_silent() {
        val result =
            decide(
                installedTag = "1.0.0",
                installedVersionCode = 100L,
                storedLatestTag = "1.0.0",
                storedLatestVersionCode = 100L,
                matchedTag = "1.0.0",
            )
        assertFalse(result.isUpdateAvailable)
        assertTrue(result.codesAlreadyMatch)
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
    fun skipped_nightly_is_released_when_the_asset_is_replaced_in_place() {
        val result =
            decide(
                installedTag = "nightly",
                matchedTag = "nightly",
                skippedTag = "nightly",
                matchedPublishedAt = "2026-09-24T11:46:11Z",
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
    fun codes_already_match_requires_positive_codes() {
        val zeroInstalled =
            decide(
                installedTag = "1.0.0",
                installedVersionCode = 0L,
                storedLatestTag = "1.0.0",
                storedLatestVersionCode = 0L,
                matchedTag = "1.0.0",
            )
        assertFalse(zeroInstalled.codesAlreadyMatch)

        val zeroStored =
            decide(
                installedTag = "1.0.0",
                installedVersionCode = 100L,
                storedLatestTag = "1.0.0",
                storedLatestVersionCode = 0L,
                matchedTag = "1.0.0",
            )
        assertFalse(zeroStored.codesAlreadyMatch)
    }

    @Test
    fun rewrite_gate_rejects_when_codes_or_stored_tag_differ() {
        val matched = decide(installedTag = "1.0.0", installedVersionCode = 100L)
        assertFalse(matched.codesAlreadyMatch)

        val tagMismatch =
            decide(
                installedTag = "1.0.0",
                installedVersionCode = 100L,
                storedLatestTag = "1.0.1",
                storedLatestVersionCode = 100L,
                matchedTag = "1.0.0",
            )
        assertFalse(tagMismatch.codesAlreadyMatch)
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
        assertTrue(result.codesAlreadyMatch)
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
        assertTrue(result.codesAlreadyMatch)
        assertFalse(result.skipBecameStale)
        assertFalse(result.isUpdateAvailable)
    }

    @Test
    fun adopt_gate_needs_code_proof() {
        assertFalse(UpdateVerdict.shouldAdoptMatchedTag(false, "26.09.01", "nightly"))
        assertFalse(UpdateVerdict.shouldAdoptMatchedTag(false, "2.0.2", "nightly"))
        assertTrue(UpdateVerdict.shouldAdoptMatchedTag(true, "26.09.01", "nightly"))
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
        assertFalse(UpdateVerdict.shouldAdoptMatchedTag(result.codesAlreadyMatch, "2.0.2", "nightly"))
    }

    @Test
    fun adopt_gate_keeps_its_other_bounds() {
        assertFalse(UpdateVerdict.shouldAdoptMatchedTag(true, "2.0.0", "2.0.0"))
        assertFalse(UpdateVerdict.shouldAdoptMatchedTag(false, "1.0.0", "2.0.0"))
        assertTrue(UpdateVerdict.shouldAdoptMatchedTag(true, "1.0.0", "2.0.0"))
    }

    @Test
    fun a_rebuilt_nightly_is_reported_from_its_release_identity_alone() {
        val result =
            decide(
                installedTag = "nightly",
                installedVersionCode = 500L,
                storedLatestTag = "nightly",
                storedLatestVersionCode = 500L,
                storedPublishedAt = "2026-09-24T11:46:11Z",
                wasUpdateAvailable = false,
                matchedTag = "nightly",
                matchedPublishedAt = "2026-09-24T11:46:11Z",
                matchedIsPrerelease = true,
                storedReleaseId = 800L,
                storedAssetId = 801L,
                matchedReleaseId = 900L,
                matchedAssetId = 901L,
            )
        assertTrue(result.isUpdateAvailable)
    }

    @Test
    fun an_untouched_nightly_is_quiet_even_with_identities_recorded() {
        val result =
            decide(
                installedTag = "nightly",
                installedVersionCode = 500L,
                storedLatestTag = "nightly",
                storedLatestVersionCode = 500L,
                storedPublishedAt = "2026-09-24T11:46:11Z",
                wasUpdateAvailable = false,
                matchedTag = "nightly",
                matchedPublishedAt = "2026-09-24T11:46:11Z",
                matchedIsPrerelease = true,
                storedReleaseId = 900L,
                storedAssetId = 901L,
                matchedReleaseId = 900L,
                matchedAssetId = 901L,
                storedAssetDigest = "sha256:61be55a8e2f6b4e172338bddf184d6dbee29c98853e0a0485ecee7f27b9af0b4",
                matchedAssetDigest = "sha256:61be55a8e2f6b4e172338bddf184d6dbee29c98853e0a0485ecee7f27b9af0b4",
                storedAssetSize = 1024L,
                matchedAssetSize = 1024L,
            )
        assertFalse(result.isUpdateAvailable)
    }

    @Test
    fun a_nightly_whose_asset_was_swapped_is_reported_again() {
        val result =
            decide(
                installedTag = "nightly",
                installedVersionCode = 500L,
                storedLatestTag = "nightly",
                storedLatestVersionCode = 500L,
                storedPublishedAt = "2026-09-24T11:46:11Z",
                wasUpdateAvailable = false,
                matchedTag = "nightly",
                matchedPublishedAt = "2026-09-24T11:46:11Z",
                matchedIsPrerelease = true,
                storedAssetDigest = "sha256:61be55a8e2f6b4e172338bddf184d6dbee29c98853e0a0485ecee7f27b9af0b4",
                storedAssetSize = 70_543_755L,
                matchedAssetDigest = "sha256:81cc5b17018674b401b42f35ba07bb79e211239c23bffe658da1577e3e646877",
                matchedAssetSize = 70_543_755L,
            )
        assertTrue(result.isUpdateAvailable)
    }

    @Test
    fun a_nightly_that_was_not_rebuilt_anywhere_stays_quiet() {
        val result =
            decide(
                installedTag = "nightly",
                installedVersionCode = 500L,
                storedLatestTag = "nightly",
                storedLatestVersionCode = 500L,
                storedPublishedAt = "2026-09-24T11:46:11Z",
                wasUpdateAvailable = false,
                matchedTag = "nightly",
                matchedPublishedAt = "2026-09-24T11:46:11Z",
                matchedIsPrerelease = true,
                storedAssetDigest = "sha256:61be55a8e2f6b4e172338bddf184d6dbee29c98853e0a0485ecee7f27b9af0b4",
                storedAssetSize = 70_543_755L,
                matchedAssetDigest = "sha256:61be55a8e2f6b4e172338bddf184d6dbee29c98853e0a0485ecee7f27b9af0b4",
                matchedAssetSize = 70_543_755L,
            )
        assertFalse(result.isUpdateAvailable)
    }

    @Test
    fun a_recreated_nightly_with_identical_bytes_still_reports_on_its_timestamp() {
        val result =
            decide(
                installedTag = "nightly",
                installedVersionCode = 500L,
                storedLatestTag = "nightly",
                storedLatestVersionCode = 500L,
                storedPublishedAt = "2026-09-24T11:46:11Z",
                wasUpdateAvailable = false,
                matchedTag = "nightly",
                matchedPublishedAt = "2026-09-25T02:00:00Z",
                matchedIsPrerelease = true,
                storedAssetDigest = "sha256:61be55a8e2f6b4e172338bddf184d6dbee29c98853e0a0485ecee7f27b9af0b4",
                storedAssetSize = 70_543_755L,
                matchedAssetDigest = "sha256:61be55a8e2f6b4e172338bddf184d6dbee29c98853e0a0485ecee7f27b9af0b4",
                matchedAssetSize = 70_543_755L,
            )
        assertTrue(result.isUpdateAvailable)
    }

    @Test
    fun a_later_release_with_a_different_file_is_an_update() {
        // 26.09.8 installed, 26.09.8a published afterwards as a different file. fallback=false
        // proves the report comes from the release date, not from a carried-over verdict.
        val sameFile =
            UpdateVerdict.isSameFile(
                installedAssetId = 11L,
                installedAssetDigest = "sha256:cba06b5736faf67e54b07b561eae94395e774c517a7d910a54369e1263ccfbd4",
                matchedAssetId = 22L,
                matchedAssetDigest = "sha256:11507a0e2f5e69d5dfa40a62a1bd7b6ee57e6bcd85c67c9b8431b36fff21c437",
            )
        assertFalse(sameFile)

        assertTrue(
            UpdateVerdict.decideBound(
                sameFile = sameFile,
                matchedPublishedAt = "2026-09-08T12:00:00Z",
                installedReleasePublishedAt = "2026-09-08T00:00:00Z",
                fallback = false,
            ),
        )
    }

    @Test
    fun a_rebuilt_nightly_with_a_changed_file_is_an_update() {
        // Same 'nightly' tag: the identity, not the tag string, has to carry the signal.
        val sameFile =
            UpdateVerdict.isSameFile(
                installedAssetId = 100L,
                installedAssetDigest = null,
                matchedAssetId = 200L,
                matchedAssetDigest = null,
            )
        assertFalse(sameFile)

        assertTrue(
            UpdateVerdict.decideBound(
                sameFile = sameFile,
                matchedPublishedAt = "2026-09-25T02:00:00Z",
                installedReleasePublishedAt = "2026-09-24T11:46:11Z",
                fallback = false,
            ),
        )
    }

    @Test
    fun the_same_asset_id_stays_quiet_even_when_the_tag_reads_differently() {
        val sameFile =
            UpdateVerdict.isSameFile(
                installedAssetId = 42L,
                installedAssetDigest = null,
                matchedAssetId = 42L,
                matchedAssetDigest = null,
            )
        assertTrue(sameFile)

        // fallback=true: a false here can only come from the same-file short circuit.
        assertFalse(
            UpdateVerdict.decideBound(
                sameFile = sameFile,
                matchedPublishedAt = "2026-09-10T00:00:00Z",
                installedReleasePublishedAt = "2026-09-01T00:00:00Z",
                fallback = true,
            ),
        )
    }

    @Test
    fun a_matching_digest_beats_a_new_asset_id() {
        // Digests are the stronger statement: a re-upload keeps the bytes under a new id.
        val sameFile =
            UpdateVerdict.isSameFile(
                installedAssetId = 7L,
                installedAssetDigest = "sha256:0967115f2813a3541eaef77de9d9d5773f1c0c04314b0bbfe4ff3b3b1c55b5d5",
                matchedAssetId = 8L,
                matchedAssetDigest = "sha256:0967115f2813a3541eaef77de9d9d5773f1c0c04314b0bbfe4ff3b3b1c55b5d5",
            )
        assertTrue(sameFile)

        assertFalse(
            UpdateVerdict.decideBound(
                sameFile = sameFile,
                matchedPublishedAt = "2026-09-10T00:00:00Z",
                installedReleasePublishedAt = "2026-09-01T00:00:00Z",
                fallback = true,
            ),
        )
    }

    @Test
    fun a_different_file_from_an_earlier_release_is_not_an_update() {
        val sameFile =
            UpdateVerdict.isSameFile(
                installedAssetId = 5L,
                installedAssetDigest = "sha256:11507a0e2f5e69d5dfa40a62a1bd7b6ee57e6bcd85c67c9b8431b36fff21c437",
                matchedAssetId = 6L,
                matchedAssetDigest = "sha256:cba06b5736faf67e54b07b561eae94395e774c517a7d910a54369e1263ccfbd4",
            )
        assertFalse(sameFile)

        // fallback=true: staying quiet can only come from the release date going forwards.
        assertFalse(
            UpdateVerdict.decideBound(
                sameFile = sameFile,
                matchedPublishedAt = "2026-08-01T00:00:00Z",
                installedReleasePublishedAt = "2026-09-01T00:00:00Z",
                fallback = true,
            ),
        )
    }

    @Test
    fun an_installed_release_outside_the_window_falls_back_to_the_tag_verdict() {
        assertTrue(
            UpdateVerdict.decideBound(
                sameFile = false,
                matchedPublishedAt = "2026-09-10T00:00:00Z",
                installedReleasePublishedAt = null,
                fallback = true,
            ),
        )
        assertFalse(
            UpdateVerdict.decideBound(
                sameFile = false,
                matchedPublishedAt = "2026-09-10T00:00:00Z",
                installedReleasePublishedAt = null,
                fallback = false,
            ),
        )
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
                    UpdateVerdict.BoundRelease(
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
                bound =
                    UpdateVerdict.BoundRelease(
                        assetId = 42L,
                        assetDigest = null,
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
                    UpdateVerdict.BoundRelease(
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
                storedLatestTag = "nightly",
                storedLatestVersionCode = 500L,
                storedPublishedAt = "2026-09-24T11:46:11Z",
                wasUpdateAvailable = false,
                matchedTag = "nightly",
                matchedPublishedAt = "2026-09-24T11:46:11Z",
                matchedIsPrerelease = true,
                storedAssetDigest = "sha256:61be55a8e2f6b4e172338bddf184d6dbee29c98853e0a0485ecee7f27b9af0b4",
                storedAssetSize = 70_543_755L,
                matchedAssetDigest = "sha256:61be55a8e2f6b4e172338bddf184d6dbee29c98853e0a0485ecee7f27b9af0b4",
                matchedAssetSize = 70_543_755L,
                storedReleaseId = 700L,
                matchedReleaseId = 700L,
                storedAssetId = 801L,
                matchedAssetId = 901L,
            )
        assertFalse(result.isUpdateAvailable)
    }

    // The gate leans on shapes, not on parsing quirks: a tag that is not a version at all leaves
    // version math with nothing to stand on, while a semantic version keeps the bytes out of it.
    @Test
    fun attested_gate_follows_the_tag_scheme() {
        assertEquals(
            VersionMath.Scheme.Unknown,
            VersionMath.detectScheme("testbuild-all-prs-20261007"),
        )
        assertEquals(VersionMath.Scheme.SemVer, VersionMath.detectScheme("1.0.0"))
    }

    // Without an install binding nobody knows which build the device runs, so installed bytes that
    // differ from the release only prove the install came from elsewhere. A rebuild is a change on
    // the release side and needs evidence from that side.
    @Test
    fun attested_bytes_alone_do_not_report_an_unbound_rolling_tag() {
        val result =
            decide(
                installedTag = "testbuild-all-prs-20261007",
                matchedTag = "testbuild-all-prs-20261007",
                matchedAssetDigest = "sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
                selfAttestedDigest = "sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            )
        assertFalse(result.isUpdateAvailable)
    }

    // com.ai.assistance.operit: the device was updated outside the store to 1.12.2+2 (code 53) while
    // the row still carried tag v1.12.2. The unbound size gate saw different bytes and reported the
    // same release (asset code 51) as republished. An external update unbinds; it is not an update.
    @Test
    fun an_external_update_on_the_same_tag_is_not_reported_as_a_republish() {
        val result =
            decide(
                installedTag = "v1.12.2",
                installedVersionCode = 53L,
                installedVersionName = "1.12.2+2",
                storedLatestTag = "v1.12.2",
                storedLatestVersionCode = 51L,
                storedPublishedAt = "2026-09-18T04:20:29Z",
                matchedTag = "v1.12.2",
                matchedPublishedAt = "2026-09-18T04:20:29Z",
                storedReleaseId = 391213555L,
                matchedReleaseId = 391213555L,
                storedAssetId = 571789937L,
                matchedAssetId = 571789937L,
                storedAssetSize = 404_265_417L,
                matchedAssetSize = 404_265_417L,
                storedAssetDigest = "sha256:a04d283464b72d5734af22bff77a025c2b56b5679a95cbe5d57b8c31b41c0cb0",
                matchedAssetDigest = "sha256:a04d283464b72d5734af22bff77a025c2b56b5679a95cbe5d57b8c31b41c0cb0",
                unboundBytesDiffer = true,
            )
        assertFalse(result.isUpdateAvailable)
    }

    @Test
    fun attested_same_bytes_keep_the_rebuild_quiet_even_when_the_window_moved() {
        // The stored side alone would report, since publishedAt moved on after the last check.
        val result =
            decide(
                installedTag = "testbuild-all-prs-20261007",
                matchedTag = "testbuild-all-prs-20261007",
                matchedPublishedAt = "2026-10-08T00:00:00Z",
                storedPublishedAt = "2026-10-07T00:00:00Z",
                wasUpdateAvailable = true,
                storedLatestTag = "testbuild-all-prs-20261007",
                storedAssetDigest = "sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                matchedAssetDigest = "sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                selfAttestedDigest = "sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            )
        assertFalse(result.isUpdateAvailable)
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
                storedAssetDigest = "sha256:61be55a8e2f6b4e172338bddf184d6dbee29c98853e0a0485ecee7f27b9af0b4",
                storedAssetSize = 70_543_755L,
                matchedAssetDigest = "sha256:61be55a8e2f6b4e172338bddf184d6dbee29c98853e0a0485ecee7f27b9af0b4",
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
    fun a_skip_is_still_released_when_the_bytes_actually_change() {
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
                storedAssetDigest = "sha256:61be55a8e2f6b4e172338bddf184d6dbee29c98853e0a0485ecee7f27b9af0b4",
                storedAssetSize = 70_543_755L,
                matchedAssetDigest = "sha256:81cc5b17018674b401b42f35ba07bb79e211239c23bffe658da1577e3e646877",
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
    fun a_one_sided_digest_falls_back_to_object_ids() {
        val result =
            decide(
                installedTag = "nightly",
                installedVersionCode = 500L,
                storedLatestTag = "nightly",
                storedLatestVersionCode = 500L,
                storedPublishedAt = "2026-09-24T11:46:11Z",
                wasUpdateAvailable = false,
                matchedTag = "nightly",
                matchedPublishedAt = "2026-09-24T11:46:11Z",
                matchedIsPrerelease = true,
                storedAssetDigest = null,
                storedAssetSize = 70_543_755L,
                matchedAssetDigest = "sha256:61be55a8e2f6b4e172338bddf184d6dbee29c98853e0a0485ecee7f27b9af0b4",
                matchedAssetSize = 70_543_755L,
                storedAssetId = 801L,
                matchedAssetId = 901L,
            )
        assertTrue(result.isUpdateAvailable)
    }

    @Test
    fun attested_mismatch_on_an_unbound_semver_tag_never_reports() {
        val enabledResult =
            decide(
                installedTag = "1.0.0",
                matchedTag = "1.0.0",
                matchedAssetDigest = "sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
                selfAttestedDigest = "sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                detectAssetRebuildsInRelease = true,
            )
        assertFalse(enabledResult.isUpdateAvailable)

        val disabledResult =
            decide(
                installedTag = "1.0.0",
                matchedTag = "1.0.0",
                matchedAssetDigest = "sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
                selfAttestedDigest = "sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                detectAssetRebuildsInRelease = false,
            )
        assertFalse(disabledResult.isUpdateAvailable)
    }

    @Test
    fun semver_skip_is_superseded_when_same_release_rebuilds_with_new_digest() {
        val result =
            decide(
                installedTag = "1.2.0",
                installedReleaseId = 100L,
                matchedTag = "1.2.0",
                matchedReleaseId = 100L,
                matchedAssetId = 901L,
                matchedAssetDigest = "sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
                storedReleaseId = 100L,
                storedAssetId = 900L,
                storedAssetDigest = "sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                skippedTag = "1.2.0",
                bound =
                    UpdateVerdict.BoundRelease(
                        assetId = 900L,
                        assetDigest = "sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                        releasePublishedAt = "2026-10-01T00:00:00Z",
                    ),
                detectAssetRebuildsInRelease = true,
            )
        assertTrue(result.isUpdateAvailable)
        assertTrue(result.skipBecameStale)
    }

    @Test
    fun stale_backend_cache_older_asset_id_in_same_release_never_offers_downgrade() {
        val result =
            decide(
                installedTag = "1.2.0",
                installedReleaseId = 100L,
                matchedTag = "1.2.0",
                matchedReleaseId = 100L,
                matchedAssetId = 899L,
                matchedAssetDigest = "sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                bound =
                    UpdateVerdict.BoundRelease(
                        assetId = 900L,
                        assetDigest = "sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
                        releasePublishedAt = "2026-10-01T00:00:00Z",
                    ),
                detectAssetRebuildsInRelease = true,
            )
        assertFalse(result.isUpdateAvailable)
    }

    @Test
    fun bound_bytes_proven_different_overrides_same_asset_id_fallback() {
        val result =
            decide(
                installedTag = "1.2.0",
                installedReleaseId = 100L,
                matchedTag = "1.2.0",
                matchedReleaseId = 100L,
                matchedAssetId = 900L,
                matchedAssetDigest = "sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
                bound =
                    UpdateVerdict.BoundRelease(
                        assetId = 900L,
                        assetDigest = null,
                        releasePublishedAt = "2026-10-01T00:00:00Z",
                        bytesProvenDifferent = true,
                    ),
                detectAssetRebuildsInRelease = true,
            )
        assertTrue(result.isUpdateAvailable)
    }

    @Test
    fun a_skipped_tag_outranks_attested_difference() {
        val result =
            decide(
                installedTag = "testbuild-all-prs-20261007",
                matchedTag = "testbuild-all-prs-20261007",
                matchedAssetDigest = "sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
                selfAttestedDigest = "sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                skippedTag = "testbuild-all-prs-20261007",
            )
        assertFalse(result.isUpdateAvailable)
    }
}

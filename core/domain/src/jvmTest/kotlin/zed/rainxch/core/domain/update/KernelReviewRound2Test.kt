@file:Suppress("MagicNumber", "TooManyFunctions", "LargeClass", "LongMethod", "MaxLineLength")

package zed.rainxch.core.domain.update

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.domain.diagnostics.DbMigrationOutcome
import zed.rainxch.core.domain.diagnostics.DiagnosticFilter
import zed.rainxch.core.domain.diagnostics.DiagnosticRecorder
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.diagnostics.DiagnosticSink
import zed.rainxch.core.domain.model.installation.InstallSource
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.installation.REBUILT_SAME_VERSION_LABEL
import zed.rainxch.core.domain.model.installation.isRebuiltUpdate
import zed.rainxch.core.domain.model.installation.observeExternalInstall
import zed.rainxch.core.domain.model.installation.rebuiltUpdateLabel
import zed.rainxch.core.domain.model.update.UpdateAvailability
import zed.rainxch.core.domain.model.update.UpdateReason
import zed.rainxch.core.domain.utils.VersionMath
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class KernelReviewRound2Test {
    private val apkMatcher =
        object : AssetPlatformMatcher {
            override fun isInstallable(assetName: String): Boolean = assetName.endsWith(".apk", ignoreCase = true)

            override fun choosePrimary(candidates: List<AssetCandidate>): AssetCandidate? = candidates.firstOrNull()
        }

    @Test
    fun rolling_tags_update_normally_when_rebuild_toggle_is_off_and_never_mark_rebuilt() {
        listOf("nightly", "latest", "continuous").forEach { tag ->
            val batch =
                admit(
                    listOf(
                        release(
                            id = 10L,
                            tag = tag,
                            publishedAt = "2026-01-01T00:00:00Z",
                            assets =
                                listOf(
                                    asset(
                                        id = 200L,
                                        name = "app.apk",
                                        size = 20_000L,
                                        digest = "sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
                                        updatedAt = "2026-06-02T00:00:00Z",
                                    ),
                                ),
                        ),
                    ),
                )
            val input =
                UpdateEvaluationInput(
                    app =
                        sampleApp(
                            installedVersion = tag,
                            detectAssetRebuildsInRelease = false,
                            includePreReleases = true,
                        ),
                    binding =
                        InstallBindingState.VerifiedBound(
                            releaseId = 10L,
                            assetId = 100L,
                            assetDigest = "sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                            releasePublishedAt = "2026-06-01T00:00:00Z",
                            boundAt = 1_000L,
                        ),
                    systemVersionCode = 100L,
                    canReadInstalledFile = false,
                )
            val decision = assertIs<ArbiterDecision.Final>(UpdateArbiter.decide(ScopeNarrower.narrow(batch, input, apkMatcher), input))
            assertEquals(UpdateAvailability.UpdateAvailable, decision.result.availability, "rolling tag=$tag must update")
            assertEquals(UpdateReason.VERSION_ADVANCED, decision.result.reason, "rolling tag=$tag must never carry rebuilt reason")
        }
    }

    @Test
    fun normal_tag_blocks_both_inplace_rebuild_and_recreated_release_when_toggle_is_off() {
        val inPlaceBatch =
            admit(
                listOf(
                    release(
                        id = 50L,
                        tag = "v2.1.0",
                        publishedAt = "2026-06-01T00:00:00Z",
                        assets =
                            listOf(
                                asset(
                                    id = 502L,
                                    name = "app-2.1.0.apk",
                                    size = 12_000L,
                                    digest = "sha256:2222222222222222222222222222222222222222222222222222222222222222",
                                    updatedAt = "2026-06-01T00:00:00Z",
                                ),
                            ),
                    ),
                ),
            )
        val recreatedBatch =
            admit(
                listOf(
                    release(
                        id = 99L,
                        tag = "v2.1.0",
                        publishedAt = "2026-06-05T00:00:00Z",
                        assets =
                            listOf(
                                asset(
                                    id = 991L,
                                    name = "app-2.1.0.apk",
                                    size = 12_500L,
                                    digest = "sha256:3333333333333333333333333333333333333333333333333333333333333333",
                                    updatedAt = "2026-06-05T00:00:00Z",
                                ),
                            ),
                    ),
                ),
            )
        val input =
            UpdateEvaluationInput(
                app = sampleApp(installedVersion = "v2.1.0", detectAssetRebuildsInRelease = false),
                binding =
                    InstallBindingState.VerifiedBound(
                        releaseId = 50L,
                        assetId = 501L,
                        assetDigest = "sha256:1111111111111111111111111111111111111111111111111111111111111111",
                        releasePublishedAt = "2026-06-01T00:00:00Z",
                        boundAt = 1_000L,
                    ),
                systemVersionCode = 210L,
                canReadInstalledFile = false,
            )
        val inPlaceDecision =
            assertIs<ArbiterDecision.Final>(UpdateArbiter.decide(ScopeNarrower.narrow(inPlaceBatch, input, apkMatcher), input))
        val recreatedDecision =
            assertIs<ArbiterDecision.Final>(UpdateArbiter.decide(ScopeNarrower.narrow(recreatedBatch, input, apkMatcher), input))
        assertEquals(UpdateAvailability.UpToDate, inPlaceDecision.result.availability)
        assertEquals(UpdateAvailability.UpToDate, recreatedDecision.result.availability)
    }

    @Test
    fun normal_tag_same_second_reupload_detected_and_surviving_sibling_excluded() {
        val digestOld = "sha256:1111111111111111111111111111111111111111111111111111111111111111"
        val digestNew = "sha256:2222222222222222222222222222222222222222222222222222222222222222"
        val sameSecondBatch =
            admit(
                listOf(
                    release(
                        id = 50L,
                        tag = "v2.1.0",
                        publishedAt = "2026-06-01T12:00:00Z",
                        assets =
                            listOf(
                                asset(
                                    id = 502L,
                                    name = "app.apk",
                                    size = 10_000L,
                                    digest = digestNew,
                                    updatedAt = "2026-06-01T12:00:00Z",
                                ),
                            ),
                    ),
                ),
            )
        val survivingSiblingBatch =
            admit(
                listOf(
                    release(
                        id = 50L,
                        tag = "v2.1.0",
                        publishedAt = "2026-06-01T12:00:00Z",
                        assets =
                            listOf(
                                asset(
                                    id = 502L,
                                    name = "app-fix.apk",
                                    size = 10_100L,
                                    digest = digestNew,
                                    updatedAt = "2026-06-01T12:01:00Z",
                                ),
                                asset(
                                    id = 501L,
                                    name = "app.apk",
                                    size = 10_000L,
                                    digest = digestOld,
                                    updatedAt = "2026-06-01T12:00:00Z",
                                ),
                            ),
                    ),
                ),
            )
        val input =
            UpdateEvaluationInput(
                app =
                    sampleApp(
                        installedVersion = "v2.1.0",
                        installedAssetName = "app.apk",
                        detectAssetRebuildsInRelease = true,
                    ),
                binding =
                    InstallBindingState.VerifiedBound(
                        releaseId = 50L,
                        assetId = 501L,
                        assetDigest = digestOld,
                        releasePublishedAt = "2026-06-01T12:00:00Z",
                        boundAt = 1_000L,
                    ),
                systemVersionCode = 210L,
                canReadInstalledFile = false,
            )
        val reupload =
            assertIs<ArbiterDecision.Final>(UpdateArbiter.decide(ScopeNarrower.narrow(sameSecondBatch, input, apkMatcher), input))
        assertEquals(UpdateAvailability.UpdateAvailable, reupload.result.availability)
        assertEquals(UpdateReason.SAME_VERSION_REPUBLISHED, reupload.result.reason)
        val appWithRebuilt =
            sampleApp(installedVersion = "v2.1.0", isUpdateAvailable = true, updateReason = reupload.result.reason)
        assertTrue(appWithRebuilt.isRebuiltUpdate)
        assertEquals(REBUILT_SAME_VERSION_LABEL, appWithRebuilt.rebuiltUpdateLabel())

        val sibling =
            assertIs<ArbiterDecision.Final>(UpdateArbiter.decide(ScopeNarrower.narrow(survivingSiblingBatch, input, apkMatcher), input))
        assertEquals(UpdateAvailability.UpToDate, sibling.result.availability)
    }

    @Test
    fun bound_prerelease_ignores_device_version_name_and_receives_stable_release() {
        val batch =
            admit(
                listOf(
                    release(id = 20L, tag = "v2.0", publishedAt = "2026-06-05T00:00:00Z"),
                    release(id = 19L, tag = "2.0-beta", publishedAt = "2026-06-01T00:00:00Z", isPrerelease = true),
                ),
            )
        val input =
            UpdateEvaluationInput(
                app =
                    sampleApp(
                        installedVersion = "2.0-beta",
                        installedVersionName = "2.0",
                        includePreReleases = false,
                    ),
                binding =
                    InstallBindingState.VerifiedBound(
                        releaseId = 19L,
                        assetId = 190L,
                        assetDigest = "sha256:1111111111111111111111111111111111111111111111111111111111111111",
                        releasePublishedAt = "2026-06-01T00:00:00Z",
                        boundAt = 1_000L,
                    ),
                systemVersionCode = 200L,
                systemVersionName = "2.0",
                canReadInstalledFile = false,
            )
        val decision = assertIs<ArbiterDecision.Final>(UpdateArbiter.decide(ScopeNarrower.narrow(batch, input, apkMatcher), input))
        assertEquals(UpdateAvailability.UpdateAvailable, decision.result.availability)
        assertEquals(UpdateReason.VERSION_ADVANCED, decision.result.reason)
        assertNull(decision.adoptedInstalledTag)
    }

    @Test
    fun rolling_tags_never_use_device_version_name_even_for_split_or_hashless() {
        val batch =
            admit(
                listOf(
                    release(
                        id = 30L,
                        tag = "nightly",
                        publishedAt = "2026-06-05T00:00:00Z",
                        assets =
                            listOf(
                                asset(id = 301L, name = "app.apk", size = 50_000L, digest = null, updatedAt = "2026-06-05T00:00:00Z"),
                            ),
                    ),
                ),
            )
        val input =
            UpdateEvaluationInput(
                app =
                    sampleApp(
                        installedVersion = "nightly",
                        installedVersionName = "nightly",
                        installedReleasePublishedAt = "2026-06-01T00:00:00Z",
                        includePreReleases = true,
                    ),
                binding = InstallBindingState.Unbound,
                systemVersionCode = 100L,
                systemVersionName = "nightly",
                canReadInstalledFile = false,
            )
        val narrowed = ScopeNarrower.narrow(batch, input, apkMatcher)
        assertEquals(DeviceVersionResolution.UseStored, narrowed.deviceVersionResolution)
        val splitDecision =
            assertIs<ArbiterDecision.Final>(
                UpdateArbiter.decide(narrowed, input, LocalProbeResult(isSplitApk = true)),
            )
        assertEquals(UpdateAvailability.UpdateAvailable, splitDecision.result.availability)
        assertEquals(UpdateReason.VERSION_ADVANCED, splitDecision.result.reason)
    }

    @Test
    fun unbound_matching_latest_commit_tag_is_up_to_date_even_with_different_file_and_adopts_tag() {
        val batch =
            admit(
                listOf(
                    release(
                        id = 40L,
                        tag = "a1b2c3d",
                        publishedAt = "2026-06-05T00:00:00Z",
                        assets =
                            listOf(
                                asset(
                                    id = 401L,
                                    name = "app-universal.apk",
                                    size = 30_000L,
                                    digest = "sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
                                ),
                            ),
                    ),
                ),
            )
        val input =
            UpdateEvaluationInput(
                app = sampleApp(installedVersion = "000111a", installedVersionName = "a1b2c3d"),
                binding =
                    InstallBindingState.LocalDigestOnly(
                        localDigest = "sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                    ),
                systemVersionCode = 100L,
                systemVersionName = "a1b2c3d",
                canReadInstalledFile = false,
            )
        val decision = assertIs<ArbiterDecision.Final>(UpdateArbiter.decide(ScopeNarrower.narrow(batch, input, apkMatcher), input))
        assertEquals(UpdateAvailability.UpToDate, decision.result.availability)
        assertEquals("a1b2c3d", decision.adoptedInstalledTag)
    }

    @Test
    fun dual_numbering_repo_updates_normally_and_sideloaded_ahead_reports_advisory() {
        val dualBatch =
            admit(
                listOf(
                    release(id = 60L, tag = "v5.0.2", publishedAt = "2026-06-05T00:00:00Z"),
                    release(id = 59L, tag = "v5.0.1", publishedAt = "2026-06-01T00:00:00Z"),
                ),
            )
        val dualInput =
            UpdateEvaluationInput(
                app = sampleApp(installedVersion = "v5.0.1", installedVersionName = "19.16.39"),
                binding = InstallBindingState.Unbound,
                systemVersionCode = 191639L,
                systemVersionName = "19.16.39",
                canReadInstalledFile = false,
            )
        val dualDecision =
            assertIs<ArbiterDecision.Final>(UpdateArbiter.decide(ScopeNarrower.narrow(dualBatch, dualInput, apkMatcher), dualInput))
        assertEquals(UpdateAvailability.UpdateAvailable, dualDecision.result.availability)
        assertNull(dualDecision.result.advisory)

        val aheadBatch =
            admit(
                listOf(
                    release(id = 70L, tag = "v2.0.0", publishedAt = "2026-06-01T00:00:00Z"),
                ),
            )
        val aheadInput =
            UpdateEvaluationInput(
                app = sampleApp(installedVersion = "v2.0.0", installedVersionName = "2.0.0"),
                binding = InstallBindingState.Unbound,
                systemVersionCode = 210L,
                systemVersionName = "2.1.0",
                canReadInstalledFile = false,
            )
        val aheadDecision =
            assertIs<ArbiterDecision.Final>(UpdateArbiter.decide(ScopeNarrower.narrow(aheadBatch, aheadInput, apkMatcher), aheadInput))
        assertEquals(UpdateAvailability.UpToDate, aheadDecision.result.availability)
        assertEquals(UpdateAdvisory.LOCAL_AHEAD_OF_REMOTE, aheadDecision.result.advisory)
    }

    @Test
    fun an_apk_with_its_own_numbering_close_to_the_tags_still_gets_updates() {
        val batch =
            admit(
                listOf(
                    release(id = 61L, tag = "v1.3.0", publishedAt = "2026-06-05T00:00:00Z"),
                    release(id = 60L, tag = "v1.2.0", publishedAt = "2026-06-01T00:00:00Z"),
                ),
            )
        val input =
            UpdateEvaluationInput(
                app = sampleApp(installedVersion = "v1.2.0", installedVersionName = "1.45.0"),
                binding = InstallBindingState.Unbound,
                systemVersionCode = 145L,
                systemVersionName = "1.45.0",
                canReadInstalledFile = false,
            )

        val decision = assertIs<ArbiterDecision.Final>(UpdateArbiter.decide(ScopeNarrower.narrow(batch, input, apkMatcher), input))

        assertEquals(UpdateAvailability.UpdateAvailable, decision.result.availability)
        assertNull(decision.result.advisory)
    }

    @Test
    fun a_dated_nightly_installed_outside_komi_is_recognised_by_its_file() {
        val installedDigest = "sha256:" + "a".repeat(64)
        val otherDigest = "sha256:" + "b".repeat(64)
        val batch =
            admit(
                listOf(
                    release(
                        id = 62L,
                        tag = "nightly-20261201",
                        publishedAt = "2026-12-01T00:00:00Z",
                        assets = listOf(asset(id = 620L, name = "app.apk", size = 10_000L, digest = installedDigest)),
                    ),
                ),
            )
        val input =
            UpdateEvaluationInput(
                app = sampleApp(installedVersion = "nightly-20261130", installedVersionName = "1.5.0", includePreReleases = true),
                binding = InstallBindingState.Unbound,
                systemVersionCode = 100L,
                systemVersionName = "1.5.0",
                canReadInstalledFile = true,
            )
        val narrowed = ScopeNarrower.narrow(batch, input, apkMatcher)
        assertIs<ArbiterDecision.NeedsLocalProbe>(UpdateArbiter.decide(narrowed, input))

        val sameFile =
            assertIs<ArbiterDecision.Final>(UpdateArbiter.decide(narrowed, input, LocalProbeResult(localDigest = installedDigest)))
        assertEquals(UpdateAvailability.UpToDate, sameFile.result.availability)

        val olderFile =
            assertIs<ArbiterDecision.Final>(UpdateArbiter.decide(narrowed, input, LocalProbeResult(localDigest = otherDigest)))
        assertEquals(UpdateAvailability.UpdateAvailable, olderFile.result.availability)
    }

    @Test
    fun a_stable_after_its_own_nightly_is_a_new_version_and_not_a_rebuild() {
        val verdictFor = { stablePublishedAt: String ->
            val batch =
                admit(
                    listOf(
                        release(
                            id = 71L,
                            tag = "2.7.1",
                            publishedAt = stablePublishedAt,
                            assets = listOf(asset(id = 710L, name = "app.apk", size = 10_000L, digest = "sha256:" + "b".repeat(64))),
                        ),
                    ),
                )
            val input =
                UpdateEvaluationInput(
                    app = sampleApp(installedVersion = "nightly-2.7.1", detectAssetRebuildsInRelease = false),
                    binding =
                        InstallBindingState.VerifiedBound(
                            releaseId = 70L,
                            assetId = 700L,
                            assetDigest = "sha256:" + "a".repeat(64),
                            releasePublishedAt = "2026-06-01T00:00:00Z",
                            boundAt = 1_000L,
                        ),
                    systemVersionCode = 271L,
                    canReadInstalledFile = false,
                )
            assertIs<ArbiterDecision.Final>(UpdateArbiter.decide(ScopeNarrower.narrow(batch, input, apkMatcher), input)).result
        }

        val newer = verdictFor("2026-06-05T00:00:00Z")
        assertEquals(UpdateAvailability.UpdateAvailable, newer.availability)
        assertEquals(UpdateReason.VERSION_ADVANCED, newer.reason)

        assertEquals(UpdateAvailability.UpToDate, verdictFor("2026-05-20T00:00:00Z").availability)
    }

    @Test
    fun prefixed_tags_order_within_prefix_and_ci_continuous_are_not_prerelease() {
        assertTrue(VersionMath.isVersionNewer("nightly-2.7.1", "nightly-2.7.0"))
        assertTrue(VersionMath.isVersionNewer("nightly-20261201", "nightly-20261130"))
        assertTrue(VersionMath.isVersionNewer("build-456", "build-455"))
        assertFalse(VersionMath.versionsReconcilable("nightly-20261201", "1.5.0"))
        assertFalse(VersionMath.versionsReconcilable("build-456", "1.5.0"))
        assertFalse(VersionMath.isVersionNewer("nightly-20261201", "1.5.0"))
        assertFalse(VersionMath.isVersionNewer("build-456", "1.5.0"))

        assertFalse(VersionMath.isPreReleaseTag("ci"))
        assertFalse(VersionMath.isPreReleaseTag("continuous"))
        assertFalse(VersionMath.isPreReleaseTag("1.2.3-ci.46"))
        assertTrue(VersionCoordinate.classify("continuous").isMutableRollingSlot)
        assertTrue(VersionMath.isVersionNewer("1.2.3-ci.46", "1.2.3-ci.45"))
    }

    @Test
    fun hashless_rolling_and_local_digest_only_trigger_size_probe_and_update_when_size_changes() {
        val hashlessRollingBatch =
            admit(
                listOf(
                    release(
                        id = 80L,
                        tag = "nightly",
                        publishedAt = "2026-06-01T00:00:00Z",
                        assets =
                            listOf(
                                asset(id = 801L, name = "app.apk", size = 55_000L, digest = null, updatedAt = "2026-06-01T00:00:00Z"),
                            ),
                    ),
                ),
            )
        val unboundInput =
            UpdateEvaluationInput(
                app =
                    sampleApp(
                        installedVersion = "nightly",
                        installedReleasePublishedAt = "2026-06-01T00:00:00Z",
                        includePreReleases = true,
                    ),
                binding = InstallBindingState.Unbound,
                systemVersionCode = 100L,
                canReadInstalledFile = true,
            )
        val narrowed = ScopeNarrower.narrow(hashlessRollingBatch, unboundInput, apkMatcher)
        assertIs<ArbiterDecision.NeedsLocalProbe>(UpdateArbiter.decide(narrowed, unboundInput))

        // Size proven different keeps offering the rolling update even though remote time did not advance.
        val afterSizeDiff =
            assertIs<ArbiterDecision.Final>(
                UpdateArbiter.decide(
                    narrowed,
                    unboundInput,
                    LocalProbeResult(localSize = 44_000L, bytesProvenDifferent = true),
                ),
            )
        assertEquals(UpdateAvailability.UpdateAvailable, afterSizeDiff.result.availability)
        assertEquals(UpdateReason.VERSION_ADVANCED, afterSizeDiff.result.reason)

        // LocalDigestOnly without stored localSize also requests local size probe against hashless asset.
        val digestOnlyInput =
            unboundInput.copy(
                binding =
                    InstallBindingState.LocalDigestOnly(
                        localDigest = "sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                        localSize = null,
                    ),
            )
        val digestOnlyNarrowed = ScopeNarrower.narrow(hashlessRollingBatch, digestOnlyInput, apkMatcher)
        assertIs<ArbiterDecision.NeedsLocalProbe>(UpdateArbiter.decide(digestOnlyNarrowed, digestOnlyInput))

        val digestOnlyWithSize =
            digestOnlyInput.copy(
                binding =
                    InstallBindingState.LocalDigestOnly(
                        localDigest = "sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                        localSize = 44_000L,
                    ),
            )
        val sizeDecision =
            assertIs<ArbiterDecision.Final>(
                UpdateArbiter.decide(ScopeNarrower.narrow(hashlessRollingBatch, digestOnlyWithSize, apkMatcher), digestOnlyWithSize),
            )
        assertEquals(UpdateAvailability.UpdateAvailable, sizeDecision.result.availability)
    }

    @Test
    fun deleted_commit_release_still_updates_by_remote_time_and_backfills_offered_minus_one_when_showing_update() {
        val offeredIso = "2026-06-10T12:00:00Z"
        val expectedBackfillIso = Instant.fromEpochMilliseconds(Instant.parse(offeredIso).toEpochMilliseconds() - 1L).toString()
        val rollingBatch =
            admit(
                listOf(
                    release(
                        id = 90L,
                        tag = "nightly",
                        publishedAt = offeredIso,
                        assets = listOf(asset(id = 901L, name = "app.apk", size = 10_000L, digest = null, updatedAt = offeredIso)),
                    ),
                ),
            )
        val manualOldAppShowingUpdate =
            UpdateEvaluationInput(
                app =
                    sampleApp(
                        installedVersion = "nightly",
                        installedReleasePublishedAt = null,
                        isUpdateAvailable = true,
                        includePreReleases = true,
                    ),
                binding = InstallBindingState.Unbound,
                systemVersionCode = 100L,
                canReadInstalledFile = false,
            )
        val firstCheck =
            assertIs<ArbiterDecision.Final>(
                UpdateArbiter.decide(ScopeNarrower.narrow(rollingBatch, manualOldAppShowingUpdate, apkMatcher), manualOldAppShowingUpdate),
            )
        assertEquals(UpdateAvailability.UpdateAvailable, firstCheck.result.availability)
        assertEquals(expectedBackfillIso, firstCheck.backfilledInstalledPublishedAt)

        // Deleted original commit-hash release still receives newer release via stored remote time.
        val newerCommitBatch =
            admit(
                listOf(
                    release(id = 95L, tag = "deadbeef", publishedAt = "2026-06-15T00:00:00Z"),
                ),
            )
        val deletedCommitInput =
            UpdateEvaluationInput(
                app =
                    sampleApp(
                        installedVersion = "cafebabe",
                        installedReleasePublishedAt = "2026-06-01T00:00:00Z",
                    ),
                binding = InstallBindingState.Unbound,
                systemVersionCode = 100L,
                canReadInstalledFile = false,
            )
        val commitDecision =
            assertIs<ArbiterDecision.Final>(
                UpdateArbiter.decide(ScopeNarrower.narrow(newerCommitBatch, deletedCommitInput, apkMatcher), deletedCommitInput),
            )
        assertEquals(UpdateAvailability.UpdateAvailable, commitDecision.result.availability)
    }

    @Test
    fun a_nightly_build_is_never_offered_an_older_stable_on_a_later_check() {
        val installedDigest = "sha256:" + "a".repeat(64)
        val stable = release(id = 200L, tag = "v1.13.2", publishedAt = "2026-11-13T00:00:00Z")

        fun nightly(
            digest: String,
            builtAt: String,
        ) = release(
            id = 100L,
            tag = "nightly",
            publishedAt = "2024-01-01T00:00:00Z",
            isPrerelease = true,
            assets = listOf(asset(id = 1000L, name = "app.apk", size = 20_000L, digest = digest, updatedAt = builtAt)),
        )

        fun check(
            window: List<RawReleaseEntry>,
            storedTime: String?,
        ): ArbiterDecision.Final {
            val input =
                UpdateEvaluationInput(
                    app = sampleApp(installedVersion = "nightly", installedReleasePublishedAt = storedTime),
                    binding = InstallBindingState.LocalDigestOnly(localDigest = installedDigest),
                    systemVersionCode = 100L,
                    canReadInstalledFile = false,
                )
            return assertIs(UpdateArbiter.decide(ScopeNarrower.narrow(admit(window), input, apkMatcher), input))
        }

        val replaced = listOf(nightly("sha256:" + "b".repeat(64), "2026-12-20T00:00:00Z"), stable)
        val first = check(replaced, storedTime = null)
        assertEquals(UpdateAvailability.UpToDate, first.result.availability)
        assertNull(first.backfilledInstalledPublishedAt, "the offered stable must not date the installed build")

        val afterOldGuess = check(replaced, storedTime = "2026-11-13T00:00:00Z")
        assertEquals(UpdateAvailability.UpToDate, afterOldGuess.result.availability)
        val beforeOldGuess = check(replaced, storedTime = "2026-11-12T00:00:00Z")
        assertEquals(UpdateAvailability.UpToDate, beforeOldGuess.result.availability)

        val stillListed = check(listOf(nightly(installedDigest, "2026-12-10T00:00:00Z"), stable), storedTime = "2026-11-13T00:00:00Z")
        assertEquals(UpdateAvailability.UpToDate, stillListed.result.availability)
        assertEquals("2026-12-10T00:00:00Z", stillListed.backfilledInstalledPublishedAt)
    }

    @Test
    fun an_equally_old_stable_is_no_update_for_a_recorded_nightly_and_the_first_publish_date_proves_nothing() {
        val replacedNightly =
            release(
                id = 100L,
                tag = "nightly",
                publishedAt = "2024-01-01T00:00:00Z",
                isPrerelease = true,
                assets = listOf(asset(id = 1001L, name = "app.apk", size = 20_000L, digest = null, updatedAt = "2026-12-20T00:00:00Z")),
            )

        fun availabilityFor(
            recordedTime: String,
            stablePublishedAt: String,
        ): UpdateAvailability {
            val input =
                UpdateEvaluationInput(
                    app = sampleApp(installedVersion = "nightly", installedReleasePublishedAt = recordedTime),
                    binding =
                        InstallBindingState.VerifiedBound(
                            releaseId = 100L,
                            assetId = 1000L,
                            assetDigest = null,
                            releasePublishedAt = recordedTime,
                            boundAt = 1_000L,
                        ),
                    systemVersionCode = 100L,
                    canReadInstalledFile = false,
                )
            val batch = admit(listOf(replacedNightly, release(id = 200L, tag = "v1.13.2", publishedAt = stablePublishedAt)))
            val narrowed = ScopeNarrower.narrow(batch, input, apkMatcher)
            return assertIs<ArbiterDecision.Final>(UpdateArbiter.decide(narrowed, input)).result.availability
        }

        assertEquals(UpdateAvailability.UpToDate, availabilityFor("2026-11-13T00:00:00Z", stablePublishedAt = "2026-11-13T00:00:00Z"))
        assertEquals(UpdateAvailability.UpToDate, availabilityFor("2024-01-01T00:00:00Z", stablePublishedAt = "2025-06-01T00:00:00Z"))
        assertEquals(
            UpdateAvailability.UpdateAvailable,
            availabilityFor("2026-11-13T00:00:00Z", stablePublishedAt = "2026-11-14T00:00:00Z"),
        )
    }

    @Test
    fun rolling_external_install_clears_update_flag_and_prerelease_external_install_blocks_stable_downgrade() {
        val rollingShowingUpdate =
            sampleApp(
                installedVersion = "nightly",
                latestVersion = "nightly",
                isUpdateAvailable = true,
            )
        val afterExternal =
            rollingShowingUpdate.observeExternalInstall(
                versionName = "2026.06.05",
                versionCode = 505L,
                installedAt = 9_999L,
            )
        assertFalse(afterExternal.isUpdateAvailable, "rolling external install must clear isUpdateAvailable first")

        val batchWithPreAndOldStable =
            admit(
                listOf(
                    release(id = 102L, tag = "v2.0.0-beta.1", publishedAt = "2026-06-10T00:00:00Z", isPrerelease = true),
                    release(id = 101L, tag = "v1.9.0", publishedAt = "2026-06-01T00:00:00Z", isPrerelease = false),
                ),
            )
        val externalPreInput =
            UpdateEvaluationInput(
                app =
                    sampleApp(
                        installedVersion = "v1.9.0",
                        installedVersionName = "2.0.0-beta.1",
                        includePreReleases = false,
                    ),
                binding = InstallBindingState.Unbound,
                systemVersionCode = 200L,
                systemVersionName = "2.0.0-beta.1",
                canReadInstalledFile = false,
            )
        val narrowed = ScopeNarrower.narrow(batchWithPreAndOldStable, externalPreInput, apkMatcher)
        assertEquals("v2.0.0-beta.1", narrowed.installedAnchor?.tagName)
        assertTrue(narrowed.installedIsPreRelease)
        val decision = assertIs<ArbiterDecision.Final>(UpdateArbiter.decide(narrowed, externalPreInput))
        assertEquals(UpdateAvailability.UpToDate, decision.result.availability)
        assertEquals(UpdateAdvisory.DOWNGRADE_REQUIRED, decision.result.advisory)
        assertEquals("v2.0.0-beta.1", decision.adoptedInstalledTag)
    }

    @Test
    fun diagnostic_recorder_wakes_immediately_after_idle_and_flushes_full_queue_without_deadlock() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val sink = InMemorySink()
                val recorder = DiagnosticRecorder(sink, scope)
                repeat(100) { idx ->
                    recorder.report(
                        DbMigrationOutcome(
                            outcome = "ok",
                            severity = DiagnosticSeverity.INFO,
                            migrationKind = "upgrade",
                            targetVersion = 27,
                            sourceVersion = 26,
                            backupAvailable = true,
                            operationId = "burst-$idx",
                        ),
                    )
                }
                withTimeout(5_000L) { recorder.flush() }
                assertTrue(recorder.query(DiagnosticFilter(), limit = 100).records.isNotEmpty())

                recorder.report(
                    DbMigrationOutcome(
                        outcome = "ok",
                        severity = DiagnosticSeverity.WARN,
                        migrationKind = "upgrade",
                        targetVersion = 27,
                        sourceVersion = 26,
                        backupAvailable = true,
                        operationId = "after-idle",
                    ),
                )
                withTimeout(5_000L) { recorder.flush() }
                val afterIdle = recorder.query(DiagnosticFilter(operationId = "after-idle"))
                assertNotNull(afterIdle.records.singleOrNull())
            } finally {
                scope.cancel()
            }
            Unit
        }

    private fun admit(releases: List<RawReleaseEntry>): ObservationBatch =
        requireNotNull(
            IngressGate.admit(
                RawWindowInput(
                    batchId = "round2-batch",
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
        isPrerelease: Boolean = false,
        assets: List<RawAssetEntry> =
            listOf(asset(id = id * 10L, name = "app-$tag.apk", size = 10_000L, digest = null, updatedAt = publishedAt)),
    ): RawReleaseEntry =
        RawReleaseEntry(
            id = id,
            tagName = tag,
            publishedAt = publishedAt,
            isPrerelease = isPrerelease,
            assets = assets,
        )

    private fun asset(
        id: Long,
        name: String,
        size: Long?,
        digest: String?,
        updatedAt: String? = null,
    ): RawAssetEntry =
        RawAssetEntry(
            id = id,
            name = name,
            downloadUrl = "https://example.invalid/$name",
            downloadSize = size,
            downloadDigest = digest,
            updatedAt = updatedAt,
        )

    @Suppress("LongParameterList")
    private fun sampleApp(
        installedVersion: String,
        installedVersionName: String? = installedVersion,
        installedAssetName: String? = null,
        installedReleasePublishedAt: String? = null,
        latestVersion: String? = null,
        isUpdateAvailable: Boolean = false,
        includePreReleases: Boolean = false,
        detectAssetRebuildsInRelease: Boolean = true,
        updateReason: UpdateReason? = null,
    ): InstalledApp =
        InstalledApp(
            packageName = "com.example.round2",
            repoId = 1L,
            repoName = "repo",
            repoOwner = "owner",
            repoOwnerAvatarUrl = "",
            repoDescription = null,
            primaryLanguage = null,
            repoUrl = "https://github.com/owner/repo",
            installedVersion = installedVersion,
            installedAssetName = installedAssetName,
            installedAssetUrl = null,
            latestVersion = latestVersion,
            latestAssetName = null,
            latestAssetUrl = null,
            latestAssetSize = null,
            appName = "Round2App",
            installSource = InstallSource.MANUAL,
            installedAt = 1L,
            lastCheckedAt = 1L,
            lastUpdatedAt = 1L,
            isUpdateAvailable = isUpdateAvailable,
            signingFingerprint = null,
            systemArchitecture = "AARCH64",
            fileExtension = "apk",
            installedVersionName = installedVersionName,
            installedVersionCode = 100L,
            installedReleasePublishedAt = installedReleasePublishedAt,
            includePreReleases = includePreReleases,
            detectAssetRebuildsInRelease = detectAssetRebuildsInRelease,
            updateReason = updateReason,
        )

    private class InMemorySink : DiagnosticSink {
        private val sb = StringBuilder()

        override suspend fun append(
            record: String,
            maxBytes: Long,
        ) {
            sb.append(record).append('\n')
        }

        override suspend fun read(): String = sb.toString()

        override suspend fun usedBytes(): Long = sb.length.toLong()

        override suspend fun trim(maxBytes: Long) = Unit

        override suspend fun clear() {
            sb.clear()
        }
    }
}

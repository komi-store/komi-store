package zed.rainxch.details.presentation.components

import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.model.account.github.GithubRelease
import zed.rainxch.core.domain.model.installation.InstallSource
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.update.UpdateReason
import zed.rainxch.details.presentation.DetailsState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SmartInstallButtonStateTest {
    @Test
    fun matching_live_primary_asset_digest_suppresses_stale_same_tag_update_affordance() {
        val asset = asset(id = 100L, digest = DIGEST_A)
        val state =
            DetailsState(
                installedApp =
                    installedApp(
                        installedReleaseId = 50L,
                        installedAssetId = 100L,
                        installedAssetDigest = DIGEST_A,
                        latestVersion = "v1.0.0",
                        isUpdateAvailable = true,
                    ),
                selectedRelease = release(id = 50L, tag = "v1.0.0", assets = listOf(asset)),
                primaryAsset = asset,
            )

        val cta = resolveSmartInstallCtaState(state, asset)

        assertTrue(cta.isSameVersionInstalled)
        assertFalse(cta.showUpdateAffordance)
    }

    @Test
    fun contradicting_live_primary_asset_digest_shows_update_affordance_immediately() {
        val asset = asset(id = 100L, digest = DIGEST_B)
        val state =
            DetailsState(
                installedApp =
                    installedApp(
                        installedReleaseId = 50L,
                        installedAssetId = 100L,
                        installedAssetDigest = DIGEST_A,
                        latestVersion = "v1.0.0",
                        isUpdateAvailable = false,
                    ),
                selectedRelease = release(id = 50L, tag = "v1.0.0", assets = listOf(asset)),
                primaryAsset = asset,
            )

        val cta = resolveSmartInstallCtaState(state, asset)

        assertFalse(cta.isSameVersionInstalled)
        assertTrue(cta.showUpdateAffordance)
    }

    @Test
    fun same_release_advanced_asset_id_shows_update_while_regressed_asset_id_stays_installed() {
        val newerAsset = asset(id = 200L, digest = null)
        val installed =
            installedApp(
                installedReleaseId = 50L,
                installedAssetId = 150L,
                installedAssetDigest = null,
                latestVersion = "v1.0.0",
                isUpdateAvailable = false,
            )
        val advancedCta =
            resolveSmartInstallCtaState(
                DetailsState(
                    installedApp = installed,
                    selectedRelease = release(id = 50L, tag = "v1.0.0", assets = listOf(newerAsset)),
                    primaryAsset = newerAsset,
                ),
                newerAsset,
            )
        assertFalse(advancedCta.isSameVersionInstalled)
        assertTrue(advancedCta.showUpdateAffordance)

        val staleAsset = asset(id = 120L, digest = null)
        val regressedCta =
            resolveSmartInstallCtaState(
                DetailsState(
                    installedApp = installed.copy(isUpdateAvailable = true),
                    selectedRelease = release(id = 50L, tag = "v1.0.0", assets = listOf(staleAsset)),
                    primaryAsset = staleAsset,
                ),
                staleAsset,
            )
        assertTrue(regressedCta.isSameVersionInstalled)
        assertFalse(regressedCta.showUpdateAffordance)
    }

    @Test
    fun detect_rebuilds_disabled_or_skipped_tag_suppresses_live_same_tag_rebuild() {
        val asset = asset(id = 200L, digest = DIGEST_B)
        val baseInstalled =
            installedApp(
                installedReleaseId = 50L,
                installedAssetId = 100L,
                installedAssetDigest = DIGEST_A,
                latestVersion = "v1.0.0",
                isUpdateAvailable = false,
            )

        val disabledCta =
            resolveSmartInstallCtaState(
                DetailsState(
                    installedApp = baseInstalled.copy(detectAssetRebuildsInRelease = false),
                    selectedRelease = release(id = 50L, tag = "v1.0.0", assets = listOf(asset)),
                    primaryAsset = asset,
                ),
                asset,
            )
        assertTrue(disabledCta.isSameVersionInstalled)
        assertFalse(disabledCta.showUpdateAffordance)

        val skippedCta =
            resolveSmartInstallCtaState(
                DetailsState(
                    installedApp = baseInstalled.copy(skippedReleaseTag = "v1.0.0"),
                    selectedRelease = release(id = 50L, tag = "v1.0.0", assets = listOf(asset)),
                    primaryAsset = asset,
                ),
                asset,
            )
        assertTrue(skippedCta.isSameVersionInstalled)
        assertFalse(skippedCta.showUpdateAffordance)
    }

    @Test
    fun unbound_row_preserves_stored_same_tag_update_affordance() {
        val asset = asset(id = 200L, digest = DIGEST_B)
        val state =
            DetailsState(
                installedApp =
                    installedApp(
                        installedReleaseId = null,
                        installedAssetId = null,
                        installedAssetDigest = null,
                        latestVersion = "v1.0.0",
                        isUpdateAvailable = true,
                    ),
                selectedRelease = release(id = 50L, tag = "v1.0.0", assets = listOf(asset)),
                primaryAsset = asset,
            )

        val cta = resolveSmartInstallCtaState(state, asset)

        assertFalse(cta.isSameVersionInstalled)
        assertTrue(cta.showUpdateAffordance)
    }

    @Test
    fun equivalent_variant_and_trailing_zero_tags_mark_same_version_installed() {
        val a = asset(id = 10L, digest = null)
        val flavorState =
            DetailsState(
                installedApp =
                    installedApp(
                        installedReleaseId = null,
                        installedAssetId = null,
                        installedAssetDigest = null,
                        latestVersion = "1.8.6",
                        isUpdateAvailable = false,
                    ).copy(installedVersion = "1.8.6-f"),
                selectedRelease = release(id = 10L, tag = "1.8.6", assets = listOf(a)),
                primaryAsset = a,
            )
        assertTrue(resolveSmartInstallCtaState(flavorState, a).isSameVersionInstalled)

        val zeroState =
            flavorState.copy(
                installedApp = flavorState.installedApp?.copy(installedVersion = "0.5", latestVersion = "0.5.0"),
                selectedRelease = release(id = 11L, tag = "0.5.0", assets = listOf(a)),
            )
        assertTrue(resolveSmartInstallCtaState(zeroState, a).isSameVersionInstalled)
    }

    @Test
    fun distinct_commit_hashes_and_smarttube_stable_suffix_are_never_same_version() {
        val a = asset(id = 20L, digest = null)
        val hashState =
            DetailsState(
                installedApp =
                    installedApp(
                        installedReleaseId = null,
                        installedAssetId = null,
                        installedAssetDigest = null,
                        latestVersion = "0.1.3-12-g9988776",
                        isUpdateAvailable = true,
                    ).copy(installedVersion = "0.1.3-12-g22f241b"),
                selectedRelease = release(id = 20L, tag = "0.1.3-12-g9988776", assets = listOf(a)),
                primaryAsset = a,
            )
        assertFalse(resolveSmartInstallCtaState(hashState, a).isSameVersionInstalled)

        val smartTubeState =
            hashState.copy(
                installedApp =
                    hashState.installedApp?.copy(
                        installedVersion = "32.56",
                        latestVersion = "32.56s",
                        isUpdateAvailable = true,
                    ),
                selectedRelease = release(id = 21L, tag = "32.56s", assets = listOf(a)),
            )
        assertFalse(resolveSmartInstallCtaState(smartTubeState, a).isSameVersionInstalled)

        val disabledCheck =
            hashState.copy(
                installedApp = hashState.installedApp?.copy(updateCheckEnabled = false),
            )
        assertFalse(resolveSmartInstallCtaState(disabledCheck, a).showUpdateAffordance)
        assertEquals(null, headerStatusOf(disabledCheck.installedApp, showAppSwitcher = true))
    }

    @Test
    fun a_release_newer_than_the_waiting_file_is_shown_as_an_update() {
        val asset = asset(id = 300L, digest = DIGEST_B)
        val waiting =
            installedApp(
                installedReleaseId = 50L,
                installedAssetId = 100L,
                installedAssetDigest = DIGEST_A,
                latestVersion = "v1.1.0",
                isUpdateAvailable = true,
            ).copy(isPendingInstall = true, pendingInstallVersion = "v1.1.0", pendingInstallAssetName = "app.apk")
        assertEquals(HeaderStatus.Pending, headerStatusOf(waiting, showAppSwitcher = false))

        val newerOnOffer = waiting.copy(latestVersion = "v1.2.0")
        val state =
            DetailsState(
                installedApp = newerOnOffer,
                selectedRelease = release(id = 52L, tag = "v1.2.0", assets = listOf(asset)),
                primaryAsset = asset,
            )
        assertEquals(HeaderStatus.Update, headerStatusOf(newerOnOffer, showAppSwitcher = false))
        assertTrue(resolveSmartInstallCtaState(state, asset).showUpdateAffordance)
    }

    @Test
    fun rolling_tag_update_is_not_labeled_as_rebuilt_same_version() {
        val asset = asset(id = 200L, digest = DIGEST_B)
        val rollingState =
            DetailsState(
                installedApp =
                    installedApp(
                        installedReleaseId = 50L,
                        installedAssetId = 100L,
                        installedAssetDigest = DIGEST_A,
                        latestVersion = "nightly",
                        isUpdateAvailable = true,
                    ).copy(
                        installedVersion = "nightly",
                        detectAssetRebuildsInRelease = true,
                        updateReason = UpdateReason.SAME_VERSION_REPUBLISHED,
                    ),
                selectedRelease = release(id = 50L, tag = "nightly", assets = listOf(asset)),
                primaryAsset = asset,
            )

        val rollingCta = resolveSmartInstallCtaState(rollingState, asset)
        assertFalse(rollingCta.isSameVersionInstalled)
        assertTrue(rollingCta.showUpdateAffordance)
        assertFalse(rollingCta.isRebuiltUpdate)

        val fixedState =
            DetailsState(
                installedApp =
                    installedApp(
                        installedReleaseId = 50L,
                        installedAssetId = 100L,
                        installedAssetDigest = DIGEST_A,
                        latestVersion = "v1.0.0",
                        isUpdateAvailable = false,
                    ).copy(detectAssetRebuildsInRelease = true),
                selectedRelease = release(id = 50L, tag = "v1.0.0", assets = listOf(asset)),
                primaryAsset = asset,
            )

        val fixedCta = resolveSmartInstallCtaState(fixedState, asset)
        assertFalse(fixedCta.isSameVersionInstalled)
        assertTrue(fixedCta.showUpdateAffordance)
        assertTrue(fixedCta.isRebuiltUpdate)
    }

    @Test
    fun a_stable_after_its_own_nightly_is_an_update_and_not_a_rebuild() {
        val asset = asset(id = 200L, digest = DIGEST_B)
        val offered =
            DetailsState(
                installedApp =
                    installedApp(
                        installedReleaseId = 50L,
                        installedAssetId = 100L,
                        installedAssetDigest = DIGEST_A,
                        latestVersion = "2.7.1",
                        isUpdateAvailable = true,
                    ).copy(
                        installedVersion = "nightly-2.7.1",
                        latestAssetId = 200L,
                        latestAssetDigest = DIGEST_B,
                        updateReason = UpdateReason.VERSION_ADVANCED,
                    ),
                selectedRelease = release(id = 60L, tag = "2.7.1", assets = listOf(asset)),
                primaryAsset = asset,
            )

        val cta = resolveSmartInstallCtaState(offered, asset)
        assertFalse(cta.isSameVersionInstalled)
        assertTrue(cta.showUpdateAffordance)
        assertFalse(cta.isRebuiltUpdate)
    }

    @Test
    fun other_variant_of_installed_version_is_a_normal_install() {
        listOf("mihon-v0.21.3-foss.apk", "mihon-universal-v0.21.3.apk").forEach { pickedName ->
            val picked = asset(id = 101L, digest = DIGEST_B, name = pickedName)

            val cta = resolveSmartInstallCtaState(mihonState(picked, isUpdateAvailable = false), picked)

            assertTrue(cta.isOtherVariant, pickedName)
            assertFalse(cta.isSameVersionInstalled, pickedName)
            assertFalse(cta.showUpdateAffordance, pickedName)
            assertFalse(cta.isRebuiltUpdate, pickedName)
        }
    }

    @Test
    fun rebuild_notice_of_installed_file_does_not_move_to_other_variant() {
        val picked = asset(id = 101L, digest = DIGEST_B, name = "mihon-universal-v0.21.3.apk")

        val cta = resolveSmartInstallCtaState(mihonState(picked, isUpdateAvailable = true), picked)

        assertTrue(cta.isOtherVariant)
        assertFalse(cta.showUpdateAffordance)
    }

    @Test
    fun rebuild_of_installed_file_is_an_update() {
        val rebuilt = asset(id = 101L, digest = DIGEST_B, name = MIHON_ARM64)

        val cta = resolveSmartInstallCtaState(mihonState(rebuilt, isUpdateAvailable = false), rebuilt)

        assertFalse(cta.isOtherVariant)
        assertTrue(cta.showUpdateAffordance)
        assertTrue(cta.isRebuiltUpdate)
    }

    @Test
    fun rebuild_with_new_commit_hash_in_its_name_is_an_update() {
        val rebuilt = asset(id = 101L, digest = DIGEST_B, name = "mihon-release-b2c3d4e.apk")
        val state =
            DetailsState(
                installedApp = mihonApp(isUpdateAvailable = false).copy(installedAssetName = "mihon-release-a1b2c3d.apk"),
                selectedRelease = release(id = 50L, tag = "v0.21.3", assets = listOf(rebuilt)),
                primaryAsset = rebuilt,
            )

        val cta = resolveSmartInstallCtaState(state, rebuilt)

        assertFalse(cta.isOtherVariant)
        assertTrue(cta.isRebuiltUpdate)
    }

    private fun mihonState(
        picked: GithubAsset,
        isUpdateAvailable: Boolean,
    ): DetailsState {
        val installedFile = asset(id = 100L, digest = DIGEST_A, name = MIHON_ARM64)
        return DetailsState(
            installedApp = mihonApp(isUpdateAvailable),
            selectedRelease =
                release(
                    id = 50L,
                    tag = "v0.21.3",
                    assets = listOf(installedFile, picked).distinctBy { it.name },
                ),
            primaryAsset = picked,
        )
    }

    private fun mihonApp(isUpdateAvailable: Boolean): InstalledApp =
        installedApp(
            installedReleaseId = 50L,
            installedAssetId = 100L,
            installedAssetDigest = DIGEST_A,
            latestVersion = "v0.21.3",
            isUpdateAvailable = isUpdateAvailable,
        ).copy(installedVersion = "v0.21.3", installedAssetName = MIHON_ARM64)

    private fun asset(
        id: Long,
        digest: String?,
        name: String = "app.apk",
    ): GithubAsset =
        GithubAsset(
            id = id,
            name = name,
            contentType = "application/vnd.android.package-archive",
            size = 2_048L,
            downloadUrl = "https://github.com/acme/app/releases/download/v1.0.0/$name",
            digest = digest,
        )

    private fun release(
        id: Long,
        tag: String,
        assets: List<GithubAsset>,
    ): GithubRelease =
        GithubRelease(
            id = id,
            tagName = tag,
            name = tag,
            publishedAt = "2026-10-01T00:00:00Z",
            description = null,
            assets = assets,
            tarballUrl = "",
            zipballUrl = "",
            htmlUrl = "",
        )

    @Suppress("LongParameterList")
    private fun installedApp(
        installedReleaseId: Long?,
        installedAssetId: Long?,
        installedAssetDigest: String?,
        latestVersion: String?,
        isUpdateAvailable: Boolean,
    ): InstalledApp =
        InstalledApp(
            packageName = "com.acme.app",
            repoId = 1L,
            repoName = "app",
            repoOwner = "acme",
            repoOwnerAvatarUrl = "",
            repoDescription = null,
            primaryLanguage = null,
            repoUrl = "https://github.com/acme/app",
            installedVersion = "v1.0.0",
            installedAssetName = "app.apk",
            installedAssetUrl = null,
            latestVersion = latestVersion,
            latestAssetName = "app.apk",
            latestAssetUrl = null,
            latestAssetSize = 2_048L,
            appName = "Acme App",
            installSource = InstallSource.THIS_APP,
            installedAt = 1_000L,
            lastCheckedAt = 2_000L,
            lastUpdatedAt = 1_000L,
            isUpdateAvailable = isUpdateAvailable,
            signingFingerprint = null,
            systemArchitecture = "AARCH64",
            fileExtension = "apk",
            installedReleaseId = installedReleaseId,
            installedAssetId = installedAssetId,
            installedAssetDigest = installedAssetDigest,
        )

    private companion object {
        const val MIHON_ARM64 = "mihon-arm64-v8a-v0.21.3.apk"
        const val DIGEST_A = "sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        const val DIGEST_B = "sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
    }
}

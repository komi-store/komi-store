package zed.rainxch.details.domain.util

import zed.rainxch.core.domain.model.account.github.GithubRelease
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class VersionHelperDowngradeTest {
    private var nextReleaseId = 0L

    private fun release(
        tag: String,
        publishedAt: String,
    ): GithubRelease =
        GithubRelease(
            id = nextReleaseId++,
            tagName = tag,
            name = tag,
            publishedAt = publishedAt,
            description = null,
            assets = emptyList(),
            tarballUrl = "",
            zipballUrl = "",
            htmlUrl = "",
        )

    private val releasesNewestFirst =
        listOf(
            release("2.0.2", "2026-09-13T13:12:13Z"),
            release("2.0.1", "2026-08-24T03:05:31Z"),
            release("v2.0.0", "2026-08-04T08:17:55Z"),
            release("Alpha4.7.4", "2025-04-10T14:04:48Z"),
        )

    @Test
    fun stable_is_not_a_downgrade_when_the_nightly_release_is_gone() {
        assertFalse(
            VersionHelper.isDowngradeVersion(
                candidate = "2.0.2",
                current = "nightly",
                allReleases = releasesNewestFirst,
            ),
        )
    }

    @Test
    fun installing_a_nightly_over_a_stable_is_not_a_downgrade() {
        assertFalse(
            VersionHelper.isDowngradeVersion(
                candidate = "nightly",
                current = "2.0.2",
                allReleases = releasesNewestFirst,
            ),
        )
    }

    @Test
    fun a_live_rolling_tag_still_proves_the_stable_release_older() {
        val withRolling =
            listOf(
                release("nightly", "2026-09-15T02:00:00Z"),
                release("2.0.2", "2026-09-13T13:12:13Z"),
                release("2.0.1", "2026-08-24T03:05:31Z"),
            )
        assertTrue(
            VersionHelper.isDowngradeVersion(
                candidate = "2.0.2",
                current = "nightly",
                allReleases = withRolling,
            ),
        )
    }

    @Test
    fun picking_an_older_legacy_alpha_is_still_a_downgrade() {
        assertTrue(
            VersionHelper.isDowngradeVersion(
                candidate = "Alpha4.7.4",
                current = "2.0.2",
                allReleases = releasesNewestFirst,
            ),
        )
    }

    @Test
    fun upgrading_from_legacy_alpha_to_the_newest_stable_is_allowed() {
        assertFalse(
            VersionHelper.isDowngradeVersion(
                candidate = "2.0.2",
                current = "Alpha4.7.4",
                allReleases = releasesNewestFirst,
            ),
        )
    }

    @Test
    fun a_plain_semver_downgrade_still_blocks() {
        assertTrue(
            VersionHelper.isDowngradeVersion(
                candidate = "1.9.4",
                current = "2.0.2",
                allReleases = releasesNewestFirst,
            ),
        )
    }

    @Test
    fun unknown_tags_absent_from_the_list_do_not_block() {
        assertFalse(
            VersionHelper.isDowngradeVersion(
                candidate = "dev-5",
                current = "R2024-01",
                allReleases = releasesNewestFirst,
            ),
        )
    }

    @Test
    fun legitimate_upgrades_and_distinct_hashes_never_trigger_downgrade() {
        val mixed =
            listOf(
                release("nightly-0.1.3-1001-gbb40a7307-20261216-142454", "2026-12-16T14:24:59Z"),
                release("4.22.6-patch1", "2026-10-01T19:30:36Z"),
                release("4.22.6", "2026-10-01T10:06:50Z"),
                release("v5.3.5-nightly", "2026-12-20T00:00:00Z"),
                release("v5.3.5", "2026-12-10T00:00:00Z"),
                release("26.05", "2026-05-30T00:00:00Z"),
                release("2025.11.07", "2025-11-07T00:00:00Z"),
            )
        assertFalse(
            VersionHelper.isDowngradeVersion(
                candidate = "0.1.3-1001-gbb40a7307",
                current = "0.1.3-983-g22f241b71",
                allReleases = mixed,
            ),
        )
        assertFalse(VersionHelper.isDowngradeVersion("4.22.6-patch1", "4.22.6", mixed))
        assertFalse(VersionHelper.isDowngradeVersion("v5.3.5-nightly", "v5.3.5", mixed))
        assertFalse(VersionHelper.isDowngradeVersion("26.05", "2025.11.07", mixed))
        assertFalse(VersionHelper.isDowngradeVersion("0.1.3-12-g9988776", "0.1.3-12-g22f241b", mixed))
    }

    @Test
    fun newer_nightly_prefixed_semver_is_not_a_downgrade() {
        assertFalse(
            VersionHelper.isDowngradeVersion(
                candidate = "nightly-0.1.3-1001-gbb40a7307-20261216-142454",
                current = "0.1.3-983-g22f241b71",
                allReleases = releasesNewestFirst,
            ),
        )
    }

    @Test
    fun going_back_to_an_older_nightly_in_the_list_is_a_downgrade() {
        val nightliesNewestFirst =
            listOf(
                release("nightly-0.1.3-1001-gbb40a7307-20261216-142454", "2026-12-16T14:24:54Z"),
                release("nightly-0.1.3-983-g22f241b71-20261212-064108", "2026-12-12T06:41:08Z"),
            )
        assertTrue(
            VersionHelper.isDowngradeVersion(
                candidate = "nightly-0.1.3-983-g22f241b71-20261212-064108",
                current = "nightly-0.1.3-1001-gbb40a7307-20261216-142454",
                allReleases = nightliesNewestFirst,
            ),
        )
        assertFalse(
            VersionHelper.isDowngradeVersion(
                candidate = "nightly-0.1.3-1001-gbb40a7307-20261216-142454",
                current = "nightly-0.1.3-983-g22f241b71-20261212-064108",
                allReleases = nightliesNewestFirst,
            ),
        )
    }
}

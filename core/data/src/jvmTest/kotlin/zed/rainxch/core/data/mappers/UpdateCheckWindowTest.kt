package zed.rainxch.core.data.mappers

import zed.rainxch.core.data.local.db.entities.InstalledAppEntity
import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.model.account.github.GithubRelease
import zed.rainxch.core.domain.model.installation.InstallSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant

class UpdateCheckWindowTest {
    @Test
    fun the_window_reads_newest_first() {
        val oldest = release(id = 1L, tag = "1.0.0", publishedAt = "2026-09-01T00:00:00Z")
        val newest = release(id = 3L, tag = "3.0.0", publishedAt = "2026-10-01T00:00:00Z")
        val middle = release(id = 2L, tag = "2.0.0", publishedAt = "2026-09-15T00:00:00Z")

        val window = listOf(oldest, newest, middle).toRawUpdateCheckWindow(limit = 50)

        assertEquals(listOf(newest.id, middle.id, oldest.id), window.map { it.id })
    }

    @Test
    fun raw_window_preserves_pre_releases_for_downstream_scope_narrowing() {
        val stable = release(id = 1L, tag = "1.0.0", publishedAt = "2026-09-01T00:00:00Z")
        val beta =
            release(
                id = 2L,
                tag = "2.0.0-beta1",
                publishedAt = "2026-10-01T00:00:00Z",
                isPrerelease = true,
            )

        val window = listOf(beta, stable).toRawUpdateCheckWindow(limit = 50)

        assertEquals(listOf(beta.id, stable.id), window.map { it.id })
    }

    @Test
    fun the_limit_keeps_the_newest_entries() {
        val releases =
            (1..5).map { index ->
                release(
                    id = index.toLong(),
                    tag = "$index.0.0",
                    publishedAt = "2026-09-0${index}T00:00:00Z",
                )
            }

        val window = releases.toRawUpdateCheckWindow(limit = 2)

        assertEquals(listOf(5L, 4L), window.map { it.id })
    }

    @Test
    fun an_empty_list_stays_empty() {
        assertTrue(emptyList<GithubRelease>().toRawUpdateCheckWindow(limit = 50).isEmpty())
    }

    @Test
    fun a_copy_that_ends_before_the_stored_latest_is_older() {
        val copy = listOf(release(id = 211L, tag = "2.11.0", publishedAt = WEEKS_AGO, assets = listOf(asset(id = 2110L))))

        assertTrue(copy.predatesStoredLatest(storedApp(), NOW))
    }

    @Test
    fun a_copy_with_the_stored_release_and_its_file_is_current() {
        val copy =
            listOf(
                release(id = 211L, tag = "2.11.0", publishedAt = WEEKS_AGO, assets = listOf(asset(id = 2110L))),
                release(id = 212L, tag = "2.12.0", publishedAt = MINUTES_AGO, assets = listOf(asset(id = 2120L))),
            )

        assertFalse(copy.predatesStoredLatest(storedApp(), NOW))
    }

    @Test
    fun a_stored_beta_that_is_in_the_unfiltered_copy_is_current() {
        val app = storedApp().copy(latestVersion = "2.12.0-beta1", includePreReleases = false)
        val copy =
            listOf(
                release(
                    id = 212L,
                    tag = "2.12.0-beta1",
                    publishedAt = MINUTES_AGO,
                    isPrerelease = true,
                    assets = listOf(asset(id = 2120L)),
                ),
                release(id = 211L, tag = "2.11.0", publishedAt = WEEKS_AGO, assets = listOf(asset(id = 2110L))),
            )

        assertFalse(copy.predatesStoredLatest(app, NOW))
    }

    @Test
    fun an_older_version_published_after_the_stored_latest_makes_the_copy_current() {
        val app = storedApp().copy(latestReleasePublishedAt = HOURS_AGO)
        val copy = listOf(release(id = 213L, tag = "2.11.1", publishedAt = MINUTES_AGO, assets = listOf(asset(id = 2130L))))

        assertFalse(copy.predatesStoredLatest(app, NOW))
    }

    @Test
    fun a_stored_release_over_a_day_old_that_is_missing_counts_as_removed() {
        val app = storedApp().copy(latestReleasePublishedAt = OVER_A_DAY_AGO)
        val copy = listOf(release(id = 211L, tag = "2.11.0", publishedAt = WEEKS_AGO, assets = listOf(asset(id = 2110L))))

        assertFalse(copy.predatesStoredLatest(app, NOW))
    }

    @Test
    fun a_copy_taken_before_the_stored_file_was_uploaded_is_older() {
        val copy = listOf(release(id = 212L, tag = "2.12.0", publishedAt = MINUTES_AGO))

        assertTrue(copy.predatesStoredLatest(storedApp(), NOW))
    }

    @Test
    fun a_replaced_file_with_the_same_name_is_current() {
        val copy = listOf(release(id = 212L, tag = "2.12.0", publishedAt = MINUTES_AGO, assets = listOf(asset(id = 2121L))))

        assertFalse(copy.predatesStoredLatest(storedApp(), NOW))
    }

    // A download that moved to 2.12.1 wrote its version and file name but left the release id of
    // the last check, so the file belongs to another release than the id.
    @Test
    fun a_file_name_from_another_release_is_not_missed_in_the_stored_one() {
        val app = storedApp().copy(latestVersion = "2.12.1", latestAssetName = "app-2.12.1.apk")
        val copy = listOf(release(id = 212L, tag = "2.12.0", publishedAt = MINUTES_AGO, assets = listOf(asset(id = 2120L))))

        assertFalse(copy.predatesStoredLatest(app, NOW))
    }

    @Test
    fun an_older_build_under_the_same_rolling_tag_is_older() {
        val app = storedApp().copy(latestVersion = "nightly")
        val copy = listOf(release(id = 211L, tag = "nightly", publishedAt = OVER_A_DAY_AGO, assets = listOf(asset(id = 2110L))))

        assertTrue(copy.predatesStoredLatest(app, NOW))
    }

    @Test
    fun a_forgejo_list_is_never_a_copy() {
        val app = storedApp().copy(sourceHost = "codeberg.org")
        val copy = listOf(release(id = 211L, tag = "2.11.0", publishedAt = WEEKS_AGO, assets = listOf(asset(id = 2110L))))

        assertFalse(copy.predatesStoredLatest(app, NOW))
    }

    @Test
    fun nothing_to_compare_is_not_older() {
        val undated = storedApp().copy(latestReleasePublishedAt = null)
        val copy = listOf(release(id = 211L, tag = "2.11.0", publishedAt = WEEKS_AGO, assets = listOf(asset(id = 2110L))))

        assertFalse(copy.predatesStoredLatest(undated, NOW))
        assertFalse(emptyList<GithubRelease>().predatesStoredLatest(storedApp(), NOW))
    }

    private fun storedApp(): InstalledAppEntity =
        InstalledAppEntity(
            packageName = "com.example.app",
            repoId = 42L,
            repoName = "repo",
            repoOwner = "owner",
            repoOwnerAvatarUrl = "",
            repoDescription = null,
            primaryLanguage = null,
            repoUrl = "https://example.test/owner/repo",
            installedVersion = "2.10.0",
            installedAssetName = null,
            installedAssetUrl = null,
            latestVersion = "2.12.0",
            latestAssetName = "app.apk",
            latestAssetUrl = "https://example.test/app.apk",
            latestAssetSize = 1024L,
            latestReleaseId = 212L,
            latestAssetId = 2120L,
            appName = "App",
            installSource = InstallSource.THIS_APP,
            signingFingerprint = null,
            installedAt = 0L,
            lastCheckedAt = 0L,
            lastUpdatedAt = 0L,
            isUpdateAvailable = true,
            systemArchitecture = "AARCH64",
            fileExtension = "apk",
            latestReleasePublishedAt = MINUTES_AGO,
        )

    private fun asset(id: Long): GithubAsset =
        GithubAsset(
            id = id,
            name = "app.apk",
            contentType = "application/vnd.android.package-archive",
            size = 1024L,
            downloadUrl = "https://example.test/app.apk",
        )

    private fun release(
        id: Long,
        tag: String,
        publishedAt: String,
        isPrerelease: Boolean = false,
        assets: List<GithubAsset> = emptyList(),
    ): GithubRelease =
        GithubRelease(
            id = id,
            tagName = tag,
            name = tag,
            publishedAt = publishedAt,
            description = null,
            assets = assets,
            tarballUrl = "",
            zipballUrl = "",
            htmlUrl = "",
            isPrerelease = isPrerelease,
        )

    private companion object {
        val NOW = Instant.parse("2026-10-02T12:00:00Z")
        const val MINUTES_AGO = "2026-10-02T11:50:00Z"
        const val HOURS_AGO = "2026-10-02T07:00:00Z"
        const val OVER_A_DAY_AGO = "2026-10-01T11:00:00Z"
        const val WEEKS_AGO = "2026-09-12T12:00:00Z"
    }
}

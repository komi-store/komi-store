package zed.rainxch.feed.domain.util

import zed.rainxch.core.domain.model.installation.InstallSource
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.repository.FavoriteRepo
import zed.rainxch.core.domain.model.repository.SeenRepo
import zed.rainxch.core.domain.model.repository.StarredRepository
import kotlin.test.Test
import kotlin.test.assertEquals

class FeedTasteReaderTest {
    @Test
    fun known_apps_become_interests_once_and_are_never_offered() {
        val taste =
            FeedTasteReader.read(
                installed = listOf(installed(1), installed(2, isPending = true, installedVersion = "")),
                favourites = listOf(favourite(1), favourite(3)),
                starred = listOf(starred(3), starred(4)),
                seen = listOf(seen(4), seen(5)),
                hiddenIds = setOf(6),
            )

        assertEquals(mapOf(1L to 1.0, 3L to 1.0, 4L to 1.0, 5L to 0.5), taste.interests.associate { it.repoId to it.weight })
        assertEquals(setOf(1L, 2L, 3L, 4L, 5L, 6L, KOMI_STORE), taste.knownIds)
    }

    @Test
    fun komi_store_and_hidden_apps_say_nothing_about_taste() {
        val taste =
            FeedTasteReader.read(
                installed = listOf(installed(KOMI_STORE), installed(1)),
                favourites = emptyList(),
                starred = emptyList(),
                seen = emptyList(),
                hiddenIds = setOf(1),
            )

        assertEquals(emptyList(), taste.interests)
    }

    @Test
    fun only_the_latest_stars_and_opened_apps_count() {
        val taste =
            FeedTasteReader.read(
                installed = emptyList(),
                favourites = emptyList(),
                starred = (1L..150L).map { starred(it, starredAt = it) },
                seen = (201L..250L).map { seen(it, seenAt = it) },
                hiddenIds = emptySet(),
            )

        assertEquals((51L..150L).toSet() + (231L..250L), taste.interests.map { it.repoId }.toSet())
        assertEquals(200 + 1, taste.knownIds.size)
    }

    private fun installed(
        id: Long,
        isPending: Boolean = false,
        installedVersion: String = "1",
    ) = InstalledApp(
        packageName = "app.$id",
        repoId = id,
        repoName = "app$id",
        repoOwner = "owner",
        repoOwnerAvatarUrl = "",
        repoDescription = null,
        primaryLanguage = null,
        repoUrl = "",
        installedVersion = installedVersion,
        installedAssetName = null,
        installedAssetUrl = null,
        latestVersion = null,
        latestAssetName = null,
        latestAssetUrl = null,
        latestAssetSize = null,
        appName = "app$id",
        installSource = InstallSource.THIS_APP,
        installedAt = 0,
        lastCheckedAt = 0,
        lastUpdatedAt = 0,
        isUpdateAvailable = false,
        signingFingerprint = null,
        systemArchitecture = "arm64",
        fileExtension = "apk",
        isPendingInstall = isPending,
    )

    private fun favourite(id: Long) =
        FavoriteRepo(
            repoId = id,
            repoName = "app$id",
            repoOwner = "owner",
            repoOwnerAvatarUrl = "",
            repoDescription = null,
            primaryLanguage = null,
            repoUrl = "",
            latestVersion = null,
            latestReleaseUrl = null,
            addedAt = 0,
            lastSyncedAt = 0,
        )

    private fun starred(
        id: Long,
        starredAt: Long? = null,
    ) = StarredRepository(
        repoId = id,
        repoName = "app$id",
        repoOwner = "owner",
        repoOwnerAvatarUrl = "",
        repoDescription = null,
        primaryLanguage = null,
        repoUrl = "",
        stargazersCount = 0,
        forksCount = 0,
        openIssuesCount = 0,
        latestVersion = null,
        latestReleaseUrl = null,
        starredAt = starredAt,
        addedAt = 0,
        lastSyncedAt = 0,
    )

    private fun seen(
        id: Long,
        seenAt: Long = 0,
    ) = SeenRepo(
        repoId = id,
        repoName = "app$id",
        repoOwner = "owner",
        repoOwnerAvatarUrl = "",
        repoDescription = null,
        primaryLanguage = null,
        repoUrl = "",
        seenAt = seenAt,
    )

    private companion object {
        const val KOMI_STORE = 1101281251L
    }
}

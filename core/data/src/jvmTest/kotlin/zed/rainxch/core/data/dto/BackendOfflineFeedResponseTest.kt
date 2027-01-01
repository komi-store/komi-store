package zed.rainxch.core.data.dto

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import zed.rainxch.core.data.mappers.toSummary
import zed.rainxch.core.domain.model.repository.DiscoveryPlatform
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class BackendOfflineFeedResponseTest {
    private val json = Json { ignoreUnknownKeys = true }

    // Cut from cached-data/feed/android.json in komi-store-backend-data, 2026-12-29.
    private val repository =
        """
        {
          "id": 798049841,
          "name": "Kazumi",
          "fullName": "Predidit/Kazumi",
          "owner": { "login": "Predidit", "avatarUrl": "https://avatars.githubusercontent.com/u/34627277?v=4" },
          "description": null,
          "defaultBranch": "main",
          "htmlUrl": "https://github.com/Predidit/Kazumi",
          "stargazersCount": 47204,
          "forksCount": 1639,
          "openIssuesCount": 722,
          "licenseSpdxId": "GPL-3.0",
          "licenseName": "GNU General Public License v3.0",
          "license": { "spdxId": "GPL-3.0", "name": "GNU General Public License v3.0" },
          "language": "Dart",
          "topics": ["android", "flutter"],
          "topicCodes": ["video"],
          "releasesUrl": "https://github.com/Predidit/Kazumi/releases",
          "updatedAt": "2026-12-19 02:37:37+00",
          "createdAt": "2024-05-09 01:56:22+00",
          "pushedAt": "2026-12-28 12:24:49+00",
          "latestReleaseDate": "2026-12-28 12:51:57+00",
          "latestReleaseTag": "2.5.2",
          "releaseRecency": null,
          "releaseRecencyText": null,
          "downloadCount": 8447098,
          "dailyStars": 80,
          "trendingScore": null,
          "popularityScore": 25294.0,
          "hasInstallersAndroid": true,
          "hasInstallersWindows": false,
          "hasInstallersMacos": true,
          "hasInstallersLinux": true,
          "platformReleases": { "android": { "tag": "2.5.2", "publishedAt": "2026-12-28T12:51:57Z" } },
          "source_host": null,
          "available_on": [],
          "rating": null
        }
        """.trimIndent()

    @Test
    fun the_apps_come_from_the_repositories_field() {
        val file =
            """
            {
              "category": "feed",
              "platform": "android",
              "lastUpdated": "2026-12-29T07:04:18.258109+00:00",
              "rotation": "2026-12-29",
              "totalCount": 1,
              "repositories": [$repository]
            }
            """.trimIndent()

        val response = json.decodeFromString<BackendOfflineFeedResponse>(file)
        val repo = response.repositories.single().toSummary(DiscoveryPlatform.Android)

        assertEquals("2026-12-29", response.rotation)
        assertEquals("Predidit/Kazumi", repo.fullName)
        assertEquals(listOf("video"), repo.topicCodes)
        assertEquals("2.5.2", repo.latestReleaseTag)
        assertEquals("2026-12-28T12:51:57Z", repo.latestReleaseDate)
    }

    @Test
    fun a_file_without_repositories_is_an_error_and_not_an_empty_feed() {
        assertFailsWith<SerializationException> {
            json.decodeFromString<BackendOfflineFeedResponse>("""{ "items": [$repository] }""")
        }
    }
}

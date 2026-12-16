package zed.rainxch.core.data.local.db

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import zed.rainxch.core.data.local.db.entities.StarredRepositoryEntity
import kotlin.test.Test
import kotlin.test.assertEquals

class StarredRepoDaoOrderingTest {
    @Test
    fun default_query_orders_by_starred_at_with_added_at_fallback() =
        runBlocking {
            val db = DatabaseTestFixtures.inMemoryDatabase()
            try {
                db.starredReposDao.insertAllStarred(
                    listOf(
                        entity(1L, starredAt = 1_000L, addedAt = 10L),
                        entity(2L, starredAt = null, addedAt = 800L),
                        entity(3L, starredAt = 600L, addedAt = 2_000L),
                        entity(4L, starredAt = null, addedAt = 100L),
                    ),
                )

                val rows = db.starredReposDao.getAllStarred().first()

                assertEquals(listOf(1L, 2L, 3L, 4L), rows.map { it.repoId })
            } finally {
                db.close()
            }
        }

    private fun entity(
        id: Long,
        starredAt: Long?,
        addedAt: Long,
    ) = StarredRepositoryEntity(
        repoId = id,
        repoName = "repo$id",
        repoOwner = "acme",
        repoOwnerAvatarUrl = "https://example.com/avatar.png",
        repoDescription = "desc",
        primaryLanguage = "Kotlin",
        repoUrl = "https://github.com/acme/repo$id",
        stargazersCount = 1,
        forksCount = 0,
        openIssuesCount = 0,
        latestVersion = null,
        latestReleaseUrl = null,
        starredAt = starredAt,
        addedAt = addedAt,
        lastSyncedAt = 0L,
    )
}

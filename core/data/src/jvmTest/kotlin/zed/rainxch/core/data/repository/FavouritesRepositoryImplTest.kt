package zed.rainxch.core.data.repository

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import zed.rainxch.core.data.local.db.buildDatabase
import zed.rainxch.core.domain.model.repository.FavoriteRepo
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class FavouritesRepositoryImplTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun repeated_imports_preserve_existing_favourites_and_their_metadata() =
        runBlocking {
            val db = buildDatabase(File(tmp.root, "favourites.db"))
            try {
                val favourites = FavouritesRepositoryImpl(db.favoriteRepoDao, db.installedAppDao)
                val saved =
                    FavoriteRepo(
                        repoId = 1,
                        repoName = "app",
                        repoOwner = "team",
                        repoOwnerAvatarUrl = "",
                        repoDescription = "Saved from Details",
                        primaryLanguage = "Kotlin",
                        repoUrl = "https://github.com/team/app",
                        latestVersion = "v2",
                        latestReleaseUrl = "https://github.com/team/app/releases/tag/v2",
                        addedAt = 1,
                        lastSyncedAt = 1,
                    )
                favourites.toggleFavorite(saved)
                val imported = saved.copy(latestVersion = null, latestReleaseUrl = null, addedAt = 2)
                favourites.addFavorite(imported)
                favourites.addFavorite(imported)
                assertEquals(listOf(saved), favourites.getAllFavorites().first())

                favourites.toggleFavorite(saved)
                assertFalse(favourites.isFavoriteSync(saved.repoId))
                favourites.addFavorite(imported)
                assertEquals(listOf(imported), favourites.getAllFavorites().first())
            } finally {
                db.close()
            }
        }
}

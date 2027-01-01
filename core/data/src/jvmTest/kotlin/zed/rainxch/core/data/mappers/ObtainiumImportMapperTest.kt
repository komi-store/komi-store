package zed.rainxch.core.data.mappers

import kotlinx.serialization.json.Json
import zed.rainxch.core.domain.model.transfer.ObtainiumApp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class ObtainiumImportMapperTest {
    @Test
    fun foreign_hosts_stay_in_the_non_github_bucket() {
        val urls =
            listOf(
                "https://www.gitlab.com/Acme/Gallery",
                "https://github.com.example.org/Acme/Gallery",
                "https://github.com@example.org/Acme/Gallery",
                "https://codeberg.org/Acme/Gallery",
            )
        for (url in urls) {
            val result = mapApp(url)
            assertNull(result.exported, url)
            assertEquals("Gallery ($url)", result.nonGitHubLabel)
            assertNull(result.unsupportedFailureLabel)
        }
    }

    @Test
    fun github_urls_preserve_repository_case_and_drop_clone_and_release_suffixes() {
        val urls =
            listOf(
                "github.com/Acme/Gallery",
                "http://www.github.com/Acme/Gallery/",
                " HTTPS://GitHub.COM/Acme/Gallery.git ",
                "https://github.com/Acme/Gallery/releases/tag/v1?tab=assets#download",
            )
        for (url in urls) {
            val result = mapApp(url)
            val app = assertNotNull(result.exported, url)
            assertEquals("Acme", app.repoOwner)
            assertEquals("Gallery", app.repoName)
            assertEquals("https://github.com/Acme/Gallery", app.repoUrl)
            assertNull(result.nonGitHubLabel)
        }
    }

    @Test
    fun rejects_incomplete_paths_and_keeps_the_import_length_limits() {
        val owner = "a".repeat(39)
        val repo = "b".repeat(100)
        assertNotNull(mapApp("github.com/$owner/$repo").exported)
        assertNull(mapApp("github.com/${owner}x/$repo").exported)
        assertNull(mapApp("github.com/$owner/${repo}x").exported)
        assertNull(mapApp("github.com/Acme?next=/Gallery").exported)
        assertNull(mapApp("github.com/Acme#/Gallery").exported)
    }

    private fun mapApp(url: String): ObtainiumMapResult =
        ObtainiumApp(id = "org.example.gallery", name = "Gallery", url = url).toExportedAppOrSkip(Json)
}

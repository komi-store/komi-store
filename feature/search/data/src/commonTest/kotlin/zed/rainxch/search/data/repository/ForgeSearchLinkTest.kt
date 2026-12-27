package zed.rainxch.search.data.repository

import zed.rainxch.core.domain.model.repository.RepositoryReference
import zed.rainxch.core.domain.model.repository.RepositorySource
import zed.rainxch.domain.model.SearchSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ForgeSearchLinkTest {
    @Test
    fun looks_up_the_exact_codeberg_repository_even_with_the_default_source() {
        val expected = RepositoryReference(RepositorySource.Forgejo("codeberg.org"), "comaps", "comaps")
        val url = " https://codeberg.org/comaps/comaps "
        assertEquals(expected, forgeSearchLink(url, SearchSource.GitHub))
        assertEquals(expected, forgeSearchLink(url, SearchSource.Codeberg))
    }

    @Test
    fun keeps_the_selected_host_port_and_repository_case() {
        val custom = SearchSource.Forgejo("code.example.org:8443")
        assertEquals(
            RepositoryReference(RepositorySource.Forgejo(custom.host), "My-Org", "My_App"),
            forgeSearchLink("https://CODE.example.org:8443/My-Org/My_App.git/releases/tag/v1", custom),
        )
    }

    @Test
    fun does_not_open_an_unselected_forge_or_an_invalid_path() {
        assertNull(forgeSearchLink("https://git.example.org/owner/repo", SearchSource.GitHub))
        assertNull(forgeSearchLink("https://codeberg.org/owner", SearchSource.Codeberg))
        assertNull(forgeSearchLink("https://codeberg.org/../repo", SearchSource.Codeberg))
        assertNull(forgeSearchLink("https://codeberg.org/owner/repo/releases and more", SearchSource.Codeberg))
    }

    @Test
    fun keeps_normal_queries_and_github_links_on_their_existing_paths() {
        assertNull(forgeSearchLink("Comaps", SearchSource.Codeberg))
        assertNull(forgeSearchLink("comaps/comaps", SearchSource.GitHub))
        assertNull(forgeSearchLink("https://github.com/owner/repo", SearchSource.Codeberg))
    }
}

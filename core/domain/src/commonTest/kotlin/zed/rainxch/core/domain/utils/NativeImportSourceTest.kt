package zed.rainxch.core.domain.utils

import zed.rainxch.core.domain.model.repository.RepositorySource
import zed.rainxch.core.domain.model.transfer.ExportedApp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class NativeImportSourceTest {
    private fun app(url: String) = ExportedApp("org.example.maps", "Acme", "Maps", url)

    @Test
    fun restores_the_forge_even_when_github_has_the_same_owner_and_repo() {
        for (host in listOf("codeberg.org", "gitea.com", "git.disroot.org")) {
            assertEquals(
                RepositorySource.Forgejo(host),
                RepositoryUrlParser.sourceForNativeImport(app("https://$host/Acme/Maps")),
            )
        }
        assertEquals(RepositorySource.GitHub, RepositoryUrlParser.sourceForNativeImport(app("https://github.com/acme/maps")))
    }

    @Test
    fun keeps_legacy_github_entries_with_a_blank_url() {
        assertEquals(RepositorySource.GitHub, RepositoryUrlParser.sourceForNativeImport(app("")))
    }

    @Test
    fun requires_a_configured_custom_host_including_its_port() {
        val entry = app("https://Code.Example.org:8443/Acme/Maps.git")
        val host = "code.example.org:8443"
        assertEquals(RepositorySource.Forgejo(host), RepositoryUrlParser.sourceForNativeImport(entry, setOf(host)))
        assertNull(RepositoryUrlParser.sourceForNativeImport(entry, setOf("code.example.org")))
    }

    @Test
    fun only_a_manual_link_can_use_a_guessed_forge() {
        val url = "https://git.example.org/Acme/Maps"
        assertEquals(RepositorySource.Forgejo("git.example.org"), RepositoryUrlParser.parse(url)?.source)
        assertNull(RepositoryUrlParser.sourceForNativeImport(app(url)))
    }

    @Test
    fun rejects_an_unrecognised_or_mismatched_url_instead_of_falling_back_to_github() {
        assertNull(RepositoryUrlParser.sourceForNativeImport(app("https://other.example.org/Acme/Maps")))
        assertNull(RepositoryUrlParser.sourceForNativeImport(app("https://codeberg.org/Other/Maps")))
        assertNull(RepositoryUrlParser.sourceForNativeImport(app("https://codeberg.org/Acme/Other")))
        assertNull(RepositoryUrlParser.sourceForNativeImport(app("https://codeberg.org/Acme")))
    }
}

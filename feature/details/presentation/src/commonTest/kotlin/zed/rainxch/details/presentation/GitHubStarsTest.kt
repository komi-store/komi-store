package zed.rainxch.details.presentation

import zed.rainxch.core.domain.model.account.github.GithubRepoSummary
import zed.rainxch.core.domain.model.account.github.GithubUser
import zed.rainxch.core.domain.utils.RepoIdCodec
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GitHubStarsTest {
    private val github =
        GithubRepoSummary(
            id = 42L,
            name = "maps",
            fullName = "team/maps",
            owner = GithubUser(1L, "team", "", ""),
            description = null,
            defaultBranch = "main",
            htmlUrl = "https://github.com/team/maps",
            stargazersCount = 0,
            forksCount = 0,
            language = null,
            topics = null,
            releasesUrl = "",
            updatedAt = "",
        )

    @Test
    fun only_the_github_copy_of_a_repository_can_be_starred_on_github() {
        assertTrue(github.supportsGitHubStars)
        for (host in listOf("codeberg.org", "git.example.org:8443")) {
            val other = github.copy(id = RepoIdCodec.encode(host, github.id), sourceHost = host, htmlUrl = "https://$host/team/maps")
            assertFalse(other.supportsGitHubStars)
        }
    }

    @Test
    fun either_a_foreign_id_or_an_explicit_forge_host_rules_out_github_stars() {
        assertFalse(github.copy(id = RepoIdCodec.encode("codeberg.org", github.id)).supportsGitHubStars)
        assertFalse(github.copy(sourceHost = "codeberg.org").supportsGitHubStars)
    }
}

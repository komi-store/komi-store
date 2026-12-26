package zed.rainxch.core.data.dto

import zed.rainxch.core.data.mappers.toSummary
import zed.rainxch.core.data.network.gitHubJson
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RepoHasIssuesParseTest {
    private val json = gitHubJson

    @Test
    fun github_repo_info_parses_has_issues_and_defaults_to_true() {
        val disabled =
            json.decodeFromString(
                RepoInfoNetwork.serializer(),
                """{"stargazers_count":10,"forks_count":2,"open_issues_count":0,"has_issues":false}""",
            )
        val omitted =
            json.decodeFromString(
                RepoInfoNetwork.serializer(),
                """{"stargazers_count":10,"forks_count":2,"open_issues_count":0}""",
            )

        assertFalse(disabled.hasIssues)
        assertTrue(omitted.hasIssues)
    }

    @Test
    fun github_repo_by_id_parses_has_issues_and_defaults_to_true() {
        val payload =
            """
            {
              "id": 1,
              "name": "repo",
              "full_name": "owner/repo",
              "owner": {"id": 1, "login": "owner", "avatar_url": "", "html_url": "https://github.com/owner"},
              "default_branch": "main",
              "html_url": "https://github.com/owner/repo",
              "stargazers_count": 5,
              "forks_count": 1,
              "updated_at": "2026-01-01T00:00:00Z",
              "has_issues": false
            }
            """.trimIndent()

        val parsed = json.decodeFromString(RepoByIdNetwork.serializer(), payload)
        assertFalse(parsed.hasIssues)
    }

    @Test
    fun backend_repo_propagates_has_issues_to_summary() {
        val payload =
            """
            {
              "id": 1,
              "name": "repo",
              "fullName": "owner/repo",
              "owner": {"login": "owner"},
              "htmlUrl": "https://github.com/owner/repo",
              "stargazersCount": 5,
              "forksCount": 1,
              "hasIssues": false
            }
            """.trimIndent()

        val dto = json.decodeFromString(BackendRepoResponse.serializer(), payload)
        assertFalse(dto.hasIssues)
        assertFalse(dto.toSummary().hasIssues)
    }

    @Test
    fun forgejo_repo_parses_has_issues() {
        val payload =
            """
            {
              "id": 1,
              "name": "repo",
              "owner": {"id": 1, "login": "owner", "avatar_url": "", "html_url": "https://codeberg.org/owner"},
              "html_url": "https://codeberg.org/owner/repo",
              "has_issues": false
            }
            """.trimIndent()

        val dto = json.decodeFromString(ForgejoRepoNetworkModel.serializer(), payload)
        assertFalse(dto.hasIssues)
    }
}

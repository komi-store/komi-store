package zed.rainxch.search.data.utils

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import zed.rainxch.core.domain.model.account.github.GithubRepoSummary
import zed.rainxch.core.domain.model.account.github.GithubUser
import zed.rainxch.core.domain.model.repository.PaginatedDiscoveryRepositories

class SearchFallbackPolicyTest {
    @Test
    fun a_sparse_backend_page_is_supplemented_from_github() {
        assertTrue(shouldSupplementBackendResults(backendRepoCount = 0, backendPageSize = 20))
        assertTrue(shouldSupplementBackendResults(backendRepoCount = 3, backendPageSize = 20))
    }

    @Test
    fun a_full_backend_page_is_not_supplemented() {
        assertFalse(shouldSupplementBackendResults(backendRepoCount = 20, backendPageSize = 20))
    }

    @Test
    fun merging_keeps_backend_first_and_dedupes_github_hits() {
        val backend =
            page(
                repos = listOf(repo(id = 1, fullName = "a/one")),
                totalCount = 1,
            )
        val github =
            page(
                repos =
                    listOf(
                        repo(id = 99, fullName = "A/One"),
                        repo(id = 2, fullName = "b/two"),
                    ),
                totalCount = 2,
            )

        val merged = mergeSearchResults(backend, github)

        assertEquals(listOf("a/one", "b/two"), merged.repos.map { it.fullName })
        assertEquals(2, merged.totalCount)
    }

    @Test
    fun a_single_token_query_is_not_quoted() {
        assertEquals(
            "miu2d in:name,description archived:false fork:true",
            buildGithubSearchQuery("miu2d", languageQueryValue = null),
        )
    }

    @Test
    fun an_owner_repo_query_searches_that_exact_repo() {
        assertEquals(
            "repo:comaps/comaps archived:false fork:true",
            buildGithubSearchQuery("comaps/comaps", languageQueryValue = null),
        )
    }

    @Test
    fun a_multi_word_query_stays_a_phrase_with_language_filter() {
        assertEquals(
            "\"file manager\" in:name,description archived:false fork:true language:kotlin",
            buildGithubSearchQuery("file manager", languageQueryValue = "kotlin"),
        )
    }

    private fun page(
        repos: List<GithubRepoSummary>,
        totalCount: Int,
    ): PaginatedDiscoveryRepositories =
        PaginatedDiscoveryRepositories(
            repos = repos,
            hasMore = false,
            nextPageIndex = 2,
            totalCount = totalCount,
        )

    private fun repo(
        id: Long,
        fullName: String,
    ): GithubRepoSummary =
        GithubRepoSummary(
            id = id,
            name = fullName.substringAfter('/'),
            fullName = fullName,
            owner =
                GithubUser(
                    id = id,
                    login = fullName.substringBefore('/'),
                    avatarUrl = "",
                    htmlUrl = "https://github.com/${fullName.substringBefore('/')}",
                ),
            description = null,
            defaultBranch = "main",
            htmlUrl = "https://github.com/$fullName",
            stargazersCount = 0,
            forksCount = 0,
            language = null,
            topics = null,
            releasesUrl = "https://github.com/$fullName/releases",
            updatedAt = "",
        )
}

package zed.rainxch.search.data.utils

import zed.rainxch.core.data.cache.CacheManager.CacheTtl.SEARCH_RESULTS
import zed.rainxch.core.data.dto.GithubOwnerNetworkModel
import zed.rainxch.core.data.dto.GithubRepoNetworkModel
import zed.rainxch.core.data.network.HttpStatusException
import zed.rainxch.core.domain.model.account.github.GithubRepoSummary
import zed.rainxch.core.domain.model.account.github.GithubUser
import zed.rainxch.core.domain.model.repository.DiscoveryPlatform
import zed.rainxch.core.domain.model.repository.PaginatedDiscoveryRepositories
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SearchFallbackPolicyTest {
    @Test
    fun a_new_repo_at_the_same_path_does_not_inherit_the_old_installer() {
        val old = githubRepo(id = 1, fullName = "acme/app")

        assertNotEquals(checkKey(old), checkKey(old.copy(id = 2)))
        assertNotEquals(checkKey(old), checkKey(old, DiscoveryPlatform.Windows))
    }

    @Test
    fun a_repo_keeps_its_release_check_when_only_updated_at_moves() {
        val old = githubRepo(id = 1, fullName = "acme/app").copy(updatedAt = "2026-01-01T00:00:00Z")

        assertEquals(checkKey(old), checkKey(old.copy(updatedAt = "2026-01-02T00:00:00Z")))
    }

    @Test
    fun a_release_check_counts_as_long_as_a_cached_page() {
        val check = CachedReleaseCheck(summary = null, checkedAt = 1_000L)

        assertTrue(check.isCurrent(now = 1_000L))
        assertTrue(check.isCurrent(now = 1_000L + SEARCH_RESULTS - 1))
        assertFalse(check.isCurrent(now = 1_000L + SEARCH_RESULTS))
        assertFalse(check.isCurrent(now = 999L), "the clock went back")
    }

    @Test
    fun an_empty_window_resumes_on_the_first_page_not_yet_checked() {
        val requested = mutableListOf<Int>()
        val emptyPage = page(emptyList()).copy(hasMore = true)
        val match = page(listOf(repo(id = 1, fullName = "a/one")))

        fun fetch(index: Int): PaginatedDiscoveryRepositories {
            requested += index
            return (if (index == 8) match else emptyPage).copy(nextPageIndex = index + 1)
        }

        val first = firstInstallablePage(3, ::fetch)
        assertEquals(listOf(3, 4, 5, 6, 7), requested)
        assertTrue(first.hasMore)
        assertEquals(8, first.nextPageIndex)
        val second = firstInstallablePage(first.nextPageIndex, ::fetch)
        assertEquals(match.repos, second.repos)
        assertEquals(listOf(3, 4, 5, 6, 7, 8), requested)
    }

    @Test
    fun an_empty_final_page_stops_the_scan_immediately() {
        val last = page(emptyList()).copy(hasMore = false, nextPageIndex = 3)
        val result =
            firstInstallablePage(2) { index ->
                assertEquals(2, index)
                last
            }
        assertEquals(last, result)
    }

    @Test
    fun a_sparse_backend_page_is_supplemented_from_github() {
        assertTrue(page(repos = emptyList()).needsGithubHits("one", fullPageSize = 2))
        assertTrue(page(repos = listOf(repo(id = 1, fullName = "a/one"))).needsGithubHits("one", fullPageSize = 2))
    }

    @Test
    fun a_full_backend_page_is_supplemented_only_when_no_hit_has_all_the_words() {
        val magic =
            page(
                repos =
                    listOf(
                        repo(id = 1, fullName = "cortexkit/magic-context"),
                        repo(id = 2, fullName = "komi-store/komi-store"),
                    ),
            )

        assertTrue(magic.needsGithubHits("Majic-Komi", fullPageSize = 2))
        assertFalse(magic.needsGithubHits("magic", fullPageSize = 2))
    }

    @Test
    fun a_blocked_query_never_asks_github() {
        assertFalse(page(repos = emptyList()).needsGithubHits("Hentai reader", fullPageSize = 2))
    }

    @Test
    fun words_match_across_separators_and_case() {
        val repos = listOf(repo(id = 1, fullName = "FossifyOrg/File-Manager"))

        assertTrue(repos.anyMentions("file manager"))
        assertTrue(repos.anyMentions("\"file_manager\""))
        assertTrue(repos.anyMentions("fossifyorg/file-manager"))
        assertFalse(repos.anyMentions("file browser"))
    }

    @Test
    fun words_can_come_from_the_description_and_topics_of_one_repo() {
        val described = repo(id = 1, fullName = "a/one", description = "Sync for Garmin", topics = listOf("weight"))
        val other = repo(id = 2, fullName = "b/scale")

        assertTrue(listOf(described, other).anyMentions("garmin weight"))
        assertFalse(listOf(described, other).anyMentions("garmin scale"))
        assertFalse(emptyList<GithubRepoSummary>().anyMentions("garmin"))
    }

    @Test
    fun repos_the_index_already_returned_are_not_checked_again() {
        val known = listOf(repo(id = 1, fullName = "a/one"), repo(id = 2, fullName = "b/two"))
        val found =
            listOf(
                githubRepo(id = 1, fullName = "a/renamed"),
                githubRepo(id = 99, fullName = "B/Two"),
                githubRepo(id = 3, fullName = "c/three"),
            )

        assertEquals(listOf("c/three"), found.installerCandidates(known, limit = 10).map { it.fullName })
    }

    @Test
    fun private_and_blocked_repos_do_not_use_up_the_limit() {
        val found =
            listOf(
                githubRepo(id = 1, fullName = "a/private", isPrivate = true),
                githubRepo(id = 2, fullName = "b/topic", topics = listOf("NSFW")),
                githubRepo(id = 3, fullName = "c/description", description = "A Hentai reader"),
                githubRepo(id = 4, fullName = "d/four"),
                githubRepo(id = 5, fullName = "e/five"),
                githubRepo(id = 6, fullName = "f/six"),
            )

        assertEquals(
            listOf("d/four", "e/five"),
            found.installerCandidates(known = emptyList(), limit = 2).map { it.fullName },
        )
    }

    @Test
    fun a_topic_has_to_equal_a_blocked_term_but_a_description_only_has_to_contain_one() {
        assertFalse(githubRepo(id = 1, fullName = "a/one", topics = listOf("young-adults")).isBlocked())
        assertTrue(githubRepo(id = 2, fullName = "b/two", description = "For young adults").isBlocked())
        assertFalse(githubRepo(id = 3, fullName = "c/adult").isBlocked())
    }

    @Test
    fun github_hits_go_below_the_index_and_paging_stays_with_the_index() {
        val backend =
            page(repos = listOf(repo(id = 1, fullName = "a/one")))
                .copy(hasMore = true, totalCount = 90, passthroughAttempted = true)

        val merged = backend.withGithubHits(listOf(repo(id = 2, fullName = "b/two")))

        assertEquals(listOf("a/one", "b/two"), merged.repos.map { it.fullName })
        assertEquals(91, merged.totalCount)
        assertEquals(backend.copy(repos = merged.repos, totalCount = 91), merged)
    }

    @Test
    fun the_github_query_is_never_quoted() {
        assertEquals(
            "miu2d in:name,description archived:false fork:true",
            buildGithubSearchQuery("miu2d", languageQueryValue = null),
        )
        assertEquals(
            "file manager in:name,description archived:false fork:true",
            buildGithubSearchQuery(" \"file manager\" ", languageQueryValue = null),
        )
    }

    @Test
    fun a_slash_in_the_query_is_plain_text() {
        assertEquals(
            "ci/cd in:name,description archived:false fork:true",
            buildGithubSearchQuery("ci/cd", languageQueryValue = null),
        )
    }

    @Test
    fun a_language_filter_is_appended() {
        assertEquals(
            "file manager in:name,description archived:false fork:true language:kotlin",
            buildGithubSearchQuery("file manager", languageQueryValue = "kotlin"),
        )
    }

    @Test
    fun a_blank_query_lists_popular_repos() {
        assertEquals(
            "stars:>100 in:name,description archived:false fork:true",
            buildGithubSearchQuery("  ", languageQueryValue = null),
        )
    }

    @Test
    fun only_a_missing_forge_repo_counts_as_no_match() {
        assertEquals("repo", Result.success("repo").getOrNullIfNotFound())
        assertNull(Result.failure<String>(HttpStatusException(404, "Not Found")).getOrNullIfNotFound())
        assertFailsWith<HttpStatusException> {
            Result.failure<String>(HttpStatusException(503, "Service Unavailable")).getOrNullIfNotFound()
        }
        assertFailsWith<IllegalStateException> {
            Result.failure<String>(IllegalStateException("offline")).getOrNullIfNotFound()
        }
    }

    private fun checkKey(
        repo: GithubRepoNetworkModel,
        platform: DiscoveryPlatform = DiscoveryPlatform.Android,
    ): String = releaseCheckKey(repo, platform, credentialGeneration = "anon", viaBackend = true)

    private fun page(repos: List<GithubRepoSummary>): PaginatedDiscoveryRepositories =
        PaginatedDiscoveryRepositories(
            repos = repos,
            hasMore = false,
            nextPageIndex = 2,
            totalCount = repos.size,
        )

    private fun repo(
        id: Long,
        fullName: String,
        description: String? = null,
        topics: List<String>? = null,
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
            description = description,
            defaultBranch = "main",
            htmlUrl = "https://github.com/$fullName",
            stargazersCount = 0,
            forksCount = 0,
            language = null,
            topics = topics,
            releasesUrl = "https://github.com/$fullName/releases",
            updatedAt = "",
        )

    private fun githubRepo(
        id: Long,
        fullName: String,
        description: String? = null,
        topics: List<String>? = null,
        isPrivate: Boolean = false,
    ): GithubRepoNetworkModel =
        GithubRepoNetworkModel(
            id = id,
            name = fullName.substringAfter('/'),
            fullName = fullName,
            owner =
                GithubOwnerNetworkModel(
                    id = id,
                    login = fullName.substringBefore('/'),
                    avatarUrl = "",
                    htmlUrl = "https://github.com/${fullName.substringBefore('/')}",
                ),
            description = description,
            defaultBranch = "main",
            htmlUrl = "https://github.com/$fullName",
            stargazersCount = 0,
            forksCount = 0,
            topics = topics,
            releasesUrl = "https://github.com/$fullName/releases",
            updatedAt = "",
            private = isPrivate,
        )
}

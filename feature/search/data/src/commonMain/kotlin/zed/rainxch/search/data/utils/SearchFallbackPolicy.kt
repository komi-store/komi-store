package zed.rainxch.search.data.utils

import zed.rainxch.core.domain.model.repository.PaginatedDiscoveryRepositories

/**
 * The backend index only contains repos it has already seen, so a successful
 * backend search can still miss repos that exist on GitHub (and return only a
 * few, unrelated hits). When a backend page is not full, the index has no more
 * results for the query, so supplement it with a direct GitHub search instead
 * of treating the sparse backend page as the complete answer.
 */
fun shouldSupplementBackendResults(
    backendRepoCount: Int,
    backendPageSize: Int,
): Boolean = backendRepoCount < backendPageSize

fun mergeSearchResults(
    backend: PaginatedDiscoveryRepositories,
    github: PaginatedDiscoveryRepositories,
): PaginatedDiscoveryRepositories {
    val seenIds = backend.repos.mapTo(mutableSetOf()) { it.id }
    val seenNames = backend.repos.mapTo(mutableSetOf()) { it.fullName.lowercase() }
    val extra =
        github.repos.filter { repo ->
            repo.id !in seenIds && repo.fullName.lowercase() !in seenNames
        }
    val repos = backend.repos + extra
    return PaginatedDiscoveryRepositories(
        repos = repos,
        hasMore = backend.hasMore || github.hasMore,
        nextPageIndex = maxOf(backend.nextPageIndex, github.nextPageIndex),
        totalCount =
            maxOf(
                backend.totalCount ?: repos.size,
                github.totalCount ?: repos.size,
            ),
        passthroughAttempted = backend.passthroughAttempted,
    )
}

private val OWNER_REPO_REGEX = Regex("""[A-Za-z0-9_.\-]+/[A-Za-z0-9_.\-]+""")

fun buildGithubSearchQuery(
    userQuery: String,
    languageQueryValue: String?,
): String {
    val clean = userQuery.trim().replace("\"", "")
    val languageFilter =
        if (languageQueryValue != null) {
            " language:$languageQueryValue"
        } else {
            ""
        }

    if (clean.isBlank()) {
        return "stars:>100 in:name,description archived:false fork:true$languageFilter"
    }

    // An exact owner/repo query should find that repo even when neither part
    // appears in its name or description as a phrase.
    if (OWNER_REPO_REGEX.matches(clean)) {
        return "repo:$clean archived:false fork:true$languageFilter"
    }

    // Quote only multi-word queries: quoting a single token (e.g. a CJK name)
    // forces an exact-phrase match and hides repos GitHub itself would find.
    val term = if (clean.any { it.isWhitespace() }) "\"$clean\"" else clean
    return "$term in:name,description archived:false fork:true$languageFilter"
}

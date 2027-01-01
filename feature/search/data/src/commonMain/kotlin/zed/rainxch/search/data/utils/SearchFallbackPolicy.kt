package zed.rainxch.search.data.utils

import io.ktor.http.HttpStatusCode
import zed.rainxch.core.data.cache.CacheManager.CacheTtl.SEARCH_RESULTS
import zed.rainxch.core.data.dto.GithubRepoNetworkModel
import zed.rainxch.core.data.network.HttpStatusException
import zed.rainxch.core.domain.model.account.github.GithubRepoSummary
import zed.rainxch.core.domain.model.repository.DiscoveryPlatform
import zed.rainxch.core.domain.model.repository.PaginatedDiscoveryRepositories

// With the first step, that is one whole GitHub page of 100 results.
private const val MAX_AUTO_SKIP_PAGES = 4
private val WORD_SEPARATORS = Regex("""[\s/_.\-"]+""")

internal inline fun firstInstallablePage(
    page: Int,
    fetch: (Int) -> PaginatedDiscoveryRepositories,
): PaginatedDiscoveryRepositories {
    var result = fetch(page)
    repeat(MAX_AUTO_SKIP_PAGES) {
        if (result.repos.isNotEmpty() || !result.hasMore) return result
        result = fetch(result.nextPageIndex)
    }
    return result
}

internal fun <T> Result<T>.getOrNullIfNotFound(): T? =
    getOrElse { cause ->
        if ((cause as? HttpStatusException)?.statusCode != HttpStatusCode.NotFound.value) throw cause
        null
    }

internal fun PaginatedDiscoveryRepositories.needsGithubHits(
    query: String,
    fullPageSize: Int,
): Boolean = !query.hasBlockedTerm() && (repos.size < fullPageSize || !repos.anyMentions(query))

internal fun List<GithubRepoSummary>.anyMentions(query: String): Boolean {
    val words = query.lowercase().split(WORD_SEPARATORS).filter { it.isNotEmpty() }
    return any { repo ->
        val searchable = listOf(repo.fullName, repo.description.orEmpty()) + repo.topics.orEmpty()
        val text = searchable.joinToString(" ").lowercase()
        words.all { it in text }
    }
}

internal fun List<GithubRepoNetworkModel>.installerCandidates(
    known: List<GithubRepoSummary>,
    limit: Int,
): List<GithubRepoNetworkModel> {
    // The index can hold a stale id for a repo, so compare names as well.
    val knownIds = known.mapTo(mutableSetOf()) { it.id }
    val knownNames = known.mapTo(mutableSetOf()) { it.fullName.lowercase() }
    return filterNot { repo ->
        repo.private ||
            repo.isBlocked() ||
            repo.id in knownIds ||
            repo.fullName.lowercase() in knownNames
    }.take(limit)
}

internal fun PaginatedDiscoveryRepositories.withGithubHits(hits: List<GithubRepoSummary>): PaginatedDiscoveryRepositories =
    copy(
        repos = repos + hits,
        totalCount = totalCount?.plus(hits.size),
    )

internal fun buildGithubSearchQuery(
    userQuery: String,
    languageQueryValue: String?,
): String {
    val term = userQuery.replace("\"", "").trim().ifEmpty { "stars:>100" }
    val languageFilter = languageQueryValue?.let { " language:$it" }.orEmpty()
    return "$term in:name,description archived:false fork:true$languageFilter"
}

internal fun releaseCheckKey(
    repo: GithubRepoNetworkModel,
    targetPlatform: DiscoveryPlatform,
    credentialGeneration: String,
    viaBackend: Boolean,
): String = "$credentialGeneration:${repo.id}:${repo.owner.login}/${repo.name}:${targetPlatform.name}:$viaBackend"

// Publishing a release often leaves updated_at as it was, so only the age of an answer says that it may be outdated.
internal class CachedReleaseCheck(
    val summary: GithubRepoSummary?,
    private val checkedAt: Long,
) {
    fun isCurrent(now: Long): Boolean = now - checkedAt in 0 until SEARCH_RESULTS
}

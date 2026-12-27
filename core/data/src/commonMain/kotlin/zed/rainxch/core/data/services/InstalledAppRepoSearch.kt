package zed.rainxch.core.data.services

import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.http.Headers
import io.ktor.http.isSuccess
import zed.rainxch.core.data.dto.GithubRepoNetworkModel
import zed.rainxch.core.data.dto.GithubRepoSearchResponse
import zed.rainxch.core.data.network.GitHubClientProvider
import zed.rainxch.core.domain.model.error.RateLimitException
import zed.rainxch.core.domain.model.error.RateLimitInfo

private const val SEARCH_PAGE_SIZE = 30
private const val MAX_SEARCH_ATTEMPTS = 2
private const val THROTTLED_STATUS = 403
private const val TOO_MANY_REQUESTS_STATUS = 429

internal class InstalledAppRepoSearch(
    private val clientProvider: GitHubClientProvider,
    private val quota: InstalledAppQuotaTracker,
) {
    @Suppress("CyclomaticComplexMethod", "LoopWithTooManyJumpStatements", "ThrowsCount")
    suspend fun searchRepos(query: String): List<GithubRepoNetworkModel> {
        var attempt = 0
        while (true) {
            attempt++
            quota.awaitSearchBudget()
            quota.throttleSearch()
            val response =
                try {
                    clientProvider.client.get("/search/repositories") {
                        parameter("q", query)
                        parameter("per_page", SEARCH_PAGE_SIZE)
                    }
                } catch (e: RateLimitException) {
                    quota.noteRateLimitExhausted(e.rateLimitInfo)
                    if (e.rateLimitInfo.resource == InstalledAppQuotaTracker.RESOURCE_SEARCH &&
                        attempt < MAX_SEARCH_ATTEMPTS
                    ) {
                        continue
                    }
                    throw e
                }
            val limitInfo = rateLimitInfoFromSearchHeaders(response.headers)
            quota.noteRateLimit(response.headers, fallbackResource = InstalledAppQuotaTracker.RESOURCE_SEARCH)
            if (response.status.value == THROTTLED_STATUS || response.status.value == TOO_MANY_REQUESTS_STATUS) {
                if (limitInfo != null) quota.noteRateLimitExhausted(limitInfo)
                if (attempt < MAX_SEARCH_ATTEMPTS && limitInfo?.resource == InstalledAppQuotaTracker.RESOURCE_SEARCH) {
                    continue
                }
                throw RateLimitException(limitInfo ?: limitInfoFromHeaders(response.headers))
            }
            if (!response.status.isSuccess()) {
                error("Search failed with HTTP ${response.status.value}")
            }
            return response.body<GithubRepoSearchResponse>().items
        }
    }

    private fun limitInfoFromHeaders(headers: Headers): RateLimitInfo =
        RateLimitInfo(
            limit = headers[InstalledAppQuotaTracker.HEADER_LIMIT]?.toIntOrNull() ?: 0,
            remaining = 0,
            resetTimestamp =
                headers[InstalledAppQuotaTracker.HEADER_RESET]?.toLongOrNull()
                    ?: (
                        nowMillis() / InstalledAppQuotaTracker.MILLIS_PER_SECOND +
                            InstalledAppQuotaTracker.DEFAULT_SEARCH_BACKOFF_SECONDS
                    ),
            resource = InstalledAppQuotaTracker.RESOURCE_SEARCH,
        )

    private fun rateLimitInfoFromSearchHeaders(headers: Headers): RateLimitInfo? {
        val remaining = headers[InstalledAppQuotaTracker.HEADER_REMAINING]?.toIntOrNull()
        val reset = headers[InstalledAppQuotaTracker.HEADER_RESET]?.toLongOrNull()
        return if (remaining == null || reset == null) {
            null
        } else {
            RateLimitInfo(
                limit = headers[InstalledAppQuotaTracker.HEADER_LIMIT]?.toIntOrNull() ?: 0,
                remaining = remaining,
                resetTimestamp = reset,
                resource = headers[InstalledAppQuotaTracker.HEADER_RESOURCE] ?: InstalledAppQuotaTracker.RESOURCE_SEARCH,
            )
        }
    }
}

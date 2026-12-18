@file:Suppress("TooGenericExceptionCaught")

package zed.rainxch.core.data.repository

import co.touchlab.kermit.Logger
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.util.network.UnresolvedAddressException
import zed.rainxch.core.data.dto.ReleaseNetwork
import zed.rainxch.core.data.mappers.toDomain
import zed.rainxch.core.data.network.discardBody
import zed.rainxch.core.data.network.executeRequest
import zed.rainxch.core.data.network.gitHubJson
import zed.rainxch.core.domain.model.account.github.GithubRelease
import zed.rainxch.core.domain.model.account.github.isEffectivelyPreRelease
import zed.rainxch.core.domain.model.error.RateLimitException
import zed.rainxch.core.domain.utils.VersionMath
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException

private const val HTTP_UNAUTHORIZED = 401
private const val HTTP_FORBIDDEN = 403
private const val HTTP_NOT_FOUND = 404
private const val HTTP_TOO_MANY_REQUESTS = 429
private const val HTTP_SERVER_ERROR_START = 500
private const val HTTP_SERVER_ERROR_END = 599

internal sealed interface GithubWindowResponse {
    data class Success(
        val releases: List<GithubRelease>,
    ) : GithubWindowResponse

    data object Unauthorized : GithubWindowResponse

    data object NotFound : GithubWindowResponse

    data object Forbidden : GithubWindowResponse

    data class RateLimited(
        val retryAfterHeader: String? = null,
        val resetEpochSeconds: Long? = null,
        val httpDateHeader: String? = null,
    ) : GithubWindowResponse

    data class FakeOkHtmlHijack(
        val contentType: String? = null,
    ) : GithubWindowResponse

    data class ServerError(
        val statusCode: Int,
    ) : GithubWindowResponse

    data class NetworkFailure(
        val isConnectivityError: Boolean,
        val detail: String? = null,
    ) : GithubWindowResponse
}

internal suspend fun fetchGithubReleaseWindow(
    client: HttpClient,
    owner: String,
    repo: String,
    includePreReleases: Boolean,
    perPage: Int,
    installedVersion: String? = null,
): List<GithubRelease> =
    fetchGithubReleaseWindowResult(client, owner, repo, includePreReleases, perPage, installedVersion)
        .getOrElse { emptyList() }

internal suspend fun fetchGithubReleaseWindowResult(
    client: HttpClient,
    owner: String,
    repo: String,
    includePreReleases: Boolean,
    perPage: Int,
    installedVersion: String? = null,
): Result<List<GithubRelease>> =
    client
        .executeRequest<List<ReleaseNetwork>> {
            get("/repos/$owner/$repo/releases") {
                header(HttpHeaders.Accept, "application/vnd.github+json")
                parameter("per_page", perPage)
            }
        }.map { releases ->
            normalizeReleaseWindow(releases, owner, repo, includePreReleases, installedVersion)
        }.onFailure { error ->
            Logger.e { "Failed to fetch releases for $owner/$repo: ${error.message}" }
        }

internal suspend fun fetchGithubReleaseWindowDetailed(
    client: HttpClient,
    owner: String,
    repo: String,
    includePreReleases: Boolean,
    perPage: Int,
    installedVersion: String? = null,
): GithubWindowResponse {
    val fetched = executeGithubWindowGet(client, owner, repo, perPage)
    val response = fetched.response ?: return fetched.error!!
    return if (response.status.isSuccess()) {
        decodeSuccessResponse(response, owner, repo, includePreReleases, installedVersion)
    } else {
        val mapped = mapGithubErrorStatus(response)
        response.discardBody()
        mapped
    }
}

private suspend fun executeGithubWindowGet(
    client: HttpClient,
    owner: String,
    repo: String,
    perPage: Int,
): FetchAttempt =
    try {
        val response =
            client.get("/repos/$owner/$repo/releases") {
                header(HttpHeaders.Accept, "application/vnd.github+json")
                parameter("per_page", perPage)
            }
        FetchAttempt(response = response)
    } catch (e: CancellationException) {
        throw e
    } catch (e: RateLimitException) {
        val info = e.rateLimitInfo
        FetchAttempt(
            error =
                GithubWindowResponse.RateLimited(
                    retryAfterHeader = info.retryAfterHeader ?: info.retryAfterSeconds?.toString(),
                    resetEpochSeconds = info.resetTimestamp.takeIf { it > 0L },
                    httpDateHeader = info.serverDateHeader,
                ),
        )
    } catch (e: HttpRequestTimeoutException) {
        FetchAttempt(error = GithubWindowResponse.NetworkFailure(isConnectivityError = true, detail = e::class.simpleName))
    } catch (e: UnresolvedAddressException) {
        FetchAttempt(error = GithubWindowResponse.NetworkFailure(isConnectivityError = true, detail = e::class.simpleName))
    } catch (e: IOException) {
        FetchAttempt(error = GithubWindowResponse.NetworkFailure(isConnectivityError = true, detail = e::class.simpleName))
    } catch (e: Exception) {
        FetchAttempt(error = GithubWindowResponse.NetworkFailure(isConnectivityError = false, detail = e::class.simpleName))
    }

@Suppress("ReturnCount")
private suspend fun decodeSuccessResponse(
    response: HttpResponse,
    owner: String,
    repo: String,
    includePreReleases: Boolean,
    installedVersion: String? = null,
): GithubWindowResponse {
    val contentType = response.contentType()
    if (contentType != null && contentType.match(ContentType.Text.Html)) {
        response.discardBody()
        return GithubWindowResponse.FakeOkHtmlHijack(contentType.toString())
    }
    val rawBody =
        try {
            response.bodyAsText()
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            return GithubWindowResponse.NetworkFailure(isConnectivityError = true, detail = e::class.simpleName)
        } catch (e: Exception) {
            return GithubWindowResponse.NetworkFailure(isConnectivityError = false, detail = e::class.simpleName)
        }
    if (rawBody.trimStart().startsWith("<")) {
        return GithubWindowResponse.FakeOkHtmlHijack(contentType?.toString())
    }
    return try {
        val decoded = gitHubJson.decodeFromString<List<ReleaseNetwork>>(rawBody)
        GithubWindowResponse.Success(normalizeReleaseWindow(decoded, owner, repo, includePreReleases, installedVersion))
    } catch (e: Exception) {
        Logger.w(e) { "Failed to decode GitHub releases JSON for $owner/$repo" }
        GithubWindowResponse.NetworkFailure(isConnectivityError = false, detail = e::class.simpleName)
    }
}

private fun mapGithubErrorStatus(response: HttpResponse): GithubWindowResponse {
    val statusCode = response.status.value
    val retryAfterHeader = response.headers[HttpHeaders.RetryAfter]
    val resetEpoch = response.headers["X-RateLimit-Reset"]?.toLongOrNull()
    val httpDateHeader = response.headers[HttpHeaders.Date]
    val remaining = response.headers["X-RateLimit-Remaining"]?.toIntOrNull()

    return when (statusCode) {
        HTTP_UNAUTHORIZED -> {
            GithubWindowResponse.Unauthorized
        }

        HTTP_NOT_FOUND -> {
            GithubWindowResponse.NotFound
        }

        HTTP_TOO_MANY_REQUESTS -> {
            GithubWindowResponse.RateLimited(
                retryAfterHeader = retryAfterHeader,
                resetEpochSeconds = resetEpoch,
                httpDateHeader = httpDateHeader,
            )
        }

        HTTP_FORBIDDEN -> {
            if (remaining == 0 || retryAfterHeader != null) {
                GithubWindowResponse.RateLimited(
                    retryAfterHeader = retryAfterHeader,
                    resetEpochSeconds = resetEpoch,
                    httpDateHeader = httpDateHeader,
                )
            } else {
                GithubWindowResponse.Forbidden
            }
        }

        in HTTP_SERVER_ERROR_START..HTTP_SERVER_ERROR_END -> {
            GithubWindowResponse.ServerError(statusCode)
        }

        else -> {
            GithubWindowResponse.ServerError(statusCode)
        }
    }
}

private fun normalizeReleaseWindow(
    releases: List<ReleaseNetwork>,
    owner: String,
    repo: String,
    includePreReleases: Boolean,
    installedVersion: String? = null,
): List<GithubRelease> =
    releases
        .asSequence()
        .filter { it.draft != true }
        .sortedByDescending { it.publishedAt ?: it.createdAt ?: "" }
        .map { it.toDomain() }
        .onEach { release ->
            val flagSays = release.isPrerelease
            val tagSays = VersionMath.isPreReleaseTag(release.tagName)
            if (flagSays != tagSays) {
                Logger.w {
                    "Pre-release flag/tag mismatch for $owner/$repo " +
                        "release '${release.tagName}' (name='${release.name}'): " +
                        "apiFlag=$flagSays, tagMarker=$tagSays - " +
                        "treating as pre-release=true"
                }
            }
        }.filter { release ->
            includePreReleases ||
                !release.isEffectivelyPreRelease() ||
                VersionMath.isExactSameVersion(release.tagName, installedVersion)
        }.toList()

private class FetchAttempt(
    val response: HttpResponse? = null,
    val error: GithubWindowResponse? = null,
)

package zed.rainxch.core.data.repository

import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import zed.rainxch.core.data.local.db.dao.InstalledAppDao
import zed.rainxch.core.data.network.GatewayNetworkRunner
import zed.rainxch.core.data.network.HttpStatusException
import zed.rainxch.core.data.network.gitHubJson
import zed.rainxch.core.data.scheduling.NetworkSource
import zed.rainxch.core.data.scheduling.NetworkTrafficClass
import zed.rainxch.core.domain.model.error.RateLimitException
import zed.rainxch.core.domain.model.error.RateLimitInfo
import zed.rainxch.core.domain.model.error.UserNotFoundException
import zed.rainxch.core.domain.model.repository.StarredPage
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.GatewayAccessDeniedException
import zed.rainxch.core.domain.scheduling.GatewayAccessNotice
import zed.rainxch.core.domain.scheduling.TaskDemand
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import zed.rainxch.core.domain.model.repository.StarredRepository as StarredRepoModel

private const val GRAPHQL_OWNER = "StarredUserImport"
private const val GRAPHQL_TIMEOUT_MS = 30_000L
private const val HTTP_UNAUTHORIZED = 401
private const val HTTP_NOT_FOUND = 404
private const val GRAPHQL_RATE_LIMIT_RETRY_SECONDS = 60L

private val USER_STARRED_GRAPHQL_QUERY =
    """
    query UserStarredRepos(${'$'}login: String!, ${'$'}cursor: String) {
      user(login: ${'$'}login) {
        starredRepositories(first: 50, after: ${'$'}cursor, orderBy: {field: STARRED_AT, direction: DESC}) {
          totalCount
          pageInfo {
            hasNextPage
            endCursor
          }
          edges {
            starredAt
            node {
              databaseId
              name
              owner {
                login
                avatarUrl
              }
              description
              primaryLanguage {
                name
              }
              url
              stargazerCount
              forkCount
              issues(states: OPEN) {
                totalCount
              }
              latestRelease {
                tagName
                url
                isDraft
                isPrerelease
                releaseAssets(first: 30) {
                  nodes {
                    name
                  }
                }
              }
            }
          }
        }
      }
    }
    """.trimIndent()

@Serializable
private data class GraphQlRequestBody(
    val query: String,
    val variables: JsonObject,
)

@Serializable
private data class GraphQlResponseEnvelope(
    val data: GraphQlUserData? = null,
    val errors: List<GraphQlError>? = null,
)

@Serializable
private data class GraphQlError(
    val type: String? = null,
    val message: String? = null,
)

@Serializable
private data class GraphQlUserData(
    val user: GraphQlUserNode? = null,
)

@Serializable
private data class GraphQlUserNode(
    val starredRepositories: GraphQlStarredConnection? = null,
)

@Serializable
private data class GraphQlStarredConnection(
    val totalCount: Int = 0,
    val pageInfo: GraphQlPageInfo = GraphQlPageInfo(),
    val edges: List<GraphQlStarredEdge?> = emptyList(),
)

@Serializable
private data class GraphQlPageInfo(
    val hasNextPage: Boolean = false,
    val endCursor: String? = null,
)

@Serializable
private data class GraphQlStarredEdge(
    val starredAt: String? = null,
    val node: GraphQlRepoNode? = null,
)

@Serializable
private data class GraphQlRepoNode(
    val databaseId: Long? = null,
    val name: String = "",
    val owner: GraphQlOwnerNode = GraphQlOwnerNode(),
    val description: String? = null,
    val primaryLanguage: GraphQlLanguageNode? = null,
    val url: String = "",
    val stargazerCount: Int = 0,
    val forkCount: Int = 0,
    val issues: GraphQlCountNode? = null,
    val latestRelease: GraphQlReleaseNode? = null,
)

@Serializable
private data class GraphQlOwnerNode(
    val login: String = "",
    val avatarUrl: String = "",
)

@Serializable
private data class GraphQlLanguageNode(
    val name: String? = null,
)

@Serializable
private data class GraphQlCountNode(
    val totalCount: Int = 0,
)

@Serializable
private data class GraphQlReleaseNode(
    val tagName: String? = null,
    val url: String? = null,
    val isDraft: Boolean = false,
    val isPrerelease: Boolean = false,
    val releaseAssets: GraphQlAssetConnection? = null,
)

@Serializable
private data class GraphQlAssetConnection(
    val nodes: List<GraphQlAssetNode?> = emptyList(),
)

@Serializable
private data class GraphQlAssetNode(
    val name: String = "",
)

@Suppress("LongParameterList", "TooGenericExceptionCaught")
internal suspend fun fetchUserStarredGraphQlPage(
    httpClient: HttpClient,
    networkRunner: GatewayNetworkRunner,
    installedAppsDao: InstalledAppDao,
    username: String,
    cursor: String?,
    page: Int,
    signedIn: Boolean,
): Result<StarredPage> {
    if (!signedIn) {
        return Result.failure(
            GatewayAccessDeniedException(
                notice = GatewayAccessNotice.AuthRequired,
                failureCode = FailureCode.AuthRequired,
                reason = "Sign in with GitHub to import stars by username",
            ),
        )
    }
    return try {
        val variables =
            buildJsonObject {
                put("login", JsonPrimitive(username))
                if (cursor != null) put("cursor", JsonPrimitive(cursor))
            }
        val payload = gitHubJson.encodeToString(GraphQlRequestBody.serializer(), GraphQlRequestBody(USER_STARRED_GRAPHQL_QUERY, variables))
        val envelope =
            networkRunner.runGithubHttp(
                owner = GRAPHQL_OWNER,
                operationId = "starred-user-gql:$username:$page",
                source = NetworkSource.Browse,
                trafficClass = NetworkTrafficClass.BatchScan,
                demand = TaskDemand.NormalProgress,
                userInitiated = page == 1 && cursor == null,
                isSignedInOverride = true,
                request = {
                    httpClient.post("/graphql") {
                        contentType(ContentType.Application.Json)
                        setBody(payload)
                        timeout {
                            requestTimeoutMillis = GRAPHQL_TIMEOUT_MS
                            socketTimeoutMillis = GRAPHQL_TIMEOUT_MS
                        }
                    }
                },
                decode = { response ->
                    if (!response.status.isSuccess()) {
                        val statusError = HttpStatusException.fromResponse(response)
                        throw mapGraphQlHttpError(statusError)
                    }
                    gitHubJson.decodeFromString(GraphQlResponseEnvelope.serializer(), response.bodyAsText())
                },
            )
        decodeGraphQlEnvelope(envelope, installedAppsDao, page, cursor)
    } catch (e: CancellationException) {
        throw e
    } catch (e: RateLimitException) {
        Result.failure(e)
    } catch (e: UserNotFoundException) {
        Result.failure(e)
    } catch (e: GatewayAccessDeniedException) {
        Result.failure(e)
    } catch (e: Exception) {
        Result.failure(e)
    }
}

private fun mapGraphQlHttpError(error: HttpStatusException): Throwable =
    when {
        error.isRateLimitedResponse -> {
            error.toRateLimitException()
        }

        error.statusCode == HTTP_UNAUTHORIZED -> {
            GatewayAccessDeniedException(
                notice = GatewayAccessNotice.AuthRequired,
                failureCode = FailureCode.AuthRequired,
                reason = "GitHub authentication required for GraphQL",
            )
        }

        error.statusCode == HTTP_NOT_FOUND -> {
            UserNotFoundException()
        }

        else -> {
            error
        }
    }

@Suppress("ReturnCount")
private suspend fun decodeGraphQlEnvelope(
    envelope: GraphQlResponseEnvelope,
    installedAppsDao: InstalledAppDao,
    page: Int,
    previousCursor: String?,
): Result<StarredPage> {
    val errors = envelope.errors.orEmpty()
    val hasRateLimitError = errors.any(::isGraphQlRateLimitError)
    val connection =
        envelope.data?.user?.starredRepositories
            ?: return Result.failure(resolveMissingConnectionError(envelope, errors, hasRateLimitError))

    val now = Clock.System.now().toEpochMilliseconds()
    val edges = connection.edges.filterNotNull()
    val parsed = collectGraphQlPageRepos(edges, hasRateLimitError, installedAppsDao, now)
    // The limit left the whole page unchecked, so the same page has to be asked for again.
    val repeatPage = hasRateLimitError && parsed.uncheckedCount == parsed.repositories.size
    val nextCursor = if (repeatPage) previousCursor else connection.pageInfo.endCursor
    return Result.success(
        StarredPage(
            page = page,
            repositories = parsed.repositories,
            hasMore = repeatPage || (connection.pageInfo.hasNextPage && !nextCursor.isNullOrBlank()),
            nextCursor = nextCursor,
            totalCount = connection.totalCount,
            scannedCount = edges.size,
            uncheckedCount = parsed.uncheckedCount,
            rateLimited = hasRateLimitError,
        ),
    )
}

private data class ParsedGraphQlPage(
    val repositories: List<StarredRepoModel>,
    val uncheckedCount: Int,
)

private fun resolveMissingConnectionError(
    envelope: GraphQlResponseEnvelope,
    errors: List<GraphQlError>,
    hasRateLimitError: Boolean,
): Throwable {
    val hasNotFoundError = errors.any { it.type.equals("NOT_FOUND", ignoreCase = true) }
    return when {
        hasRateLimitError -> buildGraphQlRateLimitException()
        hasNotFoundError || envelope.data != null -> UserNotFoundException()
        else -> IllegalStateException(errors.firstOrNull()?.message ?: "GraphQL error")
    }
}

private suspend fun collectGraphQlPageRepos(
    edges: List<GraphQlStarredEdge>,
    hasRateLimitError: Boolean,
    installedAppsDao: InstalledAppDao,
    now: Long,
): ParsedGraphQlPage {
    val repositories = mutableListOf<StarredRepoModel>()
    var uncheckedCount = 0
    for (edge in edges) {
        val node = edge.node
        val repoId = node?.databaseId
        if (node != null && repoId != null) {
            val isReleaseChecked = node.latestRelease != null || !hasRateLimitError
            if (!isReleaseChecked) uncheckedCount++
            repositories += buildGraphQlStarredRepo(edge, node, repoId, isReleaseChecked, installedAppsDao, now)
        }
    }
    return ParsedGraphQlPage(repositories = repositories, uncheckedCount = uncheckedCount)
}

private fun GraphQlRepoNode.installableRelease(): GraphQlReleaseNode? =
    latestRelease?.takeIf { release ->
        !release.isDraft &&
            !release.isPrerelease &&
            release.releaseAssets
                ?.nodes
                .orEmpty()
                .any { it != null && matchesAnyPlatformInstallerAsset(it.name) }
    }

@Suppress("LongParameterList")
private suspend fun buildGraphQlStarredRepo(
    edge: GraphQlStarredEdge,
    node: GraphQlRepoNode,
    repoId: Long,
    isReleaseChecked: Boolean,
    installedAppsDao: InstalledAppDao,
    now: Long,
): StarredRepoModel {
    val release = node.installableRelease()
    val firstInstalled = installedAppsDao.getAppsByRepoId(repoId).firstOrNull { !it.isPendingInstall }
    return StarredRepoModel(
        repoId = repoId,
        repoName = node.name,
        repoOwner = node.owner.login,
        repoOwnerAvatarUrl = node.owner.avatarUrl,
        repoDescription = node.description,
        primaryLanguage = node.primaryLanguage?.name,
        repoUrl = node.url,
        stargazersCount = node.stargazerCount,
        forksCount = node.forkCount,
        openIssuesCount = node.issues?.totalCount ?: 0,
        isInstalled = firstInstalled != null,
        installedPackageName = firstInstalled?.packageName,
        latestVersion = release?.tagName,
        latestReleaseUrl = release?.url,
        starredAt = edge.starredAt.toEpochMillisecondsOrNull(),
        addedAt = now,
        lastSyncedAt = now,
        isReleaseChecked = isReleaseChecked,
    )
}

private fun isGraphQlRateLimitError(error: GraphQlError): Boolean {
    val type = error.type.orEmpty().uppercase()
    val message = error.message.orEmpty().lowercase()
    return type == "RATE_LIMITED" ||
        type == "RESOURCE_LIMITS_EXCEEDED" ||
        "rate limit" in message
}

private fun buildGraphQlRateLimitException(): RateLimitException =
    RateLimitException(
        rateLimitInfo =
            RateLimitInfo(
                limit = 0,
                remaining = 0,
                resetTimestamp = 0L,
                resource = "graphql",
                retryAfterSeconds = GRAPHQL_RATE_LIMIT_RETRY_SECONDS,
            ),
    )

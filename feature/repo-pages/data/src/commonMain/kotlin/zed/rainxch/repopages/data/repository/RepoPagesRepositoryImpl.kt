package zed.rainxch.repopages.data.repository

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import zed.rainxch.core.data.network.GatewayNetworkRunner
import zed.rainxch.core.data.network.GitHubClientProvider
import zed.rainxch.core.data.network.HttpStatusException
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.data.scheduling.NetworkSource
import zed.rainxch.core.data.scheduling.NetworkTrafficClass
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.error.RateLimitException
import zed.rainxch.core.domain.model.error.RateLimitInfo
import zed.rainxch.core.domain.scheduling.TaskDemand
import zed.rainxch.repopages.data.dto.CreateCommentRequest
import zed.rainxch.repopages.data.dto.CreateIssueRequest
import zed.rainxch.repopages.data.dto.CreateReactionRequest
import zed.rainxch.repopages.data.dto.IssueCommentDto
import zed.rainxch.repopages.data.dto.IssueDto
import zed.rainxch.repopages.data.dto.PullRequestDto
import zed.rainxch.repopages.data.dto.RepoContentDto
import zed.rainxch.repopages.data.dto.SecurityAdvisoryDto
import zed.rainxch.repopages.data.mappers.toApiValue
import zed.rainxch.repopages.data.mappers.toIssueComment
import zed.rainxch.repopages.data.mappers.toIssueLabel
import zed.rainxch.repopages.data.mappers.toIssueState
import zed.rainxch.repopages.data.mappers.toRepoIssue
import zed.rainxch.repopages.data.mappers.toRepoPullRequest
import zed.rainxch.repopages.data.mappers.toSecurityAdvisory
import zed.rainxch.repopages.domain.model.IssueComment
import zed.rainxch.repopages.domain.model.IssueState
import zed.rainxch.repopages.domain.model.IssuesPage
import zed.rainxch.repopages.domain.model.RepoIssueDetail
import zed.rainxch.repopages.domain.model.RepoPullRequest
import zed.rainxch.repopages.domain.model.SecurityAdvisory
import zed.rainxch.repopages.domain.model.SecurityOverview
import zed.rainxch.repopages.domain.repository.RepoPagesRepository
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

class RepoPagesRepositoryImpl(
    private val clientProvider: GitHubClientProvider,
    private val logger: KomiStoreLogger,
    gateway: NetworkGateway? = null,
) : RepoPagesRepository {
    private val httpClient: HttpClient get() = clientProvider.client
    private val networkRunner = GatewayNetworkRunner(gateway)

    private suspend fun <T> githubHttp(
        operationId: String,
        userInitiated: Boolean = false,
        request: suspend () -> HttpResponse,
        decode: suspend (HttpResponse) -> T,
    ): T =
        networkRunner.runGithubHttp(
            owner = OWNER,
            operationId = operationId,
            source = NetworkSource.Details,
            trafficClass = NetworkTrafficClass.InteractiveUi,
            demand = TaskDemand.ForegroundNeeded,
            userInitiated = userInitiated,
            request = request,
            decode = decode,
        )

    override suspend fun getIssues(
        owner: String,
        repo: String,
        state: IssueState,
        page: Int,
    ): Result<IssuesPage> =
        withContext(Dispatchers.IO) {
            try {
                githubHttp(
                    operationId = "repo-issues:$owner/$repo:$page",
                    userInitiated = page == 1,
                    request = {
                        httpClient.get("/repos/$owner/$repo/issues") {
                            parameter("state", state.toApiValue())
                            parameter("per_page", PER_PAGE)
                            parameter("page", page)
                            parameter("sort", "created")
                            parameter("direction", "desc")
                        }
                    },
                    decode = { response ->
                        if (!response.status.isSuccess()) {
                            HttpStatusException
                                .fromResponse(response)
                                .toRateLimitExceptionOrNull()
                                ?.let { throw it }
                            Result.failure(
                                Exception("Failed to fetch issues: ${response.status.description}"),
                            )
                        } else {
                            val dtos: List<IssueDto> = response.body()
                            val issues = dtos.filter { it.pullRequest == null }.map { it.toRepoIssue() }
                            Result.success(IssuesPage(issues = issues, hasMore = dtos.size >= PER_PAGE))
                        }
                    },
                )
            } catch (e: RateLimitException) {
                Result.failure(e)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Failed to fetch issues for $owner/$repo: ${e.message}")
                Result.failure(e)
            }
        }

    override suspend fun getIssueDetail(
        owner: String,
        repo: String,
        number: Int,
    ): Result<RepoIssueDetail> =
        withContext(Dispatchers.IO) {
            try {
                coroutineScope {
                    val issueDeferred =
                        async {
                            githubHttp(
                                operationId = "repo-issue:$owner/$repo#$number",
                                userInitiated = true,
                                request = { httpClient.get("/repos/$owner/$repo/issues/$number") },
                                decode = { response ->
                                    if (!response.status.isSuccess()) {
                                        HttpStatusException
                                            .fromResponse(response)
                                            .toRateLimitExceptionOrNull()
                                            ?.let { throw it }
                                        Result.failure<IssueDto>(
                                            Exception("Failed to fetch issue: ${response.status.description}"),
                                        )
                                    } else {
                                        Result.success(response.body<IssueDto>())
                                    }
                                },
                            )
                        }
                    val commentsDeferred =
                        async {
                            githubHttp(
                                operationId = "repo-issue-comments:$owner/$repo#$number",
                                userInitiated = true,
                                request = {
                                    httpClient.get("/repos/$owner/$repo/issues/$number/comments") {
                                        parameter("per_page", COMMENTS_PER_PAGE)
                                    }
                                },
                                decode = { response ->
                                    if (response.status.isSuccess()) {
                                        response.body<List<IssueCommentDto>>().map { it.toIssueComment() }
                                    } else {
                                        emptyList()
                                    }
                                },
                            )
                        }

                    val issueDto = issueDeferred.await().getOrElse { return@coroutineScope Result.failure(it) }
                    val comments = commentsDeferred.await()

                    Result.success(issueDto.toRepoIssueDetail(comments))
                }
            } catch (e: RateLimitException) {
                Result.failure(e)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Failed to fetch issue $owner/$repo#$number: ${e.message}")
                Result.failure(e)
            }
        }

    private fun IssueDto.toRepoIssueDetail(comments: List<IssueComment>): RepoIssueDetail =
        RepoIssueDetail(
            number = number,
            title = title,
            state = state.toIssueState(),
            authorLogin = user?.login.orEmpty(),
            authorAvatarUrl = user?.avatarUrl,
            bodyMarkdown = body.orEmpty(),
            createdAt = createdAt,
            labels = labels.map { it.toIssueLabel() },
            comments = comments,
            reactionThumbsUp = reactions?.plusOne ?: 0,
        )

    override suspend fun getSecurityOverview(
        owner: String,
        repo: String,
    ): Result<SecurityOverview> =
        withContext(Dispatchers.IO) {
            try {
                coroutineScope {
                    val advisoriesDeferred = async { fetchAdvisories(owner, repo, userInitiated = true) }
                    val policyDeferred = async { fetchSecurityPolicy(owner, repo, userInitiated = true) }
                    val advisories = advisoriesDeferred.await()
                    val policy = policyDeferred.await()
                    if (advisories.isFailure && policy.isFailure) {
                        throw advisories.exceptionOrNull()
                            ?: policy.exceptionOrNull()
                            ?: IllegalStateException("Security overview unavailable")
                    }
                    Result.success(
                        SecurityOverview(
                            advisories = advisories.getOrDefault(emptyList()),
                            securityPolicyMarkdown = policy.getOrNull(),
                        ),
                    )
                }
            } catch (e: RateLimitException) {
                Result.failure(e)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Failed to fetch security overview for $owner/$repo: ${e.message}")
                Result.failure(e)
            }
        }

    private suspend fun fetchAdvisories(
        owner: String,
        repo: String,
        userInitiated: Boolean,
    ): Result<List<SecurityAdvisory>> =
        try {
            githubHttp(
                operationId = "repo-advisories:$owner/$repo",
                userInitiated = userInitiated,
                request = {
                    httpClient.get("/repos/$owner/$repo/security-advisories") {
                        parameter("per_page", PER_PAGE)
                        parameter("state", "published")
                    }
                },
                decode = { response ->
                    if (!response.status.isSuccess()) {
                        Result.failure(
                            Exception("Failed to fetch security advisories: ${response.status.description}"),
                        )
                    } else {
                        Result.success(
                            response.body<List<SecurityAdvisoryDto>>().map { it.toSecurityAdvisory() },
                        )
                    }
                },
            )
        } catch (e: RateLimitException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn("Failed to fetch advisories for $owner/$repo: ${e.message}")
            Result.failure(e)
        }

    @OptIn(ExperimentalEncodingApi::class)
    @Suppress("NestedBlockDepth")
    private suspend fun fetchSecurityPolicy(
        owner: String,
        repo: String,
        userInitiated: Boolean,
    ): Result<String?> {
        var lastFailure: Throwable? = null
        for (path in SECURITY_PATHS) {
            try {
                val decodedResult =
                    githubHttp(
                        operationId = "repo-security-policy:$owner/$repo:$path",
                        userInitiated = userInitiated,
                        request = { httpClient.get("/repos/$owner/$repo/contents/$path") },
                        decode = { response ->
                            if (!response.status.isSuccess()) {
                                Result.success<String?>(null)
                            } else {
                                val dto: RepoContentDto = response.body()
                                Result.success(
                                    dto.content
                                        ?.let { Base64.Mime.decode(it).decodeToString() }
                                        ?.takeIf { it.isNotBlank() },
                                )
                            }
                        },
                    )
                val decoded = decodedResult.getOrNull()
                if (decodedResult.isSuccess) {
                    if (decoded != null) return Result.success(decoded)
                } else {
                    lastFailure = decodedResult.exceptionOrNull()
                }
            } catch (e: RateLimitException) {
                throw e
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warn("Failed to read $path for $owner/$repo: ${e.message}")
                lastFailure = e
            }
        }
        return lastFailure?.let { Result.failure(it) } ?: Result.success(null)
    }

    override suspend fun addIssueComment(
        owner: String,
        repo: String,
        number: Int,
        body: String,
    ): Result<IssueComment> =
        withContext(Dispatchers.IO) {
            try {
                githubHttp(
                    operationId = "repo-comment:$owner/$repo#$number",
                    userInitiated = true,
                    request = {
                        httpClient.post("/repos/$owner/$repo/issues/$number/comments") {
                            contentType(ContentType.Application.Json)
                            setBody(CreateCommentRequest(body = body))
                        }
                    },
                    decode = { response ->
                        if (!response.status.isSuccess()) {
                            Result.failure(authAwareError(response.status.value, "Failed to post comment"))
                        } else {
                            Result.success(response.body<IssueCommentDto>().toIssueComment())
                        }
                    },
                )
            } catch (e: RateLimitException) {
                Result.failure(e)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Failed to post comment on $owner/$repo#$number: ${e.message}")
                Result.failure(e)
            }
        }

    override suspend fun createIssue(
        owner: String,
        repo: String,
        title: String,
        body: String,
    ): Result<Int> =
        withContext(Dispatchers.IO) {
            try {
                githubHttp(
                    operationId = "repo-create-issue:$owner/$repo",
                    userInitiated = true,
                    request = {
                        httpClient.post("/repos/$owner/$repo/issues") {
                            contentType(ContentType.Application.Json)
                            setBody(CreateIssueRequest(title = title, body = body))
                        }
                    },
                    decode = { response ->
                        if (!response.status.isSuccess()) {
                            Result.failure(authAwareError(response.status.value, "Failed to create issue"))
                        } else {
                            Result.success(response.body<IssueDto>().number)
                        }
                    },
                )
            } catch (e: RateLimitException) {
                Result.failure(e)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Failed to create issue on $owner/$repo: ${e.message}")
                Result.failure(e)
            }
        }

    override suspend fun reactToIssue(
        owner: String,
        repo: String,
        number: Int,
    ): Result<Boolean> = postReaction("/repos/$owner/$repo/issues/$number/reactions")

    override suspend fun reactToComment(
        owner: String,
        repo: String,
        commentId: Long,
    ): Result<Boolean> = postReaction("/repos/$owner/$repo/issues/comments/$commentId/reactions")

    private suspend fun postReaction(path: String): Result<Boolean> =
        withContext(Dispatchers.IO) {
            try {
                githubHttp(
                    operationId = "repo-reaction:$path",
                    userInitiated = true,
                    request = {
                        httpClient.post(path) {
                            contentType(ContentType.Application.Json)
                            setBody(CreateReactionRequest(content = "+1"))
                        }
                    },
                    decode = { response ->
                        if (response.status.isSuccess()) {
                            Result.success(response.status == HttpStatusCode.Created)
                        } else {
                            Result.failure(authAwareError(response.status.value, "Failed to add reaction"))
                        }
                    },
                )
            } catch (e: RateLimitException) {
                Result.failure(e)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    override suspend fun getPullRequests(
        owner: String,
        repo: String,
        state: IssueState,
        page: Int,
    ): Result<List<RepoPullRequest>> =
        withContext(Dispatchers.IO) {
            try {
                githubHttp(
                    operationId = "repo-pulls:$owner/$repo:$page",
                    userInitiated = page == 1,
                    request = {
                        httpClient.get("/repos/$owner/$repo/pulls") {
                            parameter("state", state.toApiValue())
                            parameter("per_page", PER_PAGE)
                            parameter("page", page)
                            parameter("sort", "created")
                            parameter("direction", "desc")
                        }
                    },
                    decode = { response ->
                        if (!response.status.isSuccess()) {
                            HttpStatusException
                                .fromResponse(response)
                                .toRateLimitExceptionOrNull()
                                ?.let { throw it }
                            Result.failure(
                                Exception("Failed to fetch pull requests: ${response.status.description}"),
                            )
                        } else {
                            Result.success(response.body<List<PullRequestDto>>().map { it.toRepoPullRequest() })
                        }
                    },
                )
            } catch (e: RateLimitException) {
                Result.failure(e)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Failed to fetch pull requests for $owner/$repo: ${e.message}")
                Result.failure(e)
            }
        }

    private fun authAwareError(
        statusCode: Int,
        fallback: String,
    ): Exception =
        when (statusCode) {
            401 -> Exception("Authentication required. Please sign in with GitHub.")
            403 -> Exception("$fallback (forbidden — you may lack permission or be rate-limited).")
            else -> Exception(fallback)
        }

    companion object {
        private const val OWNER = "RepoPagesRepository"
        private const val PER_PAGE = 30
        private const val COMMENTS_PER_PAGE = 100
        private val SECURITY_PATHS =
            listOf(
                "SECURITY.md",
                ".github/SECURITY.md",
                "docs/SECURITY.md",
            )
    }
}

private fun HttpStatusException.toRateLimitExceptionOrNull(): RateLimitException? {
    if (!isRateLimitedResponse) return null
    return RateLimitException(
        rateLimitInfo =
            RateLimitInfo(
                limit = limit ?: 0,
                remaining = remaining ?: 0,
                resetTimestamp = resetEpochSeconds ?: 0L,
                resource = "repo-pages",
                retryAfterSeconds = retryAfterSeconds,
                serverDateHeader = httpDateHeader,
                retryAfterHeader = retryAfterHeader,
            ),
    )
}

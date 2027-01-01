package zed.rainxch.core.data.repository

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.HttpRequestData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import zed.rainxch.core.data.local.db.AppDatabase
import zed.rainxch.core.data.local.db.DatabaseTestFixtures.inMemoryDatabase
import zed.rainxch.core.data.network.BackendApiClient
import zed.rainxch.core.data.network.BackendException
import zed.rainxch.core.data.network.BackendRateLimitTracker
import zed.rainxch.core.data.network.GatewayNetworkRunner
import zed.rainxch.core.data.network.gitHubJson
import zed.rainxch.core.data.scheduling.AdapterSignal
import zed.rainxch.core.data.scheduling.AuthFreezeLease
import zed.rainxch.core.data.scheduling.FakeTokenStore
import zed.rainxch.core.data.scheduling.NetworkAttemptContext
import zed.rainxch.core.data.scheduling.NetworkEgress
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.data.scheduling.NetworkGatewayConfig
import zed.rainxch.core.domain.model.error.RateLimitException
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.GatewayAccessDeniedException
import zed.rainxch.core.domain.scheduling.GatewayUiStatus
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PreviewMatchingAssetsFailureTest {
    @Test
    fun backend_http_success_without_installable_assets_returns_an_empty_matching_preview() =
        runBlocking {
            withPreviewRepo(backendBody = releasesJson(assetName = "notes.txt")) { repo, _, _ ->
                val preview = repo.previewMatchingAssets("acme", "app", null, false, false)

                assertTrue(preview.matchedAssets.isEmpty())
                assertEquals("1.0.0", preview.release?.tagName)
            }
        }

    @Test
    fun backend_http_success_with_no_releases_returns_an_empty_matching_preview() =
        runBlocking {
            withPreviewRepo(backendBody = "[]") { repo, _, _ ->
                val preview = repo.previewMatchingAssets("acme", "app", null, false, false)

                assertTrue(preview.matchedAssets.isEmpty())
                assertEquals(null, preview.release)
            }
        }

    @Test
    fun backend_gateway_denial_propagates_instead_of_looking_like_no_match() =
        runBlocking {
            val gateway =
                PreviewRecordingGateway(
                    deny = { context ->
                        if (context.operationId.startsWith("preview-rel")) {
                            NetworkGateway.Admission.FailFast(
                                code = FailureCode.AuthRequired,
                                reason = "test gateway denied",
                            )
                        } else {
                            null
                        }
                    },
                )
            withPreviewRepo(gateway = gateway) { repo, backend, github ->
                assertFailsWith<GatewayAccessDeniedException> {
                    repo.previewMatchingAssets("acme", "app", null, false, false)
                }
                assertTrue(backend.requests.isEmpty())
                assertTrue(github.requests.isEmpty())
            }
        }

    @Test
    fun backend_rate_limit_propagates_instead_of_looking_like_no_match() =
        runBlocking {
            val backend = PreviewBackendMock(status = HttpStatusCode.TooManyRequests)
            withPreviewRepo(backend = backend) { repo, _, _ ->
                assertFailsWith<RateLimitException> {
                    repo.previewMatchingAssets("acme", "app", null, false, false)
                }
            }
        }

    @Test
    fun signed_in_backend_404_falls_back_to_github_and_marks_next_hop() =
        runBlocking {
            val backend = PreviewBackendMock(status = HttpStatusCode.NotFound)
            val github = PreviewGitHubMock(status = HttpStatusCode.OK, body = "[]")
            val gateway = PreviewRecordingGateway()
            withPreviewRepo(
                token = "gho_token",
                backend = backend,
                github = github,
                gateway = gateway,
            ) { repo, _, _ ->
                val preview = repo.previewMatchingAssets("acme", "app", null, false, false)

                assertTrue(preview.matchedAssets.isEmpty())
                assertEquals(1, backend.requests.size)
                assertEquals(1, github.requests.size)
                val context = gateway.admitted.first { it.second.operationId == "preview-rel:acme/app" }.second
                assertTrue(context.hasNextHop)
                assertFalse(context.userInitiated.not())
            }
        }

    @Test
    fun signed_out_backend_404_does_not_fall_back_and_surfaces_the_error() =
        runBlocking {
            val backend = PreviewBackendMock(status = HttpStatusCode.NotFound)
            val github = PreviewGitHubMock(status = HttpStatusCode.OK, body = "[]")
            withPreviewRepo(
                token = null,
                backend = backend,
                github = github,
            ) { repo, _, _ ->
                assertFailsWith<BackendException> {
                    repo.previewMatchingAssets("acme", "app", null, false, false)
                }
                assertEquals(1, backend.requests.size)
                assertTrue(github.requests.isEmpty())
            }
        }

    @Test
    fun github_fallback_http_failure_propagates_instead_of_looking_like_no_match() =
        runBlocking {
            val backend = PreviewBackendMock(status = HttpStatusCode.NotFound)
            val github = PreviewGitHubMock(status = HttpStatusCode.NotFound, body = "")
            withPreviewRepo(
                token = "gho_token",
                backend = backend,
                github = github,
            ) { repo, _, _ ->
                assertFailsWith<Exception> {
                    repo.previewMatchingAssets("acme", "app", null, false, false)
                }
                assertEquals(1, github.requests.size)
            }
        }

    @Test
    fun signed_in_helper_reads_the_injected_token_store() =
        runBlocking {
            val gateway = PreviewRecordingGateway()

            assertTrue(GatewayNetworkRunner(gateway, FakeTokenStore("gho_token")).isGithubSignedIn())
            assertFalse(GatewayNetworkRunner(gateway, FakeTokenStore()).isGithubSignedIn())
            assertFalse(GatewayNetworkRunner(gateway, FakeTokenStore("   ")).isGithubSignedIn())
            assertFalse(GatewayNetworkRunner(gateway).isGithubSignedIn())
        }

    private suspend fun withPreviewRepo(
        token: String? = null,
        backend: PreviewBackendMock = PreviewBackendMock(),
        github: PreviewGitHubMock = PreviewGitHubMock(),
        gateway: PreviewRecordingGateway = PreviewRecordingGateway(),
        backendBody: String? = null,
        block: suspend (InstalledAppsRepositoryImpl, PreviewBackendMock, PreviewGitHubMock) -> Unit,
    ) {
        if (backendBody != null) {
            backend.setBody(backendBody)
        }
        val db = inMemoryDatabase()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val repo =
                testRepository(
                    db = db,
                    applicationScope = scope,
                    gateway = gateway,
                    tokenStore = FakeTokenStore(token),
                    backendApiClientOverride = backend.client,
                    httpClientOverride = github.client,
                )
            block(repo, backend, github)
        } finally {
            scope.cancel()
            db.close()
            backend.close()
            github.close()
            BackendRateLimitTracker.resetForTest()
        }
    }

    private fun releasesJson(assetName: String): String =
        """
        [
          {
            "id": 1,
            "tag_name": "1.0.0",
            "name": "1.0.0",
            "draft": false,
            "prerelease": false,
            "tarball_url": "https://example.com/tarball",
            "zipball_url": "https://example.com/zipball",
            "html_url": "https://github.com/acme/app/releases/tag/1.0.0",
            "published_at": "2026-01-01T00:00:00Z",
            "assets": [
              {
                "id": 2,
                "name": "$assetName",
                "size": 1024,
                "browser_download_url": "https://github.com/acme/app/releases/download/1.0.0/$assetName"
              }
            ]
          }
        ]
        """.trimIndent()
}

private class PreviewBackendMock(
    status: HttpStatusCode = HttpStatusCode.OK,
) : AutoCloseable {
    val requests = CopyOnWriteArrayList<String>()
    private var status: HttpStatusCode = status
    private var body: String = "[]"

    fun setBody(value: String) {
        body = value
    }

    val client =
        BackendApiClient(
            proxyConfigFlow = MutableStateFlow(OFFLINE_PROXY),
            tokenStore = FakeTokenStore(),
            clientFactory = {
                HttpClient(
                    MockEngine { request ->
                        requests += request.url.encodedPathAndQuery
                        respond(
                            content = body,
                            status = status,
                            headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                        )
                    },
                )
            },
        )

    override fun close() {
        client.close()
    }
}

private class PreviewGitHubMock(
    status: HttpStatusCode = HttpStatusCode.OK,
    body: String = "[]",
) : AutoCloseable {
    val requests = CopyOnWriteArrayList<String>()
    private val status = status
    private val body = body

    val client =
        HttpClient(
            MockEngine { request ->
                requests += request.url.encodedPathAndQuery
                respond(
                    content = body,
                    status = status,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
            },
        ) {
            install(ContentNegotiation) {
                json(gitHubJson)
            }
            defaultRequest {
                url("https://api.github.com")
            }
            expectSuccess = false
        }

    override fun close() {
        client.close()
    }
}

private class PreviewRecordingGateway(
    private val deny: (NetworkAttemptContext) -> NetworkGateway.Admission.FailFast? = { null },
) : NetworkGateway {
    override val config = NetworkGatewayConfig()
    override val availabilitySignals = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
    override val statusFlow = MutableStateFlow(GatewayUiStatus())
    override val networkGeneration = 0L
    val admitted = CopyOnWriteArrayList<Pair<NetworkEgress, NetworkAttemptContext>>()
    private val nextLeaseId = AtomicLong(1L)

    override suspend fun admit(
        egress: NetworkEgress,
        context: NetworkAttemptContext,
    ): NetworkGateway.Admission {
        admitted += egress to context
        val denied = deny(context)
        val anonGithub =
            egress.host == zed.rainxch.core.data.scheduling.UpdateEgress.GITHUB_HOST &&
                egress.credentialGroup.endsWith(":anon")
        return when {
            denied != null -> denied
            anonGithub -> NetworkGateway.Admission.FailFast(FailureCode.AuthRequired, reason = "anonymousGithubDisabled")
            else -> NetworkGateway.Admission.Grant(NetworkGateway.Lease(nextLeaseId.getAndIncrement()))
        }
    }

    override suspend fun release(lease: NetworkGateway.Lease) = Unit

    override suspend fun reportSignal(
        egress: NetworkEgress,
        signal: AdapterSignal,
        context: NetworkAttemptContext?,
    ) = Unit

    override suspend fun acquireAuthFreeze(
        scope: AuthFreezeLease.Scope,
        timeoutMs: Long,
    ): AuthFreezeLease = throw UnsupportedOperationException()

    override suspend fun onNetworkGenerationChanged() = Unit

    override suspend fun resetSoftState() = Unit

    override suspend fun updateConfig(config: NetworkGatewayConfig): Boolean = false
}

package zed.rainxch.core.data.network

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeoutCapability
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import zed.rainxch.core.data.download.RecordingGateway
import zed.rainxch.core.data.network.interceptor.RateLimitInterceptor
import zed.rainxch.core.data.scheduling.AdapterSignal
import zed.rainxch.core.data.scheduling.FakeHostTokenRepository
import zed.rainxch.core.data.scheduling.FakeRateLimitRepository
import zed.rainxch.core.data.scheduling.FakeTokenStore
import zed.rainxch.core.data.scheduling.NetworkSource
import zed.rainxch.core.domain.model.error.RateLimitException
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.scheduling.FailureCode
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock

@Suppress("LargeClass", "LongMethod", "MagicNumber", "CyclomaticComplexMethod")
class RateLimitMetadataTest {
    @AfterTest
    fun tearDown() {
        BackendRateLimitTracker.resetForTest()
    }

    @Test
    fun rate_limit_interceptor_throws_for_403_with_positive_remaining_and_retry_after() =
        runBlocking {
            val repository = FakeRateLimitRepository()
            val client =
                HttpClient(
                    MockEngine {
                        respond(
                            content = "",
                            status = HttpStatusCode.Forbidden,
                            headers =
                                headersOf(
                                    "X-RateLimit-Limit" to listOf("60"),
                                    "X-RateLimit-Remaining" to listOf("7"),
                                    "X-RateLimit-Reset" to listOf("1900000000"),
                                    "Retry-After" to listOf("Wed, 21 Oct 2015 07:28:00 GMT"),
                                    HttpHeaders.Date to listOf("Wed, 21 Oct 2015 07:27:00 GMT"),
                                ),
                        )
                    },
                ) {
                    install(RateLimitInterceptor) {
                        rateLimitRepository = repository
                    }
                    expectSuccess = false
                }
            try {
                val error = assertFailsWith<RateLimitException> { client.get("https://api.github.com/repos/a/b") }
                assertEquals(7, error.rateLimitInfo.remaining)
                assertEquals("Wed, 21 Oct 2015 07:28:00 GMT", error.rateLimitInfo.retryAfterHeader)
                assertNull(error.rateLimitInfo.retryAfterSeconds)
                assertEquals("Wed, 21 Oct 2015 07:27:00 GMT", error.rateLimitInfo.serverDateHeader)
                assertTrue(repository.getCurrentRateLimit() != null)

                val signal = GatewayNetworkRunner.classifyThrowableSignal(error)
                val rateLimited = assertIs<AdapterSignal.RateLimited>(signal)
                assertEquals("Wed, 21 Oct 2015 07:28:00 GMT", rateLimited.retryAfterHeader)
                assertEquals("Wed, 21 Oct 2015 07:27:00 GMT", rateLimited.httpDateHeader)
            } finally {
                client.close()
            }
        }

    @Test
    fun rate_limit_interceptor_does_not_throw_for_plain_403_even_with_quota_headers() =
        runBlocking {
            val repository = FakeRateLimitRepository()
            val client =
                HttpClient(
                    MockEngine {
                        respond(
                            content = "forbidden",
                            status = HttpStatusCode.Forbidden,
                            headers =
                                headersOf(
                                    "X-RateLimit-Limit" to listOf("60"),
                                    "X-RateLimit-Remaining" to listOf("7"),
                                    "X-RateLimit-Reset" to listOf("1900000000"),
                                ),
                        )
                    },
                ) {
                    install(RateLimitInterceptor) {
                        rateLimitRepository = repository
                    }
                    expectSuccess = false
                }
            try {
                val response = client.get("https://api.github.com/repos/a/b")
                assertEquals(HttpStatusCode.Forbidden, response.status)
                assertEquals(7, repository.getCurrentRateLimit()?.remaining)
            } finally {
                client.close()
            }
        }

    @Test
    fun rate_limit_interceptor_throws_for_429_with_http_date_retry_after() =
        runBlocking {
            val repository = FakeRateLimitRepository()
            val client =
                HttpClient(
                    MockEngine {
                        respond(
                            content = "",
                            status = HttpStatusCode.TooManyRequests,
                            headers =
                                headersOf(
                                    HttpHeaders.RetryAfter to listOf("Wed, 21 Oct 2015 07:28:00 GMT"),
                                    HttpHeaders.Date to listOf("Wed, 21 Oct 2015 07:27:00 GMT"),
                                ),
                        )
                    },
                ) {
                    install(RateLimitInterceptor) {
                        rateLimitRepository = repository
                    }
                    expectSuccess = false
                }
            try {
                val error = assertFailsWith<RateLimitException> { client.get("https://api.github.com/repos/a/b") }
                assertEquals("Wed, 21 Oct 2015 07:28:00 GMT", error.rateLimitInfo.retryAfterHeader)
                assertEquals(0, error.rateLimitInfo.remaining)
            } finally {
                client.close()
            }
        }

    @Test
    fun execute_request_retains_rate_limit_metadata_on_http_status_failure() =
        runBlocking {
            val client =
                HttpClient(
                    MockEngine {
                        respond(
                            content = "",
                            status = HttpStatusCode.Forbidden,
                            headers =
                                headersOf(
                                    "X-RateLimit-Limit" to listOf("60"),
                                    "X-RateLimit-Remaining" to listOf("0"),
                                    "X-RateLimit-Reset" to listOf("1900000000"),
                                    HttpHeaders.RetryAfter to listOf("45"),
                                    HttpHeaders.Date to listOf("Wed, 21 Oct 2015 07:27:00 GMT"),
                                ),
                        )
                    },
                ) {
                    expectSuccess = false
                }
            try {
                val result: Result<String> = client.executeRequest { get("https://api.github.com/repos/a/b") }
                val failure = assertIs<HttpStatusException>(result.exceptionOrNull())
                assertTrue(failure.isRateLimitedResponse)
                val signal = assertIs<AdapterSignal.RateLimited>(GatewayNetworkRunner.classifyThrowableSignal(failure))
                assertEquals("45", signal.retryAfterHeader)
                assertEquals(45L, signal.retryAfterSeconds)
                assertEquals(1_900_000_000L, signal.resetEpochSeconds)
                assertEquals("Wed, 21 Oct 2015 07:27:00 GMT", signal.httpDateHeader)
            } finally {
                client.close()
            }
        }

    @Test
    fun backend_429_retry_after_body_is_parsed_without_content_length() =
        runBlocking {
            val client =
                HttpClient(
                    MockEngine {
                        respond(
                            content = ByteReadChannel("""{"error":"rate_limited","retry_after":42}"""),
                            status = HttpStatusCode.TooManyRequests,
                        )
                    },
                )
            try {
                val response = client.get("https://api.backend.test/v1/releases/a/b")
                val error = response.toRateLimitedException()
                assertEquals(42L, error.retryAfterSeconds)
                assertEquals(42L, BackendRateLimitTracker.snapshot().retryAfterHeader?.toLongOrNull())
                assertTrue(BackendRateLimitTracker.snapshot().isRateLimited)
            } finally {
                client.close()
            }
        }

    @Test
    fun the_refresh_limit_of_one_repo_does_not_pause_the_backend() =
        runBlocking {
            var body = ""
            val api =
                BackendApiClient(
                    proxyConfigFlow = MutableStateFlow(ProxyConfig.None),
                    tokenStore = FakeTokenStore(),
                    clientFactory = { HttpClient(MockEngine { respond(body, HttpStatusCode.TooManyRequests) }) },
                )
            try {
                for (tag in listOf("cooldown", "budget_exhausted")) {
                    body = """{"error":"$tag","retry_after":90}"""
                    val error = api.refreshRepo("a", "b").exceptionOrNull()
                    assertIs<AdapterSignal.SoftGlitch>(GatewayNetworkRunner.classifyThrowableSignal(assertNotNull(error)))
                }
                delay(50L)
                assertFalse(BackendRateLimitTracker.snapshot().isRateLimited)

                body = """{"error":"rate_limited","retry_after":90}"""
                assertIs<RateLimitedException>(api.refreshRepo("a", "b").exceptionOrNull())
                assertTrue(BackendRateLimitTracker.snapshot().isRateLimited)
            } finally {
                api.close()
            }
        }

    @Test
    fun backend_429_preserves_http_date_header_and_domain_conversion_uses_resolver() =
        runBlocking {
            val nowSec = Clock.System.now().epochSeconds
            val error =
                assertFailsWith<RateLimitException> {
                    shouldFallbackToGithubOrRethrow(
                        RateLimitedException(
                            retryAfterHeader = "Wed, 21 Oct 2015 07:28:00 GMT",
                            httpDateHeader = "Wed, 21 Oct 2015 07:27:00 GMT",
                        ),
                        isSignedIn = false,
                    )
                }
            assertEquals(0, error.rateLimitInfo.remaining)
            assertEquals("Wed, 21 Oct 2015 07:28:00 GMT", error.rateLimitInfo.retryAfterHeader)
            assertEquals("Wed, 21 Oct 2015 07:27:00 GMT", error.rateLimitInfo.serverDateHeader)
            assertTrue(
                error.rateLimitInfo.resetTimestamp > nowSec,
                "HTTP-date Retry-After must not collapse into an already-expired reset timestamp",
            )
        }

    @Test
    fun forgejo_client_returns_http_status_429_without_touching_the_github_rate_limit_repository() =
        runBlocking {
            val repository = FakeRateLimitRepository()
            val baseClient =
                HttpClient(
                    MockEngine {
                        respond(
                            content = "",
                            status = HttpStatusCode.TooManyRequests,
                            headers =
                                headersOf(
                                    HttpHeaders.RetryAfter to listOf("120"),
                                    HttpHeaders.Date to listOf("Wed, 21 Oct 2015 07:27:00 GMT"),
                                ),
                        )
                    },
                ) {
                    expectSuccess = false
                }
            val client =
                ForgejoApiClient.createForTesting(
                    host = "codeberg.org",
                    baseClient = baseClient,
                    hostTokenRepository = FakeHostTokenRepository(),
                    rateLimitRepository = repository,
                )
            try {
                val failure = client.getReleases("owner", "repo").exceptionOrNull()
                val error = assertIs<HttpStatusException>(failure)
                assertEquals(429, error.statusCode)
                assertEquals(120L, error.retryAfterSeconds)
                assertEquals("120", error.retryAfterHeader)
                assertEquals("Wed, 21 Oct 2015 07:27:00 GMT", error.httpDateHeader)
                assertNull(repository.getCurrentRateLimit())
            } finally {
                client.close()
                baseClient.close()
            }
        }

    @Test
    fun forgejo_client_keeps_http_date_retry_after_in_http_status_exception() =
        runBlocking {
            val repository = FakeRateLimitRepository()
            val baseClient =
                HttpClient(
                    MockEngine {
                        respond(
                            content = "",
                            status = HttpStatusCode.TooManyRequests,
                            headers =
                                headersOf(
                                    HttpHeaders.RetryAfter to listOf("Wed, 21 Oct 2015 07:28:00 GMT"),
                                    HttpHeaders.Date to listOf("Wed, 21 Oct 2015 07:27:00 GMT"),
                                ),
                        )
                    },
                ) {
                    expectSuccess = false
                }
            val client =
                ForgejoApiClient.createForTesting(
                    host = "codeberg.org",
                    baseClient = baseClient,
                    hostTokenRepository = FakeHostTokenRepository(),
                )
            try {
                val failure = client.getReleases("owner", "repo").exceptionOrNull()
                val error = assertIs<HttpStatusException>(failure)
                assertEquals("Wed, 21 Oct 2015 07:28:00 GMT", error.retryAfterHeader)
                assertNull(error.retryAfterSeconds)
                assertEquals("Wed, 21 Oct 2015 07:27:00 GMT", error.httpDateHeader)
                assertNull(repository.getCurrentRateLimit())
            } finally {
                client.close()
                baseClient.close()
            }
        }

    @Test
    fun github_requests_do_not_wait_forever_for_an_answer() =
        runBlocking {
            var timeouts: HttpTimeoutConfig? = null
            val baseClient =
                HttpClient(
                    MockEngine { request ->
                        timeouts = request.getCapabilityOrNull(HttpTimeoutCapability)
                        respond("{}", HttpStatusCode.OK)
                    },
                )
            val client =
                createGitHubHttpClientForTesting(
                    baseClient = baseClient,
                    tokenStore = FakeTokenStore("gho_token"),
                    rateLimitRepository = FakeRateLimitRepository(),
                )
            try {
                client.get("https://api.github.com/repos/a/b")
                assertEquals(30_000L, timeouts?.socketTimeoutMillis)
                assertEquals(120_000L, timeouts?.requestTimeoutMillis)
            } finally {
                client.close()
                baseClient.close()
            }
        }

    @Test
    fun github_client_sends_one_http_attempt_per_gateway_admission() =
        runBlocking {
            val engineCalls = AtomicInteger(0)
            val baseClient =
                HttpClient(
                    MockEngine {
                        engineCalls.incrementAndGet()
                        respond("upstream down", HttpStatusCode.InternalServerError)
                    },
                )
            val client =
                createGitHubHttpClientForTesting(
                    baseClient = baseClient,
                    tokenStore = FakeTokenStore("gho_token"),
                    rateLimitRepository = FakeRateLimitRepository(),
                )
            val gateway = RecordingGateway()
            val runner = GatewayNetworkRunner(gateway)
            try {
                val error =
                    assertFailsWith<HttpStatusException> {
                        runner.runGithub(
                            owner = "HomeRepo",
                            operationId = "single-attempt",
                            source = NetworkSource.Browse,
                            isSignedInOverride = true,
                        ) {
                            client
                                .executeRequest<String> {
                                    get("https://api.github.com/repos/a/b")
                                }.getOrThrow()
                        }
                    }
                assertEquals(500, error.statusCode)
                assertEquals(1, engineCalls.get(), "gateway clients must not add Ktor retries inside a lease")
                assertEquals(1, gateway.admitted.size)
                assertEquals(1, gateway.signals.size)
                assertIs<AdapterSignal.HardFail>(gateway.signals.single().second)
                Unit
            } finally {
                client.close()
                baseClient.close()
            }
        }

    @Test
    fun forgejo_client_repeats_a_read_after_a_server_error_within_one_gateway_admission() =
        runBlocking {
            val engineCalls = AtomicInteger(0)
            val baseClient =
                HttpClient(
                    MockEngine {
                        if (engineCalls.incrementAndGet() == 1) {
                            respond("upstream down", HttpStatusCode.InternalServerError)
                        } else {
                            respond("[]", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                        }
                    },
                ) {
                    expectSuccess = false
                }
            val client =
                ForgejoApiClient.createForTesting(
                    host = "codeberg.org",
                    baseClient = baseClient,
                    hostTokenRepository = FakeHostTokenRepository(),
                )
            val gateway = RecordingGateway()
            val runner = GatewayNetworkRunner(gateway)
            try {
                val result =
                    runner.runForgejoResult(
                        host = "codeberg.org",
                        owner = "UpdateTasks",
                        operationId = "forgejo-read",
                        source = NetworkSource.UpdateCheck,
                    ) {
                        client.getReleases("owner", "repo")
                    }
                assertTrue(result.isSuccess)
                assertEquals(2, engineCalls.get())
                assertEquals(1, gateway.admitted.size)
                assertIs<AdapterSignal.Ok>(gateway.signals.single().second)

                engineCalls.set(0)
                assertTrue(client.searchRepositories("app", repeatOnFailure = false).isFailure)
                assertEquals(1, engineCalls.get())
            } finally {
                client.close()
                baseClient.close()
            }
        }

    @Test
    fun failed_rate_limit_interceptor_does_not_leak_response_before_next_request() =
        runBlocking {
            val repository = FakeRateLimitRepository()
            val calls = AtomicInteger(0)
            val client =
                HttpClient(
                    MockEngine {
                        calls.incrementAndGet()
                        if (calls.get() == 1) {
                            respond(
                                content = "limited",
                                status = HttpStatusCode.TooManyRequests,
                                headers = headersOf(HttpHeaders.RetryAfter to listOf("5")),
                            )
                        } else {
                            respond("ok", HttpStatusCode.OK)
                        }
                    },
                ) {
                    install(RateLimitInterceptor) {
                        rateLimitRepository = repository
                    }
                    expectSuccess = false
                }
            try {
                assertFailsWith<RateLimitException> { client.get("https://api.github.com/repos/a/b") }
                val second = client.get("https://api.github.com/repos/a/b").bodyAsText()
                assertEquals("ok", second)
            } finally {
                client.close()
            }
        }
}

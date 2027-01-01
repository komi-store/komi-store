package zed.rainxch.core.data.network

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import zed.rainxch.core.data.network.interceptor.RateLimitInterceptor
import zed.rainxch.core.domain.model.error.RateLimitException
import zed.rainxch.core.domain.model.error.RateLimitInfo
import zed.rainxch.core.domain.repository.RateLimitRepository
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class RateLimitInterceptorTest {
    private val limits = RecordingRateLimitRepository()
    private val client =
        HttpClient(
            MockEngine {
                respond(
                    content = "",
                    status = HttpStatusCode.Forbidden,
                    headers =
                        headersOf(
                            "X-RateLimit-Limit" to listOf("10"),
                            "X-RateLimit-Remaining" to listOf("0"),
                            "X-RateLimit-Reset" to listOf("4102444800"),
                            "X-RateLimit-Resource" to listOf("search"),
                        ),
                )
            },
        ) {
            install(RateLimitInterceptor) { rateLimitRepository = limits }
        }

    @Test
    fun a_used_up_limit_is_announced() =
        runBlocking {
            assertFailsWith<RateLimitException> { client.get(SEARCH_URL) }

            assertEquals(listOf(true), limits.notified)
        }

    @Test
    fun a_background_request_records_a_used_up_limit_without_announcing_it() =
        runBlocking {
            withContext(BackgroundRequest()) {
                assertFailsWith<RateLimitException> { client.get(SEARCH_URL) }
            }

            assertEquals(listOf(false), limits.notified)
            assertEquals("search", limits.getCurrentRateLimit()?.resource)
        }

    @Test
    fun a_check_the_user_joined_announces_a_used_up_limit() =
        runBlocking {
            withContext(BackgroundRequest(isActive = { false })) {
                assertFailsWith<RateLimitException> { client.get(SEARCH_URL) }
            }

            assertEquals(listOf(true), limits.notified)
        }

    private class RecordingRateLimitRepository : RateLimitRepository {
        val notified = mutableListOf<Boolean>()
        private val state = MutableStateFlow<RateLimitInfo?>(null)

        override val rateLimitState: StateFlow<RateLimitInfo?> = state

        override val rateLimitExhaustedEvent: SharedFlow<RateLimitInfo> = MutableSharedFlow()

        override fun updateRateLimit(
            rateLimitInfo: RateLimitInfo?,
            notifyExhausted: Boolean,
        ) {
            state.value = rateLimitInfo
            notified += notifyExhausted
        }

        override fun getCurrentRateLimit(): RateLimitInfo? = state.value

        override fun isCurrentlyLimited(): Boolean = state.value?.isCurrentlyLimited() == true

        override fun clear() {
            state.value = null
        }
    }

    private companion object {
        const val SEARCH_URL = "https://api.github.com/search/repositories"
    }
}

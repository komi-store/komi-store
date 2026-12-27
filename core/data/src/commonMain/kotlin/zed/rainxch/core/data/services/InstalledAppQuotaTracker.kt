package zed.rainxch.core.data.services

import co.touchlab.kermit.Logger
import io.ktor.http.Headers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import zed.rainxch.core.data.data_source.TokenStore
import zed.rainxch.core.domain.model.error.RateLimitInfo
import zed.rainxch.core.domain.repository.RateLimitRepository
import kotlin.time.Clock

internal class CoreBudgetExhausted : Exception()

@Suppress("TooManyFunctions")
internal class InstalledAppQuotaTracker(
    private val rateLimitRepository: RateLimitRepository,
    private val tokenStore: TokenStore,
) {
    private var lastSearchAt = 0L
    private var coreRemaining: Int? = null
    private var coreResetAt: Long = 0L
    private var searchRemaining: Int? = null
    private var searchResetAt: Long = 0L

    fun syncFromRepository() {
        val info = rateLimitRepository.getCurrentRateLimit() ?: return
        applyRateLimitInfo(info)
    }

    fun applyRateLimitInfo(info: RateLimitInfo) {
        val nowSec = nowMillis() / MILLIS_PER_SECOND
        if (info.resetTimestamp in 1..nowSec) return
        when (info.resource) {
            RESOURCE_CORE -> setCore(info.remaining, info.resetTimestamp)
            RESOURCE_SEARCH -> setSearch(info.remaining, info.resetTimestamp)
        }
    }

    fun noteRateLimitExhausted(info: RateLimitInfo) {
        when (info.resource) {
            RESOURCE_CORE -> setCore(0, info.resetTimestamp)
            RESOURCE_SEARCH -> setSearch(0, info.resetTimestamp)
        }
    }

    fun noteRateLimit(
        headers: Headers,
        fallbackResource: String,
    ) {
        val remaining = headers[HEADER_REMAINING]?.toIntOrNull() ?: return
        val reset = headers[HEADER_RESET]?.toLongOrNull() ?: 0L
        val resource = headers[HEADER_RESOURCE] ?: fallbackResource
        when (resource) {
            RESOURCE_CORE -> setCore(remaining, reset)
            RESOURCE_SEARCH -> setSearch(remaining, reset)
        }
    }

    fun canSpendCoreRequest(): Boolean {
        val nowSec = nowMillis() / MILLIS_PER_SECOND
        if (coreResetAt > 0L && nowSec >= coreResetAt) {
            coreRemaining = null
            coreResetAt = 0L
        }
        val remaining = coreRemaining ?: return true
        return remaining > CORE_QUOTA_RESERVE
    }

    suspend fun awaitSearchBudget() {
        while (true) {
            currentCoroutineContext().ensureActive()
            val nowSec = nowMillis() / MILLIS_PER_SECOND
            val remaining = searchRemaining
            val resetAt = searchResetAt
            if (remaining == null || resetAt in 1..nowSec) {
                if (remaining != null) clearSearch()
                return
            }
            if (remaining > SEARCH_QUOTA_RESERVE) return
            val waitMs = (resetAt - nowSec) * MILLIS_PER_SECOND + RETRY_ONE_SECOND_MS
            if (waitMs > MAX_SEARCH_WAIT_MS) throw CoreBudgetExhausted()
            Logger.i { "Installed app recognizer waiting ${waitMs}ms for search quota reset" }
            delay(waitMs)
            clearSearch()
        }
    }

    suspend fun throttleSearch() {
        val spacing = searchSpacingMs()
        val last = lastSearchAt
        if (last != 0L) {
            val remaining = spacing - (nowMillis() - last)
            if (remaining > 0) delay(remaining)
        }
        lastSearchAt = nowMillis()
    }

    private fun setCore(
        remaining: Int,
        resetAt: Long,
    ) {
        coreRemaining = remaining
        coreResetAt = resetAt
    }

    private fun setSearch(
        remaining: Int,
        resetAt: Long,
    ) {
        searchRemaining = remaining
        searchResetAt = resetAt
    }

    private fun clearSearch() {
        searchRemaining = null
        searchResetAt = 0L
    }

    private suspend fun searchSpacingMs(): Long =
        try {
            if (tokenStore.currentToken()?.accessToken?.isNotBlank() == true) {
                SIGNED_IN_SEARCH_SPACING_MS
            } else {
                ANONYMOUS_SEARCH_SPACING_MS
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            ANONYMOUS_SEARCH_SPACING_MS
        }

    companion object {
        const val RESOURCE_CORE = "core"
        const val RESOURCE_SEARCH = "search"
        const val HEADER_LIMIT = "X-RateLimit-Limit"
        const val HEADER_REMAINING = "X-RateLimit-Remaining"
        const val HEADER_RESET = "X-RateLimit-Reset"
        const val HEADER_RESOURCE = "X-RateLimit-Resource"
        const val CORE_QUOTA_RESERVE = 15
        const val SEARCH_QUOTA_RESERVE = 3
        const val MAX_SEARCH_WAIT_MS = 90_000L
        const val MILLIS_PER_SECOND = 1000L
        const val RETRY_ONE_SECOND_MS = 1_000L
        const val DEFAULT_SEARCH_BACKOFF_SECONDS = 60L
        const val ANONYMOUS_SEARCH_SPACING_MS = 6_500L
        const val SIGNED_IN_SEARCH_SPACING_MS = 2_200L
    }
}

internal fun nowMillis(): Long = Clock.System.now().toEpochMilliseconds()

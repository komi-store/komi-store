package zed.rainxch.core.data.network

import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import kotlin.coroutines.cancellation.CancellationException

// Releases the response body/channel for non-success or discarded responses so the connection
// cannot outlive the gateway lease that admitted it.
internal suspend fun HttpResponse.discardBody() {
    try {
        bodyAsChannel().cancel(null)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // The body is already consumed, closed, or not backed by a live channel.
    }
}

internal suspend fun <T> HttpResponse.failAfterDiscard(error: Exception): Result<T> {
    discardBody()
    return Result.failure(error)
}

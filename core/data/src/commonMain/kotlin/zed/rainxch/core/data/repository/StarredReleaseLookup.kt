package zed.rainxch.core.data.repository

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

private const val STARRED_WORKERS = 25
private const val RELEASE_TIMEOUT_MS = 15_000L

internal suspend fun <T, R : Any> List<T>.lookupStarredReleases(
    timeoutMs: Long = RELEASE_TIMEOUT_MS,
    lookup: suspend (T) -> R?,
): List<R?> =
    coroutineScope {
        // A semaphore around one async per star still allocates a waiting coroutine for every repo.
        val next = Mutex()
        var cursor = 0
        val releases = MutableList<R?>(size) { null }
        List(minOf(size, STARRED_WORKERS)) {
            async {
                while (true) {
                    ensureActive()
                    val index = next.withLock { cursor++ }
                    if (index >= size) break
                    releases[index] = withTimeoutOrNull(timeoutMs) { lookup(get(index)) }
                }
            }
        }.awaitAll()
        releases
    }

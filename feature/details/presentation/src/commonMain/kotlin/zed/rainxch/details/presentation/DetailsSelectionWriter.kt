package zed.rainxch.details.presentation

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.model.account.github.GithubRelease
import kotlin.coroutines.cancellation.CancellationException

internal data class DetailsSelection(
    val packageName: String,
    val release: GithubRelease,
    val asset: GithubAsset,
)

@Suppress("TooGenericExceptionCaught")
internal class LatestSelectionWriter<T>(
    private val scope: CoroutineScope,
    private val write: suspend (T) -> Unit,
    private val onError: (T, Exception) -> Unit,
) {
    private val mutex = Mutex()
    private var generation = 0L

    fun submit(
        value: T,
        beforeWrite: suspend () -> Unit = {},
    ): Job {
        val ticket = ++generation
        return scope.launch {
            mutex.withLock {
                if (ticket != generation) return@withLock
                try {
                    beforeWrite()
                    if (ticket != generation) return@withLock
                    write(value)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    onError(value, e)
                }
            }
        }
    }
}

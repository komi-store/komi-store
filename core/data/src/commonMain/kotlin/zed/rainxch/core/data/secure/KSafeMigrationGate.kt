package zed.rainxch.core.data.secure

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

internal class KSafeMigrationGate(
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    migrate: suspend () -> Unit,
) {
    private val done = CompletableDeferred<Unit>()

    init {
        scope.launch {
            try {
                migrate()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                // Best-effort migration: unblock readers even if legacy storage cannot be read.
            } finally {
                done.complete(Unit)
            }
        }
    }

    suspend fun await() {
        done.await()
    }
}

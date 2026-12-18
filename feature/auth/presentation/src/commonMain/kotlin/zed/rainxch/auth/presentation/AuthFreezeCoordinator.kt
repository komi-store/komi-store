package zed.rainxch.auth.presentation

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import zed.rainxch.core.domain.scheduling.AuthFreezeController
import zed.rainxch.core.domain.scheduling.AuthFreezeHandle

internal class AuthFreezeCoordinator(
    private val controller: AuthFreezeController?,
    private val releaseScope: CoroutineScope,
) {
    private val mutex = Mutex()
    private var activeHandle: AuthFreezeHandle? = null
    private var desiredActive = false

    suspend fun acquireIfNeeded() {
        val ctrl = controller ?: return
        val needAcquire =
            mutex.withLock {
                desiredActive = true
                activeHandle?.isActive != true
            }
        if (!needAcquire) return
        val acquired = ctrl.acquireAuthFreeze()
        val stale =
            mutex.withLock {
                if (!desiredActive || activeHandle?.isActive == true) {
                    true
                } else {
                    activeHandle = acquired
                    false
                }
            }
        if (stale) {
            withContext(NonCancellable) {
                acquired.release()
            }
        }
    }

    suspend fun releaseNow() {
        val toRelease =
            mutex.withLock {
                desiredActive = false
                val current = activeHandle
                activeHandle = null
                current
            }
        if (toRelease != null) {
            withContext(NonCancellable) {
                toRelease.release()
            }
        }
    }

    fun releaseAsync() {
        releaseScope.launch(NonCancellable) {
            releaseNow()
        }
    }
}

package zed.rainxch.core.data.services

import co.touchlab.kermit.Logger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import zed.rainxch.core.domain.system.SystemInstallSerializer

class DefaultSystemInstallSerializer : SystemInstallSerializer {
    private val pending = MutableStateFlow<String?>(null)

    override suspend fun awaitFreeAndMarkPending(
        packageName: String,
        timeoutMs: Long,
    ) {
        val initiallyHeldBy = pending.value
        if (timeoutMs <= 0L) {
            if (initiallyHeldBy != null) {
                Logger.i { "SystemInstallSerializer: $packageName claimed the gate from $initiallyHeldBy" }
            }
            pending.value = packageName
            return
        }
        if (initiallyHeldBy != null) {
            Logger.i {
                "SystemInstallSerializer: $packageName waiting for $initiallyHeldBy to clear " +
                    "(timeout ${timeoutMs}ms)"
            }
        }
        val acquired =
            withTimeoutOrNull(timeoutMs) {
                while (!pending.compareAndSet(null, packageName)) {
                    pending.first { it == null }
                }
            }
        if (acquired == null) {
            Logger.w {
                "SystemInstallSerializer: timed out waiting for ${pending.value} to clear; force-claiming for $packageName"
            }
            pending.value = packageName
        } else if (initiallyHeldBy != null) {
            Logger.i {
                "SystemInstallSerializer: $packageName acquired gate after waiting for $initiallyHeldBy"
            }
        }
    }

    // Results can arrive late, when another package already holds the slot.
    override fun markCompleted(packageName: String) {
        val _ = pending.compareAndSet(packageName, null)
    }

    // Only clear the gate if this package is still the holder. A stale reconciliation pass must
    // never release a newer package's installer hand-off.
    override fun releasePending(packageName: String) {
        val heldBy = pending.value ?: return
        if (heldBy == packageName && pending.compareAndSet(heldBy, null)) {
            Logger.i { "SystemInstallSerializer: released $heldBy for reconciliation" }
        }
    }

    // The app only resumes once an installer screen it opened has closed. A cancelled one sends no
    // package broadcast, so its hold would otherwise make the next install wait out the timeout.
    override fun onAppResumed() {
        val heldBy = pending.value ?: return
        if (pending.compareAndSet(heldBy, null)) {
            Logger.i { "SystemInstallSerializer: released $heldBy, the app is in front again" }
        }
    }
}

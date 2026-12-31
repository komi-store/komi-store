package zed.rainxch.core.data.download

import eu.anifantakis.lib.ksafe.KSafe
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import zed.rainxch.core.data.secure.safeGet
import zed.rainxch.core.data.secure.safePut
import java.io.File
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days

// Files Clear has to keep although neither a library row nor a download entry names them.
class FilesInUse(
    private val ksafe: KSafe,
    private val nowMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    private val mutex = Mutex()
    private val busyNames = MutableStateFlow(emptyList<String>())

    suspend fun names(): Set<String> = busyNames.value.toSet() + waiting().keys.map { File(it).name }

    suspend fun <T> whileBusy(
        name: String,
        block: suspend () -> T,
    ): T {
        busyNames.update { it + name }
        return try {
            block()
        } finally {
            busyNames.update { it - name }
        }
    }

    // Saved, because Android can end the process while the file still waits. Nothing tells us when a file
    // is given up or another installer is done with it, so each one is let go after a while.
    suspend fun keep(
        path: String,
        duration: Duration,
    ) {
        mutex.withLock {
            ksafe.safePut(K_WAITING, waiting() + (path to nowMs() + duration.inWholeMilliseconds))
        }
    }

    suspend fun release(path: String) {
        mutex.withLock {
            val waiting = waiting()
            if (path in waiting) ksafe.safePut(K_WAITING, waiting - path)
        }
    }

    private suspend fun waiting(): Map<String, Long> =
        ksafe.safeGet<Map<String, Long>>(K_WAITING, emptyMap()).filterValues { it > nowMs() }

    companion object {
        val READY_TO_INSTALL: Duration = 7.days
        val HANDED_TO_ANOTHER_INSTALLER: Duration = 1.days
        private const val K_WAITING = "files_waiting_to_be_installed"
    }
}

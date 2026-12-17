package zed.rainxch.githubstore

import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import zed.rainxch.core.domain.logging.KomiStoreLogger

internal class WindowsClipboard(
    private val clipboard: Clipboard,
    private val logger: KomiStoreLogger,
) : Clipboard by clipboard {
    private val writeMutex = Mutex()

    override suspend fun setClipEntry(clipEntry: ClipEntry?) {
        // Keep a retry from overwriting a newer successful copy.
        writeMutex.withLock {
            repeat(MAX_ATTEMPTS) { attempt ->
                try {
                    clipboard.setClipEntry(clipEntry)
                    return
                } catch (e: IllegalStateException) {
                    if (!e.message.equals("cannot open system clipboard", ignoreCase = true)) throw e
                    if (attempt == MAX_ATTEMPTS - 1) {
                        logger.warn("Windows clipboard remained busy after $MAX_ATTEMPTS attempts")
                    } else {
                        delay(RETRY_DELAY_MS)
                    }
                }
            }
        }
    }

    private companion object {
        const val MAX_ATTEMPTS = 3
        const val RETRY_DELAY_MS = 25L
    }
}

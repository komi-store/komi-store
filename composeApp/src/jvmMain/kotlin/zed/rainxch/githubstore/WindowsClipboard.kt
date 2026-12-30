package zed.rainxch.githubstore

import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.NativeClipboard
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import zed.rainxch.core.domain.logging.KomiStoreLogger
import java.awt.datatransfer.ClipboardOwner
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.datatransfer.Clipboard as AwtClipboard

internal class WindowsClipboard(
    private val clipboard: Clipboard,
    private val logger: KomiStoreLogger,
) : Clipboard by clipboard {
    private val writeMutex = Mutex()

    // The right-click menu of a text field asks the AWT clipboard directly instead of calling getClipEntry.
    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override val nativeClipboard: NativeClipboard
        get() {
            val native = clipboard.nativeClipboard
            return if (native is AwtClipboard) BusyTolerantAwtClipboard(native) else native
        }

    override suspend fun getClipEntry(): ClipEntry? = retryWhileBusy { clipboard.getClipEntry() }

    override suspend fun setClipEntry(clipEntry: ClipEntry?) {
        // Keep a retry from overwriting a newer successful copy.
        writeMutex.withLock {
            retryWhileBusy { clipboard.setClipEntry(clipEntry) }
        }
    }

    private suspend fun <T> retryWhileBusy(access: suspend () -> T): T? {
        repeat(MAX_ATTEMPTS) { attempt ->
            try {
                return access()
            } catch (e: IllegalStateException) {
                if (!e.message.equals("cannot open system clipboard", ignoreCase = true)) throw e
                if (attempt == MAX_ATTEMPTS - 1) {
                    logger.warn("Windows clipboard remained busy after $MAX_ATTEMPTS attempts")
                } else {
                    delay(RETRY_DELAY_MS)
                }
            }
        }
        return null
    }

    private companion object {
        const val MAX_ATTEMPTS = 3
        const val RETRY_DELAY_MS = 25L
    }
}

private class BusyTolerantAwtClipboard(
    private val delegate: AwtClipboard,
) : AwtClipboard(delegate.name) {
    // A busy clipboard counts as having text, so Paste stays offered and getClipEntry retries the read.
    override fun isDataFlavorAvailable(flavor: DataFlavor): Boolean =
        try {
            delegate.isDataFlavorAvailable(flavor)
        } catch (_: IllegalStateException) {
            true
        }

    override fun getAvailableDataFlavors(): Array<DataFlavor> = delegate.availableDataFlavors

    override fun getData(flavor: DataFlavor): Any = delegate.getData(flavor)

    override fun getContents(requestor: Any?): Transferable? = delegate.getContents(requestor)

    override fun setContents(
        contents: Transferable?,
        owner: ClipboardOwner?,
    ) = delegate.setContents(contents, owner)
}

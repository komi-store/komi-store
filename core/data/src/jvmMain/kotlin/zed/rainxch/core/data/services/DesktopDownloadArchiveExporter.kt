package zed.rainxch.core.data.services

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import zed.rainxch.core.data.download.PartialNaming
import zed.rainxch.core.domain.network.DownloadArchiveExporter
import java.io.File
import java.net.URI

// Desktop has no SAF; exporting is a regular local-file copy for architecture parity with the
// Android exporter and for Batch B UI wiring.
class DesktopDownloadArchiveExporter(
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : DownloadArchiveExporter {
    @Suppress("TooGenericExceptionCaught", "ReturnCount", "ComplexCondition")
    override suspend fun exportCompletedDownload(
        sourceFilePath: String,
        destinationUri: String,
    ): Result<Unit> =
        withContext(ioDispatcher) {
            try {
                val source = File(sourceFilePath)
                if (
                    !source.isFile ||
                    source.length() <= 0L ||
                    PartialNaming.isPartFile(source.name) ||
                    PartialNaming.isMetaFile(source.name)
                ) {
                    return@withContext Result.failure(
                        IllegalArgumentException("Source is not a completed download: $sourceFilePath"),
                    )
                }
                val destination =
                    if (destinationUri.contains("://")) {
                        val uri = URI(destinationUri)
                        require(uri.scheme.equals("file", ignoreCase = true)) {
                            "Desktop export only supports local file destinations"
                        }
                        if (uri.path.isNullOrBlank()) {
                            return@withContext Result.failure(
                                IllegalArgumentException("Empty destination path: $destinationUri"),
                            )
                        }
                        File(uri.path)
                    } else {
                        File(destinationUri)
                    }
                destination.parentFile?.mkdirs()
                source.copyTo(destination, overwrite = true)
                Result.success(Unit)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Result.failure(t)
            }
        }
}

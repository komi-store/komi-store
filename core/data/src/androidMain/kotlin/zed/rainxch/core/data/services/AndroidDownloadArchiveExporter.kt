package zed.rainxch.core.data.services

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import zed.rainxch.core.data.download.PartialNaming
import zed.rainxch.core.domain.network.DownloadArchiveExporter
import java.io.File
import java.io.IOException

// Copies an already verified local download into a SAF document/tree URI chosen by the user.
// The SAF URI is only an export destination; .part staging and finalization always stay in an
// app-controlled File directory.
class AndroidDownloadArchiveExporter(
    private val context: Context,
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
                val uri = Uri.parse(destinationUri)
                if (uri.scheme.isNullOrBlank()) {
                    return@withContext Result.failure(
                        IllegalArgumentException("Destination must be a URI with a scheme: $destinationUri"),
                    )
                }
                val output =
                    context.contentResolver.openOutputStream(uri, "w")
                        ?: return@withContext Result.failure(
                            IOException("Cannot open export destination: $destinationUri"),
                        )
                output.use { destination ->
                    source.inputStream().use { input ->
                        input.copyTo(destination)
                    }
                }
                Result.success(Unit)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Result.failure(t)
            }
        }
}

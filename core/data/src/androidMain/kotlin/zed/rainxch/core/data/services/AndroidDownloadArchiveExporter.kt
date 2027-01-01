package zed.rainxch.core.data.services

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.core.net.toUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import zed.rainxch.core.data.download.PartialNaming
import zed.rainxch.core.domain.network.DownloadArchiveExporter
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.OutputStream

interface ArchiveDocumentGateway {
    fun findChild(
        treeUri: Uri,
        treeDocumentId: String,
        displayName: String,
    ): Uri?

    fun createChild(
        treeUri: Uri,
        treeDocumentId: String,
        displayName: String,
        mimeType: String,
    ): Uri?

    fun openTruncatedOutput(uri: Uri): OutputStream?
}

// Copies an already verified local download into a SAF document/tree URI chosen by the user.
// The SAF URI is only an export destination; .part staging and finalization always stay in an
// app-controlled File directory.
class AndroidDownloadArchiveExporter(
    context: Context,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val documentGateway: ArchiveDocumentGateway = ContentResolverArchiveDocumentGateway(context.contentResolver),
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
                val uri = destinationUri.toUri()
                if (uri.scheme.isNullOrBlank()) {
                    return@withContext Result.failure(
                        IllegalArgumentException("Destination must be a URI with a scheme: $destinationUri"),
                    )
                }
                val resolvedDestination = resolveDocumentUri(uri, source.name)
                if (resolvedDestination == null) {
                    return@withContext Result.failure(
                        IOException("Cannot resolve export destination: $destinationUri"),
                    )
                }
                val output = documentGateway.openTruncatedOutput(resolvedDestination)
                if (output == null) {
                    return@withContext Result.failure(
                        IOException("Cannot open export destination: $resolvedDestination"),
                    )
                }
                output.use { destination ->
                    source.inputStream().use { input -> input.copyTo(destination) }
                }
                Result.success(Unit)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Result.failure(t)
            }
        }

    @Suppress("ReturnCount")
    private fun resolveDocumentUri(
        uri: Uri,
        displayName: String,
    ): Uri? {
        if (!DocumentsContract.isTreeUri(uri)) return uri
        val treeDocumentId = DocumentsContract.getTreeDocumentId(uri)
        documentGateway.findChild(uri, treeDocumentId, displayName)?.let { return it }
        return documentGateway.createChild(
            treeUri = uri,
            treeDocumentId = treeDocumentId,
            displayName = displayName,
            mimeType = mimeTypeFor(displayName),
        )
    }

    private fun mimeTypeFor(displayName: String): String =
        when (displayName.substringAfterLast('.', "").lowercase()) {
            "apk" -> "application/vnd.android.package-archive"
            "zip" -> "application/zip"
            else -> "application/octet-stream"
        }
}

private class ContentResolverArchiveDocumentGateway(
    private val contentResolver: ContentResolver,
) : ArchiveDocumentGateway {
    @Suppress("ReturnCount")
    override fun findChild(
        treeUri: Uri,
        treeDocumentId: String,
        displayName: String,
    ): Uri? {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, treeDocumentId)
        val columns =
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            )
        contentResolver.query(childrenUri, columns, null, null, null)?.use { cursor ->
            val idIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            if (idIndex < 0 || nameIndex < 0) return null
            while (cursor.moveToNext()) {
                if (cursor.getString(nameIndex) == displayName) {
                    val childId = cursor.getString(idIndex) ?: continue
                    return DocumentsContract.buildDocumentUriUsingTree(treeUri, childId)
                }
            }
        }
        return null
    }

    override fun createChild(
        treeUri: Uri,
        treeDocumentId: String,
        displayName: String,
        mimeType: String,
    ): Uri? {
        val parent = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocumentId)
        return DocumentsContract.createDocument(
            contentResolver,
            parent,
            mimeType,
            displayName,
        )
    }

    @Suppress("ReturnCount", "SwallowedException")
    override fun openTruncatedOutput(uri: Uri): OutputStream? =
        try {
            contentResolver.openOutputStream(uri, "wt")
        } catch (e: FileNotFoundException) {
            contentResolver.openOutputStream(uri, "w")
        } catch (e: IllegalArgumentException) {
            contentResolver.openOutputStream(uri, "w")
        } catch (e: UnsupportedOperationException) {
            contentResolver.openOutputStream(uri, "w")
        }
}

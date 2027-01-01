package zed.rainxch.core.data.services

import android.net.Uri
import android.provider.DocumentsContract
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
class AndroidDownloadArchiveExporterTest {
    @Test
    @Suppress("FunctionNaming")
    fun tree_export_creates_child_once_then_truncates_the_same_document() =
        runBlocking {
            val context = RuntimeEnvironment.getApplication()
            val root = Files.createTempDirectory("komi-archive-export").toFile()
            try {
                val gateway = FakeArchiveDocumentGateway(File(root, "tree").apply { mkdirs() })
                val exporter =
                    AndroidDownloadArchiveExporter(
                        context = context,
                        ioDispatcher = Dispatchers.Unconfined,
                        documentGateway = gateway,
                    )
                val source = File(root, "app.apk")
                source.writeText("first")
                val treeUri = DocumentsContract.buildTreeDocumentUri(ARCHIVE_AUTHORITY, "root")

                val first = exporter.exportCompletedDownload(source.absolutePath, treeUri.toString())
                assertTrue(first.isSuccess, "first tree export failed: ${first.exceptionOrNull()}")
                assertEquals(1, gateway.children.size)
                assertEquals("app.apk", gateway.children.single().first)
                assertEquals(
                    "first",
                    gateway.children
                        .single()
                        .second
                        .readText(),
                )
                assertEquals(listOf("wt"), gateway.modes)

                source.writeText("second-longer")
                val second = exporter.exportCompletedDownload(source.absolutePath, treeUri.toString())
                assertTrue(second.isSuccess, "second tree export failed: ${second.exceptionOrNull()}")
                assertEquals(1, gateway.children.size, "existing child document must be reused")
                assertEquals(
                    "second-longer",
                    gateway.children
                        .single()
                        .second
                        .readText(),
                )
                assertEquals(listOf("wt", "wt"), gateway.modes)
                assertEquals(1, gateway.createCalls)
            } finally {
                root.deleteRecursively()
            }
        }

    private class FakeArchiveDocumentGateway(
        private val root: File,
    ) : ArchiveDocumentGateway {
        val children = mutableListOf<Pair<String, File>>()
        val modes = mutableListOf<String>()
        var createCalls = 0
        private var nextId = 1

        override fun findChild(
            treeUri: Uri,
            treeDocumentId: String,
            displayName: String,
        ): Uri? {
            val found = children.firstOrNull { it.first == displayName } ?: return null
            return DocumentsContract.buildDocumentUriUsingTree(treeUri, "doc-${children.indexOf(found) + 1}")
        }

        override fun createChild(
            treeUri: Uri,
            treeDocumentId: String,
            displayName: String,
            mimeType: String,
        ): Uri {
            createCalls += 1
            val id = "doc-${nextId++}"
            val file = File(root, id).apply { writeText("") }
            children += displayName to file
            return DocumentsContract.buildDocumentUriUsingTree(treeUri, id)
        }

        override fun openTruncatedOutput(uri: Uri): OutputStream {
            modes += "wt"
            val id = uri.lastPathSegment
            val file =
                children.firstOrNull { "doc-${children.indexOf(it) + 1}" == id }?.second
                    ?: File(root, id ?: "missing")
            return FileOutputStream(file, false)
        }
    }
}

private const val ARCHIVE_AUTHORITY = "test.komi.archive"

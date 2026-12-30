package zed.rainxch.core.data.services

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import zed.rainxch.core.data.network.DesktopDigestVerifier
import zed.rainxch.core.domain.model.settings.ProxyConfig
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class ArchiveMoveTest {
    @Test
    fun simultaneous_archives_from_different_repositories_keep_every_payload() =
        runBlocking {
            val root = Files.createTempDirectory("komi-archive-move").toFile()
            try {
                val archives = File(root, "archives").apply { mkdirs() }
                val mine = File(archives, "App.tar.gz").apply { writeText("mine") }
                val downloads =
                    List(32) { index ->
                        File(root, "owner${index}_repo_app.tar.gz").apply { writeText("payload $index") }
                    }
                val downloader = newDownloader(root, archives)

                val saved =
                    coroutineScope {
                        downloads
                            .map { download ->
                                async { downloader.moveToArchivesDir(download.absolutePath, "App.tar.gz") }
                            }.awaitAll()
                    }

                assertEquals(downloads.size, saved.toSet().size)
                assertEquals(downloads.indices.map { "payload $it" }, saved.map { File(it).readText() })
                assertEquals("mine", mine.readText())
                assertFalse(downloads.any { it.exists() })
            } finally {
                root.deleteRecursively()
            }
        }

    @Test
    fun an_archive_keeps_its_release_name_and_replaces_nothing() =
        runBlocking {
            val root = Files.createTempDirectory("komi-archive-move").toFile()
            try {
                val archives = File(root, "archives").apply { mkdirs() }
                val mine = File(archives, "App.tar.gz").apply { writeText("mine") }
                val download = File(root, "owner_repo_app.tar.gz").apply { writeText("new") }
                val downloader = newDownloader(root, archives)

                val saved = downloader.moveToArchivesDir(download.absolutePath, "App.tar.gz")

                assertEquals(File(archives, "App (1).tar.gz").absolutePath, saved)
                assertEquals("new", File(saved).readText())
                assertEquals("mine", mine.readText())
                assertFalse(download.exists(), "the download must be moved, not copied")
            } finally {
                root.deleteRecursively()
            }
        }

    private fun newDownloader(
        root: File,
        archives: File,
    ) = DesktopDownloader(
        files = FakeFileLocations(root),
        tokenStore = FakeTokenStore(),
        digestVerifier = DesktopDigestVerifier(),
        proxyConfigFlow = MutableStateFlow(ProxyConfig.System),
        pickedArchivesDir = { archives.absolutePath },
    )
}

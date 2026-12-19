package zed.rainxch.tweaks.presentation

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CompletedDownloadsFilterTest {
    @Test
    fun exportsAllCompletedFileTypesAcrossDirectoriesButSkipsPartialAndDirectories() {
        val root = Files.createTempDirectory("komi-completed-downloads").toFile()
        try {
            val external = File(root, "external").apply { mkdirs() }
            val internal = File(root, "internal").apply { mkdirs() }
            val completedNames =
                listOf("app.apk", "setup.exe", "app.msi", "app.dmg", "app.pkg", "app.deb", "app.rpm", "app.AppImage", "bundle.zip")
            completedNames.forEach { name -> File(external, name).writeText("done") }
            File(internal, "older.apk").writeText("done")
            File(external, "app.apk.part").writeText("partial")
            File(external, "app.apk.part.meta").writeText("meta")
            File(internal, "unfinished.part").writeText("partial")
            File(external, "nested").apply { mkdirs() }

            val files = collectCompletedDownloads(listOf(external.absolutePath, internal.absolutePath, external.absolutePath))
            val names = files.map { it.name }.sorted()
            assertEquals((completedNames + "older.apk").sorted(), names)
            assertTrue(files.all { it.isFile })
            assertTrue(files.none { it.name.endsWith(".part") || it.name.endsWith(".part.meta") })
        } finally {
            root.deleteRecursively()
        }
    }
}

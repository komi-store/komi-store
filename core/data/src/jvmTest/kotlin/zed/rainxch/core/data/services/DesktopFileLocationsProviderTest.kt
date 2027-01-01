package zed.rainxch.core.data.services

import zed.rainxch.core.domain.model.system.Platform
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DesktopFileLocationsProviderTest {
    // Only the macOS folders depend on user.home alone. With another platform Clear would empty real folders.
    private fun withTempHome(block: (home: File, provider: DesktopFileLocationsProvider) -> Unit) {
        val realHome = System.getProperty("user.home")
        val home = Files.createTempDirectory("komi-home").toFile()
        try {
            System.setProperty("user.home", home.absolutePath)
            block(home, DesktopFileLocationsProvider(Platform.MACOS))
        } finally {
            System.setProperty("user.home", realHome)
            home.deleteRecursively()
        }
    }

    @Test
    fun saved_archives_are_not_clearable() =
        withTempHome { home, provider ->
            val picked = File(home, "Archives").apply { mkdirs() }
            val inPicked = File(provider.archivesDir(picked.absolutePath), "App.zip").apply { writeText("zip") }
            val inDefault = File(provider.archivesDir(null), "App.zip").apply { writeText("zip") }
            val installer = File(provider.userDownloadsDir(), "owner_repo_setup.exe").apply { writeText("exe") }

            val clearable = provider.clearableFiles()

            assertEquals(picked, inPicked.parentFile)
            assertFalse(inPicked.absolutePath in clearable, "Clear must not touch the picked folder")
            assertFalse(inDefault.absolutePath in clearable, "Clear must not touch the Downloads folder")
            assertTrue(installer.absolutePath in clearable, "Clear still empties the app's own folder")
        }

    @Test
    fun a_missing_folder_falls_back_to_downloads() =
        withTempHome { home, provider ->
            val gone = File(home, "Unplugged").absolutePath

            assertEquals(File(home, "Downloads").absolutePath, provider.archivesDir(gone))
        }

    @Test
    fun a_folder_that_clear_empties_is_refused() =
        withTempHome { home, provider ->
            val inside = File(provider.userDownloadsDir(), "Archives").apply { mkdirs() }

            assertEquals(File(home, "Downloads").absolutePath, provider.archivesDir(inside.absolutePath))
        }
}

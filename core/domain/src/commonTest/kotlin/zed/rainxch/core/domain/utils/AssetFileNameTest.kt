package zed.rainxch.core.domain.utils

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AssetFileNameTest {
    @Test
    fun a_download_is_told_apart_from_a_file_of_the_user() {
        val download = AssetFileName.scoped("TeamNewPipe", "NewPipe", "NewPipe_v0.29.1 (x64).exe")

        listOf(download, "$download.part", "$download.part.meta", "$download.part-1f2e").forEach {
            assertTrue(AssetFileName.looksLikeDownload(it), it)
        }
        listOf("holiday.mp4", "IMG_2026_01.jpg", "my_notes.txt", "Tax return_2026_final.pdf", "tax_return_2026.pdf").forEach {
            assertFalse(AssetFileName.looksLikeDownload(it), it)
        }
    }

    @Test
    fun a_readable_name_keeps_the_release_file_name() {
        assertEquals("App-1.0_x64.ZIP", AssetFileName.readable("App-1.0_x64.ZIP"))
    }

    @Test
    fun a_readable_name_cannot_leave_its_folder() {
        assertEquals("evil.zip", AssetFileName.readable("../../evil.zip"))
        assertEquals("evil.zip", AssetFileName.readable("..\\evil.zip"))
        assertEquals("asset", AssetFileName.readable(".."))
        assertEquals("asset", AssetFileName.readable(""))
    }

    @Test
    fun a_readable_name_is_valid_on_every_desktop() {
        assertEquals("a_b_.zip", AssetFileName.readable("a:b?.zip"))
        assertEquals("notes.zip", AssetFileName.readable(" notes.zip. "))
    }

    @Test
    fun a_copy_number_goes_before_the_whole_extension() {
        assertEquals("App (1).zip", AssetFileName.readable("App.zip", copy = 1))
        assertEquals("App (2).tar.gz", AssetFileName.readable("App.tar.gz", copy = 2))
        assertEquals("App (1)", AssetFileName.readable("App", copy = 1))
    }
}

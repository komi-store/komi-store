package zed.rainxch.core.domain.utils

import kotlin.test.Test
import kotlin.test.assertEquals

class AssetFileNameTest {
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

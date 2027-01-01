package zed.rainxch.tweaks.presentation.components.sections

import kotlin.test.Test
import kotlin.test.assertEquals

class ArchiveFolderLabelTest {
    @Test
    fun a_picked_folder_shows_its_readable_path() {
        assertEquals(
            "Download/Komi Store",
            archiveFolderLabel("content://com.android.externalstorage.documents/tree/primary%3ADownload%2FKomi%20Store"),
        )
    }

    @Test
    fun an_address_without_a_path_is_shown_as_it_is() {
        assertEquals("downloads", archiveFolderLabel("content://com.android.providers.downloads.documents/tree/downloads"))
        assertEquals("100%", archiveFolderLabel("content://provider/tree/100%"))
    }
}

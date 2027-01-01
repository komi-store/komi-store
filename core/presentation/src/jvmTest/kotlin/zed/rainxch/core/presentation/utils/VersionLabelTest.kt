package zed.rainxch.core.presentation.utils

import kotlin.test.Test
import kotlin.test.assertEquals

class VersionLabelTest {
    @Test
    fun a_bare_version_gets_a_v() {
        assertEquals("v2.5.1", versionLabel("2.5.1"))
        assertEquals("v4.8-stable", versionLabel("4.8-stable"))
    }

    @Test
    fun a_tag_that_starts_with_v_stays_as_it_is() {
        assertEquals("v2.5.1", versionLabel("v2.5.1"))
        assertEquals("V2.5.1", versionLabel("V2.5.1"))
        assertEquals("v.1.8.3", versionLabel("v.1.8.3"))
    }

    @Test
    fun a_tag_that_starts_with_a_name_stays_as_it_is() {
        assertEquals("mochy-10.6.7", versionLabel("mochy-10.6.7"))
        assertEquals("app/v2.14.1", versionLabel("app/v2.14.1"))
        assertEquals("nightly", versionLabel("nightly"))
    }
}

package zed.rainxch.details.presentation

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SectionsLoadTest {
    @Test
    fun starts_deferred_and_offers_a_load() {
        val load = SectionsLoad()

        assertEquals(SectionsLoadPhase.Deferred, load.phase)
        assertTrue(load.canStart)
        assertTrue(load.showsCard)
    }

    @Test
    fun automatic_load_shows_no_card() {
        val load = SectionsLoad().begin()

        assertEquals(SectionsLoadPhase.Loading, load.phase)
        assertFalse(load.showsCard)
        assertFalse(load.copy(readmeFailed = true).showsCard)
    }

    @Test
    fun requested_load_blocks_another_request_and_keeps_the_card() {
        val load = SectionsLoad().begin(isRequested = true)

        assertEquals(SectionsLoadPhase.Loading, load.phase)
        assertFalse(load.canStart)
        assertTrue(load.showsCard)
    }

    @Test
    fun successful_load_hides_the_card() {
        val load = SectionsLoad().finish(releasesFailed = false, readmeFailed = false)

        assertEquals(SectionsLoadPhase.Loaded, load.phase)
        assertFalse(load.showsCard)
    }

    @Test
    fun failed_releases_keep_the_card_and_allow_retry() {
        val load = SectionsLoad().finish(releasesFailed = true, readmeFailed = false)

        assertEquals(SectionsLoadPhase.Failed, load.phase)
        assertTrue(load.canStart)
        assertTrue(load.showsCard)
    }

    @Test
    fun failed_readme_keeps_the_releases_and_shows_the_retry_card() {
        val load = SectionsLoad().finish(releasesFailed = false, readmeFailed = true)

        assertEquals(SectionsLoadPhase.Loaded, load.phase)
        assertTrue(load.readmeFailed)
        assertTrue(load.showsCard)
    }

    @Test
    fun retry_after_a_failed_readme_clears_the_old_failure() {
        val load = SectionsLoad().finish(releasesFailed = false, readmeFailed = true).begin()

        assertEquals(SectionsLoadPhase.Loading, load.phase)
        assertFalse(load.readmeFailed)
    }
}

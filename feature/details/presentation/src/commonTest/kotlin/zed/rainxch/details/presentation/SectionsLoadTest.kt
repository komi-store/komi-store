package zed.rainxch.details.presentation

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SectionsLoadTest {
    @Test
    fun `starts deferred and offers a load`() {
        val load = SectionsLoad()

        assertEquals(SectionsLoadPhase.Deferred, load.phase)
        assertTrue(load.canStart)
        assertTrue(load.showsCard)
    }

    @Test
    fun `loading blocks another request and keeps the card`() {
        val load = SectionsLoad().begin()

        assertEquals(SectionsLoadPhase.Loading, load.phase)
        assertFalse(load.canStart)
        assertTrue(load.showsCard)
    }

    @Test
    fun `successful load hides the card`() {
        val load = SectionsLoad().finish(releasesFailed = false, readmeFailed = false)

        assertEquals(SectionsLoadPhase.Loaded, load.phase)
        assertFalse(load.showsCard)
    }

    @Test
    fun `failed releases keep the card and allow retry`() {
        val load = SectionsLoad().finish(releasesFailed = true, readmeFailed = false)

        assertEquals(SectionsLoadPhase.Failed, load.phase)
        assertTrue(load.canStart)
        assertTrue(load.showsCard)
    }

    @Test
    fun `failed readme keeps the releases and shows the retry card`() {
        val load = SectionsLoad().finish(releasesFailed = false, readmeFailed = true)

        assertEquals(SectionsLoadPhase.Loaded, load.phase)
        assertTrue(load.readmeFailed)
        assertTrue(load.showsCard)
    }

    @Test
    fun `retry after a failed readme clears the old failure`() {
        val load = SectionsLoad().finish(releasesFailed = false, readmeFailed = true).begin()

        assertEquals(SectionsLoadPhase.Loading, load.phase)
        assertFalse(load.readmeFailed)
    }
}

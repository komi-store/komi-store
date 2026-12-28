package zed.rainxch.core.presentation.components.bars

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.unit.Velocity
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class KomiTabCardStateTest {
    @Test
    fun micro_scrolls_and_jitter_do_not_toggle_dock() {
        val state =
            KomiTabCardState().apply {
                foldThresholdPx = 50f
                unfoldThresholdPx = 100f
            }

        state.foldConnection.onPostScroll(Offset(0f, -20f), Offset.Zero, NestedScrollSource.UserInput)
        assertFalse(state.folded)

        // Reverse jitter resets the accumulated downward delta.
        state.foldConnection.onPostScroll(Offset(0f, 5f), Offset.Zero, NestedScrollSource.UserInput)
        state.foldConnection.onPostScroll(Offset(0f, -35f), Offset.Zero, NestedScrollSource.UserInput)
        assertFalse(state.folded)

        state.foldConnection.onPostScroll(Offset(0f, -20f), Offset.Zero, NestedScrollSource.UserInput)
        assertTrue(state.folded)

        // Small upward rebound after lifting finger does not pop the dock back open.
        state.foldConnection.onPostScroll(Offset(0f, 40f), Offset.Zero, NestedScrollSource.UserInput)
        assertTrue(state.folded)
    }

    @Test
    fun deliberate_upward_scroll_unfolds_dock_and_fling_resets_residue() =
        runBlocking {
            val state =
                KomiTabCardState().apply {
                    foldThresholdPx = 50f
                    unfoldThresholdPx = 100f
                    folded = true
                }

            state.foldConnection.onPostScroll(Offset(0f, 60f), Offset.Zero, NestedScrollSource.UserInput)
            assertTrue(state.folded)

            state.foldConnection.onPostFling(Velocity.Zero, Velocity.Zero)

            // Sub-threshold scroll after a finished gesture starts from 0 instead of 60.
            state.foldConnection.onPostScroll(Offset(0f, 60f), Offset.Zero, NestedScrollSource.UserInput)
            assertTrue(state.folded)

            state.foldConnection.onPostScroll(Offset(0f, 45f), Offset.Zero, NestedScrollSource.UserInput)
            assertFalse(state.folded)
        }
}

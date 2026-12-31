package zed.rainxch.core.data.scheduling

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.domain.scheduling.SceneLifecycleStage
import zed.rainxch.core.domain.scheduling.SceneSlot
import zed.rainxch.core.domain.scheduling.SceneTicket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SceneRegistryTest {
    @Test
    fun fourStageTransitionsAndSlotSwitchAutoClosesPreviousTicket() {
        val registry = DefaultSceneRegistry()
        val first = SceneTicket(SceneSlot.DetailPane, "repo:100")
        val second = SceneTicket(SceneSlot.DetailPane, "repo:200")
        val firstCancels = AtomicInteger(0)
        val secondCancels = AtomicInteger(0)

        registry.enterVisible(first)
        assertEquals(SceneLifecycleStage.Visible, registry.stageOf(first))
        assertEquals(first, registry.activeTicket(SceneSlot.DetailPane))
        registry.registerCancellation(first) { firstCancels.incrementAndGet() }

        registry.markInvisibleBackable(first)
        assertEquals(SceneLifecycleStage.InvisibleBackable, registry.stageOf(first))
        assertEquals(1, firstCancels.get())

        registry.enterVisible(first)
        registry.registerCancellation(first) { firstCancels.incrementAndGet() }
        registry.park(first)
        assertEquals(SceneLifecycleStage.Parked, registry.stageOf(first))
        assertNull(registry.activeTicket(SceneSlot.DetailPane))
        assertEquals(2, firstCancels.get())

        registry.enterVisible(first)
        registry.registerCancellation(first) { firstCancels.incrementAndGet() }
        registry.enterVisible(second)
        registry.registerCancellation(second) { secondCancels.incrementAndGet() }

        assertEquals(SceneLifecycleStage.Closed, registry.stageOf(first))
        assertEquals(SceneLifecycleStage.Visible, registry.stageOf(second))
        assertEquals(second, registry.activeTicket(SceneSlot.DetailPane))
        assertEquals(3, firstCancels.get())
        assertEquals(0, secondCancels.get())

        registry.close(second)
        assertEquals(SceneLifecycleStage.Closed, registry.stageOf(second))
        assertNull(registry.activeTicket(SceneSlot.DetailPane))
        assertEquals(1, secondCancels.get())
    }

    @Test
    fun aPageThatLostItsSlotToACancelledBackSwipeCanEnterAgain() {
        val previous = SceneTicket(SceneSlot.DetailPane, "repo:100")
        val current = SceneTicket(SceneSlot.DetailPane, "repo:200")

        for (previousLeavesFirst in listOf(true, false)) {
            val registry = DefaultSceneRegistry()
            registry.enterVisible(current)
            registry.enterVisible(previous)
            assertTrue(registry.isDeactivated(current))

            if (previousLeavesFirst) registry.markInvisibleBackable(previous)
            registry.enterVisible(current)
            if (!previousLeavesFirst) registry.markInvisibleBackable(previous)

            assertTrue(registry.isVisible(current))
            assertFalse(registry.isDeactivated(current))
            assertEquals(current, registry.activeTicket(SceneSlot.DetailPane))
        }
    }

    @Test
    fun callbacksExecuteOutsideLockAndSupportReentrantCallsWithoutDeadlock() =
        runBlocking {
            val registry = DefaultSceneRegistry()
            val reentrantCompletions = AtomicInteger(0)

            withTimeout(5_000L) {
                val jobs =
                    (1..40).map { idx ->
                        async(Dispatchers.Default) {
                            val ticket = SceneTicket(SceneSlot.DetailPane, "repo:$idx")
                            registry.enterVisible(ticket)
                            registry.registerCancellation(ticket) {
                                registry.stageOf(ticket)
                                registry.markDirty(SceneSlot.ChartsTab)
                                reentrantCompletions.incrementAndGet()
                            }
                            if (idx % 2 == 0) {
                                registry.close(ticket)
                            }
                        }
                    }
                jobs.awaitAll()
            }

            val remaining = registry.activeTicket(SceneSlot.DetailPane)
            if (remaining != null) {
                registry.close(remaining)
            }
            assertEquals(40, reentrantCompletions.get())
        }

    @Test
    fun dirtyFlagMarksAndConsumesAtomicallyAndClosedTicketCancelsImmediately() {
        val registry = DefaultSceneRegistry()
        assertFalse(registry.isDirty(SceneSlot.ExploreTab))

        registry.markDirty(SceneSlot.ExploreTab)
        assertTrue(registry.isDirty(SceneSlot.ExploreTab))
        assertFalse(registry.isDirty(SceneSlot.ChartsTab))
        assertTrue(registry.consumeDirty(SceneSlot.ExploreTab))
        assertFalse(registry.isDirty(SceneSlot.ExploreTab))
        assertFalse(registry.consumeDirty(SceneSlot.ExploreTab))

        val closed = SceneTicket(SceneSlot.ModalSheet, "sheet:1")
        val immediateCancels = AtomicInteger(0)
        registry.registerCancellation(closed) { immediateCancels.incrementAndGet() }
        assertEquals(1, immediateCancels.get())
    }
}

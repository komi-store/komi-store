package zed.rainxch.core.presentation.utils

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UiLoadBufferControllerTest {
    private val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @AfterTest
    fun tearDown() {
        testScope.cancel()
    }

    private class FakeTimer {
        val nowMs = AtomicLong(0L)
        private val pending = CopyOnWriteArrayList<Entry>()

        private data class Entry(
            val dueMs: Long,
            val gate: CompletableDeferred<Unit>,
        )

        suspend fun delay(durationMs: Long) {
            val gate = CompletableDeferred<Unit>()
            pending += Entry(nowMs.get() + durationMs, gate)
            gate.await()
        }

        fun advanceBy(deltaMs: Long) {
            val target = nowMs.addAndGet(deltaMs)
            while (true) {
                val ready = pending.filter { it.dueMs <= target && !it.gate.isCompleted }
                if (ready.isEmpty()) break
                ready.forEach {
                    pending.remove(it)
                    it.gate.complete(Unit)
                }
            }
        }
    }

    @Test
    fun fastResponseUnderThresholdNeverShowsSkeleton() =
        runBlocking {
            val timer = FakeTimer()
            val controller =
                UiLoadBufferController(
                    scope = testScope,
                    skeletonDelayMs = 135L,
                    minSkeletonDwellMs = 275L,
                    clockMs = { timer.nowMs.get() },
                    delayFn = { timer.delay(it) },
                )

            controller.beginLoad(hasExistingContent = false)
            assertEquals(UiLoadPhase.Loading, controller.state.value.phase)
            assertFalse(controller.state.value.showSkeleton)

            timer.advanceBy(100L)
            assertFalse(controller.state.value.showSkeleton)

            controller.completeWithContent(isEmpty = false)
            assertEquals(UiLoadPhase.Content, controller.state.value.phase)
            assertFalse(controller.state.value.showSkeleton)
            assertTrue(controller.state.value.hasContent)

            timer.advanceBy(500L)
            assertFalse(controller.state.value.showSkeleton)
            assertEquals(UiLoadPhase.Content, controller.state.value.phase)
        }

    @Test
    fun slowResponseShowsSkeletonAndEnforcesMinimumDwellTime() =
        runBlocking {
            val timer = FakeTimer()
            val controller =
                UiLoadBufferController(
                    scope = testScope,
                    skeletonDelayMs = 135L,
                    minSkeletonDwellMs = 275L,
                    clockMs = { timer.nowMs.get() },
                    delayFn = { timer.delay(it) },
                )

            controller.beginLoad(hasExistingContent = false)
            timer.advanceBy(134L)
            assertFalse(controller.state.value.showSkeleton)

            timer.advanceBy(1L)
            assertTrue(controller.state.value.showSkeleton)

            timer.advanceBy(50L)
            controller.completeWithContent(isEmpty = false)
            assertTrue(controller.state.value.showSkeleton)

            timer.advanceBy(224L)
            assertTrue(controller.state.value.showSkeleton)

            timer.advanceBy(1L)
            assertFalse(controller.state.value.showSkeleton)
            assertEquals(UiLoadPhase.Content, controller.state.value.phase)
            assertTrue(controller.state.value.hasContent)
        }

    @Test
    fun retryingHopDoesNotFlashFalseErrorBanner() =
        runBlocking {
            val timer = FakeTimer()
            val controller =
                UiLoadBufferController(
                    scope = testScope,
                    skeletonDelayMs = 135L,
                    minSkeletonDwellMs = 275L,
                    clockMs = { timer.nowMs.get() },
                    delayFn = { timer.delay(it) },
                )

            controller.beginLoad(hasExistingContent = false)
            timer.advanceBy(60L)
            controller.markRetryingHop()

            val hopState = controller.state.value
            assertEquals(UiLoadPhase.RetryingHop, hopState.phase)
            assertFalse(hopState.showError)
            assertNull(hopState.errorMessage)
            assertFalse(hopState.showSkeleton)

            timer.advanceBy(80L)
            assertTrue(controller.state.value.showSkeleton)
            assertFalse(controller.state.value.showError)

            timer.advanceBy(300L)
            controller.completeWithContent(isEmpty = false)
            assertFalse(controller.state.value.showSkeleton)
            assertEquals(UiLoadPhase.Content, controller.state.value.phase)
            assertFalse(controller.state.value.showError)
        }

    @Test
    fun cachedContentStaysVisibleDuringRefreshAndOnError() =
        runBlocking {
            val timer = FakeTimer()
            val controller =
                UiLoadBufferController(
                    scope = testScope,
                    skeletonDelayMs = 135L,
                    minSkeletonDwellMs = 275L,
                    clockMs = { timer.nowMs.get() },
                    delayFn = { timer.delay(it) },
                )

            controller.beginLoad(hasExistingContent = true)
            val refreshing = controller.state.value
            assertEquals(UiLoadPhase.Loading, refreshing.phase)
            assertFalse(refreshing.showSkeleton)
            assertTrue(refreshing.hasContent)
            assertTrue(refreshing.keepStaleContent)
            assertTrue(refreshing.isRefreshingInBackground)

            timer.advanceBy(500L)
            assertFalse(controller.state.value.showSkeleton)
            assertTrue(controller.state.value.keepStaleContent)

            controller.completeWithError(message = "rate limited")
            val errorState = controller.state.value
            assertEquals(UiLoadPhase.Error, errorState.phase)
            assertTrue(errorState.showError)
            assertEquals("rate limited", errorState.errorMessage)
            assertTrue(errorState.hasContent)
            assertTrue(errorState.keepStaleContent)
        }

    @Test
    fun concurrentCompleteAndSkeletonTimerNeverRevertsToStuckSkeleton() =
        runBlocking {
            val workerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                repeat(60) { round ->
                    val timerEntered = CompletableDeferred<Unit>()
                    val releaseTimer = CompletableDeferred<Unit>()
                    val controller =
                        UiLoadBufferController(
                            scope = workerScope,
                            skeletonDelayMs = 1L,
                            minSkeletonDwellMs = 0L,
                            delayFn = {
                                timerEntered.complete(Unit)
                                releaseTimer.await()
                            },
                        )

                    controller.beginLoad(hasExistingContent = false)
                    withTimeout(5_000L) { timerEntered.await() }

                    val t1 =
                        async(Dispatchers.Default) {
                            releaseTimer.complete(Unit)
                        }
                    val t2 =
                        async(Dispatchers.Default) {
                            if (round % 2 == 0) {
                                controller.completeWithContent(isEmpty = false)
                            } else {
                                controller.completeWithError(message = "err-$round")
                            }
                        }
                    t1.await()
                    t2.await()
                    delay(5L)

                    val finalState = controller.state.value
                    val expectedPhase = if (round % 2 == 0) UiLoadPhase.Content else UiLoadPhase.Error
                    assertEquals(expectedPhase, finalState.phase, "Round $round reverted out of terminal phase")
                    assertFalse(finalState.showSkeleton, "Round $round got stuck on skeleton")
                }
            } finally {
                workerScope.cancel()
            }
        }
}

package zed.rainxch.core.presentation.utils

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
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

class CoalescedProgressFlowTest {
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
    fun rapidProgressUpdatesCoalesceWithinWindow() =
        runBlocking {
            val timer = FakeTimer()
            val dispatcher =
                CoalescedProgressDispatcher<String, Int>(
                    scope = testScope,
                    windowMs = 120L,
                    delayFn = { timer.delay(it) },
                )

            val emissions = mutableListOf<Map<String, Int>>()
            val collectJob =
                testScope.launch {
                    dispatcher.values.collect { emissions += it }
                }

            for (pct in 1..50) {
                dispatcher.submitProgress("com.demo.app", pct)
            }
            assertEquals(1, emissions.size)
            assertTrue(dispatcher.values.value.isEmpty())

            timer.advanceBy(119L)
            assertEquals(1, emissions.size)
            assertTrue(dispatcher.values.value.isEmpty())

            timer.advanceBy(1L)
            assertEquals(2, emissions.size)
            assertEquals(mapOf("com.demo.app" to 50), dispatcher.values.value)

            collectJob.cancel()
        }

    @Test
    fun terminalEmitsImmediatelyWithZeroDelayAndDropsStalePendingUpdate() =
        runBlocking {
            val timer = FakeTimer()
            val dispatcher =
                CoalescedProgressDispatcher<String, Int>(
                    scope = testScope,
                    windowMs = 120L,
                    delayFn = { timer.delay(it) },
                )

            dispatcher.submitProgress("com.demo.app", 15)
            timer.advanceBy(120L)
            assertEquals(15, dispatcher.values.value["com.demo.app"])

            dispatcher.submitProgress("com.demo.app", 42)
            dispatcher.submitProgress("com.other.app", 10)
            assertEquals(15, dispatcher.values.value["com.demo.app"])

            dispatcher.submitTerminal("com.demo.app", null)
            assertNull(dispatcher.values.value["com.demo.app"])
            assertFalse("com.demo.app" in dispatcher.values.value)

            timer.advanceBy(120L)
            assertNull(dispatcher.values.value["com.demo.app"])
            assertEquals(10, dispatcher.values.value["com.other.app"])
        }

    @Test
    fun terminalWithFinalValueEmitsImmediatelyWithoutWaitingForWindow() =
        runBlocking {
            val timer = FakeTimer()
            val dispatcher =
                CoalescedProgressDispatcher<String, Int>(
                    scope = testScope,
                    windowMs = 120L,
                    delayFn = { timer.delay(it) },
                )

            dispatcher.submitProgress("com.demo.app", 70)
            assertTrue(dispatcher.values.value.isEmpty())

            dispatcher.submitTerminal("com.demo.app", 100)
            assertEquals(100, dispatcher.values.value["com.demo.app"])

            timer.advanceBy(240L)
            assertEquals(100, dispatcher.values.value["com.demo.app"])
        }

    @Test
    fun flowExtensionCoalescesAndFlushesTerminalImmediately() =
        runBlocking {
            val timer = FakeTimer()
            val upstream = MutableSharedFlow<ProgressSignal<String, Int>>(extraBufferCapacity = 32)
            val collected = CopyOnWriteArrayList<Map<String, Int>>()

            val job =
                testScope.launch {
                    upstream
                        .coalesceProgress(windowMs = 120L, delayFn = { timer.delay(it) })
                        .collect { collected += it }
                }

            upstream.tryEmit(ProgressSignal.Update("pkg.a", 10))
            upstream.tryEmit(ProgressSignal.Update("pkg.a", 25))
            upstream.tryEmit(ProgressSignal.Update("pkg.a", 60))
            assertTrue(collected.isEmpty())

            timer.advanceBy(120L)
            assertEquals(listOf(mapOf("pkg.a" to 60)), collected.toList())

            upstream.tryEmit(ProgressSignal.Update("pkg.a", 85))
            upstream.tryEmit(ProgressSignal.Terminal("pkg.a", 100))
            assertEquals(mapOf("pkg.a" to 100), collected.last())

            timer.advanceBy(120L)
            assertEquals(mapOf("pkg.a" to 100), collected.last())

            job.cancel()
        }

    @Test
    fun firstWindowUpdateFollowedByNullTerminalEmitsImmediatelyWithoutDroppingTerminal() =
        runBlocking {
            val timer = FakeTimer()
            val upstream = MutableSharedFlow<ProgressSignal<String, Int>>(extraBufferCapacity = 16)
            val collected = CopyOnWriteArrayList<Map<String, Int>>()

            val job =
                testScope.launch {
                    upstream
                        .coalesceProgress(windowMs = 120L, delayFn = { timer.delay(it) })
                        .collect { collected += it }
                }

            upstream.tryEmit(ProgressSignal.Update("pkg.a", 30))
            assertTrue(collected.isEmpty())

            upstream.tryEmit(ProgressSignal.Terminal("pkg.a", null))
            assertEquals(listOf(emptyMap<String, Int>()), collected.toList())

            timer.advanceBy(240L)
            assertEquals(listOf(emptyMap<String, Int>()), collected.toList())

            job.cancel()
        }

    @Test
    fun concurrentCommitPendingNeverOverwritesSubmittedTerminal() =
        runBlocking {
            val workerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                repeat(60) { round ->
                    val flushEntered = CompletableDeferred<Unit>()
                    val releaseFlush = CompletableDeferred<Unit>()
                    val dispatcher =
                        CoalescedProgressDispatcher<String, Int>(
                            scope = workerScope,
                            windowMs = 1L,
                            delayFn = {
                                flushEntered.complete(Unit)
                                releaseFlush.await()
                            },
                        )

                    dispatcher.submitProgress("pkg.a", 85)
                    withTimeout(5_000L) { flushEntered.await() }

                    val terminalValue = if (round % 2 == 0) null else 100
                    val t1 =
                        async(Dispatchers.Default) {
                            releaseFlush.complete(Unit)
                        }
                    val t2 =
                        async(Dispatchers.Default) {
                            dispatcher.submitTerminal("pkg.a", terminalValue)
                        }
                    t1.await()
                    t2.await()
                    delay(5L)

                    assertEquals(
                        terminalValue,
                        dispatcher.values.value["pkg.a"],
                        "Round $round stale commitPending overwrote terminal",
                    )
                }
            } finally {
                workerScope.cancel()
            }
        }
}

package zed.rainxch.details.presentation

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

class LatestSelectionWriterTest {
    @Test
    fun an_inflight_older_write_finishes_before_the_latest_write() =
        runBlocking {
            val firstWriteStarted = CompletableDeferred<Unit>()
            val releaseFirstWrite = CompletableDeferred<Unit>()
            val writes = mutableListOf<String>()
            val writer =
                LatestSelectionWriter<String>(
                    scope = this,
                    write = { value ->
                        writes += value
                        if (value == "first") {
                            firstWriteStarted.complete(Unit)
                            releaseFirstWrite.await()
                        }
                    },
                    onError = { _, _ -> },
                )

            val first = writer.submit("first")
            firstWriteStarted.await()
            val second = writer.submit("second")
            releaseFirstWrite.complete(Unit)
            joinAll(first, second)

            assertEquals(listOf("first", "second"), writes)
        }

    @Test
    fun a_queued_stale_write_is_dropped() =
        runBlocking {
            val firstWriteStarted = CompletableDeferred<Unit>()
            val releaseFirstWrite = CompletableDeferred<Unit>()
            val writes = mutableListOf<String>()
            val writer =
                LatestSelectionWriter<String>(
                    scope = this,
                    write = { value ->
                        writes += value
                        if (value == "first") {
                            firstWriteStarted.complete(Unit)
                            releaseFirstWrite.await()
                        }
                    },
                    onError = { _, _ -> },
                )

            val first = writer.submit("first")
            firstWriteStarted.await()
            val second = writer.submit("second")
            val third = writer.submit("third")
            releaseFirstWrite.complete(Unit)
            joinAll(first, second, third)

            assertEquals(listOf("first", "third"), writes)
        }

    @Test
    fun before_write_completes_before_the_record_and_a_stale_record_is_skipped() =
        runBlocking {
            val events = mutableListOf<String>()
            val oldBeforeWriteStarted = CompletableDeferred<Unit>()
            val releaseOldBeforeWrite = CompletableDeferred<Unit>()
            val writer =
                LatestSelectionWriter<String>(
                    scope = this,
                    write = { value -> events += "record-$value" },
                    onError = { _, _ -> },
                )

            val old =
                writer.submit(
                    value = "old",
                    beforeWrite = {
                        events += "variant-old"
                        oldBeforeWriteStarted.complete(Unit)
                        releaseOldBeforeWrite.await()
                    },
                )
            oldBeforeWriteStarted.await()
            val latest =
                writer.submit(
                    value = "new",
                    beforeWrite = { events += "variant-new" },
                )
            releaseOldBeforeWrite.complete(Unit)
            joinAll(old, latest)

            assertEquals(listOf("variant-old", "variant-new", "record-new"), events)
        }
}

package zed.rainxch.core.data.services

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertNull

class DefaultSystemInstallSerializerTest {
    @Test
    fun a_late_result_of_another_install_does_not_free_the_slot() =
        runBlocking {
            val serializer = DefaultSystemInstallSerializer()
            serializer.awaitFreeAndMarkPending("com.example.running", timeoutMs = 0L)

            serializer.markCompleted("com.example.finished")

            assertNull(withTimeoutOrNull(200L) { serializer.awaitFreeAndMarkPending("com.example.next") })

            serializer.markCompleted("com.example.running")

            withTimeout(1_000L) { serializer.awaitFreeAndMarkPending("com.example.next") }
        }

    @Test
    fun a_resume_releases_a_cancelled_handoff_so_the_next_install_does_not_wait() =
        runBlocking {
            val serializer = DefaultSystemInstallSerializer()
            serializer.awaitFreeAndMarkPending("com.example.cancelled", timeoutMs = 0L)

            serializer.onAppResumed()

            withTimeout(1_000L) { serializer.awaitFreeAndMarkPending("com.example.next") }
        }
}

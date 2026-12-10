package zed.rainxch.core.presentation.components.markdown

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MarkdownImageTransformerTest {
    @BeforeTest
    fun setUp() {
        runBlocking {
            MarkdownImageTransformer.resetProbeStateForTest()
        }
    }

    @AfterTest
    fun tearDown() {
        runBlocking {
            MarkdownImageTransformer.resetProbeStateForTest()
        }
    }

    @Test
    fun test_e_distinct_urls_probe_in_parallel_bounded_by_semaphore_8() =
        runBlocking {
            val active = AtomicInteger(0)
            val peak = AtomicInteger(0)
            val engine =
                MockEngine { request ->
                    val current = active.incrementAndGet()
                    updatePeak(peak, current)
                    try {
                        delay(40L)
                        val isHuge = request.url.encodedPath.endsWith("huge.png")
                        val bytes = if (isHuge) MarkdownImageTransformer.MAX_IMAGE_BYTES + 1L else 1024L
                        respond(
                            content = "",
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentLength, bytes.toString()),
                        )
                    } finally {
                        active.decrementAndGet()
                    }
                }
            val client = HttpClient(engine)
            try {
                val transformer = MarkdownImageTransformer(client)
                val urls =
                    (1..20).map { idx ->
                        if (idx % 5 == 0) "https://cdn.test/img-$idx-huge.png" else "https://cdn.test/img-$idx.png"
                    }
                val results = urls.map { url -> async { url to transformer.probeUrl(url) } }.awaitAll()
                assertTrue(peak.get() > 1, "Distinct URL probes must execute in parallel, peak=${peak.get()}")
                assertTrue(
                    peak.get() <= MarkdownImageTransformer.MAX_CONCURRENT_PROBES,
                    "Parallel probes must stay bounded by semaphore 8, peak=${peak.get()}",
                )
                for ((url, res) in results) {
                    if (url.endsWith("huge.png")) {
                        assertIs<MarkdownImageTransformer.ProbeResult.Skipped>(res)
                    } else {
                        assertIs<MarkdownImageTransformer.ProbeResult.Allowed>(res)
                    }
                }
            } finally {
                client.close()
            }
        }

    @Test
    fun test_e_same_url_concurrent_probes_join_single_head_request() =
        runBlocking {
            val headCount = AtomicInteger(0)
            val gate = CompletableDeferred<Unit>()
            val entered = CompletableDeferred<Unit>()
            val engine =
                MockEngine {
                    headCount.incrementAndGet()
                    entered.complete(Unit)
                    gate.await()
                    respond(
                        content = "",
                        status = HttpStatusCode.OK,
                        headers =
                            headersOf(
                                HttpHeaders.ContentLength,
                                (MarkdownImageTransformer.MAX_IMAGE_BYTES + 100L).toString(),
                            ),
                    )
                }
            val client = HttpClient(engine)
            try {
                val transformer = MarkdownImageTransformer(client)
                val targetUrl = "https://cdn.test/shared-large.png"
                val jobs = (1..8).map { async { transformer.probeUrl(targetUrl) } }
                entered.await()
                delay(25L)
                gate.complete(Unit)
                val results = jobs.awaitAll()
                assertEquals(1, headCount.get(), "Same-URL concurrent probes must deduplicate to 1 HEAD request")
                assertTrue(results.all { it is MarkdownImageTransformer.ProbeResult.Skipped })
            } finally {
                client.close()
            }
        }

    @Test
    fun test_e_cancelled_probe_rethrows_cancellation_and_never_caches_allowed() =
        runBlocking {
            val attempts = AtomicInteger(0)
            val firstStarted = CompletableDeferred<Unit>()
            val engine =
                MockEngine {
                    val call = attempts.incrementAndGet()
                    if (call == 1) {
                        firstStarted.complete(Unit)
                        delay(60_000L)
                    }
                    respond(
                        content = "",
                        status = HttpStatusCode.OK,
                        headers =
                            headersOf(
                                HttpHeaders.ContentLength,
                                (MarkdownImageTransformer.MAX_IMAGE_BYTES + 42L).toString(),
                            ),
                    )
                }
            val client = HttpClient(engine)
            try {
                val transformer = MarkdownImageTransformer(client)
                val url = "https://cdn.test/cancel-check.png"
                val cancelledJob = async { transformer.probeUrl(url) }
                firstStarted.await()
                cancelledJob.cancel()

                var caughtCancellation = false
                try {
                    cancelledJob.await()
                } catch (_: CancellationException) {
                    caughtCancellation = true
                }
                assertTrue(caughtCancellation, "Cancelled probe must rethrow CancellationException")
                assertNull(
                    MarkdownImageTransformer.cachedProbeResultForTest(url),
                    "Cancelled probe must never poison cache with Allowed",
                )

                val second = transformer.probeUrl(url)
                assertIs<MarkdownImageTransformer.ProbeResult.Skipped>(second)
                assertEquals(2, attempts.get())
            } finally {
                client.close()
            }
        }

    @Test
    fun test_e_lru_cache_evicts_oldest_entries_at_512_cap() {
        runBlocking {
            val engine =
                MockEngine {
                    respond(
                        content = "",
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentLength, "512"),
                    )
                }
            val client = HttpClient(engine)
            try {
                val transformer = MarkdownImageTransformer(client)
                repeat(520) { idx ->
                    val res = transformer.probeUrl("https://cdn.test/lru-$idx.png")
                    assertIs<MarkdownImageTransformer.ProbeResult.Allowed>(res)
                }
                assertEquals(MarkdownImageTransformer.MAX_CACHE_ENTRIES, MarkdownImageTransformer.cacheSizeForTest())
                assertNull(MarkdownImageTransformer.cachedProbeResultForTest("https://cdn.test/lru-0.png"))
                assertIs<MarkdownImageTransformer.ProbeResult.Allowed>(
                    MarkdownImageTransformer.cachedProbeResultForTest("https://cdn.test/lru-519.png"),
                )
            } finally {
                client.close()
            }
        }
    }

    private fun updatePeak(
        peak: AtomicInteger,
        candidate: Int,
    ) {
        while (true) {
            val prev = peak.get()
            if (candidate <= prev) return
            if (peak.compareAndSet(prev, candidate)) return
        }
    }
}

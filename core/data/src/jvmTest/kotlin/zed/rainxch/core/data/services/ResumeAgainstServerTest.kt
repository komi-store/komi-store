package zed.rainxch.core.data.services

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.data.download.AssetSourceGoneException
import zed.rainxch.core.data.download.DownloadFileKeyLock
import zed.rainxch.core.data.download.PartialIdentity
import zed.rainxch.core.data.download.PartialNaming
import zed.rainxch.core.data.download.PartialRetry
import zed.rainxch.core.data.network.StreamDigestVerifier
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.network.AssetIdentity
import zed.rainxch.core.domain.utils.AssetFileName
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ResumeAgainstServerTest {
    private val body = ByteArray(4096) { (it * 7 and 0xFF).toByte() }
    private val resumeFrom = 500L
    private val scopedName = AssetFileName.scoped("owner", "repo", "app.apk")
    private val identity =
        AssetIdentity(assetId = 42L, digest = "sha256:" + sha256Hex(body), size = body.size.toLong())

    @Test
    fun a_206_at_the_requested_offset_resumes_and_lands_the_whole_asset() =
        runBlocking {
            withServer(Mode.HONOUR_RANGE) { server ->
                withTempDownloadsDir { dir ->
                    writeResumablePartial(dir)
                    val downloader = newDownloader(dir)

                    downloader
                        .download(
                            url = server.url,
                            suggestedFileName = scopedName,
                            bypassMirror = true,
                            identity = identity,
                        ).toList()

                    assertContentEquals(body, File(dir, scopedName).readBytes())
                    assertEquals(listOf("bytes=$resumeFrom-"), server.ranges)
                }
            }
        }

    @Test
    fun an_unknown_total_cannot_turn_a_partial_response_into_a_finished_file() =
        runBlocking {
            withServer(Mode.UNKNOWN_TOTAL) { server ->
                withTempDownloadsDir { dir ->
                    val unknownSize = identity.copy(digest = null, size = -1L)
                    writeResumablePartial(dir, unknownSize)
                    newDownloader(dir).download(server.url, scopedName, identity = unknownSize).toList()

                    assertContentEquals(body, File(dir, scopedName).readBytes())
                    assertEquals(listOf("bytes=$resumeFrom-", null), server.ranges)
                }
            }
        }

    @Test
    fun a_known_asset_size_allows_a_complete_resume_with_a_wildcard_total() =
        runBlocking {
            withServer(Mode.WILDCARD_TAIL) { server ->
                withTempDownloadsDir { dir ->
                    writeResumablePartial(dir)
                    newDownloader(dir).download(server.url, scopedName, identity = identity).toList()

                    assertContentEquals(body, File(dir, scopedName).readBytes())
                    assertEquals(listOf("bytes=$resumeFrom-"), server.ranges)
                }
            }
        }

    @Test
    fun a_206_naming_a_different_span_restarts_instead_of_splicing() =
        runBlocking {
            withServer(Mode.ANSWER_206_FOR_THE_WRONG_SPAN) { server ->
                withTempDownloadsDir { dir ->
                    writeResumablePartial(dir)
                    val downloader = newDownloader(dir)

                    downloader
                        .download(
                            url = server.url,
                            suggestedFileName = scopedName,
                            bypassMirror = true,
                            identity = identity,
                        ).toList()

                    assertContentEquals(
                        body,
                        File(dir, scopedName).readBytes(),
                        "the asset, not our prefix spliced onto a body that did not continue it",
                    )
                    assertEquals(
                        "bytes=$resumeFrom-",
                        server.ranges.first(),
                        "the partial must genuinely have been offered for resume",
                    )
                    assertNull(
                        server.ranges.getOrNull(1),
                        "the restart must re-request without a Range header",
                    )
                }
            }
        }

    @Test
    fun a_cancel_during_the_retry_backoff_stops_the_transfer() =
        runBlocking {
            withTimeout(30_000) {
                withServer(Mode.FAIL_FIRST_REQUEST) { server ->
                    withTempDownloadsDir { dir ->
                        val downloader = newDownloader(dir)

                        var failure: Throwable? = null
                        val job =
                            launch(Dispatchers.IO) {
                                try {
                                    downloader
                                        .download(
                                            url = server.url,
                                            suggestedFileName = scopedName,
                                            bypassMirror = true,
                                            identity = identity,
                                        ).toList()
                                } catch (e: Throwable) {
                                    failure = e
                                }
                            }

                        assertTrue(
                            server.awaitFirstRequest(10_000),
                            "the first attempt must reach the server",
                        )
                        Thread.sleep(BACKOFF_WINDOW_PROBE_MILLIS)

                        assertTrue(
                            downloader.cancelDownload(scopedName),
                            "a live transfer existed, so the pause must be accepted",
                        )

                        job.join()

                        assertTrue(
                            failure != null,
                            "the transfer must end, not run on to completion after being cancelled",
                        )
                        assertEquals(
                            1,
                            server.requestCount,
                            "the retry must never reach the server",
                        )
                        assertTrue(
                            !File(dir, scopedName).exists(),
                            "nothing was downloaded, so no finished file may be left behind",
                        )
                    }
                }
            }
        }

    @Test
    fun a_source_without_range_support_rewrites_the_partial_instead_of_splicing() =
        runBlocking {
            withServer(Mode.IGNORE_RANGE) { server ->
                withTempDownloadsDir { dir ->
                    writeResumablePartial(dir)
                    val downloader = newDownloader(dir)

                    downloader
                        .download(
                            url = server.url,
                            suggestedFileName = scopedName,
                            bypassMirror = true,
                            identity = identity,
                        ).toList()

                    assertContentEquals(
                        body,
                        File(dir, scopedName).readBytes(),
                        "a 200 says the server ignored Range, so the partial had to be rewritten",
                    )
                    assertEquals(
                        "bytes=$resumeFrom-",
                        server.ranges.first(),
                        "the partial must genuinely have been offered for resume first",
                    )
                    assertEquals(
                        1,
                        server.requestCount,
                        "the fallback is a rewrite, not an error, so it must not need a retry",
                    )
                    assertTrue(
                        !File(dir, PartialNaming.meta(scopedName)).exists(),
                        "completing the transfer consumes the sidecar",
                    )
                }
            }
        }

    @Test
    fun a_gone_asset_drops_the_partial_and_fails_without_retrying() =
        runBlocking {
            withServer(Mode.GONE) { server ->
                withTempDownloadsDir { dir ->
                    writeResumablePartial(dir)
                    val downloader = newDownloader(dir)

                    assertFailsWith<AssetSourceGoneException> {
                        downloader
                            .download(
                                url = server.url,
                                suggestedFileName = scopedName,
                                bypassMirror = true,
                                identity = identity,
                            ).toList()
                    }

                    assertEquals(1, server.requestCount)
                    assertTrue(!File(dir, PartialNaming.part(scopedName)).exists())
                    assertTrue(!File(dir, PartialNaming.meta(scopedName)).exists())
                }
            }
        }

    @Test
    fun a_complete_partial_is_finished_without_a_request() =
        runBlocking {
            withServer(Mode.HONOUR_RANGE) { server ->
                withTempDownloadsDir { dir ->
                    writeResumablePartial(dir, bytes = body)

                    newDownloader(dir).download(server.url, scopedName, bypassMirror = true, identity = identity).toList()

                    assertContentEquals(body, File(dir, scopedName).readBytes())
                    assertEquals(0, server.requestCount)
                    assertTrue(!File(dir, PartialNaming.part(scopedName)).exists())
                }
            }
        }

    @Test
    fun a_complete_partial_of_unknown_size_is_finished_when_the_server_has_nothing_more() =
        runBlocking {
            withServer(Mode.HONOUR_RANGE) { server ->
                withTempDownloadsDir { dir ->
                    val unknownSize = identity.copy(digest = null, size = -1L)
                    writeResumablePartial(dir, unknownSize, bytes = body)

                    newDownloader(dir).download(server.url, scopedName, bypassMirror = true, identity = unknownSize).toList()

                    assertContentEquals(body, File(dir, scopedName).readBytes())
                    assertEquals(listOf<String?>("bytes=${body.size}-"), server.ranges)
                }
            }
        }

    @Test
    fun a_file_of_another_size_than_the_release_lists_is_not_accepted() =
        runBlocking {
            withServer(Mode.HONOUR_RANGE) { server ->
                withTempDownloadsDir { dir ->
                    val replaced = identity.copy(digest = null, size = body.size + 1L)

                    assertFailsWith<AssetSourceGoneException> {
                        newDownloader(dir).download(server.url, scopedName, bypassMirror = true, identity = replaced).toList()
                    }

                    assertEquals(1, server.requestCount)
                    assertTrue(!File(dir, scopedName).exists())
                }
            }
        }

    @Test
    fun discarding_a_download_leaves_the_part_that_another_download_is_writing() =
        runBlocking {
            withTempDownloadsDir { dir ->
                val lock = DownloadFileKeyLock()
                val downloader = newDownloader(dir, lock)
                writeResumablePartial(dir)

                lock.withFileKeyLock(DownloadFileKeyLock.fileKey(dir, scopedName)) {
                    assertFalse(downloader.discardPartial(scopedName))
                }
                assertTrue(File(dir, PartialNaming.part(scopedName)).exists())

                assertTrue(downloader.discardPartial(scopedName))
                assertFalse(File(dir, PartialNaming.part(scopedName)).exists())
            }
        }

    private enum class Mode {
        HONOUR_RANGE,

        UNKNOWN_TOTAL,

        WILDCARD_TAIL,

        ANSWER_206_FOR_THE_WRONG_SPAN,

        IGNORE_RANGE,

        FAIL_FIRST_REQUEST,

        GONE,
    }

    private class RangeServer(
        private val body: ByteArray,
        private val mode: Mode,
    ) {
        private val pool = Executors.newFixedThreadPool(4)
        private val server =
            HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
                executor = pool
                createContext("/app.apk") { exchange -> respond(exchange) }
            }
        private val requestLog = Collections.synchronizedList(mutableListOf<String?>())
        private val arrival = CountDownLatch(1)

        val url: String get() = "http://127.0.0.1:${server.address.port}/app.apk"
        val requestCount: Int get() = requestLog.size

        val ranges: List<String?> get() = requestLog.toList()

        fun start() = server.start()

        fun stop() {
            server.stop(0)
            pool.shutdownNow()
        }

        fun awaitFirstRequest(timeoutMillis: Long): Boolean = arrival.await(timeoutMillis, TimeUnit.MILLISECONDS)

        private fun respond(exchange: HttpExchange) {
            val range = exchange.requestHeaders.getFirst("Range")
            requestLog.add(range)
            if (requestLog.size == 1) arrival.countDown()

            if (mode == Mode.FAIL_FIRST_REQUEST && requestLog.size == 1) {
                exchange.sendResponseHeaders(500, -1)
                exchange.close()
                return
            }

            if (mode == Mode.GONE) {
                exchange.sendResponseHeaders(404, -1)
                exchange.close()
                return
            }

            if (mode == Mode.IGNORE_RANGE) {
                send(exchange, 200, body, contentRange = null)
                return
            }

            val requested =
                range?.let {
                    RANGE_HEADER
                        .find(it)
                        ?.groupValues
                        ?.get(1)
                        ?.toLong()
                }
            if (requested == null) {
                send(exchange, 200, body, contentRange = null)
                return
            }
            if (requested >= body.size) {
                exchange.responseHeaders.add("Content-Range", "bytes */${body.size}")
                exchange.sendResponseHeaders(416, -1)
                exchange.close()
                return
            }
            when (mode) {
                Mode.UNKNOWN_TOTAL, Mode.WILDCARD_TAIL -> {
                    val end = if (mode == Mode.UNKNOWN_TOTAL) body.size / 2 else body.size
                    send(
                        exchange,
                        206,
                        body.copyOfRange(requested.toInt(), end),
                        contentRange = "bytes $requested-${end - 1}/*",
                    )
                }

                Mode.ANSWER_206_FOR_THE_WRONG_SPAN -> {
                    send(exchange, 206, body, contentRange = "bytes 0-${body.size - 1}/${body.size}")
                }

                else -> {
                    send(
                        exchange,
                        206,
                        body.copyOfRange(requested.toInt(), body.size),
                        contentRange = "bytes $requested-${body.size - 1}/${body.size}",
                    )
                }
            }
        }

        private fun send(
            exchange: HttpExchange,
            code: Int,
            payload: ByteArray,
            contentRange: String?,
        ) {
            if (contentRange != null) exchange.responseHeaders.add("Content-Range", contentRange)
            exchange.sendResponseHeaders(code, payload.size.toLong())
            exchange.responseBody.use { it.write(payload) }
        }
    }

    private inline fun withServer(
        mode: Mode,
        block: (RangeServer) -> Unit,
    ) {
        val server = RangeServer(body, mode)
        server.start()
        try {
            block(server)
        } finally {
            server.stop()
        }
    }

    private fun writeResumablePartial(
        dir: File,
        asset: AssetIdentity = identity,
        bytes: ByteArray = body.copyOfRange(0, resumeFrom.toInt()),
    ) {
        File(dir, PartialNaming.part(scopedName)).writeBytes(bytes)
        File(dir, PartialNaming.meta(scopedName)).writeText(
            PartialIdentity(assetId = asset.assetId, digest = asset.digest, size = asset.size)
                .serialize(),
        )
    }

    private fun newDownloader(
        dir: File,
        fileKeyLock: DownloadFileKeyLock = DownloadFileKeyLock(),
    ) =
        DesktopDownloader(
            files = FakeFileLocations(dir),
            tokenStore = FakeTokenStore(),
            digestVerifier = StreamDigestVerifier,
            fileKeyLock = fileKeyLock,
            proxyConfigFlow = MutableStateFlow(ProxyConfig.System),
        )

    private suspend fun withTempDownloadsDir(block: suspend (File) -> Unit) {
        val dir = Files.createTempDirectory("komi-resume-server").toFile()
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private companion object {
        val RANGE_HEADER = Regex("""bytes=(\d+)-""")

        val BACKOFF_WINDOW_PROBE_MILLIS = PartialRetry.backoffMillis(0) / 3
    }
}

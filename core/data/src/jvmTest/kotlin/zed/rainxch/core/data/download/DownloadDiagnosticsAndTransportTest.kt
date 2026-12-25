package zed.rainxch.core.data.download

import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import zed.rainxch.core.data.network.DEFAULT_USER_AGENT
import zed.rainxch.core.data.network.OkHttpClientSupport
import zed.rainxch.core.data.network.Socks5AuthSocketFactory
import zed.rainxch.core.data.scheduling.FakeTokenStore
import zed.rainxch.core.data.scheduling.RecordingDiagnosticReporter
import zed.rainxch.core.data.services.DesktopDownloader
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.network.DigestVerifier
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.SchedulingFallbackEvent
import zed.rainxch.core.domain.system.FileLocationsProvider
import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLHandshakeException
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@Suppress("LongMethod")
class DownloadDiagnosticsAndTransportTest {
    @Test
    fun classify_failure_covers_all_eleven_kinds_and_sanitizes_query_tokens() {
        assertEquals(DownloadFailureKind.StallTimeout, DownloadDiagnostics.classifyFailure(IOException("Download stalled for 20000ms")))
        assertEquals(
            DownloadFailureKind.GatewayRefused,
            DownloadDiagnostics.classifyFailure(DownloadFailureException(FailureCode.CooldownActive)),
        )
        assertEquals(
            DownloadFailureKind.LocalStorage,
            DownloadDiagnostics.classifyFailure(
                DownloadFailureException(FailureCode.InsufficientStorage, targetDirectoryUnavailable = true),
            ),
        )
        assertEquals(
            DownloadFailureKind.LocalStorage,
            DownloadDiagnostics.classifyFailure(LocalIoFailure("disk full", IOException("ENOSPC"))),
        )
        assertEquals(DownloadFailureKind.AssetGone, DownloadDiagnostics.classifyFailure(AssetSourceGoneException(404)))
        assertEquals(DownloadFailureKind.DigestMismatch, DownloadDiagnostics.classifyFailure(IOException("SHA-256 digest mismatch")))
        assertEquals(DownloadFailureKind.HttpStatus, DownloadDiagnostics.classifyFailure(DownloadHttpStatusException(502)))
        assertEquals(DownloadFailureKind.TlsError, DownloadDiagnostics.classifyFailure(SSLHandshakeException("handshake failed")))
        assertEquals(DownloadFailureKind.DnsError, DownloadDiagnostics.classifyFailure(UnknownHostException("no.such.host")))
        assertEquals(DownloadFailureKind.ConnectTimeout, DownloadDiagnostics.classifyFailure(SocketTimeoutException("connect timed out")))
        assertEquals(DownloadFailureKind.ConnectTimeout, DownloadDiagnostics.classifyFailure(ConnectException("connection refused")))
        assertEquals(DownloadFailureKind.PeerConnectionClosed, DownloadDiagnostics.classifyFailure(EOFException("eof")))
        assertEquals(DownloadFailureKind.PeerConnectionClosed, DownloadDiagnostics.classifyFailure(IOException("connection closed")))
        assertEquals(DownloadFailureKind.PeerConnectionClosed, DownloadDiagnostics.classifyFailure(IOException("Unexpected end of stream")))
        assertEquals(DownloadFailureKind.PeerConnectionClosed, DownloadDiagnostics.classifyFailure(IOException("Broken pipe")))
        assertEquals(DownloadFailureKind.Unexpected, DownloadDiagnostics.classifyFailure(IllegalStateException("boom")))

        val sanitized =
            DownloadDiagnostics.sanitizeSummary(
                "failed fetching https://objects.githubusercontent.com/a/b.apk?token=SUPER_SECRET&sig=123 due to connection closed",
            )
        assertFalse(sanitized.contains("SUPER_SECRET"), "Query token must be stripped: $sanitized")
        assertTrue(sanitized.contains("https://objects.githubusercontent.com/a/b.apk"))
        assertEquals(
            "objects.githubusercontent.com",
            DownloadDiagnostics.sanitizeHost("https://objects.githubusercontent.com/a/b.apk?token=xyz"),
        )
    }

    @Test
    fun okhttp_client_support_configures_unresolved_proxies_socks5_auth_and_headers() {
        fun buildClient(cfg: ProxyConfig): OkHttpClient = OkHttpClientSupport.configureDownloadBuilder(OkHttpClient.Builder(), cfg).build()

        val noneClient = buildClient(ProxyConfig.None)
        assertEquals(Proxy.NO_PROXY, noneClient.proxy)
        OkHttpClientSupport.closeClient(noneClient)

        val sysClient = buildClient(ProxyConfig.System)
        assertNotNull(sysClient.proxySelector)
        OkHttpClientSupport.closeClient(sysClient)

        val httpClient = buildClient(ProxyConfig.Http("proxy.invalid", 8080, "alice", "secret"))
        val httpAddr = assertIs<InetSocketAddress>(httpClient.proxy?.address())
        assertTrue(httpAddr.isUnresolved, "HTTP proxy address must remain unresolved for remote DNS")
        assertEquals("proxy.invalid", httpAddr.hostString)
        assertEquals(8080, httpAddr.port)
        OkHttpClientSupport.closeClient(httpClient)

        val socksNoAuth = buildClient(ProxyConfig.Socks("socks.invalid", 1080))
        val socksAddr = assertIs<InetSocketAddress>(socksNoAuth.proxy?.address())
        assertTrue(socksAddr.isUnresolved, "SOCKS proxy address must remain unresolved")
        OkHttpClientSupport.closeClient(socksNoAuth)

        val socksAuth = buildClient(ProxyConfig.Socks("socks.invalid", 1080, "bob", "pw"))
        assertEquals(Proxy.NO_PROXY, socksAuth.proxy)
        assertIs<Socks5AuthSocketFactory>(socksAuth.socketFactory)
        OkHttpClientSupport.closeClient(socksAuth)

        val req =
            OkHttpClientSupport.buildDownloadRequest(
                DownloadHttpRequest(
                    url = "https://github.com/org/repo/releases/download/v1/app.apk",
                    host = "github.com",
                    rangeHeader = "bytes=100-",
                    includeAuth = true,
                    forceCloseConnection = true,
                ),
                githubToken = "gho_tok",
            )
        assertEquals(DEFAULT_USER_AGENT, req.header("User-Agent"))
        assertEquals("close", req.header("Connection"))
        assertEquals("bytes=100-", req.header("Range"))
        assertEquals("Bearer gho_tok", req.header("Authorization"))
    }

    @Test
    fun executor_evicts_after_response_close_sets_connection_close_on_retry_and_reports_redirected_host() =
        runBlocking {
            val dir = Files.createTempDirectory("dl-diag-test").toFile()
            val reporter = RecordingDiagnosticReporter()
            val events = CopyOnWriteArrayList<String>()
            val seenForceClose = CopyOnWriteArrayList<Boolean>()
            val executor =
                DownloadGatewayExecutor(
                    digestVerifier = NoOpVerifier,
                    delayFn = {},
                    diagnosticReporter = reporter,
                )
            try {
                val request =
                    DownloadTransferRequest(
                        downloadId = "dl-redirect-close",
                        initialUrl = "https://github.com/org/repo/releases/download/v1/app.apk",
                        safeName = "app.apk",
                        targetDir = dir,
                        bypassMirror = true,
                        identity = null,
                    )
                assertFailsWith<IOException> {
                    executor.executeDownload(
                        request = request,
                        isCancelled = { false },
                        registerCall = {},
                        callFactory = { req ->
                            seenForceClose += req.forceCloseConnection
                            if (req.host == "github.com") {
                                FakeCall(
                                    status = 302,
                                    headers = mapOf("Location" to "https://objects.githubusercontent.com/bucket/app.apk?token=SECRET"),
                                    onClose = { events += "close-redirect" },
                                )
                            } else {
                                FakeCall(
                                    status = 200,
                                    contentLength = 100L,
                                    body =
                                        object : InputStream() {
                                            private var emitted = false

                                            override fun read(): Int = -1

                                            override fun read(
                                                b: ByteArray,
                                                off: Int,
                                                len: Int,
                                            ): Int {
                                                if (!emitted) {
                                                    emitted = true
                                                    val chunk = "hello12345".encodeToByteArray()
                                                    chunk.copyInto(b, off)
                                                    return chunk.size
                                                }
                                                throw IOException("connection closed")
                                            }
                                        },
                                    onClose = { events += "close-body" },
                                )
                            }
                        },
                        emit = {},
                        evictConnections = { events += "evict" },
                    )
                }

                // Attempt 1 had forceClose=false; Attempt 2 retry must force Connection: close.
                assertTrue(seenForceClose.size >= 4)
                assertFalse(seenForceClose[0])
                assertTrue(seenForceClose[2], "Retry attempt after connection closed must set forceCloseConnection=true")

                // Eviction must strictly occur AFTER response.close().
                val firstCloseIdx = events.indexOf("close-body")
                val firstEvictIdx = events.indexOf("evict")
                assertTrue(firstCloseIdx in 0 until firstEvictIdx, "evictConnections must run strictly after response.close(): $events")

                // Direct terminal failure must emit 1 ERROR DownloadTransferFailed with redirected host and real byte count.
                val errors =
                    reporter.events
                        .filterIsInstance<SchedulingFallbackEvent>()
                        .filter { it.fallbackKind == DownloadDiagnostics.KIND_TRANSFER_FAILED }
                assertEquals(1, errors.size)
                val event = errors.single()
                assertEquals(DiagnosticSeverity.ERROR, event.severity)
                assertEquals("objects.githubusercontent.com", event.host)
                assertEquals("objects.githubusercontent.com", event.extraData["host"])
                assertEquals(DownloadFailureKind.PeerConnectionClosed.wireName, event.extraData["failureKind"])
                assertEquals("10", event.extraData["bytesReceived"])
                assertFalse(event.extraData["summary"].orEmpty().contains("SECRET"))
            } finally {
                dir.deleteRecursively()
            }
        }

    @Test
    fun desktop_downloader_loopback_recovers_from_peer_close_with_connection_close_and_reports_via_reporter() =
        runBlocking {
            val dir = Files.createTempDirectory("desktop-dl-loopback").toFile()
            val reporter = RecordingDiagnosticReporter()
            val payload = ByteArray(1024) { (it % 127).toByte() }
            val requestCount = AtomicInteger(0)
            val seenUserAgents = CopyOnWriteArrayList<String>()
            val seenConnections = CopyOnWriteArrayList<String>()
            val server = ServerSocket(0)
            val serverThread =
                thread(isDaemon = true) {
                    repeat(2) {
                        val socket = server.accept()
                        socket.use { s ->
                            val reader = s.getInputStream().bufferedReader()
                            val headers = mutableMapOf<String, String>()
                            var line = reader.readLine()
                            while (!line.isNullOrEmpty()) {
                                val colon = line.indexOf(':')
                                if (colon > 0) {
                                    headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
                                }
                                line = reader.readLine()
                            }
                            seenUserAgents += headers["user-agent"].orEmpty()
                            seenConnections += headers["connection"].orEmpty()
                            val attempt = requestCount.incrementAndGet()
                            val out = s.getOutputStream()
                            if (attempt == 1) {
                                // Send partial 256 bytes and abruptly close socket to simulate peer connection reset/close.
                                out.write(
                                    (
                                        "HTTP/1.1 200 OK\r\n" +
                                            "Content-Length: ${payload.size}\r\n" +
                                            "Accept-Ranges: bytes\r\n" +
                                            "\r\n"
                                    ).encodeToByteArray(),
                                )
                                out.write(payload, 0, 256)
                                out.flush()
                            } else {
                                val range = headers["range"].orEmpty()
                                val start = range.removePrefix("bytes=").substringBefore('-').toIntOrNull() ?: 0
                                val remaining = payload.size - start
                                val statusLine = if (start > 0) "HTTP/1.1 206 Partial Content" else "HTTP/1.1 200 OK"
                                val contentRange =
                                    if (start > 0) "Content-Range: bytes $start-${payload.size - 1}/${payload.size}\r\n" else ""
                                out.write(
                                    (
                                        "$statusLine\r\n" +
                                            "Content-Length: $remaining\r\n" +
                                            contentRange +
                                            "Connection: close\r\n" +
                                            "\r\n"
                                    ).encodeToByteArray(),
                                )
                                out.write(payload, start, remaining)
                                out.flush()
                            }
                        }
                    }
                }
            try {
                val downloader =
                    DesktopDownloader(
                        files = TempLocations(dir),
                        tokenStore = FakeTokenStore(null),
                        digestVerifier = NoOpVerifier,
                        diagnosticReporter = reporter,
                        proxyConfigProvider = { ProxyConfig.None },
                    )
                val url = "http://127.0.0.1:${server.localPort}/release.bin"
                downloader.download(url, suggestedFileName = "release.bin", bypassMirror = true).collect()

                val outputFile = File(dir, "release.bin")
                assertTrue(outputFile.exists())
                assertEquals(payload.size.toLong(), outputFile.length())
                assertTrue(outputFile.readBytes().contentEquals(payload))
                assertEquals(2, requestCount.get())
                assertTrue(seenUserAgents.all { it == DEFAULT_USER_AGENT }, "Expected standard User-Agent: $seenUserAgents")
                assertEquals("close", seenConnections[1].lowercase(), "Retry request must send Connection: close")
            } finally {
                server.close()
                serverThread.join(2_000L)
                dir.deleteRecursively()
            }
        }

    @Test
    fun stream_reset_message_classifies_as_peer_connection_closed_without_okhttp_internal_type() {
        val direct = DownloadDiagnostics.classifyFailure(IOException("stream was reset: CANCEL"))
        val wrapped =
            DownloadDiagnostics.classifyFailure(
                RuntimeException("transfer aborted", IOException("stream was reset: INTERNAL_ERROR")),
            )

        assertEquals(DownloadFailureKind.PeerConnectionClosed, direct)
        assertEquals(DownloadFailureKind.PeerConnectionClosed, wrapped)
    }

    private class FakeCall(
        private val status: Int,
        private val contentLength: Long = 0L,
        private val headers: Map<String, String> = emptyMap(),
        private val body: InputStream = ByteArrayInputStream(ByteArray(0)),
        private val onClose: () -> Unit = {},
    ) : DownloadHttpCall {
        private var canceled = false

        override fun execute(): DownloadHttpResponse =
            object : DownloadHttpResponse {
                override val statusCode: Int = status
                override val contentLength: Long = this@FakeCall.contentLength

                override fun header(name: String): String? = headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

                override fun openBodyStream(): InputStream = body

                override fun close() {
                    onClose()
                }
            }

        override fun cancel() {
            canceled = true
        }

        override fun isCanceled(): Boolean = canceled
    }

    private class TempLocations(
        private val dir: File,
    ) : FileLocationsProvider {
        override fun appDownloadsDir(): String = dir.absolutePath

        override fun userDownloadsDir(): String = dir.absolutePath

        override fun externalDownloadsDir(): String = dir.absolutePath

        override fun internalDownloadsDir(): String = dir.absolutePath

        override fun isInternalDownloadFallbackActive(): Boolean = false

        override fun activateInternalDownloadFallback() = Unit

        override fun setInternalDownloadFallbackActive(active: Boolean) = Unit

        override fun setExecutableIfNeeded(path: String) = Unit

        override fun getCacheSizeBytes(): Long = 0L

        override fun clearCacheFiles(): Boolean = true
    }

    private object NoOpVerifier : DigestVerifier {
        override suspend fun verify(
            filePath: String,
            expectedDigest: String,
        ): String? = null

        override suspend fun computeSha256(filePath: String): String? = null
    }
}

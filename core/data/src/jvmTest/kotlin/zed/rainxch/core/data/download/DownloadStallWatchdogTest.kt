package zed.rainxch.core.data.download

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.data.mirror.RoutePlanSnapshot
import zed.rainxch.core.data.network.ProxyManager
import zed.rainxch.core.data.scheduling.AdapterSignal
import zed.rainxch.core.data.scheduling.FakeMonotonicClock
import zed.rainxch.core.domain.model.mirror.MirrorPreference
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.model.settings.ProxyScope
import zed.rainxch.core.domain.network.AssetIdentity
import zed.rainxch.core.domain.scheduling.FailureCode
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DownloadStallWatchdogTest {
    private lateinit var savedSnapshot: ProxyManager.TestSnapshot

    @BeforeTest
    fun captureProxyAndMirror() {
        savedSnapshot = ProxyManager.captureTestSnapshot()
    }

    @AfterTest
    fun resetProxyAndMirror() {
        ProxyManager.restoreTestSnapshot(savedSnapshot)
    }

    @Test
    fun normalStallTriggersAt10sAndProgressResetsDeadline() =
        runBlocking {
            val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
            val canceled = CompletableDeferred<Unit>()
            val watchdog =
                DownloadStallWatchdog(
                    clock = clock,
                    networkGenerationProvider = { 0L },
                    normalStallTimeoutMs = 10_000L,
                    pollIntervalMs = 5L,
                )

            val session = watchdog.startSession(watchMirror = true) { canceled.complete(Unit) }
            try {
                clock.advanceMs(9_000L)
                delay(25L)
                assertNull(session.interruptReason(), "Must not trigger before 10s stall threshold")

                session.onBytesReceived(1024)
                clock.advanceMs(9_000L)
                delay(25L)
                assertNull(session.interruptReason(), "Receiving bytes must reset the 10s stall deadline")

                clock.advanceMs(1_500L)
                withTimeout(2_000L) { canceled.await() }
                assertEquals(StallInterruptReason.StallTimeout, session.interruptReason())
            } finally {
                session.stop()
            }
        }

    @Test
    fun waitingForTheFirstByteHasItsOwnLongerLimit() =
        runBlocking {
            val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
            val watchdog = DownloadStallWatchdog(clock = clock, networkGenerationProvider = { 0L }, pollIntervalMs = 5L)
            val lastRouteCanceled = CompletableDeferred<Unit>()
            val lastRoute = watchdog.startSession(watchMirror = true) { lastRouteCanceled.complete(Unit) }
            val otherRouteCanceled = CompletableDeferred<Unit>()
            val otherRoute =
                watchdog.startSession(
                    watchMirror = true,
                    ttfbTimeoutMs = DownloadStallWatchdog.DEFAULT_INTERMEDIATE_TTFB_TIMEOUT_MS,
                ) { otherRouteCanceled.complete(Unit) }
            try {
                clock.advanceMs(DownloadStallWatchdog.DEFAULT_INTERMEDIATE_TTFB_TIMEOUT_MS)
                withTimeout(2_000L) { otherRouteCanceled.await() }

                clock.advanceMs(15_000L)
                delay(25L)
                assertNull(lastRoute.interruptReason(), "Connecting must not be measured with the 10s stall limit")

                clock.advanceMs(5_000L)
                withTimeout(2_000L) { lastRouteCanceled.await() }
                assertEquals(StallInterruptReason.StallTimeout, lastRoute.interruptReason())
            } finally {
                lastRoute.stop()
                otherRoute.stop()
            }
        }

    @Test
    fun networkGenerationChangeTriggers1500msExemptReconnectUpToTwice() =
        runBlocking {
            val dir = Files.createTempDirectory("komi-dl-netgen-ok").toFile()
            try {
                val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
                val gateway = RecordingGateway(clock = clock)
                val netGen = AtomicLong(0L)
                val watchdog = buildNetGenWatchdog(clock, netGen)
                val executor = buildWatchdogExecutor(gateway, watchdog)
                val attempts = AtomicInteger(0)
                val finalBytes = "recovered-after-two-net-switches".toByteArray()

                executor.executeDownload(
                    request =
                        DownloadTransferRequest(
                            downloadId = "dl-netgen-ok",
                            initialUrl = "https://objects.githubusercontent.com/netgen.apk",
                            safeName = "netgen.apk",
                            targetDir = dir,
                            bypassMirror = true,
                            identity = AssetIdentity(assetId = 30L, size = finalBytes.size.toLong()),
                        ),
                    isCancelled = { false },
                    registerCall = {},
                    callFactory = {
                        if (attempts.incrementAndGet() <= 2) {
                            StallingCancelableCall(length = finalBytes.size.toLong()) {
                                netGen.incrementAndGet()
                                clock.advanceMs(1_600L)
                            }
                        } else {
                            FakeHttpCall(FakeHttpResponse(200, finalBytes.size.toLong(), bodyBytes = finalBytes))
                        }
                    },
                    emit = {},
                )

                assertEquals(3, attempts.get())
                assertEquals(finalBytes.toList(), File(dir, "netgen.apk").readBytes().toList())
                val firstTwoSignals = gateway.signals.take(2).map { it.second }
                assertTrue(
                    firstTwoSignals.all {
                        it is AdapterSignal.TargetTerminal && it.kind == AdapterSignal.TerminalKind.CleanCancelled
                    },
                    "First 2 network generation reconnects must be exempt CleanCancelled; got $firstTwoSignals",
                )
            } finally {
                dir.deleteRecursively()
            }
        }

    @Test
    fun networkGenerationChangeExhaustsAfterTwoExemptionsAndReportsHardFail() =
        runBlocking {
            val dir = Files.createTempDirectory("komi-dl-netgen-fail").toFile()
            try {
                val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
                val gateway = RecordingGateway(clock = clock)
                val netGen = AtomicLong(0L)
                val watchdog = buildNetGenWatchdog(clock, netGen)
                val executor = buildWatchdogExecutor(gateway, watchdog)
                val failAttempts = AtomicInteger(0)

                val failure =
                    assertFailsWith<DownloadFailureException> {
                        executor.executeDownload(
                            request =
                                DownloadTransferRequest(
                                    downloadId = "dl-netgen-fail",
                                    initialUrl = "https://objects.githubusercontent.com/netgen-fail.apk",
                                    safeName = "netgen-fail.apk",
                                    targetDir = dir,
                                    bypassMirror = true,
                                    identity = AssetIdentity(assetId = 31L, size = 100L),
                                ),
                            isCancelled = { false },
                            registerCall = {},
                            callFactory = {
                                failAttempts.incrementAndGet()
                                StallingCancelableCall {
                                    netGen.incrementAndGet()
                                    clock.advanceMs(1_600L)
                                }
                            },
                            emit = {},
                        )
                    }

                assertEquals(FailureCode.NetworkUnreachable, failure.failureCode)
                assertEquals(3, failAttempts.get(), "Must allow 2 exempt reconnects and fail on the 3rd")
                assertTrue(gateway.signals.last().second is AdapterSignal.HardFail)
            } finally {
                dir.deleteRecursively()
            }
        }

    @Test
    fun networkChangesDoNotAddUpWhileTheDownloadMovesForward() =
        runBlocking {
            val dir = Files.createTempDirectory("komi-dl-netgen-moving").toFile()
            try {
                val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
                val netGen = AtomicLong(0L)
                val executor = buildWatchdogExecutor(RecordingGateway(clock = clock), buildNetGenWatchdog(clock, netGen))
                val attempts = AtomicInteger(0)
                val size = 5

                executor.executeDownload(
                    request =
                        DownloadTransferRequest(
                            downloadId = "dl-netgen-moving",
                            initialUrl = "https://objects.githubusercontent.com/netgen-moving.apk",
                            safeName = "netgen-moving.apk",
                            targetDir = dir,
                            bypassMirror = true,
                            identity = AssetIdentity(assetId = 32L, size = size.toLong()),
                        ),
                    isCancelled = { false },
                    registerCall = {},
                    callFactory = { req ->
                        attempts.incrementAndGet()
                        val from =
                            req.rangeHeader
                                ?.removePrefix("bytes=")
                                ?.removeSuffix("-")
                                ?.toInt() ?: 0
                        val status = if (from == 0) 200 else 206
                        val headers = if (from == 0) emptyMap() else mapOf("Content-Range" to "bytes $from-${size - 1}/$size")
                        if (from == size - 1) {
                            FakeHttpCall(FakeHttpResponse(status, 1L, headers, bodyBytes = ByteArray(1)))
                        } else {
                            StallingCancelableCall(status, (size - from).toLong(), headers, bytesBeforeStall = 1) {
                                netGen.incrementAndGet()
                                clock.advanceMs(1_600L)
                            }
                        }
                    },
                    emit = {},
                )

                assertEquals(size, attempts.get(), "every network change came after new bytes")
                assertEquals(size.toLong(), File(dir, "netgen-moving.apk").length())
            } finally {
                dir.deleteRecursively()
            }
        }

    private fun buildWatchdogExecutor(
        gateway: RecordingGateway,
        watchdog: DownloadStallWatchdog,
    ): DownloadGatewayExecutor =
        DownloadGatewayExecutor(
            gateway = gateway,
            stallWatchdog = watchdog,
            digestVerifier = PassDigestVerifier,
            delayFn = {},
        )

    private fun buildNetGenWatchdog(
        clock: FakeMonotonicClock,
        netGen: AtomicLong,
    ): DownloadStallWatchdog =
        DownloadStallWatchdog(
            clock = clock,
            networkGenerationProvider = { netGen.get() },
            normalStallTimeoutMs = 10_000L,
            networkChangeStallTimeoutMs = 1_500L,
            pollIntervalMs = 5L,
        )

    @Test
    fun proxyOrMirrorChangeCancelsImmediatelyAtZeroDelayAndRespectsBypassMirror() =
        runBlocking {
            val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
            val watchdog =
                DownloadStallWatchdog(
                    clock = clock,
                    networkGenerationProvider = { 0L },
                    normalStallTimeoutMs = 10_000L,
                    pollIntervalMs = 50L,
                )

            // 1. Proxy change immediately triggers ProxyOrMirrorChanged without advancing clock.
            val proxyCanceled = CompletableDeferred<Unit>()
            val proxySession = watchdog.startSession(watchMirror = false) { proxyCanceled.complete(Unit) }
            try {
                ProxyManager.setConfig(ProxyScope.DOWNLOAD, ProxyConfig.Http(host = "127.0.0.1", port = 8888))
                withTimeout(2_000L) { proxyCanceled.await() }
                assertEquals(StallInterruptReason.ProxyOrMirrorChanged, proxySession.interruptReason())
            } finally {
                proxySession.stop()
            }

            // 2. Mirror change triggers when watchMirror = true, but does NOT trigger when watchMirror = false.
            val bypassCanceled = CompletableDeferred<Unit>()
            val bypassSession = watchdog.startSession(watchMirror = false) { bypassCanceled.complete(Unit) }
            val mirrorCanceled = CompletableDeferred<Unit>()
            val mirrorSession = watchdog.startSession(watchMirror = true) { mirrorCanceled.complete(Unit) }
            try {
                ProxyManager.setRoutePlan(
                    RoutePlanSnapshot(
                        preference = MirrorPreference.PinnedSingle("gh_proxy_com"),
                    ),
                )
                withTimeout(2_000L) { mirrorCanceled.await() }
                assertEquals(StallInterruptReason.ProxyOrMirrorChanged, mirrorSession.interruptReason())
                delay(30L)
                assertNull(bypassSession.interruptReason(), "Direct bypassMirror download must ignore mirror switch")
            } finally {
                mirrorSession.stop()
                bypassSession.stop()
            }
        }
}

private class StallingCancelableCall(
    private val status: Int = 200,
    private val length: Long = 100L,
    private val headers: Map<String, String> = emptyMap(),
    private var bytesBeforeStall: Int = 0,
    private val onStall: () -> Unit,
) : DownloadHttpCall {
    private val cancelLatch = CountDownLatch(1)

    @Volatile
    private var canceled = false

    override fun execute(): DownloadHttpResponse =
        object : DownloadHttpResponse {
            override val statusCode: Int = status
            override val contentLength: Long = length

            override fun header(name: String): String? = headers[name]

            override fun openBodyStream(): InputStream =
                object : InputStream() {
                    override fun read(): Int = read(ByteArray(1), 0, 1)

                    override fun read(
                        b: ByteArray,
                        off: Int,
                        len: Int,
                    ): Int {
                        if (bytesBeforeStall > 0) {
                            return bytesBeforeStall.also { bytesBeforeStall = 0 }
                        }
                        onStall()
                        cancelLatch.await(3, TimeUnit.SECONDS)
                        throw IOException("Call canceled by watchdog")
                    }
                }

            override fun close() = Unit
        }

    override fun cancel() {
        canceled = true
        cancelLatch.countDown()
    }

    override fun isCanceled(): Boolean = canceled
}

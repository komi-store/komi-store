package zed.rainxch.core.data.download

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.data.network.ProxyManager
import zed.rainxch.core.data.scheduling.ActiveCooldown
import zed.rainxch.core.data.scheduling.AdapterSignal
import zed.rainxch.core.data.scheduling.AuthFreezeLease
import zed.rainxch.core.data.scheduling.DefaultNetworkGateway
import zed.rainxch.core.data.scheduling.EgressCooldownSource
import zed.rainxch.core.data.scheduling.FakeMonotonicClock
import zed.rainxch.core.data.scheduling.NetworkAttemptContext
import zed.rainxch.core.data.scheduling.NetworkEgress
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.data.scheduling.NetworkGatewayConfig
import zed.rainxch.core.data.scheduling.NetworkSource
import zed.rainxch.core.data.scheduling.NetworkTrafficClass
import zed.rainxch.core.data.scheduling.RecordingDiagnosticReporter
import zed.rainxch.core.data.scheduling.createInMemoryNetworkGateway
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.model.installation.DownloadProgress
import zed.rainxch.core.domain.model.mirror.TrafficKind
import zed.rainxch.core.domain.network.AssetIdentity
import zed.rainxch.core.domain.network.DigestVerifier
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.GatewayUiStatus
import zed.rainxch.core.domain.scheduling.SchedulingFallbackEvent
import zed.rainxch.core.domain.scheduling.TaskWaitReason
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@Suppress("LargeClass")
class DownloadGatewayExecutorTest {
    private lateinit var savedProxySnapshot: ProxyManager.TestSnapshot

    @BeforeTest
    fun captureProxy() {
        savedProxySnapshot = ProxyManager.captureTestSnapshot()
    }

    @AfterTest
    fun resetMirror() {
        ProxyManager.restoreTestSnapshot(savedProxySnapshot)
    }

    @Test
    fun redirect302ReleasesFirstHopLeaseStripsAuthAndIsolatesCdnHop() =
        runBlocking {
            val dir = Files.createTempDirectory("komi-dl-302").toFile()
            try {
                val gateway = RecordingGateway()
                val requests = CopyOnWriteArrayList<DownloadHttpRequest>()
                val githubActiveWhenCdnRequested = AtomicInteger(-1)
                val payload = "release-binary-payload-bytes".toByteArray()
                val executor = DownloadGatewayExecutor(gateway = gateway, digestVerifier = PassDigestVerifier, delayFn = {})

                executor.executeDownload(
                    request =
                        DownloadTransferRequest(
                            downloadId = "dl-302",
                            initialUrl = "https://github.com/acme/app/releases/download/v1/app.apk",
                            safeName = "app.apk",
                            targetDir = dir,
                            bypassMirror = true,
                            identity = AssetIdentity(assetId = 10L, size = payload.size.toLong()),
                        ),
                    isCancelled = { false },
                    registerCall = {},
                    callFactory = { req ->
                        requests.add(req)
                        buildRedirectHopCall(req, gateway, githubActiveWhenCdnRequested, payload)
                    },
                    emit = {},
                )

                assertEquals(listOf("github.com", "objects.githubusercontent.com"), requests.map { it.host })
                assertTrue(requests[0].includeAuth, "Initial github.com hop must include auth")
                assertFalse(requests[1].includeAuth, "Cross-host redirect hop must strip Authorization")
                assertEquals(0, githubActiveWhenCdnRequested.get(), "First hop lease must release before second hop")
                assertEquals(0, gateway.activeCountForSource("github.com"))
                assertEquals(0, gateway.activeCountForSource("objects.githubusercontent.com"))
                assertTrue(gateway.admitted.all { it.trafficClass == NetworkTrafficClass.BulkTransfer })
                assertEquals(listOf("github.com", "objects.githubusercontent.com"), gateway.admitted.map { it.host })
                assertEquals(2, gateway.signals.size)
                assertTrue(gateway.signals.all { it.second is AdapterSignal.Ok })
                assertEquals(payload.toList(), File(dir, "app.apk").readBytes().toList())
            } finally {
                dir.deleteRecursively()
            }
        }

    @Test
    fun waitingForASlotIsReportedAsQueuedUntilTheSlotIsFree() =
        runBlocking {
            val dir = Files.createTempDirectory("komi-dl-queued").toFile()
            try {
                val gateway =
                    createInMemoryNetworkGateway(
                        FakeMonotonicClock(),
                        initialConfig = NetworkGatewayConfig(globalMaxConcurrent = 1, hostMaxConcurrent = 1),
                    )
                val busy =
                    NetworkEgress(
                        host = "objects.githubusercontent.com",
                        credentialGroup = "download:objects.githubusercontent.com",
                        trafficClass = NetworkTrafficClass.BulkTransfer,
                        source = NetworkSource.Details,
                        sourceKey = "objects.githubusercontent.com",
                    )
                val held = assertIs<NetworkGateway.Admission.Grant>(gateway.admit(busy, NetworkAttemptContext("first", "test"))).lease
                val queued = CompletableDeferred<DownloadProgress>()
                val emitted = CopyOnWriteArrayList<DownloadProgress>()
                val executor = DownloadGatewayExecutor(gateway = gateway, digestVerifier = PassDigestVerifier, delayFn = {})
                val job =
                    launch {
                        executor.executeDownload(
                            request =
                                DownloadTransferRequest(
                                    downloadId = "dl-queued",
                                    initialUrl = "https://objects.githubusercontent.com/queued.apk",
                                    safeName = "queued.apk",
                                    targetDir = dir,
                                    bypassMirror = true,
                                    identity = AssetIdentity(assetId = 43L, size = 4L),
                                    onQueued = { queued.complete(it) },
                                ),
                            isCancelled = { false },
                            registerCall = {},
                            callFactory = { FakeHttpCall(FakeHttpResponse(200, 4L, bodyBytes = "data".toByteArray())) },
                            emit = { emitted += it },
                        )
                    }

                assertTrue(withTimeout(5_000L) { queued.await() }.isQueued)
                assertTrue(emitted.isEmpty())
                gateway.release(held)
                withTimeout(5_000L) { job.join() }

                assertTrue(emitted.isNotEmpty() && emitted.none { it.isQueued })
                assertTrue(File(dir, "queued.apk").exists())
            } finally {
                dir.deleteRecursively()
            }
        }

    @Test
    fun callFactoryFailureReleasesLeaseImmediately() =
        runBlocking {
            val dir = Files.createTempDirectory("komi-dl-callfactory").toFile()
            try {
                val gateway = RecordingGateway()
                val executor = DownloadGatewayExecutor(gateway = gateway, digestVerifier = PassDigestVerifier, delayFn = {})
                val error =
                    assertFailsWith<DownloadFailureException> {
                        executor.executeDownload(
                            request =
                                DownloadTransferRequest(
                                    downloadId = "dl-callfactory",
                                    initialUrl = "https://objects.githubusercontent.com/callfactory.apk",
                                    safeName = "callfactory.apk",
                                    targetDir = dir,
                                    bypassMirror = true,
                                    identity = AssetIdentity(assetId = 41L, size = 4L),
                                ),
                            isCancelled = { false },
                            registerCall = {},
                            callFactory = { throw DownloadFailureException(FailureCode.ResourceStuck, message = "callFactory boom") },
                            emit = {},
                        )
                    }
                assertEquals(FailureCode.ResourceStuck, error.failureCode)
                assertEquals(0, gateway.activeCountForSource("objects.githubusercontent.com"))
                assertEquals(1, gateway.admitted.size)
            } finally {
                dir.deleteRecursively()
            }
        }

    @Test
    fun queuedCancellationDoesNotReportHostSignal() =
        runBlocking {
            val dir = Files.createTempDirectory("komi-dl-queued-cancel").toFile()
            val gateway = WaitingForGrantGateway()
            try {
                val executor = DownloadGatewayExecutor(gateway = gateway, digestVerifier = PassDigestVerifier, delayFn = {})
                val job =
                    launch {
                        executor.executeDownload(
                            request =
                                DownloadTransferRequest(
                                    downloadId = "dl-queued-cancel",
                                    initialUrl = "https://objects.githubusercontent.com/queued.apk",
                                    safeName = "queued.apk",
                                    targetDir = dir,
                                    bypassMirror = true,
                                    identity = AssetIdentity(assetId = 42L, size = 4L),
                                ),
                            isCancelled = { false },
                            registerCall = {},
                            callFactory = { error("queued download must not send a request") },
                            emit = {},
                        )
                    }
                withTimeout(5_000L) { gateway.withLeaseEntered.await() }
                job.cancel()
                job.join()
                assertTrue(gateway.signals.isEmpty(), "cancelling while queued must not report a host signal")
            } finally {
                dir.deleteRecursively()
            }
        }

    @Test
    @Suppress("LongMethod")
    fun localOutputOpenAndWriteFailuresAreReportedWithoutHardFail() =
        runBlocking {
            val dir = Files.createTempDirectory("komi-dl-local-io").toFile()
            try {
                val request =
                    DownloadTransferRequest(
                        downloadId = "dl-local-io",
                        initialUrl = "https://objects.githubusercontent.com/local.apk",
                        safeName = "local.apk",
                        targetDir = dir,
                        bypassMirror = true,
                        identity = AssetIdentity(assetId = 43L, size = 4L),
                    )
                val openFailureGateway = RecordingGateway()
                val openFailureReporter = RecordingDiagnosticReporter()
                val openFailureExecutor =
                    DownloadGatewayExecutor(
                        gateway = openFailureGateway,
                        digestVerifier = PassDigestVerifier,
                        delayFn = {},
                        openOutputStream = { _, _ -> throw IOException("disk full") },
                        diagnosticReporter = openFailureReporter,
                    )
                val openError =
                    assertFailsWith<DownloadFailureException> {
                        openFailureExecutor.executeDownload(
                            request = request,
                            isCancelled = { false },
                            registerCall = {},
                            callFactory = { FakeHttpCall(FakeHttpResponse(200, 4L, bodyBytes = "data".toByteArray())) },
                            emit = {},
                        )
                    }
                assertEquals(FailureCode.InsufficientStorage, openError.failureCode)
                assertTrue(openError.targetDirectoryUnavailable)
                assertTrue(openError.cause is LocalIoFailure)
                assertTrue(
                    openFailureReporter.events
                        .filterIsInstance<SchedulingFallbackEvent>()
                        .any {
                            it.fallbackKind == DownloadDirectoryFallbackKinds.LOCAL_DIR_UNAVAILABLE &&
                                it.severity == DiagnosticSeverity.WARN
                        },
                )
                assertEquals(0, openFailureGateway.activeCountForSource("objects.githubusercontent.com"))
                assertTrue(
                    openFailureGateway.signals.none { it.second is AdapterSignal.HardFail },
                    "local output failures must not count against remote host health",
                )

                val writeFailureGateway = RecordingGateway()
                val writeFailureExecutor =
                    DownloadGatewayExecutor(
                        gateway = writeFailureGateway,
                        digestVerifier = PassDigestVerifier,
                        delayFn = {},
                        openOutputStream = { _, _ ->
                            object : OutputStream() {
                                override fun write(b: Int) = throw IOException("write failed")

                                override fun write(
                                    b: ByteArray,
                                    off: Int,
                                    len: Int,
                                ) = throw IOException("write failed")

                                override fun flush() = throw IOException("flush failed")

                                override fun close() = throw IOException("close failed")
                            }
                        },
                    )
                val writeError =
                    assertFailsWith<DownloadFailureException> {
                        writeFailureExecutor.executeDownload(
                            request = request,
                            isCancelled = { false },
                            registerCall = {},
                            callFactory = { FakeHttpCall(FakeHttpResponse(200, 4L, bodyBytes = "data".toByteArray())) },
                            emit = {},
                        )
                    }
                assertEquals(FailureCode.InsufficientStorage, writeError.failureCode)
                assertTrue(writeError.targetDirectoryUnavailable)
                assertTrue(writeError.cause is LocalIoFailure)
                assertTrue(
                    writeFailureGateway.signals.none { it.second is AdapterSignal.HardFail },
                    "local write/flush failures must not count against remote host health",
                )
            } finally {
                dir.deleteRecursively()
            }
        }

    @Test
    fun remoteReadFailureStillReportsConnectivityHardFail() =
        runBlocking {
            val dir = Files.createTempDirectory("komi-dl-remote-io").toFile()
            try {
                val gateway = RecordingGateway()
                val executor = DownloadGatewayExecutor(gateway = gateway, digestVerifier = PassDigestVerifier, delayFn = {})
                val request =
                    DownloadTransferRequest(
                        downloadId = "dl-remote-io",
                        initialUrl = "https://objects.githubusercontent.com/remote.apk",
                        safeName = "remote.apk",
                        targetDir = dir,
                        bypassMirror = true,
                        identity = AssetIdentity(assetId = 44L, size = 4L),
                    )
                val error =
                    assertFailsWith<IOException> {
                        executor.executeDownload(
                            request = request,
                            isCancelled = { false },
                            registerCall = {},
                            callFactory = {
                                FakeHttpCall(
                                    FakeHttpResponse(
                                        200,
                                        4L,
                                        streamFactory = {
                                            object : InputStream() {
                                                override fun read(): Int = throw IOException("remote reset")
                                            }
                                        },
                                    ),
                                )
                            },
                            emit = {},
                        )
                    }
                assertFalse(error is LocalIoFailure)
                assertTrue(
                    gateway.signals.any {
                        val signal = it.second
                        signal is AdapterSignal.HardFail && signal.isConnectivityError
                    },
                    "remote read failures must still report a connectivity HardFail",
                )
                assertEquals(0, gateway.activeCountForSource("objects.githubusercontent.com"))
            } finally {
                dir.deleteRecursively()
            }
        }

    @Test
    fun aDownloadThatDropsOftenButKeepsMovingIsFinishedOnItsRoute() =
        runBlocking {
            val dir = Files.createTempDirectory("komi-dl-moving").toFile()
            try {
                val payload = ByteArray(20) { it.toByte() }
                val gateway = RecordingGateway()
                val calls = AtomicInteger(0)
                val executor = DownloadGatewayExecutor(gateway = gateway, digestVerifier = PassDigestVerifier, delayFn = {})

                executor.executeDownload(
                    request = droppingRequest(dir, "moving.apk"),
                    isCancelled = { false },
                    registerCall = {},
                    callFactory = { req ->
                        calls.incrementAndGet()
                        val from =
                            req.rangeHeader
                                ?.removePrefix("bytes=")
                                ?.removeSuffix("-")
                                ?.toInt() ?: 0
                        val until = minOf(from + 4, payload.size)
                        FakeHttpCall(
                            FakeHttpResponse(
                                statusCode = if (from == 0) 200 else 206,
                                contentLength = (payload.size - from).toLong(),
                                headers = if (from == 0) emptyMap() else mapOf("Content-Range" to "bytes $from-19/20"),
                                streamFactory = { DroppingStream(payload.copyOfRange(from, until), drops = until < payload.size) },
                            ),
                        )
                    },
                    emit = {},
                )

                assertEquals(5, calls.get())
                assertEquals(payload.toList(), File(dir, "moving.apk").readBytes().toList())
                assertTrue(gateway.signals.none { it.second is AdapterSignal.HardFail }, "a host that delivers bytes must not be suspended")
            } finally {
                dir.deleteRecursively()
            }
        }

    @Test
    fun aServerThatStartsOverEveryTimeStillRunsOutOfAttempts() =
        runBlocking {
            val dir = Files.createTempDirectory("komi-dl-restarting").toFile()
            try {
                val calls = AtomicInteger(0)
                val executor =
                    DownloadGatewayExecutor(gateway = RecordingGateway(), digestVerifier = PassDigestVerifier, delayFn = {})

                assertFailsWith<IOException> {
                    executor.executeDownload(
                        request = droppingRequest(dir, "restarting.apk"),
                        isCancelled = { false },
                        registerCall = {},
                        callFactory = {
                            calls.incrementAndGet()
                            FakeHttpCall(FakeHttpResponse(200, 20L, streamFactory = { DroppingStream(ByteArray(4), drops = true) }))
                        },
                        emit = {},
                    )
                }

                assertEquals(DownloadGatewayExecutor.MAX_CONTROLLED_ATTEMPTS, calls.get())
            } finally {
                dir.deleteRecursively()
            }
        }

    private fun droppingRequest(
        dir: File,
        name: String,
    ): DownloadTransferRequest =
        DownloadTransferRequest(
            downloadId = "dl-$name",
            initialUrl = "https://objects.githubusercontent.com/$name",
            safeName = name,
            targetDir = dir,
            bypassMirror = true,
            identity = AssetIdentity(assetId = 45L, size = 20L),
            hasNextRoute = true,
        )

    private fun buildRedirectHopCall(
        req: DownloadHttpRequest,
        gateway: RecordingGateway,
        githubActiveWhenCdnRequested: AtomicInteger,
        payload: ByteArray,
    ): DownloadHttpCall =
        if (req.host == "github.com") {
            FakeHttpCall(
                FakeHttpResponse(
                    statusCode = 302,
                    contentLength = 0L,
                    headers = mapOf("Location" to "https://objects.githubusercontent.com/blob/app.apk"),
                ),
            )
        } else {
            githubActiveWhenCdnRequested.set(gateway.activeCountForSource("github.com"))
            FakeHttpCall(FakeHttpResponse(statusCode = 200, contentLength = payload.size.toLong(), bodyBytes = payload))
        }

    @Test
    fun leaseIsReleasedImmediatelyOnStreamCloseBeforeAtomicRename() =
        runBlocking {
            val dir = Files.createTempDirectory("komi-dl-release").toFile()
            try {
                val gateway = RecordingGateway()
                val activeDuringFinalize = AtomicInteger(-1)
                val payload = "finalized-bytes".toByteArray()
                val finalizer =
                    AtomicFileFinalizer(
                        moveAction = { part, dest ->
                            activeDuringFinalize.set(gateway.activeCountForSource("objects.githubusercontent.com"))
                            DownloadTransferSupport.moveAtomicDefault(part, dest)
                        },
                    )
                val executor =
                    DownloadGatewayExecutor(
                        gateway = gateway,
                        digestVerifier = PassDigestVerifier,
                        atomicFileFinalizer = finalizer,
                        delayFn = {},
                    )

                executor.executeDownload(
                    request =
                        DownloadTransferRequest(
                            downloadId = "dl-finalize",
                            initialUrl = "https://objects.githubusercontent.com/app.apk",
                            safeName = "app.apk",
                            targetDir = dir,
                            bypassMirror = true,
                            identity = AssetIdentity(assetId = 11L, size = payload.size.toLong()),
                        ),
                    isCancelled = { false },
                    registerCall = {},
                    callFactory = {
                        FakeHttpCall(
                            FakeHttpResponse(
                                statusCode = 200,
                                contentLength = payload.size.toLong(),
                                bodyBytes = payload,
                            ),
                        )
                    },
                    emit = {},
                )

                assertEquals(
                    0,
                    activeDuringFinalize.get(),
                    "BulkTransfer lease must be released before verification and atomic rename",
                )
                assertTrue(File(dir, "app.apk").exists())
                assertFalse(File(dir, PartialNaming.meta("app.apk")).exists())
            } finally {
                dir.deleteRecursively()
            }
        }

    @Test
    fun gone404FailsImmediatelyWithoutBackoffAndClearsPartials() =
        runBlocking {
            val dir = Files.createTempDirectory("komi-dl-404").toFile()
            try {
                val gateway = RecordingGateway()
                val delays = CopyOnWriteArrayList<Long>()
                val calls = AtomicInteger(0)
                val partFile = File(dir, PartialNaming.part("gone.apk"))
                val metaFile = File(dir, PartialNaming.meta("gone.apk"))
                partFile.writeBytes("stale".toByteArray())
                metaFile.writeText(PartialIdentity(assetId = 20L, digest = null, size = 100L).serialize())

                val executor =
                    DownloadGatewayExecutor(
                        gateway = gateway,
                        digestVerifier = PassDigestVerifier,
                        delayFn = { delays.add(it) },
                    )

                val error =
                    assertFailsWith<AssetSourceGoneException> {
                        executor.executeDownload(
                            request =
                                DownloadTransferRequest(
                                    downloadId = "dl-404",
                                    initialUrl = "https://github.com/acme/app/releases/download/v1/gone.apk",
                                    safeName = "gone.apk",
                                    targetDir = dir,
                                    bypassMirror = true,
                                    identity = AssetIdentity(assetId = 20L, size = 100L),
                                ),
                            isCancelled = { false },
                            registerCall = {},
                            callFactory = {
                                calls.incrementAndGet()
                                FakeHttpCall(
                                    FakeHttpResponse(
                                        statusCode = 404,
                                        contentLength = 0L,
                                        bodyBytes = ByteArray(0),
                                    ),
                                )
                            },
                            emit = {},
                        )
                    }

                assertEquals(404, error.statusCode)
                assertEquals(1, calls.get(), "404 must not consume retry attempts")
                assertTrue(delays.isEmpty(), "404 must fail with zero backoff")
                assertFalse(partFile.exists())
                assertFalse(metaFile.exists())
                assertEquals(1, gateway.signals.size)
                val terminal = gateway.signals.single().second as AdapterSignal.TargetTerminal
                assertEquals(AdapterSignal.TerminalKind.AssetLinkExpired, terminal.kind)
            } finally {
                dir.deleteRecursively()
            }
        }

    @Test
    fun mirror404ReportsSoftGlitchAndPreservesPartialInsteadOfTargetTerminal() =
        runBlocking {
            val dir = Files.createTempDirectory("komi-dl-mirror-404").toFile()
            val savedSnapshot = ProxyManager.captureTestSnapshot()
            try {
                val partFile = File(dir, PartialNaming.part("app.apk")).apply { writeBytes(ByteArray(16) { 1 }) }
                val metaFile = File(dir, PartialNaming.meta("app.apk"))
                DownloadTransferSupport.writeIdentity(
                    metaFile,
                    PartialIdentity(assetId = 21L, digest = null, size = 100L, offset = 16L),
                )
                val gateway = RecordingGateway()
                val executor =
                    DownloadGatewayExecutor(
                        gateway = gateway,
                        digestVerifier = PassDigestVerifier,
                        delayFn = {},
                    )

                val error =
                    assertFailsWith<DownloadHttpStatusException> {
                        executor.executeDownload(
                            request =
                                DownloadTransferRequest(
                                    downloadId = "dl-m404",
                                    initialUrl = "https://mirror.example.test/https://github.com/acme/app/app.apk",
                                    safeName = "app.apk",
                                    targetDir = dir,
                                    bypassMirror = false,
                                    isMirrorAttempt = true,
                                    identity = AssetIdentity(assetId = 21L, size = 100L),
                                ),
                            isCancelled = { false },
                            registerCall = {},
                            callFactory = {
                                FakeHttpCall(FakeHttpResponse(statusCode = 404, contentLength = 0L, bodyBytes = ByteArray(0)))
                            },
                            emit = {},
                        )
                    }

                assertEquals(404, error.statusCode)
                assertTrue(partFile.exists(), "Mirror 404 must preserve existing .part file for next AutoPool candidate")
                val signal = gateway.signals.single().second
                assertTrue(signal is AdapterSignal.SoftGlitch)
                assertEquals("mirrorAssetMiss", signal.reason)
            } finally {
                ProxyManager.restoreTestSnapshot(savedSnapshot)
                dir.deleteRecursively()
            }
        }

    @Test
    fun storagePreflightFailureInsideHopNeverReportsHardFailConnectivityError() =
        runBlocking {
            val dir = Files.createTempDirectory("komi-dl-diskfull").toFile()
            try {
                val gateway = RecordingGateway()
                val failingPreflight =
                    object : DownloadStoragePreflight {
                        override suspend fun ensureSpaceForDownload(
                            targetDir: File,
                            expectedTotalBytes: Long,
                            reusablePartBytes: Long,
                            downloadId: String,
                        ): Unit =
                            throw DownloadFailureException(
                                failureCode = FailureCode.InsufficientStorage,
                                message = "disk full",
                            )
                    }
                val executor =
                    DownloadGatewayExecutor(
                        gateway = gateway,
                        digestVerifier = PassDigestVerifier,
                        storagePreflight = failingPreflight,
                        delayFn = {},
                    )

                val ex =
                    assertFailsWith<DownloadFailureException> {
                        executor.executeDownload(
                            request =
                                DownloadTransferRequest(
                                    downloadId = "dl-full",
                                    initialUrl = "https://objects.githubusercontent.com/big.apk",
                                    safeName = "big.apk",
                                    targetDir = dir,
                                    bypassMirror = true,
                                    identity = null,
                                ),
                            isCancelled = { false },
                            registerCall = {},
                            callFactory = {
                                FakeHttpCall(
                                    FakeHttpResponse(
                                        statusCode = 200,
                                        contentLength = 50_000_000L,
                                        bodyBytes = ByteArray(16),
                                    ),
                                )
                            },
                            emit = {},
                        )
                    }

                assertEquals(FailureCode.InsufficientStorage, ex.failureCode)
                assertEquals(0, gateway.activeCountForSource("objects.githubusercontent.com"))
                val reported = gateway.signals.single().second
                assertTrue(
                    reported is AdapterSignal.TargetTerminal && reported.kind == AdapterSignal.TerminalKind.CleanCancelled,
                    "Local disk exhaustion must not report HardFail connectivity error; got $reported",
                )
            } finally {
                dir.deleteRecursively()
            }
        }

    @Test
    fun blockingCallExecuteIsInterruptedByTheHopCancellationWatcher() =
        runBlocking {
            val dir = Files.createTempDirectory("komi-dl-blocking").toFile()
            try {
                val call = BlockingDownloadCall()
                val executor = DownloadGatewayExecutor(digestVerifier = PassDigestVerifier, delayFn = {})
                val job =
                    launch(Dispatchers.Default) {
                        val _ =
                            runCatching {
                                executor.executeDownload(
                                    request =
                                        DownloadTransferRequest(
                                            downloadId = "dl-blocking",
                                            initialUrl = "https://objects.githubusercontent.com/block.apk",
                                            safeName = "block.apk",
                                            targetDir = dir,
                                            bypassMirror = true,
                                            identity = null,
                                        ),
                                    isCancelled = { false },
                                    registerCall = {},
                                    callFactory = { call },
                                    emit = {},
                                )
                            }
                    }

                withTimeout(2_000L) { call.started.await() }
                job.cancelAndJoin()

                assertTrue(call.canceled.get(), "cancelling the job must call cancel() on the blocked call")
            } finally {
                dir.deleteRecursively()
            }
        }

    @Test
    fun zeroByteOpenFailureSwitchesToInternalWithoutAnotherHttpRequest() =
        runBlocking {
            val root = Files.createTempDirectory("komi-dl-open-fallback").toFile()
            val external = File(root, "external").apply { mkdirs() }
            val internal = File(root, "internal")
            try {
                val fallback = TestDirectoryFallback(external, internal)
                val reporter = RecordingDiagnosticReporter()
                var httpCalls = 0
                val executor =
                    DownloadGatewayExecutor(
                        digestVerifier = PassDigestVerifier,
                        diagnosticReporter = reporter,
                        openOutputStream = { file, append ->
                            if (file.parentFile?.absolutePath == external.absolutePath) {
                                throw IOException("ENOENT")
                            }
                            FileOutputStream(file, append)
                        },
                    )
                executor.executeDownload(
                    request =
                        DownloadTransferRequest(
                            downloadId = "dl-open-fallback",
                            initialUrl = "https://objects.githubusercontent.com/app.apk",
                            safeName = "app.apk",
                            targetDir = external,
                            bypassMirror = true,
                            identity = AssetIdentity(assetId = 1L, digest = null, size = 4L),
                            isDefaultTargetDir = true,
                            directoryFallback = fallback,
                        ),
                    isCancelled = { false },
                    registerCall = {},
                    callFactory = {
                        httpCalls++
                        FakeHttpCall(FakeHttpResponse(200, 4L, bodyBytes = "data".toByteArray()))
                    },
                    emit = {},
                )

                assertEquals(
                    1,
                    httpCalls,
                    "the same HTTP response must be streamed to the fallback directory; " +
                        "active=${fallback.active}, events=${reporter.events}",
                )
                assertTrue(fallback.active)
                assertEquals("data", File(internal, "app.apk").readText())
                assertFalse(File(external, "app.apk").exists())
                assertTrue(
                    reporter.events
                        .filterIsInstance<SchedulingFallbackEvent>()
                        .any { it.fallbackKind == DownloadDirectoryFallbackKinds.EXTERNAL_DIR_FALLBACK },
                )
            } finally {
                root.deleteRecursively()
            }
        }

    @Test
    fun unavailableExternalAndInternalDirectoriesFailBeforeAnyHttpRequest() =
        runBlocking {
            val root = Files.createTempDirectory("komi-dl-dir-fatal").toFile()
            val external = File(root, "external-not-dir").apply { writeText("not a directory") }
            val internal = File(root, "internal-not-dir").apply { writeText("not a directory") }
            try {
                val gateway = RecordingGateway()
                val fallback = TestDirectoryFallback(external, internal)
                val reporter = RecordingDiagnosticReporter()
                var httpCalls = 0
                val executor =
                    DownloadGatewayExecutor(
                        gateway = gateway,
                        digestVerifier = PassDigestVerifier,
                        diagnosticReporter = reporter,
                        delayFn = {},
                    )
                val error =
                    assertFailsWith<DownloadFailureException> {
                        executor.executeDownload(
                            request =
                                DownloadTransferRequest(
                                    downloadId = "dl-dir-fatal",
                                    initialUrl = "https://objects.githubusercontent.com/app.apk",
                                    safeName = "app.apk",
                                    targetDir = external,
                                    bypassMirror = true,
                                    identity = AssetIdentity(assetId = 1L, digest = null, size = 4L),
                                    isDefaultTargetDir = true,
                                    directoryFallback = fallback,
                                ),
                            isCancelled = { false },
                            registerCall = {},
                            callFactory = {
                                httpCalls++
                                FakeHttpCall(FakeHttpResponse(200, 4L, bodyBytes = "data".toByteArray()))
                            },
                            emit = {},
                        )
                    }

                assertEquals(FailureCode.InsufficientStorage, error.failureCode)
                assertTrue(error.targetDirectoryUnavailable)
                assertEquals(0, httpCalls, "local directory preflight must fail without a hop retry")
                assertTrue(fallback.active)
                assertTrue(gateway.signals.none { it.second is AdapterSignal.HardFail })
                val events = reporter.events.filterIsInstance<SchedulingFallbackEvent>()
                assertTrue(events.any { it.fallbackKind == DownloadDirectoryFallbackKinds.EXTERNAL_DIR_FALLBACK })
                assertTrue(events.any { it.fallbackKind == DownloadDirectoryFallbackKinds.LOCAL_DIR_UNAVAILABLE })
            } finally {
                root.deleteRecursively()
            }
        }

    @Test
    fun midStreamExternalLossRecoversOnceInInternalDirectory() =
        runBlocking {
            val root = Files.createTempDirectory("komi-dl-midstream-fallback").toFile()
            val external = File(root, "external").apply { mkdirs() }
            val internal = File(root, "internal")
            try {
                val gateway = RecordingGateway()
                val fallback = TestDirectoryFallback(external, internal)
                val reporter = RecordingDiagnosticReporter()
                var httpCalls = 0
                val executor =
                    DownloadGatewayExecutor(
                        gateway = gateway,
                        digestVerifier = PassDigestVerifier,
                        diagnosticReporter = reporter,
                        delayFn = {},
                        openOutputStream = { file, append ->
                            if (file.parentFile?.absolutePath == external.absolutePath) {
                                object : OutputStream() {
                                    override fun write(b: Int) = throw IOException("ENOENT")

                                    override fun write(
                                        b: ByteArray,
                                        off: Int,
                                        len: Int,
                                    ) = throw IOException("ENOENT")

                                    override fun flush() = Unit

                                    override fun close() = Unit
                                }
                            } else {
                                FileOutputStream(file, append)
                            }
                        },
                    )
                executor.executeDownload(
                    request =
                        DownloadTransferRequest(
                            downloadId = "dl-midstream-fallback",
                            initialUrl = "https://objects.githubusercontent.com/app.apk",
                            safeName = "app.apk",
                            targetDir = external,
                            bypassMirror = true,
                            identity = AssetIdentity(assetId = 1L, digest = null, size = 4L),
                            isDefaultTargetDir = true,
                            directoryFallback = fallback,
                        ),
                    isCancelled = { false },
                    registerCall = {},
                    callFactory = {
                        httpCalls++
                        FakeHttpCall(FakeHttpResponse(200, 4L, bodyBytes = "data".toByteArray()))
                    },
                    emit = {},
                )

                assertEquals(2, httpCalls, "one mid-stream fallback may restart the request once")
                assertTrue(fallback.active)
                assertTrue(File(internal, "app.apk").exists())
                assertTrue(gateway.signals.none { it.second is AdapterSignal.HardFail })
                assertTrue(
                    reporter.events
                        .filterIsInstance<SchedulingFallbackEvent>()
                        .any { it.fallbackKind == DownloadDirectoryFallbackKinds.EXTERNAL_DIR_FALLBACK },
                )
            } finally {
                root.deleteRecursively()
            }
        }
}

internal object PassDigestVerifier : DigestVerifier {
    override suspend fun computeSha256(filePath: String): String? = null

    override suspend fun verify(
        filePath: String,
        expectedDigest: String,
    ): String? = null
}

private class TestDirectoryFallback(
    private val external: File,
    private val internal: File,
) : DownloadDirectoryFallback {
    var active: Boolean = false

    override fun resolveDefaultDirectory(): File = external

    override fun internalDirectory(): File = internal

    override fun isInternalFallbackActive(): Boolean = active

    override fun activateInternalFallback() {
        active = true
    }
}

private class DroppingStream(
    private val chunk: ByteArray,
    private val drops: Boolean,
) : InputStream() {
    private var delivered = false

    override fun read(): Int = error("read in chunks")

    override fun read(
        b: ByteArray,
        off: Int,
        len: Int,
    ): Int {
        if (!delivered) {
            delivered = true
            chunk.copyInto(b, off)
            return chunk.size
        }
        if (drops) throw IOException("connection reset")
        return -1
    }
}

private class BlockingDownloadCall : DownloadHttpCall {
    val started = CompletableDeferred<Unit>()
    val canceled = AtomicBoolean(false)
    private val released = CountDownLatch(1)

    override fun execute(): DownloadHttpResponse {
        started.complete(Unit)
        released.await(5, TimeUnit.SECONDS)
        throw IOException("blocked call released")
    }

    override fun cancel() {
        canceled.set(true)
        released.countDown()
    }

    override fun isCanceled(): Boolean = canceled.get()
}

internal class RecordingGateway(
    clock: FakeMonotonicClock = FakeMonotonicClock(),
    config: NetworkGatewayConfig = NetworkGatewayConfig(),
    private val githubCredGroup: String = "github-core:auth#1",
) : NetworkGateway {
    private val delegate =
        DefaultNetworkGateway(
            cooldownSource =
                object : EgressCooldownSource {
                    override fun activeCooldownFor(
                        egress: NetworkEgress,
                        nowMonotonicMs: Long,
                    ): ActiveCooldown? = null

                    override fun githubCredentialGroup(): String = githubCredGroup
                },
            monotonicClock = clock,
            initialConfig = config,
        )

    val admitted = CopyOnWriteArrayList<NetworkEgress>()
    val contexts = CopyOnWriteArrayList<NetworkAttemptContext>()
    val signals = CopyOnWriteArrayList<Pair<NetworkEgress, AdapterSignal>>()

    override val config: NetworkGatewayConfig get() = delegate.config
    override val availabilitySignals: SharedFlow<Unit> get() = delegate.availabilitySignals
    override val statusFlow: StateFlow<GatewayUiStatus> get() = delegate.statusFlow
    override val networkGeneration: Long get() = delegate.networkGeneration

    override fun currentMonotonicMs(): Long = delegate.currentMonotonicMs()

    override fun githubCredentialGroup(): String = delegate.githubCredentialGroup()

    override suspend fun admit(
        egress: NetworkEgress,
        context: NetworkAttemptContext,
    ): NetworkGateway.Admission {
        admitted.add(egress)
        contexts.add(context)
        return delegate.admit(egress, context)
    }

    override suspend fun release(lease: NetworkGateway.Lease) = delegate.release(lease)

    override suspend fun reportSignal(
        egress: NetworkEgress,
        signal: AdapterSignal,
        context: NetworkAttemptContext?,
    ) {
        signals.add(egress to signal)
        delegate.reportSignal(egress, signal, context)
    }

    override suspend fun acquireAuthFreeze(
        scope: AuthFreezeLease.Scope,
        timeoutMs: Long,
    ): AuthFreezeLease = delegate.acquireAuthFreeze(scope, timeoutMs)

    override suspend fun onNetworkGenerationChanged() = delegate.onNetworkGenerationChanged()

    override suspend fun resetSoftState() = delegate.resetSoftState()

    override suspend fun updateConfig(config: NetworkGatewayConfig): Boolean = delegate.updateConfig(config)

    override fun activeCountForSource(sourceKey: String): Int = delegate.activeCountForSource(sourceKey)

    override fun hasActiveForegroundWork(): Boolean = delegate.hasActiveForegroundWork()
}

internal class FakeHttpCall(
    private val response: DownloadHttpResponse,
    private val onCancel: () -> Unit = {},
) : DownloadHttpCall {
    private val canceled = AtomicBoolean(false)

    override fun execute(): DownloadHttpResponse = response

    override fun cancel() {
        canceled.set(true)
        onCancel()
    }

    override fun isCanceled(): Boolean = canceled.get()
}

internal class FakeHttpResponse(
    override val statusCode: Int,
    override val contentLength: Long,
    private val headers: Map<String, String> = emptyMap(),
    private val bodyBytes: ByteArray = ByteArray(0),
    private val streamFactory: (() -> InputStream)? = null,
) : DownloadHttpResponse {
    override fun header(name: String): String? = headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

    override fun openBodyStream(): InputStream = streamFactory?.invoke() ?: ByteArrayInputStream(bodyBytes)

    override fun close() = Unit
}

private class WaitingForGrantGateway : NetworkGateway {
    val withLeaseEntered = CompletableDeferred<Unit>()
    val signals = mutableListOf<Pair<NetworkEgress, AdapterSignal>>()
    override val config = NetworkGatewayConfig()
    override val availabilitySignals = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
    override val statusFlow = MutableStateFlow(GatewayUiStatus())
    override val networkGeneration = 0L

    override suspend fun <T> withLease(
        egress: NetworkEgress,
        context: NetworkAttemptContext,
        onWait: (TaskWaitReason) -> Unit,
        onGranted: () -> Unit,
        block: suspend () -> T,
    ): NetworkGateway.LeaseOutcome<T> {
        withLeaseEntered.complete(Unit)
        awaitCancellation()
    }

    override suspend fun admit(
        egress: NetworkEgress,
        context: NetworkAttemptContext,
    ): NetworkGateway.Admission = throw UnsupportedOperationException()

    override suspend fun release(lease: NetworkGateway.Lease) = Unit

    override suspend fun reportSignal(
        egress: NetworkEgress,
        signal: AdapterSignal,
        context: NetworkAttemptContext?,
    ) {
        signals += egress to signal
    }

    override suspend fun acquireAuthFreeze(
        scope: AuthFreezeLease.Scope,
        timeoutMs: Long,
    ): AuthFreezeLease = throw UnsupportedOperationException()

    override suspend fun onNetworkGenerationChanged() = Unit

    override suspend fun resetSoftState() = Unit

    override suspend fun updateConfig(config: NetworkGatewayConfig): Boolean = false
}

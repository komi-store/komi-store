package zed.rainxch.core.data.download

import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import zed.rainxch.core.data.network.MirrorActive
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
import zed.rainxch.core.data.scheduling.NetworkTrafficClass
import zed.rainxch.core.domain.model.mirror.TrafficKind
import zed.rainxch.core.domain.network.AssetIdentity
import zed.rainxch.core.domain.network.DigestVerifier
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.GatewayUiStatus
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DownloadGatewayExecutorTest {
    @AfterTest
    fun resetMirror() {
        ProxyManager.setMirror(null)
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
    fun mirror404ReportsSoftGlitchInsteadOfTargetTerminal() =
        runBlocking {
            val dir = Files.createTempDirectory("komi-dl-mirror-404").toFile()
            try {
                ProxyManager.setMirror(
                    MirrorActive(
                        template = "https://mirror.example.test/{url}",
                        trafficKinds = setOf(TrafficKind.RELEASE_ASSET),
                    ),
                )
                val gateway = RecordingGateway()
                val executor =
                    DownloadGatewayExecutor(
                        gateway = gateway,
                        digestVerifier = PassDigestVerifier,
                        delayFn = {},
                    )

                assertFailsWith<AssetSourceGoneException> {
                    executor.executeDownload(
                        request =
                            DownloadTransferRequest(
                                downloadId = "dl-m404",
                                initialUrl = "https://mirror.example.test/https://github.com/acme/app/app.apk",
                                safeName = "app.apk",
                                targetDir = dir,
                                bypassMirror = false,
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

                val signal = gateway.signals.single().second
                assertTrue(signal is AdapterSignal.SoftGlitch)
                assertEquals("mirrorAssetMiss", signal.reason)
            } finally {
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
}

internal object PassDigestVerifier : DigestVerifier {
    override suspend fun computeSha256(filePath: String): String? = null

    override suspend fun verify(
        filePath: String,
        expectedDigest: String,
    ): String? = null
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

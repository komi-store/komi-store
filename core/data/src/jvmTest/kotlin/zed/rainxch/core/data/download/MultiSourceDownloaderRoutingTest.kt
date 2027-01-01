package zed.rainxch.core.data.download

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.data.mirror.BundledMirrors
import zed.rainxch.core.data.mirror.RoutePlanSnapshot
import zed.rainxch.core.data.network.ProxyManager
import zed.rainxch.core.data.scheduling.AdapterSignal
import zed.rainxch.core.data.scheduling.AuthFreezeLease
import zed.rainxch.core.data.scheduling.NetworkAttemptContext
import zed.rainxch.core.data.scheduling.NetworkEgress
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.data.scheduling.NetworkGatewayConfig
import zed.rainxch.core.data.scheduling.RecordingDiagnosticReporter
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.model.installation.DownloadProgress
import zed.rainxch.core.domain.model.mirror.MirrorConfig
import zed.rainxch.core.domain.model.mirror.MirrorPreference
import zed.rainxch.core.domain.model.mirror.MirrorRemoved
import zed.rainxch.core.domain.model.mirror.MirrorStatus
import zed.rainxch.core.domain.model.mirror.MirrorType
import zed.rainxch.core.domain.model.mirror.TrafficKind
import zed.rainxch.core.domain.network.AssetIdentity
import zed.rainxch.core.domain.network.DigestVerifier
import zed.rainxch.core.domain.network.Downloader
import zed.rainxch.core.domain.repository.MirrorRepository
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.GatewayUiStatus
import zed.rainxch.core.domain.scheduling.SchedulingFallbackEvent
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MultiSourceDownloaderRoutingTest {
    @Test
    fun pinned_single_never_falls_back_to_direct_and_records_single_error() =
        runBlocking {
            val dir = Files.createTempDirectory("multi-pinned-test").toFile()
            val saved = ProxyManager.captureTestSnapshot()
            try {
                ProxyManager.setRoutePlan(
                    RoutePlanSnapshot(preference = MirrorPreference.PinnedSingle("gh_proxy_com", onlyThisMirror = true)),
                )
                val attemptedUrls = mutableListOf<String>()
                val reporter = RecordingDiagnosticReporter()
                val executor =
                    DownloadGatewayExecutor(
                        gateway = AllowAllGateway(),
                        digestVerifier = AlwaysPassDigestVerifier,
                        delayFn = {},
                        diagnosticReporter = reporter,
                    )
                val downloader =
                    ExecutorBackedRoutedDownloader(dir = dir, executor = executor) { req ->
                        attemptedUrls += req.url
                        FailCall(IOException("connection closed"))
                    }
                val multi = MultiSourceDownloaderImpl(downloader = downloader, diagnosticReporter = reporter)

                assertFailsWith<IOException> {
                    multi
                        .download(
                            githubUrl = "https://github.com/acme/app/releases/download/v1/app.apk",
                            suggestedFileName = "app.apk",
                            identity = AssetIdentity(assetId = 1L, size = 64L),
                        ).collect()
                }

                assertTrue(attemptedUrls.isNotEmpty())
                assertTrue(
                    attemptedUrls.all { it.startsWith("https://gh-proxy.com/") },
                    "PinnedSingle must never touch github.com: $attemptedUrls",
                )
                val events = reporter.events.filterIsInstance<SchedulingFallbackEvent>()
                val errors = events.filter { it.fallbackKind == DownloadDiagnostics.KIND_TRANSFER_FAILED }
                assertEquals(1, errors.size, "Exhausted PinnedSingle must emit 1 ERROR transfer diagnostic")
                assertEquals(DiagnosticSeverity.ERROR, errors.single().severity)
                assertEquals("pinned_single", errors.single().extraData["routingMode"])
                assertEquals("peer_connection_closed", errors.single().detailCode)
            } finally {
                ProxyManager.restoreTestSnapshot(saved)
                dir.deleteRecursively()
            }
        }

    @Test
    @Suppress("LongMethod")
    fun auto_pool_preserves_part_across_stream_drop_and_mirror_404_then_resumes_on_third_candidate() =
        runBlocking {
            val dir = Files.createTempDirectory("multi-autopool-resume").toFile()
            val saved = ProxyManager.captureTestSnapshot()
            try {
                val payload = ByteArray(1024) { idx -> ((idx * 31) % 251).toByte() }
                val catalog =
                    listOf(
                        BundledMirrors.ALL.first { it.id == MirrorConfig.DIRECT_ID },
                        MirrorConfig(
                            id = "m1",
                            name = "Mirror 1",
                            urlTemplate = "https://m1.example.test/{url}",
                            type = MirrorType.COMMUNITY,
                            status = MirrorStatus.OK,
                            latencyMs = 10,
                            lastCheckedAt = null,
                        ),
                        MirrorConfig(
                            id = "m2",
                            name = "Mirror 2",
                            urlTemplate = "https://m2.example.test/{url}",
                            type = MirrorType.COMMUNITY,
                            status = MirrorStatus.OK,
                            latencyMs = 20,
                            lastCheckedAt = null,
                        ),
                        MirrorConfig(
                            id = "m3",
                            name = "Mirror 3",
                            urlTemplate = "https://m3.example.test/{url}",
                            type = MirrorType.COMMUNITY,
                            status = MirrorStatus.OK,
                            latencyMs = 30,
                            lastCheckedAt = null,
                        ),
                    )
                // Direct is explicitly unchecked -> 0 attempts allowed on github.com.
                ProxyManager.setRoutePlan(
                    RoutePlanSnapshot(
                        preference = MirrorPreference.AutoPool(setOf("m1", "m2", "m3")),
                        catalog = catalog,
                    ),
                )

                val reporter = RecordingDiagnosticReporter()
                val executor =
                    DownloadGatewayExecutor(
                        gateway = AllowAllGateway(),
                        digestVerifier = AlwaysPassDigestVerifier,
                        delayFn = {},
                        diagnosticReporter = reporter,
                    )
                val attemptedHosts = mutableListOf<String>()
                var m3RangeHeader: String? = null
                var m1ServedPartial = false
                val downloader =
                    ExecutorBackedRoutedDownloader(dir = dir, executor = executor) { req ->
                        val host = req.url.substringAfter("://").substringBefore('/')
                        attemptedHosts += host
                        when (host) {
                            "m1.example.test" -> {
                                if (!m1ServedPartial) {
                                    m1ServedPartial = true
                                    TruncatedStreamCall(payload.copyOfRange(0, 400), payload.size.toLong())
                                } else {
                                    FailCall(IOException("connection closed"))
                                }
                            }

                            "m2.example.test" -> {
                                StatusOnlyCall(404)
                            }

                            "m3.example.test" -> {
                                m3RangeHeader = req.rangeHeader
                                val from =
                                    req.rangeHeader
                                        ?.removePrefix("bytes=")
                                        ?.substringBefore('-')
                                        ?.toIntOrNull()
                                        ?: 0
                                RangeSuccessCall(payload, from)
                            }

                            else -> {
                                error("Disallowed host contacted: $host")
                            }
                        }
                    }

                val multi = MultiSourceDownloaderImpl(downloader = downloader, diagnosticReporter = reporter)
                multi
                    .download(
                        githubUrl = "https://github.com/acme/app/releases/download/v1/app.apk",
                        suggestedFileName = "app.apk",
                        identity = AssetIdentity(assetId = 77L, size = payload.size.toLong()),
                    ).collect()

                assertFalse(attemptedHosts.any { it.contains("github.com") }, "Unchecked direct must never be contacted")
                assertEquals("bytes=400-", m3RangeHeader, "Third candidate must resume from preserved 400-byte .part")
                assertContentEquals(payload, File(dir, "app.apk").readBytes())
                assertEquals("m3", ProxyManager.stickyRouteId(TrafficKind.RELEASE_ASSET))

                val events = reporter.events.filterIsInstance<SchedulingFallbackEvent>()
                val failovers = events.filter { it.fallbackKind == DownloadDiagnostics.KIND_ROUTE_FAILOVER }
                assertEquals(2, failovers.size, "Two cross-route failovers must record 2 WARN events")
                assertTrue(failovers.all { it.severity == DiagnosticSeverity.WARN })
                assertEquals("m1", failovers[0].extraData["activeRoute"])
                assertEquals("m2", failovers[1].extraData["activeRoute"])
                assertEquals("404", failovers[1].extraData["httpStatus"])
                assertTrue(
                    events.none { it.fallbackKind == DownloadDiagnostics.KIND_TRANSFER_FAILED },
                    "Recovered download must emit 0 ERROR events",
                )
            } finally {
                ProxyManager.restoreTestSnapshot(saved)
                dir.deleteRecursively()
            }
        }

    @Test
    fun a_ticked_direct_route_gets_one_more_try_after_the_mirrors_failed() =
        runBlocking {
            val dir = Files.createTempDirectory("multi-direct-last").toFile()
            val saved = ProxyManager.captureTestSnapshot()
            try {
                val payload = ByteArray(256) { idx -> (idx % 251).toByte() }
                ProxyManager.setRoutePlan(
                    RoutePlanSnapshot(
                        preference = MirrorPreference.AutoPool(setOf(MirrorConfig.DIRECT_ID, "m1")),
                        catalog = listOf(BundledMirrors.ALL.first { it.id == MirrorConfig.DIRECT_ID }, communityMirror("m1")),
                    ),
                )
                val attemptedHosts = mutableListOf<String>()
                val executor =
                    DownloadGatewayExecutor(gateway = AllowAllGateway(), digestVerifier = AlwaysPassDigestVerifier, delayFn = {})
                val downloader =
                    ExecutorBackedRoutedDownloader(dir = dir, executor = executor) { req ->
                        val firstTry = attemptedHosts.isEmpty()
                        attemptedHosts += req.host
                        if (firstTry || req.host == "m1.example.test") {
                            FailCall(IOException("connection closed"))
                        } else {
                            RangeSuccessCall(payload, from = 0)
                        }
                    }

                MultiSourceDownloaderImpl(downloader = downloader)
                    .download(
                        githubUrl = "https://github.com/acme/app/releases/download/v1/app.apk",
                        suggestedFileName = "app.apk",
                        identity = AssetIdentity(assetId = 79L, size = payload.size.toLong()),
                    ).collect()

                assertEquals(listOf("github.com", "m1.example.test", "github.com"), attemptedHosts)
                assertContentEquals(payload, File(dir, "app.apk").readBytes())
            } finally {
                ProxyManager.restoreTestSnapshot(saved)
                dir.deleteRecursively()
            }
        }

    @Test
    fun a_mirror_that_serves_a_file_of_another_size_hands_over_to_the_next_route() =
        runBlocking {
            val dir = Files.createTempDirectory("multi-other-size").toFile()
            val saved = ProxyManager.captureTestSnapshot()
            try {
                val payload = ByteArray(256) { idx -> (idx % 251).toByte() }
                val errorPage = "mirror is out of quota".toByteArray()
                ProxyManager.setRoutePlan(
                    RoutePlanSnapshot(
                        preference = MirrorPreference.AutoPool(setOf("m1", "m2", "m3")),
                        catalog = listOf(communityMirror("m1"), communityMirror("m2"), communityMirror("m3")),
                    ),
                )
                val attemptedHosts = mutableListOf<String>()
                val executor =
                    DownloadGatewayExecutor(gateway = AllowAllGateway(), digestVerifier = AlwaysPassDigestVerifier, delayFn = {})
                val downloader =
                    ExecutorBackedRoutedDownloader(dir = dir, executor = executor) { req ->
                        val host = req.url.substringAfter("://").substringBefore('/')
                        attemptedHosts += host
                        when (host) {
                            "m1.example.test" -> RangeSuccessCall(errorPage, from = 0)
                            "m2.example.test" -> RangeSuccessCall(errorPage, from = 0, declaresLength = false)
                            else -> RangeSuccessCall(payload, from = 0)
                        }
                    }

                MultiSourceDownloaderImpl(downloader = downloader)
                    .download(
                        githubUrl = "https://github.com/acme/app/releases/download/v1/app.apk",
                        suggestedFileName = "app.apk",
                        identity = AssetIdentity(assetId = 78L, size = payload.size.toLong()),
                    ).collect()

                assertEquals(listOf("m1.example.test", "m2.example.test", "m3.example.test"), attemptedHosts)
                assertContentEquals(payload, File(dir, "app.apk").readBytes())
            } finally {
                ProxyManager.restoreTestSnapshot(saved)
                dir.deleteRecursively()
            }
        }

    @Test
    fun broken_mirrors_never_say_that_the_file_itself_is_gone(): Unit =
        runBlocking {
            val dir = Files.createTempDirectory("multi-broken-mirrors").toFile()
            val saved = ProxyManager.captureTestSnapshot()
            try {
                val errorPage = "mirror is out of quota".toByteArray()
                val executor =
                    DownloadGatewayExecutor(gateway = AllowAllGateway(), digestVerifier = AlwaysPassDigestVerifier, delayFn = {})
                val missingHosts = listOf(setOf("m1", "m2"), setOf("m2"), setOf("m1"), emptySet())
                for (missing in missingHosts) {
                    ProxyManager.setRoutePlan(
                        RoutePlanSnapshot(
                            preference = MirrorPreference.AutoPool(setOf("m1", "m2")),
                            catalog = listOf(communityMirror("m1"), communityMirror("m2")),
                        ),
                    )
                    val downloader =
                        ExecutorBackedRoutedDownloader(dir = dir, executor = executor) { req ->
                            if (req.host.substringBefore('.') in missing) StatusOnlyCall(404) else RangeSuccessCall(errorPage, from = 0)
                        }

                    val failure =
                        assertFailsWith<AssetSourceGoneException> {
                            MultiSourceDownloaderImpl(downloader = downloader)
                                .download(
                                    githubUrl = "https://github.com/acme/app/releases/download/v1/app.apk",
                                    suggestedFileName = "app.apk",
                                    identity = AssetIdentity(assetId = 80L, size = 256L),
                                ).collect()
                        }

                    assertEquals(FailureCode.MirrorFailed, failure.failureCode, "404 from $missing")
                }
            } finally {
                ProxyManager.restoreTestSnapshot(saved)
                dir.deleteRecursively()
            }
        }

    @Test
    @Suppress("LongMethod")
    fun cold_start_download_waits_for_first_mirror_collector_frame_and_never_contacts_direct() =
        runBlocking {
            val dir = Files.createTempDirectory("multi-coldstart-test").toFile()
            val saved = ProxyManager.captureTestSnapshot()
            val collectorScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val payload = ByteArray(256) { idx -> (idx % 251).toByte() }
                val catalogGate = CompletableDeferred<Unit>()
                val backendMirror =
                    MirrorConfig(
                        id = "backend_cdn",
                        name = "Backend CDN",
                        urlTemplate = "https://backend-cdn.example.test/{url}",
                        type = MirrorType.COMMUNITY,
                        status = MirrorStatus.OK,
                        latencyMs = 15,
                        lastCheckedAt = null,
                    )
                val delayedRepo =
                    DelayedMirrorRepository(
                        catalogGate = catalogGate,
                        catalog = listOf(BundledMirrors.ALL.first { it.id == MirrorConfig.DIRECT_ID }, backendMirror),
                        preference = MirrorPreference.PinnedSingle("backend_cdn"),
                    )

                // Simulate cold process startup: default DirectOnly snapshot + async collector waiting on KSafe.
                ProxyManager.restoreTestSnapshot(
                    ProxyManager.TestSnapshot(
                        proxyConfigs = saved.proxyConfigs,
                        routePlan = RoutePlanSnapshot(),
                    ),
                )
                ProxyManager.startMirrorCollector(delayedRepo, collectorScope)

                val attemptedUrls = mutableListOf<String>()
                val executor =
                    DownloadGatewayExecutor(
                        gateway = AllowAllGateway(),
                        digestVerifier = AlwaysPassDigestVerifier,
                        delayFn = {},
                    )
                val downloader =
                    ExecutorBackedRoutedDownloader(dir = dir, executor = executor) { req ->
                        synchronized(attemptedUrls) { attemptedUrls += req.url }
                        RangeSuccessCall(payload, from = 0)
                    }
                val multi = MultiSourceDownloaderImpl(downloader = downloader)

                val downloadJob =
                    async {
                        multi
                            .download(
                                githubUrl = "https://github.com/acme/app/releases/download/v1/app.apk",
                                suggestedFileName = "app.apk",
                                identity = AssetIdentity(assetId = 88L, size = payload.size.toLong()),
                            ).collect()
                    }

                delay(80L)
                synchronized(attemptedUrls) {
                    assertTrue(
                        attemptedUrls.isEmpty(),
                        "Cold-start download must wait for first route plan frame before issuing any request: $attemptedUrls",
                    )
                }

                catalogGate.complete(Unit)
                withTimeout(5_000L) { downloadJob.await() }

                synchronized(attemptedUrls) {
                    assertEquals(1, attemptedUrls.size)
                    assertTrue(
                        attemptedUrls.single().startsWith("https://backend-cdn.example.test/"),
                        "Must hit backend-delivered mirror once first frame arrives: $attemptedUrls",
                    )
                    assertFalse(
                        attemptedUrls.any { it.startsWith("https://github.com/") },
                        "Cold-start download must send 0 requests to Direct",
                    )
                }
                assertContentEquals(payload, File(dir, "app.apk").readBytes())
            } finally {
                collectorScope.cancel()
                ProxyManager.restoreTestSnapshot(saved)
                dir.deleteRecursively()
            }
        }
}

private fun communityMirror(id: String): MirrorConfig =
    MirrorConfig(
        id = id,
        name = id,
        urlTemplate = "https://$id.example.test/{url}",
        type = MirrorType.COMMUNITY,
        status = MirrorStatus.OK,
        latencyMs = null,
        lastCheckedAt = null,
    )

private class DelayedMirrorRepository(
    private val catalogGate: CompletableDeferred<Unit>,
    private val catalog: List<MirrorConfig>,
    private val preference: MirrorPreference,
) : MirrorRepository {
    override fun observeCatalog(): Flow<List<MirrorConfig>> =
        flow {
            catalogGate.await()
            emit(catalog)
        }

    override suspend fun refreshCatalog(): Result<Unit> = Result.success(Unit)

    override fun observePreference(): Flow<MirrorPreference> =
        flow {
            catalogGate.await()
            emit(preference)
        }

    override suspend fun setPreference(pref: MirrorPreference) = Unit

    override fun observeCustomTemplate(): Flow<String> = flowOf("")

    override suspend fun setCustomTemplate(template: String) = Unit

    override fun observeMeasuredLatencies(): Flow<Map<String, Int>> = flowOf(emptyMap())

    override suspend fun measureLatencies(): Result<Map<String, Int>> = Result.success(emptyMap())

    override fun observeRemovedNotices(): Flow<MirrorRemoved> = emptyFlow()
}

private class ExecutorBackedRoutedDownloader(
    private val dir: File,
    private val executor: DownloadGatewayExecutor,
    private val callProvider: (DownloadHttpRequest) -> DownloadHttpCall,
) : Downloader,
    RoutedAssetDownloader {
    override fun downloadRouted(
        url: String,
        suggestedFileName: String?,
        bypassMirror: Boolean,
        identity: AssetIdentity?,
        targetDirSnapshot: String?,
        isMirrorAttempt: Boolean,
        forceCloseConnection: Boolean,
        attemptSink: DownloadAttemptSink?,
        hasNextRoute: Boolean,
    ): Flow<DownloadProgress> =
        channelFlow {
            executor.executeDownload(
                request =
                    DownloadTransferRequest(
                        downloadId = suggestedFileName ?: "asset",
                        initialUrl = url,
                        safeName = suggestedFileName ?: "asset.bin",
                        targetDir = dir,
                        bypassMirror = bypassMirror,
                        isMirrorAttempt = isMirrorAttempt,
                        forceCloseConnection = forceCloseConnection,
                        identity = identity,
                        attemptSink = attemptSink,
                        hasNextRoute = hasNextRoute,
                    ),
                isCancelled = { false },
                registerCall = {},
                callFactory = { req -> callProvider(req) },
                emit = { send(it) },
            )
        }

    override fun download(
        url: String,
        suggestedFileName: String?,
        bypassMirror: Boolean,
        identity: AssetIdentity?,
    ): Flow<DownloadProgress> = downloadRouted(url, suggestedFileName, bypassMirror, identity, null, !bypassMirror, false, null)

    override suspend fun saveToFile(
        url: String,
        suggestedFileName: String?,
    ): String = File(dir, suggestedFileName ?: "asset.bin").absolutePath

    override suspend fun getDownloadedFilePath(fileName: String): String? = File(dir, fileName).takeIf { it.exists() }?.absolutePath

    override suspend fun cancelDownload(fileName: String): Boolean = false

    override suspend fun discardPartial(fileName: String): Boolean = true

    override suspend fun reclaimOrphanedPartials(claimedNames: Set<String>): Int = 0
}

private class FailCall(
    private val error: IOException,
) : DownloadHttpCall {
    override fun execute(): DownloadHttpResponse = throw error

    override fun cancel() = Unit

    override fun isCanceled(): Boolean = false
}

private class StatusOnlyCall(
    private val code: Int,
) : DownloadHttpCall {
    override fun execute(): DownloadHttpResponse =
        object : DownloadHttpResponse {
            override val statusCode: Int = code
            override val contentLength: Long = 0L

            override fun header(name: String): String? = null

            override fun openBodyStream(): InputStream = ByteArrayInputStream(ByteArray(0))

            override fun close() = Unit
        }

    override fun cancel() = Unit

    override fun isCanceled(): Boolean = false
}

private class TruncatedStreamCall(
    private val firstBytes: ByteArray,
    private val totalLength: Long,
) : DownloadHttpCall {
    override fun execute(): DownloadHttpResponse =
        object : DownloadHttpResponse {
            override val statusCode: Int = 200
            override val contentLength: Long = totalLength

            override fun header(name: String): String? = "bytes"

            override fun openBodyStream(): InputStream =
                object : InputStream() {
                    private var offset = 0

                    override fun read(): Int = read(ByteArray(1), 0, 1)

                    override fun read(
                        b: ByteArray,
                        off: Int,
                        len: Int,
                    ): Int {
                        if (offset >= firstBytes.size) {
                            throw IOException("connection closed")
                        }
                        val count = minOf(len, firstBytes.size - offset)
                        System.arraycopy(firstBytes, offset, b, off, count)
                        offset += count
                        return count
                    }
                }

            override fun close() = Unit
        }

    override fun cancel() = Unit

    override fun isCanceled(): Boolean = false
}

private class RangeSuccessCall(
    private val fullPayload: ByteArray,
    private val from: Int,
    private val declaresLength: Boolean = true,
) : DownloadHttpCall {
    override fun execute(): DownloadHttpResponse {
        val slice = fullPayload.copyOfRange(from, fullPayload.size)
        return object : DownloadHttpResponse {
            override val statusCode: Int = if (from > 0) 206 else 200
            override val contentLength: Long = if (declaresLength) slice.size.toLong() else -1L

            override fun header(name: String): String? =
                if (name.equals("Content-Range", ignoreCase = true) && from > 0) {
                    "bytes $from-${fullPayload.size - 1}/${fullPayload.size}"
                } else {
                    null
                }

            override fun openBodyStream(): InputStream = ByteArrayInputStream(slice)

            override fun close() = Unit
        }
    }

    override fun cancel() = Unit

    override fun isCanceled(): Boolean = false
}

private class AllowAllGateway : NetworkGateway {
    override val config = NetworkGatewayConfig()
    override val availabilitySignals: SharedFlow<Unit> = MutableSharedFlow()
    override val statusFlow: StateFlow<GatewayUiStatus> = MutableStateFlow(GatewayUiStatus())
    override val networkGeneration: Long = 1L

    override suspend fun admit(
        egress: NetworkEgress,
        context: NetworkAttemptContext,
    ): NetworkGateway.Admission = NetworkGateway.Admission.Grant(NetworkGateway.Lease(1L))

    override suspend fun release(lease: NetworkGateway.Lease) = Unit

    override suspend fun reportSignal(
        egress: NetworkEgress,
        signal: AdapterSignal,
        context: NetworkAttemptContext?,
    ) = Unit

    override suspend fun acquireAuthFreeze(
        scope: AuthFreezeLease.Scope,
        timeoutMs: Long,
    ): AuthFreezeLease = throw UnsupportedOperationException()

    override suspend fun onNetworkGenerationChanged() = Unit

    override suspend fun resetSoftState() = Unit

    override suspend fun updateConfig(config: NetworkGatewayConfig): Boolean = true
}

private object AlwaysPassDigestVerifier : DigestVerifier {
    override suspend fun verify(
        filePath: String,
        expectedDigest: String,
    ): String? = null

    override suspend fun computeSha256(filePath: String): String? = null
}

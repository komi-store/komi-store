package zed.rainxch.core.presentation.components.markdown

import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.isUnspecified
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import coil3.compose.LocalPlatformContext
import coil3.compose.rememberAsyncImagePainter
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.crossfade
import com.mikepenz.markdown.model.ImageData
import com.mikepenz.markdown.model.ImageTransformer
import com.mikepenz.markdown.model.ImageWidth
import com.mikepenz.markdown.model.PlaceholderConfig
import io.ktor.client.HttpClient
import io.ktor.client.request.head
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.compose.resources.stringResource
import zed.rainxch.githubstore.core.presentation.res.Res
import zed.rainxch.githubstore.core.presentation.res.cd_image
import kotlin.concurrent.Volatile
import kotlin.coroutines.coroutineContext

class MarkdownImageTransformer(
    private val probeClient: HttpClient,
) : ImageTransformer {
    @Composable
    override fun transform(link: String): ImageData? {
        if (link.isBlank()) return null

        val normalizedLink =
            if (link.contains("github.com") && link.contains("/blob/")) {
                link
                    .replace("github.com", "raw.githubusercontent.com")
                    .replace("/blob/", "/")
            } else {
                link
            }

        if (!normalizedLink.startsWith("http://") &&
            !normalizedLink.startsWith("https://") &&
            !normalizedLink.startsWith("data:")
        ) {
            return null
        }

        val isDataUri = normalizedLink.startsWith("data:")

        var probeResult by remember(normalizedLink) {
            mutableStateOf<ProbeResult>(MarkdownImageProber.snapshotOrNull(normalizedLink) ?: ProbeResult.Pending)
        }
        LaunchedEffect(normalizedLink) {
            if (isDataUri) {
                probeResult = ProbeResult.Allowed
                return@LaunchedEffect
            }
            probeResult = probeUrl(normalizedLink)
        }

        if (probeResult is ProbeResult.Skipped) return null

        val context = LocalPlatformContext.current
        val request =
            ImageRequest
                .Builder(context)
                .data(normalizedLink)
                .httpHeaders(networkHeaders)
                .size(MAX_BITMAP_DIMENSION_PX)
                .memoryCacheKey(normalizedLink)
                .diskCacheKey(normalizedLink)
                .memoryCachePolicy(CachePolicy.ENABLED)
                .diskCachePolicy(CachePolicy.ENABLED)
                .crossfade(150)
                .build()

        val painter = rememberAsyncImagePainter(model = request)

        val isBadgeLike = looksLikeBadge(normalizedLink)
        val inlineModifier =
            if (isBadgeLike) {
                Modifier
                    .heightIn(max = BADGE_MAX_HEIGHT_DP.dp)
                    .widthIn(max = BADGE_MAX_WIDTH_DP.dp)
            } else {
                Modifier
                    .heightIn(max = RASTER_MAX_HEIGHT_DP.dp)
                    .widthIn(max = RASTER_MAX_WIDTH_DP.dp)
            }

        return ImageData(
            painter = painter,
            modifier = inlineModifier,
            contentDescription = stringResource(Res.string.cd_image),
            contentScale = ContentScale.Fit,
        )
    }

    private fun looksLikeBadge(url: String): Boolean {
        val lower = url.lowercase()

        val pathOnly = lower.substringBefore('?').substringBefore('#')
        if (pathOnly.endsWith(".svg")) return true

        val host =
            lower
                .removePrefix("https://")
                .removePrefix("http://")
                .substringBefore('/')
        return host in BADGE_HOSTS ||

            "/badge" in pathOnly ||
            "/badges/" in pathOnly ||
            "/workflows/" in pathOnly && pathOnly.endsWith("/badge") ||
            "/bestpractices/" in pathOnly
    }

    @Composable
    override fun intrinsicSize(painter: Painter): Size = painter.intrinsicSize

    override fun placeholderConfig(
        link: String,
        density: Density,
        containerSize: Size,
        imageWidth: ImageWidth,
        imageSize: Size,
        imageSizeChanged: ((link: String, Size) -> Unit)?,
    ): PlaceholderConfig {
        val (widthSp, heightSp) =
            when {
                imageSize.isUnspecified ||
                    imageSize.width <= 0f ||
                    imageSize.height <= 0f -> {
                    BADGE_DEFAULT_WIDTH_SP to BADGE_DEFAULT_HEIGHT_SP
                }

                else -> {
                    with(density) {
                        val containerWidthPx =
                            when {
                                containerSize.isUnspecified -> imageSize.width
                                containerSize.width <= 0f -> imageSize.width
                                else -> containerSize.width
                            }
                        val initialWidth = minOf(imageSize.width, containerWidthPx)
                        val ratio =
                            imageSize.height /
                                imageSize.width.coerceAtLeast(1f)
                        val rawHeight = initialWidth * ratio

                        val maxHeightPx = RASTER_MAX_HEIGHT_DP.dp.toPx()
                        val targetHeight = rawHeight.coerceAtMost(maxHeightPx)

                        val targetWidth =
                            if (rawHeight > maxHeightPx && ratio > 0f) {
                                targetHeight / ratio
                            } else {
                                initialWidth
                            }
                        targetWidth.toSp().value to targetHeight.toSp().value
                    }
                }
            }
        return PlaceholderConfig(
            size = Size(widthSp, heightSp),
            verticalAlign = PlaceholderVerticalAlign.Center,
        )
    }

    internal suspend fun probeUrl(
        url: String,
        timeoutMs: Long = PROBE_TIMEOUT_MS,
    ): ProbeResult = MarkdownImageProber.probeUrl(probeClient, url, timeoutMs)

    sealed interface ProbeResult {
        data object Pending : ProbeResult

        data object Allowed : ProbeResult

        data class Skipped(
            val contentLength: Long,
        ) : ProbeResult
    }

    companion object {
        private const val BROWSER_UA =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/126.0.0.0 Mobile Safari/537.36 GitHubStore/1.8"

        const val MAX_BITMAP_DIMENSION_PX = 2048

        const val MAX_IMAGE_BYTES = 5L * 1024 * 1024

        internal const val MAX_CONCURRENT_PROBES = 8
        internal const val MAX_CACHE_ENTRIES = 512
        internal const val PROBE_TIMEOUT_MS = 3_000L

        private const val BADGE_DEFAULT_WIDTH_SP = 120f
        private const val BADGE_DEFAULT_HEIGHT_SP = 32f

        private const val BADGE_MAX_HEIGHT_DP = 40
        private const val BADGE_MAX_WIDTH_DP = 220

        private const val RASTER_MAX_HEIGHT_DP = 320
        private const val RASTER_MAX_WIDTH_DP = 480

        private val BADGE_HOSTS =
            setOf(
                "img.shields.io",
                "shields.io",
                "badgen.net",
                "badge.fury.io",
            )

        private val networkHeaders =
            NetworkHeaders
                .Builder()
                .add("User-Agent", BROWSER_UA)
                .add(
                    "Accept",
                    "image/avif,image/webp,image/apng,image/svg+xml,image/*,*/*;q=0.8",
                ).build()

        internal suspend fun resetProbeStateForTest() = MarkdownImageProber.resetForTest()

        internal suspend fun cachedProbeResultForTest(url: String): ProbeResult? =
            MarkdownImageProber.cacheCopyForTest()[url]

        internal suspend fun cacheSizeForTest(): Int = MarkdownImageProber.cacheCopyForTest().size
    }
}

private object MarkdownImageProber {
    private data class ProbeAcquisition(
        val cached: MarkdownImageTransformer.ProbeResult?,
        val entry: InFlightProbe?,
        val isLeader: Boolean,
    )

    private class InFlightProbe(
        val deferred: CompletableDeferred<MarkdownImageTransformer.ProbeResult>,
        var waiters: Int,
        var job: Job? = null,
    )

    // Short-lived lock for pure in-memory LRU and single-flight bookkeeping only; never wraps network I/O.
    private val stateMutex = Mutex()
    private val probeCache = LinkedHashMap<String, MarkdownImageTransformer.ProbeResult>()
    private val inFlightProbes = mutableMapOf<String, InFlightProbe>()
    private val probeSemaphore = Semaphore(MarkdownImageTransformer.MAX_CONCURRENT_PROBES)
    private val probeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var cacheSnapshot: Map<String, MarkdownImageTransformer.ProbeResult> = emptyMap()

    fun snapshotOrNull(url: String): MarkdownImageTransformer.ProbeResult? = cacheSnapshot[url]

    suspend fun probeUrl(
        client: HttpClient,
        url: String,
        timeoutMs: Long,
    ): MarkdownImageTransformer.ProbeResult {
        val acquisition = acquireOrJoinProbe(url)
        if (acquisition.cached != null) return acquisition.cached
        val entry = acquisition.entry!!
        if (acquisition.isLeader) {
            startSingleFlightJob(client, url, entry, timeoutMs)
        }
        return awaitProbeResult(url, entry)
    }

    private suspend fun acquireOrJoinProbe(url: String): ProbeAcquisition =
        stateMutex.withLock {
            val cached = readLruLocked(url)
            if (cached != null) {
                ProbeAcquisition(cached = cached, entry = null, isLeader = false)
            } else {
                val existing = inFlightProbes[url]
                if (existing != null && !existing.deferred.isCancelled) {
                    existing.waiters += 1
                    ProbeAcquisition(cached = null, entry = existing, isLeader = false)
                } else {
                    val created = InFlightProbe(deferred = CompletableDeferred(), waiters = 1)
                    inFlightProbes[url] = created
                    ProbeAcquisition(cached = null, entry = created, isLeader = true)
                }
            }
        }

    private suspend fun startSingleFlightJob(
        client: HttpClient,
        url: String,
        entry: InFlightProbe,
        timeoutMs: Long,
    ) {
        val job =
            probeScope.launch {
                runSingleFlightProbe(client, url, entry, timeoutMs)
            }
        val cancelImmediately =
            stateMutex.withLock {
                entry.job = job
                entry.waiters <= 0
            }
        if (cancelImmediately) {
            job.cancel()
        }
    }

    private suspend fun awaitProbeResult(
        url: String,
        entry: InFlightProbe,
    ): MarkdownImageTransformer.ProbeResult =
        try {
            entry.deferred.await()
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                val jobToCancel =
                    stateMutex.withLock {
                        entry.waiters = (entry.waiters - 1).coerceAtLeast(0)
                        if (entry.waiters == 0) {
                            if (inFlightProbes[url] === entry) {
                                inFlightProbes.remove(url)
                            }
                            entry.job
                        } else {
                            null
                        }
                    }
                jobToCancel?.cancel()
            }
            throw e
        }

    private suspend fun runSingleFlightProbe(
        client: HttpClient,
        url: String,
        entry: InFlightProbe,
        timeoutMs: Long,
    ) {
        try {
            val result =
                probeSemaphore.withPermit {
                    executeMarkdownHeadWithTimeout(client, url, timeoutMs)
                }
            coroutineContext.ensureActive()
            withContext(NonCancellable) {
                val shouldPublish =
                    stateMutex.withLock {
                        if (inFlightProbes[url] === entry) {
                            inFlightProbes.remove(url)
                        }
                        if (entry.waiters > 0) {
                            writeLruLocked(url, result)
                            true
                        } else {
                            false
                        }
                    }
                if (shouldPublish) {
                    entry.deferred.complete(result)
                } else {
                    entry.deferred.cancel()
                }
            }
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                stateMutex.withLock {
                    if (inFlightProbes[url] === entry) {
                        inFlightProbes.remove(url)
                    }
                }
                entry.deferred.cancel(e)
            }
            throw e
        }
    }

    private fun readLruLocked(url: String): MarkdownImageTransformer.ProbeResult? {
        val hit = probeCache.remove(url) ?: return null
        probeCache[url] = hit
        return hit
    }

    private fun writeLruLocked(
        url: String,
        result: MarkdownImageTransformer.ProbeResult,
    ) {
        if (probeCache.containsKey(url)) {
            probeCache.remove(url)
        } else if (probeCache.size >= MarkdownImageTransformer.MAX_CACHE_ENTRIES) {
            val eldestKey = probeCache.keys.firstOrNull()
            if (eldestKey != null) {
                probeCache.remove(eldestKey)
            }
        }
        probeCache[url] = result
        cacheSnapshot = probeCache.toMap()
    }

    suspend fun resetForTest() {
        val activeJobs =
            stateMutex.withLock {
                val jobs = inFlightProbes.values.mapNotNull { it.job }
                inFlightProbes.clear()
                probeCache.clear()
                cacheSnapshot = emptyMap()
                jobs
            }
        activeJobs.forEach { it.cancel() }
    }

    suspend fun cacheCopyForTest(): Map<String, MarkdownImageTransformer.ProbeResult> =
        stateMutex.withLock { probeCache.toMap() }
}

private suspend fun executeMarkdownHeadWithTimeout(
    client: HttpClient,
    url: String,
    timeoutMs: Long,
): MarkdownImageTransformer.ProbeResult =
    try {
        withTimeoutOrNull(timeoutMs) {
            val response: HttpResponse = client.head(url)
            val contentLength = response.headers[HttpHeaders.ContentLength]?.toLongOrNull()
            when {
                contentLength == null -> MarkdownImageTransformer.ProbeResult.Allowed
                contentLength > MarkdownImageTransformer.MAX_IMAGE_BYTES -> {
                    MarkdownImageTransformer.ProbeResult.Skipped(contentLength)
                }

                else -> MarkdownImageTransformer.ProbeResult.Allowed
            }
        } ?: MarkdownImageTransformer.ProbeResult.Allowed
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        MarkdownImageTransformer.ProbeResult.Allowed
    }

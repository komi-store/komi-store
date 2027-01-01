package zed.rainxch.core.presentation.components.markdown

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.isUnspecified
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImagePainter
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
import org.jetbrains.compose.resources.stringResource
import zed.rainxch.core.domain.network.ALLOW_OVERSIZE_IMAGE_HEADER
import zed.rainxch.core.domain.network.DEFAULT_MAX_MEDIA_IMAGE_BYTES
import zed.rainxch.core.domain.scheduling.SCENE_TICKET_HEADER
import zed.rainxch.core.domain.scheduling.SceneTicket
import zed.rainxch.core.presentation.locals.LocalSceneTicket
import zed.rainxch.githubstore.core.presentation.res.Res
import zed.rainxch.githubstore.core.presentation.res.cd_image

data class ParsedMarkdownImageUrl(
    val cleanUrl: String,
    val widthDp: Int?,
    val heightDp: Int?,
    val isBadgeLike: Boolean,
    val isAvatarHost: Boolean,
)

// The library moves a tall picture out of the text and hands it to the image component, which draws the tile.
internal object OversizedImagePainter : Painter() {
    private const val SIDE_PX = 4096f

    override val intrinsicSize = Size(SIDE_PX, SIDE_PX)

    override fun DrawScope.onDraw() = Unit
}

class MarkdownImageTransformer : ImageTransformer {
    @Composable
    override fun transform(link: String): ImageData? {
        val parsed = remember(link) { parseMarkdownImageUrl(link) } ?: return null
        val context = LocalPlatformContext.current
        val density = LocalDensity.current
        val sceneTicket = LocalSceneTicket.current
        val knownOversizedUrls by OversizedMarkdownImageRegistry.knownOversizedUrls.collectAsState()
        val approvedUrls by OversizedMarkdownImageRegistry.approvedUrls.collectAsState()
        val allowOversize = parsed.cleanUrl in approvedUrls
        val blockUnapprovedOversize = parsed.cleanUrl in knownOversizedUrls && !allowOversize
        val widthPx = parsed.widthDp?.let { with(density) { it.dp.roundToPx() } }
        val heightPx = parsed.heightDp?.let { with(density) { it.dp.roundToPx() } }
        val isCompact =
            parsed.isAvatarHost ||
                (parsed.widthDp != null && parsed.widthDp <= COMPACT_IMAGE_MAX_DP)
        val request =
            remember(
                parsed.cleanUrl,
                widthPx,
                heightPx,
                isCompact,
                sceneTicket,
                context,
                allowOversize,
                blockUnapprovedOversize,
            ) {
                buildMarkdownImageRequest(
                    context = context,
                    cleanUrl = parsed.cleanUrl,
                    widthPx = widthPx,
                    heightPx = heightPx,
                    isCompact = isCompact,
                    sceneTicket = sceneTicket,
                    allowOversize = allowOversize,
                    blockUnapprovedOversize = blockUnapprovedOversize,
                )
            }

        val painter = rememberAsyncImagePainter(model = request)
        val painterState by painter.state.collectAsState()
        LaunchedEffect(painterState, parsed.cleanUrl) {
            val errorState = painterState as? AsyncImagePainter.State.Error ?: return@LaunchedEffect
            val oversize = findOversizeException(errorState.result.throwable) ?: return@LaunchedEffect
            OversizedMarkdownImageRegistry.markOversized(parsed.cleanUrl, oversize.bytesObserved)
        }
        val inlineModifier = modifierForParsedImage(parsed)
        return ImageData(
            painter = if (blockUnapprovedOversize) OversizedImagePainter else painter,
            modifier = inlineModifier,
            contentDescription = stringResource(Res.string.cd_image),
            contentScale = ContentScale.Fit,
        )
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
        val parsed = parseMarkdownImageUrl(link)
        val (widthSp, heightSp) =
            when {
                parsed?.widthDp != null && parsed.heightDp != null -> {
                    with(density) {
                        parsed.widthDp.dp
                            .toSp()
                            .value to
                            parsed.heightDp.dp
                                .toSp()
                                .value
                    }
                }

                imageSize.isUnspecified ||
                    imageSize == OversizedImagePainter.intrinsicSize ||
                    imageSize.width <= 0f ||
                    imageSize.height <= 0f -> {
                    BADGE_DEFAULT_WIDTH_SP to BADGE_DEFAULT_HEIGHT_SP
                }

                else -> {
                    computeScaledPlaceholderSp(density, containerSize, imageSize)
                }
            }
        return PlaceholderConfig(
            size = Size(widthSp, heightSp),
            verticalAlign = PlaceholderVerticalAlign.Center,
        )
    }

    companion object {
        private const val BROWSER_UA =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/126.0.0.0 Mobile Safari/537.36 GitHubStore/1.8"
        private const val ACCEPT_IMAGES =
            "image/avif,image/webp,image/apng,image/svg+xml,image/*,*/*;q=0.8"

        const val MAX_BITMAP_DIMENSION_PX = 2048
        const val MAX_IMAGE_BYTES = DEFAULT_MAX_MEDIA_IMAGE_BYTES

        private const val DEFAULT_CROSSFADE_MS = 150
        private const val COMPACT_IMAGE_MAX_DP = 128
        private const val BADGE_DEFAULT_WIDTH_SP = 120f
        private const val BADGE_DEFAULT_HEIGHT_SP = 32f
        private const val BADGE_MAX_HEIGHT_DP = 40
        private const val BADGE_MAX_WIDTH_DP = 220
        private const val AVATAR_HOST = "avatars.githubusercontent.com"
        private const val MAX_DIMENSION_DP = 4096

        private val DIMENSION_FRAGMENT_REGEX = Regex("""([#&])ghs-wh=(\d+)x(\d+)""")
        private val AVATAR_SIZE_PARAM_REGEX = Regex("""(?:[?&])(?:s|size)=(\d+)(?:&|#|$)""", RegexOption.IGNORE_CASE)

        private val BADGE_HOSTS =
            setOf(
                "img.shields.io",
                "shields.io",
                "badgen.net",
                "badge.fury.io",
            )

        internal fun buildMarkdownImageHeaders(
            sceneTicket: SceneTicket?,
            allowOversize: Boolean = false,
        ): NetworkHeaders =
            NetworkHeaders
                .Builder()
                .add("User-Agent", BROWSER_UA)
                .add("Accept", ACCEPT_IMAGES)
                .apply {
                    if (sceneTicket != null) {
                        set(SCENE_TICKET_HEADER, sceneTicket.toHeaderValue())
                    }
                    if (allowOversize) {
                        set(ALLOW_OVERSIZE_IMAGE_HEADER, "1")
                    }
                }.build()

        @Suppress("LongParameterList")
        private fun buildMarkdownImageRequest(
            context: coil3.PlatformContext,
            cleanUrl: String,
            widthPx: Int?,
            heightPx: Int?,
            isCompact: Boolean,
            sceneTicket: SceneTicket?,
            allowOversize: Boolean,
            blockUnapprovedOversize: Boolean,
        ): ImageRequest =
            ImageRequest
                .Builder(context)
                .data(cleanUrl)
                .httpHeaders(buildMarkdownImageHeaders(sceneTicket, allowOversize = allowOversize))
                .apply {
                    when {
                        widthPx != null && heightPx != null -> size(widthPx, heightPx)
                        widthPx != null -> size(widthPx, MAX_BITMAP_DIMENSION_PX)
                        heightPx != null -> size(MAX_BITMAP_DIMENSION_PX, heightPx)
                        else -> size(MAX_BITMAP_DIMENSION_PX)
                    }
                    if (isCompact) crossfade(false) else crossfade(DEFAULT_CROSSFADE_MS)
                    if (blockUnapprovedOversize) {
                        networkCachePolicy(CachePolicy.DISABLED)
                    }
                }.memoryCacheKey(cleanUrl)
                .diskCacheKey(cleanUrl)
                .memoryCachePolicy(CachePolicy.ENABLED)
                .diskCachePolicy(CachePolicy.ENABLED)
                .build()

        private const val GROUP_WH_WIDTH = 2
        private const val GROUP_WH_HEIGHT = 3

        fun parseMarkdownImageUrl(rawLink: String): ParsedMarkdownImageUrl? {
            val trimmed = rawLink.trim()
            val normalized =
                if (trimmed.contains("github.com") && trimmed.contains("/blob/")) {
                    trimmed
                        .replace("github.com", "raw.githubusercontent.com")
                        .replace("/blob/", "/")
                } else {
                    trimmed
                }
            val supportedScheme =
                normalized.startsWith("http://") ||
                    normalized.startsWith("https://") ||
                    normalized.startsWith("data:")
            if (!supportedScheme) return null
            var explicitW: Int? = null
            var explicitH: Int? = null
            val match = DIMENSION_FRAGMENT_REGEX.find(normalized)
            val stripped =
                if (match != null) {
                    explicitW = match.groupValues[GROUP_WH_WIDTH].toIntOrNull()?.takeIf { it in 1..MAX_DIMENSION_DP }
                    explicitH = match.groupValues[GROUP_WH_HEIGHT].toIntOrNull()?.takeIf { it in 1..MAX_DIMENSION_DP }
                    normalized.removeRange(match.range).trimEnd('#', '&')
                } else {
                    normalized
                }
            val lower = stripped.lowercase()
            val host =
                lower
                    .removePrefix("https://")
                    .removePrefix("http://")
                    .substringBefore('/')
                    .substringBefore('?')
                    .substringBefore('#')
            val isAvatarHost = host == AVATAR_HOST
            if (isAvatarHost && explicitW == null && explicitH == null) {
                val querySize =
                    AVATAR_SIZE_PARAM_REGEX
                        .find(stripped)
                        ?.groupValues
                        ?.get(1)
                        ?.toIntOrNull()
                        ?.takeIf { it in 1..MAX_DIMENSION_DP }
                if (querySize != null) {
                    explicitW = querySize
                    explicitH = querySize
                }
            }
            return ParsedMarkdownImageUrl(
                cleanUrl = stripped,
                widthDp = explicitW,
                heightDp = explicitH,
                isBadgeLike = looksLikeBadge(lower, host),
                isAvatarHost = isAvatarHost,
            )
        }

        private fun looksLikeBadge(
            lowerUrl: String,
            host: String,
        ): Boolean {
            val pathOnly = lowerUrl.substringBefore('?').substringBefore('#')
            if (pathOnly.endsWith(".svg")) return true
            return host in BADGE_HOSTS ||
                "/badge" in pathOnly ||
                "/badges/" in pathOnly ||
                ("/workflows/" in pathOnly && pathOnly.endsWith("/badge")) ||
                "/bestpractices/" in pathOnly
        }

        internal fun modifierForParsedImage(parsed: ParsedMarkdownImageUrl): Modifier =
            when {
                parsed.widthDp != null && parsed.heightDp != null -> {
                    Modifier.size(parsed.widthDp.dp, parsed.heightDp.dp)
                }

                parsed.widthDp != null -> {
                    Modifier.width(parsed.widthDp.dp)
                }

                parsed.heightDp != null -> {
                    Modifier.height(parsed.heightDp.dp)
                }

                parsed.isBadgeLike -> {
                    Modifier
                        .heightIn(max = BADGE_MAX_HEIGHT_DP.dp)
                        .widthIn(max = BADGE_MAX_WIDTH_DP.dp)
                }

                else -> {
                    Modifier.fillMaxWidth()
                }
            }

        internal fun computeScaledPlaceholderSp(
            density: Density,
            containerSize: Size,
            imageSize: Size,
        ): Pair<Float, Float> =
            with(density) {
                val containerWidthPx =
                    when {
                        containerSize.isUnspecified || containerSize.width <= 0f -> imageSize.width
                        else -> containerSize.width
                    }
                val targetWidth = minOf(imageSize.width, containerWidthPx)
                val ratio = imageSize.height / imageSize.width.coerceAtLeast(1f)
                val targetHeight = targetWidth * ratio
                targetWidth.toSp().value to targetHeight.toSp().value
            }
    }
}

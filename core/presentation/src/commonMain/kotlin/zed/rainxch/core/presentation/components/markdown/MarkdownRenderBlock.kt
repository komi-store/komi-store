package zed.rainxch.core.presentation.components.markdown

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.unit.dp
import coil3.compose.LocalPlatformContext
import coil3.compose.rememberAsyncImagePainter
import coil3.network.httpHeaders
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.crossfade
import coil3.size.Size
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.parser.CancellationToken
import org.intellij.markdown.parser.MarkdownParser
import zed.rainxch.core.presentation.locals.LocalSceneTicket

const val IMAGE_WALL_MIN_ITEMS = 2
const val IMAGE_WALL_MAX_SLICE_ITEMS = 32
const val IMAGE_WALL_MAX_WIDTH_DP = 128

private const val DEFAULT_AVATAR_DP = 48
private const val DEFAULT_BADGE_HEIGHT_DP = 24
private const val BADGE_WALL_MAX_WIDTH_DP = 220
private const val AVATAR_CORNER_DP = 6
private const val GROUP_LINKED_ALT = 1
private const val GROUP_LINKED_SRC = 2
private const val GROUP_LINKED_HREF = 3
private const val GROUP_PLAIN_ALT = 4
private const val GROUP_PLAIN_SRC = 5
private val WALL_SEPARATOR_CHARS = setOf('|', '·', '•')
private val NON_WALL_BLOCK_PREFIXES = listOf("```", "~~~", "|")

private val WALL_TOKEN_REGEX =
    Regex("""\[!\[([^\]]*)\]\(([^)]+)\)\]\(([^)]+)\)|!\[([^\]]*)\]\(([^)]+)\)""")

@Immutable
data class MarkdownWallItem(
    val imageUrl: String,
    val alt: String,
    val href: String?,
    val widthDp: Int?,
    val heightDp: Int?,
    val isBadgeLike: Boolean,
    val isAvatarHost: Boolean,
)

@Immutable
sealed interface MarkdownRenderBlock {
    @Immutable
    data class MarkdownText(
        val content: String,
    ) : MarkdownRenderBlock

    @Immutable
    data class ImageWall(
        val items: ImmutableList<MarkdownWallItem>,
    ) : MarkdownRenderBlock
}

fun splitMarkdownIntoRenderBlocks(markdown: String): ImmutableList<MarkdownRenderBlock> {
    if (markdown.isBlank()) return persistentListOf()
    val flavour = GFMFlavourDescriptor()
    val text: CharSequence = markdown
    val tree =
        MarkdownParser(flavour, cancellationToken = CancellationToken.NonCancellable)
            .buildMarkdownTreeFromString(text)
    val result = ArrayList<MarkdownRenderBlock>()
    for (node in tree.children) {
        val rawBlock = markdown.substring(node.startOffset, node.endOffset)
        if (rawBlock.isBlank()) continue
        val wallItems = extractSmallImageWallItems(rawBlock)
        if (wallItems != null && wallItems.size >= IMAGE_WALL_MIN_ITEMS) {
            for (slice in wallItems.chunked(IMAGE_WALL_MAX_SLICE_ITEMS)) {
                result += MarkdownRenderBlock.ImageWall(slice.toImmutableList())
            }
        } else {
            result += MarkdownRenderBlock.MarkdownText(rawBlock)
        }
    }
    return result.toImmutableList()
}

private fun isWallSeparatorOnly(text: String): Boolean = text.all { it.isWhitespace() || it in WALL_SEPARATOR_CHARS }

private fun extractSmallImageWallItems(block: String): List<MarkdownWallItem>? {
    val trimmed = block.trim()
    val nonWall = trimmed.isEmpty() || NON_WALL_BLOCK_PREFIXES.any { trimmed.startsWith(it) }
    val matches = if (nonWall) emptyList() else WALL_TOKEN_REGEX.findAll(trimmed).toList()
    if (matches.size < IMAGE_WALL_MIN_ITEMS) return null
    var cursor = 0
    val items = ArrayList<MarkdownWallItem>(matches.size)
    var valid = true
    for (match in matches) {
        val gap = trimmed.substring(cursor, match.range.first)
        val item = if (isWallSeparatorOnly(gap)) toWallItem(match) else null
        if (item == null) {
            valid = false
            break
        }
        items += item
        cursor = match.range.last + 1
    }
    return if (valid && isWallSeparatorOnly(trimmed.substring(cursor))) items else null
}

private fun toWallItem(match: MatchResult): MarkdownWallItem? {
    val isLinked = match.groupValues[GROUP_LINKED_SRC].isNotEmpty()
    val alt = if (isLinked) match.groupValues[GROUP_LINKED_ALT] else match.groupValues[GROUP_PLAIN_ALT]
    val rawSrc = if (isLinked) match.groupValues[GROUP_LINKED_SRC] else match.groupValues[GROUP_PLAIN_SRC]
    val href = if (isLinked) match.groupValues[GROUP_LINKED_HREF].trim().takeIf { it.isNotEmpty() } else null
    val parsed = MarkdownImageTransformer.parseMarkdownImageUrl(rawSrc)
    val isCompactEligible =
        parsed != null &&
            (
                parsed.isAvatarHost ||
                    parsed.isBadgeLike ||
                    (parsed.widthDp != null && parsed.widthDp <= IMAGE_WALL_MAX_WIDTH_DP)
            )
    return if (isCompactEligible) {
        MarkdownWallItem(
            imageUrl = parsed.cleanUrl,
            alt = alt,
            href = href,
            widthDp = parsed.widthDp,
            heightDp = parsed.heightDp,
            isBadgeLike = parsed.isBadgeLike,
            isAvatarHost = parsed.isAvatarHost,
        )
    } else {
        null
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MarkdownImageWall(
    items: ImmutableList<MarkdownWallItem>,
    modifier: Modifier = Modifier,
) {
    val uriHandler = LocalUriHandler.current
    FlowRow(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        items.forEachIndexed { index, item ->
            androidx.compose.runtime.key(item.imageUrl, item.href, index) {
                MarkdownWallTile(
                    item = item,
                    uriHandler = uriHandler,
                )
            }
        }
    }
}

@Composable
private fun MarkdownWallTile(
    item: MarkdownWallItem,
    uriHandler: UriHandler,
) {
    val context = LocalPlatformContext.current
    val density = LocalDensity.current
    val sceneTicket = LocalSceneTicket.current
    val (resolvedW, resolvedH) = resolveWallTileDp(item)
    val widthPx = resolvedW?.let { with(density) { it.dp.roundToPx() } }
    val heightPx = resolvedH?.let { with(density) { it.dp.roundToPx() } }
    val request =
        remember(item.imageUrl, widthPx, heightPx, sceneTicket, context) {
            buildWallImageRequest(context, item.imageUrl, widthPx, heightPx, sceneTicket)
        }
    val painter = rememberAsyncImagePainter(model = request)
    val tileModifier = buildWallTileModifier(item, resolvedW, resolvedH, uriHandler)
    Image(
        painter = painter,
        contentDescription = item.alt.ifBlank { null },
        modifier = tileModifier,
        contentScale = if (item.isAvatarHost) ContentScale.Crop else ContentScale.Fit,
    )
}

private fun resolveWallTileDp(item: MarkdownWallItem): Pair<Int?, Int?> {
    val widthDp = item.widthDp ?: if (item.isAvatarHost) DEFAULT_AVATAR_DP else null
    val heightDp =
        item.heightDp ?: when {
            item.isAvatarHost -> DEFAULT_AVATAR_DP
            item.isBadgeLike -> DEFAULT_BADGE_HEIGHT_DP
            else -> null
        }
    return widthDp to heightDp
}

private fun buildWallImageRequest(
    context: coil3.PlatformContext,
    imageUrl: String,
    widthPx: Int?,
    heightPx: Int?,
    sceneTicket: zed.rainxch.core.domain.scheduling.SceneTicket?,
): ImageRequest =
    ImageRequest
        .Builder(context)
        .data(imageUrl)
        .httpHeaders(MarkdownImageTransformer.buildMarkdownImageHeaders(sceneTicket))
        .apply {
            if (widthPx != null && heightPx != null) {
                size(widthPx, heightPx)
            } else {
                size(Size.ORIGINAL)
            }
        }.crossfade(false)
        .memoryCacheKey(imageUrl)
        .diskCacheKey(imageUrl)
        .memoryCachePolicy(CachePolicy.ENABLED)
        .diskCachePolicy(CachePolicy.ENABLED)
        .build()

private fun buildWallTileModifier(
    item: MarkdownWallItem,
    resolvedW: Int?,
    resolvedH: Int?,
    uriHandler: UriHandler,
): Modifier {
    val baseModifier =
        when {
            resolvedW != null && resolvedH != null -> {
                Modifier.size(resolvedW.dp, resolvedH.dp).let { mod ->
                    if (item.isAvatarHost) mod.clip(RoundedCornerShape(AVATAR_CORNER_DP.dp)) else mod
                }
            }

            resolvedW != null -> {
                Modifier.width(resolvedW.dp).heightIn(max = IMAGE_WALL_MAX_WIDTH_DP.dp)
            }

            resolvedH != null -> {
                Modifier.height(resolvedH.dp).widthIn(max = BADGE_WALL_MAX_WIDTH_DP.dp)
            }

            else -> {
                Modifier.heightIn(max = DEFAULT_BADGE_HEIGHT_DP.dp).widthIn(max = BADGE_WALL_MAX_WIDTH_DP.dp)
            }
        }
    return if (item.href != null) {
        baseModifier.clickable { openWallLinkSafely(uriHandler, item.href) }
    } else {
        baseModifier
    }
}

@Suppress("TooGenericExceptionCaught")
private fun openWallLinkSafely(
    uriHandler: UriHandler,
    href: String,
) {
    try {
        uriHandler.openUri(href)
    } catch (_: Exception) {
        return
    }
}

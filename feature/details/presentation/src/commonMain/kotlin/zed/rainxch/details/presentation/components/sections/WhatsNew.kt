package zed.rainxch.details.presentation.components.sections

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.mikepenz.markdown.compose.Markdown
import com.mikepenz.markdown.compose.components.MarkdownComponents
import com.mikepenz.markdown.model.ImageTransformer
import com.mikepenz.markdown.model.MarkdownColors
import com.mikepenz.markdown.model.MarkdownTypography
import com.mikepenz.markdown.model.rememberMarkdownState
import kotlinx.collections.immutable.ImmutableList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.parser.CancellationToken
import org.intellij.markdown.parser.MarkdownParser
import org.jetbrains.compose.resources.stringResource
import zed.rainxch.core.domain.model.account.github.GithubRelease
import zed.rainxch.core.domain.utils.applyThemeAwareImages
import zed.rainxch.core.presentation.components.icon.KomiIcon
import zed.rainxch.core.presentation.components.markdown.MarkdownImageTransformer
import zed.rainxch.core.presentation.components.markdown.MarkdownImageWall
import zed.rainxch.core.presentation.components.markdown.MarkdownRenderBlock
import zed.rainxch.core.presentation.components.markdown.githubStoreMarkdownComponents
import zed.rainxch.core.presentation.components.markdown.rememberMarkdownColors
import zed.rainxch.core.presentation.components.markdown.rememberMarkdownTypography
import zed.rainxch.core.presentation.components.markdown.splitMarkdownIntoRenderBlocks
import zed.rainxch.core.presentation.components.progress.KomiCircularProgress
import zed.rainxch.core.presentation.components.text.KomiText
import zed.rainxch.core.presentation.components.text.KomiTextRole
import zed.rainxch.core.presentation.locals.LocalPersonality
import zed.rainxch.core.presentation.utils.formatIsoDateOrRaw
import zed.rainxch.githubstore.core.presentation.res.Res
import zed.rainxch.githubstore.core.presentation.res.no_release_notes
import zed.rainxch.githubstore.core.presentation.res.read_more
import zed.rainxch.githubstore.core.presentation.res.show_less
import zed.rainxch.githubstore.core.presentation.res.whats_new
import kotlin.math.abs

fun LazyListScope.whatsNew(
    release: GithubRelease,
    isExpanded: Boolean,
    onToggleExpanded: () -> Unit,
    collapsedHeight: Dp,
    measuredHeightPx: Float?,
    onMeasured: (Float) -> Unit,
    onReadMore: (() -> Unit)? = null,
) {
    item {
        val colors = LocalPersonality.current.colors
        Spacer(Modifier.height(20.dp))

        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(bottom = 6.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            KomiText(
                text = stringResource(Res.string.whats_new),
                role = KomiTextRole.SectionTitle,
                color = colors.onBackground,
            )
        }

        Spacer(Modifier.height(10.dp))

        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .background(
                        color = colors.surface,
                        shape = RoundedCornerShape(LocalPersonality.current.shape.corner),
                    ).padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            KomiText(
                text = release.tagName,
                role = KomiTextRole.CardTitle,
                color = colors.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            KomiText(
                text = formatIsoDateOrRaw(release.publishedAt),
                role = KomiTextRole.Caption,
                color = colors.onSurfaceVariant,
                maxLines = 1,
            )
        }
    }

    item(key = "whats_new_markdown") {
        Spacer(Modifier.height(12.dp))

        ExpandableMarkdownContent(
            release = release,
            collapsedHeight = collapsedHeight,
            isExpanded = isExpanded,
            onToggleExpanded = onReadMore ?: onToggleExpanded,
            measuredHeightPx = measuredHeightPx,
            onMeasured = onMeasured,
        )
    }
}

@Composable
private fun ExpandableMarkdownContent(
    release: GithubRelease,
    collapsedHeight: Dp,
    isExpanded: Boolean,
    onToggleExpanded: () -> Unit,
    measuredHeightPx: Float?,
    onMeasured: (Float) -> Unit,
) {
    val raw = release.description ?: stringResource(Res.string.no_release_notes)
    val isDark = LocalPersonality.current.colors.isDark

    var renderBlocks by remember(raw, isDark) { mutableStateOf<ImmutableList<MarkdownRenderBlock>?>(null) }
    LaunchedEffect(raw, isDark) {
        renderBlocks =
            withContext(Dispatchers.Default) {
                val themed = applyThemeAwareImages(raw, isDark)
                splitMarkdownIntoRenderBlocks(themed)
            }
    }

    val density = LocalDensity.current
    val colors = rememberMarkdownColors()
    val typography = rememberMarkdownTypography()
    val flavour = remember { GFMFlavourDescriptor() }
    val parser = remember(flavour) { MarkdownParser(flavour, cancellationToken = CancellationToken.NonCancellable) }
    val imageTransformer = remember { MarkdownImageTransformer() }
    val components = remember(isDark, imageTransformer) { githubStoreMarkdownComponents(imageTransformer, isDark) }
    val personalityColors = LocalPersonality.current.colors
    val shape = LocalPersonality.current.shape
    val cardColor = personalityColors.background

    val collapsedHeightPx = with(density) { collapsedHeight.toPx() }
    val effectiveHeight = measuredHeightPx ?: 0f
    val needsExpansion = effectiveHeight > collapsedHeightPx && collapsedHeightPx > 0f
    val measuredDp = measuredHeightPx?.let { with(density) { it.toDp() } }

    val bringIntoViewRequester = remember { BringIntoViewRequester() }
    LaunchedEffect(isExpanded) {
        if (isExpanded) {
            bringIntoViewRequester.bringIntoView()
        }
    }

    Column(modifier = Modifier.bringIntoViewRequester(bringIntoViewRequester)) {
        Box {
            Box(
                modifier =
                    when {
                        !isExpanded && needsExpansion -> {
                            Modifier.height(collapsedHeight).clipToBounds()
                        }

                        isExpanded && measuredDp != null -> {
                            Modifier.heightIn(min = measuredDp)
                        }

                        else -> {
                            Modifier
                        }
                    },
            ) {
                CollapsibleReleaseMarkdown(
                    blocks = renderBlocks,
                    collapsedHeight = collapsedHeight,
                    colors = colors,
                    typography = typography,
                    components = components,
                    flavour = flavour,
                    parser = parser,
                    imageTransformer = imageTransformer,
                    onMeasured = onMeasured,
                    effectiveHeight = effectiveHeight,
                    collapsedHeightPx = collapsedHeightPx,
                    rawKey = raw,
                )
            }

            if (!isExpanded && needsExpansion) {
                Box(
                    modifier =
                        Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .height(140.dp)
                            .background(
                                Brush.verticalGradient(
                                    colorStops =
                                        arrayOf(
                                            0f to cardColor.copy(alpha = 0f),
                                            0.35f to cardColor.copy(alpha = 0.10f),
                                            0.6f to cardColor.copy(alpha = 0.35f),
                                            0.8f to cardColor.copy(alpha = 0.7f),
                                            1f to cardColor,
                                        ),
                                ),
                            ),
                )
            }
        }

        if (needsExpansion) {
            Spacer(Modifier.height(12.dp))
            Row(
                modifier =
                    Modifier
                        .align(Alignment.CenterHorizontally)
                        .clip(RoundedCornerShape(shape.cornerSmall))
                        .background(personalityColors.onSurface)
                        .clickable(onClick = onToggleExpanded)
                        .padding(horizontal = 22.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                KomiText(
                    text =
                        if (isExpanded) {
                            stringResource(Res.string.show_less)
                        } else {
                            stringResource(Res.string.read_more)
                        },
                    role = KomiTextRole.CardTitle,
                    color = personalityColors.surface,
                )
                if (!isExpanded) {
                    KomiIcon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                        contentDescription = null,
                        tint = personalityColors.surface,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
    }
}

@Suppress("LongParameterList")
@Composable
private fun CollapsibleReleaseMarkdown(
    blocks: ImmutableList<MarkdownRenderBlock>?,
    collapsedHeight: Dp,
    colors: MarkdownColors,
    typography: MarkdownTypography,
    components: MarkdownComponents,
    flavour: GFMFlavourDescriptor,
    parser: MarkdownParser,
    imageTransformer: ImageTransformer,
    onMeasured: (Float) -> Unit,
    effectiveHeight: Float,
    collapsedHeightPx: Float,
    rawKey: String,
) {
    if (blocks == null) {
        Box(
            modifier = Modifier.fillMaxWidth().height(collapsedHeight.takeIf { it > 0.dp } ?: 120.dp),
            contentAlignment = Alignment.Center,
        ) {
            KomiCircularProgress(modifier = Modifier.size(28.dp))
        }
        return
    }

    var lastReportedPx by remember(rawKey) { mutableFloatStateOf(0f) }
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .onSizeChanged { size ->
                    val measured = size.height.toFloat()
                    val decisive = effectiveHeight > collapsedHeightPx
                    if (decisive || abs(measured - lastReportedPx) < 1f) return@onSizeChanged
                    lastReportedPx = measured
                    if (measured > effectiveHeight) onMeasured(measured)
                },
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        blocks.forEachIndexed { index, block ->
            androidx.compose.runtime.key(rawKey, index) {
                when (block) {
                    is MarkdownRenderBlock.ImageWall -> {
                        MarkdownImageWall(items = block.items, modifier = Modifier.fillMaxWidth())
                    }

                    is MarkdownRenderBlock.MarkdownText -> {
                        val markdownState =
                            rememberMarkdownState(
                                content = block.content,
                                flavour = flavour,
                                parser = parser,
                                retainState = true,
                            )
                        Markdown(
                            markdownState = markdownState,
                            colors = colors,
                            typography = typography,
                            imageTransformer = imageTransformer,
                            components = components,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
    }
}

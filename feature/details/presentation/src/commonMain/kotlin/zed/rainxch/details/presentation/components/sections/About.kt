package zed.rainxch.details.presentation.components.sections

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.mikepenz.markdown.compose.Markdown
import com.mikepenz.markdown.model.rememberMarkdownState
import kotlinx.collections.immutable.ImmutableList
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.parser.CancellationToken
import org.intellij.markdown.parser.MarkdownParser
import org.jetbrains.compose.resources.stringResource
import zed.rainxch.core.presentation.components.buttons.KomiButton
import zed.rainxch.core.presentation.components.buttons.KomiButtonSize
import zed.rainxch.core.presentation.components.buttons.KomiButtonVariant
import zed.rainxch.core.presentation.components.markdown.MarkdownImageTransformer
import zed.rainxch.core.presentation.components.markdown.MarkdownImageWall
import zed.rainxch.core.presentation.components.markdown.MarkdownRenderBlock
import zed.rainxch.core.presentation.components.markdown.githubStoreMarkdownComponents
import zed.rainxch.core.presentation.components.markdown.rememberMarkdownColors
import zed.rainxch.core.presentation.components.markdown.rememberMarkdownTypography
import zed.rainxch.core.presentation.components.progress.KomiCircularProgress
import zed.rainxch.core.presentation.components.text.KomiText
import zed.rainxch.core.presentation.components.text.KomiTextRole
import zed.rainxch.core.presentation.icons.outlined.Translate
import zed.rainxch.core.presentation.locals.LocalPersonality
import zed.rainxch.details.presentation.utils.ProvideLanguageLinkInterceptor
import zed.rainxch.githubstore.core.presentation.res.Res
import zed.rainxch.githubstore.core.presentation.res.about_this_app
import zed.rainxch.githubstore.core.presentation.res.translation_card_title

fun LazyListScope.about(
    readmeBlocks: ImmutableList<MarkdownRenderBlock>?,
    readmeLanguage: String?,
    readmeKey: String = "",
    targetLanguageCode: String = "en",
    onTranslateLanguage: ((String) -> Unit)? = null,
    onOpenInternalMarkdown: ((String) -> Unit)? = null,
) {
    item(key = "about_header") {
        Spacer(Modifier.height(20.dp))
        AboutHeader(
            readmeLanguage = readmeLanguage,
            showTranslateButton = onTranslateLanguage != null && !readmeBlocks.isNullOrEmpty(),
            onTranslateClick = { onTranslateLanguage?.invoke(targetLanguageCode) },
        )
        Spacer(Modifier.height(8.dp))
    }

    if (readmeBlocks == null) {
        item(key = "about_markdown_loading") {
            Box(
                modifier = Modifier.fillMaxWidth().height(120.dp),
                contentAlignment = Alignment.Center,
            ) {
                KomiCircularProgress(modifier = Modifier.size(28.dp))
            }
        }
        return
    }

    val keyPrefix = readmeKey.hashCode()
    itemsIndexed(
        items = readmeBlocks,
        key = { index, _ -> "about_block_${keyPrefix}_$index" },
    ) { _, block ->
        AboutMarkdownBlockItem(
            block = block,
            onTranslateLanguage = onTranslateLanguage,
            onOpenInternalMarkdown = onOpenInternalMarkdown,
        )
    }
}

@Composable
private fun AboutMarkdownBlockItem(
    block: MarkdownRenderBlock,
    onTranslateLanguage: ((String) -> Unit)?,
    onOpenInternalMarkdown: ((String) -> Unit)?,
) {
    val personalityColors = LocalPersonality.current.colors
    CompositionLocalProvider(LocalContentColor provides personalityColors.onBackground) {
        if (onTranslateLanguage != null) {
            ProvideLanguageLinkInterceptor(
                onTranslate = onTranslateLanguage,
                onOpenInternalMarkdown = onOpenInternalMarkdown,
            ) {
                RenderAboutBlock(block)
            }
        } else {
            RenderAboutBlock(block)
        }
    }
}

@Composable
private fun RenderAboutBlock(block: MarkdownRenderBlock) {
    when (block) {
        is MarkdownRenderBlock.ImageWall -> {
            MarkdownImageWall(
                items = block.items,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        is MarkdownRenderBlock.MarkdownText -> {
            val isDark = LocalPersonality.current.colors.isDark
            val imageTransformer = remember { MarkdownImageTransformer() }
            val colors = rememberMarkdownColors()
            val typography = rememberMarkdownTypography()
            val flavour = remember { GFMFlavourDescriptor() }
            val parser = remember(flavour) { MarkdownParser(flavour, cancellationToken = CancellationToken.NonCancellable) }
            val components = remember(isDark, imageTransformer) { githubStoreMarkdownComponents(imageTransformer, isDark) }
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

@Composable
private fun AboutHeader(
    readmeLanguage: String?,
    showTranslateButton: Boolean,
    onTranslateClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPersonality.current.colors
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        FlowRow(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            KomiText(
                text = stringResource(Res.string.about_this_app),
                role = KomiTextRole.SectionTitle,
                color = colors.onBackground,
            )
            readmeLanguage?.let {
                KomiText(
                    text = it,
                    role = KomiTextRole.Caption,
                    color = colors.outline,
                )
            }
        }
        if (showTranslateButton) {
            KomiButton(
                onClick = onTranslateClick,
                label = stringResource(Res.string.translation_card_title),
                variant = KomiButtonVariant.Tonal,
                size = KomiButtonSize.Sm,
                leadingIcon = Icons.Outlined.Translate,
            )
        }
    }
}

package zed.rainxch.core.presentation.components.markdown

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.mikepenz.markdown.compose.LocalMarkdownA11yLabels
import com.mikepenz.markdown.compose.components.MarkdownComponents
import com.mikepenz.markdown.compose.components.markdownComponents
import com.mikepenz.markdown.compose.elements.MarkdownAlert
import com.mikepenz.markdown.compose.elements.MarkdownBlockQuote
import com.mikepenz.markdown.compose.elements.MarkdownInlineImage
import com.mikepenz.markdown.model.ImageTransformer
import com.mikepenz.markdown.model.MarkdownAlertType
import com.mikepenz.markdown.utils.findAlertType
import com.mikepenz.markdown.utils.getUnescapedTextInNode
import org.intellij.markdown.IElementType
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.ASTNode
import org.jetbrains.compose.resources.stringResource
import zed.rainxch.core.presentation.components.text.KomiText
import zed.rainxch.core.presentation.components.text.KomiTextRole
import zed.rainxch.core.presentation.icons.outlined.Description
import zed.rainxch.core.presentation.icons.outlined.OpenInBrowser
import zed.rainxch.core.presentation.locals.LocalPersonality
import zed.rainxch.githubstore.core.presentation.res.Res
import zed.rainxch.githubstore.core.presentation.res.cd_markdown_code_block
import zed.rainxch.githubstore.core.presentation.res.cd_markdown_quote
import zed.rainxch.githubstore.core.presentation.res.markdown_alert_caution
import zed.rainxch.githubstore.core.presentation.res.markdown_alert_important
import zed.rainxch.githubstore.core.presentation.res.markdown_alert_note
import zed.rainxch.githubstore.core.presentation.res.markdown_alert_tip
import zed.rainxch.githubstore.core.presentation.res.markdown_alert_warning
import zed.rainxch.githubstore.core.presentation.res.markdown_oversized_image_action
import zed.rainxch.githubstore.core.presentation.res.markdown_oversized_image_open_link
import zed.rainxch.githubstore.core.presentation.res.markdown_oversized_image_title
import zed.rainxch.githubstore.core.presentation.res.markdown_oversized_image_title_with_size
import kotlin.math.roundToInt

private const val BYTES_PER_MEBIBYTE = 1024.0 * 1024.0
private const val TENTHS_FACTOR = 10.0
private const val TENTHS_DIVISOR = 10

fun githubStoreMarkdownComponents(
    imageTransformer: ImageTransformer,
    isDark: Boolean,
): MarkdownComponents =
    markdownComponents(
        alert = { model ->
            val type = model.node.findAlertType(model.content) ?: MarkdownAlertType.NOTE
            ProvideMarkdownLabels {
                MarkdownAlert(
                    content = model.content,
                    node = model.node,
                    type = type,
                    title = alertTitle(type),
                    style = model.typography.alertTitle,
                )
            }
        },
        blockQuote = { model ->
            ProvideMarkdownLabels {
                MarkdownBlockQuote(model.content, model.node, model.typography.quote)
            }
        },
        codeBlock = { model ->
            SyntaxHighlightedCode(model = model, isDark = isDark)
        },
        codeFence = { model ->
            val lang =
                model.node.children
                    .firstOrNull { it.type == MarkdownTokenTypes.FENCE_LANG }
                    ?.let { model.content.substring(it.startOffset, it.endOffset).trim() }
                    .orEmpty()
            val detailsSummary = infoStringForDetails(lang)
            if (detailsSummary != null) {
                ExpandableDetails(
                    model = model,
                    encodedSummary = detailsSummary,
                    imageTransformer = imageTransformer,
                )
            } else {
                SyntaxHighlightedCode(model = model, isDark = isDark)
            }
        },
        image = { model -> LinkAwareMarkdownImage(model.content, model.node, imageTransformer) },
        inlineImage = { model -> InlineMarkdownImage(model.content, model.node) },
    )

@Composable
private fun ProvideMarkdownLabels(content: @Composable () -> Unit) {
    val labels =
        LocalMarkdownA11yLabels.current.copy(
            blockquote = stringResource(Res.string.cd_markdown_quote),
            codeBlock = stringResource(Res.string.cd_markdown_code_block),
            alert = { title -> title },
        )
    CompositionLocalProvider(LocalMarkdownA11yLabels provides labels, content = content)
}

@Composable
private fun alertTitle(type: MarkdownAlertType): String =
    stringResource(
        when (type) {
            MarkdownAlertType.NOTE -> Res.string.markdown_alert_note
            MarkdownAlertType.TIP -> Res.string.markdown_alert_tip
            MarkdownAlertType.IMPORTANT -> Res.string.markdown_alert_important
            MarkdownAlertType.WARNING -> Res.string.markdown_alert_warning
            MarkdownAlertType.CAUTION -> Res.string.markdown_alert_caution
        },
    )

@Composable
private fun InlineMarkdownImage(
    link: String,
    node: ASTNode,
) {
    val cleanUrl = remember(link) { MarkdownImageTransformer.parseMarkdownImageUrl(link)?.cleanUrl }
    val knownOversizedUrls by OversizedMarkdownImageRegistry.knownOversizedUrls.collectAsState()
    val approvedUrls by OversizedMarkdownImageRegistry.approvedUrls.collectAsState()

    if (cleanUrl != null && cleanUrl in knownOversizedUrls && cleanUrl !in approvedUrls) {
        Box(
            modifier =
                Modifier
                    .fillMaxSize()
                    .clickable(role = Role.Button) { OversizedMarkdownImageRegistry.approve(cleanUrl) },
            contentAlignment = Alignment.Center,
        ) {
            KomiText(
                text = stringResource(Res.string.markdown_oversized_image_action),
                role = KomiTextRole.LabelSmall,
                color = LocalPersonality.current.colors.primary,
                maxLines = 1,
            )
        }
    } else {
        MarkdownInlineImage(link, node)
    }
}

@Composable
private fun LinkAwareMarkdownImage(
    content: String,
    node: ASTNode,
    imageTransformer: ImageTransformer,
) {
    val imageSrc =
        findChildRecursive(node, MarkdownElementTypes.LINK_DESTINATION)
            ?.getUnescapedTextInNode(content)
            ?: return
    val outerHref = findEnclosingLinkDestination(node, content)
    val parsed = remember(imageSrc) { MarkdownImageTransformer.parseMarkdownImageUrl(imageSrc) }
    val cleanUrl = parsed?.cleanUrl
    val knownOversizedUrls by OversizedMarkdownImageRegistry.knownOversizedUrls.collectAsState()
    val approvedUrls by OversizedMarkdownImageRegistry.approvedUrls.collectAsState()
    val observedBytes by OversizedMarkdownImageRegistry.observedBytes.collectAsState()

    if (cleanUrl != null && cleanUrl in knownOversizedUrls && cleanUrl !in approvedUrls) {
        OversizedMarkdownImageTile(
            bytesObserved = observedBytes[cleanUrl],
            outerHref = outerHref,
            onLoadImage = { OversizedMarkdownImageRegistry.approve(cleanUrl) },
        )
    } else {
        val imageData = imageTransformer.transform(imageSrc) ?: return
        val blockModifier = imageData.modifier
        if (outerHref != null) {
            val uriHandler = LocalUriHandler.current
            Image(
                painter = imageData.painter,
                contentDescription = imageData.contentDescription,
                modifier =
                    blockModifier.clickable {
                        val _ = runCatching { uriHandler.openUri(outerHref) }
                    },
                alignment = imageData.alignment,
                contentScale = imageData.contentScale,
                alpha = imageData.alpha,
                colorFilter = imageData.colorFilter,
            )
        } else {
            Image(
                painter = imageData.painter,
                contentDescription = imageData.contentDescription,
                modifier = blockModifier,
                alignment = imageData.alignment,
                contentScale = imageData.contentScale,
                alpha = imageData.alpha,
                colorFilter = imageData.colorFilter,
            )
        }
    }
}

@Composable
private fun OversizedMarkdownImageTile(
    bytesObserved: Long?,
    outerHref: String?,
    onLoadImage: () -> Unit,
) {
    val uriHandler = LocalUriHandler.current
    val title =
        if (bytesObserved != null && bytesObserved > 0L) {
            stringResource(Res.string.markdown_oversized_image_title_with_size, formatImageMegabytes(bytesObserved))
        } else {
            stringResource(Res.string.markdown_oversized_image_title)
        }
    Surface(
        onClick = onLoadImage,
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(
                imageVector = Icons.Outlined.Description,
                contentDescription = null,
                modifier = Modifier.size(24.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = stringResource(Res.string.markdown_oversized_image_action),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            if (outerHref != null) {
                IconButton(
                    onClick = { val _ = runCatching { uriHandler.openUri(outerHref) } },
                ) {
                    Icon(
                        imageVector = Icons.Outlined.OpenInBrowser,
                        contentDescription = stringResource(Res.string.markdown_oversized_image_open_link),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

internal fun formatImageMegabytes(bytes: Long): String {
    val tenths = ((bytes / BYTES_PER_MEBIBYTE) * TENTHS_FACTOR).roundToInt()
    val whole = tenths / TENTHS_DIVISOR
    val frac = tenths % TENTHS_DIVISOR
    return "$whole.$frac MB"
}

private fun findChildRecursive(
    node: ASTNode,
    type: IElementType,
): ASTNode? {
    for (child in node.children) {
        if (child.type == type) return child
        val nested = findChildRecursive(child, type)
        if (nested != null) return nested
    }
    return null
}

private fun findEnclosingLinkDestination(
    imageNode: ASTNode,
    content: String,
): String? {
    var cursor: ASTNode? = imageNode.parent

    var depth = 0
    while (cursor != null && depth < 4) {
        if (cursor.type == MarkdownElementTypes.INLINE_LINK) {
            val destNode =
                cursor.children.firstOrNull {
                    it.type == MarkdownElementTypes.LINK_DESTINATION
                } ?: return null
            return destNode.getUnescapedTextInNode(content)
        }
        cursor = cursor.parent
        depth++
    }
    return null
}

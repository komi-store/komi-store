package zed.rainxch.core.presentation.components.markdown

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import com.mikepenz.markdown.compose.LocalMarkdownA11yLabels
import com.mikepenz.markdown.compose.components.MarkdownComponents
import com.mikepenz.markdown.compose.components.markdownComponents
import com.mikepenz.markdown.compose.elements.MarkdownAlert
import com.mikepenz.markdown.compose.elements.MarkdownBlockQuote
import com.mikepenz.markdown.compose.elements.MarkdownCodeBlock
import com.mikepenz.markdown.model.ImageTransformer
import com.mikepenz.markdown.model.MarkdownAlertType
import com.mikepenz.markdown.utils.findAlertType
import com.mikepenz.markdown.utils.getUnescapedTextInNode
import org.intellij.markdown.IElementType
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.ASTNode
import org.jetbrains.compose.resources.stringResource
import zed.rainxch.githubstore.core.presentation.res.*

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
            ProvideMarkdownLabels {
                MarkdownCodeBlock(model.content, model.node, model.typography.code)
            }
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
                SyntaxHighlightedCode(model, isDark)
            }
        },
        image = { model -> LinkAwareMarkdownImage(model.content, model.node, imageTransformer) },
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
    val imageData = imageTransformer.transform(imageSrc) ?: return

    val blockModifier = Modifier.fillMaxWidth()

    if (outerHref != null) {
        val uriHandler = LocalUriHandler.current
        Image(
            painter = imageData.painter,
            contentDescription = imageData.contentDescription,
            modifier =
                blockModifier.clickable {
                    runCatching { uriHandler.openUri(outerHref) }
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

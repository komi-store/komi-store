package zed.rainxch.core.presentation.components.markdown

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import com.mikepenz.markdown.compose.components.MarkdownComponents
import com.mikepenz.markdown.compose.components.markdownComponents
import com.mikepenz.markdown.compose.elements.MarkdownHighlightedCodeBlock
import com.mikepenz.markdown.compose.elements.MarkdownHighlightedCodeFence
import com.mikepenz.markdown.model.ImageTransformer
import com.mikepenz.markdown.utils.getUnescapedTextInNode
import dev.snipme.highlights.Highlights
import dev.snipme.highlights.model.SyntaxThemes
import org.intellij.markdown.IElementType
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.ASTNode

fun githubStoreMarkdownComponents(
    imageTransformer: ImageTransformer,
    isDark: Boolean,
): MarkdownComponents =
    markdownComponents(
        codeBlock = { model ->
            val highlights = remember(isDark) { Highlights.Builder().theme(SyntaxThemes.default(darkMode = isDark)) }
            MarkdownHighlightedCodeBlock(
                content = model.content,
                node = model.node,
                style = model.typography.code,
                highlightsBuilder = highlights,
            )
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
                val highlights = remember(isDark) { Highlights.Builder().theme(SyntaxThemes.default(darkMode = isDark)) }
                MarkdownHighlightedCodeFence(
                    content = model.content,
                    node = model.node,
                    style = model.typography.code,
                    highlightsBuilder = highlights,
                )
            }
        },
        image = { model -> LinkAwareMarkdownImage(model.content, model.node, imageTransformer) },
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

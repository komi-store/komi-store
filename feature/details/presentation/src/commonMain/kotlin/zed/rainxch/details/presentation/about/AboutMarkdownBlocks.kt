package zed.rainxch.details.presentation.about

import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.parser.CancellationToken
import org.intellij.markdown.parser.MarkdownParser

// Splits markdown into top-level GFM AST blocks so LazyColumn only composes on-screen blocks.
internal fun splitMarkdownIntoBlocks(markdown: String): List<String> {
    if (markdown.isBlank()) return emptyList()
    val flavour = GFMFlavourDescriptor()
    // Typed as CharSequence: the String overload is deprecated.
    val text: CharSequence = markdown
    val parsedTree =
        MarkdownParser(flavour, cancellationToken = CancellationToken.NonCancellable)
            .buildMarkdownTreeFromString(text)
    return parsedTree.children
        .map { node -> markdown.substring(node.startOffset, node.endOffset) }
        .filter { it.isNotBlank() }
}

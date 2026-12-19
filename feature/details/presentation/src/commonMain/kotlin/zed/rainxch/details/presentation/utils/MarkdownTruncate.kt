package zed.rainxch.details.presentation.utils

fun truncateMarkdownPreview(
    content: String,
    maxChars: Int,
): String {
    if (content.length <= maxChars) return content
    val window = content.substring(0, maxChars)

    val searchFrom = (maxChars * 0.75).toInt().coerceAtLeast(0)
    val paragraphBreak = window.lastIndexOf("\n\n", maxChars).takeIf { it >= searchFrom }
    if (paragraphBreak != null && paragraphBreak > 0) {
        return window.substring(0, paragraphBreak).trimEnd() + "\n"
    }
    val newline = window.lastIndexOf('\n', maxChars).takeIf { it >= searchFrom }
    if (newline != null && newline > 0) {
        return window.substring(0, newline).trimEnd() + "\n"
    }
    return window.trimEnd() + "…"
}

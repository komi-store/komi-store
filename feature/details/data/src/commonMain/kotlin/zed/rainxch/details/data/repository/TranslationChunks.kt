package zed.rainxch.details.data.repository

internal fun chunkText(
    text: String,
    maxChunkSize: Int,
): List<Pair<String, String>> {
    require(maxChunkSize >= 2)
    val chunks = mutableListOf<Pair<String, String>>()
    var start = 0
    while (text.length - start > maxChunkSize) {
        val window = text.substring(start, start + maxChunkSize)
        val paragraph = maxOf(window.lastIndexOf("\n\n"), window.lastIndexOf("\r\n\r\n"))
        val newline = if (paragraph > 0) paragraph else window.lastIndexOf('\n')
        val cut = if (newline > 0 && window[newline - 1] == '\r') newline - 1 else newline
        val end = start + if (cut > 0) cut else safeCut(window, text, start)
        var next = end
        while (next < text.length && (text[next] == '\n' || text[next] == '\r')) next++
        chunks += text.substring(start, end) to text.substring(end, next)
        start = next
    }
    if (start < text.length) chunks += text.substring(start) to ""
    return chunks
}

private fun safeCut(
    window: String,
    text: String,
    start: Int,
): Int {
    // A provider must receive a whole placeholder to preserve a protected URL or code block.
    val open = window.lastIndexOf('⟦')
    return when {
        open > 0 && text.startsWith("⟦TR_", start + open) && window.indexOf('⟧', open) < 0 -> open
        window.last().isHighSurrogate() || window.last() == '\r' -> window.length - 1
        else -> window.length
    }
}

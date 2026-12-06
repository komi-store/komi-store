package zed.rainxch.core.domain.diagnostics

object DiagnosticLogRing {
    private const val UTF8_CONTINUATION_MASK = 0xC0
    private const val UTF8_CONTINUATION_PREFIX = 0x80
    private val SEVERITY = Regex("\"severity\":\"(DEBUG|INFO|WARN|ERROR)\"")

    fun trimOldest(
        content: String,
        maxBytes: Int,
        targetBytes: Int = maxBytes,
    ): String {
        require(maxBytes > 0) { "maxBytes must be positive" }
        val target = targetBytes.coerceIn(1, maxBytes)
        if (content.encodeToByteArray().size <= maxBytes) return content

        val lines = content.split('\n')
        val kept = ArrayDeque<String>()
        var usedBytes = 0
        for (index in lines.indices.reversed()) {
            val line = lines[index]
            val lineBytes = line.encodeToByteArray().size + 1
            if (usedBytes + lineBytes > target) break
            kept.addFirst(line)
            usedBytes += lineBytes
        }
        return if (kept.isEmpty()) {
            content.takeLastUtf8Bytes(target)
        } else {
            kept.joinToString("\n")
        }
    }

    // The shared file keeps every severity, so eviction prefers the lowest severity before
    // reaching ERROR. Within one severity the oldest line goes first.
    fun trimBySeverity(
        content: String,
        maxBytes: Int,
        targetBytes: Int = maxBytes,
    ): String {
        require(maxBytes > 0) { "maxBytes must be positive" }
        val target = targetBytes.coerceIn(1, maxBytes)
        if (content.encodeToByteArray().size <= maxBytes) return content

        val retained =
            content
                .split('\n')
                .map { line ->
                    Line(
                        text = line,
                        bytes = line.encodeToByteArray().size + 1,
                        rank = severityRank(line),
                    )
                }.toMutableList()
        var usedBytes = retained.sumOf { it.bytes }
        while (usedBytes > target && retained.isNotEmpty()) {
            val lowest = retained.minOf { it.rank }
            val index = retained.indexOfFirst { it.rank == lowest }
            if (index < 0) break
            usedBytes -= retained.removeAt(index).bytes
        }
        return if (retained.isEmpty()) {
            trimOldest(content, maxBytes, target)
        } else {
            retained.joinToString("\n") { it.text }
        }
    }

    private fun severityRank(line: String): Int =
        SEVERITY
            .find(line)
            ?.groupValues
            ?.get(1)
            ?.let { name -> DiagnosticSeverity.entries.indexOfFirst { it.name == name } }
            ?.takeIf { it >= 0 }
            ?: Int.MAX_VALUE

    private data class Line(
        val text: String,
        val bytes: Int,
        val rank: Int,
    )

    private fun String.takeLastUtf8Bytes(maxBytes: Int): String {
        val bytes = encodeToByteArray()
        if (bytes.size <= maxBytes) return this
        var start = bytes.size - maxBytes
        while (start < bytes.size &&
            (bytes[start].toInt() and UTF8_CONTINUATION_MASK) == UTF8_CONTINUATION_PREFIX
        ) {
            start++
        }
        return bytes.copyOfRange(start, bytes.size).decodeToString()
    }
}

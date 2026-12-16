package zed.rainxch.core.domain.scheduling

data class SourceDisplayPayload(
    val title: String? = null,
    val extractedText: String? = null,
    val attributes: List<Pair<String, String>> = emptyList(),
) {
    companion object {
        const val MAX_TITLE_LENGTH = 512
        const val MAX_TEXT_LENGTH = 8_192
        const val MAX_ATTRIBUTE_LENGTH = 512
        const val MAX_ATTRIBUTES = 64

        fun sanitized(
            title: String? = null,
            extractedText: String? = null,
            attributes: List<Pair<String, String>> = emptyList(),
        ): SourceDisplayPayload =
            SourceDisplayPayload(
                title = title?.let { cleanAndBound(it, MAX_TITLE_LENGTH) },
                extractedText = extractedText?.let { cleanAndBound(it, MAX_TEXT_LENGTH) },
                attributes =
                    attributes
                        .asSequence()
                        .take(MAX_ATTRIBUTES)
                        .map { (k, v) -> cleanAndBound(k, MAX_ATTRIBUTE_LENGTH) to cleanAndBound(v, MAX_ATTRIBUTE_LENGTH) }
                        .filter { (k, _) -> k.isNotEmpty() }
                        .toList(),
            )

        private fun cleanAndBound(
            raw: String,
            maxLength: Int,
        ): String {
            val builder = StringBuilder(minOf(raw.length, maxLength))
            for (ch in raw) {
                if (builder.length >= maxLength) break
                if (isAllowedChar(ch)) {
                    builder.append(ch)
                }
            }
            return builder.toString()
        }

        private fun isAllowedChar(ch: Char): Boolean {
            val code = ch.code
            val isAllowedWhitespace = ch == '\n' || ch == '\t'
            val isAsciiControl = code < ASCII_PRINTABLE_START || code == ASCII_DEL
            val isC1Control = code in C1_CONTROL_START..C1_CONTROL_END
            val isBidiControl = code in BIDI_EMBED_START..BIDI_EMBED_END || code in BIDI_ISOLATE_START..BIDI_ISOLATE_END
            return isAllowedWhitespace || (!isAsciiControl && !isC1Control && !isBidiControl)
        }

        private const val ASCII_PRINTABLE_START = 0x20
        private const val ASCII_DEL = 0x7F
        private const val C1_CONTROL_START = 0x80
        private const val C1_CONTROL_END = 0x9F
        private const val BIDI_EMBED_START = 0x202A
        private const val BIDI_EMBED_END = 0x202E
        private const val BIDI_ISOLATE_START = 0x2066
        private const val BIDI_ISOLATE_END = 0x2069
    }
}

package zed.rainxch.core.domain.model.installation

// Single strict SHA-256 digest normalization and comparison primitive shared across domain and data.
// Any malformed, truncated, or unsupported-algorithm string normalizes to null so corrupt DB rows
// fall back to on-demand reclamation instead of looping forever on false contradictions.
object ArtifactDigest {
    private const val SHA256_PREFIX = "sha256"
    private const val SHA256_HEX_LENGTH = 64

    fun normalize(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        val hex =
            if (trimmed.isEmpty()) {
                null
            } else {
                val colonIndex = trimmed.indexOf(':')
                if (colonIndex >= 0) {
                    val algorithm = trimmed.substring(0, colonIndex).trim()
                    trimmed
                        .substring(colonIndex + 1)
                        .trim()
                        .lowercase()
                        .takeIf { algorithm.equals(SHA256_PREFIX, ignoreCase = true) }
                } else {
                    trimmed.lowercase()
                }
            }
        return hex?.takeIf { it.length == SHA256_HEX_LENGTH && it.all(::isLowerHexDigit) }
    }

    fun canonical(raw: String?): String? = normalize(raw)?.let { "$SHA256_PREFIX:$it" }

    fun matches(
        a: String?,
        b: String?,
    ): Boolean {
        val left = normalize(a)
        val right = normalize(b)
        return left != null && left == right
    }

    fun contradicts(
        a: String?,
        b: String?,
    ): Boolean {
        val left = normalize(a)
        val right = normalize(b)
        return left != null && right != null && left != right
    }

    private fun isLowerHexDigit(ch: Char): Boolean = ch in '0'..'9' || ch in 'a'..'f'
}

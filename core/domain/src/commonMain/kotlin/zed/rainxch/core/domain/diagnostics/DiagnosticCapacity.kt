package zed.rainxch.core.domain.diagnostics

import kotlin.math.max

data class DiagnosticCapacity(
    val mebibytes: Long,
) {
    init {
        require(mebibytes >= MIN_MEBIBYTES) { "capacity must be at least $MIN_MEBIBYTES MiB" }
        require(mebibytes <= MAX_MEBIBYTES) { "capacity is too large" }
    }

    val bytes: Long = mebibytes * BYTES_PER_MEBIBYTE

    fun budget(level: DiagnosticSeverity): Long {
        val unit = bytes / SHARE_UNITS
        return when (level) {
            DiagnosticSeverity.DEBUG -> unit * DEBUG_UNITS
            DiagnosticSeverity.INFO -> unit * INFO_UNITS
            DiagnosticSeverity.WARN -> unit * WARN_UNITS
            DiagnosticSeverity.ERROR -> unit * ERROR_UNITS
        }
    }

    fun displayMiB(): String = mebibytes.toString()

    companion object {
        const val MIN_MEBIBYTES = 4L
        private const val BYTES_PER_MEBIBYTE = 1_048_576L
        private const val MAX_MEBIBYTES = Long.MAX_VALUE / BYTES_PER_MEBIBYTE
        private const val SHARE_UNITS = 16L
        private const val DEBUG_UNITS = 2L
        private const val INFO_UNITS = 4L
        private const val WARN_UNITS = 5L
        private const val ERROR_UNITS = 5L

        val DEFAULT = DiagnosticCapacity(MIN_MEBIBYTES)

        fun parse(text: String): DiagnosticCapacity? {
            val normalized = text.trim()
            if (normalized.isEmpty() || normalized.any { !it.isDigit() }) return null
            return normalized
                .toLongOrNull()
                ?.takeIf { it in MIN_MEBIBYTES..MAX_MEBIBYTES }
                ?.let(::DiagnosticCapacity)
        }

        fun fromMebibytes(value: Long): DiagnosticCapacity? = value.takeIf { it in MIN_MEBIBYTES..MAX_MEBIBYTES }?.let(::DiagnosticCapacity)
    }
}

data class DiagnosticCapacityDraft(
    val text: String,
    val error: String? = null,
) {
    fun normalized(): DiagnosticCapacityDraft =
        copy(
            text = text.trim().trimStart('0').ifEmpty { "0" },
        )

    fun apply(): DiagnosticCapacity? = DiagnosticCapacity.parse(text)

    fun withError(error: String?): DiagnosticCapacityDraft = copy(error = error)
}

fun DiagnosticCapacity.allocatedBytes(): Map<DiagnosticSeverity, Long> = DiagnosticSeverity.entries.associateWith { budget(it) }

fun DiagnosticCapacity.remainingBytes(used: Map<DiagnosticSeverity, Long>): Map<DiagnosticSeverity, Long> =
    DiagnosticSeverity.entries.associateWith { level -> max(0L, budget(level) - (used[level] ?: 0L)) }

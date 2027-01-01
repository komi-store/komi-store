package zed.rainxch.details.data.translation

// Baidu's limit for one request, the smallest of all services.
private const val MAX_BATCH_CHARS = 1_000
private const val MAX_BATCH_TEXTS = 8

private val LineBreaks = Regex("\\s*[\\r\\n\\u2028\\u2029]+\\s*")
private val NumberedLine = Regex("[\\s\\u200E\\u200F]*(\\p{Nd}+)[\\s\\u200E\\u200F]*[.．。、:：)）]\\s*(.*\\S)\\s*")

internal fun fitsInBatch(description: String): Boolean = description.toLine().length <= MAX_BATCH_CHARS

// The first texts of [waiting] that fit into one request. All have one language, because services
// detect it once per request.
internal fun firstBatchOf(waiting: List<String>): List<String> {
    val language = descriptionLanguage(waiting.firstOrNull() ?: return emptyList())
    var room = MAX_BATCH_CHARS
    return waiting
        .filter { descriptionLanguage(it) == language }
        .take(MAX_BATCH_TEXTS)
        .takeWhile { text ->
            room -= text.toLine().length + NUMBER_CHARS
            room >= 0
        }.ifEmpty { waiting.take(1) }
}

internal fun batchRequest(texts: List<String>): String =
    texts.singleOrNull()?.toLine()
        ?: texts.withIndex().joinToString("\n") { (index, text) -> "${index + 1}. ${text.toLine()}" }

// Null when it isn't certain which line belongs to which text. A count alone isn't enough: one
// merged and one split line give the right count with the wrong texts.
internal fun batchAnswer(
    answer: String,
    count: Int,
): List<String>? {
    if (count == 1) return listOf(answer.toLine()).takeIf { it.first().isNotEmpty() }
    val lines = answer.lines().filter { it.isNotBlank() }.map { NumberedLine.matchEntire(it)?.groupValues }
    return lines
        .mapNotNull { it?.get(2) }
        .takeIf { lines.map { it?.get(1)?.toIntOrNull() } == (1..count).toList() }
}

private fun String.toLine(): String = trim().replace(LineBreaks, " ")

// "8. " and the line break.
private const val NUMBER_CHARS = 4

package zed.rainxch.details.data.translation

// A script counts when it has more than one in ten of the letters: product names are often Latin.
private const val MIN_SHARE = 10

private val TraditionalChineseParts = setOf("hant", "tw", "hk", "mo")

// Kana comes before Chinese characters, because Japanese text has both. Latin text counts as
// English. Null means that there is nothing to translate.
internal fun descriptionLanguage(text: String): String? {
    val letters = text.filter(Char::isLetter)
    if (letters.isEmpty()) return null

    fun has(vararg blocks: CharRange) = letters.count { letter -> blocks.any { letter in it } } * MIN_SHARE > letters.length

    return when {
        has('\u3040'..'\u30FF') -> "ja"
        has('\u3400'..'\u4DBF', '\u4E00'..'\u9FFF') -> "zh"
        has('\uAC00'..'\uD7AF') -> "ko"
        has('\u0400'..'\u04FF') -> "ru"
        has('\u0600'..'\u06FF') -> "ar"
        else -> "en"
    }
}

internal fun descriptionTarget(
    picked: String?,
    appLanguage: String?,
    systemTag: String,
): String {
    val chosen = listOf(picked, appLanguage).firstNotNullOfOrNull { tag -> tag?.trim()?.ifEmpty { null } }
    val parts = (chosen ?: systemTag).lowercase().split('-', '_')
    return when {
        parts.first() != "zh" -> chosen ?: parts.first()
        "hans" !in parts && parts.any { it in TraditionalChineseParts } -> "zh-TW"
        else -> "zh-CN"
    }
}

package zed.rainxch.core.presentation.personality.fonts

enum class KomiScript {
    Latin,
    Cyrillic,
    Arabic,
    Devanagari,
    Bengali,
    HanSimplified,
    HanTraditional,
    Japanese,
    Korean,
}

fun komiScriptForLanguageTag(tag: String?): KomiScript {
    val subtags =
        tag
            ?.trim()
            ?.lowercase()
            ?.replace('_', '-')
            ?.split('-')
            ?.filter { it.isNotEmpty() }
            .orEmpty()
    return when (subtags.firstOrNull()) {
        "ru" -> KomiScript.Cyrillic
        "ar" -> KomiScript.Arabic
        "hi" -> KomiScript.Devanagari
        "bn" -> KomiScript.Bengali
        "zh" -> chineseScript(subtags.drop(1))
        "ja" -> KomiScript.Japanese
        "ko" -> KomiScript.Korean
        else -> KomiScript.Latin
    }
}

private fun chineseScript(subtags: List<String>): KomiScript {
    val isTraditional =
        !subtags.contains("hans") &&
            subtags.any { it == "hant" || it == "tw" || it == "hk" || it == "mo" }
    return if (isTraditional) KomiScript.HanTraditional else KomiScript.HanSimplified
}

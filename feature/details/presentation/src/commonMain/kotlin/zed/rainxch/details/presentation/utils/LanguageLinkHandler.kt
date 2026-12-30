package zed.rainxch.details.presentation.utils

import androidx.compose.ui.platform.UriHandler
import zed.rainxch.details.presentation.model.SupportedLanguages

internal class LanguageLinkHandler(
    private val defaultUriHandler: UriHandler,
    private val onTranslate: (String) -> Unit,
    private val onClearTranslation: (() -> Unit)?,
    private val onOpenInternalMarkdown: ((String) -> Unit)?,
) : UriHandler {
    override fun openUri(uri: String) {
        val path = uri.substringBefore('#').substringBefore('?')
        // The author's linked file takes precedence over a language inferred from its name.
        if (onOpenInternalMarkdown != null && markdownFile.matches(path)) {
            onOpenInternalMarkdown.invoke(uri)
            return
        }

        // The viewer can't open files from other forges, so a language link there still translates.
        val shortcut = if ("/src/branch/" in path) path.substringAfterLast('/') else path.removePrefix("./")
        val language = languageShortcut.matchEntire(shortcut)?.let { resolveLanguage(it.groupValues[1]) }
        when {
            shortcut.equals("README.md", ignoreCase = true) && onClearTranslation != null -> onClearTranslation.invoke()
            language != null -> onTranslate(language)
            else -> defaultUriHandler.openUri(uri)
        }
    }

    private fun resolveLanguage(code: String): String? {
        val normalized =
            when (code.lowercase()) {
                "cn" -> "zh-CN"
                "tw" -> "zh-TW"
                "jp" -> "ja"
                "kr" -> "ko"
                "br" -> "pt-BR"
                else -> code
            }
        val languages = SupportedLanguages.all
        return languages.find { it.code.equals(normalized, ignoreCase = true) }?.code
            ?: languages
                .find {
                    it.code.startsWith(normalized, ignoreCase = true) || normalized.startsWith(it.code, ignoreCase = true)
                }?.code
    }

    private companion object {
        val markdownFile =
            Regex(
                """https://(?:github\.com/[^/]+/[^/]+/(?:blob|raw)|raw\.githubusercontent\.com/[^/]+/[^/]+)/[^/]+/.+\.(?:md|markdown)""",
                RegexOption.IGNORE_CASE,
            )
        val languageShortcut = Regex("""README[-._]([a-z]{2}(?:-[a-z]{2})?)\.md""", RegexOption.IGNORE_CASE)
    }
}

package zed.rainxch.core.domain.utils

private val LINKED_THEME_IMAGE_REGEX =
    Regex("""\[!\[([^\]]*)\]\(([^)]*?)#gh-(dark|light)-mode-only([^)]*)\)\]\(([^)]+)\)""")

private val THEME_IMAGE_REGEX =
    Regex("""!\[([^\]]*)\]\(([^)]*?)#gh-(dark|light)-mode-only([^)]*)\)""")

private val HTML_THEME_IMAGE_REGEX =
    Regex(
        """<img(\s[^>]*?)src\s*=\s*(["'])([^"']*?)#gh-(dark|light)-mode-only([^"']*?)\2([^>]*?)>""",
        RegexOption.IGNORE_CASE,
    )

fun applyThemeAwareImages(
    content: String,
    isDark: Boolean,
): String {
    if (content.isEmpty()) return content
    var processed = content

    processed =
        processed.replace(LINKED_THEME_IMAGE_REGEX) { match ->
            val mode = match.groupValues[3]
            if ((isDark && mode == "light") || (!isDark && mode == "dark")) {
                ""
            } else {
                val alt = match.groupValues[1]
                val urlBase = match.groupValues[2]
                val trailing = normalizeTrailingFragment(urlBase, match.groupValues[4])
                val outerHref = match.groupValues[5]
                "[![$alt]($urlBase$trailing)]($outerHref)"
            }
        }

    processed =
        processed.replace(THEME_IMAGE_REGEX) { match ->
            val mode = match.groupValues[3]
            if ((isDark && mode == "light") || (!isDark && mode == "dark")) {
                ""
            } else {
                val alt = match.groupValues[1]
                val urlBase = match.groupValues[2]
                val trailing = normalizeTrailingFragment(urlBase, match.groupValues[4])
                "![$alt]($urlBase$trailing)"
            }
        }

    processed =
        processed.replace(HTML_THEME_IMAGE_REGEX) { match ->
            val mode = match.groupValues[4]
            if ((isDark && mode == "light") || (!isDark && mode == "dark")) {
                ""
            } else {
                val pre = match.groupValues[1]
                val quote = match.groupValues[2]
                val urlBase = match.groupValues[3]
                val trailing = normalizeTrailingFragment(urlBase, match.groupValues[5])
                val post = match.groupValues[6]
                "<img${pre}src=$quote$urlBase$trailing$quote$post>"
            }
        }

    return processed
}

private fun normalizeTrailingFragment(
    urlBase: String,
    trailing: String,
): String =
    if (trailing.startsWith("&") && '#' !in urlBase) {
        "#${trailing.removePrefix("&")}"
    } else {
        trailing
    }

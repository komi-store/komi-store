package zed.rainxch.details.data.utils

fun preprocessMarkdown(
    markdown: String,
    baseUrl: String,
    linkBaseUrl: String = baseUrl,
): String {
    val normalizedBaseUrl = if (baseUrl.endsWith("/")) baseUrl else "$baseUrl/"
    val normalizedLinkBaseUrl = if (linkBaseUrl.endsWith("/")) linkBaseUrl else "$linkBaseUrl/"

    val fencedCode = FencedCode()
    var processed = fencedCode.protect(markdown)

    fun normalizeGitHubUrl(url: String): String =
        if (url.contains("github.com") && url.contains("/blob/")) {
            url
                .replace("github.com", "raw.githubusercontent.com")
                .replace("/blob/", "/")
        } else {
            url
        }

    fun isSvgUrl(url: String): Boolean {
        val lower = url.lowercase()
        return lower.endsWith(".svg") ||
            lower.contains(".svg?") ||
            lower.contains(".svg#") ||
            lower.contains("/svg-badge") ||
            lower.contains("badge.svg")
    }

    fun isBadgeUrl(url: String): Boolean {
        val lower = url.lowercase()
        return lower.contains("img.shields.io") ||
            lower.contains("shields.io/badge") ||
            lower.contains("badge.fury.io") ||
            lower.contains("badgen.net") ||
            lower.contains("repology.org/badge") ||
            lower.contains("hosted.weblate.org/widget") ||
            lower.contains("codecov.io") ||
            lower.contains("coveralls.io") ||
            lower.contains("travis-ci.") ||
            lower.contains("circleci.com") ||
            lower.contains("github.com/workflows") ||
            (lower.contains("/badge") && isSvgUrl(lower))
    }

    fun shouldSkipImage(url: String): Boolean = isBadgeUrl(url)

    fun resolveUrl(
        path: String,
        asImage: Boolean,
    ): String {
        val trimmed = path.trim()
        if (trimmed.startsWith("#") && !asImage) return trimmed

        val isAbsolute =
            trimmed.startsWith("http://") ||
                trimmed.startsWith("https://") ||
                trimmed.startsWith("data:") ||
                trimmed.startsWith("mailto:") ||
                trimmed.startsWith("tel:") ||
                trimmed.startsWith("sms:") ||
                trimmed.startsWith("intent:")

        val baseForPath = if (asImage) normalizedBaseUrl else normalizedLinkBaseUrl

        return if (isAbsolute) {
            if (asImage) normalizeGitHubUrl(trimmed) else trimmed
        } else {
            when {
                trimmed.startsWith("./") -> {
                    "$baseForPath${trimmed.removePrefix("./")}"
                }

                trimmed.startsWith("/") -> {
                    "$baseForPath${trimmed.removePrefix("/")}"
                }

                trimmed.startsWith("../") -> {
                    var base = baseForPath.trimEnd('/')
                    var rel = trimmed
                    while (rel.startsWith("../")) {
                        base = base.substringBeforeLast('/', base)
                        rel = rel.removePrefix("../")
                    }
                    "$base/$rel"
                }

                else -> {
                    "$baseForPath$trimmed"
                }
            }
        }
    }

    val refDefinitionRegex =
        Regex(
            """^\[([^\]]+)\]:\s*(\S+).*$""",
            RegexOption.MULTILINE,
        )
    val referenceMap = mutableMapOf<String, String>()
    for (match in refDefinitionRegex.findAll(processed)) {
        val refName = match.groupValues[1].lowercase()
        val url = match.groupValues[2]
        referenceMap[refName] = url
    }

    val skipRefNames =
        referenceMap
            .filter { (_, url) ->
                shouldSkipImage(resolveUrl(url, asImage = true))
            }.keys

    if (skipRefNames.isNotEmpty()) {
        processed =
            processed.replace(
                Regex("""!\[([^\]]*)\]\[([^\]]+)\]"""),
            ) { match ->
                val alt = match.groupValues[1]
                val refName = match.groupValues[2].lowercase()
                if (refName in skipRefNames) {
                    if (alt.isNotEmpty()) "**$alt**" else ""
                } else {
                    match.value
                }
            }
    }

    processed =
        processed.replace(
            Regex("""!\[([^\]]*)\]\[([^\]]+)\]"""),
        ) { match ->
            val alt = match.groupValues[1]
            val refName = match.groupValues[2].lowercase()
            val url = referenceMap[refName]
            if (url != null) {
                val resolved = resolveUrl(url, asImage = true)
                "![$alt]($resolved)"
            } else {
                match.value
            }
        }

    processed =
        processed.replace(
            Regex("""\[(\*\*[^*]*\*\*)\]\[([^\]]+)\]"""),
        ) { match ->
            val boldText = match.groupValues[1]
            val refName = match.groupValues[2].lowercase()
            val url = referenceMap[refName]
            if (url != null) {
                "[$boldText](${resolveUrl(url, asImage = false)})"
            } else {
                boldText
            }
        }

    processed =
        processed.replace(
            Regex("""\[\s*\]\[([^\]]+)\]"""),
            "",
        )

    processed =
        processed.replace(
            Regex("""\[([^\]]+)\]\[([^\]]+)\]"""),
        ) { match ->
            val text = match.groupValues[1]
            val refName = match.groupValues[2].lowercase()
            val url = referenceMap[refName]

            if (url != null && !text.startsWith("!")) {
                "[$text](${resolveUrl(url, asImage = false)})"
            } else {
                match.value
            }
        }

    processed =
        processed.replace(
            Regex("""^\[([^\]]+)\]:\s*\S+.*$""", RegexOption.MULTILINE),
        ) { match ->
            val refName = match.groupValues[1].lowercase()
            if (refName in referenceMap) "" else match.value
        }

    processed =
        processed.replace(
            Regex(
                """<details\b[^>]*?>.*?<summary[^>]*?>(.*?)</summary>(.*?)</details>""",
                setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
            ),
        ) { match ->
            val summary = match.groupValues[1].trim()
            val body = match.groupValues[2].trim()
            val isInline = !match.value.contains('\n')
            val lineStart = processed.lastIndexOf('\n', match.range.first) + 1
            val linePrefix = processed.substring(lineStart, match.range.first)
            val isInTableCell = linePrefix.contains('|')
            val mustFlatten = isInline || isInTableCell

            if (mustFlatten) {
                val flatBody =
                    body
                        .replace(Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE), " ")
                        .replace(Regex("""\s+"""), " ")
                        .trim()
                when {
                    summary.isEmpty() && flatBody.isEmpty() -> ""
                    flatBody.isEmpty() -> "**$summary**"
                    summary.isEmpty() -> flatBody
                    else -> "**$summary**: $flatBody"
                }
            } else {
                val encodedSummary = encodeDetailsSummary(summary)

                val longestRun = longestBacktickRun(fencedCode.restore(body))
                val fence = "`".repeat(maxOf(4, longestRun + 1))
                "\n\n${fence}ghs-details|$encodedSummary\n$body\n$fence\n\n"
            }
        }

    processed =
        processed.replace(
            Regex(
                """<picture[^>]*>.*?(<img\s[^>]*?>).*?</picture>""",
                setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
            ),
        ) { match ->
            match.groupValues[1]
        }

    processed =
        processed.replace(
            Regex("""<source\s[^>]*?/?>""", RegexOption.IGNORE_CASE),
            "",
        )

    processed =
        processed.replace(
            Regex(
                """<a\s+([^>]*?)>\s*<img\s+([^>]*?)\s*/?>\s*</a>""",
                setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
            ),
        ) { match ->
            val aAttrs = match.groupValues[1]
            val imgAttrs = match.groupValues[2]
            val href = extractHtmlAttr(aAttrs, "href")
            val imgMd = convertHtmlImgTag(imgAttrs, ::resolveUrl, ::shouldSkipImage)
            when {
                imgMd.isEmpty() -> ""
                imgMd.startsWith("![") && href.isNotEmpty() -> "[$imgMd](${resolveUrl(href, asImage = false)})"
                else -> imgMd
            }
        }

    processed =
        processed.replace(
            Regex(
                """<img\s+([^>]*?)\s*/?>""",
                setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
            ),
        ) { imgMatch ->
            convertHtmlImgTag(imgMatch.groupValues[1], ::resolveUrl, ::shouldSkipImage)
        }

    processed =
        processed.replace(
            Regex("""\[!\[([^\]]*)\]\(([^)]+)\)\]\(([^)]+)\)"""),
        ) { match ->
            val alt = match.groupValues[1]
            val originalImgPath = match.groupValues[2].trim()
            val originalHref = match.groupValues[3].trim()
            val finalImgUrl = resolveUrl(originalImgPath, asImage = true)
            val finalHref = resolveUrl(originalHref, asImage = false)
            if (shouldSkipImage(finalImgUrl)) {
                if (alt.isNotEmpty()) "[$alt]($finalHref)" else ""
            } else {
                "[![$alt]($finalImgUrl)]($finalHref)"
            }
        }

    processed =
        processed.replace(
            Regex("""(?<!\[)!\[([^\]]*)\]\(([^)]+)\)"""),
        ) { match ->
            val alt = match.groupValues[1]
            val originalPath = match.groupValues[2].trim()
            val finalUrl = resolveUrl(originalPath, asImage = true)

            if (shouldSkipImage(finalUrl)) {
                if (alt.isNotEmpty()) "**$alt**" else ""
            } else {
                "![$alt]($finalUrl)"
            }
        }

    processed =
        processed.replace(
            Regex("""(?<!\!)\[([^\[\]]*)\]\(([^)]+)\)"""),
        ) { match ->
            val text = match.groupValues[1]
            val originalPath = match.groupValues[2].trim()
            val finalUrl = resolveUrl(originalPath, asImage = false)
            "[$text]($finalUrl)"
        }

    processed =
        processed.replace(
            Regex(
                """<video[^>]*?\ssrc=(["'])([^"']+)\1[^>]*>.*?</video>""",
                setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
            ),
        ) { match ->
            val src = match.groupValues[2]
            "[Video](${resolveUrl(src, asImage = true)})"
        }

    processed =
        processed.replace(
            Regex(
                """<video[^>]*>.*?<source\s[^>]*?\ssrc=(["'])([^"']+)\1[^>]*?>.*?</video>""",
                setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
            ),
        ) { match ->
            val src = match.groupValues[2]
            "[Video](${resolveUrl(src, asImage = true)})"
        }

    for (level in 1..6) {
        val hashes = "#".repeat(level)
        processed =
            processed.replace(
                Regex(
                    """<h$level[^>]*>(.*?)</h$level>""",
                    setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
                ),
            ) { match ->
                val content = match.groupValues[1].trim()
                "\n$hashes $content\n"
            }
    }

    processed =
        processed.replace(
            Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE),
            "\n",
        )
    processed =
        processed.replace(
            Regex("""<hr\s*/?>""", RegexOption.IGNORE_CASE),
            "\n---\n",
        )

    processed =
        processed.replace(
            Regex(
                """<(b|strong)>(.*?)</\1>""",
                setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
            ),
        ) { match ->
            "**${match.groupValues[2]}**"
        }

    processed =
        processed.replace(
            Regex(
                """<(i|em)>(.*?)</\1>""",
                setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
            ),
        ) { match ->
            "*${match.groupValues[2]}*"
        }

    processed =
        processed.replace(
            Regex(
                """<pre[^>]*>\s*<code(?:\s+[^>]*?class\s*=\s*["'][^"']*?language-(\w+)[^"']*?["'])?[^>]*>(.*?)</code>\s*</pre>""",
                setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
            ),
        ) { match ->
            val lang = match.groupValues[1]
            val code = match.groupValues[2]
            "\n```$lang\n$code\n```\n"
        }

    processed =
        processed.replace(
            Regex(
                """<code>([^<]*?)</code>""",
                RegexOption.IGNORE_CASE,
            ),
        ) { match ->
            "`${match.groupValues[1]}`"
        }

    processed =
        processed.replace(
            Regex(
                """<blockquote[^>]*>(.*?)</blockquote>""",
                setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
            ),
        ) { match ->
            fencedCode.quote(match.groupValues[1].trim())
        }

    processed =
        processed.replace(
            Regex(
                """<(s|del|strike)>(.*?)</\1>""",
                setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
            ),
        ) { match ->
            "~~${match.groupValues[2]}~~"
        }

    processed =
        processed.replace(
            Regex(
                """<a\s+[^>]*?href\s*=\s*(["'])([^"']+)\1[^>]*>(.*?)</a>""",
                setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
            ),
        ) { match ->
            val url = match.groupValues[2]
            val text = match.groupValues[3].trim()
            val resolvedUrl = resolveUrl(url, asImage = false)
            if (text.isEmpty()) {
                "[$resolvedUrl]($resolvedUrl)"
            } else {
                "[$text]($resolvedUrl)"
            }
        }

    processed =
        processed.replace(
            Regex(
                """<kbd>(.*?)</kbd>""",
                setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
            ),
        ) { match ->
            "`${match.groupValues[1]}`"
        }

    processed =
        processed.replace(
            Regex("""<div[^>]*?>\s*""", RegexOption.IGNORE_CASE),
            "\n\n",
        )
    processed =
        processed.replace(
            Regex("""</div>\s*""", RegexOption.IGNORE_CASE),
            "\n\n",
        )

    processed =
        processed.replace(
            Regex("""<p[^>]*?>""", RegexOption.IGNORE_CASE),
            "\n",
        )
    processed =
        processed.replace(
            Regex("""</p>""", RegexOption.IGNORE_CASE),
            "\n",
        )

    processed =
        processed.replace(
            Regex("""</?details[^>]*?>""", RegexOption.IGNORE_CASE),
            "\n",
        )
    processed =
        processed.replace(
            Regex(
                """<summary[^>]*?>(.*?)</summary>""",
                setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
            ),
        ) { match ->
            "**${match.groupValues[1].trim()}**\n"
        }

    processed =
        processed.replace(
            Regex("""<sup[^>]*>(.*?)</sup>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)),
        ) { match ->
            mapCharacters(match.groupValues[1], SUPERSCRIPTS)
        }
    processed =
        processed.replace(
            Regex("""<sub[^>]*>(.*?)</sub>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)),
        ) { match ->
            mapCharacters(match.groupValues[1], SUBSCRIPTS)
        }

    processed =
        processed.replace(
            Regex("""</?span[^>]*?>""", RegexOption.IGNORE_CASE),
            "",
        )

    processed =
        processed.replace(
            Regex(
                """</?(?:center|font|u|section|article|header|footer|nav|main|aside|figure|figcaption)[^>]*?>""",
                RegexOption.IGNORE_CASE,
            ),
            "\n",
        )

    // The renderer can't lay out HTML tables, so each cell becomes its own block. The cells'
    // indentation goes too: after a blank line, 4+ spaces would make Markdown read them as code.
    processed =
        processed.replace(
            Regex("""<table\b[^>]*>(.*?)</table>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)),
        ) { match ->
            val cells =
                match.groupValues[1]
                    .replace(Regex("""</?(?:thead|tbody|tfoot|tr|td|th)\b[^>]*>""", RegexOption.IGNORE_CASE), "\n\n")
                    .lines()
                    .joinToString("\n") { it.trim() }
            "\n\n$cells\n\n"
        }

    HTML_ENTITIES.forEach { (entity, char) -> processed = processed.replace(entity, char) }

    processed =
        processed.replace(Regex("""&#(\d+);""")) { match ->
            val code = match.groupValues[1].toIntOrNull()
            if (code != null && code in 32..0x10FFFF) {
                code.toChar().toString()
            } else {
                match.value
            }
        }

    processed =
        processed.replace(Regex("""&#x([0-9A-Fa-f]+);""")) { match ->
            val code = match.groupValues[1].toIntOrNull(16)
            if (code != null && code in 32..0x10FFFF) {
                code.toChar().toString()
            } else {
                match.value
            }
        }

    processed =
        processed.replace(
            Regex("""<p[^>]*?>\s*</p>""", RegexOption.IGNORE_CASE),
            "",
        )
    processed =
        processed.replace(
            Regex("""\n{3,}"""),
            "\n\n",
        )

    processed =
        processed.replace(
            Regex("""^\]\([^)]+\)""", RegexOption.MULTILINE),
            "",
        )

    processed =
        zed.rainxch.core.domain.utils.EmojiShortcodes
            .render(processed)

    return fencedCode.restore(processed.trim())
}

// Changing the digits of a code marker would lose the code.
private fun mapCharacters(
    text: String,
    characters: Map<Char, Char>,
): String = if (CODE_MARKER in text) text else text.map { characters[it] ?: it }.joinToString("")

// Any indent and list markers are allowed, because a sample can sit inside a list item.
private val FENCE_LINE =
    Regex("""^[ \t]*((?:(?:[-*+]|\d{1,9}[.)])[ \t]+)*)(`{3,}|~{3,})([^\r\n]*)""", RegexOption.MULTILINE)
private val CODE_MARKER = Regex("\u0000code\\d+\u0000")

private class FencedCode {
    private val blocks = mutableMapOf<String, String>()

    fun protect(markdown: String): String {
        if ("```" !in markdown && "~~~" !in markdown) return markdown
        var opening = ""
        var start = 0
        return buildString {
            for (line in FENCE_LINE.findAll(markdown)) {
                val (listMarkers, fence, info) = line.destructured
                if (opening.isEmpty()) {
                    if (fence.first() == '`' && '`' in info) continue
                    append(prose(markdown.substring(start, line.range.first)))
                    start = line.range.first
                    opening = fence
                } else if (listMarkers.isEmpty() && fence.startsWith(opening) && info.isBlank()) {
                    val end = line.range.last + 1
                    append(store(markdown.substring(start, end)))
                    start = end
                    opening = ""
                }
            }
            val tail = markdown.substring(start)
            append(if (opening.isEmpty()) prose(tail) else store(tail))
        }
    }

    // A literal marker in the document must survive the same single restoration pass.
    private fun prose(text: String): String = CODE_MARKER.replace(text) { store(it.value) }

    private fun store(text: String): String {
        val marker = "\u0000code${blocks.size}\u0000"
        blocks[marker] = text
        return marker
    }

    // The marker stands on one line, so the other lines of its code need the quote sign too.
    fun quote(text: String): String {
        for (marker in CODE_MARKER.findAll(text)) {
            blocks[marker.value]?.let { blocks[marker.value] = it.replace("\n", "\n> ") }
        }
        return text.lineSequence().joinToString("\n") { "> $it" }
    }

    fun restore(text: String): String =
        if (blocks.isEmpty()) {
            text
        } else {
            CODE_MARKER.replace(text) { blocks[it.value] ?: it.value }
        }
}

private fun longestBacktickRun(text: String): Int {
    var max = 0
    var current = 0
    for (c in text) {
        if (c == '`') {
            current++
            if (current > max) max = current
        } else {
            current = 0
        }
    }
    return max
}

private fun encodeDetailsSummary(text: String): String {
    val safe = StringBuilder()
    text.forEach { c ->
        when (c) {
            '\n', '\r', '\t', '`', ' ', '|' -> {
                safe.append("%").append(
                    c.code
                        .toString(16)
                        .padStart(2, '0')
                        .uppercase(),
                )
            }

            else -> {
                safe.append(c)
            }
        }
    }
    return safe.toString()
}

private fun extractHtmlAttr(
    attrs: String,
    name: String,
): String =
    Regex("""\b$name\s*=\s*(["'])([^"']*)\1""", RegexOption.IGNORE_CASE)
        .find(attrs)
        ?.groupValues
        ?.get(2)
        ?.trim()
        .orEmpty()

private fun extractHtmlDimensionPx(
    attrs: String,
    name: String,
): Int? {
    val match =
        Regex("""\b$name\s*=\s*(?:(["'])(\d+)(?:px)?\1|(\d+)(?:px)?(?![%\w]))""", RegexOption.IGNORE_CASE)
            .find(attrs)
            ?: return null
    val raw = match.groupValues[2].ifEmpty { match.groupValues[3] }
    return raw.toIntOrNull()?.takeIf { it in 1..MAX_HTML_IMAGE_DIMENSION_PX }
}

private fun appendImageDimensionsFragment(
    resolvedSrc: String,
    widthPx: Int?,
    heightPx: Int?,
): String {
    if (widthPx == null && heightPx == null) return resolvedSrc
    val frag = "ghs-wh=${widthPx ?: 0}x${heightPx ?: 0}"
    val separator = if ('#' in resolvedSrc) '&' else '#'
    return "$resolvedSrc$separator$frag"
}

private fun convertHtmlImgTag(
    imgTag: String,
    resolveUrl: (String, Boolean) -> String,
    shouldSkipImage: (String) -> Boolean,
): String {
    val src = extractHtmlAttr(imgTag, "src")
    if (src.isEmpty()) return ""
    val alt = extractHtmlAttr(imgTag, "alt")
    val normalizedSrc = resolveUrl(src, true)
    return if (shouldSkipImage(normalizedSrc)) {
        if (alt.isNotEmpty()) "**$alt**" else ""
    } else {
        val widthPx = extractHtmlDimensionPx(imgTag, "width")
        val heightPx = extractHtmlDimensionPx(imgTag, "height")
        val annotatedSrc = appendImageDimensionsFragment(normalizedSrc, widthPx, heightPx)
        "![$alt]($annotatedSrc)"
    }
}

private const val MAX_HTML_IMAGE_DIMENSION_PX = 4096

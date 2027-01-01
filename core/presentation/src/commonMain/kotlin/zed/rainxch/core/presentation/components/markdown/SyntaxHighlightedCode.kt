package zed.rainxch.core.presentation.components.markdown

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.mikepenz.markdown.compose.components.MarkdownComponentModel
import dev.snipme.highlights.Highlights
import dev.snipme.highlights.model.BoldHighlight
import dev.snipme.highlights.model.ColorHighlight
import dev.snipme.highlights.model.SyntaxLanguage
import dev.snipme.highlights.model.SyntaxThemes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.ASTNode
import zed.rainxch.core.presentation.locals.LocalPersonality

private const val MAX_HIGHLIGHTABLE_CHARS = 16_000
private const val OPAQUE_ALPHA_MASK = 0xFF000000L

private val CODE_LANGUAGE_ALIASES: Map<String, String> =
    mapOf(
        "bash" to "shell",
        "sh" to "shell",
        "zsh" to "shell",
        "shell" to "shell",
        "js" to "javascript",
        "javascript" to "javascript",
        "node" to "javascript",
        "nodejs" to "javascript",
        "ts" to "typescript",
        "typescript" to "typescript",
        "py" to "python",
        "python" to "python",
        "kt" to "kotlin",
        "kts" to "kotlin",
        "kotlin" to "kotlin",
        "rs" to "rust",
        "rust" to "rust",
        "yml" to "yaml",
        "yaml" to "yaml",
        "c" to "c",
        "cpp" to "cpp",
        "c++" to "cpp",
        "cc" to "cpp",
        "cxx" to "cpp",
        "hpp" to "cpp",
        "cs" to "csharp",
        "csharp" to "csharp",
        "c#" to "csharp",
        "rb" to "ruby",
        "ruby" to "ruby",
        "pl" to "perl",
        "perl" to "perl",
        "coffee" to "coffeescript",
        "coffeescript" to "coffeescript",
        "go" to "go",
        "golang" to "go",
        "php" to "php",
        "java" to "java",
        "swift" to "swift",
        "dart" to "dart",
    )

private val SYNTAX_LANGUAGES: Map<String, SyntaxLanguage> =
    mapOf(
        "kotlin" to SyntaxLanguage.KOTLIN,
        "java" to SyntaxLanguage.JAVA,
        "python" to SyntaxLanguage.PYTHON,
        "javascript" to SyntaxLanguage.JAVASCRIPT,
        "typescript" to SyntaxLanguage.TYPESCRIPT,
        "rust" to SyntaxLanguage.RUST,
        "c" to SyntaxLanguage.C,
        "cpp" to SyntaxLanguage.CPP,
        "swift" to SyntaxLanguage.SWIFT,
        "csharp" to SyntaxLanguage.CSHARP,
        "ruby" to SyntaxLanguage.RUBY,
        "perl" to SyntaxLanguage.PERL,
        "shell" to SyntaxLanguage.SHELL,
        "coffeescript" to SyntaxLanguage.COFFEESCRIPT,
        "dart" to SyntaxLanguage.DART,
        "go" to SyntaxLanguage.GO,
        "php" to SyntaxLanguage.PHP,
    )

@Composable
fun SyntaxHighlightedCode(
    model: MarkdownComponentModel,
    isDark: Boolean,
    modifier: Modifier = Modifier,
) {
    val (language, code) =
        remember(model.node, model.content) {
            extractCodeContent(model.node, model.content)
        }
    val boldWeight = LocalPersonality.current.type.sectionTitle.fontWeight

    var highlighted by remember(code, language, isDark, boldWeight) {
        mutableStateOf(AnnotatedString(code))
    }
    LaunchedEffect(code, language, isDark, boldWeight) {
        if (code.isEmpty() || language == SyntaxLanguage.DEFAULT) return@LaunchedEffect
        if (code.length > MAX_HIGHLIGHTABLE_CHARS) return@LaunchedEffect
        val result =
            withContext(Dispatchers.Default) {
                buildHighlighted(code, language, isDark, boldWeight)
            }
        highlighted = result
    }

    val container = MaterialTheme.colorScheme.surfaceContainerHigh
    val onContainer = MaterialTheme.colorScheme.onSurface

    Text(
        text = highlighted,
        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
        color = onContainer,
        modifier =
            modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(LocalPersonality.current.shape.cornerSmall))
                .background(container)
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 10.dp),
    )
}

internal fun extractCodeContent(
    node: ASTNode,
    content: String,
): Pair<SyntaxLanguage, String> {
    var language: SyntaxLanguage = SyntaxLanguage.DEFAULT
    val body = StringBuilder()
    var sawContent = false
    node.children.forEach { child ->
        when (child.type) {
            MarkdownTokenTypes.FENCE_LANG -> {
                val hint =
                    content
                        .substring(child.startOffset, child.endOffset)
                        .trim()
                        .lowercase()
                language = languageOf(hint)
            }

            MarkdownTokenTypes.CODE_FENCE_CONTENT,
            MarkdownTokenTypes.CODE_LINE,
            -> {
                body.append(content.substring(child.startOffset, child.endOffset))
                sawContent = true
            }

            MarkdownTokenTypes.EOL -> {
                if (sawContent) body.append('\n')
            }

            else -> {}
        }
    }
    return language to body.toString().removeSuffix("\n")
}

internal fun normalizeCodeLanguageAlias(rawHint: String): String {
    val token =
        rawHint
            .trim()
            .lowercase()
            .substringBefore(' ')
            .substringBefore('{')
    return CODE_LANGUAGE_ALIASES[token].orEmpty()
}

internal fun languageOf(hint: String): SyntaxLanguage = SYNTAX_LANGUAGES[normalizeCodeLanguageAlias(hint)] ?: SyntaxLanguage.DEFAULT

private fun buildHighlighted(
    code: String,
    language: SyntaxLanguage,
    isDark: Boolean,
    boldWeight: FontWeight?,
): AnnotatedString {
    val theme = if (isDark) SyntaxThemes.darcula(darkMode = true) else SyntaxThemes.atom()
    val tokens =
        if (code.isEmpty()) {
            null
        } else {
            runCatching {
                Highlights
                    .Builder()
                    .code(code)
                    .language(language)
                    .theme(theme)
                    .build()
                    .getHighlights()
            }.getOrNull()
        }
    return if (tokens == null) {
        AnnotatedString(code)
    } else {
        buildAnnotatedString(code) {
            tokens.forEach { highlight ->
                when (highlight) {
                    is ColorHighlight -> {
                        addStyle(
                            SpanStyle(color = Color(OPAQUE_ALPHA_MASK or highlight.rgb.toLong())),
                            highlight.location.start,
                            highlight.location.end.coerceAtMost(code.length),
                        )
                    }

                    is BoldHighlight -> {
                        if (boldWeight != null) {
                            addStyle(
                                SpanStyle(fontWeight = boldWeight),
                                highlight.location.start,
                                highlight.location.end.coerceAtMost(code.length),
                            )
                        }
                    }
                }
            }
        }
    }
}

private inline fun buildAnnotatedString(
    base: String,
    block: AnnotatedString.Builder.() -> Unit,
): AnnotatedString = AnnotatedString.Builder(base).apply(block).toAnnotatedString()

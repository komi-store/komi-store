package zed.rainxch.repopages.presentation.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalInspectionMode
import com.mikepenz.markdown.compose.Markdown
import com.mikepenz.markdown.model.ImageTransformer
import com.mikepenz.markdown.model.NoOpImageTransformerImpl
import zed.rainxch.core.presentation.components.markdown.MarkdownImageTransformer
import zed.rainxch.core.presentation.components.markdown.githubStoreMarkdownComponents
import zed.rainxch.core.presentation.components.markdown.rememberMarkdownColors
import zed.rainxch.core.presentation.components.markdown.rememberMarkdownTypography
import zed.rainxch.core.presentation.locals.LocalPersonality

@Composable
fun RepoMarkdown(
    content: String,
    modifier: Modifier = Modifier,
) {
    val isDark = LocalPersonality.current.colors.isDark
    val imageTransformer: ImageTransformer =
        if (LocalInspectionMode.current) {
            remember { NoOpImageTransformerImpl() }
        } else {
            remember { MarkdownImageTransformer() }
        }
    val colors = rememberMarkdownColors()
    val typography = rememberMarkdownTypography()
    val components =
        remember(isDark, imageTransformer) {
            githubStoreMarkdownComponents(imageTransformer, isDark)
        }
    Markdown(
        content = content,
        colors = colors,
        typography = typography,
        imageTransformer = imageTransformer,
        components = components,
        modifier = modifier,
    )
}

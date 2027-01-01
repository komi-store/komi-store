package zed.rainxch.core.presentation.components.cards

import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.stringResource
import zed.rainxch.core.presentation.locals.LocalPersonality
import zed.rainxch.core.presentation.personality.MangaPersonality
import zed.rainxch.githubstore.core.presentation.res.Res
import zed.rainxch.githubstore.core.presentation.res.translation_card_subtitle_translating

// KomiCircularProgress is drawn for bigger sizes: next to a line of text its stroke fills the circle.
@Composable
fun TranslatingCircle(modifier: Modifier = Modifier) {
    val personality = LocalPersonality.current
    val label = stringResource(Res.string.translation_card_subtitle_translating)
    CircularProgressIndicator(
        modifier = modifier.size(14.dp).semantics { contentDescription = label },
        color = personality.colors.primary,
        strokeWidth = 2.dp,
        strokeCap = if (personality is MangaPersonality) StrokeCap.Butt else StrokeCap.Round,
    )
}

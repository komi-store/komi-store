package zed.rainxch.details.presentation.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.material.icons.Icons
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.stringResource
import zed.rainxch.core.presentation.components.cards.TranslatingCircle
import zed.rainxch.core.presentation.components.icon.KomiIcon
import zed.rainxch.core.presentation.components.text.KomiText
import zed.rainxch.core.presentation.components.text.KomiTextRole
import zed.rainxch.core.presentation.icons.outlined.Translate
import zed.rainxch.core.presentation.locals.LocalPersonality
import zed.rainxch.core.presentation.spacing.Spacing
import zed.rainxch.githubstore.core.presentation.res.Res
import zed.rainxch.githubstore.core.presentation.res.details_automatic_translation
import zed.rainxch.githubstore.core.presentation.res.translation_card_show_original
import zed.rainxch.githubstore.core.presentation.res.translation_card_show_translation
import zed.rainxch.githubstore.core.presentation.res.translation_card_subtitle_translating

@Composable
internal fun TranslatedDescriptionLine(
    isTranslating: Boolean,
    showsOriginal: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val personality = LocalPersonality.current
    val colors = personality.colors
    // The header's text can be selected and copied; this line is a button, not a part of the description.
    DisableSelection {
        Row(
            modifier =
                modifier
                    .layout { measurable, constraints ->
                        // The touch area reaches over the header's gaps, so the line itself stays close to the description.
                        val above = Spacing.lg.roundToPx()
                        val below = Spacing.md.roundToPx()
                        val placeable = measurable.measure(constraints)
                        layout(placeable.width, placeable.height - above - below) { placeable.placeRelative(0, -above) }
                    }.clip(RoundedCornerShape(personality.shape.cornerSmall))
                    .then(if (isTranslating) Modifier else Modifier.clickable(role = Role.Button, onClick = onToggle))
                    .heightIn(min = 48.dp)
                    .padding(vertical = Spacing.md),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
        ) {
            if (isTranslating) {
                TranslatingCircle()
                KomiText(
                    text = stringResource(Res.string.translation_card_subtitle_translating),
                    role = KomiTextRole.Caption,
                    color = colors.onSurfaceVariant,
                )
            } else {
                KomiIcon(
                    imageVector = Icons.Outlined.Translate,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                    tint = colors.onSurfaceVariant,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                    if (!showsOriginal) {
                        KomiText(
                            text = stringResource(Res.string.details_automatic_translation),
                            role = KomiTextRole.Caption,
                            color = colors.onSurfaceVariant,
                        )
                    }
                    KomiText(
                        text =
                            stringResource(
                                if (showsOriginal) {
                                    Res.string.translation_card_show_translation
                                } else {
                                    Res.string.translation_card_show_original
                                },
                            ),
                        role = KomiTextRole.LabelSmall,
                        color = colors.primary,
                    )
                }
            }
        }
    }
}

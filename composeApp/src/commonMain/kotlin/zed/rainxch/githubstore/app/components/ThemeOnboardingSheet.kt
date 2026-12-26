package zed.rainxch.githubstore.app.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.stringResource
import zed.rainxch.core.domain.model.appearance.AppPersonality
import zed.rainxch.core.presentation.components.buttons.KomiButton
import zed.rainxch.core.presentation.components.buttons.KomiButtonVariant
import zed.rainxch.core.presentation.components.overlays.KomiSheet
import zed.rainxch.core.presentation.components.text.KomiText
import zed.rainxch.core.presentation.components.text.KomiTextRole
import zed.rainxch.core.presentation.locals.LocalPersonality
import zed.rainxch.core.presentation.personality.utils.PersonalityPreview
import zed.rainxch.githubstore.core.presentation.res.Res
import zed.rainxch.githubstore.core.presentation.res.onboarding_get_started
import zed.rainxch.githubstore.core.presentation.res.onboarding_skip
import zed.rainxch.githubstore.core.presentation.res.onboarding_theme_hint
import zed.rainxch.githubstore.core.presentation.res.onboarding_theme_subtitle
import zed.rainxch.githubstore.core.presentation.res.onboarding_theme_title
import zed.rainxch.tweaks.presentation.components.appearance.PersonalityTile

@Composable
fun ThemeOnboardingSheet(
    selectedPersonality: AppPersonality,
    onSelectPersonality: (AppPersonality) -> Unit,
    onConfirm: () -> Unit,
    onSkip: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalPersonality.current.colors

    KomiSheet(
        onDismiss = onSkip,
        modifier = modifier,
        title = stringResource(Res.string.onboarding_theme_title),
        footer = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                KomiButton(
                    onClick = onSkip,
                    label = stringResource(Res.string.onboarding_skip),
                    variant = KomiButtonVariant.Text,
                    modifier = Modifier.weight(1f),
                )
                KomiButton(
                    onClick = onConfirm,
                    label = stringResource(Res.string.onboarding_get_started),
                    variant = KomiButtonVariant.Primary,
                    modifier = Modifier.weight(1f),
                )
            }
        },
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            KomiText(
                text = stringResource(Res.string.onboarding_theme_subtitle),
                role = KomiTextRole.Body,
                color = colors.onSurfaceVariant,
            )

            Spacer(Modifier.height(16.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                PersonalityTile(
                    kind = AppPersonality.MANGA,
                    selected = selectedPersonality == AppPersonality.MANGA,
                    onClick = { onSelectPersonality(AppPersonality.MANGA) },
                    modifier =
                        Modifier
                            .weight(1f)
                            .semantics {
                                role = Role.RadioButton
                                selected = selectedPersonality == AppPersonality.MANGA
                            },
                )
                PersonalityTile(
                    kind = AppPersonality.CLASSIC,
                    selected = selectedPersonality == AppPersonality.CLASSIC,
                    onClick = { onSelectPersonality(AppPersonality.CLASSIC) },
                    modifier =
                        Modifier
                            .weight(1f)
                            .semantics {
                                role = Role.RadioButton
                                selected = selectedPersonality == AppPersonality.CLASSIC
                            },
                )
            }

            Spacer(Modifier.height(12.dp))

            KomiText(
                text = stringResource(Res.string.onboarding_theme_hint),
                role = KomiTextRole.Caption,
                color = colors.onSurfaceVariant,
            )
        }
    }
}

@Preview
@Composable
private fun ThemeOnboardingSheetPreview() {
    PersonalityPreview {
        ThemeOnboardingSheet(
            selectedPersonality = AppPersonality.MANGA,
            onSelectPersonality = {},
            onConfirm = {},
            onSkip = {},
        )
    }
}

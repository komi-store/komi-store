package zed.rainxch.core.presentation.components.buttons

import androidx.compose.ui.graphics.Color
import zed.rainxch.core.presentation.personality.model.PersonalityColors
import zed.rainxch.core.presentation.personality.model.ensureContrast

internal fun mangaButtonContainer(
    variant: KomiButtonVariant,
    colors: PersonalityColors,
): Color =
    when (variant) {
        KomiButtonVariant.Primary -> colors.primaryFill
        KomiButtonVariant.Tonal -> colors.surfaceVariant
        KomiButtonVariant.Outline, KomiButtonVariant.Text, KomiButtonVariant.Destructive -> Color.Transparent
    }

internal fun mangaButtonContent(
    variant: KomiButtonVariant,
    colors: PersonalityColors,
    ambient: Color,
): Color =
    when (variant) {
        KomiButtonVariant.Primary -> {
            ensureContrast(colors.onPrimary, colors.primaryFill, colors.onBackground, colors.background)
        }

        KomiButtonVariant.Destructive -> {
            colors.error
        }

        KomiButtonVariant.Tonal -> {
            ensureContrast(colors.onSurface, colors.surfaceVariant, colors.onBackground, colors.background)
        }

        KomiButtonVariant.Outline, KomiButtonVariant.Text -> {
            ambient
        }
    }

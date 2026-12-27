package zed.rainxch.apps.presentation.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import zed.rainxch.core.presentation.locals.LocalPersonality
import zed.rainxch.core.presentation.personality.MangaPersonality

internal val DowngradeWarningColor: Color
    @Composable get() {
        val personality = LocalPersonality.current
        return when {
            !personality.colors.isDark -> Color(0xFFC62828)
            personality is MangaPersonality -> personality.colors.error
            else -> Color(0xFFFF8A80)
        }
    }

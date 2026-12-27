package zed.rainxch.core.presentation.personality.manga

import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import zed.rainxch.core.presentation.personality.model.PersonalityShadow

internal val MangaShadow =
    PersonalityShadow(
        card = DpOffset(3.dp, 3.dp),
        button = DpOffset(2.dp, 2.dp),
        modal = DpOffset(3.dp, 3.dp),
        blur = 0.dp,
        pressTranslate = 4.dp,
    )

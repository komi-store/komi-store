package zed.rainxch.details.presentation.utils

import androidx.compose.ui.text.intl.Locale
import zed.rainxch.core.presentation.personality.fonts.KomiScript
import zed.rainxch.core.presentation.personality.fonts.komiScriptForLanguageTag

// For Chinese the device language is only "zh", which translators read as Simplified.
@Suppress("DEPRECATION")
internal fun deviceTranslationTarget(
    deviceLanguageCode: String,
    deviceLanguageTag: String = Locale.current.toLanguageTag(),
): String =
    when {
        deviceLanguageCode != "zh" -> deviceLanguageCode
        komiScriptForLanguageTag(deviceLanguageTag) == KomiScript.HanTraditional -> "zh-TW"
        else -> "zh-CN"
    }

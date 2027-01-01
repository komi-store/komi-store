package zed.rainxch.core.presentation.locals

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import zed.rainxch.core.domain.repository.DescriptionTranslator

val LocalDescriptionTranslator = staticCompositionLocalOf<DescriptionTranslator?> { null }

// Translated only while it is drawn: models keep the original, which is saved and searched.
// canRequest is false where the repository may be private, so its text never leaves the device.
@Composable
fun translatedDescription(
    original: String?,
    canRequest: Boolean,
): String? {
    val translator = LocalDescriptionTranslator.current
    if (translator == null || original.isNullOrBlank()) return original
    if (canRequest) {
        val lifecycleOwner = LocalLifecycleOwner.current
        LaunchedEffect(translator, original, lifecycleOwner) {
            lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) { translator.keepTranslated(original) }
        }
    }
    val translations = translator.translations.collectAsStateWithLifecycle()
    val translation by remember(translations, original) { derivedStateOf { translations.value[original] } }
    return translation ?: original
}

@Composable
fun isBeingTranslated(original: String?): Boolean {
    val translator = LocalDescriptionTranslator.current ?: return false
    val pending = translator.pending.collectAsStateWithLifecycle()
    val isPending by remember(pending, original) { derivedStateOf { original in pending.value } }
    return isPending
}

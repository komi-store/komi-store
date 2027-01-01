package zed.rainxch.details.presentation.utils

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalUriHandler

@Composable
fun ProvideLanguageLinkInterceptor(
    onTranslate: (String) -> Unit,
    onClearTranslation: (() -> Unit)? = null,
    onOpenInternalMarkdown: ((String) -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    val defaultUriHandler = LocalUriHandler.current
    val customUriHandler =
        remember(defaultUriHandler, onTranslate, onClearTranslation, onOpenInternalMarkdown) {
            LanguageLinkHandler(defaultUriHandler, onTranslate, onClearTranslation, onOpenInternalMarkdown)
        }
    CompositionLocalProvider(
        LocalUriHandler provides customUriHandler,
        content = content,
    )
}

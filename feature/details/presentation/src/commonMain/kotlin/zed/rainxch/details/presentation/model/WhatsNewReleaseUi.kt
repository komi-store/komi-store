package zed.rainxch.details.presentation.model

import androidx.compose.runtime.Immutable

@Immutable
data class WhatsNewReleaseUi(
    val id: Long,
    val tagName: String,
    val publishedDate: String,
    val body: String?,
    val hasNotes: Boolean = false,
    val translation: TranslationState = TranslationState(),
    val translationError: WhatsNewError.TranslationFailed? = null,
)

package zed.rainxch.details.presentation.whatsnew

sealed interface DetailsWhatsNewAction {
    data object Retry : DetailsWhatsNewAction

    data class TranslateRelease(
        val releaseId: Long,
        val targetLanguageCode: String,
    ) : DetailsWhatsNewAction

    data class ToggleReleaseTranslation(
        val releaseId: Long,
    ) : DetailsWhatsNewAction

    data class ClearReleaseTranslation(
        val releaseId: Long,
    ) : DetailsWhatsNewAction

    data class ShowLanguagePicker(
        val releaseId: Long? = null,
    ) : DetailsWhatsNewAction

    data object DismissLanguagePicker : DetailsWhatsNewAction

    data class OnLanguageQueryChange(
        val query: String,
    ) : DetailsWhatsNewAction
}

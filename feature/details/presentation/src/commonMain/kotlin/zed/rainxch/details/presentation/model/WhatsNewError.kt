package zed.rainxch.details.presentation.model

sealed interface WhatsNewError {
    data object LoadFailed : WhatsNewError

    data object TranslationFailed : WhatsNewError
}

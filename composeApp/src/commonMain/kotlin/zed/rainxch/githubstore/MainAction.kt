package zed.rainxch.githubstore

import zed.rainxch.core.domain.model.appearance.AppPersonality

sealed interface MainAction {
    data object DismissRateLimitDialog : MainAction

    data object DismissSessionExpiredDialog : MainAction

    data class SelectOnboardingPersonality(
        val personality: AppPersonality,
    ) : MainAction

    data class CompleteThemeOnboarding(
        val personality: AppPersonality,
    ) : MainAction

    data object SkipThemeOnboarding : MainAction
}

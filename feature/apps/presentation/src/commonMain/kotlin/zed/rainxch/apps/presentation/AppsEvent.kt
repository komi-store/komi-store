package zed.rainxch.apps.presentation

import zed.rainxch.core.domain.use_cases.RemovedLibraryApp

sealed interface AppsEvent {
    data class ShowError(
        val message: String,
    ) : AppsEvent

    data class ShowSuccess(
        val message: String,
    ) : AppsEvent

    data class ShowRemovedFromLibrary(
        val message: String,
        val removed: RemovedLibraryApp,
    ) : AppsEvent

    data class NavigateToRepo(
        val repoId: Long,
        val sourceHost: String? = null,
        val owner: String? = null,
        val repo: String? = null,
        val packageName: String? = null,
    ) : AppsEvent

    data object NavigateToExternalImport : AppsEvent
}

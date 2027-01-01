package zed.rainxch.details.presentation

import zed.rainxch.core.domain.model.error.RefreshError
import zed.rainxch.core.domain.use_cases.RemovedLibraryApp

sealed interface DetailsEvent {
    data class OnOpenRepositoryInApp(
        val owner: String,
        val repo: String,
    ) : DetailsEvent

    data class OnMessage(
        val message: String,
    ) : DetailsEvent

    data class OnRemovedFromLibrary(
        val message: String,
        val removed: RemovedLibraryApp,
    ) : DetailsEvent

    data class OnRefreshError(
        val kind: RefreshError,
        val retryAfterSeconds: Long? = null,
    ) : DetailsEvent
}

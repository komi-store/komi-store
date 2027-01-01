package zed.rainxch.apps.presentation.model

import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.system.InstallFailureReason

sealed class UpdateState {
    data object Idle : UpdateState()

    data object CheckingUpdate : UpdateState()

    data object Downloading : UpdateState()

    data object Installing : UpdateState()

    data object Success : UpdateState()

    data class Error(
        val message: String,
        val installFailureReason: InstallFailureReason? = null,
        val failureCode: FailureCode? = null,
    ) : UpdateState()
}

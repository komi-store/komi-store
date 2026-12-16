package zed.rainxch.auth.data.network

import zed.rainxch.auth.domain.repository.RejectedKind
import zed.rainxch.core.data.scheduling.AdapterSignal
import zed.rainxch.core.data.scheduling.AuthControlSignalClassifier

sealed interface PatValidation {
    data object Valid : PatValidation

    data class Rejected(
        val kind: RejectedKind,
        val signal: AdapterSignal =
            AuthControlSignalClassifier.classifyCredentialRejection(),
    ) : PatValidation

    data class Unreachable(
        val reason: String,
        val signal: AdapterSignal = AdapterSignal.HardFail(reason, isConnectivityError = true),
    ) : PatValidation
}

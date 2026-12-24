package zed.rainxch.core.domain.model.update

import zed.rainxch.core.domain.update.UpdateAdvisory

data class UpdateCheckResult(
    val availability: UpdateAvailability,
    val reason: UpdateReason,
    val advisory: UpdateAdvisory? = null,
) {
    val missing: List<EvidenceGap>
        get() = (availability as? UpdateAvailability.Unknown)?.missing.orEmpty()

    val isUpdateAvailable: Boolean
        get() = availability is UpdateAvailability.UpdateAvailable
}

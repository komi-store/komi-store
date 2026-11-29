package zed.rainxch.core.domain.model.update

data class UpdateCheckOutcome(
    val availability: UpdateAvailability,
    val reason: UpdateReason,
) {
    val missing: List<EvidenceGap>
        get() = (availability as? UpdateAvailability.Unknown)?.missing.orEmpty()

    val isUpdateAvailable: Boolean
        get() = availability is UpdateAvailability.UpdateAvailable
}

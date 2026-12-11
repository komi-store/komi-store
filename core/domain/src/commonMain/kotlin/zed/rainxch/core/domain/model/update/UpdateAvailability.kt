package zed.rainxch.core.domain.model.update

sealed interface UpdateAvailability {
    data object UpToDate : UpdateAvailability

    data object UpdateAvailable : UpdateAvailability

    data class Unknown(
        val missing: List<EvidenceGap>,
    ) : UpdateAvailability
}

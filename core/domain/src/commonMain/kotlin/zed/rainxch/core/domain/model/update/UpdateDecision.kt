package zed.rainxch.core.domain.model.update

sealed interface UpdateAvailability {
    data object UpToDate : UpdateAvailability

    data object UpdateAvailable : UpdateAvailability

    data class Unknown(
        val missing: List<EvidenceGap>,
    ) : UpdateAvailability
}

enum class EvidenceField {
    VERSION,
    RELEASE_TIMESTAMP,
    ARTIFACT_DIGEST,
    RELEASE_KEY,
    ASSET_KEY,
    INSTALLED_VERSION,
}

data class EvidenceGap(
    val field: EvidenceField,
    val detail: String? = null,
)

enum class UpdateReason {
    VERSION_ADVANCED,
    SAME_VERSION_REPUBLISHED,
    PUBLISH_TIMESTAMP_ADVANCED,
    INSTALLED_FILE_MATCH,
    SKIPPED,
    UP_TO_DATE,
    INSUFFICIENT_EVIDENCE,
}

data class UpdateDecision(
    val availability: UpdateAvailability,
    val reason: UpdateReason,
    val adoptMatchedTag: Boolean = false,
    val skippedReleaseResolved: Boolean = false,
    val missing: List<EvidenceGap> = emptyList(),
)

data class UpdateCheckOutcome(
    val availability: UpdateAvailability,
    val reason: UpdateReason,
    val missing: List<EvidenceGap> = emptyList(),
) {
    val isUpdateAvailable: Boolean
        get() = availability is UpdateAvailability.UpdateAvailable
}

// The result of judging the release and asset a page shows. NotTracked means the package has no
// row or its checks are off, so nothing was read or written.
sealed interface RefreshedReleaseResult {
    data class Judged(
        val outcome: UpdateCheckOutcome,
    ) : RefreshedReleaseResult

    data object NotTracked : RefreshedReleaseResult
}

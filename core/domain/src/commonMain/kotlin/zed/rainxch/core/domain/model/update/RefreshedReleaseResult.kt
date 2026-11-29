package zed.rainxch.core.domain.model.update

// The result of judging the release and asset a page shows. NotTracked means the package has no
// row or its checks are off, so nothing was read or written.
sealed interface RefreshedReleaseResult {
    data class Judged(
        val outcome: UpdateCheckOutcome,
    ) : RefreshedReleaseResult

    data object NotTracked : RefreshedReleaseResult
}

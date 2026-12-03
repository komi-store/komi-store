package zed.rainxch.core.domain.diagnostics

data class UpdateIndicatorState(
    val outcome: String,
    val checkState: String,
)

fun projectUpdateIndicator(
    isPendingInstall: Boolean,
    updateCheckEnabled: Boolean,
    isUpdateAvailable: Boolean,
    updateCheckIncomplete: Boolean,
): UpdateIndicatorState {
    val checkState =
        when {
            !updateCheckEnabled -> "disabled"
            isUpdateAvailable -> "update"
            updateCheckIncomplete -> "unknown"
            else -> "upToDate"
        }
    val outcome =
        when {
            isPendingInstall -> "hidden"
            !updateCheckEnabled -> "hidden"
            isUpdateAvailable -> "visible"
            updateCheckIncomplete -> "unknown"
            else -> "hidden"
        }
    return UpdateIndicatorState(outcome = outcome, checkState = checkState)
}

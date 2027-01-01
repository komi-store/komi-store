package zed.rainxch.core.domain.scheduling

// The Library consumer reads these counts instead of assuming an empty or successful run. A
// per-package failure stays a failure in the summary; it is never flattened into "no update".
data class UpdateSummary(
    val results: List<PackageCheckResult>,
) {
    val total: Int get() = results.size

    val completed: Int get() = results.count { it.isCompleted() }

    val updated: Int get() = results.count { it.isUpdateAvailable() }

    val failed: Int get() = results.count { it.outcome is TaskOutcome.Failed }

    val cancelled: Int get() = results.count { it.outcome is TaskOutcome.Cancelled }

    private fun PackageCheckResult.isCompleted(): Boolean = outcome is TaskOutcome.Completed

    private fun PackageCheckResult.isUpdateAvailable(): Boolean =
        when (val result = outcome) {
            is TaskOutcome.Completed -> result.value.isUpdateAvailable
            else -> false
        }
}

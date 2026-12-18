package zed.rainxch.core.domain.scheduling

import zed.rainxch.core.domain.model.update.UpdateCheckResult

data class PackageCheckResult(
    val packageName: String,
    val outcome: TaskOutcome<UpdateCheckResult>,
)

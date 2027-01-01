package zed.rainxch.core.domain.use_cases

import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.system.ExternalDecisionSnapshot

data class RemovedLibraryApp(
    val row: InstalledApp,
    val decision: ExternalDecisionSnapshot?,
)

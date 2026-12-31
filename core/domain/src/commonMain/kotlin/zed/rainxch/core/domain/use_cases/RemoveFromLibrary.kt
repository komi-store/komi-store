package zed.rainxch.core.domain.use_cases

import zed.rainxch.core.domain.model.installation.isReallyInstalled
import zed.rainxch.core.domain.repository.ExternalImportRepository
import zed.rainxch.core.domain.repository.InstalledAppsRepository

// Returns null when there is nothing Undo could bring back.
suspend fun InstalledAppsRepository.removeFromLibrary(
    packageName: String,
    externalImportRepository: ExternalImportRepository,
): RemovedLibraryApp? {
    val row = getAppByPackage(packageName)
    row?.pendingInstallFilePath?.let { discardParkedInstall(packageName, it) }
    // Read it again: Undo must not bring back a row that still waits for the deleted file.
    val restorable = if (row.isReallyInstalled()) getAppByPackage(packageName) else null
    val decision = externalImportRepository.snapshotDecision(packageName)
    deleteInstalledApp(packageName)
    externalImportRepository.unlink(packageName)
    externalImportRepository.skipPackage(packageName, neverAsk = true)
    return restorable?.let { RemovedLibraryApp(it, decision) }
}

suspend fun InstalledAppsRepository.undoRemoveFromLibrary(
    removed: RemovedLibraryApp,
    externalImportRepository: ExternalImportRepository,
) {
    saveInstalledApp(removed.row)
    externalImportRepository.unlink(removed.row.packageName)
    removed.decision?.let { externalImportRepository.restoreDecision(it) }
}

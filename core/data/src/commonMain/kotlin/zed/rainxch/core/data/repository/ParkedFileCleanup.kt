package zed.rainxch.core.data.repository

import zed.rainxch.core.data.local.db.dao.InstalledAppDao
import zed.rainxch.core.data.update.UpdateStore
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.installation.ParkedInstallDisposal

internal enum class ParkedFileDisposal {
    Gone,
    Survived,
}

internal fun tryDeleteParkedFile(path: String): ParkedFileDisposal {
    val file = java.io.File(path)
    val deleted = runCatching { file.delete() }.getOrDefault(false)
    if (deleted) return ParkedFileDisposal.Gone
    return if (file.exists()) ParkedFileDisposal.Survived else ParkedFileDisposal.Gone
}

internal object ParkedFileCleanup {
    suspend fun discardParkedInstallRow(
        packageName: String,
        expectedPath: String?,
        installedAppsDao: InstalledAppDao,
        updateStore: UpdateStore,
        logger: KomiStoreLogger,
    ): ParkedInstallDisposal {
        if (expectedPath != null) {
            if (tryDeleteParkedFile(expectedPath) == ParkedFileDisposal.Survived) {
                logger.warn("Parked file for $packageName survived the discard; pointer kept")
                return ParkedInstallDisposal.Retained
            }
        }
        updateStore.writeUpdateState(packageName) {
            installedAppsDao.clearPendingInstallIfPathMatches(
                packageName = packageName,
                path = expectedPath,
            )
        }
        val remainingPath = installedAppsDao.getAppByPackage(packageName)?.pendingInstallFilePath
        return if (remainingPath != null) {
            logger.debug("Parked install for $packageName still names $remainingPath; row kept")
            ParkedInstallDisposal.Retained
        } else {
            logger.debug("Discarded parked install for $packageName (path=${expectedPath ?: "none"})")
            ParkedInstallDisposal.Discarded
        }
    }
}

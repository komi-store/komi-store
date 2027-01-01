package zed.rainxch.core.data.repository

import co.touchlab.kermit.Logger
import zed.rainxch.core.data.local.db.dao.InstalledAppDao
import zed.rainxch.core.data.local.db.dao.UpdateHistoryDao
import zed.rainxch.core.data.local.db.entities.InstalledAppEntity
import zed.rainxch.core.data.mappers.toDomain
import zed.rainxch.core.data.mappers.toEntity
import zed.rainxch.core.domain.model.installation.ParkedInstallDisposal
import zed.rainxch.core.domain.model.installation.PendingInstallResolution
import zed.rainxch.core.domain.model.installation.SystemPackageInfo
import zed.rainxch.core.domain.model.installation.clearInstall
import zed.rainxch.core.domain.model.installation.parkedBytesMatch
import zed.rainxch.core.domain.network.DigestVerifier
import zed.rainxch.core.domain.system.PackageMonitor
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock

// Test builds reuse one versionCode, so the bytes are the only proof a park landed: the parked
// digest is the strongest record, older parks fall back to their file, then to the release
// digest of the installed build.
internal class ParkedInstallSettler(
    private val dao: InstalledAppDao,
    private val packageMonitor: PackageMonitor,
    private val digestVerifier: DigestVerifier,
    private val discard: suspend (String, String?) -> ParkedInstallDisposal,
    // The transform runs on the row the store reads inside the transaction, so it sees the path
    // the discard just cleared and never writes the settled snapshot's stale fields back.
    private val rewriteRow: suspend (String, (InstalledAppEntity) -> InstalledAppEntity) -> Boolean,
    private val historyDao: UpdateHistoryDao? = null,
) {
    suspend fun settleIfInstalled(app: InstalledAppEntity): InstalledAppEntity {
        if (!app.isPendingInstall) return app
        val parkedPath = app.pendingInstallFilePath
        val system = packageMonitor.getInstalledPackageInfo(app.packageName)
        return when {
            parkedPath.isNullOrBlank() -> {
                clearDeadPark(app)
            }

            system != null && parkedBytesMatch(app, parkedPath, system) -> {
                settleFinishedPark(app, parkedPath, system)
            }

            else -> {
                app
            }
        }
    }

    // Settle the row first so installed* and history are committed without clearing the path;
    // then discard the APK so Retained files keep their path pointer for the next sync retry.
    @Suppress("TooGenericExceptionCaught")
    private suspend fun settleFinishedPark(
        app: InstalledAppEntity,
        parkedPath: String,
        system: SystemPackageInfo,
    ): InstalledAppEntity {
        val settledAt = system.lastUpdateTime ?: Clock.System.now().toEpochMilliseconds()
        settlePendingInstallRow(
            packageName = app.packageName,
            reached =
                PendingInstallResolution.Reached(
                    resolvedTag = app.pendingInstallVersion ?: app.latestVersion ?: system.versionName,
                    versionName = system.versionName,
                    versionCode = system.versionCode,
                    installedAt = system.lastUpdateTime,
                ),
            at = settledAt,
            rewriteRow = rewriteRow,
            historyDao = historyDao,
        )
        try {
            val _ = discard(app.packageName, parkedPath)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.w(e) { "Updates: could not discard the parked file for ${app.packageName}" }
        }
        Logger.i {
            "Updates: the parked build for ${app.packageName} is the installed one; settled"
        }
        return dao.getAppByPackage(app.packageName) ?: app
    }

    private suspend fun parkedBytesMatch(
        app: InstalledAppEntity,
        parkedPath: String,
        system: SystemPackageInfo,
    ): Boolean {
        val installedHash = system.apkPath?.let { hashOrNull(it) }
        val parkedDigest = app.pendingInstallAssetDigest
        val parkedFileHash = if (parkedDigest == null) hashOrNull(parkedPath) else null
        val releaseDigest =
            app.latestAssetDigest.takeIf {
                app.pendingInstallVersion == null || app.pendingInstallVersion == app.latestVersion
            }
        return parkedBytesMatch(
            installedHash = installedHash,
            parkedDigest = parkedDigest,
            parkedFileHash = parkedFileHash,
            releaseDigest = releaseDigest,
        )
    }

    private suspend fun clearDeadPark(app: InstalledAppEntity): InstalledAppEntity {
        val _ = rewriteRow(app.packageName) { current -> current.toDomain().clearInstall().toEntity() }
        return dao.getAppByPackage(app.packageName) ?: app
    }

    // Any hashing failure means "no proof", which must not crash the update check.
    @Suppress("TooGenericExceptionCaught")
    private suspend fun hashOrNull(path: String): String? =
        try {
            digestVerifier.computeSha256(path)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.w(e) { "Updates: could not hash $path" }
            null
        }
}

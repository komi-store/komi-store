package zed.rainxch.core.data.repository

import androidx.room.immediateTransaction
import androidx.room.useWriterConnection
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import zed.rainxch.core.data.local.db.AppDatabase
import zed.rainxch.core.data.local.db.dao.InstalledAppDao
import zed.rainxch.core.data.local.db.dao.UpdateHistoryDao
import zed.rainxch.core.data.local.db.entities.InstalledAppEntity
import zed.rainxch.core.data.local.db.entities.UpdateHistoryEntity
import zed.rainxch.core.data.mappers.toDomain
import zed.rainxch.core.data.mappers.toEntity
import zed.rainxch.core.data.network.isBackgroundRequestActive
import zed.rainxch.core.data.update.UpdateCheckMetadataCodec
import zed.rainxch.core.data.update.UpdateStore
import zed.rainxch.core.data.update.storedResult
import zed.rainxch.core.domain.diagnostics.DbWriteOutcome
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.diagnostics.NoOpDiagnosticReporter
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.model.account.github.GithubRelease
import zed.rainxch.core.domain.model.installation.InstallSource
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.installation.ParkedInstallDisposal
import zed.rainxch.core.domain.model.installation.PendingInstallResolution
import zed.rainxch.core.domain.model.installation.clearInstall
import zed.rainxch.core.domain.model.installation.confirmInstall
import zed.rainxch.core.domain.model.installation.hasPendingIdentity
import zed.rainxch.core.domain.model.installation.settleInstallFromSystem
import zed.rainxch.core.domain.model.installation.stageInstall
import zed.rainxch.core.domain.model.smart_detect.MatchingPreview
import zed.rainxch.core.domain.model.update.RefreshedReleaseResult
import zed.rainxch.core.domain.model.update.UpdateAvailability
import zed.rainxch.core.domain.model.update.UpdateCheckResult
import zed.rainxch.core.domain.model.update.UpdateReason
import zed.rainxch.core.domain.repository.InstalledAppsRepository
import zed.rainxch.core.domain.scheduling.TaskDemand
import zed.rainxch.core.domain.scheduling.TaskOutcome
import zed.rainxch.core.domain.scheduling.UpdateTasks
import zed.rainxch.core.domain.system.PackageMonitor
import zed.rainxch.core.domain.utils.ResolvedRelease
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random

@Suppress("LongParameterList", "TooManyFunctions", "TooGenericExceptionCaught")
class InstalledAppsRepositoryImpl internal constructor(
    private val database: AppDatabase,
    private val installedAppsDao: InstalledAppDao,
    private val historyDao: UpdateHistoryDao,
    private val updateStore: UpdateStore,
    private val windowCheckRunner: InstalledAppsWindowCheckRunner,
    private val updateTasks: UpdateTasks,
    private val logger: KomiStoreLogger,
    private val diagnosticReporter: DiagnosticReporter = NoOpDiagnosticReporter,
    private val packageMonitor: PackageMonitor? = null,
) : InstalledAppsRepository {
    internal val scheduledUpdates: UpdateTasks get() = updateTasks

    private companion object {
        const val HEX_RADIX = 16
    }

    override suspend fun <R> executeInTransaction(block: suspend () -> R): R =
        database.useWriterConnection { transactor ->
            transactor.immediateTransaction {
                block()
            }
        }

    override fun getAllInstalledApps(): Flow<List<InstalledApp>> =
        installedAppsDao
            .getAllInstalledApps()
            .map { it.map { app -> app.toDomain() } }

    override fun getAppsWithUpdates(): Flow<List<InstalledApp>> =
        installedAppsDao
            .getAppsWithUpdates()
            .map { it.map { app -> app.toDomain() } }

    override fun getUpdateCount(): Flow<Int> = installedAppsDao.getUpdateCount()

    override suspend fun getAppByPackage(packageName: String): InstalledApp? =
        installedAppsDao
            .getAppByPackage(packageName)
            ?.toDomain()

    override suspend fun getAppByRepoId(repoId: Long): InstalledApp? = installedAppsDao.getAppByRepoId(repoId)?.toDomain()

    override fun getAppByRepoIdAsFlow(repoId: Long): Flow<InstalledApp?> =
        installedAppsDao.getAppByRepoIdAsFlow(repoId).map { it?.toDomain() }

    override suspend fun getAppsByRepoId(repoId: Long): List<InstalledApp> = installedAppsDao.getAppsByRepoId(repoId).map { it.toDomain() }

    override fun getAppsByRepoIdAsFlow(repoId: Long): Flow<List<InstalledApp>> =
        installedAppsDao.getAppsByRepoIdAsFlow(repoId).map { list -> list.map { it.toDomain() } }

    override suspend fun isAppInstalled(repoId: Long): Boolean = installedAppsDao.getAppByRepoId(repoId) != null

    override suspend fun saveInstalledApp(app: InstalledApp) {
        updateStore.saveInstalledApp(app.toEntity())
    }

    override suspend fun deleteInstalledApp(packageName: String) {
        updateStore.delete(packageName)
    }

    override suspend fun getUpdateCheckResult(packageName: String): UpdateCheckResult? =
        installedAppsDao
            .getAppByPackage(packageName)
            ?.updateCheckMetadataJson
            ?.let(UpdateCheckMetadataCodec::decode)

    override suspend fun checkForUpdates(
        packageName: String,
        demand: TaskDemand?,
        userInitiated: Boolean,
    ): Boolean = checkForUpdatesResult(packageName, demand, userInitiated).isUpdateAvailable

    override suspend fun checkForUpdatesResult(
        packageName: String,
        demand: TaskDemand?,
        userInitiated: Boolean,
    ): UpdateCheckResult {
        val resolvedDemand =
            demand
                ?: if (currentCoroutineContext().isBackgroundRequestActive()) {
                    TaskDemand.NormalProgress
                } else {
                    TaskDemand.ForegroundNeeded
                }
        val handle = updateTasks.checkWindow(packageName, demand = resolvedDemand, userInitiated = userInitiated)
        return when (val outcome = handle.await()) {
            is TaskOutcome.Completed -> {
                outcome.value
            }

            is TaskOutcome.Failed -> {
                logger.warn("Update check for $packageName failed: ${outcome.error.reasonCode}")
                installedAppsDao.getAppByPackage(packageName)?.let(::storedResult) ?: upToDateResult()
            }

            TaskOutcome.Cancelled -> {
                installedAppsDao.getAppByPackage(packageName)?.let(::storedResult) ?: upToDateResult()
            }
        }
    }

    override suspend fun checkForUpdatesWithReleases(
        packageName: String,
        releases: List<GithubRelease>,
    ): Boolean = checkForUpdatesWithReleasesResult(packageName, releases).isUpdateAvailable

    // Unmanaged on purpose: caller-fed release windows keep their own evidence source.
    override suspend fun checkForUpdatesWithReleasesResult(
        packageName: String,
        releases: List<GithubRelease>,
    ): UpdateCheckResult = windowCheckRunner.checkUnmanagedWithReleases(packageName, releases)

    override suspend fun recordRefreshedRelease(
        packageName: String,
        release: GithubRelease,
        asset: GithubAsset,
    ): RefreshedReleaseResult = windowCheckRunner.recordRefreshedRelease(packageName, release, asset)

    override suspend fun resolveTrackedRelease(packageName: String): ResolvedRelease? = windowCheckRunner.resolveTrackedRelease(packageName)

    override suspend fun checkAllForUpdates(
        demand: TaskDemand,
        userInitiated: Boolean,
    ) {
        when (val outcome = updateTasks.checkAll(demand = demand, userInitiated = userInitiated).await()) {
            is TaskOutcome.Completed -> {
                val summary = outcome.value
                logger.info(
                    "Checked ${summary.total} apps: ${summary.updated} updates, " +
                        "${summary.failed} failures, ${summary.cancelled} cancelled",
                )
            }

            is TaskOutcome.Failed -> {
                logger.warn("Check all failed: ${outcome.error.reasonCode}")
            }

            TaskOutcome.Cancelled -> {
                logger.info("Check all cancelled")
            }
        }
    }

    override suspend fun updateAppVersion(
        packageName: String,
        newTag: String,
        newReleaseId: Long?,
        newAssetId: Long?,
        newAssetDigest: String?,
        newReleasePublishedAt: String?,
        newAssetName: String?,
        newAssetUrl: String?,
        newVersionName: String,
        newVersionCode: Long,
        signingFingerprint: String?,
        isPendingInstall: Boolean,
        pendingInstallFilePath: String?,
        startedAt: Long,
    ) {
        val app = installedAppsDao.getAppByPackage(packageName) ?: return

        logger.debug("Updating app version: $packageName from ${app.installedVersion} to $newTag (pending=$isPendingInstall)")

        if (isPendingInstall) {
            updateStore.rewriteRow(packageName) { current ->
                val domain = current.toDomain()
                domain
                    .stageInstall(
                        releaseId = newReleaseId,
                        assetId = newAssetId,
                        assetDigest = newAssetDigest,
                        releasePublishedAt = newReleasePublishedAt,
                        startedAt = startedAt,
                        pendingInstallVersionCode = newVersionCode.takeIf { it > 0L },
                    ).copy(
                        pendingInstallFilePath = pendingInstallFilePath ?: domain.pendingInstallFilePath,
                        pendingInstallVersion = newTag,
                        pendingInstallAssetName = newAssetName,
                    ).toEntity()
            }
            return
        }

        val now = System.currentTimeMillis()
        val settledAt = safeLastUpdateTime(packageName) ?: now
        historyDao.insertHistory(
            UpdateHistoryEntity(
                packageName = packageName,
                appName = app.appName,
                repoOwner = app.repoOwner,
                repoName = app.repoName,
                fromVersion = app.installedVersion,
                toVersion = newTag,
                updatedAt = now,
                updateSource = InstallSource.THIS_APP,
                success = true,
            ),
        )

        updateStore.rewriteRow(packageName) { current ->
            current
                .toDomain()
                .confirmInstall(
                    tag = newTag,
                    releaseId = newReleaseId,
                    assetId = newAssetId,
                    assetDigest = newAssetDigest,
                    releasePublishedAt = newReleasePublishedAt,
                    assetName = newAssetName,
                    assetUrl = newAssetUrl,
                    versionName = newVersionName,
                    versionCode = newVersionCode,
                    signingFingerprint = signingFingerprint,
                    at = settledAt,
                ).toEntity()
        }
    }

    override suspend fun clearInstallBinding(packageName: String) {
        updateStore.writeUpdateState(packageName) {
            installedAppsDao.clearInstallBinding(packageName)
        }
    }

    override suspend fun anchorInstallTimestampIfUnset(
        packageName: String,
        installedAt: Long,
    ) {
        installedAppsDao.anchorInstallTimestampIfUnset(packageName, installedAt)
    }

    override suspend fun updateApp(app: InstalledApp) {
        updateStore.rewriteRow(app.packageName) { app.toEntity() }
    }

    override suspend fun recordInstallHandoff(
        packageName: String,
        startedAt: Long,
    ) {
        updateStore.rewriteRow(packageName) { current ->
            if (!current.isPendingInstall) {
                current
            } else {
                current
                    .toDomain()
                    .stageInstall(
                        releaseId = current.pendingInstallReleaseId,
                        assetId = current.pendingInstallAssetId,
                        assetDigest = current.pendingInstallAssetDigest,
                        releasePublishedAt = current.pendingInstallReleasePublishedAt,
                        startedAt = startedAt,
                        pendingInstallVersionCode = current.pendingInstallVersionCode,
                    ).toEntity()
            }
        }
    }

    override suspend fun settleInstallFromEvent(
        packageName: String,
        tag: String,
        versionName: String,
        versionCode: Long,
        at: Long,
    ) {
        settlePendingInstallRow(
            packageName = packageName,
            reached =
                PendingInstallResolution.Reached(
                    resolvedTag = tag,
                    versionName = versionName,
                    versionCode = versionCode,
                    installedAt = at,
                ),
            at = at,
            rewriteRow = updateStore::rewriteRow,
            historyDao = historyDao,
        )
    }

    override suspend fun updateInstalledVersion(
        packageName: String,
        installedVersion: String,
        installedVersionName: String?,
        installedVersionCode: Long,
        isUpdateAvailable: Boolean,
    ) {
        updateStore.writeUpdateState(packageName) {
            installedAppsDao.updateInstalledVersion(
                packageName = packageName,
                installedVersion = installedVersion,
                installedVersionName = installedVersionName,
                installedVersionCode = installedVersionCode,
                isUpdateAvailable = isUpdateAvailable,
            )
        }
    }

    override suspend fun updateSigningFingerprint(
        packageName: String,
        signingFingerprint: String,
    ) {
        installedAppsDao.updateSigningFingerprint(packageName, signingFingerprint)
    }

    override suspend fun updatePendingStatus(
        packageName: String,
        isPending: Boolean,
    ) {
        updateStore.rewriteRow(packageName) { current ->
            val domain = current.toDomain()
            if (isPending) {
                domain.stageInstall(
                    releaseId = current.latestReleaseId,
                    assetId = current.latestAssetId,
                    assetDigest = current.latestAssetDigest,
                    releasePublishedAt = current.latestReleasePublishedAt,
                    startedAt = System.currentTimeMillis(),
                    pendingInstallVersionCode = current.latestVersionCode,
                )
            } else {
                domain.clearInstall()
            }.toEntity()
        }
    }

    override suspend fun setIncludePreReleases(
        packageName: String,
        enabled: Boolean,
    ) {
        updateStore.writeUpdateState(packageName) {
            installedAppsDao.updateIncludePreReleases(packageName, enabled)
        }
    }

    override suspend fun setUpdateCheckEnabled(
        packageName: String,
        enabled: Boolean,
    ) {
        val operationId = newDiagnosticOperationId()
        val updated = installedAppsDao.updateUpdateCheckEnabled(packageName, enabled)
        reportDbWrite(
            operationId = operationId,
            stage = "setUpdateCheckEnabled",
            writeKind = "updateCheckEnabled",
            affectedRows = updated,
        )
        if (enabled) {
            try {
                checkForUpdates(packageName, userInitiated = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warn("Failed to re-check after enabling update check for $packageName", e)
            }
        } else {
            updateStore.clearStoredUpdateState(packageName)
        }
    }

    override suspend fun setAssetFilter(
        packageName: String,
        regex: String?,
        fallbackToOlderReleases: Boolean,
    ) {
        val normalized = regex?.trim()?.takeIf { it.isNotEmpty() }
        updateStore.writeUpdateState(packageName) {
            installedAppsDao.updateAssetFilter(
                packageName = packageName,
                regex = normalized,
                fallback = fallbackToOlderReleases,
            )
        }

        try {
            checkForUpdates(packageName, userInitiated = true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn(
                "Saved new asset filter for $packageName but immediate re-check failed",
                e,
            )
        }
    }

    override suspend fun setDetectAssetRebuildsInRelease(
        packageName: String,
        enabled: Boolean,
    ) {
        updateStore.writeUpdateState(packageName) {
            installedAppsDao.updateDetectAssetRebuildsInRelease(packageName, enabled)
        }

        try {
            checkForUpdates(packageName, userInitiated = true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn(
                "Saved rebuild detection for $packageName but immediate re-check failed",
                e,
            )
        }
    }

    override suspend fun setPreferredVariant(
        packageName: String,
        variant: String?,
        tokens: String?,
        glob: String?,
        pickedIndex: Int?,
        siblingCount: Int?,
    ) {
        val normalizedVariant = variant?.trim()?.takeIf { it.isNotEmpty() }
        val normalizedTokens = tokens?.trim()?.takeIf { it.isNotEmpty() }
        val normalizedGlob = glob?.trim()?.takeIf { it.isNotEmpty() }
        updateStore.writeUpdateState(packageName) {
            installedAppsDao.updatePreferredVariant(
                packageName = packageName,
                variant = normalizedVariant,
                tokens = normalizedTokens,
                glob = normalizedGlob,
                pickedIndex = pickedIndex,
                siblingCount = siblingCount?.takeIf { it > 0 },
            )
        }

        try {
            checkForUpdates(packageName, userInitiated = true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn(
                "Saved new variant for $packageName but immediate re-check failed",
                e,
            )
        }
    }

    override suspend fun clearPreferredVariant(packageName: String) {
        setPreferredVariant(
            packageName = packageName,
            variant = null,
            tokens = null,
            glob = null,
            pickedIndex = null,
            siblingCount = null,
        )
    }

    override suspend fun setSkippedReleaseTag(
        packageName: String,
        tag: String?,
    ) {
        updateStore.writeUpdateState(packageName) {
            installedAppsDao.setSkippedReleaseTag(packageName, tag?.takeIf { it.isNotBlank() })
        }
    }

    override fun getAppsWithSkippedReleaseTag(): Flow<List<InstalledApp>> =
        installedAppsDao
            .getAppsWithSkippedReleaseTag()
            .map { it.map { entity -> entity.toDomain() } }

    override suspend fun setPendingInstallFilePath(
        packageName: String,
        path: String?,
        version: String?,
        assetName: String?,
    ) {
        updateStore.writeUpdateState(packageName) {
            installedAppsDao.updatePendingInstallFilePath(
                packageName = packageName,
                path = path,
                version = version,
                assetName = assetName,
            )
        }
    }

    override suspend fun stageInstall(
        packageName: String,
        path: String,
        version: String?,
        assetName: String?,
        releaseId: Long?,
        assetId: Long?,
        releasePublishedAt: String?,
        assetDigest: String?,
        versionCode: Long?,
    ) {
        updateStore.writeUpdateState(packageName) {
            installedAppsDao.stageInstall(
                packageName = packageName,
                path = path,
                version = version,
                assetName = assetName,
                releaseId = releaseId,
                assetId = assetId,
                releasePublishedAt = releasePublishedAt,
                digest = assetDigest,
                versionCode = versionCode,
            )
        }
    }

    override suspend fun discardParkedInstall(
        packageName: String,
        expectedPath: String?,
    ): ParkedInstallDisposal =
        ParkedFileCleanup.discardParkedInstallRow(
            packageName = packageName,
            expectedPath = expectedPath,
            installedAppsDao = installedAppsDao,
            updateStore = updateStore,
            logger = logger,
        )

    override suspend fun previewMatchingAssets(
        owner: String,
        repo: String,
        regex: String?,
        includePreReleases: Boolean,
        fallbackToOlderReleases: Boolean,
    ): MatchingPreview =
        windowCheckRunner.previewMatchingAssets(
            owner = owner,
            repo = repo,
            regex = regex,
            includePreReleases = includePreReleases,
            fallbackToOlderReleases = fallbackToOlderReleases,
        )

    private fun upToDateResult(): UpdateCheckResult = UpdateCheckResult(UpdateAvailability.UpToDate, UpdateReason.UP_TO_DATE)

    @Suppress("TooGenericExceptionCaught")
    private suspend fun safeLastUpdateTime(packageName: String): Long? =
        try {
            packageMonitor?.getInstalledPackageInfo(packageName)?.lastUpdateTime
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }

    private fun newDiagnosticOperationId(): String = Random.nextLong().toULong().toString(HEX_RADIX)

    private fun reportDbWrite(
        operationId: String,
        stage: String,
        writeKind: String,
        affectedRows: Int,
    ) {
        diagnosticReporter.report(
            DbWriteOutcome(
                outcome = if (affectedRows > 0) "committed" else "noWrite",
                severity = DiagnosticSeverity.INFO,
                writeKind = writeKind,
                commitStatus = if (affectedRows > 0) "committed" else "noWrite",
                operationId = operationId,
                affectedRows = affectedRows.toLong(),
                stage = stage,
            ),
        )
    }
}

internal suspend fun settlePendingInstallRow(
    packageName: String,
    reached: PendingInstallResolution.Reached,
    at: Long,
    rewriteRow: suspend (String, (InstalledAppEntity) -> InstalledAppEntity) -> Boolean,
    historyDao: UpdateHistoryDao?,
) {
    var historyRecord: UpdateHistoryEntity? = null
    rewriteRow(packageName) { current ->
        val domain = current.toDomain()
        if (!domain.isPendingInstall && !domain.hasPendingIdentity) {
            return@rewriteRow current
        }
        val settled = domain.settleInstallFromSystem(reached, at = at)
        if (domain.isPendingInstall &&
            domain.installedVersion.isNotBlank() &&
            domain.installedVersion != settled.installedVersion
        ) {
            historyRecord =
                UpdateHistoryEntity(
                    packageName = packageName,
                    appName = domain.appName,
                    repoOwner = domain.repoOwner,
                    repoName = domain.repoName,
                    fromVersion = domain.installedVersion,
                    toVersion = settled.installedVersion,
                    updatedAt = at,
                    updateSource = InstallSource.THIS_APP,
                    success = true,
                )
        }
        settled.toEntity()
    }
    val record = historyRecord
    if (record != null && historyDao != null) {
        historyDao.insertHistory(record)
    }
}

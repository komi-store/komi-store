package zed.rainxch.core.data.repository

import androidx.room.immediateTransaction
import androidx.room.useWriterConnection
import io.ktor.client.HttpClient
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import zed.rainxch.core.data.local.db.AppDatabase
import zed.rainxch.core.data.local.db.dao.InstalledAppDao
import zed.rainxch.core.data.local.db.dao.UpdateHistoryDao
import zed.rainxch.core.data.local.db.entities.InstalledAppEntity
import zed.rainxch.core.data.local.db.entities.UpdateHistoryEntity
import zed.rainxch.core.data.mappers.toDomain
import zed.rainxch.core.data.mappers.toEntity
import zed.rainxch.core.data.mappers.toReleaseWindow
import zed.rainxch.core.data.mappers.toUpdateCheckWindow
import zed.rainxch.core.data.network.GitHubClientProvider
import zed.rainxch.core.data.update.UpdateCheckMetadataCodec
import zed.rainxch.core.data.update.UpdateGateway
import zed.rainxch.core.data.update.UpdateSnapshot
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
import zed.rainxch.core.domain.model.installation.clearInstall
import zed.rainxch.core.domain.model.installation.confirmInstall
import zed.rainxch.core.domain.model.installation.settleInstallFromEvent
import zed.rainxch.core.domain.model.installation.stageInstall
import zed.rainxch.core.domain.model.smart_detect.MatchingPreview
import zed.rainxch.core.domain.model.update.RefreshedReleaseResult
import zed.rainxch.core.domain.model.update.UpdateAvailability
import zed.rainxch.core.domain.model.update.UpdateCheckResult
import zed.rainxch.core.domain.model.update.UpdateReason
import zed.rainxch.core.domain.network.DigestVerifier
import zed.rainxch.core.domain.repository.InstalledAppsRepository
import zed.rainxch.core.domain.system.Installer
import zed.rainxch.core.domain.system.PackageMonitor
import zed.rainxch.core.domain.utils.AssetFilter
import zed.rainxch.core.domain.utils.ResolvedRelease
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random

@Suppress("LongParameterList", "LargeClass")
class InstalledAppsRepositoryImpl(
    private val database: AppDatabase,
    private val installedAppsDao: InstalledAppDao,
    private val historyDao: UpdateHistoryDao,
    private val installer: Installer,
    private val clientProvider: GitHubClientProvider,
    private val backendApiClient: zed.rainxch.core.data.network.BackendApiClient,
    private val forgejoClientRegistry: zed.rainxch.core.data.network.ForgejoClientRegistry,
    private val packageMonitor: PackageMonitor,
    private val digestVerifier: DigestVerifier,
    private val logger: KomiStoreLogger,
    private val diagnosticReporter: DiagnosticReporter = NoOpDiagnosticReporter,
) : InstalledAppsRepository {
    private val updateStore = UpdateStore(database, diagnosticReporter)

    private val parkedInstallSettler =
        ParkedInstallSettler(
            dao = installedAppsDao,
            packageMonitor = packageMonitor,
            digestVerifier = digestVerifier,
            discard = { packageName, path -> discardParkedInstall(packageName, path) },
            rewriteRow = updateStore::rewriteRow,
        )

    private val updateGateway =
        UpdateGateway(
            installedAppsDao = installedAppsDao,
            packageMonitor = packageMonitor,
            digestVerifier = digestVerifier,
            installer = installer,
            store = updateStore,
            logger = logger.withTag("UpdateGateway"),
            reporter = diagnosticReporter,
        )

    private val checkAllMutex = Mutex()

    private val httpClient: HttpClient get() = clientProvider.client

    private companion object {
        const val RELEASE_WINDOW = 50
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

    private suspend fun fetchReleaseWindow(
        owner: String,
        repo: String,
        includePreReleases: Boolean,
        sourceHost: String? = null,
    ): List<GithubRelease> {
        if (sourceHost != null) {
            return fetchForgejoReleaseWindow(sourceHost, owner, repo, includePreReleases)
        }
        val backendResult = backendApiClient.getReleases(owner, repo, perPage = RELEASE_WINDOW)
        val backendReleases =
            backendResult.fold(
                onSuccess = { it },
                onFailure = { error ->
                    if (!zed.rainxch.core.data.network
                            .shouldFallbackToGithubOrRethrow(error)
                    ) {
                        return emptyList()
                    }
                    null
                },
            )
        if (backendReleases != null) {
            return backendReleases.toReleaseWindow(includePreReleases)
        }

        return fetchGithubReleaseWindow(httpClient, owner, repo, includePreReleases, RELEASE_WINDOW)
    }

    override suspend fun getUpdateCheckResult(packageName: String): UpdateCheckResult? =
        installedAppsDao
            .getAppByPackage(packageName)
            ?.updateCheckMetadataJson
            ?.let(UpdateCheckMetadataCodec::decode)

    override suspend fun checkForUpdates(packageName: String): Boolean = checkForUpdatesResult(packageName).isUpdateAvailable

    override suspend fun checkForUpdatesResult(packageName: String): UpdateCheckResult =
        checkEnabledApp(
            packageName = packageName,
            recordUnmatched = true,
            operationId = newDiagnosticOperationId(),
        ) { app ->
            fetchReleaseWindow(
                owner = app.repoOwner,
                repo = app.repoName,
                includePreReleases = app.includePreReleases,
                sourceHost = app.sourceHost,
            )
        }

    override suspend fun checkForUpdatesWithReleases(
        packageName: String,
        releases: List<GithubRelease>,
    ): Boolean = checkForUpdatesWithReleasesResult(packageName, releases).isUpdateAvailable

    override suspend fun checkForUpdatesWithReleasesResult(
        packageName: String,
        releases: List<GithubRelease>,
    ): UpdateCheckResult =
        checkEnabledApp(
            packageName = packageName,
            recordUnmatched = false,
            operationId = newDiagnosticOperationId(),
        ) { app ->
            releases.toUpdateCheckWindow(
                includePreReleases = app.includePreReleases,
                limit = RELEASE_WINDOW,
            )
        }

    // The Details page names the pair it shows, so neither the window lookup nor its filter runs,
    // and the gateway never touches the installed file: the judgement sees what the row recorded.
    override suspend fun recordRefreshedRelease(
        packageName: String,
        release: GithubRelease,
        asset: GithubAsset,
    ): RefreshedReleaseResult {
        val snapshot = updateStore.snapshot(packageName)
        return if (snapshot == null || !snapshot.app.updateCheckEnabled) {
            RefreshedReleaseResult.NotTracked
        } else {
            RefreshedReleaseResult.Judged(
                updateGateway.checkForced(
                    snapshot = snapshot,
                    release = release,
                    asset = asset,
                    operationId = newDiagnosticOperationId(),
                ),
            )
        }
    }

    // The snapshot carries the row and the fence revision read together, so a write that lands
    // while the network call is in flight makes this check lose its compare-and-set instead of
    // letting it overwrite the row it read before that write.
    private suspend fun settleSnapshot(stored: InstalledAppEntity): UpdateSnapshot? {
        val settled =
            try {
                parkedInstallSettler.settleIfInstalled(stored)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Failed to settle a parked install for ${stored.packageName}", e)
                stored
            }
        return updateStore.snapshot(settled.packageName)
    }

    private suspend fun checkEnabledApp(
        packageName: String,
        recordUnmatched: Boolean,
        operationId: String,
        window: suspend (InstalledAppEntity) -> List<GithubRelease>,
    ): UpdateCheckResult {
        val stored = installedAppsDao.getAppByPackage(packageName)
        return when {
            stored == null -> UpdateCheckResult(UpdateAvailability.UpToDate, UpdateReason.UP_TO_DATE)
            !stored.updateCheckEnabled -> UpdateCheckResult(UpdateAvailability.UpToDate, UpdateReason.UP_TO_DATE)
            else -> checkStoredApp(stored, packageName, recordUnmatched, operationId, window)
        }
    }

    private suspend fun checkStoredApp(
        stored: InstalledAppEntity,
        packageName: String,
        recordUnmatched: Boolean,
        operationId: String,
        window: suspend (InstalledAppEntity) -> List<GithubRelease>,
    ): UpdateCheckResult {
        val snapshot = settleSnapshot(stored) ?: return UpdateCheckResult(UpdateAvailability.UpToDate, UpdateReason.UP_TO_DATE)
        return try {
            val releases = window(snapshot.app)
            updateGateway.check(snapshot, releases, recordUnmatched, operationId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error("Failed to check updates for $packageName", e)
            updateStore.markChecked(packageName)
            storedResult(snapshot.app)
        }
    }

    override suspend fun resolveTrackedRelease(packageName: String): ResolvedRelease? {
        val app = installedAppsDao.getAppByPackage(packageName) ?: return null

        // The dead URL came from the backend's stale release copy, so the fallback must read the
        // host itself instead of asking the same backend again.
        val releases =
            if (app.sourceHost != null) {
                fetchForgejoReleaseWindow(app.sourceHost, app.repoOwner, app.repoName, app.includePreReleases)
            } else {
                fetchGithubReleaseWindow(httpClient, app.repoOwner, app.repoName, app.includePreReleases, RELEASE_WINDOW)
            }

        if (releases.isEmpty()) return null

        return updateGateway.resolveTrackedRelease(app, releases)
    }

    override suspend fun checkAllForUpdates() {
        // App start, Library and the background worker can ask at once; a run already in
        // flight answers all of them.
        if (checkAllMutex.isLocked) {
            checkAllMutex.withLock { }
            return
        }
        checkAllMutex.withLock {
            val apps = installedAppsDao.getAllInstalledApps().first()
            apps.forEach { app ->
                if (app.updateCheckEnabled) {
                    try {
                        checkForUpdates(app.packageName)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logger.warn("Failed to check updates for ${app.packageName}", e)
                    }
                }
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
    ) {
        val app = installedAppsDao.getAppByPackage(packageName) ?: return

        logger.debug("Updating app version: $packageName from ${app.installedVersion} to $newTag")

        historyDao.insertHistory(
            UpdateHistoryEntity(
                packageName = packageName,
                appName = app.appName,
                repoOwner = app.repoOwner,
                repoName = app.repoName,
                fromVersion = app.installedVersion,
                toVersion = newTag,
                updatedAt = System.currentTimeMillis(),
                updateSource = InstallSource.THIS_APP,
                success = true,
            ),
        )

        // The install is a fact that invalidates every in-flight check, and the row it lands on is
        // rebuilt from the row the store reads inside the transaction.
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
                    isPending = isPendingInstall,
                    at = System.currentTimeMillis(),
                ).toEntity()
        }
    }

    override suspend fun clearInstallBinding(packageName: String) {
        updateStore.writeUpdateState(packageName) {
            installedAppsDao.clearInstallBinding(packageName)
        }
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
        updateStore.rewriteRow(packageName) { current ->
            current
                .toDomain()
                .settleInstallFromEvent(
                    tag = tag,
                    versionName = versionName,
                    versionCode = versionCode,
                    at = at,
                ).toEntity()
        }
    }

    override suspend fun updateInstalledVersion(
        packageName: String,
        installedVersion: String,
        installedVersionName: String?,
        installedVersionCode: Long,
        isUpdateAvailable: Boolean,
    ) {
        // An install event changes update state outside a check; the store advances the fence in
        // the same transaction so an in-flight check loses instead of overwriting the observation.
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
                checkForUpdates(packageName)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warn("Failed to re-check after enabling update check for $packageName", e)
            }
        } else {
            updateStore.clearStoredUpdateState(packageName)
        }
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
            checkForUpdates(packageName)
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
            checkForUpdates(packageName)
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
            checkForUpdates(packageName)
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

    override suspend fun previewMatchingAssets(
        owner: String,
        repo: String,
        regex: String?,
        includePreReleases: Boolean,
        fallbackToOlderReleases: Boolean,
    ): MatchingPreview {
        val parseResult = AssetFilter.parse(regex)
        if (parseResult != null && parseResult.isFailure) {
            return MatchingPreview(
                release = null,
                matchedAssets = emptyList(),
                regexError = parseResult.exceptionOrNull()?.message,
            )
        }
        val filter = parseResult?.getOrNull()

        val releases = fetchReleaseWindow(owner, repo, includePreReleases)
        if (releases.isEmpty()) {
            return MatchingPreview(release = null, matchedAssets = emptyList())
        }

        val candidates =
            if (filter != null && !fallbackToOlderReleases) {
                releases.take(1)
            } else {
                releases
            }

        for (release in candidates) {
            val installableForPlatform =
                release.assets.filter { installer.isAssetInstallable(it.name) }
            val matched =
                if (filter == null) {
                    installableForPlatform
                } else {
                    installableForPlatform.filter { filter.matches(it.name) }
                }
            if (matched.isNotEmpty()) {
                return MatchingPreview(release = release, matchedAssets = matched)
            }
        }

        return MatchingPreview(
            release = releases.firstOrNull(),
            matchedAssets = emptyList(),
        )
    }

    private suspend fun fetchForgejoReleaseWindow(
        host: String,
        owner: String,
        repo: String,
        includePreReleases: Boolean,
    ): List<GithubRelease> {
        val client = forgejoClientRegistry.clientFor(host)
        return try {
            val releases =
                client.getReleases(owner, repo, perPage = RELEASE_WINDOW).getOrNull()
                    ?: return emptyList()
            releases.toReleaseWindow(includePreReleases)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error("Forgejo fetch failed for $host/$owner/$repo", e)
            emptyList()
        }
    }
}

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

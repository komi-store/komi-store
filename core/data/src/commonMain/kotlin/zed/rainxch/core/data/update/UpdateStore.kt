package zed.rainxch.core.data.update

import androidx.room.immediateTransaction
import androidx.room.useWriterConnection
import zed.rainxch.core.data.local.db.AppDatabase
import zed.rainxch.core.data.local.db.dao.InstalledAppDao
import zed.rainxch.core.data.local.db.dao.adoptMatchedTag
import zed.rainxch.core.data.local.db.entities.InstalledAppEntity
import zed.rainxch.core.domain.diagnostics.DbWriteOutcome
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.diagnostics.NoOpDiagnosticReporter
import zed.rainxch.core.domain.diagnostics.UpdateApplyOutcome
import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.model.account.github.GithubRelease
import zed.rainxch.core.domain.model.installation.ArtifactDigest
import zed.rainxch.core.domain.model.update.UpdateAvailability
import zed.rainxch.core.domain.model.update.UpdateCheckResult
import zed.rainxch.core.domain.model.update.UpdateReason
import zed.rainxch.core.domain.update.UpdateVerdict
import zed.rainxch.core.domain.utils.VersionMath

// The row a check judges, together with the fence revision it read in the same transaction.
// Reading both at once is what stops a write that lands during the network call from being
// overwritten by the check that started before it.
internal data class UpdateSnapshot(
    val app: InstalledAppEntity,
    val revision: Long,
)

// The release and asset a check decided on.
internal data class ReleaseMatch(
    val release: GithubRelease,
    val asset: GithubAsset,
)

internal data class ClaimedVariantPin(
    val variant: String?,
    val tokens: String?,
    val glob: String?,
    val pickedIndex: Int?,
    val siblingCount: Int?,
)

// What a check decided, ready to commit under the revision its snapshot carried. The provenance
// fields are repairs the evidence proved but must only land together with the write.
internal sealed interface UpdateWrite {
    data class Known(
        val match: ReleaseMatch,
        val verdict: UpdateVerdict.Decision,
        val outcome: UpdateCheckResult,
        val backfilledPublishedAt: String? = null,
        val provenDigest: String? = null,
        val provenInstalledAt: Long? = null,
        val provenAssetName: String? = null,
        val localOnlyDigest: String? = null,
        val localOnlyInstalledAt: Long? = null,
        val claimedVariant: ClaimedVariantPin? = null,
    ) : UpdateWrite

    data class Unverified(
        val outcome: UpdateCheckResult,
    ) : UpdateWrite

    // No release in the window matches. It still settles the update flag through the fence.
    data object Unmatched : UpdateWrite
}

private fun UpdateWrite.kind(): String =
    when (this) {
        is UpdateWrite.Known -> "updateKnown"
        is UpdateWrite.Unverified -> "updateUnverified"
        UpdateWrite.Unmatched -> "updateUnmatched"
    }

// A window check reports the preferred-variant staleness it observed. A forced selection names
// its own release and asset, so it says nothing about the preferred variant and leaves it alone.
internal sealed interface VariantReport {
    data object Keep : VariantReport

    data class Observed(
        val wasLost: Boolean,
    ) : VariantReport
}

@Suppress("TooManyFunctions")
internal class UpdateStore(
    private val database: AppDatabase,
    private val reporter: DiagnosticReporter = NoOpDiagnosticReporter,
) {
    private val installedAppsDao: InstalledAppDao = database.installedAppDao
    private val fenceDao = database.updateFenceDao

    suspend fun snapshot(packageName: String): UpdateSnapshot? =
        inTransaction {
            installedAppsDao.getAppByPackage(packageName)?.let { app ->
                UpdateSnapshot(app = app, revision = fenceDao.revisionOf(packageName))
            }
        }

    // The compare-and-set and the row write are one transaction: a check that read an older
    // revision leaves the row to the winner instead of overwriting it.
    @Suppress("LongMethod", "TooGenericExceptionCaught")
    suspend fun commit(
        snapshot: UpdateSnapshot,
        write: UpdateWrite,
        variantReport: VariantReport,
        operationId: String = "test-operation",
        attemptId: String = "1",
        stage: String = "commit",
    ): Boolean {
        val writeKind = write.kind()
        var commitStatus = "unknown"
        var reasonCode: String? = null
        val applied =
            try {
                inTransaction {
                    val app = snapshot.app
                    // A deleted package cannot win the fence, and its row must not come back through
                    // an update-metadata write.
                    val current = installedAppsDao.getAppByPackage(app.packageName)
                    if (current == null) {
                        commitStatus = "rowMissing"
                        reasonCode = "rowMissing"
                        return@inTransaction false
                    }
                    // Checks switched off after the snapshot was read are the user's decision: an
                    // in-flight check must not write its observation back over it.
                    if (!current.updateCheckEnabled) {
                        commitStatus = "checkDisabled"
                        reasonCode = "checkDisabled"
                        return@inTransaction false
                    }
                    if (!fenceDao.advance(app.packageName, snapshot.revision)) {
                        commitStatus = "casMiss"
                        reasonCode = "casMiss"
                        return@inTransaction false
                    }
                    val wrote =
                        when (write) {
                            is UpdateWrite.Known -> {
                                commitKnown(app, write, variantReport)
                            }

                            is UpdateWrite.Unverified -> {
                                commitUnverified(app, write.outcome)
                            }

                            UpdateWrite.Unmatched -> {
                                installedAppsDao.clearUpdateFlagKeepBaseline(
                                    app.packageName,
                                    System.currentTimeMillis(),
                                    UpdateCheckMetadataCodec.encode(
                                        UpdateCheckResult(UpdateAvailability.UpToDate, UpdateReason.UP_TO_DATE),
                                        current.updateCheckMetadataJson,
                                    ),
                                ) > 0
                            }
                        }
                    if (wrote) {
                        commitStatus = "committed"
                    } else {
                        commitStatus = "noWrite"
                        reasonCode = "rowWriteMiss"
                    }
                    wrote
                }
            } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                throw e
            } catch (e: Exception) {
                reportWrite(
                    operationId = operationId,
                    attemptId = attemptId,
                    stage = stage,
                    writeKind = writeKind,
                    commitStatus = "failed",
                    reasonCode = e::class.simpleName,
                    applied = false,
                    severity = DiagnosticSeverity.ERROR,
                )
                throw e
            }

        reportWrite(
            operationId = operationId,
            attemptId = attemptId,
            stage = stage,
            writeKind = writeKind,
            commitStatus = commitStatus,
            reasonCode = reasonCode,
            applied = applied,
            severity = DiagnosticSeverity.INFO,
        )
        return applied
    }

    @Suppress("LongParameterList")
    private fun reportWrite(
        operationId: String,
        attemptId: String,
        stage: String,
        writeKind: String,
        commitStatus: String,
        reasonCode: String?,
        applied: Boolean,
        severity: DiagnosticSeverity,
    ) {
        reporter.report(
            DbWriteOutcome(
                outcome =
                    when {
                        severity == DiagnosticSeverity.ERROR -> "failed"
                        applied -> "committed"
                        else -> "noWrite"
                    },
                severity = severity,
                writeKind = writeKind,
                commitStatus = commitStatus,
                operationId = operationId,
                reasonCode = reasonCode,
                affectedRows = if (applied) 1L else 0L,
                stage = stage,
                attemptId = attemptId,
            ),
        )
        reporter.report(
            UpdateApplyOutcome(
                outcome =
                    when {
                        severity == DiagnosticSeverity.ERROR -> "failed"
                        applied -> "applied"
                        commitStatus == "casMiss" -> "superseded"
                        else -> "notApplied"
                    },
                severity = severity,
                applyKind = writeKind,
                writeStatus = commitStatus,
                operationId = operationId,
                stage = stage,
                attemptId = attemptId,
                reasonCode = reasonCode,
            ),
        )
    }

    // Every write that changes the stored update state advances the fence as an install fact, so
    // an in-flight check loses its compare-and-set instead of overwriting the observation.
    suspend fun saveInstalledApp(app: InstalledAppEntity) {
        inTransaction {
            installedAppsDao.insertApp(app)
            fenceDao.advanceForInstall(app.packageName)
        }
    }

    suspend fun writeUpdateState(
        packageName: String,
        block: suspend () -> Unit,
    ) {
        inTransaction {
            if (installedAppsDao.getAppByPackage(packageName) != null) {
                block()
                fenceDao.advanceForInstall(packageName)
            }
        }
    }

    // Read, transform and write one row in one transaction, so a full-row save carries no stale
    // fields from before the transaction started. A transform that leaves the update flag and the
    // installed version alone keeps the stored observation: the typed outcome describes it, and a
    // row rebuilt from the domain model carries no outcome of its own.
    suspend fun rewriteRow(
        packageName: String,
        transform: (InstalledAppEntity) -> InstalledAppEntity,
    ): Boolean =
        inTransaction {
            val current = installedAppsDao.getAppByPackage(packageName)
            if (current == null) {
                false
            } else {
                val next = transform(current)
                val metadata =
                    next.updateCheckMetadataJson ?: current.updateCheckMetadataJson.takeIf {
                        current.isUpdateAvailable == next.isUpdateAvailable &&
                            current.installedVersion == next.installedVersion
                    }
                installedAppsDao.updateApp(next.copy(updateCheckMetadataJson = metadata))
                fenceDao.advanceForInstall(packageName)
                true
            }
        }

    // Disabling checks throws the stored snapshot away; the fence advance keeps an in-flight check
    // from writing it back.
    suspend fun markChecked(packageName: String) {
        inTransaction {
            if (installedAppsDao.getAppByPackage(packageName) == null) return@inTransaction
            installedAppsDao.updateLastChecked(packageName, System.currentTimeMillis())
            fenceDao.advanceForInstall(packageName)
        }
    }

    suspend fun clearStoredUpdateState(packageName: String) {
        writeUpdateState(packageName) {
            installedAppsDao.clearUpdateCheckMetadata(packageName, System.currentTimeMillis())
        }
    }

    // The row and its durable identity leave together, so a check that started before the delete
    // cannot leave a fence behind for a package nobody tracks.
    suspend fun delete(packageName: String) {
        inTransaction {
            installedAppsDao.deleteByPackageName(packageName)
            fenceDao.delete(packageName)
        }
    }

    private suspend fun <R> inTransaction(block: suspend () -> R): R =
        database.useWriterConnection { writer ->
            writer.immediateTransaction { block() }
        }

    private suspend fun commitUnverified(
        app: InstalledAppEntity,
        outcome: UpdateCheckResult,
    ): Boolean =
        installedAppsDao.updateCheckMetadata(
            packageName = app.packageName,
            updateCheckMetadataJson = UpdateCheckMetadataCodec.encode(outcome, app.updateCheckMetadataJson),
            timestamp = System.currentTimeMillis(),
        ) > 0

    private suspend fun commitKnown(
        app: InstalledAppEntity,
        write: UpdateWrite.Known,
        variantReport: VariantReport,
    ): Boolean {
        val matchedRelease = write.match.release
        val matchedAsset = write.match.asset
        val verdict = write.verdict
        val canonicalMatchedDigest = ArtifactDigest.canonical(matchedAsset.digest)
        val latestVersionCode = resolveLatestVersionCode(app, matchedRelease, matchedAsset, canonicalMatchedDigest)

        val now = System.currentTimeMillis()
        val written =
            installedAppsDao.updateVersionInfo(
                packageName = app.packageName,
                available = verdict.isUpdateAvailable,
                version = matchedRelease.tagName,
                assetName = matchedAsset.name,
                assetUrl = matchedAsset.downloadUrl,
                assetSize = matchedAsset.size,
                releaseId = matchedRelease.id,
                assetId = matchedAsset.id,
                assetDigest = canonicalMatchedDigest,
                releaseNotes = matchedRelease.description ?: "",
                timestamp = now,
                latestVersionName = matchedRelease.tagName,
                latestVersionCode = latestVersionCode,
                latestReleasePublishedAt = matchedRelease.publishedAt,
                updateCheckMetadataJson = UpdateCheckMetadataCodec.encode(write.outcome, app.updateCheckMetadataJson),
            )
        if (written == 0) return false

        if (verdict.skipBecameStale) {
            installedAppsDao.setSkippedReleaseTag(app.packageName, null)
        }

        val shouldAdoptTag =
            UpdateVerdict.shouldAdoptMatchedTag(
                codesAlreadyMatch = verdict.codesAlreadyMatch,
                installedTag = app.installedVersion,
                matchedTag = matchedRelease.tagName,
                deviceRunsMatchedRelease = verdict.deviceRunsMatchedRelease,
                identityContradicts = identityContradicts(app, matchedAsset),
            )
        reconcileInstalledProvenance(
            app = app,
            write = write,
            matchedRelease = matchedRelease,
            matchedAsset = matchedAsset,
            isUpdateAvailable = verdict.isUpdateAvailable,
            shouldAdoptTag = shouldAdoptTag,
            now = now,
        )

        if (variantReport is VariantReport.Observed && variantReport.wasLost != app.preferredVariantStale) {
            installedAppsDao.updateVariantStaleness(app.packageName, variantReport.wasLost)
        }
        return true
    }

    private fun resolveLatestVersionCode(
        app: InstalledAppEntity,
        matchedRelease: GithubRelease,
        matchedAsset: GithubAsset,
        canonicalMatchedDigest: String?,
    ): Long? {
        val assetChanged =
            VersionMath.assetBuildChanged(
                matchedReleaseId = matchedRelease.id,
                matchedAssetId = matchedAsset.id,
                matchedDigest = canonicalMatchedDigest,
                matchedSize = matchedAsset.size,
                storedReleaseId = app.latestReleaseId,
                storedAssetId = app.latestAssetId,
                storedDigest = app.latestAssetDigest,
                storedSize = app.latestAssetSize,
            )
        return if (matchedRelease.tagName == app.latestVersion && !assetChanged) app.latestVersionCode else null
    }

    // The tag and the identity of the installed build move together or not at all. A proven digest
    // rebinds every provenance field; a row that proves nothing but carries no identity at all may
    // still adopt the tag; anything else only backfills the publish time the window resolved.
    @Suppress("LongParameterList")
    private suspend fun reconcileInstalledProvenance(
        app: InstalledAppEntity,
        write: UpdateWrite.Known,
        matchedRelease: GithubRelease,
        matchedAsset: GithubAsset,
        isUpdateAvailable: Boolean,
        shouldAdoptTag: Boolean,
        now: Long,
    ) {
        val storedInstalledDigest = ArtifactDigest.canonical(app.installedAssetDigest)
        val provenDigest = ArtifactDigest.canonical(write.provenDigest)
        val verifiedDigest =
            provenDigest ?: ArtifactDigest.canonical(matchedAsset.digest)?.takeIf {
                storedInstalledDigest != null && storedInstalledDigest == it
            }
        val localOnlyDigest = ArtifactDigest.canonical(write.localOnlyDigest)
        when {
            provenDigest != null || (shouldAdoptTag && verifiedDigest != null) -> {
                applyProvenIdentity(app, write, matchedRelease, matchedAsset, verifiedDigest!!, now)
            }

            localOnlyDigest != null -> {
                applyLocalOnlyDigest(app.packageName, localOnlyDigest, write)
            }

            shouldAdoptTag && hasNoStoredIdentity(app, storedInstalledDigest) -> {
                installedAppsDao.adoptMatchedTag(
                    app = app,
                    matchedTag = matchedRelease.tagName,
                    isUpdateAvailable = isUpdateAvailable,
                )
            }

            write.backfilledPublishedAt != null -> {
                installedAppsDao.setInstalledReleasePublishedAt(app.packageName, write.backfilledPublishedAt)
            }
        }
    }

    @Suppress("LongParameterList")
    private suspend fun applyProvenIdentity(
        app: InstalledAppEntity,
        write: UpdateWrite.Known,
        matchedRelease: GithubRelease,
        matchedAsset: GithubAsset,
        verifiedDigest: String,
        now: Long,
    ) {
        installedAppsDao.adoptMatchedTagWithIdentity(
            packageName = app.packageName,
            installedVersion = matchedRelease.tagName,
            installedVersionName = app.installedVersionName,
            installedVersionCode = app.installedVersionCode,
            releaseId = matchedRelease.id,
            assetId = matchedAsset.id,
            digest = verifiedDigest,
            publishedAt = matchedRelease.publishedAt,
            boundAt = write.provenInstalledAt ?: app.boundAt ?: now,
            assetName = write.provenAssetName ?: matchedAsset.name,
        )
        write.claimedVariant?.let { pin ->
            installedAppsDao.updatePreferredVariant(
                packageName = app.packageName,
                variant = pin.variant,
                tokens = pin.tokens,
                glob = pin.glob,
                pickedIndex = pin.pickedIndex,
                siblingCount = pin.siblingCount,
            )
        }
    }

    private suspend fun applyLocalOnlyDigest(
        packageName: String,
        localOnlyDigest: String,
        write: UpdateWrite.Known,
    ) {
        installedAppsDao.setLocalInstalledDigest(
            packageName = packageName,
            digest = localOnlyDigest,
            boundAt = write.localOnlyInstalledAt,
        )
        if (write.backfilledPublishedAt != null) {
            installedAppsDao.setInstalledReleasePublishedAt(packageName, write.backfilledPublishedAt)
        }
    }

    private fun hasNoStoredIdentity(
        app: InstalledAppEntity,
        storedInstalledDigest: String?,
    ): Boolean = app.installedAssetId == null && storedInstalledDigest == null && app.installedReleaseId == null
}

// Adoption may rewrite the tag only when the stored identity does not contradict the release it
// is being relabelled with.
internal fun identityContradicts(
    app: InstalledAppEntity,
    matchedAsset: GithubAsset,
): Boolean {
    val storedDigest = ArtifactDigest.canonical(app.installedAssetDigest)
    return ArtifactDigest.contradicts(storedDigest, matchedAsset.digest) ||
        (
            storedDigest == null &&
                app.installedAssetId != null &&
                app.installedAssetId != matchedAsset.id
        )
}

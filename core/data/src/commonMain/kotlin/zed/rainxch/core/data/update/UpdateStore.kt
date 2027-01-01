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
import zed.rainxch.core.domain.update.InstallBindingState
import zed.rainxch.core.domain.update.UpdateAdvisory
import zed.rainxch.core.domain.utils.VersionMath
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock

// The row, same-repo siblings, and fence revision captured in one immediate transaction.
internal data class UpdateSnapshot(
    val app: InstalledAppEntity,
    val revision: Long,
    val repoSiblings: List<InstalledAppEntity> = emptyList(),
) {
    fun toBindingState(): InstallBindingState {
        val canonicalDigest = ArtifactDigest.canonical(app.installedAssetDigest)
        val validReleaseId = app.installedReleaseId?.takeIf { it > 0L }
        val validAssetId = app.installedAssetId?.takeIf { it > 0L }
        return when {
            validReleaseId != null || validAssetId != null -> {
                InstallBindingState.VerifiedBound(
                    releaseId = validReleaseId,
                    assetId = validAssetId,
                    assetDigest = canonicalDigest,
                    releasePublishedAt = VersionMath.publishedAtOrNull(app.installedReleasePublishedAt),
                    boundAt = app.boundAt,
                )
            }

            canonicalDigest != null -> {
                InstallBindingState.LocalDigestOnly(localDigest = canonicalDigest)
            }

            else -> {
                InstallBindingState.Unbound
            }
        }
    }
}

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

internal data class ClaimedInstallWrite(
    val release: GithubRelease,
    val asset: GithubAsset,
    val digest: String?,
    val boundAt: Long?,
    val effectivePublishedAt: String? = null,
    val claimedVariant: ClaimedVariantPin? = null,
)

// Separates group-3 latestMatch writes from group-2 claimedInstall rebinds inside one CAS commit.
internal sealed interface UpdateWrite {
    data class Known(
        val latestMatch: ReleaseMatch,
        val isUpdateAvailable: Boolean,
        val outcome: UpdateCheckResult,
        val latestEffectivePublishedAt: String? = null,
        val skipBecameStale: Boolean = false,
        val adoptMatchedTag: Boolean = false,
        val claimedInstall: ClaimedInstallWrite? = null,
        val backfilledPublishedAt: String? = null,
        val localOnlyDigest: String? = null,
        val localOnlyInstalledAt: Long? = null,
        val adoptedInstalledTag: String? = null,
    ) : UpdateWrite

    data class Unverified(
        val outcome: UpdateCheckResult,
    ) : UpdateWrite

    data class Unmatched(
        val outcome: UpdateCheckResult = UpdateCheckResult(UpdateAvailability.UpToDate, UpdateReason.UP_TO_DATE),
    ) : UpdateWrite
}

private fun UpdateWrite.kind(): String =
    when (this) {
        is UpdateWrite.Known -> "updateKnown"
        is UpdateWrite.Unverified -> "updateUnverified"
        is UpdateWrite.Unmatched -> "updateUnmatched"
    }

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
                val siblings = installedAppsDao.getAppsByRepoId(app.repoId)
                UpdateSnapshot(
                    app = app,
                    revision = fenceDao.revisionOf(packageName),
                    repoSiblings = siblings,
                )
            }
        }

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
                    val current = installedAppsDao.getAppByPackage(app.packageName)
                    if (current == null) {
                        commitStatus = "rowMissing"
                        reasonCode = "rowMissing"
                        return@inTransaction false
                    }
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
                    val wrote = applyWrite(app, current, write, variantReport)
                    if (wrote) {
                        commitStatus = "committed"
                    } else {
                        commitStatus = "noWrite"
                        reasonCode = "rowWriteMiss"
                    }
                    wrote
                }
            } catch (e: CancellationException) {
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

    suspend fun setIncludePreReleases(
        packageName: String,
        enabled: Boolean,
    ): Boolean =
        inTransaction {
            val current = installedAppsDao.getAppByPackage(packageName)
            if (current == null || current.includePreReleases == enabled) {
                false
            } else {
                installedAppsDao.updateIncludePreReleases(packageName, enabled)
                markSettingChanged(packageName)
                true
            }
        }

    suspend fun setAssetFilter(
        packageName: String,
        regex: String?,
        fallbackToOlderReleases: Boolean,
    ): Boolean =
        inTransaction {
            val current = installedAppsDao.getAppByPackage(packageName)
            val unchanged =
                current != null &&
                    current.assetFilterRegex == regex &&
                    current.fallbackToOlderReleases == fallbackToOlderReleases
            if (current == null || unchanged) {
                false
            } else {
                installedAppsDao.updateAssetFilter(packageName, regex, fallbackToOlderReleases)
                markSettingChanged(packageName)
                true
            }
        }

    suspend fun setDetectAssetRebuildsInRelease(
        packageName: String,
        enabled: Boolean,
    ): Boolean =
        inTransaction {
            val current = installedAppsDao.getAppByPackage(packageName)
            if (current == null || current.detectAssetRebuildsInRelease == enabled) {
                false
            } else {
                installedAppsDao.updateDetectAssetRebuildsInRelease(packageName, enabled)
                markSettingChanged(packageName)
                true
            }
        }

    @Suppress("LongParameterList")
    suspend fun setPreferredVariant(
        packageName: String,
        variant: String?,
        tokens: String?,
        glob: String?,
        pickedIndex: Int?,
        siblingCount: Int?,
    ): Boolean =
        inTransaction {
            val current = installedAppsDao.getAppByPackage(packageName)
            val normalizedSiblingCount = siblingCount?.takeIf { it > 0 }
            val unchanged =
                current != null &&
                    current.preferredAssetVariant == variant &&
                    current.preferredAssetTokens == tokens &&
                    current.assetGlobPattern == glob &&
                    current.pickedAssetIndex == pickedIndex &&
                    current.pickedAssetSiblingCount == normalizedSiblingCount &&
                    !current.preferredVariantStale
            if (current == null || unchanged) {
                false
            } else {
                installedAppsDao.updatePreferredVariant(
                    packageName = packageName,
                    variant = variant,
                    tokens = tokens,
                    glob = glob,
                    pickedIndex = pickedIndex,
                    siblingCount = normalizedSiblingCount,
                )
                markSettingChanged(packageName)
                true
            }
        }

    // The stored offer belongs to the old setting now. InstalledApp.isRecheckPending reads this zero until a check answers.
    private suspend fun markSettingChanged(packageName: String) {
        installedAppsDao.updateLastChecked(packageName, 0L)
        fenceDao.advanceForInstall(packageName)
    }

    suspend fun setUpdateCheckEnabled(
        packageName: String,
        enabled: Boolean,
    ): Int =
        inTransaction {
            val updated = installedAppsDao.updateUpdateCheckEnabled(packageName, enabled)
            if (updated > 0) {
                if (!enabled) {
                    installedAppsDao.clearUpdateCheckMetadata(packageName, Clock.System.now().toEpochMilliseconds())
                }
                fenceDao.advanceForInstall(packageName)
            }
            updated
        }

    suspend fun updateSigningFingerprint(
        packageName: String,
        signingFingerprint: String,
    ) {
        writeUpdateState(packageName) {
            installedAppsDao.updateSigningFingerprint(packageName, signingFingerprint)
        }
    }

    suspend fun anchorInstallTimestampIfUnset(
        packageName: String,
        installedAt: Long,
    ) {
        writeUpdateState(packageName) {
            installedAppsDao.anchorInstallTimestampIfUnset(packageName, installedAt)
        }
    }

    suspend fun rewriteRow(
        packageName: String,
        transform: (InstalledAppEntity) -> InstalledAppEntity,
    ): Boolean = rewriteRow(packageName, explicitAdvisory = null, clearMetadata = false, transform = transform)

    suspend fun rewriteRow(
        packageName: String,
        explicitAdvisory: UpdateAdvisory? = null,
        clearMetadata: Boolean = false,
        transform: (InstalledAppEntity) -> InstalledAppEntity,
    ): Boolean =
        inTransaction {
            val current = installedAppsDao.getAppByPackage(packageName)
            if (current == null) {
                false
            } else {
                val next = transform(current)
                val metadata = resolveRewrittenMetadata(current, next, explicitAdvisory, clearMetadata)
                installedAppsDao.updateApp(next.copy(updateCheckMetadataJson = metadata))
                fenceDao.advanceForInstall(packageName)
                true
            }
        }

    suspend fun markChecked(packageName: String) {
        inTransaction {
            val current = installedAppsDao.getAppByPackage(packageName) ?: return@inTransaction
            installedAppsDao.updateLastChecked(packageName, answerlessCheckTime(current))
            fenceDao.advanceForInstall(packageName)
        }
    }

    suspend fun clearStoredUpdateState(packageName: String) {
        writeUpdateState(packageName) {
            installedAppsDao.clearUpdateCheckMetadata(packageName, Clock.System.now().toEpochMilliseconds())
        }
    }

    suspend fun setSkippedReleaseTag(
        packageName: String,
        tag: String?,
    ) {
        inTransaction {
            val current = installedAppsDao.getAppByPackage(packageName) ?: return@inTransaction
            val normalized = tag?.trim()?.takeIf { it.isNotEmpty() }
            val clearAvailableAndMetadata =
                normalized != null &&
                    current.latestVersion != null &&
                    VersionMath.isExactSameVersion(current.latestVersion, normalized)
            installedAppsDao.setSkippedReleaseTag(
                packageName = packageName,
                tag = normalized,
                clearAvailableAndMetadata = clearAvailableAndMetadata,
            )
            fenceDao.advanceForInstall(packageName)
        }
    }

    suspend fun delete(packageName: String) {
        inTransaction {
            installedAppsDao.deleteByPackageName(packageName)
            fenceDao.delete(packageName)
        }
    }

    private suspend fun applyWrite(
        app: InstalledAppEntity,
        current: InstalledAppEntity,
        write: UpdateWrite,
        variantReport: VariantReport,
    ): Boolean =
        when (write) {
            is UpdateWrite.Known -> {
                commitKnown(app, write, variantReport)
            }

            is UpdateWrite.Unverified -> {
                commitUnverified(app, write.outcome)
            }

            is UpdateWrite.Unmatched -> {
                installedAppsDao.clearUpdateFlagKeepBaseline(
                    app.packageName,
                    Clock.System.now().toEpochMilliseconds(),
                    UpdateCheckMetadataCodec.encode(write.outcome, current.updateCheckMetadataJson),
                ) > 0
            }
        }

    private fun resolveRewrittenMetadata(
        current: InstalledAppEntity,
        next: InstalledAppEntity,
        explicitAdvisory: UpdateAdvisory?,
        clearMetadata: Boolean,
    ): String? =
        when {
            explicitAdvisory != null -> {
                val availability =
                    if (next.isUpdateAvailable) {
                        UpdateAvailability.UpdateAvailable
                    } else {
                        UpdateAvailability.UpToDate
                    }
                UpdateCheckMetadataCodec.encode(
                    UpdateCheckResult(
                        availability = availability,
                        reason = UpdateReason.UP_TO_DATE,
                        advisory = explicitAdvisory,
                    ),
                    current.updateCheckMetadataJson,
                )
            }

            clearMetadata -> {
                null
            }

            next.updateCheckMetadataJson != null -> {
                next.updateCheckMetadataJson
            }

            identityAndUpdateStatusUnchanged(current, next) -> {
                current.updateCheckMetadataJson
            }

            else -> {
                null
            }
        }

    private fun identityAndUpdateStatusUnchanged(
        current: InstalledAppEntity,
        next: InstalledAppEntity,
    ): Boolean =
        current.isUpdateAvailable == next.isUpdateAvailable &&
            current.installedVersion == next.installedVersion &&
            current.installedVersionCode == next.installedVersionCode &&
            current.installedAssetDigest == next.installedAssetDigest &&
            current.boundAt == next.boundAt &&
            current.signingFingerprint == next.signingFingerprint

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
            timestamp = answerlessCheckTime(app),
        ) > 0

    private fun answerlessCheckTime(app: InstalledAppEntity): Long =
        if (app.isUpdateAvailable && app.lastCheckedAt == 0L) 0L else Clock.System.now().toEpochMilliseconds()

    private suspend fun commitKnown(
        app: InstalledAppEntity,
        write: UpdateWrite.Known,
        variantReport: VariantReport,
    ): Boolean {
        val matchedRelease = write.latestMatch.release
        val matchedAsset = write.latestMatch.asset
        val canonicalMatchedDigest = ArtifactDigest.canonical(matchedAsset.digest)
        val latestVersionCode = resolveLatestVersionCode(app, matchedRelease, matchedAsset, canonicalMatchedDigest)

        val now = Clock.System.now().toEpochMilliseconds()
        val written =
            installedAppsDao.updateVersionInfo(
                packageName = app.packageName,
                available = write.isUpdateAvailable,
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
                latestReleasePublishedAt =
                    write.latestEffectivePublishedAt ?: resolveEffectivePublishedAt(matchedRelease, matchedAsset),
                updateCheckMetadataJson = UpdateCheckMetadataCodec.encode(write.outcome, app.updateCheckMetadataJson),
            )
        if (written == 0) return false

        if (write.skipBecameStale) {
            installedAppsDao.setSkippedReleaseTag(app.packageName, null)
        }

        reconcileInstalledProvenance(app, write, now)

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

    private fun resolveEffectivePublishedAt(
        release: GithubRelease,
        asset: GithubAsset,
    ): String =
        VersionMath.resolveEffectivePublishedAt(
            tagName = release.tagName,
            releasePublishedAt = release.publishedAt,
            assetUpdatedAt = asset.updatedAt,
            assetCreatedAt = asset.createdAt,
        ) ?: release.publishedAt

    private suspend fun reconcileInstalledProvenance(
        app: InstalledAppEntity,
        write: UpdateWrite.Known,
        now: Long,
    ) {
        val claimed = write.claimedInstall
        val localOnlyDigest = ArtifactDigest.canonical(write.localOnlyDigest)
        val storedDigest = ArtifactDigest.canonical(app.installedAssetDigest)
        val isVerifiedBound = app.installedReleaseId != null || app.installedAssetId != null
        val canAdoptByDeviceVersion = !isVerifiedBound && !write.adoptedInstalledTag.isNullOrBlank()
        val canAdoptTag =
            write.adoptMatchedTag &&
                !identityContradicts(app, write.latestMatch.asset) &&
                hasNoStoredIdentity(app, storedDigest)
        when {
            claimed != null -> {
                applyClaimedInstall(app, claimed, now)
            }

            else -> {
                if (localOnlyDigest != null) {
                    applyLocalOnlyDigest(app.packageName, localOnlyDigest, write)
                } else if (write.backfilledPublishedAt != null) {
                    installedAppsDao.setInstalledReleasePublishedAt(app.packageName, write.backfilledPublishedAt)
                }
                when {
                    canAdoptByDeviceVersion -> {
                        persistAdoptedTagKeepingMetadata(app.packageName, requireNotNull(write.adoptedInstalledTag))
                    }

                    canAdoptTag -> {
                        installedAppsDao.adoptMatchedTag(
                            app = app,
                            matchedTag = write.latestMatch.release.tagName,
                            isUpdateAvailable = write.isUpdateAvailable,
                        )
                    }
                }
            }
        }
    }

    private suspend fun persistAdoptedTagKeepingMetadata(
        packageName: String,
        adoptedTag: String,
    ) {
        val refreshed = installedAppsDao.getAppByPackage(packageName) ?: return
        if (refreshed.installedVersion != adoptedTag) {
            installedAppsDao.updateApp(refreshed.copy(installedVersion = adoptedTag))
        }
    }

    private suspend fun applyClaimedInstall(
        app: InstalledAppEntity,
        claimed: ClaimedInstallWrite,
        now: Long,
    ) {
        val digest =
            ArtifactDigest.canonical(claimed.digest)
                ?: ArtifactDigest.canonical(claimed.asset.digest)
                ?: return
        installedAppsDao.adoptMatchedTagWithIdentity(
            packageName = app.packageName,
            installedVersion = claimed.release.tagName,
            installedVersionName = app.installedVersionName,
            installedVersionCode = app.installedVersionCode,
            releaseId = claimed.release.id.takeIf { it > 0L },
            assetId = claimed.asset.id.takeIf { it > 0L },
            digest = digest,
            publishedAt = claimed.effectivePublishedAt ?: claimed.release.publishedAt.takeIf { it.isNotBlank() },
            boundAt = claimed.boundAt ?: app.boundAt ?: now,
            assetName = claimed.asset.name,
        )
        claimed.claimedVariant?.let { pin ->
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
}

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

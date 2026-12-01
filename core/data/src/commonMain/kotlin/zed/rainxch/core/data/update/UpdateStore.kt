package zed.rainxch.core.data.update

import androidx.room.immediateTransaction
import androidx.room.useWriterConnection
import zed.rainxch.core.data.local.db.AppDatabase
import zed.rainxch.core.data.local.db.dao.InstalledAppDao
import zed.rainxch.core.data.local.db.dao.adoptMatchedTag
import zed.rainxch.core.data.local.db.entities.InstalledAppEntity
import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.model.account.github.GithubRelease
import zed.rainxch.core.domain.model.update.UpdateAvailability
import zed.rainxch.core.domain.model.update.UpdateCheckResult
import zed.rainxch.core.domain.model.update.UpdateReason
import zed.rainxch.core.domain.update.UpdateVerdict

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

// What a check decided, ready to commit under the revision its snapshot carried. The two
// provenance fields are repairs the evidence proved but must only land together with the write.
internal sealed interface UpdateWrite {
    data class Known(
        val match: ReleaseMatch,
        val verdict: UpdateVerdict.Decision,
        val outcome: UpdateCheckResult,
        val backfilledPublishedAt: String? = null,
        val provenDigest: String? = null,
    ) : UpdateWrite

    data class Unverified(
        val outcome: UpdateCheckResult,
    ) : UpdateWrite

    // No release in the window matches. It still settles the update flag through the fence.
    data object Unmatched : UpdateWrite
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
    suspend fun commit(
        snapshot: UpdateSnapshot,
        write: UpdateWrite,
        variantReport: VariantReport,
    ): Boolean =
        inTransaction {
            val app = snapshot.app
            // A deleted package cannot win the fence, and its row must not come back through
            // an update-metadata write.
            val current = installedAppsDao.getAppByPackage(app.packageName) ?: return@inTransaction false
            // Checks switched off after the snapshot was read are the user's decision: an
            // in-flight check must not write its observation back over it.
            if (!current.updateCheckEnabled) return@inTransaction false
            if (!fenceDao.advance(app.packageName, snapshot.revision)) return@inTransaction false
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

        val latestVersionCode =
            if (matchedRelease.tagName == app.latestVersion) app.latestVersionCode else null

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
                assetDigest = matchedAsset.digest,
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
        val matchedDigest = matchedAsset.digest
        val verifiedDigest =
            write.provenDigest ?: matchedDigest?.takeIf {
                app.installedAssetDigest != null && app.installedAssetDigest == it
            }
        when {
            write.provenDigest != null || (shouldAdoptTag && verifiedDigest != null) -> {
                installedAppsDao.adoptMatchedTagWithIdentity(
                    packageName = app.packageName,
                    installedVersion = matchedRelease.tagName,
                    installedVersionName = app.installedVersionName,
                    installedVersionCode = app.installedVersionCode,
                    releaseId = matchedRelease.id,
                    assetId = matchedAsset.id,
                    digest = verifiedDigest!!,
                    publishedAt = matchedRelease.publishedAt,
                    boundAt = now,
                )
            }

            shouldAdoptTag && app.installedAssetId == null &&
                app.installedAssetDigest == null && app.installedReleaseId == null -> {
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
}

// Adoption may rewrite the tag only when the stored identity does not contradict the release it
// is being relabelled with.
internal fun identityContradicts(
    app: InstalledAppEntity,
    matchedAsset: GithubAsset,
): Boolean =
    (
        app.installedAssetDigest != null &&
            matchedAsset.digest != null &&
            app.installedAssetDigest != matchedAsset.digest
    ) ||
        (
            app.installedAssetDigest == null &&
                app.installedAssetId != null &&
                app.installedAssetId != matchedAsset.id
        )

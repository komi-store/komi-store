package zed.rainxch.core.data.update

import zed.rainxch.core.data.local.db.dao.InstalledAppDao
import zed.rainxch.core.data.local.db.entities.InstalledAppEntity
import zed.rainxch.core.data.mappers.toDomain
import zed.rainxch.core.data.repository.ResolvedInstalledBinding
import zed.rainxch.core.data.repository.resolveInstalledBinding
import zed.rainxch.core.data.repository.storedInstalledBinding
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.diagnostics.NoOpDiagnosticReporter
import zed.rainxch.core.domain.diagnostics.UpdateDecision
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.model.account.github.GithubRelease
import zed.rainxch.core.domain.model.account.github.isEffectivelyPreRelease
import zed.rainxch.core.domain.model.update.EvidenceGap
import zed.rainxch.core.domain.model.update.UpdateAvailability
import zed.rainxch.core.domain.model.update.UpdateCheckResult
import zed.rainxch.core.domain.model.update.UpdateReason
import zed.rainxch.core.domain.network.DigestVerifier
import zed.rainxch.core.domain.system.Installer
import zed.rainxch.core.domain.system.PackageMonitor
import zed.rainxch.core.domain.update.UpdateEvidenceAssessment
import zed.rainxch.core.domain.update.UpdateVerdict
import zed.rainxch.core.domain.utils.AssetFilter
import zed.rainxch.core.domain.utils.AssetVariant
import zed.rainxch.core.domain.utils.ResolvedRelease
import zed.rainxch.core.domain.utils.TrackedReleaseResolver
import zed.rainxch.core.domain.utils.VersionMath
import kotlin.coroutines.cancellation.CancellationException

@Suppress("TooManyFunctions")
internal class UpdateGateway(
    private val installedAppsDao: InstalledAppDao,
    private val packageMonitor: PackageMonitor,
    private val digestVerifier: DigestVerifier,
    private val installer: Installer,
    private val store: UpdateStore,
    private val logger: KomiStoreLogger,
    private val reporter: DiagnosticReporter = NoOpDiagnosticReporter,
) {
    private companion object {
        // A lost compare-and-set is retried once, and only from a freshly read row and decision.
        const val ATTEMPTS = 2
    }

    @Suppress("TooGenericExceptionCaught")
    suspend fun check(
        snapshot: UpdateSnapshot,
        releases: List<GithubRelease>,
        recordUnmatched: Boolean,
        operationId: String,
    ): UpdateCheckResult =
        try {
            attempt(
                input =
                    Attempt(
                        snapshot = snapshot,
                        releases = releases,
                        recordUnmatched = recordUnmatched,
                        forced = null,
                        operationId = operationId,
                        attemptId = "1",
                    ),
                attemptsLeft = ATTEMPTS,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error("Failed to check updates for ${snapshot.app.packageName}", e)
            store.markChecked(snapshot.app.packageName)
            storedResult(snapshot.app)
        }

    // The Details page names the release and asset it shows, so no window resolution runs, and it
    // cannot read the installed file: the verdict sees the stored binding only.
    @Suppress("TooGenericExceptionCaught")
    suspend fun checkForced(
        snapshot: UpdateSnapshot,
        release: GithubRelease,
        asset: GithubAsset,
        operationId: String,
    ): UpdateCheckResult =
        try {
            attempt(
                input =
                    Attempt(
                        snapshot = snapshot,
                        releases = listOf(release),
                        recordUnmatched = false,
                        forced = Selection.Found(release, asset, VariantReport.Keep),
                        operationId = operationId,
                        attemptId = "1",
                    ),
                attemptsLeft = ATTEMPTS,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error("Failed to record the refreshed release for ${snapshot.app.packageName}", e)
            storedResult(snapshot.app)
        }

    private suspend fun attempt(
        input: Attempt,
        attemptsLeft: Int,
    ): UpdateCheckResult {
        val selection = input.forced ?: select(input.snapshot.app, input.releases, input.recordUnmatched)
        return when (selection) {
            Selection.KeepStored -> {
                storedResult(input.snapshot.app)
            }

            Selection.Clear -> {
                settleUnmatched(input)
            }

            is Selection.Found -> {
                if (input.forced == null && windowRegressesStoredRelease(input.snapshot.app, selection.release, selection.asset)) {
                    logger.debug(
                        "No progress for ${input.snapshot.app.packageName}: the window is older than " +
                            "the stored release ${input.snapshot.app.latestVersion}",
                    )
                    storedResult(input.snapshot.app)
                } else {
                    evaluate(input, selection, attemptsLeft)
                }
            }
        }
    }

    private suspend fun evaluate(
        input: Attempt,
        selected: Selection.Found,
        attemptsLeft: Int,
    ): UpdateCheckResult {
        val judgement = judge(input, selected)
        reportDecision(input, judgement, stage = "decision")
        val write =
            if (judgement.gaps.isEmpty()) {
                UpdateWrite.Known(
                    match = ReleaseMatch(selected.release, judgement.effectiveAsset),
                    verdict = judgement.verdict,
                    outcome = judgement.outcome,
                    backfilledPublishedAt = judgement.backfilledPublishedAt,
                    provenDigest = judgement.provenDigest,
                    provenInstalledAt = judgement.provenInstalledAt,
                    provenAssetName = judgement.provenAssetName,
                    localOnlyDigest = judgement.localOnlyDigest,
                    localOnlyInstalledAt = judgement.localOnlyInstalledAt,
                    claimedVariant = judgement.claimedVariant,
                )
            } else {
                UpdateWrite.Unverified(judgement.outcome)
            }
        if (
            store.commit(
                snapshot = input.snapshot,
                write = write,
                variantReport = selected.variantReport,
                operationId = input.operationId,
                attemptId = input.attemptId,
                stage = "decision",
            )
        ) {
            return judgement.outcome
        }
        return resolveLostCommit(input, attemptsLeft, judgement.outcome)
    }

    private suspend fun judge(
        input: Attempt,
        selected: Selection.Found,
    ): CheckEvaluation {
        val app = input.snapshot.app
        val resolvedBinding = resolveBindingFor(input, selected)
        val bound = resolvedBinding.bound
        val unboundEvidence = inspectUnboundFor(input, selected, bound)
        val claimed = unboundEvidence as? UnboundSameTagEvidence.ClaimedAsset
        val effectiveAsset = claimed?.asset ?: selected.asset
        val selfAttestedDigest =
            when (unboundEvidence) {
                is UnboundSameTagEvidence.ClaimedAsset -> unboundEvidence.digest
                is UnboundSameTagEvidence.LocalMismatch -> unboundEvidence.digest
                else -> null
            }
        val evidence =
            buildUpdateEvidence(
                app = app,
                matchedRelease = selected.release,
                matchedAsset = effectiveAsset,
                bound = bound,
                selfAttestedDigest = selfAttestedDigest,
                canReadInstalledFile = input.canReadInstalledFile,
                unboundBytesDiffer = unboundEvidence is UnboundSameTagEvidence.SizeMismatch,
            )
        val verdict = UpdateVerdict.decide(evidence)
        val gaps = UpdateEvidenceAssessment.gaps(evidence)
        val effectiveSelection = if (effectiveAsset === selected.asset) selected else selected.copy(asset = effectiveAsset)
        val outcome = outcomeOf(app, effectiveSelection, verdict, gaps)
        logUpdateCheck(logger, app, selected.release, bound, selfAttestedDigest, outcome)
        return assembleCheckEvaluation(
            app = app,
            release = selected.release,
            effectiveAsset = effectiveAsset,
            verdict = verdict,
            gaps = gaps,
            outcome = outcome,
            resolvedBinding = resolvedBinding,
            unboundEvidence = unboundEvidence,
        )
    }

    private suspend fun resolveBindingFor(
        input: Attempt,
        selected: Selection.Found,
    ): ResolvedInstalledBinding {
        val app = input.snapshot.app
        return if (input.canReadInstalledFile) {
            resolveInstalledBinding(
                app = app,
                releases = input.releases,
                matchedRelease = selected.release,
                matchedAsset = selected.asset,
                packageMonitor = packageMonitor,
                verifier = digestVerifier,
                logger = logger,
            )
        } else {
            ResolvedInstalledBinding(storedInstalledBinding(app))
        }
    }

    private suspend fun inspectUnboundFor(
        input: Attempt,
        selected: Selection.Found,
        bound: UpdateVerdict.BoundRelease?,
    ): UnboundSameTagEvidence =
        if (input.canReadInstalledFile) {
            inspectUnboundSameTagInstall(
                app = input.snapshot.app,
                matchedRelease = selected.release,
                matchedAsset = selected.asset,
                bound = bound,
                installer = installer,
                packageMonitor = packageMonitor,
                digestVerifier = digestVerifier,
                logger = logger,
            )
        } else {
            UnboundSameTagEvidence.None
        }

    @Suppress("LongParameterList")
    private fun assembleCheckEvaluation(
        app: InstalledAppEntity,
        release: GithubRelease,
        effectiveAsset: GithubAsset,
        verdict: UpdateVerdict.Decision,
        gaps: List<EvidenceGap>,
        outcome: UpdateCheckResult,
        resolvedBinding: ResolvedInstalledBinding,
        unboundEvidence: UnboundSameTagEvidence,
    ): CheckEvaluation {
        val claimed = unboundEvidence as? UnboundSameTagEvidence.ClaimedAsset
        val localMismatch = unboundEvidence as? UnboundSameTagEvidence.LocalMismatch
        return CheckEvaluation(
            effectiveAsset = effectiveAsset,
            verdict = verdict,
            gaps = gaps,
            outcome = outcome,
            backfilledPublishedAt = resolvedBinding.backfilledPublishedAt,
            provenDigest = resolvedBinding.confirmedDigest ?: claimed?.digest,
            provenInstalledAt =
                if (resolvedBinding.confirmedDigest != null) {
                    resolvedBinding.provenInstalledAt
                } else {
                    claimed?.installedAt
                },
            provenAssetName = claimed?.asset?.name,
            localOnlyDigest = resolvedBinding.localOnlyDigest ?: localMismatch?.digest,
            localOnlyInstalledAt =
                if (resolvedBinding.localOnlyDigest != null) {
                    resolvedBinding.provenInstalledAt
                } else {
                    localMismatch?.installedAt
                },
            claimedVariant = deriveClaimedVariantPin(app, release, claimed),
        )
    }

    private fun deriveClaimedVariantPin(
        app: InstalledAppEntity,
        release: GithubRelease,
        claimed: UnboundSameTagEvidence.ClaimedAsset?,
    ): ClaimedVariantPin? {
        val hasExistingPin =
            app.preferredAssetVariant != null ||
                app.preferredAssetTokens != null ||
                app.assetGlobPattern != null ||
                app.pickedAssetIndex != null
        val siblings = claimed?.installableSiblings.orEmpty()
        val fp =
            if (claimed == null || hasExistingPin || siblings.size <= 1) {
                null
            } else {
                AssetVariant.fingerprintFromPickedAsset(claimed.asset.name, siblings.size, release.tagName)
            }
        return if (claimed != null && fp != null) {
            ClaimedVariantPin(
                variant = fp.variant,
                tokens = AssetVariant.serializeTokens(fp.tokens),
                glob = fp.glob,
                pickedIndex = siblings.indexOfFirst { s -> s.id == claimed.asset.id }.takeIf { idx -> idx >= 0 },
                siblingCount = siblings.size,
            )
        } else {
            null
        }
    }

    // The fence moved under this attempt: another writer owns the revision. The stale decision is
    // never retried; the row decides whether a fresh one is even worth making.
    private suspend fun resolveLostCommit(
        input: Attempt,
        attemptsLeft: Int,
        outcome: UpdateCheckResult,
    ): UpdateCheckResult {
        val fresh = store.snapshot(input.snapshot.app.packageName) ?: return outcome
        // The winner may have switched checks off; a retry must not revoke that decision.
        return if (!fresh.app.updateCheckEnabled || attemptsLeft <= 1) {
            storedResult(fresh.app)
        } else {
            attempt(input.withSnapshot(fresh), attemptsLeft - 1)
        }
    }

    // A window without a matching release still settles the update flag, but only under the
    // revision it read. A lost compare-and-set reports the winner instead of clearing it.
    private suspend fun settleUnmatched(input: Attempt): UpdateCheckResult {
        reporter.report(
            UpdateDecision(
                outcome = "noUpdate",
                severity = DiagnosticSeverity.INFO,
                decisionKind = "unmatched",
                evidenceCategory = "noMatchingRelease",
                comparisonResult = "windowWithoutMatch",
                operationId = input.operationId,
                stage = "unmatched",
                attemptId = input.attemptId,
                reasonCode = "intentionalClear",
            ),
        )
        val applied =
            store.commit(
                snapshot = input.snapshot,
                write = UpdateWrite.Unmatched,
                variantReport = VariantReport.Keep,
                operationId = input.operationId,
                attemptId = input.attemptId,
                stage = "unmatched",
            )
        if (applied) {
            return UpdateCheckResult(UpdateAvailability.UpToDate, UpdateReason.UP_TO_DATE)
        }
        return store
            .snapshot(input.snapshot.app.packageName)
            ?.let { fresh -> storedResult(fresh.app) }
            ?: UpdateCheckResult(UpdateAvailability.UpToDate, UpdateReason.UP_TO_DATE)
    }

    private fun reportDecision(
        input: Attempt,
        judgement: CheckEvaluation,
        stage: String,
    ) {
        val gaps = judgement.gaps
        val decisionKind =
            when {
                gaps.isNotEmpty() -> "insufficientEvidence"
                judgement.outcome.isUpdateAvailable -> "updateAvailable"
                else -> "noUpdate"
            }
        reporter.report(
            UpdateDecision(
                outcome = decisionKind,
                severity = DiagnosticSeverity.INFO,
                decisionKind = decisionKind,
                evidenceCategory = if (gaps.isEmpty()) "complete" else gaps.joinToString("+") { it.field.name },
                comparisonResult =
                    "codesMatch=${judgement.verdict.codesAlreadyMatch}," +
                        "deviceRunsMatched=${judgement.verdict.deviceRunsMatchedRelease}," +
                        "skipBecameStale=${judgement.verdict.skipBecameStale}",
                operationId = input.operationId,
                stage = stage,
                attemptId = input.attemptId,
                reasonCode = judgement.outcome.reason.name,
            ),
        )
    }

    private suspend fun select(
        app: InstalledAppEntity,
        releases: List<GithubRelease>,
        recordUnmatched: Boolean,
    ): Selection =
        if (releases.isEmpty()) {
            logger.debug("No releases for ${app.appName} this time; keeping its stored update state")
            Selection.KeepStored
        } else {
            val resolved = resolveTrackedRelease(app, releases)
            when {
                resolved != null -> {
                    val (matchedRelease, matchedAsset, variantWasLost) = resolved
                    Selection.Found(
                        release = matchedRelease,
                        asset = matchedAsset,
                        variantReport = VariantReport.Observed(variantWasLost),
                    )
                }

                recordUnmatched -> {
                    logger.debug(
                        "No matching release found for ${app.appName} in window of ${releases.size}; " +
                            "filter=${app.assetFilterRegex}, fallback=${app.fallbackToOlderReleases}",
                    )
                    Selection.Clear
                }

                else -> {
                    logger.debug(
                        "No matching release found for ${app.appName} in window of ${releases.size}; " +
                            "keeping its stored update state",
                    )
                    Selection.KeepStored
                }
            }
        }

    private fun outcomeOf(
        app: InstalledAppEntity,
        selected: Selection.Found,
        verdict: UpdateVerdict.Decision,
        gaps: List<EvidenceGap>,
    ): UpdateCheckResult =
        if (gaps.isEmpty()) {
            verdict.toOutcome(app, selected)
        } else {
            UpdateCheckResult(
                availability = UpdateAvailability.Unknown(gaps),
                reason = UpdateReason.INSUFFICIENT_EVIDENCE,
            )
        }

    internal suspend fun resolveTrackedRelease(
        app: InstalledAppEntity,
        releases: List<GithubRelease>,
    ): ResolvedRelease? {
        val compiledFilter =
            AssetFilter
                .parse(app.assetFilterRegex)
                ?.onFailure { error ->
                    logger.warn(
                        "Invalid asset filter for ${app.packageName} " +
                            "(${app.assetFilterRegex}): ${error::class.simpleName}; ignoring",
                    )
                }?.getOrNull()

        return TrackedReleaseResolver.resolve(
            releases = releases,
            filter = compiledFilter,
            fallbackToOlderReleases = app.fallbackToOlderReleases,
            preferredVariant = app.preferredAssetVariant,
            preferredTokens = AssetVariant.deserializeTokens(app.preferredAssetTokens),
            preferredGlob = app.assetGlobPattern,
            pickedIndex = app.pickedAssetIndex,
            pickedSiblingCount = app.pickedAssetSiblingCount,
            trackedPackageName = app.packageName,
            installedAssetName = app.installedAssetName,
            repoApps = installedAppsDao.getAppsByRepoId(app.repoId).map { it.toDomain() },
            installer = installer,
        )
    }

    // Everything one attempt needs. The snapshot is replaced when a lost compare-and-set forces a
    // fresh read, and the forced selection stays what the caller asked for.
    private data class Attempt(
        val snapshot: UpdateSnapshot,
        val releases: List<GithubRelease>,
        val recordUnmatched: Boolean,
        val forced: Selection.Found?,
        val operationId: String,
        val attemptId: String,
    ) {
        val canReadInstalledFile: Boolean get() = forced == null

        // The retry re-filters the window with the fresh row: the winner may have switched
        // pre-releases off, and the stale decision must not put one back.
        fun withSnapshot(fresh: UpdateSnapshot): Attempt =
            copy(
                snapshot = fresh,
                releases =
                    if (forced == null && !fresh.app.includePreReleases) {
                        releases.filter { release ->
                            !release.isEffectivelyPreRelease() ||
                                VersionMath.isExactSameVersion(release.tagName, fresh.app.installedVersion)
                        }
                    } else {
                        releases
                    },
                attemptId = "$attemptId-retry",
            )
    }

    // What one attempt decided, before the fence decides whether it may be written.
    private data class CheckEvaluation(
        val effectiveAsset: GithubAsset,
        val verdict: UpdateVerdict.Decision,
        val gaps: List<EvidenceGap>,
        val outcome: UpdateCheckResult,
        val backfilledPublishedAt: String? = null,
        val provenDigest: String? = null,
        val provenInstalledAt: Long? = null,
        val provenAssetName: String? = null,
        val localOnlyDigest: String? = null,
        val localOnlyInstalledAt: Long? = null,
        val claimedVariant: ClaimedVariantPin? = null,
    )
}

// What a check decided to do with one package. A forced selection names its own pair, so it can
// only ever be `Found`.
private sealed interface Selection {
    data object KeepStored : Selection

    data object Clear : Selection

    data class Found(
        val release: GithubRelease,
        val asset: GithubAsset,
        val variantReport: VariantReport,
    ) : Selection
}

// A generic window can be older than the release the last check stored: a stale backend cache, or
// a window scoped to a page. The stored release stands, or the row would regress to a build it has
// already superseded. The forced path names the pair the page shows and skips this guard.
internal fun windowRegressesStoredRelease(
    app: InstalledAppEntity,
    matched: GithubRelease,
    matchedAsset: GithubAsset? = null,
): Boolean {
    val storedPublishedAt = VersionMath.publishedAtOrNull(app.latestReleasePublishedAt)
    val sameRelease = app.latestReleaseId != null && app.latestReleaseId == matched.id
    val sameReleaseAssetRegressed =
        sameRelease &&
            app.latestAssetId != null &&
            app.latestAssetId > 0L &&
            matchedAsset != null &&
            matchedAsset.id > 0L &&
            matchedAsset.id < app.latestAssetId
    return sameReleaseAssetRegressed ||
        (
            storedPublishedAt != null &&
                !sameRelease &&
                VersionMath.isPublishedAtAfter(storedPublishedAt, matched.publishedAt)
        )
}

internal fun storedResult(app: InstalledAppEntity): UpdateCheckResult =
    app.updateCheckMetadataJson?.let(UpdateCheckMetadataCodec::decode)
        ?: UpdateCheckResult(
            availability =
                if (app.isUpdateAvailable) {
                    UpdateAvailability.UpdateAvailable
                } else {
                    UpdateAvailability.UpToDate
                },
            reason =
                if (app.isUpdateAvailable) {
                    if (VersionMath.isExactSameVersion(app.latestVersion, app.installedVersion)) {
                        UpdateReason.SAME_VERSION_REPUBLISHED
                    } else {
                        UpdateReason.VERSION_ADVANCED
                    }
                } else {
                    UpdateReason.UP_TO_DATE
                },
        )

private fun UpdateVerdict.Decision.toOutcome(
    app: InstalledAppEntity,
    selected: Selection.Found,
): UpdateCheckResult =
    UpdateCheckResult(
        availability =
            if (isUpdateAvailable) {
                UpdateAvailability.UpdateAvailable
            } else {
                UpdateAvailability.UpToDate
            },
        reason =
            when {
                !isUpdateAvailable -> UpdateReason.UP_TO_DATE

                VersionMath.isExactSameVersion(
                    selected.release.tagName,
                    app.installedVersion,
                ) -> UpdateReason.SAME_VERSION_REPUBLISHED

                else -> UpdateReason.VERSION_ADVANCED
            },
    )

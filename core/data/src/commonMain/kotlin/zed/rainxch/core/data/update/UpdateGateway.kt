package zed.rainxch.core.data.update

import zed.rainxch.core.data.local.db.entities.InstalledAppEntity
import zed.rainxch.core.data.mappers.toDomain
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.diagnostics.NoOpDiagnosticReporter
import zed.rainxch.core.domain.diagnostics.UpdateDecision
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.model.account.github.GithubRelease
import zed.rainxch.core.domain.model.installation.ArtifactDigest
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.installation.SystemPackageInfo
import zed.rainxch.core.domain.model.update.UpdateAvailability
import zed.rainxch.core.domain.model.update.UpdateCheckResult
import zed.rainxch.core.domain.model.update.UpdateReason
import zed.rainxch.core.domain.system.Installer
import zed.rainxch.core.domain.update.ArbiterDecision
import zed.rainxch.core.domain.update.AssetCandidate
import zed.rainxch.core.domain.update.AssetPlatformMatcher
import zed.rainxch.core.domain.update.IngressGate
import zed.rainxch.core.domain.update.InstallBindingState
import zed.rainxch.core.domain.update.LocalProbeResult
import zed.rainxch.core.domain.update.NarrowedContext
import zed.rainxch.core.domain.update.ObservationBatch
import zed.rainxch.core.domain.update.RawWindowInput
import zed.rainxch.core.domain.update.ReleaseCandidate
import zed.rainxch.core.domain.update.ScopeNarrower
import zed.rainxch.core.domain.update.SelectedAssetMatch
import zed.rainxch.core.domain.update.SourceContractProfile
import zed.rainxch.core.domain.update.SourceKind
import zed.rainxch.core.domain.update.UpdateArbiter
import zed.rainxch.core.domain.update.UpdateEvaluationInput
import zed.rainxch.core.domain.update.toRawReleaseEntry
import zed.rainxch.core.domain.utils.ResolvedRelease
import zed.rainxch.core.domain.utils.VersionMath
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.time.Instant

// Thin orchestrator connecting pure domain ScopeNarrower/UpdateArbiter with LocalProbePort
// and UpdateStore CAS commits. Retries a lost CAS at most once against the same in-memory batch.
internal class UpdateGateway(
    private val localProbePort: LocalProbePort,
    private val installer: Installer,
    private val store: UpdateStore,
    private val logger: KomiStoreLogger,
    private val reporter: DiagnosticReporter = NoOpDiagnosticReporter,
    private val nowMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    private val matcher: AssetPlatformMatcher = InstallerAssetMatcher(installer)

    @Suppress("TooGenericExceptionCaught", "LongParameterList")
    suspend fun check(
        snapshot: UpdateSnapshot,
        batch: ObservationBatch,
        recordUnmatched: Boolean,
        operationId: String,
        userInitiated: Boolean = false,
        directGitHubFallback: (suspend () -> ObservationBatch?)? = null,
    ): UpdateCheckResult =
        try {
            runCheckAttempt(
                snapshot = snapshot,
                batch = batch,
                recordUnmatched = recordUnmatched,
                forced = null,
                operationId = operationId,
                userInitiated = userInitiated,
                attemptsLeft = ATTEMPTS,
                directGitHubFallback = directGitHubFallback,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error("Failed to check updates for ${snapshot.app.packageName}", e)
            store.markChecked(snapshot.app.packageName)
            storedResult(snapshot.app)
        }

    // Forced selection from Details names its own release and asset without probing the installed APK.
    @Suppress("TooGenericExceptionCaught")
    suspend fun checkForced(
        snapshot: UpdateSnapshot,
        release: GithubRelease,
        asset: GithubAsset,
        operationId: String,
    ): UpdateCheckResult =
        try {
            val profile =
                snapshot.app.sourceHost?.let(SourceContractProfile::forgejo)
                    ?: SourceContractProfile.githubDirect()
            val singleBatch =
                IngressGate.admit(
                    RawWindowInput(
                        batchId = "forced-$operationId",
                        observedAtMonotonicMs = 1L,
                        sourceProfile = profile,
                        rawReleases = listOf(release.toRawReleaseEntry()),
                    ),
                )
            if (singleBatch == null) {
                storedResult(snapshot.app)
            } else {
                val matchedRelease = singleBatch.releases.firstOrNull()
                val matchedAsset =
                    matchedRelease?.assets?.firstOrNull { it.id == asset.id && asset.id > 0L }
                        ?: matchedRelease?.assets?.firstOrNull { it.name == asset.name }
                if (matchedRelease == null || matchedAsset == null) {
                    storedResult(snapshot.app)
                } else {
                    val sortTime = ScopeNarrower.effectiveSortTime(matchedRelease, matchedAsset)
                    val forcedMatch =
                        SelectedAssetMatch(
                            release = matchedRelease,
                            asset = matchedAsset,
                            variantWasLost = false,
                            effectiveSortTimeIso = sortTime.first,
                            effectiveSortTimeMs = sortTime.second,
                        )
                    runCheckAttempt(
                        snapshot = snapshot,
                        batch = singleBatch,
                        recordUnmatched = false,
                        forced = forcedMatch,
                        operationId = operationId,
                        userInitiated = true,
                        attemptsLeft = ATTEMPTS,
                        directGitHubFallback = null,
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error("Failed to record the refreshed release for ${snapshot.app.packageName}", e)
            storedResult(snapshot.app)
        }

    fun resolveTrackedRelease(
        snapshot: UpdateSnapshot,
        batch: ObservationBatch,
    ): ResolvedRelease? {
        val evalInput =
            UpdateEvaluationInput(
                app = snapshot.app.toDomain(),
                binding = snapshot.toBindingState(),
                systemVersionCode = snapshot.app.installedVersionCode,
                repoSiblings = snapshot.repoSiblings.map { it.toDomain() },
                canReadInstalledFile = false,
            )
        val narrowed = ScopeNarrower.narrow(batch, evalInput, matcher)
        val target = narrowed.matchedTarget ?: return null
        return ResolvedRelease(
            release = target.release.toGithubRelease(),
            primaryAsset = target.asset.toGithubAsset(),
            variantWasLost = target.variantWasLost,
        )
    }

    @Suppress("LongParameterList", "ReturnCount")
    private suspend fun runCheckAttempt(
        snapshot: UpdateSnapshot,
        batch: ObservationBatch,
        recordUnmatched: Boolean,
        forced: SelectedAssetMatch?,
        operationId: String,
        userInitiated: Boolean,
        attemptsLeft: Int,
        directGitHubFallback: (suspend () -> ObservationBatch?)?,
    ): UpdateCheckResult {
        val attemptId = (ATTEMPTS - attemptsLeft + 1).toString()
        val app = snapshot.app
        val evalInput = buildEvaluationInput(snapshot, forced == null)
        val initialNarrowed = buildInitialNarrowed(batch, evalInput, forced, matcher)
        val currentNowMs = nowMs()
        val effectiveBatch =
            resolveAuthoritativeBatch(
                app = app,
                batch = batch,
                target = initialNarrowed.matchedTarget,
                forced = forced,
                nowMs = currentNowMs,
                directGitHubFallback = directGitHubFallback,
            )
        val effectiveNarrowed =
            if (effectiveBatch === batch) {
                initialNarrowed
            } else {
                buildInitialNarrowed(effectiveBatch, evalInput, forced, matcher)
            }
        val guardRegression =
            WindowRegressionGuard.shouldGuard(
                app = app,
                batch = effectiveBatch,
                forced = forced,
                userInitiated = userInitiated,
                recordUnmatched = recordUnmatched,
                nowMs = currentNowMs,
            )
        if (guardRegression && WindowRegressionGuard.regressesStored(app, effectiveBatch, effectiveNarrowed.matchedTarget)) {
            logger.debug("No progress for ${app.packageName}: the window is older than the stored release ${app.latestVersion}")
            return storedResult(app)
        }
        val finalDecision = evaluateWithOptionalProbe(effectiveBatch, effectiveNarrowed, evalInput, forced != null)
        reportDecision(finalDecision, operationId, attemptId)
        logger.debug(
            "[UPDATE-CHECK] ${app.packageName}: matched=${finalDecision.matchedTarget?.release?.tagName} " +
                "outcome=${finalDecision.result.availability}",
        )
        return if (finalDecision.matchedTarget == null && !recordUnmatched && !isOfferGone(app, effectiveBatch)) {
            storedResult(app)
        } else {
            commitOrRetry(
                snapshot = snapshot,
                batch = effectiveBatch,
                finalDecision = finalDecision,
                recordUnmatched = recordUnmatched,
                forced = forced,
                operationId = operationId,
                attemptId = attemptId,
                userInitiated = userInitiated,
                attemptsLeft = attemptsLeft,
            )
        }
    }

    @Suppress("LongParameterList")
    private suspend fun resolveAuthoritativeBatch(
        app: InstalledAppEntity,
        batch: ObservationBatch,
        target: SelectedAssetMatch?,
        forced: SelectedAssetMatch?,
        nowMs: Long,
        directGitHubFallback: (suspend () -> ObservationBatch?)?,
    ): ObservationBatch {
        val shouldFallback =
            forced == null &&
                directGitHubFallback != null &&
                WindowRegressionGuard.shouldDirectQueryGitHub(app, batch, target, nowMs)
        return if (shouldFallback) directGitHubFallback() ?: batch else batch
    }

    private suspend fun buildEvaluationInput(
        snapshot: UpdateSnapshot,
        canReadInstalledFile: Boolean,
    ): UpdateEvaluationInput {
        val app = snapshot.app
        val systemInfo = if (canReadInstalledFile) localProbePort.readSystemInfo(app.packageName) else null
        return UpdateEvaluationInput(
            app = app.toDomain(),
            binding = snapshot.toBindingState(),
            systemVersionCode = systemInfo?.versionCode?.takeIf { it > 0L } ?: app.installedVersionCode,
            systemLastUpdateTimeMs = systemInfo?.lastUpdateTime,
            systemSigningFingerprint = systemInfo?.signingFingerprint,
            repoSiblings = snapshot.repoSiblings.map { it.toDomain() },
            canReadInstalledFile = canReadInstalledFile,
            systemVersionName =
                systemInfo?.versionName?.takeIf {
                    it.isNotBlank() && it != SystemPackageInfo.UNKNOWN_VERSION_NAME
                },
        )
    }

    @Suppress("LongParameterList")
    private suspend fun commitOrRetry(
        snapshot: UpdateSnapshot,
        batch: ObservationBatch,
        finalDecision: ArbiterDecision.Final,
        recordUnmatched: Boolean,
        forced: SelectedAssetMatch?,
        operationId: String,
        attemptId: String,
        userInitiated: Boolean,
        attemptsLeft: Int,
    ): UpdateCheckResult {
        val matched = finalDecision.matchedTarget
        val variantReport =
            if (forced != null || matched == null) {
                VariantReport.Keep
            } else {
                VariantReport.Observed(wasLost = matched.variantWasLost)
            }
        val committed =
            store.commit(
                snapshot = snapshot,
                write = buildUpdateWrite(snapshot.app, finalDecision),
                variantReport = variantReport,
                operationId = operationId,
                attemptId = attemptId,
                stage = "decision",
            )
        if (committed) return finalDecision.result
        val fresh = if (attemptsLeft > 1) store.snapshot(snapshot.app.packageName) else null
        return if (fresh != null && fresh.app.updateCheckEnabled) {
            runCheckAttempt(
                snapshot = fresh,
                batch = batch,
                recordUnmatched = recordUnmatched,
                forced = forced,
                operationId = operationId,
                userInitiated = userInitiated,
                attemptsLeft = attemptsLeft - 1,
                directGitHubFallback = null,
            )
        } else {
            fresh?.let { storedResult(it.app) } ?: finalDecision.result
        }
    }

    private suspend fun evaluateWithOptionalProbe(
        batch: ObservationBatch,
        initialNarrowed: NarrowedContext,
        initialInput: UpdateEvaluationInput,
        isForced: Boolean,
    ): ArbiterDecision.Final =
        when (val first = UpdateArbiter.decide(initialNarrowed, initialInput)) {
            is ArbiterDecision.Final -> {
                first
            }

            is ArbiterDecision.NeedsLocalProbe -> {
                val probe = localProbePort.probe(initialInput.app, first.request, matcher)
                val upgradedInput = upgradeInputFromProbe(initialInput, probe, matcher)
                val canRenarrow = !isForced && !probe.driftedDuringProbe
                val newlyClaimedVariant = hasNewVariantPin(initialInput.app, upgradedInput.app)
                val claimedAssetNameChanged = initialInput.app.installedAssetName != upgradedInput.app.installedAssetName
                val claimedReleasePresent = probe.claimedRelease != null && probe.claimedAsset != null
                val shouldRenarrow = newlyClaimedVariant || claimedAssetNameChanged || claimedReleasePresent
                val renarrowed =
                    if (canRenarrow && shouldRenarrow) {
                        ScopeNarrower.narrow(batch, upgradedInput, matcher)
                    } else {
                        initialNarrowed
                    }
                when (val second = UpdateArbiter.decide(renarrowed, upgradedInput, probe)) {
                    is ArbiterDecision.Final -> {
                        second
                    }

                    is ArbiterDecision.NeedsLocalProbe -> {
                        ArbiterDecision.Final(
                            result = UpdateCheckResult(UpdateAvailability.UpToDate, UpdateReason.UP_TO_DATE),
                            matchedTarget = renarrowed.matchedTarget,
                        )
                    }
                }
            }
        }

    private fun buildUpdateWrite(
        app: InstalledAppEntity,
        decision: ArbiterDecision.Final,
    ): UpdateWrite {
        val matched = decision.matchedTarget
        return when {
            matched == null -> {
                UpdateWrite.Unmatched(decision.result)
            }

            decision.result.availability is UpdateAvailability.Unknown -> {
                UpdateWrite.Unverified(decision.result)
            }

            else -> {
                val claimedWrite =
                    decision.claimedInstall?.let { claimed ->
                        val shouldPinVariant =
                            app.preferredAssetVariant == null &&
                                app.assetGlobPattern.isNullOrBlank()
                        ClaimedInstallWrite(
                            release = claimed.release.toGithubRelease(),
                            asset = claimed.asset.toGithubAsset(),
                            digest = claimed.localDigest,
                            boundAt = claimed.boundAt,
                            effectivePublishedAt = ScopeNarrower.effectiveSortTime(claimed.release, claimed.asset).first,
                            claimedVariant =
                                if (shouldPinVariant) {
                                    LocalProbePort.deriveVariantPin(claimed.release, claimed.asset, matcher)
                                } else {
                                    null
                                },
                        )
                    }
                UpdateWrite.Known(
                    latestMatch = ReleaseMatch(matched.release.toGithubRelease(), matched.asset.toGithubAsset()),
                    isUpdateAvailable = decision.result.availability == UpdateAvailability.UpdateAvailable,
                    outcome = decision.result,
                    latestEffectivePublishedAt = matched.effectiveSortTimeIso,
                    skipBecameStale = decision.skipBecameStale,
                    adoptMatchedTag = decision.adoptMatchedTag,
                    claimedInstall = claimedWrite,
                    backfilledPublishedAt = decision.backfilledInstalledPublishedAt,
                    localOnlyDigest = decision.localOnlyDigest,
                    localOnlyInstalledAt = decision.localOnlyInstalledAt,
                    adoptedInstalledTag = decision.adoptedInstalledTag,
                )
            }
        }
    }

    private fun reportDecision(
        decision: ArbiterDecision.Final,
        operationId: String,
        attemptId: String,
    ) {
        val result = decision.result
        val outcomeName =
            when (result.availability) {
                UpdateAvailability.UpdateAvailable -> "updateAvailable"
                UpdateAvailability.UpToDate -> "upToDate"
                is UpdateAvailability.Unknown -> "unknown"
            }
        reporter.report(
            UpdateDecision(
                outcome = outcomeName,
                severity = DiagnosticSeverity.INFO,
                decisionKind = outcomeName,
                evidenceCategory = result.advisory?.name ?: result.reason.name,
                comparisonResult = outcomeName,
                operationId = operationId,
                stage = "decision",
                attemptId = attemptId,
                reasonCode = result.reason.name,
            ),
        )
    }

    private companion object {
        const val ATTEMPTS = 2
    }
}

private fun buildInitialNarrowed(
    batch: ObservationBatch,
    evalInput: UpdateEvaluationInput,
    forced: SelectedAssetMatch?,
    matcher: AssetPlatformMatcher,
): NarrowedContext =
    if (forced != null) {
        NarrowedContext(
            batch = batch,
            appOwnedReleases = batch.releases,
            installedAnchor = null,
            installedIsPreRelease = VersionMath.isPreReleaseTag(evalInput.app.installedVersion),
            matchedTarget = forced,
            isForcedSelection = true,
        )
    } else {
        ScopeNarrower.narrow(batch, evalInput, matcher)
    }

private fun upgradeInputFromProbe(
    input: UpdateEvaluationInput,
    probe: LocalProbeResult,
    matcher: AssetPlatformMatcher,
): UpdateEvaluationInput {
    if (probe.driftedDuringProbe) return input
    val claimedRelease = probe.claimedRelease
    val claimedAsset = probe.claimedAsset
    val localDigest = probe.localDigest
    return when {
        claimedRelease != null && claimedAsset != null -> {
            val upgradedApp =
                applyClaimedVariantPin(
                    app = input.app,
                    claimedRelease = claimedRelease,
                    claimedAsset = claimedAsset,
                    claimedVariant = probe.claimedVariant,
                    matcher = matcher,
                ).copy(
                    installedVersion = claimedRelease.tagName,
                    installedAssetName = claimedAsset.name,
                )
            val effectivePublishedAt = ScopeNarrower.effectiveSortTime(claimedRelease, claimedAsset).first
            input.copy(
                app = upgradedApp,
                binding =
                    InstallBindingState.VerifiedBound(
                        releaseId = claimedRelease.id,
                        assetId = claimedAsset.id,
                        assetDigest = localDigest,
                        releasePublishedAt = effectivePublishedAt,
                        boundAt = probe.observedInstalledAt ?: input.systemLastUpdateTimeMs,
                    ),
            )
        }

        localDigest != null && input.binding is InstallBindingState.Unbound -> {
            input.copy(
                binding = InstallBindingState.LocalDigestOnly(localDigest, probe.localSize),
            )
        }

        else -> {
            input
        }
    }
}

private fun applyClaimedVariantPin(
    app: InstalledApp,
    claimedRelease: ReleaseCandidate,
    claimedAsset: AssetCandidate,
    claimedVariant: String?,
    matcher: AssetPlatformMatcher,
): InstalledApp {
    val shouldPinVariant = app.preferredAssetVariant == null && app.assetGlobPattern.isNullOrBlank()
    if (!shouldPinVariant) return app
    val pin = LocalProbePort.deriveVariantPin(claimedRelease, claimedAsset, matcher)
    return when {
        pin != null -> {
            app.copy(
                preferredAssetVariant = pin.variant ?: claimedVariant,
                preferredAssetTokens = pin.tokens,
                assetGlobPattern = pin.glob,
                pickedAssetIndex = pin.pickedIndex,
                pickedAssetSiblingCount = pin.siblingCount,
            )
        }

        claimedVariant != null -> {
            app.copy(preferredAssetVariant = claimedVariant)
        }

        else -> {
            app
        }
    }
}

private fun hasNewVariantPin(
    before: InstalledApp,
    after: InstalledApp,
): Boolean =
    after.preferredAssetVariant != before.preferredAssetVariant ||
        after.preferredAssetTokens != before.preferredAssetTokens ||
        after.assetGlobPattern != before.assetGlobPattern

private class InstallerAssetMatcher(
    private val installer: Installer,
) : AssetPlatformMatcher {
    override fun isInstallable(assetName: String): Boolean = installer.isAssetInstallable(assetName)

    override fun choosePrimary(candidates: List<AssetCandidate>): AssetCandidate? {
        if (candidates.isEmpty()) return null
        val byName = candidates.associateBy { it.name }
        val chosen = installer.choosePrimaryAsset(candidates.map { it.toGithubAsset() })
        return chosen?.let { byName[it.name] }
    }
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
                    UpdateReason.VERSION_ADVANCED
                } else {
                    UpdateReason.UP_TO_DATE
                },
        )

internal object WindowRegressionGuard {
    internal const val STORED_RELEASE_GUARD_TTL_MS = 24 * 60 * 60 * 1000L

    @Suppress("LongParameterList")
    fun shouldGuard(
        app: InstalledAppEntity,
        batch: ObservationBatch,
        forced: SelectedAssetMatch?,
        userInitiated: Boolean = false,
        recordUnmatched: Boolean = true,
        nowMs: Long = Clock.System.now().toEpochMilliseconds(),
    ): Boolean {
        val sourceKind = batch.sourceProfile.sourceKind
        val isAuthoritativeSource =
            (recordUnmatched || userInitiated) &&
                (sourceKind == SourceKind.GITHUB_DIRECT || sourceKind == SourceKind.FORGEJO)
        val guardableSource = !isAuthoritativeSource && !isStoredReleaseAgedOut(app, nowMs)
        val hasGuardTarget = app.isUpdateAvailable || sourceKind == SourceKind.KOMI_BACKEND
        return forced == null && guardableSource && hasGuardTarget
    }

    // When the backend cache window is younger than 24h for a GitHub app and predates the stored
    // latest release or omits its stored asset, perform one direct GitHub query and trust its answer.
    fun shouldDirectQueryGitHub(
        app: InstalledAppEntity,
        batch: ObservationBatch,
        matched: SelectedAssetMatch?,
        nowMs: Long = Clock.System.now().toEpochMilliseconds(),
    ): Boolean {
        val isBackendGithub =
            batch.sourceProfile.sourceKind == SourceKind.KOMI_BACKEND &&
                app.sourceHost.isNullOrBlank()
        if (!isBackendGithub || isStoredReleaseAgedOut(app, nowMs)) return false
        return windowPredatesStored(app, batch, batch.sourceProfile.idsAreMonotonic) ||
            (matched == null && unmatchedBatchRegressesStored(app, batch, batch.sourceProfile.idsAreMonotonic))
    }

    fun isStoredReleaseAgedOut(
        app: InstalledAppEntity,
        nowMs: Long,
    ): Boolean {
        val storedMs =
            VersionMath
                .publishedAtOrNull(app.latestReleasePublishedAt)
                ?.let { Instant.parse(it).toEpochMilliseconds() }
                ?: return false
        return nowMs - storedMs >= STORED_RELEASE_GUARD_TTL_MS
    }

    private fun windowPredatesStored(
        app: InstalledAppEntity,
        batch: ObservationBatch,
        idsAreMonotonic: Boolean,
    ): Boolean =
        unmatchedBatchRegressesStored(app, batch, idsAreMonotonic) ||
            isStoredLatestAssetMissing(app, batch)

    private fun isStoredLatestAssetMissing(
        app: InstalledAppEntity,
        batch: ObservationBatch,
    ): Boolean {
        val storedRelease =
            app.latestVersion
                ?.takeIf { it.isNotBlank() }
                ?.let { latestTag -> findStoredLatestRelease(app, batch, latestTag) }
                ?: return false
        val storedAssetId = app.latestAssetId?.takeIf { it > 0L }
        val storedDigest = ArtifactDigest.canonical(app.latestAssetDigest)
        val storedName = app.latestAssetName?.takeIf { it.isNotBlank() }
        val hasAssetIdentity = storedAssetId != null || storedDigest != null || storedName != null
        return hasAssetIdentity &&
            storedRelease.assets.none { matchesStoredAsset(it, storedAssetId, storedDigest, storedName) }
    }

    fun regressesStored(
        app: InstalledAppEntity,
        batch: ObservationBatch,
        matched: SelectedAssetMatch?,
    ): Boolean {
        val idsAreMonotonic = batch.sourceProfile.idsAreMonotonic
        return if (matched == null) {
            unmatchedBatchRegressesStored(app, batch, idsAreMonotonic)
        } else {
            windowPredatesStored(app, batch, idsAreMonotonic) &&
                matchedTargetRegressesStored(app, matched, idsAreMonotonic)
        }
    }

    private fun unmatchedBatchRegressesStored(
        app: InstalledAppEntity,
        batch: ObservationBatch,
        idsAreMonotonic: Boolean,
    ): Boolean {
        if (app.latestVersion.isNullOrBlank()) return false
        val storedPublishedAt = VersionMath.publishedAtOrNull(app.latestReleasePublishedAt)
        val timeRegressed =
            storedPublishedAt != null &&
                batch.releases.none { release -> reachesStoredTime(app, release, storedPublishedAt) }
        val storedReleaseId = app.latestReleaseId
        val idRegressed =
            idsAreMonotonic &&
                storedReleaseId != null &&
                batch.releases.none { (it.id ?: Long.MIN_VALUE) >= storedReleaseId }
        return timeRegressed || idRegressed
    }

    private fun matchedTargetRegressesStored(
        app: InstalledAppEntity,
        matched: SelectedAssetMatch,
        idsAreMonotonic: Boolean,
    ): Boolean {
        val storedPublishedAt = app.latestReleasePublishedAt
        val matchedPublishedAt = matched.effectiveSortTimeIso
        val publishedRegressed =
            storedPublishedAt != null &&
                matchedPublishedAt != null &&
                VersionMath.isPublishedAtAfter(storedPublishedAt, matchedPublishedAt)
        val assetRegressed = isSameReleaseAssetRegressed(app, matched, idsAreMonotonic)
        val versionRegressed = VersionMath.isVersionNewer(app.latestVersion, matched.release.tagName)
        val releaseIdRegressed = isSameTagReleaseIdRegressed(app, matched, idsAreMonotonic)
        return publishedRegressed || assetRegressed || versionRegressed || releaseIdRegressed
    }

    private fun isSameReleaseAssetRegressed(
        app: InstalledAppEntity,
        matched: SelectedAssetMatch,
        idsAreMonotonic: Boolean,
    ): Boolean {
        val storedAssetId = app.latestAssetId
        val matchedAssetId = matched.asset.id
        val sameRelease = idsAreMonotonic && app.latestReleaseId != null && app.latestReleaseId == matched.release.id
        return sameRelease && storedAssetId != null && matchedAssetId != null && matchedAssetId < storedAssetId
    }

    private fun isSameTagReleaseIdRegressed(
        app: InstalledAppEntity,
        matched: SelectedAssetMatch,
        idsAreMonotonic: Boolean,
    ): Boolean {
        val storedReleaseId = app.latestReleaseId
        val matchedReleaseId = matched.release.id
        return idsAreMonotonic &&
            VersionMath.isExactSameVersion(app.latestVersion, matched.release.tagName) &&
            storedReleaseId != null &&
            matchedReleaseId != null &&
            matchedReleaseId < storedReleaseId
    }
}

// Only asked when nothing in the list fits. The Details page lists fewer releases than a check reads, so a missing
// release proves nothing unless the list also holds an older one.
private fun isOfferGone(
    app: InstalledAppEntity,
    batch: ObservationBatch,
): Boolean {
    val offeredId = app.latestReleaseId
    val isListed = batch.releases.any { it.tagName == app.latestVersion || (offeredId != null && it.id == offeredId) }
    val isDeleted =
        offeredId != null &&
            batch.sourceProfile.idsAreMonotonic &&
            batch.releases.any { (it.id ?: Long.MAX_VALUE) < offeredId }
    val isUnwantedBeta = !app.includePreReleases && VersionMath.isPreReleaseTag(app.latestVersion)
    return app.isUpdateAvailable && batch.releases.isNotEmpty() && (isListed || isDeleted || isUnwantedBeta)
}

private fun findStoredLatestRelease(
    app: InstalledAppEntity,
    batch: ObservationBatch,
    latestTag: String,
): ReleaseCandidate? =
    batch.releases.firstOrNull { release ->
        (app.latestReleaseId != null && release.id == app.latestReleaseId) ||
            VersionMath.isExactSameVersion(release.tagName, latestTag)
    }

// A rolling release keeps its first publish date while its files are replaced. The stored time is the time of
// the file, so it has to be compared with the same file here.
private fun reachesStoredTime(
    app: InstalledAppEntity,
    release: ReleaseCandidate,
    storedPublishedAt: String,
): Boolean {
    val storedAssetId = app.latestAssetId?.takeIf { it > 0L }
    val storedDigest = ArtifactDigest.canonical(app.latestAssetDigest)
    val storedName = app.latestAssetName?.takeIf { it.isNotBlank() }
    val files =
        release.assets
            .filter { matchesStoredAsset(it, storedAssetId, storedDigest, storedName) }
            .ifEmpty { release.assets }
    val times =
        files
            .map { ScopeNarrower.effectiveSortTime(release, it).first }
            .ifEmpty { listOf(release.effectivePublishedAt) }
    return times.any { time ->
        VersionMath.publishedAtOrNull(time) != null && !VersionMath.isPublishedAtAfter(storedPublishedAt, time)
    }
}

private fun matchesStoredAsset(
    asset: AssetCandidate,
    storedAssetId: Long?,
    storedDigest: String?,
    storedName: String?,
): Boolean =
    (storedAssetId != null && asset.id == storedAssetId) ||
        (storedDigest != null && ArtifactDigest.matches(storedDigest, asset.artifactDigest)) ||
        (storedName != null && asset.name == storedName)

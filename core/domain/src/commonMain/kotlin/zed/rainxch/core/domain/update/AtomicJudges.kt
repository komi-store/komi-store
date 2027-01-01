package zed.rainxch.core.domain.update

import zed.rainxch.core.domain.model.installation.ArtifactDigest
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.installation.hasPendingIdentity
import zed.rainxch.core.domain.model.update.UpdateReason
import zed.rainxch.core.domain.utils.VersionMath

internal enum class VetoKind {
    SKIPPED,
    IDENTICAL_BYTES,
    SAME_RELEASE_ASSET_REGRESSED,
    DOWNGRADE_REQUIRED,
    SAME_VERSION_CODE,
    DEVICE_VERSION_MATCHED_LATEST,
    ALREADY_AT_NEWER_LINE,
    SAME_TAG_UNPROVEN,
    OLDER_TIMELINE,
    INSUFFICIENT_EVIDENCE,
}

internal sealed interface JudgeSignal {
    data class Veto(
        val kind: VetoKind,
        val advisory: UpdateAdvisory? = null,
    ) : JudgeSignal

    data class ProveUpdate(
        val reason: UpdateReason,
        val advisory: UpdateAdvisory? = null,
    ) : JudgeSignal

    data object NeedsLocalProbe : JudgeSignal

    data object Abstain : JudgeSignal
}

internal object AtomicJudges {
    fun judgePolicyAndSkip(
        matched: SelectedAssetMatch,
        state: UpdateEvaluationInput,
    ): JudgeSignal {
        val skipped = state.app.skippedReleaseTag
        val matchesSkipped = skipped != null && VersionMath.isExactSameVersion(matched.release.tagName, skipped)
        return if (!matchesSkipped) {
            JudgeSignal.Abstain
        } else if (isSkipSuperseded(matched, state)) {
            JudgeSignal.Abstain
        } else {
            JudgeSignal.Veto(VetoKind.SKIPPED)
        }
    }

    fun computeSkipBecameStale(
        matched: SelectedAssetMatch,
        state: UpdateEvaluationInput,
    ): Boolean {
        val skipped = state.app.skippedReleaseTag ?: return false
        val matchesSkipped = VersionMath.isExactSameVersion(matched.release.tagName, skipped)
        return if (matchesSkipped) {
            isSkipSuperseded(matched, state)
        } else {
            val matchedCoord = VersionCoordinate.classify(matched.release.tagName)
            val skippedCoord = VersionCoordinate.classify(skipped)
            val cmp = VersionCoordinate.compareSameSystem(matchedCoord, skippedCoord)
            cmp != null && cmp > 0
        }
    }

    fun judgeContentDigest(
        matched: SelectedAssetMatch,
        state: UpdateEvaluationInput,
        localProbe: LocalProbeResult?,
    ): JudgeSignal {
        val matchedDigest = matched.asset.artifactDigest ?: return JudgeSignal.Abstain
        val installedDigest = JudgeEvidence.effectiveInstalledDigest(state.binding, localProbe)
        val equalBytes = installedDigest != null && ArtifactDigest.matches(installedDigest, matchedDigest)
        return if (equalBytes) JudgeSignal.Veto(VetoKind.IDENTICAL_BYTES) else JudgeSignal.Abstain
    }

    fun judgeSameReleaseAssetRegression(
        matched: SelectedAssetMatch,
        state: UpdateEvaluationInput,
        idsAreMonotonic: Boolean,
    ): JudgeSignal {
        val bound = state.binding as? InstallBindingState.VerifiedBound ?: return JudgeSignal.Abstain
        val sameRelease = matched.release.id != null && bound.releaseId != null && matched.release.id == bound.releaseId
        val regressed =
            idsAreMonotonic &&
                sameRelease &&
                matched.asset.id != null &&
                bound.assetId != null &&
                matched.asset.id < bound.assetId
        return if (regressed) JudgeSignal.Veto(VetoKind.SAME_RELEASE_ASSET_REGRESSED) else JudgeSignal.Abstain
    }

    fun judgeVersionCodeAndSigner(
        matched: SelectedAssetMatch,
        state: UpdateEvaluationInput,
        localProbe: LocalProbeResult?,
    ): JudgeSignal {
        val remoteCode = matched.asset.versionCode ?: 0L
        val systemCode = state.systemVersionCode
        if (remoteCode <= 0L || systemCode <= 0L) return JudgeSignal.Abstain
        val sameTag =
            VersionMath.isExactSameVersion(matched.release.tagName, state.app.installedVersion) ||
                VersionMath.isSameVersion(matched.release.tagName, state.app.installedVersion)
        val bytesDiffer = JudgeEvidence.hasProvenDifferentBytes(null, matched, state.binding, localProbe)
        return when {
            remoteCode < systemCode -> {
                JudgeSignal.Veto(VetoKind.DOWNGRADE_REQUIRED, UpdateAdvisory.DOWNGRADE_REQUIRED)
            }

            remoteCode > systemCode -> {
                val conflict = JudgeEvidence.hasSignerConflict(matched.asset.signingFingerprint, state)
                JudgeSignal.ProveUpdate(
                    reason = UpdateReason.VERSION_ADVANCED,
                    advisory = if (conflict) UpdateAdvisory.SIGNER_CONFLICT else null,
                )
            }

            sameTag && !bytesDiffer -> {
                JudgeSignal.Veto(VetoKind.SAME_VERSION_CODE)
            }

            else -> {
                JudgeSignal.Abstain
            }
        }
    }

    fun judgeVersionStringOrder(
        narrowed: NarrowedContext,
        matched: SelectedAssetMatch,
        state: UpdateEvaluationInput,
    ): JudgeSignal =
        when (narrowed.deviceVersionResolution) {
            is DeviceVersionResolution.MatchedLatestTag -> {
                JudgeSignal.Veto(VetoKind.DEVICE_VERSION_MATCHED_LATEST)
            }

            is DeviceVersionResolution.AheadOfLatest -> {
                JudgeSignal.Veto(VetoKind.ALREADY_AT_NEWER_LINE, UpdateAdvisory.LOCAL_AHEAD_OF_REMOTE)
            }

            is DeviceVersionResolution.MatchedReleaseInWindow,
            DeviceVersionResolution.UseStored,
            -> {
                val effectiveInstalledTag = resolveEffectiveInstalledTag(narrowed, state)
                val instCoord = VersionCoordinate.classify(effectiveInstalledTag)
                val matchCoord = VersionCoordinate.classify(matched.release.tagName)
                val coreCmp =
                    if (VersionCoordinate.sameSystem(instCoord, matchCoord)) {
                        VersionCoordinate.compareCore(matchCoord, instCoord)
                    } else {
                        null
                    }
                evaluateCoreComparison(coreCmp, instCoord, matchCoord, narrowed, matched)
            }
        }

    fun judgeSameSlotRebuild(
        narrowed: NarrowedContext,
        matched: SelectedAssetMatch,
        state: UpdateEvaluationInput,
        localProbe: LocalProbeResult?,
    ): JudgeSignal = SameSlotJudge.judge(narrowed, matched, state, localProbe)

    fun judgePublishTimeline(
        narrowed: NarrowedContext,
        matched: SelectedAssetMatch,
        state: UpdateEvaluationInput,
    ): JudgeSignal = TimelineJudge.judge(narrowed, matched, state)

    fun isStoredUpdateStillPending(
        matched: SelectedAssetMatch,
        app: InstalledApp,
    ): Boolean =
        app.isUpdateAvailable &&
            (
                VersionMath.isExactSameVersion(matched.release.tagName, app.latestVersion) ||
                    !VersionMath.isPublishedAtAfter(app.latestReleasePublishedAt, matched.effectiveSortTimeIso)
            )

    private fun isSkipSuperseded(
        matched: SelectedAssetMatch,
        state: UpdateEvaluationInput,
    ): Boolean {
        val app = state.app
        val isRolling = VersionCoordinate.classify(matched.release.tagName).isMutableRollingSlot
        val storedPublishedAt = app.latestReleasePublishedAt?.takeIf { it.isNotBlank() }
        val timeAdvanced =
            isRolling &&
                storedPublishedAt != null &&
                VersionMath.isPublishedAtAfter(matched.effectiveSortTimeIso, storedPublishedAt)
        return timeAdvanced &&
            (
                !JudgeEvidence.hasStoredComparableIdentity(matched, app) ||
                    VersionMath.assetBuildChanged(
                        matchedReleaseId = matched.release.id,
                        matchedAssetId = matched.asset.id,
                        matchedDigest = matched.asset.artifactDigest,
                        matchedSize = matched.asset.artifactSize,
                        storedReleaseId = app.latestReleaseId,
                        storedAssetId = app.latestAssetId,
                        storedDigest = app.latestAssetDigest,
                        storedSize = app.latestAssetSize,
                    )
            )
    }
}

private fun resolveEffectiveInstalledTag(
    narrowed: NarrowedContext,
    state: UpdateEvaluationInput,
): String {
    val anchor = narrowed.installedAnchor
    return if (anchor != null && !VersionCoordinate.classify(anchor.tagName).isMutableRollingSlot) {
        anchor.tagName
    } else {
        state.app.installedVersion
    }
}

private fun evaluateCoreComparison(
    coreCmp: Int?,
    instCoord: VersionCoordinate,
    matchCoord: VersionCoordinate,
    narrowed: NarrowedContext,
    matched: SelectedAssetMatch,
): JudgeSignal =
    when {
        coreCmp == null -> {
            JudgeSignal.Abstain
        }

        coreCmp > 0 -> {
            JudgeSignal.ProveUpdate(UpdateReason.VERSION_ADVANCED)
        }

        coreCmp < 0 -> {
            if (narrowed.installedIsPreRelease && !matched.release.isEffectivelyPreRelease) {
                JudgeSignal.Veto(VetoKind.DOWNGRADE_REQUIRED, UpdateAdvisory.DOWNGRADE_REQUIRED)
            } else {
                JudgeSignal.Veto(VetoKind.ALREADY_AT_NEWER_LINE)
            }
        }

        else -> {
            judgeEqualCoreOrder(
                instCoord = instCoord,
                matchCoord = matchCoord,
                installedIsPre = narrowed.installedIsPreRelease,
                matchedIsPre = matched.release.isEffectivelyPreRelease,
            )
        }
    }

private fun judgeEqualCoreOrder(
    instCoord: VersionCoordinate,
    matchCoord: VersionCoordinate,
    installedIsPre: Boolean,
    matchedIsPre: Boolean,
): JudgeSignal =
    when {
        installedIsPre && !matchedIsPre -> {
            JudgeSignal.ProveUpdate(UpdateReason.VERSION_ADVANCED)
        }

        !installedIsPre && matchedIsPre -> {
            JudgeSignal.Abstain
        }

        else -> {
            val sameSystemCmp = VersionCoordinate.compareSameSystem(matchCoord, instCoord)
            when {
                sameSystemCmp == null || sameSystemCmp == 0 -> JudgeSignal.Abstain
                sameSystemCmp > 0 -> JudgeSignal.ProveUpdate(UpdateReason.VERSION_ADVANCED)
                else -> JudgeSignal.Veto(VetoKind.ALREADY_AT_NEWER_LINE)
            }
        }
    }

private object SameSlotJudge {
    fun judge(
        narrowed: NarrowedContext,
        matched: SelectedAssetMatch,
        state: UpdateEvaluationInput,
        localProbe: LocalProbeResult?,
    ): JudgeSignal {
        val app = state.app
        val effectiveInstalledTag =
            narrowed.installedAnchor
                ?.tagName
                ?.takeUnless { VersionCoordinate.classify(it).isMutableRollingSlot }
                ?: app.installedVersion
        val sameTag = VersionMath.isRebuildCandidate(matched.release.tagName, effectiveInstalledTag)
        val isRollingSlot =
            VersionCoordinate.classify(app.installedVersion).isMutableRollingSlot ||
                VersionCoordinate.classify(matched.release.tagName).isMutableRollingSlot
        val bound = state.binding as? InstallBindingState.VerifiedBound
        val sameRelease = bound?.releaseId != null && matched.release.id == bound.releaseId
        return when {
            isRollingSlot -> judgeRollingSlot(narrowed, matched, state, bound, localProbe)
            !sameTag && !sameRelease -> JudgeSignal.Abstain
            bound != null -> judgeBoundFixedSameSlot(narrowed, matched, state, bound, localProbe)
            shouldRequestLocalProbe(matched, state, localProbe, isFixedTag = true) -> JudgeSignal.NeedsLocalProbe
            !app.detectAssetRebuildsInRelease -> JudgeSignal.Veto(VetoKind.OLDER_TIMELINE)
            JudgeEvidence.hasNoComparableEvidence(matched) -> JudgeSignal.Veto(VetoKind.INSUFFICIENT_EVIDENCE)
            else -> JudgeSignal.Abstain
        }
    }

    private fun judgeRollingSlot(
        narrowed: NarrowedContext,
        matched: SelectedAssetMatch,
        state: UpdateEvaluationInput,
        bound: InstallBindingState.VerifiedBound?,
        localProbe: LocalProbeResult?,
    ): JudgeSignal =
        when {
            bound != null -> {
                judgeBoundRollingSlot(narrowed, matched, state, bound, localProbe)
            }

            shouldRequestLocalProbe(matched, state, localProbe, isFixedTag = false) -> {
                JudgeSignal.NeedsLocalProbe
            }

            // Other bytes only mean newer inside the same rolling slot. A stable tag offered to a nightly build
            // always has other bytes, however old it is, so there the timeline decides.
            VersionCoordinate.classify(matched.release.tagName).isMutableRollingSlot &&
                localProbe?.isSplitApk != true &&
                JudgeEvidence.hasProvenDifferentBytes(narrowed, matched, state.binding, localProbe) -> {
                JudgeSignal.ProveUpdate(UpdateReason.VERSION_ADVANCED)
            }

            else -> {
                JudgeSignal.Abstain
            }
        }

    private fun judgeBoundRollingSlot(
        narrowed: NarrowedContext,
        matched: SelectedAssetMatch,
        state: UpdateEvaluationInput,
        bound: InstallBindingState.VerifiedBound,
        localProbe: LocalProbeResult?,
    ): JudgeSignal {
        if (isSameBoundAsset(bound, matched.asset, localProbe)) {
            return JudgeSignal.Veto(VetoKind.IDENTICAL_BYTES)
        }
        val sameRelease = bound.releaseId != null && matched.release.id == bound.releaseId
        val earlierDifferentRelease =
            !sameRelease && VersionMath.isPublishedAtAfter(bound.releasePublishedAt, matched.effectiveSortTimeIso)
        return when {
            earlierDifferentRelease -> {
                JudgeSignal.Veto(VetoKind.OLDER_TIMELINE)
            }

            !sameRelease && !VersionCoordinate.classify(matched.release.tagName).isMutableRollingSlot -> {
                JudgeSignal.Abstain
            }

            sameRelease && isSurvivingSiblingWithoutVersionAdvance(matched, state, bound) -> {
                JudgeSignal.Veto(VetoKind.OLDER_TIMELINE)
            }

            hasBoundRollingAdvance(narrowed, matched, state, bound, localProbe, sameRelease) -> {
                JudgeSignal.ProveUpdate(UpdateReason.VERSION_ADVANCED)
            }

            sameRelease -> {
                JudgeSignal.Veto(VetoKind.OLDER_TIMELINE)
            }

            else -> {
                JudgeSignal.Abstain
            }
        }
    }

    @Suppress("LongParameterList")
    private fun hasBoundRollingAdvance(
        narrowed: NarrowedContext,
        matched: SelectedAssetMatch,
        state: UpdateEvaluationInput,
        bound: InstallBindingState.VerifiedBound,
        localProbe: LocalProbeResult?,
        sameRelease: Boolean,
    ): Boolean {
        val idsMonotonic = narrowed.batch.sourceProfile.idsAreMonotonic
        val bytesDiffer =
            localProbe?.isSplitApk != true &&
                JudgeEvidence.hasProvenDifferentBytes(narrowed, matched, bound, localProbe)
        val sameReleaseAdvanced =
            sameRelease && isSameReleaseTrackedRebuild(narrowed, matched, state, bound, localProbe, idsMonotonic)
        val recreatedAdvanced =
            !sameRelease &&
                (
                    isRecreatedReleaseRebuild(narrowed, matched, bound, localProbe, idsMonotonic) ||
                        isFilenameRebuildAdvanced(matched, state, bound)
                )
        return bytesDiffer || sameReleaseAdvanced || recreatedAdvanced
    }

    private fun shouldRequestLocalProbe(
        matched: SelectedAssetMatch,
        state: UpdateEvaluationInput,
        localProbe: LocalProbeResult?,
        isFixedTag: Boolean,
    ): Boolean {
        val releaseHasDigestOrSize =
            matched.release.assets.any {
                it.artifactDigest != null || (it.artifactSize != null && it.artifactSize > 0L)
            }
        val bindingNeedsProbe =
            state.binding is InstallBindingState.Unbound ||
                (
                    state.binding is InstallBindingState.LocalDigestOnly &&
                        state.binding.localSize == null &&
                        matched.asset.artifactDigest == null &&
                        matched.asset.artifactSize != null &&
                        matched.asset.artifactSize > 0L
                )
        return localProbe == null &&
            (isFixedTag || releaseHasDigestOrSize) &&
            bindingNeedsProbe &&
            state.canReadInstalledFile &&
            !state.app.isPendingInstall &&
            !state.app.hasPendingIdentity
    }

    private fun judgeBoundFixedSameSlot(
        narrowed: NarrowedContext,
        matched: SelectedAssetMatch,
        state: UpdateEvaluationInput,
        bound: InstallBindingState.VerifiedBound,
        localProbe: LocalProbeResult?,
    ): JudgeSignal {
        val idsMonotonic = narrowed.batch.sourceProfile.idsAreMonotonic
        val sameRelease = bound.releaseId != null && matched.release.id == bound.releaseId
        return when {
            isSameBoundAsset(bound, matched.asset, localProbe) -> {
                JudgeSignal.Veto(VetoKind.IDENTICAL_BYTES)
            }

            !state.app.detectAssetRebuildsInRelease -> {
                JudgeSignal.Veto(VetoKind.OLDER_TIMELINE)
            }

            sameRelease && isSameReleaseTrackedRebuild(narrowed, matched, state, bound, localProbe, idsMonotonic) -> {
                JudgeSignal.ProveUpdate(UpdateReason.SAME_VERSION_REPUBLISHED)
            }

            !sameRelease &&
                (
                    isRecreatedReleaseRebuild(narrowed, matched, bound, localProbe, idsMonotonic) ||
                        isFilenameRebuildAdvanced(matched, state, bound)
                ) -> {
                JudgeSignal.ProveUpdate(UpdateReason.SAME_VERSION_REPUBLISHED)
            }

            sameRelease -> {
                JudgeSignal.Veto(VetoKind.OLDER_TIMELINE)
            }

            JudgeEvidence.isFilenameRegressed(state.app.installedAssetName, matched.asset.name) -> {
                JudgeSignal.Veto(VetoKind.OLDER_TIMELINE)
            }

            else -> {
                JudgeSignal.Abstain
            }
        }
    }

    @Suppress("LongParameterList")
    private fun isSameReleaseTrackedRebuild(
        narrowed: NarrowedContext,
        matched: SelectedAssetMatch,
        state: UpdateEvaluationInput,
        bound: InstallBindingState.VerifiedBound,
        localProbe: LocalProbeResult?,
        idsMonotonic: Boolean,
    ): Boolean {
        if (isSurvivingSiblingWithoutVersionAdvance(matched, state, bound)) {
            return false
        }
        val assetIdAdvanced = idsMonotonic && matched.asset.id != null && bound.assetId != null && matched.asset.id > bound.assetId
        val bytesDiffer = JudgeEvidence.hasProvenDifferentBytes(narrowed, matched, bound, localProbe)
        val assetTimeAdvanced = VersionMath.isPublishedAtAfter(matched.asset.effectiveUpdatedAt, bound.releasePublishedAt)
        val nameAdvanced = (JudgeEvidence.orderAssetVersions(state.app.installedAssetName, matched.asset.name) ?: 0) > 0
        return assetIdAdvanced || bytesDiffer || assetTimeAdvanced || nameAdvanced
    }

    private fun isSurvivingSiblingWithoutVersionAdvance(
        matched: SelectedAssetMatch,
        state: UpdateEvaluationInput,
        bound: InstallBindingState.VerifiedBound,
    ): Boolean {
        val boundDigest = ArtifactDigest.canonical(bound.assetDigest)
        val boundId = bound.assetId?.takeIf { it > 0L }
        val boundAssetStillPresent =
            matched.release.assets.any { asset ->
                (boundId != null && asset.id == boundId) ||
                    (boundDigest != null && ArtifactDigest.matches(boundDigest, asset.artifactDigest))
            }
        val nameAdvanced = (JudgeEvidence.orderAssetVersions(state.app.installedAssetName, matched.asset.name) ?: 0) > 0
        return boundAssetStillPresent && !nameAdvanced
    }

    private fun isRecreatedReleaseRebuild(
        narrowed: NarrowedContext,
        matched: SelectedAssetMatch,
        bound: InstallBindingState.VerifiedBound,
        localProbe: LocalProbeResult?,
        idsMonotonic: Boolean,
    ): Boolean {
        val timeRegressed = VersionMath.isPublishedAtAfter(bound.releasePublishedAt, matched.effectiveSortTimeIso)
        if (timeRegressed || !JudgeEvidence.hasProvenDifferentBytes(narrowed, matched, bound, localProbe)) return false
        val releaseIdAdvanced =
            idsMonotonic &&
                matched.release.id != null &&
                bound.releaseId != null &&
                matched.release.id > bound.releaseId
        val publishedAdvanced = VersionMath.isPublishedAtAfter(matched.effectiveSortTimeIso, bound.releasePublishedAt)
        val boundAssetOnlyDiffers = bound.releaseId == null && bound.assetId != null
        return releaseIdAdvanced || publishedAdvanced || boundAssetOnlyDiffers
    }

    private fun isFilenameRebuildAdvanced(
        matched: SelectedAssetMatch,
        state: UpdateEvaluationInput,
        bound: InstallBindingState.VerifiedBound,
    ): Boolean {
        val order = JudgeEvidence.orderAssetVersions(state.app.installedAssetName, matched.asset.name)
        val timeAdvanced = VersionMath.isPublishedAtAfter(matched.effectiveSortTimeIso, bound.releasePublishedAt)
        val buildDiffers =
            VersionMath.assetBuildChanged(
                matchedReleaseId = matched.release.id,
                matchedAssetId = matched.asset.id,
                matchedDigest = matched.asset.artifactDigest,
                matchedSize = matched.asset.artifactSize,
                storedReleaseId = bound.releaseId,
                storedAssetId = bound.assetId,
                storedDigest = bound.assetDigest,
                storedSize = null,
            )
        return (order != null && order > 0) || (order != -1 && timeAdvanced && buildDiffers)
    }
}

private fun isSameBoundAsset(
    bound: InstallBindingState.VerifiedBound,
    asset: AssetCandidate,
    localProbe: LocalProbeResult?,
): Boolean {
    if (localProbe?.bytesProvenDifferent == true) return false
    val boundDigest = ArtifactDigest.canonical(bound.assetDigest)
    val matchedDigest = asset.artifactDigest
    return when {
        boundDigest != null && matchedDigest != null -> boundDigest == matchedDigest
        else -> bound.assetId != null && asset.id != null && bound.assetId == asset.id
    }
}

private object TimelineJudge {
    fun judge(
        narrowed: NarrowedContext,
        matched: SelectedAssetMatch,
        state: UpdateEvaluationInput,
    ): JudgeSignal {
        val isRollingSlot =
            VersionCoordinate.classify(state.app.installedVersion).isMutableRollingSlot ||
                VersionCoordinate.classify(matched.release.tagName).isMutableRollingSlot
        val sameTag = VersionMath.isRebuildCandidate(matched.release.tagName, state.app.installedVersion)
        if (!isRollingSlot && sameTag && !state.app.detectAssetRebuildsInRelease) {
            return JudgeSignal.Veto(VetoKind.OLDER_TIMELINE)
        }
        val needsProvenTime = ScopeNarrower.isStableOfferedToRollingBuild(narrowed, matched, state.app)
        val installedTimeMs =
            if (needsProvenTime) {
                resolveProvenTimeMs(narrowed, state)
            } else {
                resolveInstalledTimeMs(narrowed, matched, state)
            }
        val boundReleaseId = (state.binding as? InstallBindingState.VerifiedBound)?.releaseId
        val installedReleaseId = (boundReleaseId ?: narrowed.installedAnchor?.id).takeUnless { needsProvenTime }
        val matchedTimeMs = matched.effectiveSortTimeMs
        val updateReason =
            if (sameTag && !isRollingSlot) {
                UpdateReason.SAME_VERSION_REPUBLISHED
            } else {
                UpdateReason.VERSION_ADVANCED
            }
        return when {
            installedTimeMs != null && matchedTimeMs != null -> {
                compareTimeline(
                    matched = matched,
                    installedTimeMs = installedTimeMs,
                    installedReleaseId = installedReleaseId,
                    idsMonotonic = narrowed.batch.sourceProfile.idsAreMonotonic,
                    updateReason = updateReason,
                )
            }

            JudgeEvidence.hasNoComparableEvidence(matched) -> {
                JudgeSignal.Veto(VetoKind.INSUFFICIENT_EVIDENCE)
            }

            else -> {
                JudgeSignal.Abstain
            }
        }
    }

    private fun compareTimeline(
        matched: SelectedAssetMatch,
        installedTimeMs: Long,
        installedReleaseId: Long?,
        idsMonotonic: Boolean,
        updateReason: UpdateReason,
    ): JudgeSignal {
        val matchedTimeMs = matched.effectiveSortTimeMs ?: return JudgeSignal.Abstain
        val tieBreakWon =
            matchedTimeMs == installedTimeMs &&
                idsMonotonic &&
                matched.release.id != null &&
                installedReleaseId != null &&
                matched.release.id > installedReleaseId
        return if (matchedTimeMs > installedTimeMs || tieBreakWon) {
            JudgeSignal.ProveUpdate(updateReason)
        } else {
            JudgeSignal.Veto(VetoKind.OLDER_TIMELINE)
        }
    }

    // A rolling release keeps its id and first publish date while its files change, so neither dates the installed build.
    // Without a recorded install the time in the row is only a guess of an earlier check.
    private fun resolveProvenTimeMs(
        narrowed: NarrowedContext,
        state: UpdateEvaluationInput,
    ): Long? {
        val recordedTime = (state.binding as? InstallBindingState.VerifiedBound)?.releasePublishedAt
        return ScopeNarrower.installedBuildTime(narrowed, state.binding)?.second
            ?: VersionMath
                .parsePublishedAtToInstant(recordedTime)
                ?.toEpochMilliseconds()
                ?.takeIf { it != narrowed.installedAnchor?.effectivePublishedAtEpochMs }
    }

    private fun resolveInstalledTimeMs(
        narrowed: NarrowedContext,
        matched: SelectedAssetMatch,
        state: UpdateEvaluationInput,
    ): Long? {
        val boundTime =
            (state.binding as? InstallBindingState.VerifiedBound)
                ?.releasePublishedAt
                ?.let { VersionMath.parsePublishedAtToInstant(it)?.toEpochMilliseconds() }
        val storedRowTime =
            VersionMath
                .parsePublishedAtToInstant(state.app.installedReleasePublishedAt)
                ?.toEpochMilliseconds()
        val anchorTime = narrowed.installedAnchor?.effectivePublishedAtEpochMs
        val isOpaqueOrRolling =
            VersionCoordinate.classify(state.app.installedVersion) is VersionCoordinate.OpaqueOrRolling ||
                VersionCoordinate.classify(matched.release.tagName) is VersionCoordinate.OpaqueOrRolling
        val preservePendingOfferedUpdate =
            !narrowed.isForcedSelection &&
                boundTime == null &&
                storedRowTime == null &&
                anchorTime == null &&
                isOpaqueOrRolling &&
                AtomicJudges.isStoredUpdateStillPending(matched, state.app) &&
                matched.effectiveSortTimeMs != null
        return boundTime
            ?: storedRowTime
            ?: anchorTime
            ?: if (preservePendingOfferedUpdate) matched.effectiveSortTimeMs - 1L else null
    }
}

private object JudgeEvidence {
    fun effectiveInstalledDigest(
        binding: InstallBindingState,
        localProbe: LocalProbeResult?,
    ): String? {
        val probed = ArtifactDigest.canonical(localProbe?.localDigest)
        val stored =
            when (binding) {
                is InstallBindingState.VerifiedBound -> ArtifactDigest.canonical(binding.assetDigest)
                is InstallBindingState.LocalDigestOnly -> ArtifactDigest.canonical(binding.localDigest)
                InstallBindingState.Unbound -> null
            }
        return probed ?: stored
    }

    fun hasProvenDifferentBytes(
        narrowed: NarrowedContext?,
        matched: SelectedAssetMatch,
        binding: InstallBindingState,
        localProbe: LocalProbeResult?,
    ): Boolean {
        val installedDigest = effectiveInstalledDigest(binding, localProbe)
        val localSize =
            localProbe?.localSize
                ?: (binding as? InstallBindingState.LocalDigestOnly)?.localSize
        val targetSize = matched.asset.artifactSize
        val sizeComparable =
            localProbe == null &&
                matched.asset.artifactDigest == null &&
                localSize != null &&
                localSize > 0L &&
                targetSize != null &&
                targetSize > 0L &&
                localSize != targetSize
        val anyWindowAssetMatchesSize =
            sizeComparable &&
                narrowed?.batch?.releases?.any { release ->
                    release.assets.any { asset ->
                        asset.artifactSize != null && asset.artifactSize > 0L && asset.artifactSize == localSize
                    }
                } == true
        return localProbe?.bytesProvenDifferent == true ||
            ArtifactDigest.contradicts(installedDigest, matched.asset.artifactDigest) ||
            (sizeComparable && !anyWindowAssetMatchesSize)
    }

    fun hasSignerConflict(
        remoteSigner: String?,
        state: UpdateEvaluationInput,
    ): Boolean {
        val remote = remoteSigner?.trim()?.takeIf { it.isNotEmpty() }
        val local =
            state.systemSigningFingerprint?.trim()?.takeIf { it.isNotEmpty() }
                ?: state.app.signingFingerprint
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
        return remote != null && local != null && !remote.equals(local, ignoreCase = true)
    }

    fun orderAssetVersions(
        installedAssetName: String?,
        matchedAssetName: String?,
    ): Int? {
        val installedVer = VersionMath.assetVersionInName(installedAssetName)
        val matchedVer = VersionMath.assetVersionInName(matchedAssetName)
        return if (installedVer != null && matchedVer != null) {
            VersionMath.compareAssetVersions(matchedVer, installedVer)
        } else {
            null
        }
    }

    fun isFilenameRegressed(
        installedAssetName: String?,
        matchedAssetName: String?,
    ): Boolean {
        val order = orderAssetVersions(installedAssetName, matchedAssetName)
        return order != null && order < 0
    }

    fun hasStoredComparableIdentity(
        matched: SelectedAssetMatch,
        app: InstalledApp,
    ): Boolean =
        (matched.asset.artifactDigest != null && !app.latestAssetDigest.isNullOrBlank()) ||
            (matched.asset.id != null && app.latestAssetId != null) ||
            (matched.release.id != null && app.latestReleaseId != null) ||
            (matched.asset.artifactSize != null && app.latestAssetSize != null)

    fun hasNoComparableEvidence(matched: SelectedAssetMatch): Boolean {
        val coord = VersionCoordinate.classify(matched.release.tagName)
        return matched.asset.versionCode == null &&
            matched.asset.artifactDigest == null &&
            matched.effectiveSortTimeMs == null &&
            coord is VersionCoordinate.OpaqueOrRolling
    }
}

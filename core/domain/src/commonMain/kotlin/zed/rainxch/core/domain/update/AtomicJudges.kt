package zed.rainxch.core.domain.update

import zed.rainxch.core.domain.model.installation.ArtifactDigest
import zed.rainxch.core.domain.model.installation.hasPendingIdentity
import zed.rainxch.core.domain.model.update.UpdateReason
import zed.rainxch.core.domain.utils.VersionMath

internal enum class VetoKind {
    SKIPPED,
    IDENTICAL_BYTES,
    SAME_RELEASE_ASSET_REGRESSED,
    DOWNGRADE_REQUIRED,
    SAME_VERSION_CODE,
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
        val bytesDiffer = JudgeEvidence.hasProvenDifferentBytes(matched, state.binding, localProbe)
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
    ): JudgeSignal {
        val instCoord = VersionCoordinate.classify(state.app.installedVersion)
        val matchCoord = VersionCoordinate.classify(matched.release.tagName)
        val coreCmp =
            if (VersionCoordinate.sameSystem(instCoord, matchCoord)) {
                VersionCoordinate.compareCore(matchCoord, instCoord)
            } else {
                null
            }
        return when {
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

    private fun isSkipSuperseded(
        matched: SelectedAssetMatch,
        state: UpdateEvaluationInput,
    ): Boolean {
        val app = state.app
        val publishedAdvanced =
            VersionCoordinate.classify(matched.release.tagName).isMutableRollingSlot &&
                VersionMath.isPublishedAtAfter(matched.effectiveSortTimeIso, app.latestReleasePublishedAt)
        val identityAdvanced =
            app.detectAssetRebuildsInRelease &&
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
        return publishedAdvanced || identityAdvanced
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
}

private object SameSlotJudge {
    fun judge(
        narrowed: NarrowedContext,
        matched: SelectedAssetMatch,
        state: UpdateEvaluationInput,
        localProbe: LocalProbeResult?,
    ): JudgeSignal {
        val app = state.app
        val sameTag =
            VersionMath.isExactSameVersion(matched.release.tagName, app.installedVersion) ||
                VersionMath.isSameVersion(matched.release.tagName, app.installedVersion)
        val bound = state.binding as? InstallBindingState.VerifiedBound
        val sameRelease = bound?.releaseId != null && matched.release.id == bound.releaseId
        if (!sameTag && !sameRelease) return JudgeSignal.Abstain
        val isFixedTag = !VersionCoordinate.classify(app.installedVersion).isMutableRollingSlot
        return when {
            bound != null -> judgeBoundSameSlot(narrowed, matched, state, bound, localProbe)
            shouldRequestLocalProbe(state, localProbe, isFixedTag) -> JudgeSignal.NeedsLocalProbe
            isFixedTag -> JudgeSignal.Veto(VetoKind.SAME_TAG_UNPROVEN)
            else -> JudgeSignal.Abstain
        }
    }

    private fun shouldRequestLocalProbe(
        state: UpdateEvaluationInput,
        localProbe: LocalProbeResult?,
        isFixedTag: Boolean,
    ): Boolean =
        localProbe == null &&
            isFixedTag &&
            state.binding is InstallBindingState.Unbound &&
            state.canReadInstalledFile &&
            !state.app.isPendingInstall &&
            !state.app.hasPendingIdentity

    private fun judgeBoundSameSlot(
        narrowed: NarrowedContext,
        matched: SelectedAssetMatch,
        state: UpdateEvaluationInput,
        bound: InstallBindingState.VerifiedBound,
        localProbe: LocalProbeResult?,
    ): JudgeSignal {
        if (isSameBoundAsset(bound, matched.asset, localProbe)) {
            return JudgeSignal.Veto(VetoKind.IDENTICAL_BYTES)
        }
        val canRebuild = state.app.detectAssetRebuildsInRelease
        val idsMonotonic = narrowed.batch.sourceProfile.idsAreMonotonic
        val provedRebuild =
            canRebuild &&
                (
                    isSameReleaseTrackedRebuild(matched, bound, localProbe, idsMonotonic) ||
                        isRecreatedReleaseRebuild(matched, bound, localProbe, idsMonotonic) ||
                        isFilenameRebuildAdvanced(matched, state, bound)
                )
        return when {
            provedRebuild -> JudgeSignal.ProveUpdate(UpdateReason.SAME_VERSION_REPUBLISHED)
            JudgeEvidence.isFilenameRegressed(state.app.installedAssetName, matched.asset.name) -> JudgeSignal.Veto(VetoKind.OLDER_TIMELINE)
            else -> JudgeSignal.Abstain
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

    private fun isSameReleaseTrackedRebuild(
        matched: SelectedAssetMatch,
        bound: InstallBindingState.VerifiedBound,
        localProbe: LocalProbeResult?,
        idsMonotonic: Boolean,
    ): Boolean {
        val sameRelease = matched.release.id != null && bound.releaseId != null && matched.release.id == bound.releaseId
        if (!sameRelease) return false
        val assetIdAdvanced = idsMonotonic && matched.asset.id != null && bound.assetId != null && matched.asset.id > bound.assetId
        val bytesDiffer = JudgeEvidence.hasProvenDifferentBytes(matched, bound, localProbe)
        val assetTimeAdvanced = VersionMath.isPublishedAtAfter(matched.asset.effectiveUpdatedAt, bound.releasePublishedAt)
        return assetIdAdvanced || bytesDiffer || assetTimeAdvanced
    }

    private fun isRecreatedReleaseRebuild(
        matched: SelectedAssetMatch,
        bound: InstallBindingState.VerifiedBound,
        localProbe: LocalProbeResult?,
        idsMonotonic: Boolean,
    ): Boolean {
        if (!JudgeEvidence.hasProvenDifferentBytes(matched, bound, localProbe)) return false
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

private object TimelineJudge {
    private const val CAUSAL_CLOCK_SKEW_MS = 5L * 60L * 1000L

    fun judge(
        narrowed: NarrowedContext,
        matched: SelectedAssetMatch,
        state: UpdateEvaluationInput,
    ): JudgeSignal {
        val installedTimeMs = resolveInstalledTimeMs(narrowed, state.binding)
        val installedReleaseId =
            (state.binding as? InstallBindingState.VerifiedBound)?.releaseId ?: narrowed.installedAnchor?.id
        val matchedTimeMs = matched.effectiveSortTimeMs
        val sameTag =
            VersionMath.isExactSameVersion(matched.release.tagName, state.app.installedVersion) ||
                VersionMath.isSameVersion(matched.release.tagName, state.app.installedVersion)
        val updateReason = if (sameTag) UpdateReason.SAME_VERSION_REPUBLISHED else UpdateReason.VERSION_ADVANCED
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

            state.binding is InstallBindingState.VerifiedBound -> {
                JudgeSignal.Veto(VetoKind.OLDER_TIMELINE)
            }

            else -> {
                judgeUnboundOutOfWindow(matched, state)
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
        val matchedTimeMs = matched.effectiveSortTimeMs ?: return JudgeSignal.Veto(VetoKind.OLDER_TIMELINE)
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

    private fun judgeUnboundOutOfWindow(
        matched: SelectedAssetMatch,
        state: UpdateEvaluationInput,
    ): JudgeSignal {
        val installedRolling = VersionCoordinate.classify(state.app.installedVersion).hasCommitSnapshotLineage
        val matchedTimeMs = matched.effectiveSortTimeMs
        val sysInstallMs = state.systemLastUpdateTimeMs
        val causalAdvance =
            installedRolling &&
                matchedTimeMs != null &&
                sysInstallMs != null &&
                matchedTimeMs > sysInstallMs + CAUSAL_CLOCK_SKEW_MS &&
                !JudgeEvidence.isFilenameRegressed(state.app.installedAssetName, matched.asset.name)
        return when {
            causalAdvance -> JudgeSignal.ProveUpdate(UpdateReason.VERSION_ADVANCED)
            hasNoComparableEvidence(matched) -> JudgeSignal.Veto(VetoKind.INSUFFICIENT_EVIDENCE)
            else -> JudgeSignal.Veto(VetoKind.OLDER_TIMELINE)
        }
    }

    private fun hasNoComparableEvidence(matched: SelectedAssetMatch): Boolean {
        val coord = VersionCoordinate.classify(matched.release.tagName)
        return matched.asset.versionCode == null &&
            matched.asset.artifactDigest == null &&
            matched.effectiveSortTimeMs == null &&
            coord is VersionCoordinate.OpaqueOrRolling
    }

    private fun resolveInstalledTimeMs(
        narrowed: NarrowedContext,
        binding: InstallBindingState,
    ): Long? {
        val boundTime =
            (binding as? InstallBindingState.VerifiedBound)
                ?.releasePublishedAt
                ?.let { VersionMath.parsePublishedAtToInstant(it)?.toEpochMilliseconds() }
        return boundTime ?: narrowed.installedAnchor?.effectivePublishedAtEpochMs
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
        matched: SelectedAssetMatch,
        binding: InstallBindingState,
        localProbe: LocalProbeResult?,
    ): Boolean {
        if (localProbe?.bytesProvenDifferent == true) return true
        val installedDigest = effectiveInstalledDigest(binding, localProbe)
        return ArtifactDigest.contradicts(installedDigest, matched.asset.artifactDigest)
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
}

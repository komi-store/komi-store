package zed.rainxch.core.domain.update

import zed.rainxch.core.domain.model.installation.ArtifactDigest
import zed.rainxch.core.domain.model.installation.hasPendingIdentity
import zed.rainxch.core.domain.model.update.EvidenceField
import zed.rainxch.core.domain.model.update.EvidenceGap
import zed.rainxch.core.domain.model.update.UpdateAvailability
import zed.rainxch.core.domain.model.update.UpdateCheckResult
import zed.rainxch.core.domain.model.update.UpdateReason
import zed.rainxch.core.domain.utils.VersionMath
import kotlin.time.Instant

object UpdateArbiter {
    fun decide(
        narrowed: NarrowedContext,
        state: UpdateEvaluationInput,
        localProbe: LocalProbeResult? = null,
    ): ArbiterDecision {
        val matched = narrowed.matchedTarget
        val probeBeforeDecision =
            matched != null &&
                localProbe == null &&
                state.canReadInstalledFile &&
                !state.app.isPendingInstall &&
                !state.app.hasPendingIdentity &&
                shouldProbeForBindingOrLegacyDigest(narrowed, matched, state)
        return when {
            matched == null -> {
                buildEmptyTargetDecision(narrowed, state, localProbe)
            }

            probeBeforeDecision -> {
                buildLocalProbeDecision(narrowed, matched)
            }

            else -> {
                val signal = evaluateLayers(narrowed, matched, state, localProbe)
                if (signal is JudgeSignal.NeedsLocalProbe) {
                    buildLocalProbeDecision(narrowed, matched)
                } else {
                    buildFinalDecision(narrowed, matched, state, localProbe, signal)
                }
            }
        }
    }

    private fun buildLocalProbeDecision(
        narrowed: NarrowedContext,
        matched: SelectedAssetMatch,
    ): ArbiterDecision.NeedsLocalProbe =
        ArbiterDecision.NeedsLocalProbe(
            LocalProbeRequest(
                targetRelease = matched.release,
                targetAsset = matched.asset,
                searchReleases =
                    (narrowed.appOwnedReleases + narrowed.batch.releases)
                        .distinctBy { "${it.id ?: -1L}:${it.tagName}" },
            ),
        )

    private fun shouldProbeForBindingOrLegacyDigest(
        narrowed: NarrowedContext,
        matched: SelectedAssetMatch,
        state: UpdateEvaluationInput,
    ): Boolean =
        when (val binding = state.binding) {
            InstallBindingState.Unbound -> shouldProbeUnbound(narrowed, matched, state)
            is InstallBindingState.VerifiedBound -> shouldProbeLegacyVerifiedBound(binding, matched, state)
            is InstallBindingState.LocalDigestOnly -> shouldProbeLocalDigestOnly(binding, matched)
        }

    fun detectLocalAheadAdvisory(
        narrowed: NarrowedContext,
        state: UpdateEvaluationInput,
        isUpdateAvailable: Boolean,
    ): UpdateAdvisory? = LocalAheadDetector.detect(narrowed, state, isUpdateAvailable)

    private fun evaluateLayers(
        narrowed: NarrowedContext,
        matched: SelectedAssetMatch,
        state: UpdateEvaluationInput,
        localProbe: LocalProbeResult?,
    ): JudgeSignal {
        val idsMonotonic = narrowed.batch.sourceProfile.idsAreMonotonic
        val layers =
            listOf(
                { AtomicJudges.judgePolicyAndSkip(matched, state) },
                { AtomicJudges.judgeContentDigest(matched, state, localProbe) },
                { AtomicJudges.judgeSameReleaseAssetRegression(matched, state, idsMonotonic) },
                { AtomicJudges.judgeVersionCodeAndSigner(matched, state, localProbe) },
                { AtomicJudges.judgeVersionStringOrder(narrowed, matched, state) },
                { AtomicJudges.judgeSameSlotRebuild(narrowed, matched, state, localProbe) },
                { AtomicJudges.judgePublishTimeline(narrowed, matched, state) },
            )
        for (layer in layers) {
            val signal = layer()
            if (signal !is JudgeSignal.Abstain) return signal
        }
        return JudgeSignal.Veto(VetoKind.OLDER_TIMELINE)
    }

    private fun buildEmptyTargetDecision(
        narrowed: NarrowedContext,
        state: UpdateEvaluationInput,
        localProbe: LocalProbeResult?,
    ): ArbiterDecision.Final {
        val ahead = detectLocalAheadAdvisory(narrowed, state, isUpdateAvailable = false)
        return ArbiterDecision.Final(
            result =
                UpdateCheckResult(
                    availability = UpdateAvailability.UpToDate,
                    reason = UpdateReason.UP_TO_DATE,
                    advisory = ahead,
                ),
            matchedTarget = null,
            claimedInstall = extractClaimedInstall(localProbe, state.systemLastUpdateTimeMs),
        )
    }

    private fun buildFinalDecision(
        narrowed: NarrowedContext,
        matched: SelectedAssetMatch,
        state: UpdateEvaluationInput,
        localProbe: LocalProbeResult?,
        signal: JudgeSignal,
    ): ArbiterDecision.Final {
        val checkResult = toCheckResult(narrowed, state, signal)
        val skipBecameStale = AtomicJudges.computeSkipBecameStale(matched, state)
        val probeTime = localProbe?.observedInstalledAt ?: state.systemLastUpdateTimeMs
        val claimedInstall = extractClaimedInstall(localProbe, probeTime)
        val validLocalOnlyDigest =
            if (claimedInstall == null && localProbe != null && !localProbe.driftedDuringProbe) {
                ArtifactDigest.canonical(localProbe.localDigest)
            } else {
                null
            }
        val backfilledPublishedAt = resolveBackfilledInstalledPublishedAt(narrowed, matched, state)
        val codesMatch =
            signal is JudgeSignal.Veto &&
                signal.kind == VetoKind.SAME_VERSION_CODE &&
                state.app.installedVersion != matched.release.tagName
        val adoptedInstalledTag =
            when (val resolution = narrowed.deviceVersionResolution) {
                is DeviceVersionResolution.MatchedLatestTag -> {
                    resolution.tagName.takeIf { it != state.app.installedVersion }
                }

                is DeviceVersionResolution.MatchedReleaseInWindow -> {
                    resolution.release.tagName.takeIf { it != state.app.installedVersion }
                }

                DeviceVersionResolution.UseStored,
                is DeviceVersionResolution.AheadOfLatest,
                -> {
                    null
                }
            }
        return ArbiterDecision.Final(
            result = checkResult,
            matchedTarget = matched,
            skipBecameStale = skipBecameStale,
            claimedInstall = claimedInstall,
            adoptMatchedTag = codesMatch,
            localOnlyDigest = validLocalOnlyDigest,
            localOnlyInstalledAt = if (validLocalOnlyDigest != null) probeTime else null,
            backfilledInstalledPublishedAt = backfilledPublishedAt,
            adoptedInstalledTag = adoptedInstalledTag,
        )
    }

    private fun toCheckResult(
        narrowed: NarrowedContext,
        state: UpdateEvaluationInput,
        signal: JudgeSignal,
    ): UpdateCheckResult =
        when (signal) {
            is JudgeSignal.ProveUpdate -> {
                UpdateCheckResult(
                    availability = UpdateAvailability.UpdateAvailable,
                    reason = signal.reason,
                    advisory = signal.advisory,
                )
            }

            is JudgeSignal.Veto -> {
                if (signal.kind == VetoKind.INSUFFICIENT_EVIDENCE) {
                    UpdateCheckResult(
                        availability =
                            UpdateAvailability.Unknown(
                                listOf(EvidenceGap(EvidenceField.RELEASE_TIMESTAMP)),
                            ),
                        reason = UpdateReason.INSUFFICIENT_EVIDENCE,
                        advisory = null,
                    )
                } else {
                    val advisory =
                        signal.advisory ?: detectLocalAheadAdvisory(narrowed, state, isUpdateAvailable = false)
                    UpdateCheckResult(
                        availability = UpdateAvailability.UpToDate,
                        reason = UpdateReason.UP_TO_DATE,
                        advisory = advisory,
                    )
                }
            }

            JudgeSignal.NeedsLocalProbe,
            JudgeSignal.Abstain,
            -> {
                UpdateCheckResult(
                    availability = UpdateAvailability.UpToDate,
                    reason = UpdateReason.UP_TO_DATE,
                    advisory = detectLocalAheadAdvisory(narrowed, state, isUpdateAvailable = false),
                )
            }
        }

    private fun extractClaimedInstall(
        localProbe: LocalProbeResult?,
        boundAt: Long?,
    ): ClaimedInstall? {
        val valid = localProbe?.takeUnless { it.driftedDuringProbe }
        val release = valid?.claimedRelease
        val asset = valid?.claimedAsset
        return if (release != null && asset != null) {
            ClaimedInstall(
                release = release,
                asset = asset,
                localDigest = valid.localDigest,
                claimedVariant = valid.claimedVariant,
                boundAt = boundAt,
            )
        } else {
            null
        }
    }
}

private object LocalAheadDetector {
    fun detect(
        narrowed: NarrowedContext,
        state: UpdateEvaluationInput,
        isUpdateAvailable: Boolean,
    ): UpdateAdvisory? {
        val app = state.app
        val instCoord = VersionCoordinate.classify(app.installedVersion)
        val basicGate =
            !isUpdateAvailable &&
                app.updateCheckEnabled &&
                !app.isPendingInstall &&
                !instCoord.hasCommitSnapshotLineage &&
                narrowed.appOwnedReleases.isNotEmpty() &&
                (app.includePreReleases || !narrowed.installedIsPreRelease) &&
                narrowed.installedAnchor == null
        if (!basicGate) return null
        val provenAhead =
            when (val binding = state.binding) {
                is InstallBindingState.VerifiedBound -> {
                    isVerifiedBoundAhead(narrowed, state, binding, instCoord)
                }

                is InstallBindingState.LocalDigestOnly,
                InstallBindingState.Unbound,
                -> {
                    isUnboundAhead(narrowed, state, instCoord)
                }
            }
        return if (provenAhead) UpdateAdvisory.LOCAL_AHEAD_OF_REMOTE else null
    }

    private fun isVerifiedBoundAhead(
        narrowed: NarrowedContext,
        state: UpdateEvaluationInput,
        binding: InstallBindingState.VerifiedBound,
        instCoord: VersionCoordinate,
    ): Boolean {
        val matchedCode = narrowed.matchedTarget?.asset?.versionCode ?: 0L
        val codeAhead = state.systemVersionCode > 0L && matchedCode > 0L && state.systemVersionCode > matchedCode
        val ownedIds = narrowed.appOwnedReleases.mapNotNull { it.id }
        val maxOwnedId = ownedIds.maxOrNull()
        val idAhead =
            narrowed.batch.sourceProfile.idsAreMonotonic &&
                binding.releaseId != null &&
                maxOwnedId != null &&
                binding.releaseId > maxOwnedId
        val allSameSystemStrictlySmaller =
            allSameSystemOwnedCoresStrictlySmaller(narrowed.appOwnedReleases, instCoord)
        return codeAhead || (idAhead && allSameSystemStrictlySmaller)
    }

    private fun isUnboundAhead(
        narrowed: NarrowedContext,
        state: UpdateEvaluationInput,
        instCoord: VersionCoordinate,
    ): Boolean {
        val maxOwnedCode =
            narrowed.appOwnedReleases
                .flatMap { it.assets }
                .mapNotNull { it.versionCode }
                .maxOrNull() ?: 0L
        val codeAhead = state.systemVersionCode > 0L && maxOwnedCode > 0L && state.systemVersionCode > maxOwnedCode
        val (sameSystem, otherSystem) =
            narrowed.appOwnedReleases.partition {
                VersionCoordinate.sameSystem(instCoord, VersionCoordinate.classify(it.tagName))
            }
        val sameSystemStrictlySmaller =
            sameSystem.isNotEmpty() &&
                sameSystem.all { release ->
                    val cmp = VersionCoordinate.compareCore(instCoord, VersionCoordinate.classify(release.tagName))
                    cmp != null && cmp > 0
                }
        return codeAhead || (otherSystem.isEmpty() && sameSystemStrictlySmaller)
    }

    private fun allSameSystemOwnedCoresStrictlySmaller(
        ownedReleases: List<ReleaseCandidate>,
        instCoord: VersionCoordinate,
    ): Boolean {
        val sameSystemReleases =
            ownedReleases.filter { VersionCoordinate.sameSystem(instCoord, VersionCoordinate.classify(it.tagName)) }
        return sameSystemReleases.all { release ->
            val cmp = VersionCoordinate.compareCore(instCoord, VersionCoordinate.classify(release.tagName))
            cmp != null && cmp > 0
        }
    }
}

private fun shouldProbeUnbound(
    narrowed: NarrowedContext,
    matched: SelectedAssetMatch,
    state: UpdateEvaluationInput,
): Boolean {
    val anchorHasDigest = narrowed.installedAnchor?.assets?.any { it.artifactDigest != null } == true
    val instCoord = VersionCoordinate.classify(state.app.installedVersion)
    val matchedCoord = VersionCoordinate.classify(matched.release.tagName)
    // The device never reports a channel tag such as nightly-20261201 as its version, so only the file can tell
    // that this build was already installed outside Komi.
    val deviceCannotNameTag =
        instCoord.hasCommitSnapshotLineage ||
            matchedCoord.hasCommitSnapshotLineage ||
            matchedCoord is VersionCoordinate.OpaqueOrRolling
    val unnamedWithComparableAsset =
        deviceCannotNameTag &&
            matched.release.assets.any {
                it.artifactDigest != null || (it.artifactSize != null && it.artifactSize > 0L)
            }
    val hashAsymmetricCoreWithDigest = hasHashAsymmetricBaseCoreCandidate(instCoord, narrowed.batch.releases)
    return anchorHasDigest || unnamedWithComparableAsset || hashAsymmetricCoreWithDigest
}

private fun shouldProbeLocalDigestOnly(
    binding: InstallBindingState.LocalDigestOnly,
    matched: SelectedAssetMatch,
): Boolean =
    binding.localSize == null &&
        matched.asset.artifactDigest == null &&
        matched.asset.artifactSize != null &&
        matched.asset.artifactSize > 0L

private fun shouldProbeLegacyVerifiedBound(
    binding: InstallBindingState.VerifiedBound,
    matched: SelectedAssetMatch,
    state: UpdateEvaluationInput,
): Boolean {
    val legacyWithoutDigest =
        ArtifactDigest.canonical(binding.assetDigest) == null &&
            binding.assetId != null &&
            matched.asset.artifactDigest != null
    val sameTag = VersionMath.isExactSameVersion(matched.release.tagName, state.app.installedVersion)
    val timeMoved = VersionMath.isPublishedAtAfter(matched.effectiveSortTimeIso, binding.releasePublishedAt)
    val allowRebuildProbe =
        state.app.detectAssetRebuildsInRelease ||
            VersionCoordinate.classify(matched.release.tagName).isMutableRollingSlot
    val assetMoved =
        allowRebuildProbe &&
            matched.asset.id != null &&
            matched.asset.id != binding.assetId
    return legacyWithoutDigest && sameTag && (timeMoved || assetMoved)
}

private fun hasHashAsymmetricBaseCoreCandidate(
    instCoord: VersionCoordinate,
    releases: List<ReleaseCandidate>,
): Boolean {
    val instCore = instCoord.baseNumericCoreOrNull() ?: return false
    return releases.any { release ->
        val rc = VersionCoordinate.classify(release.tagName)
        val hashAsymmetric = (instCoord.commitHash != null) != (rc.commitHash != null)
        val rcCore = rc.baseNumericCoreOrNull()
        hashAsymmetric &&
            rcCore != null &&
            VersionCoordinate.compareCoreTuples(instCore, rcCore) == 0 &&
            release.assets.any { it.artifactDigest != null }
    }
}

private fun resolveBackfilledInstalledPublishedAt(
    narrowed: NarrowedContext,
    matched: SelectedAssetMatch,
    state: UpdateEvaluationInput,
): String? {
    // The offered release must not lend its time here. A proven time also replaces one that an earlier check guessed.
    val needsProvenTime = ScopeNarrower.isStableOfferedToRollingBuild(narrowed, matched, state.app)
    if (needsProvenTime || !state.app.installedReleasePublishedAt.isNullOrBlank()) {
        return if (needsProvenTime) ScopeNarrower.installedBuildTime(narrowed, state.binding)?.first else null
    }
    val bound = state.binding as? InstallBindingState.VerifiedBound
    val boundRelease = bound?.releaseId?.let { id -> narrowed.batch.releases.firstOrNull { it.id == id } }
    val fromBound = boundRelease?.let { resolveReleaseBaselineTime(it, bound.assetId, bound.assetDigest) }
    val fromAnchor =
        if (fromBound == null) {
            resolveUsableAnchorBaselineTime(narrowed, matched, state, bound)
        } else {
            null
        }
    return fromBound
        ?: fromAnchor
        ?: resolveOfferedFallbackIfAllowed(narrowed, matched, state)
}

private fun resolveUsableAnchorBaselineTime(
    narrowed: NarrowedContext,
    matched: SelectedAssetMatch,
    state: UpdateEvaluationInput,
    bound: InstallBindingState.VerifiedBound?,
): String? {
    val anchor = narrowed.installedAnchor ?: return null
    val anchorIsAmbiguousRollingSlot =
        bound == null &&
            anchor.id == matched.release.id &&
            VersionCoordinate.classify(anchor.tagName).isMutableRollingSlot
    return if (anchorIsAmbiguousRollingSlot) null else resolveAnchorBaselineTime(anchor, state)
}

private fun resolveOfferedFallbackIfAllowed(
    narrowed: NarrowedContext,
    matched: SelectedAssetMatch,
    state: UpdateEvaluationInput,
): String? {
    if (narrowed.isForcedSelection) return null
    val isOpaqueOrRolling =
        VersionCoordinate.classify(state.app.installedVersion) is VersionCoordinate.OpaqueOrRolling ||
            VersionCoordinate.classify(matched.release.tagName) is VersionCoordinate.OpaqueOrRolling
    return resolveOfferedFallbackBaselineTime(
        matched = matched,
        currentlyShowingUpdate = isOpaqueOrRolling && AtomicJudges.isStoredUpdateStillPending(matched, state.app),
    )
}

private fun resolveReleaseBaselineTime(
    release: ReleaseCandidate,
    assetId: Long?,
    assetDigest: String?,
): String? {
    val canonicalDigest = ArtifactDigest.canonical(assetDigest)
    val matchedAsset =
        release.assets.firstOrNull { asset ->
            val idMatches = assetId != null && asset.id == assetId
            val digestMatches = canonicalDigest != null && ArtifactDigest.matches(canonicalDigest, asset.artifactDigest)
            idMatches || digestMatches
        }
    return when {
        matchedAsset != null -> ScopeNarrower.effectiveSortTime(release, matchedAsset).first
        VersionCoordinate.classify(release.tagName) !is VersionCoordinate.OpaqueOrRolling -> release.effectivePublishedAt
        else -> null
    }
}

private fun resolveAnchorBaselineTime(
    anchor: ReleaseCandidate,
    state: UpdateEvaluationInput,
): String? {
    val localDigest =
        when (val binding = state.binding) {
            is InstallBindingState.VerifiedBound -> ArtifactDigest.canonical(binding.assetDigest)
            is InstallBindingState.LocalDigestOnly -> ArtifactDigest.canonical(binding.localDigest)
            InstallBindingState.Unbound -> null
        }
    val matchedAsset =
        anchor.assets.firstOrNull { asset ->
            val digestMatches = localDigest != null && ArtifactDigest.matches(localDigest, asset.artifactDigest)
            val nameMatches = state.app.installedAssetName != null && asset.name == state.app.installedAssetName
            digestMatches || nameMatches
        }
    return matchedAsset?.let { ScopeNarrower.effectiveSortTime(anchor, it).first }
        ?: anchor.effectivePublishedAt
}

private fun resolveOfferedFallbackBaselineTime(
    matched: SelectedAssetMatch,
    currentlyShowingUpdate: Boolean,
): String? {
    val offeredMs = matched.effectiveSortTimeMs
    return when {
        currentlyShowingUpdate && offeredMs != null -> Instant.fromEpochMilliseconds(offeredMs - 1L).toString()
        else -> matched.effectiveSortTimeIso
    }
}

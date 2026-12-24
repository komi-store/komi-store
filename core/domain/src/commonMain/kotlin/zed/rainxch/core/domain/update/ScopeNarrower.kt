package zed.rainxch.core.domain.update

import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.model.account.github.GithubRelease
import zed.rainxch.core.domain.model.installation.ArtifactDigest
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.utils.AssetFilter
import zed.rainxch.core.domain.utils.AssetOwnership
import zed.rainxch.core.domain.utils.AssetVariant
import zed.rainxch.core.domain.utils.VersionMath

object ScopeNarrower {
    fun narrow(
        batch: ObservationBatch,
        state: UpdateEvaluationInput,
        matcher: AssetPlatformMatcher,
    ): NarrowedContext {
        val app = state.app
        val repoApps =
            if (state.repoSiblings.any { it.packageName == app.packageName }) {
                state.repoSiblings
            } else {
                listOf(app) + state.repoSiblings
            }
        val session =
            NarrowingSession(
                batch = batch,
                app = app,
                matcher = matcher,
                filter = AssetFilter.parse(app.assetFilterRegex)?.getOrNull(),
                repoApps = repoApps,
                releaseHistory = batch.releases.map { it.toGithubRelease() },
            )
        val ownedPairs = session.collectOwnedPairs()
        val appOwnedReleases = ownedPairs.map { it.first }
        val installedAnchor = locateInstalledAnchor(batch.releases, appOwnedReleases, state)
        val installedIsPreRelease =
            installedAnchor?.isEffectivelyPreRelease ?: VersionMath.isPreReleaseTag(app.installedVersion)
        val matchedTarget = session.selectChannelTarget(ownedPairs)
        return NarrowedContext(
            batch = batch,
            appOwnedReleases = appOwnedReleases,
            installedAnchor = installedAnchor,
            installedIsPreRelease = installedIsPreRelease,
            matchedTarget = matchedTarget,
        )
    }

    private fun locateInstalledAnchor(
        allReleases: List<ReleaseCandidate>,
        ownedReleases: List<ReleaseCandidate>,
        state: UpdateEvaluationInput,
    ): ReleaseCandidate? {
        val searchOrder = if (ownedReleases.isNotEmpty()) ownedReleases + allReleases else allReleases
        val binding = state.binding
        val byReleaseId =
            (binding as? InstallBindingState.VerifiedBound)?.releaseId?.let { boundId ->
                searchOrder.firstOrNull { it.id == boundId }
            }
        val knownDigest =
            when (binding) {
                is InstallBindingState.VerifiedBound -> ArtifactDigest.canonical(binding.assetDigest)
                is InstallBindingState.LocalDigestOnly -> ArtifactDigest.canonical(binding.localDigest)
                InstallBindingState.Unbound -> null
            }
        val byDigest =
            knownDigest?.let { digest ->
                searchOrder.firstOrNull { release ->
                    release.assets.any { ArtifactDigest.matches(it.artifactDigest, digest) }
                }
            }
        val installedCoord = VersionCoordinate.classify(state.app.installedVersion)
        val installedIsPre = VersionMath.isPreReleaseTag(state.app.installedVersion)
        val byFixedTag =
            if (!installedCoord.isMutableRollingSlot) {
                searchOrder.firstOrNull { VersionMath.isExactSameVersion(it.tagName, state.app.installedVersion) }
                    ?: searchOrder.firstOrNull { release ->
                        release.isEffectivelyPreRelease == installedIsPre &&
                            VersionMath.isSameVersion(release.tagName, state.app.installedVersion)
                    }
            } else {
                null
            }
        return byReleaseId ?: byDigest ?: byFixedTag
    }

    fun effectiveSortTime(
        release: ReleaseCandidate,
        asset: AssetCandidate,
    ): Pair<String?, Long?> {
        val isRolling = VersionCoordinate.classify(release.tagName).isMutableRollingSlot
        return if (isRolling && asset.effectiveUpdatedAtEpochMs != null) {
            asset.effectiveUpdatedAt to asset.effectiveUpdatedAtEpochMs
        } else {
            release.effectivePublishedAt to release.effectivePublishedAtEpochMs
        }
    }
}

private class NarrowingSession(
    private val batch: ObservationBatch,
    private val app: InstalledApp,
    private val matcher: AssetPlatformMatcher,
    private val filter: AssetFilter?,
    private val repoApps: List<InstalledApp>,
    private val releaseHistory: List<GithubRelease>,
) {
    fun collectOwnedPairs(): List<Pair<ReleaseCandidate, PickedAsset>> =
        batch.releases.mapNotNull { release ->
            pickOwnedAsset(release)?.let { release to it }
        }

    fun selectChannelTarget(ownedPairs: List<Pair<ReleaseCandidate, PickedAsset>>): SelectedAssetMatch? =
        if (filter != null && !app.fallbackToOlderReleases) {
            selectStrictLatestWithoutFallback()
        } else {
            val channelPool =
                if (app.includePreReleases) {
                    ownedPairs
                } else {
                    ownedPairs.filterNot { it.first.isEffectivelyPreRelease }
                }
            channelPool
                .mapIndexed { index, (release, picked) ->
                    val sortTime = ScopeNarrower.effectiveSortTime(release, picked.asset)
                    ScoredCandidate(
                        match =
                            SelectedAssetMatch(
                                release = release,
                                asset = picked.asset,
                                variantWasLost = picked.variantWasLost,
                                effectiveSortTimeIso = sortTime.first,
                                effectiveSortTimeMs = sortTime.second,
                            ),
                        originalIndex = index,
                    )
                }.sortedWith(CANDIDATE_COMPARATOR)
                .firstOrNull()
                ?.match
        }

    private fun selectStrictLatestWithoutFallback(): SelectedAssetMatch? {
        val channelReleases =
            if (app.includePreReleases) {
                batch.releases
            } else {
                batch.releases.filterNot { it.isEffectivelyPreRelease }
            }
        val sortedFirst =
            channelReleases
                .mapIndexed { idx, r -> Triple(r, r.effectivePublishedAtEpochMs, idx) }
                .sortedWith(
                    compareByDescending<Triple<ReleaseCandidate, Long?, Int>> { it.second ?: Long.MIN_VALUE }
                        .thenByDescending { it.first.id ?: Long.MIN_VALUE }
                        .thenBy { it.third },
                ).firstOrNull()
                ?.first
        val picked = sortedFirst?.let { pickOwnedAsset(it) }
        return if (sortedFirst != null && picked != null) {
            val sortTime = ScopeNarrower.effectiveSortTime(sortedFirst, picked.asset)
            SelectedAssetMatch(
                release = sortedFirst,
                asset = picked.asset,
                variantWasLost = picked.variantWasLost,
                effectiveSortTimeIso = sortTime.first,
                effectiveSortTimeMs = sortTime.second,
            )
        } else {
            null
        }
    }

    private fun pickOwnedAsset(release: ReleaseCandidate): PickedAsset? {
        val installableForPlatform = release.assets.filter { matcher.isInstallable(it.name) }
        val platformGithubAssets = installableForPlatform.map { it.toGithubAsset() }
        val filtered =
            if (filter == null) {
                installableForPlatform
            } else {
                installableForPlatform.filter { filter.matches(it.name) }
            }
        val owned =
            filtered.filterNot { asset ->
                belongsElsewhere(asset.name, platformGithubAssets, release.tagName)
            }
        return if (owned.isEmpty()) null else choosePrimaryFromOwned(release, owned)
    }

    private fun belongsElsewhere(
        assetName: String,
        platformGithubAssets: List<GithubAsset>,
        releaseTag: String,
    ): Boolean {
        if (!AssetOwnership.canOwn(app, assetName)) return true
        val owner =
            AssetOwnership.ownerOf(
                assetName = assetName,
                apps = repoApps,
                releaseAssets = platformGithubAssets,
                releaseHistory = releaseHistory,
                releaseTag = releaseTag,
            )
        return if (owner == null) {
            app.installedAssetName != null || !app.assetGlobPattern.isNullOrBlank()
        } else {
            owner.packageName != app.packageName
        }
    }

    private fun choosePrimaryFromOwned(
        release: ReleaseCandidate,
        owned: List<AssetCandidate>,
    ): PickedAsset? {
        val preferredTokens = AssetVariant.deserializeTokens(app.preferredAssetTokens)
        val hasAnyPin =
            app.preferredAssetVariant != null ||
                preferredTokens.isNotEmpty() ||
                !app.assetGlobPattern.isNullOrBlank()
        val ghOwned = owned.map { it.toGithubAsset() }
        val byName = owned.associateBy { it.name }
        val sameApp = AssetOwnership.narrowToApp(ghOwned, app.installedAssetName, release.tagName, app.installedVersion)
        val fingerprintMatch =
            AssetVariant.resolvePreferredAsset(
                assets = sameApp,
                pinnedVariant = app.preferredAssetVariant,
                pinnedTokens = preferredTokens.takeIf { it.isNotEmpty() },
                pinnedGlob = app.assetGlobPattern,
                releaseTag = release.tagName,
            )
        val positionMatch =
            if (fingerprintMatch == null && hasAnyPin && sameApp.size == ghOwned.size) {
                AssetVariant.resolveBySamePosition(
                    assets = ghOwned,
                    originalIndex = app.pickedAssetIndex,
                    siblingCountAtPickTime = app.pickedAssetSiblingCount,
                )
            } else {
                null
            }
        val autoPickPool =
            AssetOwnership
                .narrowToApp(
                    AssetVariant.filterByPackageFlavor(ghOwned, app.packageName),
                    app.installedAssetName,
                    release.tagName,
                    app.installedVersion,
                ).mapNotNull { byName[it.name] }
        val primary =
            fingerprintMatch?.let { byName[it.name] }
                ?: positionMatch?.let { byName[it.name] }
                ?: matcher.choosePrimary(autoPickPool)
        val variantWasLost = hasAnyPin && fingerprintMatch == null && positionMatch == null
        return primary?.let { PickedAsset(asset = it, variantWasLost = variantWasLost) }
    }

    data class PickedAsset(
        val asset: AssetCandidate,
        val variantWasLost: Boolean,
    )

    private data class ScoredCandidate(
        val match: SelectedAssetMatch,
        val originalIndex: Int,
    )

    companion object {
        private val CANDIDATE_COMPARATOR =
            Comparator<ScoredCandidate> { a, b ->
                val aTime = a.match.effectiveSortTimeMs
                val bTime = b.match.effectiveSortTimeMs
                val timeCmp =
                    when {
                        aTime != null && bTime != null -> bTime.compareTo(aTime)
                        aTime != null -> -1
                        bTime != null -> 1
                        else -> 0
                    }
                if (timeCmp != 0) {
                    timeCmp
                } else {
                    val idCmp = (b.match.release.id ?: Long.MIN_VALUE).compareTo(a.match.release.id ?: Long.MIN_VALUE)
                    if (idCmp != 0) idCmp else a.originalIndex.compareTo(b.originalIndex)
                }
            }
    }
}

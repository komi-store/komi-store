package zed.rainxch.core.data.update

import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.installation.ArtifactDigest
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.installation.SystemPackageInfo
import zed.rainxch.core.domain.model.installation.hasPendingIdentity
import zed.rainxch.core.domain.network.DigestVerifier
import zed.rainxch.core.domain.system.PackageMonitor
import zed.rainxch.core.domain.update.AssetCandidate
import zed.rainxch.core.domain.update.AssetPlatformMatcher
import zed.rainxch.core.domain.update.LocalProbeRequest
import zed.rainxch.core.domain.update.LocalProbeResult
import zed.rainxch.core.domain.update.ReleaseCandidate
import zed.rainxch.core.domain.utils.AssetVariant
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException

// Single local inspection port encapsulating PackageMonitor, Split APK exemption, O(1) stat()
// size pre-filtering, on-demand single SHA-256 computation, and post-hash drift re-verification.
internal class LocalProbePort(
    private val packageMonitor: PackageMonitor,
    private val digestVerifier: DigestVerifier,
    private val logger: KomiStoreLogger? = null,
) {
    @Suppress("TooGenericExceptionCaught")
    suspend fun readSystemInfo(packageName: String): SystemPackageInfo? =
        try {
            packageMonitor.getInstalledPackageInfo(packageName)
        } catch (e: CancellationException) {
            throw e
        } catch (e: SecurityException) {
            logger?.warn("PackageMonitor denied access for $packageName", e)
            null
        } catch (e: IOException) {
            logger?.warn("PackageMonitor IO failure for $packageName", e)
            null
        } catch (e: Exception) {
            logger?.warn("PackageMonitor lookup failed for $packageName", e)
            null
        }

    suspend fun probe(
        app: InstalledApp,
        request: LocalProbeRequest,
        matcher: AssetPlatformMatcher,
    ): LocalProbeResult {
        val before = if (app.isPendingInstall || app.hasPendingIdentity) null else readSystemInfo(app.packageName)
        val apkPath = before?.apkPath?.takeIf { it.isNotBlank() }
        return when {
            before == null -> {
                LocalProbeResult()
            }

            before.isSplitApk -> {
                LocalProbeResult(isSplitApk = true, observedInstalledAt = before.lastUpdateTime)
            }

            apkPath == null -> {
                LocalProbeResult(observedInstalledAt = before.lastUpdateTime)
            }

            else -> {
                probeSingleApk(app.packageName, before, apkPath, request, matcher)
            }
        }
    }

    private suspend fun probeSingleApk(
        packageName: String,
        before: SystemPackageInfo,
        apkPath: String,
        request: LocalProbeRequest,
        matcher: AssetPlatformMatcher,
    ): LocalProbeResult {
        val localSize = before.apkSizeBytes?.takeIf { it > 0L }
        val orderedReleases = buildOrderedReleases(request)
        val candidates = collectSizeMatchingCandidates(orderedReleases, matcher, localSize)
        if (candidates.isEmpty()) {
            return LocalProbeResult(
                localSize = localSize,
                bytesProvenDifferent = isSizeProvenDifferentAcrossWindow(localSize, request.targetAsset, orderedReleases, matcher),
                observedInstalledAt = before.lastUpdateTime,
            )
        }
        val localDigest = computeDigestSafely(packageName, apkPath)
        val after = readSystemInfo(packageName)
        val drifted =
            after == null ||
                after.lastUpdateTime != before.lastUpdateTime ||
                after.versionCode != before.versionCode
        return when {
            drifted -> {
                LocalProbeResult(driftedDuringProbe = true)
            }

            localDigest == null -> {
                LocalProbeResult(localSize = localSize, observedInstalledAt = before.lastUpdateTime)
            }

            else -> {
                resolveDigestMatch(localDigest, localSize, before.lastUpdateTime, candidates, orderedReleases, request, matcher)
            }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun computeDigestSafely(
        packageName: String,
        apkPath: String,
    ): String? =
        try {
            ArtifactDigest.canonical(digestVerifier.computeSha256(apkPath))
        } catch (e: CancellationException) {
            throw e
        } catch (e: SecurityException) {
            logger?.warn("Cannot read installed APK for $packageName", e)
            null
        } catch (e: IOException) {
            logger?.warn("Failed reading installed APK for $packageName", e)
            null
        } catch (e: Exception) {
            logger?.warn("Failed hashing installed APK for $packageName", e)
            null
        }

    private fun collectSizeMatchingCandidates(
        orderedReleases: List<ReleaseCandidate>,
        matcher: AssetPlatformMatcher,
        localSize: Long?,
    ): List<Pair<ReleaseCandidate, AssetCandidate>> {
        val result = ArrayList<Pair<ReleaseCandidate, AssetCandidate>>()
        for (release in orderedReleases) {
            for (asset in release.assets) {
                val hasDigest = asset.artifactDigest != null
                val installable = matcher.isInstallable(asset.name)
                val sizeCompatible = localSize == null || asset.artifactSize == null || asset.artifactSize == localSize
                if (hasDigest && installable && sizeCompatible) {
                    result += release to asset
                }
            }
        }
        return result
    }

    // Size mismatch proves a different artifact only when no installable asset across the fetched
    // releases (including hashless assets) has the same byte size as the installed APK.
    private fun isSizeProvenDifferentAcrossWindow(
        localSize: Long?,
        targetAsset: AssetCandidate,
        orderedReleases: List<ReleaseCandidate>,
        matcher: AssetPlatformMatcher,
    ): Boolean {
        val targetSize = targetAsset.artifactSize
        val targetSizeDiffers = localSize != null && targetSize != null && targetSize > 0L && localSize != targetSize
        if (!targetSizeDiffers) return false
        val anyVariantMatchesSize =
            orderedReleases.any { release ->
                release.assets.any { asset ->
                    val assetSize = asset.artifactSize
                    matcher.isInstallable(asset.name) &&
                        assetSize != null &&
                        assetSize > 0L &&
                        assetSize == localSize
                }
            }
        return !anyVariantMatchesSize
    }

    private fun buildOrderedReleases(request: LocalProbeRequest): List<ReleaseCandidate> {
        val seen = LinkedHashSet<String>()
        val ordered = ArrayList<ReleaseCandidate>()

        fun addIfNew(release: ReleaseCandidate) {
            val key = "${release.id ?: -1L}:${release.tagName}"
            if (seen.add(key)) ordered += release
        }
        addIfNew(request.targetRelease)
        request.searchReleases.forEach(::addIfNew)
        return ordered
    }

    @Suppress("LongParameterList")
    private fun resolveDigestMatch(
        localDigest: String,
        localSize: Long?,
        observedAt: Long?,
        candidates: List<Pair<ReleaseCandidate, AssetCandidate>>,
        orderedReleases: List<ReleaseCandidate>,
        request: LocalProbeRequest,
        matcher: AssetPlatformMatcher,
    ): LocalProbeResult {
        val matched = candidates.firstOrNull { (_, asset) -> ArtifactDigest.matches(localDigest, asset.artifactDigest) }
        val claimedVariant =
            matched?.let { (release, asset) ->
                val siblingCount = release.assets.count { matcher.isInstallable(it.name) }
                AssetVariant.deriveFromPickedAsset(
                    pickedAssetName = asset.name,
                    siblingAssetCount = siblingCount,
                    releaseTag = release.tagName,
                )
            }
        val digestContradicts = ArtifactDigest.contradicts(localDigest, request.targetAsset.artifactDigest)
        val sizeContradicts =
            request.targetAsset.artifactDigest == null &&
                isSizeProvenDifferentAcrossWindow(localSize, request.targetAsset, orderedReleases, matcher)
        val bytesDifferFromTarget = digestContradicts || sizeContradicts
        return LocalProbeResult(
            localDigest = localDigest,
            localSize = localSize,
            claimedRelease = matched?.first,
            claimedAsset = matched?.second,
            claimedVariant = claimedVariant,
            bytesProvenDifferent = bytesDifferFromTarget,
            observedInstalledAt = observedAt,
        )
    }

    companion object {
        fun deriveVariantPin(
            release: ReleaseCandidate,
            asset: AssetCandidate,
            matcher: AssetPlatformMatcher,
        ): ClaimedVariantPin? {
            val installable = release.assets.filter { matcher.isInstallable(it.name) }
            val siblingCount = installable.size
            val pickedIndex = installable.indexOfFirst { it.name == asset.name }.takeIf { it >= 0 }
            val fingerprint =
                AssetVariant.fingerprintFromPickedAsset(
                    pickedAssetName = asset.name,
                    siblingAssetCount = siblingCount,
                    releaseTag = release.tagName,
                )
            return fingerprint?.let {
                ClaimedVariantPin(
                    variant = it.variant,
                    tokens = AssetVariant.serializeTokens(it.tokens),
                    glob = it.glob,
                    pickedIndex = pickedIndex,
                    siblingCount = siblingCount.takeIf { c -> c > 0 },
                )
            }
        }
    }
}

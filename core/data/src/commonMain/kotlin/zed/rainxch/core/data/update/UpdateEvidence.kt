@file:Suppress("MatchingDeclarationName")

package zed.rainxch.core.data.update

import zed.rainxch.core.data.local.db.entities.InstalledAppEntity
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.model.account.github.GithubRelease
import zed.rainxch.core.domain.model.installation.ArtifactDigest
import zed.rainxch.core.domain.model.installation.SystemPackageInfo
import zed.rainxch.core.domain.model.update.UpdateCheckResult
import zed.rainxch.core.domain.network.DigestVerifier
import zed.rainxch.core.domain.system.Installer
import zed.rainxch.core.domain.system.PackageMonitor
import zed.rainxch.core.domain.update.UpdateVerdict
import zed.rainxch.core.domain.utils.VersionMath
import kotlin.coroutines.cancellation.CancellationException

internal sealed interface UnboundSameTagEvidence {
    data object None : UnboundSameTagEvidence

    data object SplitApk : UnboundSameTagEvidence

    data object SizeMismatch : UnboundSameTagEvidence

    data class ClaimedAsset(
        val asset: GithubAsset,
        val digest: String,
        val installedAt: Long?,
        val installableSiblings: List<GithubAsset>,
    ) : UnboundSameTagEvidence

    data class LocalMismatch(
        val digest: String,
        val installedAt: Long?,
    ) : UnboundSameTagEvidence
}

@Suppress("LongParameterList")
internal fun buildUpdateEvidence(
    app: InstalledAppEntity,
    matchedRelease: GithubRelease,
    matchedAsset: GithubAsset,
    bound: UpdateVerdict.BoundRelease?,
    selfAttestedDigest: String?,
    canReadInstalledFile: Boolean,
    unboundBytesDiffer: Boolean = false,
): UpdateVerdict.Evidence =
    UpdateVerdict.Evidence(
        installed =
            UpdateVerdict.InstalledRelease(
                tag = app.installedVersion,
                versionCode = app.installedVersionCode,
                versionName = app.installedVersionName,
                publishedAt = app.installedReleasePublishedAt,
                releaseId = app.installedReleaseId,
                assetId = app.installedAssetId,
                assetName = app.installedAssetName,
            ),
        stored =
            UpdateVerdict.StoredRelease(
                latestTag = app.latestVersion,
                latestVersionCode = app.latestVersionCode,
                publishedAt = app.latestReleasePublishedAt,
                wasUpdateAvailable = app.isUpdateAvailable,
                latestReleaseId = app.latestReleaseId,
                latestAssetId = app.latestAssetId,
                latestAssetDigest = ArtifactDigest.canonical(app.latestAssetDigest),
                latestAssetSize = app.latestAssetSize,
            ),
        matched =
            UpdateVerdict.MatchedRelease(
                tag = matchedRelease.tagName,
                publishedAt = matchedRelease.publishedAt,
                isPrerelease = matchedRelease.isPrerelease,
                releaseId = matchedRelease.id,
                assetId = matchedAsset.id,
                assetDigest = ArtifactDigest.canonical(matchedAsset.digest),
                assetSize = matchedAsset.size,
                assetName = matchedAsset.name,
            ),
        skippedTag = app.skippedReleaseTag,
        bound = bound,
        selfAttestedDigest = ArtifactDigest.canonical(selfAttestedDigest),
        unboundBytesDiffer = unboundBytesDiffer,
        canReadInstalledFile = canReadInstalledFile,
        detectAssetRebuildsInRelease = app.detectAssetRebuildsInRelease,
    )

// On-demand single-file inspection for an unbound row whose installed tag matches the candidate
// release. Split APKs are skipped, O(1) stat() size mismatch rejects without reading a single byte,
// and exact-size hits hash once to claim the matching primary or sibling variant.
@Suppress("LongParameterList", "ReturnCount")
internal suspend fun inspectUnboundSameTagInstall(
    app: InstalledAppEntity,
    matchedRelease: GithubRelease,
    matchedAsset: GithubAsset,
    bound: UpdateVerdict.BoundRelease?,
    installer: Installer,
    packageMonitor: PackageMonitor,
    digestVerifier: DigestVerifier,
    logger: KomiStoreLogger,
): UnboundSameTagEvidence {
    if (!shouldInspectUnboundSameTag(app, matchedRelease, bound)) return UnboundSameTagEvidence.None
    val installableSiblings = collectInstallableSiblings(matchedRelease, matchedAsset, installer)
    val digestCandidates = installableSiblings.filter { ArtifactDigest.canonical(it.digest) != null }
    if (digestCandidates.isEmpty()) return UnboundSameTagEvidence.None

    val sysInfo = safeLookupPackage(packageMonitor, app.packageName, logger) ?: return UnboundSameTagEvidence.None
    if (sysInfo.isSplitApk) return UnboundSameTagEvidence.SplitApk
    if (allCandidatesDifferInSize(sysInfo.apkSizeBytes, matchedAsset.size, digestCandidates)) {
        return UnboundSameTagEvidence.SizeMismatch
    }
    val apkPath = sysInfo.apkPath ?: return UnboundSameTagEvidence.None
    val actual = safeComputeApkDigest(digestVerifier, apkPath, app.packageName, logger) ?: return UnboundSameTagEvidence.None
    val afterInfo = safeLookupPackage(packageMonitor, app.packageName, logger)
    if (installTimeMoved(sysInfo.lastUpdateTime, afterInfo?.lastUpdateTime)) {
        return UnboundSameTagEvidence.None
    }
    val claimed = digestCandidates.firstOrNull { ArtifactDigest.matches(actual, it.digest) }
    return if (claimed != null) {
        UnboundSameTagEvidence.ClaimedAsset(
            asset = claimed,
            digest = actual,
            installedAt = sysInfo.lastUpdateTime,
            installableSiblings = installableSiblings,
        )
    } else {
        UnboundSameTagEvidence.LocalMismatch(digest = actual, installedAt = sysInfo.lastUpdateTime)
    }
}

private fun allCandidatesDifferInSize(
    apkSizeBytes: Long?,
    matchedAssetSize: Long,
    candidates: List<GithubAsset>,
): Boolean {
    val hasValidSizes = apkSizeBytes != null && apkSizeBytes > 0L && matchedAssetSize > 0L
    return hasValidSizes && candidates.all { it.size > 0L && it.size != apkSizeBytes }
}

private fun installTimeMoved(
    before: Long?,
    after: Long?,
): Boolean = before != null && after != null && before != after

private fun shouldInspectUnboundSameTag(
    app: InstalledAppEntity,
    matchedRelease: GithubRelease,
    bound: UpdateVerdict.BoundRelease?,
): Boolean {
    val sameUnboundTag =
        bound == null &&
            VersionMath.isExactSameVersion(matchedRelease.tagName, app.installedVersion)
    val tagNeedsInspection =
        app.detectAssetRebuildsInRelease ||
            VersionMath.isTimestampTrackedTag(matchedRelease.tagName) ||
            VersionMath.detectScheme(matchedRelease.tagName) == VersionMath.Scheme.Unknown
    return sameUnboundTag && tagNeedsInspection
}

private fun collectInstallableSiblings(
    matchedRelease: GithubRelease,
    matchedAsset: GithubAsset,
    installer: Installer,
): List<GithubAsset> {
    val result = ArrayList<GithubAsset>(matchedRelease.assets.size.coerceAtLeast(1))
    result += matchedAsset
    for (asset in matchedRelease.assets) {
        val sameAsMatched =
            (asset.id > 0L && asset.id == matchedAsset.id) ||
                (asset.id == 0L && asset.name == matchedAsset.name && asset.downloadUrl == matchedAsset.downloadUrl)
        if (!sameAsMatched && installer.isAssetInstallable(asset.name)) {
            result += asset
        }
    }
    return result
}

@Suppress("TooGenericExceptionCaught")
private suspend fun safeLookupPackage(
    packageMonitor: PackageMonitor,
    packageName: String,
    logger: KomiStoreLogger,
): SystemPackageInfo? =
    try {
        packageMonitor.getInstalledPackageInfo(packageName)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logger.warn("Skipping unbound same-tag inspection for $packageName; package lookup failed: ${e.message}")
        null
    }

@Suppress("TooGenericExceptionCaught")
private suspend fun safeComputeApkDigest(
    digestVerifier: DigestVerifier,
    apkPath: String,
    packageName: String,
    logger: KomiStoreLogger,
): String? =
    try {
        ArtifactDigest.canonical(digestVerifier.computeSha256(apkPath))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logger.warn("Skipping unbound same-tag inspection for $packageName; digest read failed: ${e.message}")
        null
    }

@Suppress("LongParameterList")
internal fun logUpdateCheck(
    logger: KomiStoreLogger,
    app: InstalledAppEntity,
    release: GithubRelease,
    bound: UpdateVerdict.BoundRelease?,
    selfAttestedDigest: String?,
    outcome: UpdateCheckResult,
) {
    logger.debug(
        "[UPDATE-CHECK] ${app.appName} ${app.packageName} " +
            "installedTag=${app.installedVersion} matchedTag=${release.tagName} " +
            "storedPublishedAt=${app.latestReleasePublishedAt} " +
            "matchedPublishedAt=${release.publishedAt} " +
            "bound=${bound != null} " +
            "attested=${selfAttestedDigest ?: "-"} " +
            "isUpdate=${outcome.isUpdateAvailable} " +
            "status=${outcome.availability::class.simpleName}",
    )
}

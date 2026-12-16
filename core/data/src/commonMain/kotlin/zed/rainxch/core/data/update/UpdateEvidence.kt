package zed.rainxch.core.data.update

import zed.rainxch.core.data.local.db.entities.InstalledAppEntity
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.model.account.github.GithubRelease
import zed.rainxch.core.domain.model.update.UpdateCheckResult
import zed.rainxch.core.domain.network.DigestVerifier
import zed.rainxch.core.domain.system.PackageMonitor
import zed.rainxch.core.domain.update.UpdateVerdict
import zed.rainxch.core.domain.utils.VersionMath

@Suppress("LongParameterList")
internal fun buildUpdateEvidence(
    app: InstalledAppEntity,
    matchedRelease: GithubRelease,
    matchedAsset: GithubAsset,
    bound: UpdateVerdict.BoundRelease?,
    selfAttestedDigest: String?,
    canReadInstalledFile: Boolean,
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
                latestAssetDigest = app.latestAssetDigest,
                latestAssetSize = app.latestAssetSize,
            ),
        matched =
            UpdateVerdict.MatchedRelease(
                tag = matchedRelease.tagName,
                publishedAt = matchedRelease.publishedAt,
                isPrerelease = matchedRelease.isPrerelease,
                releaseId = matchedRelease.id,
                assetId = matchedAsset.id,
                assetDigest = matchedAsset.digest,
                assetSize = matchedAsset.size,
                assetName = matchedAsset.name,
            ),
        skippedTag = app.skippedReleaseTag,
        bound = bound,
        selfAttestedDigest = selfAttestedDigest,
        canReadInstalledFile = canReadInstalledFile,
        detectAssetRebuildsInRelease = app.detectAssetRebuildsInRelease,
    )

// Only a build the device can read may attest its own bytes. Callers that cannot read the file do
// not call this at all, so a forced refresh never hashes the installed APK.
@Suppress("LongParameterList")
internal suspend fun selfAttestedDigest(
    app: InstalledAppEntity,
    matchedRelease: GithubRelease,
    matchedAsset: GithubAsset,
    bound: UpdateVerdict.BoundRelease?,
    packageMonitor: PackageMonitor,
    digestVerifier: DigestVerifier,
): String? {
    if (!appliesSelfAttestation(app, matchedRelease, matchedAsset, bound)) return null
    return packageMonitor
        .getInstalledPackageInfo(app.packageName)
        ?.apkPath
        ?.let { apkPath -> digestVerifier.computeSha256(apkPath) }
}

private fun appliesSelfAttestation(
    app: InstalledAppEntity,
    matchedRelease: GithubRelease,
    matchedAsset: GithubAsset,
    bound: UpdateVerdict.BoundRelease?,
): Boolean {
    val tagNeedsSelfAttestation =
        VersionMath.isTimestampTrackedTag(matchedRelease.tagName) ||
            VersionMath.detectScheme(matchedRelease.tagName) == VersionMath.Scheme.Unknown
    val tagRunsRelease =
        VersionMath.isExactSameVersion(matchedRelease.tagName, app.installedVersion)
    return bound == null &&
        matchedAsset.digest != null &&
        tagRunsRelease &&
        tagNeedsSelfAttestation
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

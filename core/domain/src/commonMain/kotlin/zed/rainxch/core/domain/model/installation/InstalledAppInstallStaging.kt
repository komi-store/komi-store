package zed.rainxch.core.domain.model.installation

import zed.rainxch.core.domain.model.apk.ApkPackageInfo
import zed.rainxch.core.domain.update.VersionCoordinate
import zed.rainxch.core.domain.utils.VersionMath

fun InstalledApp.mismatchWith(apk: ApkPackageInfo): UpdateMismatch? =
    when {
        apk.packageName != packageName -> UpdateMismatch.PackageName(apk.packageName)
        signerDiffersFrom(apk.signingFingerprint) -> UpdateMismatch.SigningKey
        else -> null
    }

fun InstalledApp.observeExternalInstall(
    versionName: String?,
    versionCode: Long,
    signingFingerprint: String? = null,
    installedAt: Long? = null,
): InstalledApp {
    val unbound =
        copy(
            installedReleaseId = null,
            installedAssetId = null,
            installedAssetDigest = null,
            installedReleasePublishedAt = null,
            installedAssetName = null,
            installedAssetUrl = null,
            boundAt = installedAt,
        )
    val isRolling =
        VersionCoordinate.classify(installedVersion).isMutableRollingSlot ||
            latestVersion?.let { VersionCoordinate.classify(it).isMutableRollingSlot } == true
    val adoptedTag = unbound.tagForObservedBuild(versionName, versionCode)
    return unbound.copy(
        installedVersion = adoptedTag,
        installedVersionName = versionName,
        installedVersionCode = versionCode,
        signingFingerprint = signingFingerprint ?: this.signingFingerprint,
        isUpdateAvailable = if (isRolling) false else unbound.updateFlagAgainstSnapshot(versionCode, versionName ?: adoptedTag),
        advisory = null,
    )
}

fun InstalledApp.stageInstall(
    releaseId: Long?,
    assetId: Long?,
    assetDigest: String?,
    releasePublishedAt: String? = null,
    startedAt: Long? = null,
    pendingInstallVersionCode: Long? = null,
): InstalledApp =
    copy(
        isPendingInstall = true,
        pendingInstallReleaseId = releaseId,
        pendingInstallAssetId = assetId,
        pendingInstallAssetDigest = ArtifactDigest.canonical(assetDigest),
        pendingInstallReleasePublishedAt = releasePublishedAt,
        pendingInstallStartedAt = startedAt,
        pendingInstallVersionCode = pendingInstallVersionCode,
    )

fun InstalledApp.clearInstall(): InstalledApp =
    copy(
        isPendingInstall = false,
        pendingInstallReleaseId = null,
        pendingInstallAssetId = null,
        pendingInstallAssetDigest = null,
        pendingInstallReleasePublishedAt = null,
        pendingInstallStartedAt = null,
        pendingInstallVersionCode = null,
    )

fun InstalledApp.stageDownloadedArtifact(artifact: DownloadedArtifact): InstalledApp {
    val relId = artifact.releaseId?.takeIf { it > 0L }
    val assetId = artifact.assetId?.takeIf { it > 0L }
    val digest = resolveDownloadedDigest(artifact)
    val sameRelease = matchesExistingLatestRelease(relId, artifact.releaseTag)
    val publishedAt = artifact.releasePublishedAt ?: latestReleasePublishedAt.takeIf { sameRelease }
    val validCode = artifact.versionCode?.takeIf { it > 0L }
    return stageInstall(relId, assetId, digest, publishedAt, artifact.startedAt, validCode ?: pendingInstallVersionCode)
        .copy(
            pendingInstallFilePath = artifact.filePath,
            pendingInstallVersion = artifact.releaseTag,
            pendingInstallAssetName = artifact.assetName,
            latestVersion = artifact.releaseTag,
            latestAssetName = artifact.assetName ?: latestAssetName,
            latestAssetUrl = artifact.assetUrl ?: latestAssetUrl,
            latestAssetSize = artifact.assetSize?.takeIf { it > 0L } ?: latestAssetSize,
            latestVersionName = artifact.versionName ?: artifact.releaseTag,
            latestVersionCode = validCode ?: latestVersionCode,
            latestReleasePublishedAt = publishedAt,
        ).applyDownloadedLatestIds(sameRelease, relId, assetId, digest)
}

private fun InstalledApp.resolveDownloadedDigest(artifact: DownloadedArtifact): String? =
    ArtifactDigest.canonical(artifact.assetDigest)
        ?: ArtifactDigest.canonical(pendingInstallAssetDigest).takeIf {
            artifact.filePath != null && pendingInstallFilePath == artifact.filePath
        }

private fun InstalledApp.matchesExistingLatestRelease(
    resolvedReleaseId: Long?,
    releaseTag: String,
): Boolean =
    (resolvedReleaseId != null && latestReleaseId == resolvedReleaseId) ||
        (resolvedReleaseId == null && latestReleaseId == null && VersionMath.isExactSameVersion(releaseTag, latestVersion))

private fun InstalledApp.applyDownloadedLatestIds(
    matchedExistingRelease: Boolean,
    resolvedReleaseId: Long?,
    resolvedAssetId: Long?,
    resolvedDigest: String?,
): InstalledApp {
    val canUpdate =
        !matchedExistingRelease ||
            latestAssetId == null ||
            (resolvedAssetId != null && resolvedAssetId >= latestAssetId)
    return if (canUpdate) {
        copy(
            latestReleaseId = resolvedReleaseId ?: latestReleaseId.takeIf { matchedExistingRelease },
            latestAssetId = resolvedAssetId ?: latestAssetId.takeIf { matchedExistingRelease },
            latestAssetDigest = resolvedDigest ?: latestAssetDigest.takeIf { matchedExistingRelease },
        )
    } else {
        this
    }
}

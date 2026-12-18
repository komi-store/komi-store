package zed.rainxch.core.data.repository

import zed.rainxch.core.data.local.db.entities.InstalledAppEntity
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.model.account.github.GithubRelease
import zed.rainxch.core.domain.model.installation.ArtifactDigest
import zed.rainxch.core.domain.model.installation.SystemPackageInfo
import zed.rainxch.core.domain.network.DigestVerifier
import zed.rainxch.core.domain.system.PackageMonitor
import zed.rainxch.core.domain.update.UpdateVerdict
import zed.rainxch.core.domain.utils.VersionMath
import kotlin.coroutines.cancellation.CancellationException

// The stored identity alone, for a judgement that cannot read the installed file. A forced refresh
// must never hash the APK, so the binding it compares is exactly what the row already recorded.
internal fun storedInstalledBinding(app: InstalledAppEntity): UpdateVerdict.BoundRelease? {
    val canonicalDigest = ArtifactDigest.canonical(app.installedAssetDigest)
    return if (app.installedAssetId == null && canonicalDigest == null) {
        null
    } else {
        UpdateVerdict.BoundRelease(
            assetId = app.installedAssetId,
            assetDigest = canonicalDigest,
            releasePublishedAt = VersionMath.publishedAtOrNull(app.installedReleasePublishedAt),
        )
    }
}

// What judging the installed evidence decided, without writing anything. The bindings are what the
// verdict compares, and the provenance fields are the repairs a winning commit may write under its
// own compare-and-set. Nothing here touches the row before the fence is won.
internal data class ResolvedInstalledBinding(
    val bound: UpdateVerdict.BoundRelease?,
    val backfilledPublishedAt: String? = null,
    val confirmedDigest: String? = null,
    val localOnlyDigest: String? = null,
    val provenInstalledAt: Long? = null,
)

// The verdict compares the installed build with the matched release. The stored identity is
// preferred, the fetched window covers deletes/rotation, and a legacy row without a valid digest
// gets one O(1) stat + on-demand local confirmation when publish time or asset id moved.
@Suppress("LongParameterList")
internal suspend fun resolveInstalledBinding(
    app: InstalledAppEntity,
    releases: List<GithubRelease>,
    matchedRelease: GithubRelease,
    matchedAsset: GithubAsset,
    packageMonitor: PackageMonitor,
    verifier: DigestVerifier,
    logger: KomiStoreLogger? = null,
): ResolvedInstalledBinding {
    val storedDigest = ArtifactDigest.canonical(app.installedAssetDigest)
    if (app.installedAssetId == null && storedDigest == null) {
        return ResolvedInstalledBinding(null)
    }
    val fromWindow = app.installedReleaseId?.let { id -> releases.firstOrNull { it.id == id }?.publishedAt }
    val installedPublishedAt = fromWindow ?: VersionMath.publishedAtOrNull(app.installedReleasePublishedAt)
    val check =
        confirmInstalledDigest(
            app = app,
            matchedRelease = matchedRelease,
            matchedAsset = matchedAsset,
            installedPublishedAt = installedPublishedAt,
            packageMonitor = packageMonitor,
            verifier = verifier,
            logger = logger,
        )
    val resolvedDigest =
        when (check) {
            is BindingDigestCheck.ProvenMatch -> check.digest
            is BindingDigestCheck.BytesDiffer -> check.localDigest ?: storedDigest
            BindingDigestCheck.None -> storedDigest
        }
    return ResolvedInstalledBinding(
        bound =
            UpdateVerdict.BoundRelease(
                assetId = app.installedAssetId,
                assetDigest = resolvedDigest,
                releasePublishedAt = installedPublishedAt,
                bytesProvenDifferent = check is BindingDigestCheck.BytesDiffer,
            ),
        backfilledPublishedAt = fromWindow?.takeIf { it != app.installedReleasePublishedAt },
        confirmedDigest = (check as? BindingDigestCheck.ProvenMatch)?.digest,
        localOnlyDigest = (check as? BindingDigestCheck.BytesDiffer)?.localDigest,
        provenInstalledAt = check.installedAt,
    )
}

// The decision is a pure function so the trigger rules are testable without a device; only
// the hashing itself needs the platform.
internal data class DigestConfirmationInput(
    val installedAssetId: Long?,
    val installedAssetDigest: String?,
    val installedVersion: String,
    val matchedTag: String,
    val matchedDigest: String?,
    val matchedPublishedAt: String?,
    val installedPublishedAt: String?,
    val matchedAssetId: Long? = null,
    val detectAssetRebuildsInRelease: Boolean = true,
)

internal fun shouldConfirmDigest(input: DigestConfirmationInput): Boolean {
    val legacyWithoutDigest =
        ArtifactDigest.canonical(input.installedAssetDigest) == null &&
            input.installedAssetId != null &&
            ArtifactDigest.canonical(input.matchedDigest) != null
    val timestampMoved = VersionMath.publishedAtAfter(input.matchedPublishedAt, input.installedPublishedAt)
    val assetIdMoved =
        input.detectAssetRebuildsInRelease &&
            input.matchedAssetId != null &&
            input.matchedAssetId > 0L &&
            input.matchedAssetId != input.installedAssetId
    return legacyWithoutDigest &&
        VersionMath.isExactSameVersion(input.matchedTag, input.installedVersion) &&
        (timestampMoved || assetIdMoved)
}

private sealed interface BindingDigestCheck {
    val installedAt: Long?

    data object None : BindingDigestCheck {
        override val installedAt: Long? = null
    }

    data class ProvenMatch(
        val digest: String,
        override val installedAt: Long?,
    ) : BindingDigestCheck

    data class BytesDiffer(
        val localDigest: String?,
        override val installedAt: Long?,
    ) : BindingDigestCheck
}

@Suppress("LongParameterList", "ReturnCount")
private suspend fun confirmInstalledDigest(
    app: InstalledAppEntity,
    matchedRelease: GithubRelease,
    matchedAsset: GithubAsset,
    installedPublishedAt: String?,
    packageMonitor: PackageMonitor,
    verifier: DigestVerifier,
    logger: KomiStoreLogger?,
): BindingDigestCheck {
    val confirmation =
        DigestConfirmationInput(
            installedAssetId = app.installedAssetId,
            installedAssetDigest = app.installedAssetDigest,
            installedVersion = app.installedVersion,
            matchedTag = matchedRelease.tagName,
            matchedDigest = matchedAsset.digest,
            matchedPublishedAt = matchedRelease.publishedAt,
            installedPublishedAt = installedPublishedAt,
            matchedAssetId = matchedAsset.id,
            detectAssetRebuildsInRelease = app.detectAssetRebuildsInRelease,
        )
    if (!shouldConfirmDigest(confirmation)) return BindingDigestCheck.None
    val sysInfo = safePackageLookup(packageMonitor, app.packageName, logger) ?: return BindingDigestCheck.None
    if (sysInfo.isSplitApk) return BindingDigestCheck.None
    if (localSizeDiffers(sysInfo.apkSizeBytes, matchedAsset.size)) {
        return BindingDigestCheck.BytesDiffer(localDigest = null, installedAt = sysInfo.lastUpdateTime)
    }
    val apkPath = sysInfo.apkPath ?: return BindingDigestCheck.None
    val actual = safeComputeDigest(verifier, apkPath, app.packageName, logger) ?: return BindingDigestCheck.None
    val afterInfo = safePackageLookup(packageMonitor, app.packageName, logger)
    if (installTimeDrifted(sysInfo.lastUpdateTime, afterInfo?.lastUpdateTime)) {
        return BindingDigestCheck.None
    }
    return if (ArtifactDigest.matches(actual, matchedAsset.digest)) {
        BindingDigestCheck.ProvenMatch(digest = actual, installedAt = sysInfo.lastUpdateTime)
    } else {
        BindingDigestCheck.BytesDiffer(localDigest = actual, installedAt = sysInfo.lastUpdateTime)
    }
}

private fun localSizeDiffers(
    apkSizeBytes: Long?,
    assetSizeBytes: Long,
): Boolean = apkSizeBytes != null && apkSizeBytes > 0L && assetSizeBytes > 0L && apkSizeBytes != assetSizeBytes

private fun installTimeDrifted(
    before: Long?,
    after: Long?,
): Boolean = before != null && after != null && before != after

@Suppress("TooGenericExceptionCaught")
private suspend fun safePackageLookup(
    packageMonitor: PackageMonitor,
    packageName: String,
    logger: KomiStoreLogger?,
): SystemPackageInfo? =
    try {
        packageMonitor.getInstalledPackageInfo(packageName)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logger?.warn("Skipping installed digest check for $packageName; package lookup failed: ${e.message}")
        null
    }

@Suppress("TooGenericExceptionCaught")
private suspend fun safeComputeDigest(
    verifier: DigestVerifier,
    apkPath: String,
    packageName: String,
    logger: KomiStoreLogger?,
): String? =
    try {
        ArtifactDigest.canonical(verifier.computeSha256(apkPath))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logger?.warn("Skipping installed digest check for $packageName; digest read failed: ${e.message}")
        null
    }

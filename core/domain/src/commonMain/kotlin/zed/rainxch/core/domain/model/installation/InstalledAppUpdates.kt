package zed.rainxch.core.domain.model.installation

import zed.rainxch.core.domain.utils.VersionMath
import zed.rainxch.core.domain.utils.VersionVerdict
import zed.rainxch.core.domain.utils.resolveExternalInstallVerdict

@Suppress("LongParameterList", "CyclomaticComplexMethod")
fun InstalledApp.confirmInstall(
    tag: String,
    releaseId: Long? = null,
    assetId: Long? = null,
    assetDigest: String? = null,
    releasePublishedAt: String? = null,
    // Unknown must be null, never "": "" never equals a real asset name.
    assetName: String?,
    assetUrl: String?,
    versionName: String,
    versionCode: Long,
    signingFingerprint: String?,
    at: Long,
): InstalledApp {
    val timestampTrackedTag = VersionMath.isTimestampTrackedTag(tag)
    val previousSnapshotCode = latestVersionCode

    val installedSide =
        versionName.takeIf {
            it.isNotBlank() && VersionMath.versionsReconcilable(latestVersion, it)
        } ?: tag
    val targetVersionStillNewer =
        !latestVersion.isNullOrBlank() &&
            VersionMath.isVersionNewer(latestVersion, installedSide)
    val landedCodeBelowTarget =
        latestVersionCode != null && latestVersionCode > 0L && versionCode < latestVersionCode
    val isUpdateStillAvailable = targetVersionStillNewer || landedCodeBelowTarget
    val latestIsSkipped = VersionMath.isExactSameVersion(latestVersion, skippedReleaseTag)

    return copy(
        installedVersion = tag,
        installedAssetName = assetName,
        installedAssetUrl = assetUrl,
        installedVersionName = versionName,
        installedVersionCode = versionCode,
        installedReleaseId = releaseId,
        installedAssetId = assetId,
        installedAssetDigest = assetDigest,
        installedReleasePublishedAt = releasePublishedAt,
        boundAt = at,
        isUpdateAvailable =
            when {
                latestIsSkipped -> false
                !timestampTrackedTag -> isUpdateStillAvailable
                landedCodeBelowTarget -> true
                else -> false
            },
        latestVersionCode =
            if (timestampTrackedTag || isUpdateStillAvailable) previousSnapshotCode else versionCode,
        isPendingInstall = false,
        lastUpdatedAt = at,
        lastCheckedAt = at,
        signingFingerprint = signingFingerprint ?: this.signingFingerprint,
        pendingInstallFilePath = null,
        pendingInstallVersion = null,
        pendingInstallAssetName = null,
        pendingInstallReleaseId = null,
        pendingInstallAssetId = null,
        pendingInstallAssetDigest = null,
        pendingInstallReleasePublishedAt = null,
        pendingInstallStartedAt = null,
        pendingInstallVersionCode = null,
    )
}

fun InstalledApp.settleInstallFromSystem(
    reached: PendingInstallResolution.Reached,
    at: Long = reached.installedAt ?: System.currentTimeMillis(),
): InstalledApp {
    val settled = withSettledInstallIdentity(reached.versionCode, reached.resolvedTag)
    val snapshotCodeIsKnown = latestVersionCode != null && latestVersionCode > 0L
    val settledTheStoredTag =
        !snapshotCodeIsKnown &&
            VersionMath.isExactSameVersion(reached.resolvedTag, latestVersion)
    return settled.copy(
        isPendingInstall = false,
        installedVersion = reached.resolvedTag,
        installedVersionName = reached.versionName,
        installedVersionCode = reached.versionCode,
        isUpdateAvailable =
            if (settledTheStoredTag) {
                // A rolling tag keeps one tag across builds, so only the asset identity can
                // tell the stored build apart. The row records no installed size.
                VersionMath.assetBuildChanged(
                    matchedReleaseId = latestReleaseId,
                    matchedAssetId = latestAssetId,
                    matchedDigest = latestAssetDigest,
                    matchedSize = latestAssetSize,
                    storedReleaseId = settled.installedReleaseId,
                    storedAssetId = settled.installedAssetId,
                    storedDigest = settled.installedAssetDigest,
                    storedSize = null,
                )
            } else {
                updateFlagAgainstSnapshot(reached.versionCode, reached.versionName)
            },
        lastUpdatedAt = at,
        boundAt = at,
    )
}

// The device runs the parked build byte for byte even when the version number did not
// change (test builds keep one versionCode). Settle the park without asking the tag to prove it.
fun InstalledApp.settlePendingFromSystem(
    versionName: String,
    versionCode: Long,
    at: Long? = null,
): InstalledApp =
    settleInstallFromSystem(
        PendingInstallResolution.Reached(
            resolvedTag = pendingInstallVersion ?: latestVersion ?: versionName,
            versionName = versionName,
            versionCode = versionCode,
            installedAt = at,
        ),
    ).copy(
        pendingInstallFilePath = null,
        pendingInstallVersion = null,
        pendingInstallAssetName = null,
    )

fun InstalledApp.withSettledInstallIdentity(
    versionCode: Long,
    resolvedTag: String = pendingInstallVersion ?: latestVersion ?: installedVersion,
): InstalledApp {
    val targetCode = pendingInstallVersionCode ?: latestVersionCode ?: 0L
    val targetTag = pendingInstallVersion ?: latestVersion
    val targetVersionLanded =
        if (targetCode > 0L) {
            versionCode == targetCode
        } else {
            targetTag != null && VersionMath.isExactSameVersion(resolvedTag, targetTag)
        }
    val parkedBuildLanded = hasPendingIdentity && targetVersionLanded
    val recordedBuildStands = !parkedBuildLanded && versionCode == installedVersionCode
    val matchesLatestTag =
        latestVersion != null && VersionMath.isExactSameVersion(resolvedTag, latestVersion)
    return copy(
        installedReleaseId =
            resolveSettledField(
                parkedBuildLanded = parkedBuildLanded,
                recordedBuildStands = recordedBuildStands,
                pendingValue = pendingInstallReleaseId,
                installedValue = installedReleaseId,
            ),
        installedAssetId =
            resolveSettledField(
                parkedBuildLanded = parkedBuildLanded,
                recordedBuildStands = recordedBuildStands,
                pendingValue = pendingInstallAssetId,
                installedValue = installedAssetId,
            ),
        installedAssetDigest =
            resolveSettledField(
                parkedBuildLanded = parkedBuildLanded,
                recordedBuildStands = recordedBuildStands,
                pendingValue = pendingInstallAssetDigest,
                installedValue = installedAssetDigest,
            ),
        installedAssetName = resolveSettledAssetName(targetVersionLanded, recordedBuildStands, matchesLatestTag),
        installedAssetUrl = resolveSettledAssetUrl(targetVersionLanded, recordedBuildStands, matchesLatestTag),
        installedReleasePublishedAt =
            resolveSettledField(
                parkedBuildLanded = parkedBuildLanded,
                recordedBuildStands = recordedBuildStands,
                pendingValue = pendingInstallReleasePublishedAt,
                installedValue = installedReleasePublishedAt,
            ),
        pendingInstallReleaseId = null,
        pendingInstallAssetId = null,
        pendingInstallAssetDigest = null,
        pendingInstallReleasePublishedAt = null,
        pendingInstallStartedAt = null,
        pendingInstallVersionCode = null,
    )
}

private fun <T> resolveSettledField(
    parkedBuildLanded: Boolean,
    recordedBuildStands: Boolean,
    pendingValue: T?,
    installedValue: T?,
): T? =
    when {
        parkedBuildLanded -> pendingValue
        recordedBuildStands -> installedValue
        else -> null
    }

private fun InstalledApp.resolveSettledAssetName(
    targetVersionLanded: Boolean,
    recordedBuildStands: Boolean,
    matchesLatestTag: Boolean,
): String? =
    when {
        targetVersionLanded -> {
            pendingInstallAssetName
                ?: latestAssetName.takeIf { matchesLatestTag }
                ?: installedAssetName
        }

        recordedBuildStands -> {
            installedAssetName
        }

        else -> {
            null
        }
    }

private fun InstalledApp.resolveSettledAssetUrl(
    targetVersionLanded: Boolean,
    recordedBuildStands: Boolean,
    matchesLatestTag: Boolean,
): String? =
    when {
        targetVersionLanded && latestAssetUrl != null && matchesLatestTag -> latestAssetUrl
        recordedBuildStands -> installedAssetUrl
        else -> null
    }

fun InstalledApp.isInstalledAfterPark(info: SystemPackageInfo?): Boolean {
    val startedAt = pendingInstallStartedAt
    val updatedAt = info?.lastUpdateTime
    return startedAt != null && updatedAt != null && updatedAt >= startedAt
}

fun InstalledApp.pendingInstallExpired(
    now: Long,
    timeoutMs: Long,
): Boolean = pendingInstallStartedAt?.let { now - it > timeoutMs } ?: false

val InstalledApp.hasPendingIdentity: Boolean
    get() =
        pendingInstallReleaseId != null ||
            pendingInstallAssetId != null ||
            pendingInstallAssetDigest != null

// Only a proven binding can be invalidated by a timestamp: NULL means the row predates
// provenance tracking, so a legacy row keeps its binding.
fun InstalledApp.isInstalledAfterBinding(info: SystemPackageInfo?): Boolean {
    val bound = boundAt
    val updatedAt = info?.lastUpdateTime
    return bound != null && updatedAt != null && updatedAt > bound
}

// Used only when an install event (broadcast, or lastUpdateTime past the park) proves the
// parked file landed. Delegates directly to settleInstallFromSystem to keep a single settlement path.
fun InstalledApp.settleInstallFromEvent(
    tag: String,
    versionName: String,
    versionCode: Long,
    at: Long = System.currentTimeMillis(),
): InstalledApp =
    settleInstallFromSystem(
        PendingInstallResolution.Reached(
            resolvedTag = tag,
            versionName = versionName,
            versionCode = versionCode,
            installedAt = at,
        ),
        at = at,
    )

sealed interface PendingInstallResolution {
    data object Keep : PendingInstallResolution

    class Reached(
        val resolvedTag: String,
        val versionName: String,
        val versionCode: Long,
        val installedAt: Long? = null,
    ) : PendingInstallResolution
}

fun InstalledApp.pendingInstallResolution(systemInfo: SystemPackageInfo?): PendingInstallResolution {
    if (systemInfo == null || !systemInfo.isInstalled) return PendingInstallResolution.Keep
    if (!isInstallTargetReached(systemInfo)) {
        return PendingInstallResolution.Keep
    }
    val targetCode = pendingInstallVersionCode ?: latestVersionCode ?: 0L
    val resolvedTag =
        if (targetCode > 0L && systemInfo.versionCode > targetCode) {
            tagForObservedBuild(systemInfo.versionName, systemInfo.versionCode)
                .takeIf { it != installedVersion }
                ?: systemInfo.versionName
        } else {
            pendingInstallVersion ?: latestVersion ?: systemInfo.versionName
        }
    return PendingInstallResolution.Reached(
        resolvedTag = resolvedTag,
        versionName = systemInfo.versionName,
        versionCode = systemInfo.versionCode,
        installedAt = systemInfo.lastUpdateTime,
    )
}

private fun InstalledApp.isInstallTargetReached(systemInfo: SystemPackageInfo): Boolean {
    val targetCode = pendingInstallVersionCode ?: latestVersionCode ?: 0L
    val handedOff = pendingInstallStartedAt != null
    val installedSinceHandoff = isInstalledAfterPark(systemInfo)
    val versionCode = systemInfo.versionCode
    return when {
        parkedBuildAlreadyOnDevice(versionCode) -> true
        targetCode > 0L -> isCodeTargetReached(targetCode, versionCode, handedOff, installedSinceHandoff)
        else -> isCodeLessTargetReached(systemInfo, handedOff, installedSinceHandoff)
    }
}

private fun InstalledApp.isCodeTargetReached(
    targetCode: Long,
    versionCode: Long,
    handedOff: Boolean,
    installedSinceHandoff: Boolean,
): Boolean {
    val baseCode = installedVersionCode
    return when {
        targetCode > baseCode -> {
            versionCode >= targetCode
        }

        targetCode == baseCode -> {
            (handedOff && versionCode == targetCode && installedSinceHandoff) ||
                versionCode > targetCode
        }

        else -> {
            versionCode == targetCode && (!handedOff || installedSinceHandoff)
        }
    }
}

private fun InstalledApp.isCodeLessTargetReached(
    systemInfo: SystemPackageInfo,
    handedOff: Boolean,
    installedSinceHandoff: Boolean,
): Boolean =
    when {
        parkedTagIsAmbiguous() -> handedOff && installedSinceHandoff
        handedOff && installedSinceHandoff -> true
        else -> matchesObservedVersionName(systemInfo.versionName)
    }

private fun InstalledApp.matchesObservedVersionName(versionName: String): Boolean {
    val validSysName =
        versionName.isNotBlank() && versionName != SystemPackageInfo.UNKNOWN_VERSION_NAME
    val matchedExact = matchesParkedTargetName(versionName) && !hasParkedAssetConflict()
    val targetTag = pendingInstallVersion ?: latestVersion
    val nameChangedFromBaseline =
        installedVersionName == null || versionName != installedVersionName
    val changedUnreconcilable =
        nameChangedFromBaseline &&
            (
                targetTag == null ||
                    !VersionMath.versionsReconcilable(targetTag, versionName) ||
                    matchesParkedTargetName(versionName)
            )
    return validSysName && (matchedExact || changedUnreconcilable)
}

private fun InstalledApp.parkedTagIsAmbiguous(): Boolean {
    val parkedTag = pendingInstallVersion ?: latestVersion ?: return false
    return VersionMath.isTimestampTrackedTag(parkedTag) ||
        VersionMath.detectScheme(parkedTag) == VersionMath.Scheme.Unknown
}

private fun InstalledApp.hasParkedAssetConflict(): Boolean {
    val pendingDigest = pendingInstallAssetDigest?.let(::normalizeDigest)
    val installedDigest = installedAssetDigest?.let(::normalizeDigest)
    val digestConflict =
        pendingDigest != null && installedDigest != null && pendingDigest != installedDigest
    val assetIdConflict =
        pendingInstallAssetId != null &&
            installedAssetId != null &&
            pendingInstallAssetId != installedAssetId
    return digestConflict || assetIdConflict
}

// #998 records both what the park points at and what the device runs. When the two name the
// same release without an asset identity conflict, or a settled retained row matches the running
// build, clear the park instead of leaving stale files on disk.
private fun InstalledApp.parkedBuildAlreadyOnDevice(versionCode: Long): Boolean {
    val sameRunningCode = installedVersionCode > 0L && versionCode == installedVersionCode
    return sameRunningCode &&
        !hasParkedAssetConflict() &&
        (isSettledRetainedMatch() || hasSameParkedIdentity() || isSameUnambiguousParkedTag())
}

private fun InstalledApp.isSettledRetainedMatch(): Boolean =
    !isPendingInstall &&
        !hasPendingIdentity &&
        boundAt != null &&
        pendingInstallVersion != null &&
        VersionMath.isExactSameVersion(pendingInstallVersion, installedVersion)

private fun InstalledApp.hasSameParkedIdentity(): Boolean {
    val pendingDigest = pendingInstallAssetDigest?.let(::normalizeDigest)
    val installedDigest = installedAssetDigest?.let(::normalizeDigest)
    val sameDigest = pendingDigest != null && pendingDigest == installedDigest
    val sameRelease =
        pendingInstallReleaseId != null && pendingInstallReleaseId == installedReleaseId
    return sameDigest || sameRelease
}

private fun InstalledApp.isSameUnambiguousParkedTag(): Boolean {
    val targetTag = pendingInstallVersion ?: latestVersion
    return pendingInstallReleaseId == null &&
        targetTag != null &&
        !parkedTagIsAmbiguous() &&
        VersionMath.isSameVersion(targetTag, installedVersion)
}

private fun InstalledApp.matchesParkedTargetName(systemName: String): Boolean {
    val target = pendingInstallVersion ?: latestVersion ?: return false
    return VersionMath.isExactSameVersion(systemName, target)
}

private fun InstalledApp.updateFlagAgainstSnapshot(
    installedCode: Long,
    installedVersion: String?,
): Boolean {
    val snapshotCode = latestVersionCode
    if (snapshotCode != null && snapshotCode > 0L) return snapshotCode > installedCode
    return VersionMath.isVersionNewer(latestVersion, installedVersion)
}

fun InstalledApp.snapshotStillNamesNewerBuild(
    installedCode: Long,
    installedVersion: String?,
): Boolean = updateFlagAgainstSnapshot(installedCode, installedVersion)

fun InstalledApp.externalInstallUpdateFlag(
    newVersionName: String,
    newVersionCode: Long,
): Boolean =
    when (resolveExternalInstallVerdict(this, newVersionName, newVersionCode)) {
        VersionVerdict.UP_TO_DATE -> false
        VersionVerdict.UPDATE_AVAILABLE -> true
        VersionVerdict.UNKNOWN -> isUpdateAvailable
    }

fun InstalledApp.normalizeInstalledTag(
    tag: String,
    isUpdateAvailable: Boolean,
): InstalledApp =
    copy(
        installedVersion = tag,
        isUpdateAvailable = isUpdateAvailable,
    )

fun InstalledApp.withMigratedVersionInfo(
    versionName: String?,
    versionCode: Long,
): InstalledApp =
    copy(
        installedVersionName = versionName,
        installedVersionCode = versionCode,
        latestVersionName = if (versionCode > 0L) versionName else latestVersionName,
        latestVersionCode = if (versionCode > 0L) versionCode else latestVersionCode,
    )

fun InstalledApp.tagForObservedBuild(
    versionName: String?,
    versionCode: Long,
): String {
    val snapshotTag = latestVersion?.takeIf { it.isNotBlank() }
    if (snapshotTag == null) return installedVersion

    val installedDigest = installedAssetDigest
    val latestDigest = latestAssetDigest
    val digestContradicts =
        installedDigest != null && latestDigest != null && installedDigest != latestDigest
    val codeProvesSnapshot =
        latestVersionCode != null && latestVersionCode > 0L && versionCode == latestVersionCode
    val nameProvesSnapshot =
        versionName != null &&
            VersionMath.versionsReconcilable(versionName, snapshotTag) &&
            VersionMath.isSameVersion(versionName, snapshotTag)
    return when {
        digestContradicts -> installedVersion
        codeProvesSnapshot || nameProvesSnapshot -> snapshotTag
        else -> installedVersion
    }
}

fun InstalledApp.deviceChangeAgainst(local: SystemPackageInfo): DeviceChange {
    val signerDrifted = signerDiffersFrom(local)
    val versionMatches =
        local.versionCode == installedVersionCode && local.versionName == installedVersionName
    return when {
        versionMatches && !signerDrifted -> DeviceChange.NONE
        local.versionCode < installedVersionCode -> DeviceChange.DOWNGRADE
        versionMatches -> DeviceChange.SIGNER_CHANGE
        else -> DeviceChange.VERSION_CHANGE
    }
}

fun InstalledApp.bindingStatusAgainst(local: SystemPackageInfo): BindingStatus {
    if (local.packageName != packageName) {
        return BindingStatus.Broken(BindingStatus.BreakReason.PACKAGE_NAME)
    }

    if (local.versionCode > 0L &&
        installedVersionCode > 0L &&
        local.versionCode != installedVersionCode
    ) {
        return BindingStatus.Broken(BindingStatus.BreakReason.VERSION_CODE)
    }

    if (local.versionName.isNotBlank() &&
        !installedVersionName.isNullOrBlank() &&
        local.versionName != installedVersionName
    ) {
        return BindingStatus.Broken(BindingStatus.BreakReason.VERSION_NAME)
    }

    if (signerDiffersFrom(local)) {
        return BindingStatus.Broken(BindingStatus.BreakReason.SIGNING_FINGERPRINT)
    }

    return BindingStatus.Intact
}

private fun InstalledApp.signerDiffersFrom(local: SystemPackageInfo): Boolean {
    val localSign = local.signingFingerprint
    return !localSign.isNullOrBlank() &&
        !signingFingerprint.isNullOrBlank() &&
        !localSign.equals(signingFingerprint, ignoreCase = true)
}

fun InstalledApp.observeExternalInstall(
    versionName: String?,
    versionCode: Long,
    signingFingerprint: String? = null,
): InstalledApp {
    val adoptedTag = tagForObservedBuild(versionName, versionCode)
    return copy(
        installedVersion = adoptedTag,
        installedVersionName = versionName,
        installedVersionCode = versionCode,
        signingFingerprint = signingFingerprint ?: this.signingFingerprint,
        installedReleaseId = null,
        installedAssetId = null,
        installedAssetDigest = null,
        installedReleasePublishedAt = null,
        installedAssetName = null,
        installedAssetUrl = null,
        boundAt = null,
        isUpdateAvailable = updateFlagAgainstSnapshot(versionCode, versionName ?: adoptedTag),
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
        pendingInstallAssetDigest = assetDigest,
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

fun InstalledApp.withLatestSnapshot(
    version: String,
    assetName: String?,
    assetUrl: String?,
    versionName: String?,
    versionCode: Long?,
): InstalledApp =
    copy(
        latestVersion = version,
        latestAssetName = assetName,
        latestAssetUrl = assetUrl,
        latestVersionName = versionName,
        latestVersionCode = versionCode,
    )

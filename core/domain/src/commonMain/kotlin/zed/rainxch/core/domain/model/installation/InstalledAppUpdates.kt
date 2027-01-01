package zed.rainxch.core.domain.model.installation

import zed.rainxch.core.domain.model.apk.ApkPackageInfo
import zed.rainxch.core.domain.update.VersionCoordinate
import zed.rainxch.core.domain.utils.VersionMath
import kotlin.time.Clock

@Suppress("LongParameterList")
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
    val canonicalDigest = ArtifactDigest.canonical(assetDigest)
    val finalUpdateAvailable =
        resolvePostInstallUpdateAvailable(tag, releaseId, assetId, canonicalDigest, releasePublishedAt, versionCode)
    val installedLandedOnLatest = latestVersion == null || VersionMath.isExactSameVersion(tag, latestVersion)

    return clearInstall()
        .copy(
            installedVersion = tag,
            installedAssetName = assetName,
            installedAssetUrl = assetUrl,
            installedVersionName = versionName,
            installedVersionCode = versionCode,
            installedReleaseId = releaseId,
            installedAssetId = assetId,
            installedAssetDigest = canonicalDigest,
            installedReleasePublishedAt = releasePublishedAt,
            boundAt = at,
            isUpdateAvailable = finalUpdateAvailable,
            latestVersionCode =
                if (!timestampTrackedTag && !finalUpdateAvailable && installedLandedOnLatest) {
                    versionCode
                } else {
                    previousSnapshotCode
                },
            lastUpdatedAt = at,
            lastCheckedAt = if (isNeverChecked || (finalUpdateAvailable && isRecheckPending)) 0L else at,
            signingFingerprint = signingFingerprint ?: this.signingFingerprint,
            pendingInstallFilePath = null,
            pendingInstallVersion = null,
            pendingInstallAssetName = null,
            advisory = null,
        ).withAdvancedLatestAssetIfLanded(finalUpdateAvailable, releaseId, assetId, canonicalDigest, assetName, assetUrl)
}

fun InstalledApp.settleInstallFromSystem(
    reached: PendingInstallResolution.Reached,
    at: Long = reached.installedAt ?: Clock.System.now().toEpochMilliseconds(),
): InstalledApp {
    val settled = withSettledInstallIdentity(reached.versionCode, reached.resolvedTag)
    val finalUpdateAvailable =
        resolvePostInstallUpdateAvailable(
            landedTag = reached.resolvedTag,
            landedReleaseId = settled.installedReleaseId,
            landedAssetId = settled.installedAssetId,
            landedDigest = settled.installedAssetDigest,
            landedReleasePublishedAt = settled.installedReleasePublishedAt,
            landedVersionCode = reached.versionCode,
        )
    return settled
        .copy(
            isPendingInstall = false,
            installedVersion = reached.resolvedTag,
            installedVersionName = reached.versionName,
            installedVersionCode = reached.versionCode,
            isUpdateAvailable = finalUpdateAvailable,
            lastUpdatedAt = at,
            boundAt = at,
            advisory = null,
        ).withAdvancedLatestAssetIfLanded(
            updateStillAvailable = finalUpdateAvailable,
            landedReleaseId = settled.installedReleaseId,
            landedAssetId = settled.installedAssetId,
            landedDigest = ArtifactDigest.canonical(settled.installedAssetDigest),
            landedAssetName = settled.installedAssetName,
            landedAssetUrl = settled.installedAssetUrl,
        )
}

@Suppress("LongParameterList")
private fun InstalledApp.resolvePostInstallUpdateAvailable(
    landedTag: String,
    landedReleaseId: Long?,
    landedAssetId: Long?,
    landedDigest: String?,
    landedReleasePublishedAt: String?,
    landedVersionCode: Long,
): Boolean {
    val targetTag = latestVersion?.takeIf { it.isNotBlank() }
    val rebuildStillPending =
        sameTagRebuildStillPending(
            landedTag = landedTag,
            landedReleaseId = landedReleaseId,
            landedAssetId = landedAssetId,
            landedDigest = landedDigest,
        )
    val latestCode = latestVersionCode ?: 0L
    return when {
        targetTag == null -> {
            false
        }

        VersionMath.isExactSameVersion(targetTag, skippedReleaseTag) -> {
            false
        }

        landedMatchesOrSupersedesLatestAsset(landedReleaseId, landedAssetId, landedDigest) -> {
            false
        }

        latestCode > 0L && landedVersionCode > 0L -> {
            landedVersionCode < latestCode ||
                (landedVersionCode == latestCode && rebuildStillPending)
        }

        VersionMath.isExactSameVersion(landedTag, targetTag) -> {
            rebuildStillPending
        }

        else -> {
            val coordCmp = VersionCoordinate.compareSameSystem(VersionCoordinate.classify(targetTag), VersionCoordinate.classify(landedTag))
            if (coordCmp != null) coordCmp > 0 else VersionMath.isPublishedAtAfter(latestReleasePublishedAt, landedReleasePublishedAt)
        }
    }
}

private fun InstalledApp.landedMatchesOrSupersedesLatestAsset(
    landedReleaseId: Long?,
    landedAssetId: Long?,
    landedDigest: String?,
): Boolean {
    val landedCanonical = ArtifactDigest.canonical(landedDigest)
    val latestCanonical = ArtifactDigest.canonical(latestAssetDigest)
    return if (landedCanonical != null && latestCanonical != null) {
        landedCanonical == latestCanonical
    } else {
        val sameAssetId = landedAssetId != null && landedAssetId > 0L && landedAssetId == latestAssetId
        sameAssetId || isSameReleaseAssetSuperseded(landedReleaseId, landedAssetId)
    }
}

private fun InstalledApp.isSameReleaseAssetSuperseded(
    landedReleaseId: Long?,
    landedAssetId: Long?,
): Boolean {
    val sameRelease = landedReleaseId != null && landedReleaseId > 0L && latestReleaseId == landedReleaseId
    val latestId = latestAssetId
    return sameRelease &&
        landedAssetId != null &&
        landedAssetId > 0L &&
        latestId != null &&
        latestId > 0L &&
        landedAssetId >= latestId
}

private fun InstalledApp.sameTagRebuildStillPending(
    landedTag: String,
    landedReleaseId: Long?,
    landedAssetId: Long?,
    landedDigest: String?,
): Boolean {
    val eligible =
        (detectAssetRebuildsInRelease || VersionCoordinate.classify(landedTag).isMutableRollingSlot) &&
            !VersionMath.isExactSameVersion(latestVersion, skippedReleaseTag) &&
            VersionMath.isExactSameVersion(landedTag, latestVersion)
    val assetIdDelta = if (eligible) sameReleaseAssetIdDelta(landedReleaseId, landedAssetId) else null
    val regressed = assetIdDelta != null && assetIdDelta < 0L
    return if (!eligible || regressed) {
        false
    } else {
        evaluatePendingRebuildDifference(landedReleaseId, landedAssetId, landedDigest, assetIdDelta)
    }
}

private fun InstalledApp.evaluatePendingRebuildDifference(
    landedReleaseId: Long?,
    landedAssetId: Long?,
    landedDigest: String?,
    assetIdDelta: Long?,
): Boolean {
    val landedCanonical = ArtifactDigest.canonical(landedDigest)
    val latestCanonical = ArtifactDigest.canonical(latestAssetDigest)
    return when {
        landedCanonical != null && latestCanonical != null -> {
            landedCanonical != latestCanonical
        }

        assetIdDelta != null -> {
            assetIdDelta > 0L
        }

        latestVersionCode == null || latestVersionCode <= 0L -> {
            VersionMath.assetBuildChanged(
                latestReleaseId,
                latestAssetId,
                latestCanonical,
                latestAssetSize,
                landedReleaseId,
                landedAssetId,
                landedCanonical,
                null,
            )
        }

        else -> {
            false
        }
    }
}

private fun InstalledApp.sameReleaseAssetIdDelta(
    landedReleaseId: Long?,
    landedAssetId: Long?,
): Long? {
    val sameRelease = latestReleaseId != null && landedReleaseId == latestReleaseId
    val latestId = latestAssetId?.takeIf { it > 0L }
    val landedId = landedAssetId?.takeIf { it > 0L }
    return if (sameRelease && latestId != null && landedId != null) latestId - landedId else null
}

@Suppress("LongParameterList")
private fun InstalledApp.withAdvancedLatestAssetIfLanded(
    updateStillAvailable: Boolean,
    landedReleaseId: Long?,
    landedAssetId: Long?,
    landedDigest: String?,
    landedAssetName: String?,
    landedAssetUrl: String?,
): InstalledApp {
    val advance =
        !updateStillAvailable &&
            landedReleaseId != null &&
            latestReleaseId == landedReleaseId &&
            (latestAssetId == null || (landedAssetId != null && landedAssetId >= latestAssetId))
    return if (advance) {
        copy(
            latestAssetId = landedAssetId ?: latestAssetId,
            latestAssetDigest = landedDigest ?: latestAssetDigest,
            latestAssetName = landedAssetName ?: latestAssetName,
            latestAssetUrl = landedAssetUrl ?: latestAssetUrl,
        )
    } else {
        this
    }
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
            targetTag != null &&
                (VersionMath.isExactSameVersion(resolvedTag, targetTag) || VersionMath.isSameVersion(resolvedTag, targetTag))
        }
    val parkedBuildLanded = hasPendingIdentity && targetVersionLanded
    val recordedBuildStands = !parkedBuildLanded && versionCode == installedVersionCode
    val matchesLatestTag =
        latestVersion != null &&
            (VersionMath.isExactSameVersion(resolvedTag, latestVersion) || VersionMath.isSameVersion(resolvedTag, latestVersion))
    return copy(
        installedReleaseId = resolveSettledField(parkedBuildLanded, recordedBuildStands, pendingInstallReleaseId, installedReleaseId),
        installedAssetId = resolveSettledField(parkedBuildLanded, recordedBuildStands, pendingInstallAssetId, installedAssetId),
        installedAssetDigest =
            ArtifactDigest.canonical(
                resolveSettledField(parkedBuildLanded, recordedBuildStands, pendingInstallAssetDigest, installedAssetDigest),
            ),
        installedAssetName = resolveSettledAssetName(targetVersionLanded, recordedBuildStands, matchesLatestTag),
        installedAssetUrl = resolveSettledAssetUrl(targetVersionLanded, recordedBuildStands, matchesLatestTag),
        installedReleasePublishedAt =
            resolveSettledField(parkedBuildLanded, recordedBuildStands, pendingInstallReleasePublishedAt, installedReleasePublishedAt),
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
        targetVersionLanded -> pendingInstallAssetName ?: latestAssetName.takeIf { matchesLatestTag } ?: installedAssetName
        recordedBuildStands -> installedAssetName
        else -> null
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
    startedTimeoutMs: Long,
    waitingTimeoutMs: Long,
): Boolean = pendingInstallStartedAt?.let { now - it > startedTimeoutMs } ?: (now - installedAt > waitingTimeoutMs)

val InstalledApp.hasPendingIdentity: Boolean
    get() =
        pendingInstallReleaseId != null ||
            pendingInstallAssetId != null ||
            ArtifactDigest.canonical(pendingInstallAssetDigest) != null

val InstalledApp.hasInstallProvenance: Boolean
    get() =
        installedReleaseId != null ||
            installedAssetId != null ||
            ArtifactDigest.canonical(installedAssetDigest) != null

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
    at: Long = Clock.System.now().toEpochMilliseconds(),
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
    val versionName = systemInfo.versionName
    return when {
        isCopyFromElsewhere(systemInfo) -> false
        recordedButNotInstalled(versionName, versionCode) -> false
        parkedBuildAlreadyOnDevice(versionCode) -> true
        targetCode > 0L -> isCodeTargetReached(targetCode, versionCode, handedOff, installedSinceHandoff)
        else -> isCodeLessTargetReached(systemInfo, handedOff, installedSinceHandoff)
    }
}

// Nobody has installed the waiting file as long as the app on the phone is older than the download.
private fun InstalledApp.isCopyFromElsewhere(systemInfo: SystemPackageInfo): Boolean {
    val updatedAt = systemInfo.lastUpdateTime
    return !isReallyInstalled() && updatedAt != null && updatedAt < (pendingInstallStartedAt ?: installedAt)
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
        systemInfo.versionCode < installedVersionCode ||
            isBelowParkedTarget(systemInfo.versionName, systemInfo.versionCode) -> false

        parkedTagIsAmbiguous() -> handedOff && installedSinceHandoff

        handedOff && installedSinceHandoff -> true

        else -> matchesObservedVersionName(systemInfo.versionName, systemInfo.versionCode)
    }

private fun InstalledApp.matchesObservedVersionName(
    versionName: String,
    versionCode: Long,
): Boolean {
    val validSysName =
        versionName.isNotBlank() && versionName != SystemPackageInfo.UNKNOWN_VERSION_NAME
    val matchedExact = matchesParkedTargetName(versionName) && !hasParkedAssetConflict()
    val targetTag = pendingInstallVersion ?: latestVersion
    val nameChangedFromBaseline =
        installedVersionName == null || versionName != installedVersionName
    val codeAdvancedBeyondRecorded =
        installedVersionCode > 0L && versionCode > installedVersionCode
    val newerOrUnreconcilable =
        (nameChangedFromBaseline || codeAdvancedBeyondRecorded) &&
            (
                targetTag == null ||
                    !VersionMath.versionsReconcilable(targetTag, versionName) ||
                    matchesParkedTargetName(versionName) ||
                    VersionMath.isVersionNewer(versionName, targetTag) ||
                    codeAdvancedBeyondRecorded
            )
    return validSysName && (matchedExact || newerOrUnreconcilable)
}

// Details records the download as installed before the system has it. A device build older than
// that record means the install was cancelled, even when both share one version code.
private fun InstalledApp.recordedButNotInstalled(
    versionName: String,
    versionCode: Long,
): Boolean =
    installedVersion == pendingInstallVersion &&
        versionName != installedVersionName &&
        isBelowParkedTarget(versionName, versionCode)

private fun InstalledApp.isBelowParkedTarget(
    versionName: String,
    versionCode: Long,
): Boolean {
    val parkIsRecorded = installedVersion == pendingInstallVersion
    // A higher code than the recorded one is a newer build even when its name sorts lower: 2.0.0-foss after 2.0.0.
    if (parkIsRecorded && versionCode > installedVersionCode) return false
    // A tag can be numbered differently from the APK, so the recorded APK name goes first.
    val recordedName = installedVersionName.takeIf { parkIsRecorded && VersionMath.versionsReconcilable(versionName, it) }
    return isOlderVersion(versionName, recordedName ?: pendingInstallVersion ?: latestVersion)
}

private fun isOlderVersion(
    versionName: String,
    reference: String?,
): Boolean =
    VersionMath.versionsReconcilable(versionName, reference) &&
        VersionMath.isVersionNewer(reference, versionName)

private fun InstalledApp.parkedTagIsAmbiguous(): Boolean {
    val parkedTag = pendingInstallVersion ?: latestVersion ?: return false
    return VersionMath.isTimestampTrackedTag(parkedTag) ||
        VersionMath.detectScheme(parkedTag) == VersionMath.Scheme.Unknown
}

private fun InstalledApp.hasParkedAssetConflict(): Boolean {
    val digestConflict = ArtifactDigest.contradicts(pendingInstallAssetDigest, installedAssetDigest)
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
    val sameDigest = ArtifactDigest.matches(pendingInstallAssetDigest, installedAssetDigest)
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
    return VersionMath.isExactSameVersion(systemName, target) || VersionMath.isSameVersion(systemName, target)
}

internal fun InstalledApp.updateFlagAgainstSnapshot(
    installedCode: Long,
    installedVersion: String?,
): Boolean {
    if (!latestVersion.isNullOrBlank() && VersionMath.isExactSameVersion(latestVersion, skippedReleaseTag)) {
        return false
    }
    val snapshotCode = latestVersionCode
    return when {
        snapshotCode != null && snapshotCode > 0L && installedCode > 0L -> snapshotCode > installedCode
        latestVersion.isNullOrBlank() || installedVersion.isNullOrBlank() -> isUpdateAvailable
        VersionMath.versionsReconcilable(installedVersion, latestVersion) -> VersionMath.isVersionNewer(latestVersion, installedVersion)
        else -> isUpdateAvailable
    }
}

fun InstalledApp.snapshotStillNamesNewerBuild(
    installedCode: Long,
    installedVersion: String?,
): Boolean = updateFlagAgainstSnapshot(installedCode, installedVersion)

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
    val rawSnapshotTag = latestVersion?.takeIf { it.isNotBlank() }
    if (shouldKeepInstalledTagOnObserve(rawSnapshotTag)) return installedVersion
    // A row saved from Details has no snapshot until its first check.
    val snapshotTag = rawSnapshotTag ?: installedVersion
    val codeProvesSnapshot =
        latestVersionCode != null && latestVersionCode > 0L && versionCode == latestVersionCode
    val comparable = VersionMath.versionsReconcilable(versionName, snapshotTag)
    val nameProvesSnapshot = comparable && namesSameVersion(versionName, snapshotTag)
    val namesFollowTags = comparable && lastBuildNamedLikeItsTag()
    return when {
        codeProvesSnapshot || nameProvesSnapshot -> snapshotTag
        versionName != null && namesFollowTags && !namesSameVersion(versionName, installedVersion) -> tagOrName(versionName, versionCode)
        else -> installedVersion
    }
}

// Some repos tag v5.0.1 and ship 19.16.39: a name counts only if the last build was named like its tag.
internal fun InstalledApp.lastBuildNamedLikeItsTag(): Boolean =
    VersionMath.detectScheme(installedVersion) != VersionMath.Scheme.CommitHash &&
        namesSameVersion(installedVersionName, installedVersion)

private fun InstalledApp.shouldKeepInstalledTagOnObserve(rawSnapshotTag: String?): Boolean {
    val rollingSlot =
        VersionCoordinate.classify(installedVersion).isMutableRollingSlot ||
            (rawSnapshotTag != null && VersionCoordinate.classify(rawSnapshotTag).isMutableRollingSlot)
    return rollingSlot || ArtifactDigest.contradicts(installedAssetDigest, latestAssetDigest)
}

// A higher version code is a newer build even when its name sorts lower: 2.0.0-dev after 2.0.0.
private fun InstalledApp.tagOrName(
    versionName: String,
    versionCode: Long,
): String {
    val snapshotCode = latestVersionCode ?: 0L
    val reachedTag =
        when {
            snapshotCode > 0L && versionCode > snapshotCode -> latestVersion
            versionCode > installedVersionCode -> installedVersion
            else -> null
        }
    return if (reachedTag != null && VersionMath.isVersionNewer(reachedTag, versionName)) reachedTag else versionName
}

// A suffix such as -foss or -1001-gbb40a7307 sorts below the plain version, but is not an older build.
private fun namesSameVersion(
    versionName: String?,
    tag: String,
): Boolean {
    if (VersionMath.isSameVersion(versionName, tag)) return true
    return !VersionMath.isPreReleaseTag(versionName) &&
        VersionMath.isSameVersion(versionName?.substringBefore('-'), tag)
}

fun InstalledApp.deviceChangeAgainst(local: SystemPackageInfo): DeviceChange {
    val signerDrifted = signerDiffersFrom(local.signingFingerprint)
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

    if (signerDiffersFrom(local.signingFingerprint)) {
        return BindingStatus.Broken(BindingStatus.BreakReason.SIGNING_FINGERPRINT)
    }

    return BindingStatus.Intact
}

internal fun InstalledApp.signerDiffersFrom(fingerprint: String?): Boolean =
    !fingerprint.isNullOrBlank() &&
        !signingFingerprint.isNullOrBlank() &&
        !fingerprint.equals(signingFingerprint, ignoreCase = true)

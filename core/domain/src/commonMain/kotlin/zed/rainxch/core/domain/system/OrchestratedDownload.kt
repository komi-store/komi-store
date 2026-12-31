package zed.rainxch.core.domain.system

import zed.rainxch.core.domain.model.installation.ApkInstallDecision
import zed.rainxch.core.domain.scheduling.FailureCode

data class OrchestratedDownload(
    val id: String,
    val packageName: String,
    val repoOwner: String,
    val repoName: String,
    val repoId: Long? = null,
    val sourceHost: String? = null,
    val repoOwnerAvatarUrl: String? = null,
    val repoDescription: String? = null,
    val displayAppName: String,
    val assetName: String,
    val assetSize: Long,
    val assetId: Long = 0L,
    val assetDigest: String? = null,
    val downloadUrl: String,
    val releaseTag: String,
    val releaseId: Long? = null,
    val releasePublishedAt: String? = null,
    val filePath: String?,
    val installPolicy: InstallPolicy,
    val stage: DownloadStage,
    val progressPercent: Int?,
    val bytesDownloaded: Long = 0L,
    val totalBytes: Long? = null,
    // Only the installer's own words, for the log of an install. A failed download says why with its failureCode.
    val errorMessage: String? = null,
    // AssetExpired: the file behind the link is gone or no longer the listed one. AuthRequired: the same, and signing in can help.
    val failureCode: FailureCode? = null,
    val isFileReplaced: Boolean = false,
    val installFailureReason: InstallFailureReason? = null,
    val installOutcome: InstallOutcome? = null,
    val targetDirSnapshot: String? = null,
    val enforceTargetPackage: Boolean = false,
    val allowDowngrade: Boolean = false,
    val allowSignerOverride: Boolean = false,
    val pickedAssetIndex: Int? = null,
    val siblingAssetCount: Int = 0,
    val gateConflict: ApkInstallDecision? = null,
)

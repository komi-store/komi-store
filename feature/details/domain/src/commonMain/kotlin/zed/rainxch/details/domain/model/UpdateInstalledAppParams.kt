package zed.rainxch.details.domain.model

import zed.rainxch.core.domain.model.apk.ApkPackageInfo

data class UpdateInstalledAppParams(
    val apkInfo: ApkPackageInfo,
    val assetName: String,
    val assetUrl: String,
    val releaseTag: String,
    val releaseId: Long?,
    val assetId: Long?,
    val assetDigest: String?,
    val releasePublishedAt: String? = null,
    val isPendingInstall: Boolean,
    val pendingInstallFilePath: String? = null,
    val startedAt: Long = System.currentTimeMillis(),
    val downloadedFilePath: String? = pendingInstallFilePath,
)

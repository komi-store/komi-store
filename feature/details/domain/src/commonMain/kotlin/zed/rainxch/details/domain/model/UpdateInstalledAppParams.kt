package zed.rainxch.details.domain.model

import zed.rainxch.core.domain.model.apk.ApkPackageInfo
import kotlin.time.Clock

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
    val startedAt: Long = Clock.System.now().toEpochMilliseconds(),
    val downloadedFilePath: String? = pendingInstallFilePath,
)

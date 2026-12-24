package zed.rainxch.details.domain.model

import zed.rainxch.core.domain.model.account.github.GithubRepoSummary
import zed.rainxch.core.domain.model.apk.ApkPackageInfo
import kotlin.time.Clock

data class SaveInstalledAppParams(
    val repo: GithubRepoSummary,
    val apkInfo: ApkPackageInfo,
    val assetName: String,
    val assetUrl: String,
    val assetSize: Long,
    val releaseTag: String,
    val releaseId: Long?,
    val assetId: Long?,
    val assetDigest: String?,
    val releasePublishedAt: String? = null,
    val isPendingInstall: Boolean,
    val isFavourite: Boolean,
    val siblingAssetCount: Int,
    val pickedAssetIndex: Int?,
    val pendingInstallFilePath: String? = null,
    val startedAt: Long = Clock.System.now().toEpochMilliseconds(),
    val sourceHost: String? = null,
    val downloadedFilePath: String? = pendingInstallFilePath,
)

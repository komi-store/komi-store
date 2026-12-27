@file:Suppress("TooGenericExceptionCaught")

package zed.rainxch.core.data.services

import co.touchlab.kermit.Logger
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import zed.rainxch.core.data.dto.ReleaseNetwork
import zed.rainxch.core.data.mappers.toReleaseWindow
import zed.rainxch.core.data.network.GitHubClientProvider
import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.model.account.github.GithubRelease
import zed.rainxch.core.domain.model.account.github.GithubRepoSummary
import zed.rainxch.core.domain.model.error.RateLimitException
import zed.rainxch.core.domain.model.installation.DeviceApp
import zed.rainxch.core.domain.model.installation.InstallSource
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.installation.SystemPackageInfo
import zed.rainxch.core.domain.model.system.SystemArchitecture
import zed.rainxch.core.domain.network.Downloader
import zed.rainxch.core.domain.repository.InstalledAppsRepository
import zed.rainxch.core.domain.system.ApkInspector
import zed.rainxch.core.domain.utils.AssetSelector
import zed.rainxch.core.domain.utils.AssetVariant
import zed.rainxch.core.domain.utils.VersionMath

private const val RELEASES_PAGE_SIZE = 5
private const val MAX_RELEASES_PER_REPO = 2
private const val MAX_ASSETS_PER_RELEASE = 2
private const val MAX_ASSET_BYTES = 200L * 1024L * 1024L
private const val DOWNLOAD_TIMEOUT_MS = 60_000L
private const val HTTP_THROTTLED = 403
private const val HTTP_TOO_MANY_REQUESTS = 429

internal data class RecognitionTarget(
    val app: DeviceApp,
    val moduleInfo: SystemPackageInfo,
    val deviceFingerprint: String,
    val deviceArch: SystemArchitecture,
)

internal sealed interface RepoOutcome {
    data object Matched : RepoOutcome

    data object NotMatching : RepoOutcome

    data object Transient : RepoOutcome
}

private enum class AssetProbeOutcome {
    Matched,
    NotMatching,
    Transient,
}

private data class MatchedAsset(
    val summary: GithubRepoSummary,
    val release: GithubRelease,
    val asset: GithubAsset,
    val apkAssets: List<GithubAsset>,
    val releases: List<GithubRelease>,
)

internal class InstalledAppRepoProber(
    private val clientProvider: GitHubClientProvider,
    private val quota: InstalledAppQuotaTracker,
    private val downloader: Downloader,
    private val apkInspector: ApkInspector,
    private val installedAppsRepository: InstalledAppsRepository,
) {
    @Suppress("CyclomaticComplexMethod", "LongMethod", "LoopWithTooManyJumpStatements", "ReturnCount")
    suspend fun tryRepo(
        target: RecognitionTarget,
        repo: GithubRepoSummary,
        now: Long,
    ): RepoOutcome {
        if (!quota.canSpendCoreRequest()) throw CoreBudgetExhausted()
        val response =
            try {
                clientProvider.client.get("/repos/${repo.owner.login}/${repo.name}/releases") {
                    header("Accept", "application/vnd.github.v3+json")
                    parameter("per_page", RELEASES_PAGE_SIZE)
                }
            } catch (e: RateLimitException) {
                quota.noteRateLimitExhausted(e.rateLimitInfo)
                throw e
            }
        quota.noteRateLimit(response.headers, fallbackResource = InstalledAppQuotaTracker.RESOURCE_CORE)
        if (response.status.value == HTTP_THROTTLED || response.status.value == HTTP_TOO_MANY_REQUESTS) {
            Logger.w { "Release lookup throttled for ${repo.fullName} (HTTP ${response.status.value})" }
            return RepoOutcome.Transient
        }
        if (!response.status.isSuccess()) {
            Logger.d { "Release lookup failed for ${repo.fullName} (HTTP ${response.status.value})" }
            return RepoOutcome.NotMatching
        }
        val releaseNetworks: List<ReleaseNetwork> = response.body()
        val releases = releaseNetworks.toReleaseWindow(includePreReleases = false)
        val candidateReleases =
            releases
                .filter { release ->
                    release.assets.any { it.name.endsWith(".apk", ignoreCase = true) }
                }.take(MAX_RELEASES_PER_REPO)
        if (candidateReleases.isEmpty()) return RepoOutcome.NotMatching

        for (release in candidateReleases) {
            val apkAssets = release.assets.filter { it.name.endsWith(".apk", ignoreCase = true) }
            val orderedAssets =
                apkAssets
                    .filter { it.size in 1..MAX_ASSET_BYTES }
                    .sortedWith(AssetSelector.comparator(target.deviceArch, listOf("apk")))
                    .take(MAX_ASSETS_PER_RELEASE)
            for (asset in orderedAssets) {
                val outcome =
                    probeAsset(
                        target = target,
                        repo = repo,
                        release = release,
                        asset = asset,
                        apkAssets = apkAssets,
                        releases = releases,
                        now = now,
                    )
                when (outcome) {
                    AssetProbeOutcome.Matched -> return RepoOutcome.Matched
                    AssetProbeOutcome.Transient -> return RepoOutcome.Transient
                    AssetProbeOutcome.NotMatching -> Unit
                }
            }
        }
        return RepoOutcome.NotMatching
    }

    @Suppress("CyclomaticComplexMethod", "LongMethod", "LongParameterList", "ReturnCount")
    private suspend fun probeAsset(
        target: RecognitionTarget,
        repo: GithubRepoSummary,
        release: GithubRelease,
        asset: GithubAsset,
        apkAssets: List<GithubAsset>,
        releases: List<GithubRelease>,
        now: Long,
    ): AssetProbeOutcome {
        val fileName = "komi-recognize-${asset.id}.apk"
        val path =
            try {
                withTimeoutOrNull(DOWNLOAD_TIMEOUT_MS) {
                    downloader.saveToFile(asset.downloadUrl, fileName)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Logger.w(t) { "Installed app recognizer download failed for ${asset.name}: ${t.message}" }
                discardPartial(fileName)
                return AssetProbeOutcome.Transient
            }
        if (path == null) {
            discardPartial(fileName)
            return AssetProbeOutcome.Transient
        }
        val inspection =
            try {
                try {
                    apkInspector.inspectFile(path)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    null
                }
            } finally {
                deleteDownloaded(fileName)
            }
        if (inspection == null || inspection.packageName != target.app.packageName) {
            return AssetProbeOutcome.NotMatching
        }
        val assetFingerprint = inspection.signingFingerprint?.takeIf { it.isNotBlank() }
        if (assetFingerprint == null ||
            !assetFingerprint.equals(target.deviceFingerprint, ignoreCase = true)
        ) {
            return AssetProbeOutcome.NotMatching
        }
        if (installedAppsRepository.getAppByPackage(target.app.packageName) != null) {
            return AssetProbeOutcome.NotMatching
        }
        saveRecognizedApp(
            target = target,
            match =
                MatchedAsset(
                    summary = repo,
                    release = release,
                    asset = asset,
                    apkAssets = apkAssets,
                    releases = releases,
                ),
            now = now,
        )
        return AssetProbeOutcome.Matched
    }

    @Suppress("LongMethod")
    private suspend fun saveRecognizedApp(
        target: RecognitionTarget,
        match: MatchedAsset,
        now: Long,
    ) {
        val latestTag = match.release.tagName
        val installedVersionName =
            target.moduleInfo.versionName.takeIf {
                it.isNotBlank() && it != SystemPackageInfo.UNKNOWN_VERSION_NAME
            }
        val reconcilable = VersionMath.versionsReconcilable(installedVersionName, latestTag)
        val installedTag = if (reconcilable) installedVersionName ?: latestTag else latestTag
        val updateAvailable =
            if (reconcilable) {
                VersionMath.isVersionNewer(latestTag, installedTag)
            } else {
                !VersionMath.isExactSameVersion(latestTag, installedTag)
            }
        val installedIsLatest = !updateAvailable && VersionMath.isExactSameVersion(latestTag, installedTag)
        val fingerprint =
            AssetVariant.fingerprintFromPickedAsset(
                pickedAssetName = match.asset.name,
                siblingAssetCount = match.apkAssets.size,
                releaseTag = latestTag,
            )
        val serializedTokens = fingerprint?.tokens?.let(AssetVariant::serializeTokens)
        val pickedIndex = match.apkAssets.indexOfFirst { it.id == match.asset.id }.takeIf { it >= 0 }
        val row =
            InstalledApp(
                packageName = target.app.packageName,
                repoId = match.summary.id,
                repoName = match.summary.name,
                repoOwner = match.summary.owner.login,
                repoOwnerAvatarUrl = match.summary.owner.avatarUrl,
                repoDescription = match.summary.description,
                primaryLanguage = match.summary.language,
                repoUrl = match.summary.htmlUrl,
                installedVersion = installedTag,
                installedAssetName = match.asset.name,
                installedAssetUrl = match.asset.downloadUrl,
                latestVersion = latestTag,
                latestAssetName = null,
                latestAssetUrl = null,
                latestAssetSize = null,
                appName = target.app.appName.takeIf { it.isNotBlank() } ?: match.summary.name,
                installSource = InstallSource.EXTERNAL,
                installedAt = now,
                lastCheckedAt = now,
                lastUpdatedAt = now,
                isUpdateAvailable = updateAvailable,
                signingFingerprint = target.deviceFingerprint,
                updateCheckEnabled = true,
                releaseNotes = "",
                systemArchitecture = target.deviceArch.name,
                fileExtension = match.asset.name.substringAfterLast('.', ""),
                isPendingInstall = false,
                installedVersionName = target.moduleInfo.versionName,
                installedVersionCode = target.moduleInfo.versionCode,
                installedReleaseId = match.release.id.takeIf { installedIsLatest },
                installedAssetId = match.asset.id.takeIf { installedIsLatest },
                installedAssetDigest = match.asset.digest.takeIf { installedIsLatest },
                installedReleasePublishedAt = match.release.publishedAt,
                preferredAssetVariant = fingerprint?.variant,
                preferredAssetTokens = serializedTokens,
                assetGlobPattern = fingerprint?.glob,
                pickedAssetIndex = pickedIndex,
                pickedAssetSiblingCount = match.apkAssets.size.takeIf { it > 0 },
                sourceHost = null,
            )
        installedAppsRepository.saveInstalledApp(row)
        try {
            installedAppsRepository.checkForUpdatesWithReleases(target.app.packageName, match.releases)
        } catch (e: CancellationException) {
            throw e
        } catch (error: Throwable) {
            Logger.w(error) { "Post-recognition update refresh failed for ${target.app.packageName}" }
        }
        Logger.i {
            "Installed app recognized: ${target.app.packageName} -> ${match.summary.fullName} " +
                "(installed=$installedVersionName, latest=$latestTag, update=$updateAvailable)"
        }
    }

    private suspend fun discardPartial(fileName: String) {
        try {
            downloader.discardPartial(fileName)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
        }
    }

    private suspend fun deleteDownloaded(fileName: String) {
        try {
            downloader.deleteDownloadedFile(fileName)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
        }
    }
}

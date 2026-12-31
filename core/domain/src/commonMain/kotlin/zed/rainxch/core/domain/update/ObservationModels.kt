package zed.rainxch.core.domain.update

import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.model.account.github.GithubRelease
import zed.rainxch.core.domain.model.account.github.GithubUser
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.update.UpdateCheckResult
import zed.rainxch.core.domain.scheduling.RequestResidency
import zed.rainxch.core.domain.scheduling.TaskDemand
import zed.rainxch.core.domain.scheduling.TaskFailure
import zed.rainxch.core.domain.scheduling.TaskWaitReason

enum class UpdateAdvisory {
    DOWNGRADE_REQUIRED,
    SIGNER_CONFLICT,
    LOCAL_AHEAD_OF_REMOTE,
    ;

    companion object {
        fun fromWire(raw: String?): UpdateAdvisory? = entries.firstOrNull { it.name == raw }
    }
}

enum class SourceKind {
    GITHUB_DIRECT,
    KOMI_BACKEND,
    FORGEJO,
    JS_DYNAMIC,
}

data class SourceContractProfile(
    val sourceKind: SourceKind,
    val host: String,
    val idsAreMonotonic: Boolean,
    val requiresPositiveIds: Boolean,
) {
    companion object {
        fun githubDirect(): SourceContractProfile =
            SourceContractProfile(
                sourceKind = SourceKind.GITHUB_DIRECT,
                host = "api.github.com",
                idsAreMonotonic = true,
                requiresPositiveIds = true,
            )

        fun komiBackend(host: String = "api.komi-store.app"): SourceContractProfile =
            SourceContractProfile(
                sourceKind = SourceKind.KOMI_BACKEND,
                host = host,
                idsAreMonotonic = true,
                requiresPositiveIds = true,
            )

        fun forgejo(host: String): SourceContractProfile =
            SourceContractProfile(
                sourceKind = SourceKind.FORGEJO,
                host = host.trim().lowercase(),
                idsAreMonotonic = true,
                requiresPositiveIds = true,
            )

        fun jsDynamic(host: String): SourceContractProfile =
            SourceContractProfile(
                sourceKind = SourceKind.JS_DYNAMIC,
                host = host.trim().lowercase(),
                idsAreMonotonic = false,
                requiresPositiveIds = false,
            )
    }
}

data class RawAssetEntry(
    val id: Long? = null,
    val name: String,
    val contentType: String = "",
    val downloadUrl: String,
    val downloadSize: Long? = null,
    val downloadDigest: String? = null,
    val createdAt: String? = null,
    val updatedAt: String? = null,
    val uploader: GithubUser? = null,
    val downloadCount: Long = 0L,
    val hasPostProcessing: Boolean = false,
    val internalArtifactSize: Long? = null,
    val internalArtifactDigest: String? = null,
    val versionCode: Long? = null,
    val signingFingerprint: String? = null,
)

data class RawReleaseEntry(
    val id: Long? = null,
    val tagName: String,
    val name: String? = null,
    val author: GithubUser? = null,
    val publishedAt: String? = null,
    val createdAt: String? = null,
    val description: String? = null,
    val isPrerelease: Boolean = false,
    val isDraft: Boolean = false,
    val assets: List<RawAssetEntry> = emptyList(),
    val tarballUrl: String = "",
    val zipballUrl: String = "",
    val htmlUrl: String = "",
)

data class RawWindowInput(
    val batchId: String,
    val observedAtMonotonicMs: Long,
    val sourceProfile: SourceContractProfile,
    val rawReleases: List<RawReleaseEntry>,
)

data class AssetCandidate(
    val id: Long?,
    val name: String,
    val contentType: String,
    val downloadUrl: String,
    val downloadSize: Long?,
    val downloadDigest: String?,
    val artifactSize: Long?,
    val artifactDigest: String?,
    val createdAt: String? = null,
    val updatedAt: String? = null,
    val effectiveUpdatedAt: String? = null,
    val effectiveUpdatedAtEpochMs: Long? = null,
    val uploader: GithubUser? = null,
    val downloadCount: Long = 0L,
    val versionCode: Long? = null,
    val signingFingerprint: String? = null,
) {
    fun toGithubAsset(): GithubAsset =
        GithubAsset(
            id = id ?: 0L,
            name = name,
            contentType = contentType,
            size = downloadSize ?: artifactSize ?: 0L,
            downloadUrl = downloadUrl,
            uploader = uploader,
            downloadCount = downloadCount,
            digest = artifactDigest ?: downloadDigest,
            createdAt = createdAt,
            updatedAt = updatedAt,
        )
}

data class ReleaseCandidate(
    val id: Long?,
    val tagName: String,
    val name: String?,
    val author: GithubUser? = null,
    val description: String?,
    val isPrerelease: Boolean,
    val isEffectivelyPreRelease: Boolean,
    val effectivePublishedAt: String?,
    val effectivePublishedAtEpochMs: Long?,
    val assets: List<AssetCandidate>,
    val tarballUrl: String = "",
    val zipballUrl: String = "",
    val htmlUrl: String = "",
) {
    fun toGithubRelease(): GithubRelease =
        GithubRelease(
            id = id ?: 0L,
            tagName = tagName,
            name = name,
            author = author,
            publishedAt = effectivePublishedAt.orEmpty(),
            description = description,
            assets = assets.map { it.toGithubAsset() },
            tarballUrl = tarballUrl,
            zipballUrl = zipballUrl,
            htmlUrl = htmlUrl,
            isPrerelease = isPrerelease,
        )
}

data class ObservationBatch(
    val batchId: String,
    val observedAtMonotonicMs: Long,
    val sourceProfile: SourceContractProfile,
    val releases: List<ReleaseCandidate>,
    val droppedAssetCount: Int = 0,
)

sealed interface InstallBindingState {
    data class VerifiedBound(
        val releaseId: Long?,
        val assetId: Long?,
        val assetDigest: String?,
        val releasePublishedAt: String?,
        val boundAt: Long?,
    ) : InstallBindingState

    data class LocalDigestOnly(
        val localDigest: String,
        val localSize: Long? = null,
    ) : InstallBindingState

    data object Unbound : InstallBindingState
}

data class UpdateEvaluationInput(
    val app: InstalledApp,
    val binding: InstallBindingState,
    val systemVersionCode: Long,
    val systemLastUpdateTimeMs: Long? = null,
    val systemSigningFingerprint: String? = null,
    val repoSiblings: List<InstalledApp> = emptyList(),
    val canReadInstalledFile: Boolean = true,
    val systemVersionName: String? = null,
)

sealed interface DeviceVersionResolution {
    data object UseStored : DeviceVersionResolution

    data class MatchedLatestTag(
        val tagName: String,
    ) : DeviceVersionResolution

    data class MatchedReleaseInWindow(
        val release: ReleaseCandidate,
    ) : DeviceVersionResolution

    data class AheadOfLatest(
        val deviceVersion: String,
    ) : DeviceVersionResolution
}

data class SelectedAssetMatch(
    val release: ReleaseCandidate,
    val asset: AssetCandidate,
    val variantWasLost: Boolean,
    val effectiveSortTimeIso: String?,
    val effectiveSortTimeMs: Long?,
)

data class NarrowedContext(
    val batch: ObservationBatch,
    val appOwnedReleases: List<ReleaseCandidate>,
    val installedAnchor: ReleaseCandidate?,
    val installedIsPreRelease: Boolean,
    val matchedTarget: SelectedAssetMatch?,
    val deviceVersionResolution: DeviceVersionResolution = DeviceVersionResolution.UseStored,
    val isForcedSelection: Boolean = false,
)

data class LocalProbeRequest(
    val targetRelease: ReleaseCandidate,
    val targetAsset: AssetCandidate,
    val searchReleases: List<ReleaseCandidate>,
)

data class LocalProbeResult(
    val localDigest: String? = null,
    val localSize: Long? = null,
    val isSplitApk: Boolean = false,
    val claimedRelease: ReleaseCandidate? = null,
    val claimedAsset: AssetCandidate? = null,
    val claimedVariant: String? = null,
    val bytesProvenDifferent: Boolean = false,
    val driftedDuringProbe: Boolean = false,
    val observedInstalledAt: Long? = null,
)

data class ClaimedInstall(
    val release: ReleaseCandidate,
    val asset: AssetCandidate,
    val localDigest: String?,
    val claimedVariant: String?,
    val boundAt: Long?,
)

sealed interface ArbiterDecision {
    data class NeedsLocalProbe(
        val request: LocalProbeRequest,
    ) : ArbiterDecision

    data class Final(
        val result: UpdateCheckResult,
        val matchedTarget: SelectedAssetMatch?,
        val skipBecameStale: Boolean = false,
        val claimedInstall: ClaimedInstall? = null,
        val adoptMatchedTag: Boolean = false,
        val localOnlyDigest: String? = null,
        val localOnlyInstalledAt: Long? = null,
        val backfilledInstalledPublishedAt: String? = null,
        val adoptedInstalledTag: String? = null,
    ) : ArbiterDecision
}

interface AssetPlatformMatcher {
    fun isInstallable(assetName: String): Boolean

    fun choosePrimary(candidates: List<AssetCandidate>): AssetCandidate?
}

data class RepoObservationTarget(
    val sourceHost: String? = null,
    val owner: String,
    val repo: String,
    val allowAnonGithubDirect: Boolean = false,
    val directGithubOnly: Boolean = false,
)

data class ObservationFetchOptions(
    val demand: TaskDemand = TaskDemand.NormalProgress,
    val userInitiated: Boolean = false,
    val residency: RequestResidency = RequestResidency.BackgroundResident,
    val bypassCache: Boolean = false,
    val onWait: ((TaskWaitReason) -> Unit)? = null,
    val onGranted: (() -> Unit)? = null,
    val beforeNetwork: (suspend () -> Boolean)? = null,
)

sealed interface ObservationFetchOutcome {
    data class Success(
        val batch: ObservationBatch,
    ) : ObservationFetchOutcome

    data object Skipped : ObservationFetchOutcome

    data class Failed(
        val failure: TaskFailure,
    ) : ObservationFetchOutcome
}

interface ReleaseObservationPort {
    suspend fun fetchWindow(
        target: RepoObservationTarget,
        options: ObservationFetchOptions = ObservationFetchOptions(),
    ): ObservationFetchOutcome

    fun admitMemoryReleases(
        releases: List<GithubRelease>,
        sourceProfile: SourceContractProfile,
        observedAtMonotonicMs: Long = 0L,
    ): ObservationBatch?
}

fun GithubRelease.toRawReleaseEntry(): RawReleaseEntry =
    RawReleaseEntry(
        id = id.takeIf { it > 0L },
        tagName = tagName,
        name = name,
        author = author,
        publishedAt = publishedAt.takeIf { it.isNotBlank() },
        createdAt = null,
        description = description,
        isPrerelease = isPrerelease,
        isDraft = false,
        assets = assets.map { it.toRawAssetEntry() },
        tarballUrl = tarballUrl,
        zipballUrl = zipballUrl,
        htmlUrl = htmlUrl,
    )

fun GithubAsset.toRawAssetEntry(): RawAssetEntry =
    RawAssetEntry(
        id = id.takeIf { it > 0L },
        name = name,
        contentType = contentType,
        downloadUrl = downloadUrl,
        downloadSize = size.takeIf { it > 0L },
        downloadDigest = digest,
        createdAt = createdAt,
        updatedAt = updatedAt,
        uploader = uploader,
        downloadCount = downloadCount,
    )

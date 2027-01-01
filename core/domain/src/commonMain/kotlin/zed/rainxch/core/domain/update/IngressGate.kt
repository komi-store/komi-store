package zed.rainxch.core.domain.update

import zed.rainxch.core.domain.model.installation.ArtifactDigest
import zed.rainxch.core.domain.utils.VersionMath

object IngressGate {
    fun admit(raw: RawWindowInput): ObservationBatch? {
        if (raw.batchId.isBlank() || raw.observedAtMonotonicMs < 0L) {
            return null
        }
        val activeReleases = raw.rawReleases.filterNot { it.isDraft }
        val profile = raw.sourceProfile
        val hasLevelAViolation = activeReleases.any { entry -> violatesLevelA(entry, profile) }
        return if (hasLevelAViolation) {
            null
        } else {
            admitValidReleases(raw, activeReleases)
        }
    }

    private fun violatesLevelA(
        entry: RawReleaseEntry,
        profile: SourceContractProfile,
    ): Boolean {
        val missingTag = entry.tagName.isBlank()
        val missingOfficialId = profile.requiresPositiveIds && (entry.id == null || entry.id <= 0L)
        return missingTag || missingOfficialId
    }

    private fun admitValidReleases(
        raw: RawWindowInput,
        activeReleases: List<RawReleaseEntry>,
    ): ObservationBatch {
        var droppedAssets = 0
        val candidates =
            activeReleases.map { entry ->
                val admitted = admitRelease(entry, raw.sourceProfile)
                droppedAssets += admitted.second
                admitted.first
            }
        return ObservationBatch(
            batchId = raw.batchId,
            observedAtMonotonicMs = raw.observedAtMonotonicMs,
            sourceProfile = raw.sourceProfile,
            releases = candidates,
            droppedAssetCount = droppedAssets,
        )
    }

    private fun admitRelease(
        entry: RawReleaseEntry,
        profile: SourceContractProfile,
    ): Pair<ReleaseCandidate, Int> {
        var dropped = 0
        val validAssets =
            entry.assets.mapNotNull { asset ->
                val normalized = admitAsset(asset, profile)
                if (normalized == null) dropped += 1
                normalized
            }
        val effectivePublishedAt =
            VersionMath.publishedAtOrNull(entry.publishedAt)
                ?: VersionMath.publishedAtOrNull(entry.createdAt)
        val effectiveEpochMs =
            effectivePublishedAt?.let { VersionMath.parsePublishedAtToInstant(it)?.toEpochMilliseconds() }
        val trimmedTag = entry.tagName.trim()
        val release =
            ReleaseCandidate(
                id = entry.id?.takeIf { it > 0L },
                tagName = trimmedTag,
                name = entry.name,
                author = entry.author,
                description = entry.description,
                isPrerelease = entry.isPrerelease,
                isEffectivelyPreRelease = entry.isPrerelease || VersionMath.isPreReleaseTag(trimmedTag),
                effectivePublishedAt = effectivePublishedAt,
                effectivePublishedAtEpochMs = effectiveEpochMs,
                assets = validAssets,
                tarballUrl = entry.tarballUrl,
                zipballUrl = entry.zipballUrl,
                htmlUrl = entry.htmlUrl,
            )
        return release to dropped
    }

    private fun admitAsset(
        asset: RawAssetEntry,
        profile: SourceContractProfile,
    ): AssetCandidate? {
        val name = asset.name.trim()
        val url = asset.downloadUrl.trim()
        val invalidIdentity = name.isEmpty() || (profile.requiresPositiveIds && (asset.id == null || asset.id <= 0L))
        val invalidPayload = !isValidDownloadUrl(url) || (asset.downloadSize != null && asset.downloadSize <= 0L)
        return if (invalidIdentity || invalidPayload) {
            null
        } else {
            buildAdmittedAsset(asset, name, url)
        }
    }

    private fun buildAdmittedAsset(
        asset: RawAssetEntry,
        name: String,
        url: String,
    ): AssetCandidate {
        val downloadDigest = ArtifactDigest.canonical(asset.downloadDigest)
        val downloadSize = asset.downloadSize?.takeIf { it > 0L }
        val artifactDigest =
            if (asset.hasPostProcessing) {
                ArtifactDigest.canonical(asset.internalArtifactDigest)
            } else {
                downloadDigest
            }
        val artifactSize =
            if (asset.hasPostProcessing) {
                asset.internalArtifactSize?.takeIf { it > 0L }
            } else {
                downloadSize
            }
        val updatedAt = VersionMath.publishedAtOrNull(asset.updatedAt)
        val createdAt = VersionMath.publishedAtOrNull(asset.createdAt)
        val effectiveUpdatedAt = updatedAt ?: createdAt
        val effectiveUpdatedAtEpochMs =
            effectiveUpdatedAt?.let { VersionMath.parsePublishedAtToInstant(it)?.toEpochMilliseconds() }
        return AssetCandidate(
            id = asset.id?.takeIf { it > 0L },
            name = name,
            contentType = asset.contentType,
            downloadUrl = url,
            downloadSize = downloadSize,
            downloadDigest = downloadDigest,
            artifactSize = artifactSize,
            artifactDigest = artifactDigest,
            createdAt = createdAt,
            updatedAt = updatedAt,
            effectiveUpdatedAt = effectiveUpdatedAt,
            effectiveUpdatedAtEpochMs = effectiveUpdatedAtEpochMs,
            uploader = asset.uploader,
            downloadCount = asset.downloadCount,
            versionCode = asset.versionCode?.takeIf { it > 0L },
            signingFingerprint = asset.signingFingerprint?.trim()?.takeIf { it.isNotEmpty() },
        )
    }

    private fun isValidDownloadUrl(url: String): Boolean {
        val hasScheme = url.startsWith("https://", ignoreCase = true) || url.startsWith("http://", ignoreCase = true)
        return hasScheme && url.none { it.isWhitespace() }
    }
}

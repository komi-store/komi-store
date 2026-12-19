package zed.rainxch.core.domain.update

import zed.rainxch.core.domain.model.installation.ArtifactDigest
import zed.rainxch.core.domain.model.update.EvidenceField
import zed.rainxch.core.domain.model.update.EvidenceGap
import zed.rainxch.core.domain.utils.VersionMath

// Only missing evidence that makes the comparison itself impossible belongs here. Optional
// provenance fields (size, ids, names) are not sufficient reason to call a normal version
// comparison unknown.
object UpdateEvidenceAssessment {
    fun gaps(evidence: UpdateVerdict.Evidence): List<EvidenceGap> {
        if (evidence.matched.tag.isBlank()) {
            return listOf(EvidenceGap(EvidenceField.VERSION))
        }

        val timestampMissing = timestampMissing(evidence)
        return buildList {
            if (installedVersionMissing(evidence.installed)) {
                add(EvidenceGap(EvidenceField.INSTALLED_VERSION))
            }
            if (timestampMissing) {
                add(EvidenceGap(EvidenceField.RELEASE_TIMESTAMP))
            }
            if (artifactEvidenceMissing(evidence, timestampMissing)) {
                add(EvidenceGap(EvidenceField.ARTIFACT_DIGEST))
            }
        }.distinct()
    }

    private fun installedVersionMissing(installed: UpdateVerdict.InstalledRelease): Boolean =
        installed.tag.isNullOrBlank() &&
            installed.versionCode <= 0L &&
            installed.versionName.isNullOrBlank()

    private fun timestampMissing(evidence: UpdateVerdict.Evidence): Boolean {
        if (digestComparisonAvailable(evidence)) return false
        val matched = evidence.matched
        val installed = evidence.installed
        val tracked =
            VersionMath.isTimestampTrackedTag(matched.tag) ||
                VersionMath.isTimestampTrackedTag(installed.tag)
        val matchedTimestampMissing = tracked && matched.publishedAt.isNullOrBlank()
        // A rolling tag orders builds by the matched publish time; a plain tag that neither
        // scheme nor numeric comparison can order has nothing else to stand on.
        val installedTimestampMissing =
            !tracked &&
                installedTimestampRequired(evidence) &&
                (evidence.bound?.releasePublishedAt ?: installed.publishedAt).isNullOrBlank()
        return matchedTimestampMissing || installedTimestampMissing
    }

    private fun installedTimestampRequired(evidence: UpdateVerdict.Evidence): Boolean {
        val matched = evidence.matched
        val installed = evidence.installed
        val comparedByVersion =
            VersionMath.isExactSameVersion(matched.tag, installed.tag) ||
                (
                    VersionMath.detectScheme(matched.tag) != VersionMath.Scheme.Unknown &&
                        VersionMath.versionsReconcilable(installed.tag, matched.tag)
                )
        return !matched.publishedAt.isNullOrBlank() && !comparedByVersion
    }

    private fun digestComparisonAvailable(evidence: UpdateVerdict.Evidence): Boolean =
        evidence.unboundBytesDiffer ||
            evidence.bound?.bytesProvenDifferent == true ||
            (
                ArtifactDigest.normalize(evidence.matched.assetDigest) != null &&
                    (
                        ArtifactDigest.normalize(evidence.bound?.assetDigest) != null ||
                            ArtifactDigest.normalize(evidence.selfAttestedDigest) != null ||
                            ArtifactDigest.normalize(evidence.stored.latestAssetDigest) != null
                    )
            )

    private fun artifactEvidenceMissing(
        evidence: UpdateVerdict.Evidence,
        timestampMissing: Boolean,
    ): Boolean =
        !timestampMissing &&
            VersionMath.detectScheme(evidence.matched.tag) == VersionMath.Scheme.Unknown &&
            !hasTimestampEvidence(evidence) &&
            !hasArtifactEvidence(evidence)

    private fun hasTimestampEvidence(evidence: UpdateVerdict.Evidence): Boolean =
        !evidence.matched.publishedAt.isNullOrBlank() ||
            !evidence.stored.publishedAt.isNullOrBlank() ||
            !evidence.bound?.releasePublishedAt.isNullOrBlank()

    private fun hasArtifactEvidence(evidence: UpdateVerdict.Evidence): Boolean =
        ArtifactDigest.normalize(evidence.matched.assetDigest) != null ||
            evidence.matched.assetId != null ||
            ArtifactDigest.normalize(evidence.stored.latestAssetDigest) != null ||
            evidence.stored.latestAssetId != null ||
            ArtifactDigest.normalize(evidence.bound?.assetDigest) != null ||
            evidence.bound?.assetId != null ||
            evidence.unboundBytesDiffer ||
            evidence.bound?.bytesProvenDifferent == true
}

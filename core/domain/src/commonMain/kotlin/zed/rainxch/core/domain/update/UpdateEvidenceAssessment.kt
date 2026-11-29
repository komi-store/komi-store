package zed.rainxch.core.domain.update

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

    private fun installedVersionMissing(installed: UpdateVerdict.Installed): Boolean =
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
        return tracked && matched.publishedAt.isNullOrBlank()
    }

    private fun digestComparisonAvailable(evidence: UpdateVerdict.Evidence): Boolean =
        evidence.matched.assetDigest != null &&
            (
                evidence.bound?.assetDigest != null ||
                    evidence.selfAttestedDigest != null ||
                    evidence.stored.latestAssetDigest != null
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
        evidence.matched.assetDigest != null ||
            evidence.matched.assetId != null ||
            evidence.stored.latestAssetDigest != null ||
            evidence.stored.latestAssetId != null ||
            evidence.bound?.assetDigest != null ||
            evidence.bound?.assetId != null
}

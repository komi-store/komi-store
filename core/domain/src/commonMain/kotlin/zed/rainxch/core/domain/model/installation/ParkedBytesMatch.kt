package zed.rainxch.core.domain.model.installation

// The decision behind ParkedInstallSettler and self-update settlement: pure so the matching rules
// can be shared across domain, data and androidApp. A missing installed hash is always "not proven".
fun parkedBytesMatch(
    installedHash: String?,
    parkedDigest: String?,
    parkedFileHash: String?,
    releaseDigest: String?,
): Boolean {
    if (ArtifactDigest.normalize(installedHash) == null) return false
    return when {
        ArtifactDigest.normalize(parkedDigest) != null -> ArtifactDigest.matches(parkedDigest, installedHash)
        ArtifactDigest.matches(parkedFileHash, installedHash) -> true
        ArtifactDigest.normalize(releaseDigest) != null -> ArtifactDigest.matches(releaseDigest, installedHash)
        else -> false
    }
}

fun normalizeDigest(raw: String): String = ArtifactDigest.normalize(raw).orEmpty()

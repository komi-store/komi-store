package zed.rainxch.core.domain.model.installation

// The decision behind ParkedInstallSettler and self-update settlement: pure so the matching rules
// can be shared across domain, data and androidApp. A missing installed hash is always "not proven".
fun parkedBytesMatch(
    installedHash: String?,
    parkedDigest: String?,
    parkedFileHash: String?,
    releaseDigest: String?,
): Boolean {
    if (installedHash == null) return false
    val installed = normalizeDigest(installedHash)
    return when {
        parkedDigest != null -> normalizeDigest(parkedDigest) == installed
        parkedFileHash != null && normalizeDigest(parkedFileHash) == installed -> true
        releaseDigest != null -> normalizeDigest(releaseDigest) == installed
        else -> false
    }
}

fun normalizeDigest(raw: String): String = raw.substringAfter(':', raw).trim().lowercase()

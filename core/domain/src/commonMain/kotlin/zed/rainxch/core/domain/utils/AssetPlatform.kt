package zed.rainxch.core.domain.utils

import zed.rainxch.core.domain.model.repository.DiscoveryPlatform

private val alpineApkSignature =
    Regex(
        "(^|[^a-z0-9])(" +
            "linux|amd64|386|" +
            "armhf|armel|armv7l|armv6l|arm32|" +
            "riscv64|riscv|s390x|ppc64le|ppc64|powerpc|mips64|mips|loong64|loongarch|sparc64|sparc" +
            ")([^a-z0-9]|$)",
    )

fun isAndroidApk(assetName: String): Boolean {
    val lower = assetName.lowercase()
    if (!lower.endsWith(".apk")) return false
    return !alpineApkSignature.containsMatchIn(lower)
}

private val archiveExtensions =
    listOf(
        ".zip",
        ".zipx",
        ".7z",
        ".rar",
        ".tar",
        ".tar.gz",
        ".tgz",
        ".tar.xz",
        ".txz",
        ".tar.bz2",
        ".tbz2",
        ".tbz",
        ".tar.zst",
        ".tzst",
        ".xz",
        ".gz",
        ".bz2",
        ".zst",
    )

fun isArchiveAsset(assetName: String, downloadUrl: String? = null): Boolean {
    val name =
        assetName
            .substringBefore('?')
            .substringBefore('#')
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .lowercase()

    if (archiveExtensions.any(name::endsWith)) return true

    val urlName =
        downloadUrl
            ?.substringBefore('?')
            ?.substringBefore('#')
            ?.substringAfterLast('/')
            ?.substringAfterLast('\\')
            ?.lowercase()
            .orEmpty()

    return archiveExtensions.any(urlName::endsWith)
}

fun assetPlatformOf(assetName: String): DiscoveryPlatform? {
    val lower = assetName.lowercase()
    return when {
        lower.endsWith(".apk") -> {
            if (isAndroidApk(assetName)) DiscoveryPlatform.Android else DiscoveryPlatform.Linux
        }

        lower.endsWith(".ipa") -> {
            DiscoveryPlatform.Ios
        }

        lower.endsWith(".exe") || lower.endsWith(".msi") -> {
            DiscoveryPlatform.Windows
        }

        lower.endsWith(".dmg") || lower.endsWith(".pkg") -> {
            DiscoveryPlatform.Macos
        }

        lower.endsWith(".deb") ||
            lower.endsWith(".rpm") ||
            lower.endsWith(".appimage") ||
            lower.endsWith(".pkg.tar.zst") ||
            lower.endsWith(".snap") ||
            lower.endsWith(".flatpakref") -> {
            DiscoveryPlatform.Linux
        }

        else -> {
            null
        }
    }
}

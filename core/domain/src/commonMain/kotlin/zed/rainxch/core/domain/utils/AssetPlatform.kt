package zed.rainxch.core.domain.utils

import zed.rainxch.core.domain.model.repository.DiscoveryPlatform

private val alpineApkSignature =
    Regex(
        "(^|[^a-z0-9])(" +
            "alpine3\\.\\d+|alpine[-_](?:3\\.\\d+[-_])?(?:aarch64|x86_64|armv7)|" +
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

val windowsInstallerExtensions = listOf(".msi", ".exe", ".msixbundle", ".msix")

fun isWindowsInstaller(assetName: String): Boolean = windowsInstallerExtensions.any { assetName.endsWith(it, ignoreCase = true) }

fun isLinuxInstaller(assetName: String): Boolean {
    val name = assetName.lowercase()
    return name.endsWith(".deb") ||
        name.endsWith(".appimage") ||
        name.endsWith(".pkg.tar.zst") ||
        (name.endsWith(".rpm") && !name.endsWith(".src.rpm") && !name.endsWith(".nosrc.rpm"))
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

        isWindowsInstaller(lower) -> {
            DiscoveryPlatform.Windows
        }

        lower.endsWith(".dmg") || lower.endsWith(".pkg") -> {
            DiscoveryPlatform.Macos
        }

        isLinuxInstaller(lower) ||
            lower.endsWith(".snap") ||
            lower.endsWith(".flatpakref") -> {
            DiscoveryPlatform.Linux
        }

        else -> {
            null
        }
    }
}

private val archiveExtensions =
    listOf(
        ".zip",
        ".zipx",
        ".7z",
        ".rar",
        ".tar",
        ".tgz",
        ".txz",
        ".tbz",
        ".tbz2",
        ".tzst",
        ".gz",
        ".xz",
        ".bz2",
        ".zst",
    )

fun isArchiveAsset(assetName: String): Boolean {
    val lower = assetName.lowercase()
    return assetPlatformOf(assetName) == null && archiveExtensions.any { lower.endsWith(it) }
}

package zed.rainxch.details.presentation.utils

import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.model.account.github.GithubRelease
import zed.rainxch.core.domain.model.account.github.isEffectivelyPreRelease
import zed.rainxch.core.domain.utils.AssetOwnership
import zed.rainxch.core.presentation.utils.daysSinceIso
import zed.rainxch.details.domain.model.WindowsZip

private const val STALE_INSTALLER_DAYS = 365

private val windowsName =
    Regex("(^|[^a-z0-9])(windows|win|win32|win64|win-?x64|win-?x86|win-?arm64|windows64|windows32)([^a-z0-9]|$)")
private val otherSystemName =
    Regex("(linux|darwin|macos|osx|mac[^a-z]|android|freebsd|openbsd|netbsd|ios[^a-z]|appimage)")
private val supportFileName =
    Regex("(^|[^a-z0-9])(src|sources?|symbols?|pdb|debug|checksums?)([^a-z0-9]|$)")

// Same name rules as the server, which opens these files in this order.
internal fun likelyWindowsZips(assets: List<GithubAsset>): List<GithubAsset> {
    val zips =
        assets.filter { asset ->
            val name = asset.name.lowercase()
            name.endsWith(".zip") && !supportFileName.containsMatchIn(name)
        }
    return zips
        .filter { windowsName.containsMatchIn(it.name.lowercase()) }
        .ifEmpty { zips.filterNot { otherSystemName.containsMatchIn(it.name.lowercase()) } }
}

// The server names the files of one release. Other releases get the ZIPs of the same family.
internal fun windowsZipsIn(
    release: GithubRelease,
    confirmed: WindowsZip,
): List<GithubAsset> {
    if (release.tagName == confirmed.tag) return release.assets.filter { it.name in confirmed.fileNames }
    return likelyWindowsZips(release.assets).filter { asset ->
        confirmed.fileNames.any { AssetOwnership.isSameApp(asset.name, it, release.tagName, confirmed.tag) }
    }
}

// As on the server: an installer a year older than the newest stable release counts as dropped.
internal fun hasCurrentInstaller(
    releases: List<GithubRelease>,
    isInstallable: (String) -> Boolean,
): Boolean {
    val newestAge = daysSinceIso(releases.firstOrNull { !it.isEffectivelyPreRelease() }?.publishedAt)
    return releases.any { release ->
        val age = daysSinceIso(release.publishedAt)
        val isCurrent = age == null || newestAge == null || age - newestAge <= STALE_INSTALLER_DAYS
        isCurrent && release.assets.any { isInstallable(it.name) }
    }
}

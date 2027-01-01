package zed.rainxch.details.presentation.utils

import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.model.account.github.GithubRelease
import zed.rainxch.core.domain.utils.AssetOwnership
import zed.rainxch.core.domain.utils.AssetVariant
import zed.rainxch.core.domain.utils.isWindowsInstaller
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

// The server opens at most three files of one release. The rest of their family holds the same program,
// except another edition in that release, such as "App-Pro.zip" next to "App.zip".
internal fun windowsZipsIn(
    release: GithubRelease,
    confirmed: WindowsZip,
): List<GithubAsset> {
    val likely = likelyWindowsZips(release.assets)
    return release.assets.filter { asset ->
        val isOpenedRelease = release.tagName == confirmed.tag
        val isSameFamily =
            asset in likely &&
                confirmed.fileNames.any { name ->
                    AssetOwnership.isSameApp(asset.name, name, release.tagName, confirmed.tag) &&
                        (!isOpenedRelease || AssetVariant.isSameEdition(asset.name, name))
                }
        isSameFamily || (isOpenedRelease && asset.name in confirmed.fileNames)
    }
}

// Windows refuses a self-signed MSIX, so the server leaves it out of the files it names.
internal fun List<GithubAsset>.withoutRefusedMsix(confirmed: WindowsZip?): List<GithubAsset> =
    if (confirmed == null || confirmed.fileNames.any(::isMsix)) this else filterNot { isMsix(it.name) }

private fun isMsix(assetName: String): Boolean =
    assetName.endsWith(".msix", ignoreCase = true) || assetName.endsWith(".msixbundle", ignoreCase = true)

// As on the server: only stable releases count, and an installer a year older than the newest one counts as dropped.
internal fun hasCurrentInstaller(releases: List<GithubRelease>): Boolean {
    val stable = releases.filterNot { it.isPrerelease }
    val newestAge = daysSinceIso(stable.firstOrNull()?.publishedAt)
    return stable.any { release ->
        val age = daysSinceIso(release.publishedAt)
        val isCurrent = age == null || newestAge == null || age - newestAge <= STALE_INSTALLER_DAYS
        isCurrent && release.assets.any { isWindowsInstaller(it.name) && !isMsix(it.name) }
    }
}

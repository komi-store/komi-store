package zed.rainxch.core.domain.utils

import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.model.account.github.GithubRelease
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.installation.hasActualUpdate
import zed.rainxch.core.domain.model.installation.isReallyInstalled

object AssetOwnership {
    // Each tag is the release its name came from; with it the comparison also holds when the
    // version is written in a way the name patterns don't recognise.
    fun isSameApp(
        assetName: String,
        otherAssetName: String,
        assetTag: String? = null,
        otherTag: String? = null,
    ): Boolean {
        val stems = stemsOf(assetName, assetTag)
        return stemsOf(otherAssetName, otherTag).any { it in stems }
    }

    private fun stemsOf(
        assetName: String,
        releaseTag: String?,
    ): Set<String> =
        setOfNotNull(
            AssetVariant.extractBaseStem(assetName).takeIf { it.isNotEmpty() },
            AssetVariant.tagStem(assetName, releaseTag),
        )

    fun narrowToApp(
        assets: List<GithubAsset>,
        anchorAssetName: String?,
        releaseTag: String? = null,
        anchorTag: String? = null,
    ): List<GithubAsset> {
        if (anchorAssetName == null) return assets
        return assets.filter { isSameApp(it.name, anchorAssetName, releaseTag, anchorTag) }.ifEmpty { assets }
    }

    enum class VariantStatus {
        INSTALLED,
        UPDATE,
        OTHER_VERSION,
    }

    fun variantStatus(
        assetName: String,
        releaseTag: String?,
        apps: List<InstalledApp>,
    ): VariantStatus? {
        val app = installedVariantOf(assetName, releaseTag, apps) ?: return null
        val isActiveUpdateTarget =
            app.hasActualUpdate() &&
                (
                    VersionMath.isExactSameVersion(app.latestVersion, releaseTag) ||
                        VersionMath.isSameVersion(app.latestVersion, releaseTag)
                )
        return when {
            isActiveUpdateTarget -> VariantStatus.UPDATE

            VersionMath.isExactSameVersion(app.installedVersion, releaseTag) ||
                VersionMath.isSameVersion(app.installedVersion, releaseTag) -> VariantStatus.INSTALLED

            VersionMath.isVersionNewer(releaseTag, app.installedVersion) -> VariantStatus.UPDATE

            else -> VariantStatus.OTHER_VERSION
        }
    }

    private fun installedVariantOf(
        assetName: String,
        releaseTag: String?,
        apps: List<InstalledApp>,
    ): InstalledApp? {
        val globs = AssetVariant.familyGlobs(assetName, releaseTag)
        return apps.firstOrNull { app ->
            if (app.isPendingInstall) return@firstOrNull false
            if (globs.isEmpty()) {
                app.installedAssetName == assetName
            } else {
                app.installedGlobs().any { it in globs }
            }
        }
    }

    private fun InstalledApp.installedGlobs(): Set<String> =
        ownAssetName
            ?.let { AssetVariant.familyGlobs(it, ownTag) }
            ?.takeIf { it.isNotEmpty() }
            ?: setOfNotNull(assetGlobPattern)

    // Before its first install nothing but the waiting file tells which app of the repository a row is.
    private val InstalledApp.ownAssetName: String?
        get() = if (isReallyInstalled()) installedAssetName else pendingInstallAssetName

    private val InstalledApp.ownTag: String?
        get() = if (isReallyInstalled()) installedVersion else pendingInstallVersion

    fun ownerOf(
        assetName: String,
        apps: List<InstalledApp>,
        releaseAssets: List<GithubAsset>,
        releaseHistory: List<GithubRelease>,
        releaseTag: String? = null,
    ): InstalledApp? {
        if (apps.isEmpty()) return null

        val byFilter =
            apps.filter { app ->
                AssetFilter.parse(app.assetFilterRegex)?.getOrNull()?.matches(assetName) == true
            }
        if (byFilter.isNotEmpty()) return byFilter.closestVersionLine(assetName)

        val candidates = apps.filter { canOwn(it, assetName) }

        val globs = AssetVariant.familyGlobs(assetName, releaseTag)
        if (globs.isNotEmpty()) {
            val byGlob = candidates.filter { app -> app.installedGlobs().any { it in globs } }
            if (byGlob.isNotEmpty()) return byGlob.closestVersionLine(assetName)
        }

        val byStem =
            candidates.filter { app ->
                app.ownAssetName?.let { isSameApp(it, assetName, app.ownTag, releaseTag) } == true
            }
        if (byStem.isNotEmpty()) return byStem.closestVersionLine(assetName)

        val missing =
            apps.filter { app ->
                canOwn(app, assetName) &&
                    app.ownAssetName?.let { own ->
                        releaseAssets.none { isSameApp(it.name, own, releaseTag, app.ownTag) }
                    } != false
            }
        val renamed = missing.singleOrNull() ?: return null
        val renamedFrom = renamed.ownAssetName ?: return renamed.takeIf { apps.size == 1 }
        return renamed.takeIf { isRename(renamedFrom, assetName, releaseHistory) }
    }

    // Newest first. A rename never goes back: every release with the new name is newer than
    // every release with the old one. Apps released side by side (K-9 / Thunderbird) interleave.
    // Compares by name alone: a renamed app's new name is checked against the old one's
    // history, and release-aware matching would join names a rename deliberately split.
    private fun isRename(
        fromAssetName: String,
        toAssetName: String,
        releaseHistory: List<GithubRelease>,
    ): Boolean {
        val newestWithOld =
            releaseHistory.indexOfFirst { release ->
                release.assets.any { isSameApp(it.name, fromAssetName) }
            }
        if (newestWithOld < 0) return true
        val oldestWithNew =
            releaseHistory.indexOfLast { release ->
                release.assets.any { isSameApp(it.name, toAssetName) }
            }
        if (oldestWithNew > newestWithOld) return false
        if (oldestWithNew < 0) return true
        // A monorepo's brand-new app also starts after the installed one's last release;
        // its tags (locker-v1.0.0 vs auth-v4.4.25) still say it is another app.
        return ReleaseLines.of(releaseHistory[oldestWithNew].tagName) ==
            ReleaseLines.of(releaseHistory[newestWithOld].tagName)
    }

    // A package that names its major version (org.godotengine.editor.v4) can't be updated by
    // another major's APK; that APK is a different app installed side by side.
    fun canOwn(
        app: InstalledApp,
        assetName: String,
    ): Boolean {
        val packageMajor =
            app.packageName.split('.').firstNotNullOfOrNull { segment ->
                PACKAGE_MAJOR
                    .matchEntire(segment)
                    ?.groupValues
                    ?.get(1)
                    ?.toIntOrNull()
            } ?: return true
        val assetMajor = AssetVariant.versionMajor(assetName) ?: return true
        return packageMajor == assetMajor
    }

    private val PACKAGE_MAJOR = Regex("""v(\d+)""", RegexOption.IGNORE_CASE)

    // Apps named alike except the version (Godot editor.v3 / .v4) tie on glob and stem.
    private fun List<InstalledApp>.closestVersionLine(assetName: String): InstalledApp {
        if (size == 1) return first()
        val major = AssetVariant.versionMajor(assetName) ?: return first()
        return firstOrNull { it.versionLineMajor() == major } ?: first()
    }

    private fun InstalledApp.versionLineMajor(): Int? =
        installedAssetName?.let(AssetVariant::versionMajor)
            ?: AssetVariant.versionMajor(installedVersion)
}

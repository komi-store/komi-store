package zed.rainxch.core.data.services

import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.model.system.SystemArchitecture
import zed.rainxch.core.domain.utils.AssetArchitectureMatcher
import zed.rainxch.core.domain.utils.AssetSelector
import zed.rainxch.core.domain.utils.isAndroidApk

internal class AndroidApkSelector(
    abis: List<String>,
    private val preferTv: Boolean = false,
) {
    private val supported = abis.map { SystemArchitecture.fromString(it) }.filterNot { it == SystemArchitecture.UNKNOWN }
    val preferredArchitecture = supported.firstOrNull() ?: SystemArchitecture.UNKNOWN

    fun isInstallable(name: String): Boolean {
        if (!isAndroidApk(name)) return false
        // A 64-bit Android system may lack the runtime for 32-bit apps of the same CPU family.
        return when (val match = AssetArchitectureMatcher.matchArchitecture(name)) {
            AssetArchitectureMatcher.Match.Universal -> true
            AssetArchitectureMatcher.Match.Foreign -> false
            is AssetArchitectureMatcher.Match.Known -> supported.isEmpty() || match.arch in supported
        }
    }

    fun choose(assets: List<GithubAsset>): GithubAsset? =
        AssetSelector.choose(
            assets = assets.filter { isInstallable(it.name) },
            deviceArch = preferredArchitecture,
            extensionPriority = listOf(".apk"),
            preferTv = preferTv,
        )
}

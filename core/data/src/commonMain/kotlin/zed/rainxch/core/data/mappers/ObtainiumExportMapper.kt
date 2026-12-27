package zed.rainxch.core.data.mappers

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.transfer.ObtainiumApp

private const val KOMI_PACKAGE_NAME = "zed.rainxch.githubstore"
private const val KOMI_REPO_URL = "https://github.com/komi-store/komi-store"

private val QUOTED_REGEX_SEGMENT = Regex("""\\Q(.*?)(?:\\E|$)""")
private val REGEX_META_CHARACTER = Regex("""[\\.+*?()|\[\]\{\}^$]""")

fun InstalledApp.toObtainiumApp(): ObtainiumApp {
    val additional =
        buildJsonObject {
            val filter = assetFilterRegex
            if (!filter.isNullOrBlank()) {
                put("apkFilterRegEx", JsonPrimitive(filter.toPortableRegex()))
                put("invertAPKFilter", JsonPrimitive(false))
            }
            put("includePrereleases", JsonPrimitive(includePreReleases))
            put("fallbackToOlderReleases", JsonPrimitive(fallbackToOlderReleases))
            put("trackOnly", JsonPrimitive(false))
            put("dontSortReleasesList", JsonPrimitive(false))
        }

    // Rows tracked before the rename still carry the old GitHub Store repo URL.
    val isKomiItself = packageName == KOMI_PACKAGE_NAME

    return ObtainiumApp(
        id = packageName,
        url = if (isKomiItself) KOMI_REPO_URL else repoUrl,
        author = if (isKomiItself) "komi-store" else repoOwner,
        name = if (isKomiItself) "komi-store" else repoName,
        installedVersion = installedVersion,
        latestVersion = latestVersion,
        preferredApkIndex = pickedAssetIndex,
        pinned = false,
        categories = emptyList(),
        // Obtainium decodes this field a second time, so it has to be a JSON string.
        additionalSettingsRaw = JsonPrimitive(additional.toString()),
        // Obtainium's Codeberg source serves every Forgejo host when it is named explicitly.
        overrideSource = if (sourceHost == null) "GitHub" else "Codeberg",
    )
}

// Regex.escape emits \Q...\E quoting, which Obtainium's Dart regex engine does not support.
internal fun String.toPortableRegex(): String =
    QUOTED_REGEX_SEGMENT.replace(this) { segment ->
        REGEX_META_CHARACTER.replace(segment.groupValues[1]) { "\\${it.value}" }
    }

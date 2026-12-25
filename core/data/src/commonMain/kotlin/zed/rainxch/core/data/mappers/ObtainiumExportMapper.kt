package zed.rainxch.core.data.mappers

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.transfer.ObtainiumApp

private const val KOMI_PACKAGE_NAME = "zed.rainxch.githubstore"
private const val KOMI_REPO_URL = "https://github.com/komi-store/komi-store"

fun InstalledApp.toObtainiumApp(): ObtainiumApp {
    val additional =
        buildJsonObject {
            if (!assetFilterRegex.isNullOrBlank()) {
                put("apkFilterRegEx", JsonPrimitive(assetFilterRegex.toPortableRegex()))
                put("invertAPKFilter", JsonPrimitive(false))
            }
            put("includePrereleases", JsonPrimitive(includePreReleases))
            put("fallbackToOlderReleases", JsonPrimitive(fallbackToOlderReleases))
            put("trackOnly", JsonPrimitive(false))
            put("dontSortReleasesList", JsonPrimitive(false))
        }

    // Rows tracked before the rename still carry the old GitHub Store repo
    // URL; export the current one so Obtainium does not flag a moved repo.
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
        // Obtainium's export format stores additionalSettings as a
        // JSON-encoded string, not a nested object; upstream Obtainium
        // rejects the object form on import.
        additionalSettingsRaw = JsonPrimitive(additional.toString()),
        overrideSource = obtainiumOverrideSource(),
    )
}

private fun InstalledApp.obtainiumOverrideSource(): String? {
    val host =
        sourceHost?.trim()?.lowercase()?.takeIf { it.isNotBlank() }
            ?: repoUrl
                .substringAfter("://", "")
                .substringBefore('/')
                .lowercase()
                .takeIf { it.isNotBlank() }
    return when (host) {
        null, "github.com", "www.github.com" -> "GitHub"
        "codeberg.org", "www.codeberg.org" -> "Codeberg"
        // Other Forgejo/Gitea hosts: let Obtainium detect the source from
        // the URL instead of forcing the GitHub source onto it.
        else -> null
    }
}

/**
 * Asset filters are built with Kotlin's [Regex.escape], which emits
 * `\Q...\E` literal quoting. Dart/ECMAScript regex (Obtainium) does not
 * support that syntax, so rewrite quoted segments with standard
 * backslash escaping.
 */
internal fun String.toPortableRegex(): String {
    if (!contains("\\Q")) return this
    val out = StringBuilder(length)
    var index = 0
    while (index < length) {
        if (startsWith("\\Q", index)) {
            val end = indexOf("\\E", index + 2)
            val literalEnd = if (end == -1) length else end
            for (i in index + 2 until literalEnd) {
                val c = this[i]
                if (c in REGEX_META_CHARS) out.append('\\')
                out.append(c)
            }
            index = if (end == -1) length else end + 2
        } else {
            out.append(this[index])
            index++
        }
    }
    return out.toString()
}

private const val REGEX_META_CHARS = "\\.+*?()|[]{}^$#&-~"

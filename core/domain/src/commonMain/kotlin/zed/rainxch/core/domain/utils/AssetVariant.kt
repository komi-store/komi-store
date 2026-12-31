package zed.rainxch.core.domain.utils

import zed.rainxch.core.domain.model.account.github.GithubAsset

object AssetVariant {
    private val ARCH_TOKENS =
        setOf(
            "arm64-v8a",
            "arm64",
            "aarch64",
            "armeabi-v7a",
            "armeabi",
            "armv7",
            "armv7a",
            "armv8",
            "x86_64",
            "x86-64",
            "x64",
            "x86",
            "i386",
            "i686",
            "mips",
            "mips64",
            "universal",
            "all",
        )

    private val FLAVOR_TOKENS =
        setOf(
            "fdroid",
            "f-droid",
            "play",
            "playstore",
            "googleplay",
            "gms",
            "nogms",
            "huawei",
            "amazon",
            "samsung",
            "foss",
            "libre",
            "free",
            "pro",
            "premium",
            "full",
            "lite",
            "beta",
            "stable",
            "canary",
            "nightly",
        )

    private val VOCABULARY: Set<String> by lazy { ARCH_TOKENS + FLAVOR_TOKENS }

    private fun canonicalFlavorToken(token: String): String =
        token
            .replace('-', ' ')
            .replace('_', ' ')
            .replace(" ", "")
            .lowercase()

    private fun tokenize(assetName: String): List<String> {
        val withoutExt = assetName.substringBeforeLast('.')
        return withoutExt
            .lowercase()
            .split('-', '_', ' ', '.')
            .filter { it.isNotEmpty() }
    }

    fun extractTokens(assetName: String): Set<String> {
        val tokens = tokenize(assetName)
        if (tokens.isEmpty()) return emptySet()

        val found = mutableSetOf<String>()

        val consumed = BooleanArray(tokens.size)

        for (i in 0 until tokens.size - 2) {
            if (consumed[i] || consumed[i + 1] || consumed[i + 2]) continue
            val candidate = "${tokens[i]}-${tokens[i + 1]}-${tokens[i + 2]}"
            if (candidate in VOCABULARY) {
                found += candidate
                consumed[i] = true
                consumed[i + 1] = true
                consumed[i + 2] = true
            }
        }

        for (i in 0 until tokens.size - 1) {
            if (consumed[i] || consumed[i + 1]) continue
            val dashed = "${tokens[i]}-${tokens[i + 1]}"
            val underscored = "${tokens[i]}_${tokens[i + 1]}"
            val match =
                when {
                    dashed in VOCABULARY -> dashed
                    underscored in VOCABULARY -> underscored
                    else -> null
                }
            if (match != null) {
                found += match
                consumed[i] = true
                consumed[i + 1] = true
            }
        }

        for (i in tokens.indices) {
            if (consumed[i]) continue
            if (tokens[i] in VOCABULARY) {
                found += tokens[i]
                consumed[i] = true
            }
        }

        return found
    }

    fun isSameEdition(
        assetName: String,
        otherName: String,
    ): Boolean = extractTokens(assetName) - ARCH_TOKENS == extractTokens(otherName) - ARCH_TOKENS

    // Only the version or build id may differ, as in a later build of the same file.
    fun isSameVariant(
        assetName: String,
        otherName: String,
        assetTag: String? = null,
        otherTag: String? = null,
    ): Boolean {
        if (assetName.equals(otherName, ignoreCase = true)) return true
        val globs = familyGlobs(assetName, assetTag)
        return familyGlobs(otherName, otherTag).any { it in globs }
    }

    fun extractBaseStem(assetName: String): String {
        val tokens = tokenize(assetName)
        if (tokens.isEmpty()) return ""

        val consumed = BooleanArray(tokens.size)

        for (i in 0 until tokens.size - 2) {
            if (consumed[i] || consumed[i + 1] || consumed[i + 2]) continue
            val candidate = "${tokens[i]}-${tokens[i + 1]}-${tokens[i + 2]}"
            if (candidate in VOCABULARY) {
                consumed[i] = true
                consumed[i + 1] = true
                consumed[i + 2] = true
            }
        }
        for (i in 0 until tokens.size - 1) {
            if (consumed[i] || consumed[i + 1]) continue
            val dashed = "${tokens[i]}-${tokens[i + 1]}"
            val underscored = "${tokens[i]}_${tokens[i + 1]}"
            if (dashed in VOCABULARY || underscored in VOCABULARY) {
                consumed[i] = true
                consumed[i + 1] = true
            }
        }

        val out = StringBuilder()
        for (i in tokens.indices) {
            if (consumed[i]) continue
            val t = tokens[i]
            if (t in VOCABULARY) continue
            if (isVersionLikeToken(t)) continue
            out.append(t)
        }
        return out.toString()
    }

    private fun isVersionLikeToken(token: String): Boolean {
        if (token.isEmpty()) return false
        if (token.all { it.isDigit() }) return true
        if (token.startsWith("v") && token.drop(1).all { it.isDigit() }) return true
        return false
    }

    fun deriveGlob(assetName: String): String? {
        val lower = assetName.lowercase()

        val versionPattern =
            Regex("""v?\d+(?:\.\d+)+|(?<![A-Za-z\d])\d{2,}(?![A-Za-z\d])""")
        if (!versionPattern.containsMatchIn(lower)) return null
        return versionPattern.replace(lower, "*")
    }

    // The version a release tag carries, without the app name some repos put in front
    // (auth-v4.4.25 -> 4.4.25). Null when the tag has no usable number (nightly, v2).
    fun tagVersion(tag: String?): String? {
        if (tag.isNullOrBlank()) return null
        val lower = tag.trim().lowercase()
        val start = TAG_VERSION.find(lower)?.range?.first ?: lower.indexOfFirst { it.isDigit() }
        if (start < 0) return null
        return lower.substring(start).takeIf { it.length >= 2 }
    }

    // The asset name with its own release's version blanked out, together with any build id
    // next to it (a commit hash or build number, before or after). No guessing at how a
    // project writes versions; null when the name doesn't carry the tag's version.
    fun tagGlob(
        assetName: String,
        releaseTag: String?,
    ): String? {
        val version = tagVersion(releaseTag) ?: return null
        val lower = assetName.lowercase()
        val range = releaseVersionRange(lower, version) ?: return null
        return lower.replaceRange(range, "*")
    }

    // Two names are the same file family when either form agrees: today's version pattern,
    // or each name with its own release's version blanked out. Stored globs use either form.
    fun familyGlobs(
        assetName: String,
        releaseTag: String?,
    ): Set<String> = setOfNotNull(deriveGlob(assetName), tagGlob(assetName, releaseTag))

    fun tagStem(
        assetName: String,
        releaseTag: String?,
    ): String? =
        tagGlob(assetName, releaseTag)
            ?.let { extractBaseStem(it.replace('*', '-')) }
            ?.takeIf { it.isNotEmpty() }

    private fun releaseVersionRange(
        lower: String,
        version: String,
    ): IntRange? {
        for (match in versionInName(version).findAll(lower)) {
            val at = match.range.first
            if (!startsCleanly(lower, at)) continue
            var end = match.range.last + 1
            while (true) {
                val next = buildIdAfter(lower, end) ?: break
                end = next
            }
            if (!endsCleanly(lower, end)) continue
            val start = if (hasVersionPrefix(lower, at)) at - 1 else at
            return (buildIdBefore(lower, start) ?: start) until end
        }
        return null
    }

    // Tags and file names often separate the same version differently (THUNDERBIRD_24_0b2
    // ships thunderbird-24.0b2.apk, 4.5.0beta05 ships 4.5.0_beta05), so any separator
    // stands for any other, and one may appear where digits meet letters.
    private fun versionInName(version: String): Regex {
        val pattern = StringBuilder()
        var previous: Char? = null
        for (c in version) {
            when {
                c in BUILD_ID_SEPARATORS -> {
                    pattern.append("[._+-]")
                }

                previous != null && previous !in BUILD_ID_SEPARATORS && previous.isDigit() != c.isDigit() -> {
                    pattern.append("[._-]?").append(Regex.escape(c.toString()))
                }

                else -> {
                    pattern.append(Regex.escape(c.toString()))
                }
            }
            previous = c
        }
        return Regex(pattern.toString())
    }

    private fun startsCleanly(
        lower: String,
        at: Int,
    ): Boolean {
        val before = lower.getOrNull(at - 1) ?: return true
        if (before.isDigit()) return false
        if (before.isLetter()) return hasVersionPrefix(lower, at)
        return !(before == '.' && lower.getOrNull(at - 2)?.isDigit() == true)
    }

    // "v4.4.25": the v is part of the version when it stands alone before it.
    private fun hasVersionPrefix(
        lower: String,
        at: Int,
    ): Boolean = lower.getOrNull(at - 1) == 'v' && lower.getOrNull(at - 2)?.isLetterOrDigit() != true

    private fun endsCleanly(
        lower: String,
        end: Int,
    ): Boolean {
        val after = lower.getOrNull(end) ?: return true
        if (after.isDigit()) return false
        return !((after == '.' || after == '_') && lower.getOrNull(end + 1)?.isDigit() == true)
    }

    // End of a build id that follows the version at `from`, glued or after one separator.
    private fun buildIdAfter(
        lower: String,
        from: Int,
    ): Int? {
        val start = if (lower.getOrNull(from)?.let { it in BUILD_ID_SEPARATORS } == true) from + 1 else from
        var end = start
        while (end < lower.length && lower[end].isLetterOrDigit()) end++
        return end.takeIf { isBuildId(lower.substring(start, end)) }
    }

    // Start of a build id written just before the version, followed by one separator.
    private fun buildIdBefore(
        lower: String,
        versionAt: Int,
    ): Int? {
        if (lower.getOrNull(versionAt - 1)?.let { it in BUILD_ID_SEPARATORS } != true) return null
        val end = versionAt - 1
        var start = end
        while (start > 0 && lower[start - 1].isLetterOrDigit()) start--
        return start.takeIf { isBuildId(lower.substring(start, end)) }
    }

    // A build number (3+ digits) or a short commit hash (6+ hex characters mixing letters and
    // digits). Words such as arm64, v8a, x86 or release never qualify.
    private fun isBuildId(token: String): Boolean =
        (token.length >= 3 && token.all { it.isDigit() }) ||
            (
                token.length >= 6 &&
                    token.all { it.isDigit() || it in 'a'..'f' } &&
                    token.any { it.isDigit() } &&
                    token.any { it.isLetter() }
            )

    private val TAG_VERSION = Regex("""\d+(?:[._]\d+)+""")
    private val BUILD_ID_SEPARATORS = setOf('.', '-', '_', '+')

    fun versionMajor(name: String): Int? =
        VERSION_MAJOR
            .find(name)
            ?.groupValues
            ?.get(1)
            ?.toIntOrNull()

    private val VERSION_MAJOR = Regex("""(?<![A-Za-z\d])v?(\d+)\.\d+""", RegexOption.IGNORE_CASE)

    fun extract(
        assetName: String,
        releaseTag: String? = null,
    ): String? {
        val withoutExt = assetName.substringBeforeLast('.')
        val tagRange = tagVersion(releaseTag)?.let { releaseVersionRange(withoutExt.lowercasePerChar(), it) }
        val tailStart =
            tagRange?.let { it.last + 1 }
                ?: VERSION_SEGMENT.find(withoutExt)?.let { it.range.last + 1 }
                ?: return null
        var tail =
            withoutExt
                .substring(tailStart)
                .trimStart(*LEADING_SEPARATORS)
                .trim()

        while (true) {
            val qmatch = PRE_RELEASE_PREFIX.find(tail) ?: break
            tail =
                tail
                    .substring(qmatch.range.last + 1)
                    .trimStart(*LEADING_SEPARATORS)
                    .trim()
        }
        return tail
    }

    // String.lowercase() can lengthen a name ('İ' becomes two chars), shifting indices into the original.
    private fun String.lowercasePerChar(): String = String(CharArray(length) { this[it].lowercaseChar() })

    private val VERSION_SEGMENT =
        Regex("[-_ ]v?\\d+(?:\\.\\d+)+(?=[-_. ]|$)", RegexOption.IGNORE_CASE)

    private val PRE_RELEASE_PREFIX =
        Regex(
            "^(beta|rc|alpha|dev|nightly|snapshot|pre|preview|m|milestone|pr)[.\\-_]?\\d+(?=[-_. ]|$)",
            RegexOption.IGNORE_CASE,
        )

    private val LEADING_SEPARATORS = charArrayOf('-', '_', ' ', '.')

    fun resolvePreferredAsset(
        assets: List<GithubAsset>,
        pinnedVariant: String?,
        pinnedTokens: Set<String>? = null,
        pinnedGlob: String? = null,
        releaseTag: String? = null,
    ): GithubAsset? {
        if (!pinnedTokens.isNullOrEmpty()) {
            val match =
                assets.firstOrNull { asset ->
                    extractTokens(asset.name) == pinnedTokens
                }
            if (match != null) return match
        }

        if (!pinnedGlob.isNullOrBlank()) {
            val match =
                assets.firstOrNull { asset ->
                    pinnedGlob in familyGlobs(asset.name, releaseTag)
                }
            if (match != null) return match
        }

        val target = pinnedVariant?.trim()?.takeIf { it.isNotBlank() } ?: return null
        return assets.firstOrNull { asset ->
            extract(asset.name)?.equals(target, ignoreCase = true) == true ||
                extract(asset.name, releaseTag)?.equals(target, ignoreCase = true) == true
        }
    }

    fun resolveBySamePosition(
        assets: List<GithubAsset>,
        originalIndex: Int?,
        siblingCountAtPickTime: Int?,
    ): GithubAsset? {
        if (originalIndex == null || siblingCountAtPickTime == null) return null
        if (siblingCountAtPickTime <= 0) return null
        if (assets.size != siblingCountAtPickTime) return null
        return assets.getOrNull(originalIndex)
    }

    fun deriveFromPickedAsset(
        pickedAssetName: String,
        siblingAssetCount: Int,
        releaseTag: String? = null,
    ): String? {
        if (siblingAssetCount <= 1) return null
        val variant = extract(pickedAssetName, releaseTag) ?: return null
        return variant.takeIf { it.isNotEmpty() }
    }

    data class VariantFingerprint(
        val variant: String?,
        val tokens: Set<String>,
        val glob: String?,
    )

    fun fingerprintFromPickedAsset(
        pickedAssetName: String,
        siblingAssetCount: Int,
        releaseTag: String? = null,
    ): VariantFingerprint? {
        if (siblingAssetCount <= 1) return null
        val variant = extract(pickedAssetName, releaseTag)?.takeIf { it.isNotEmpty() }
        val tokens = extractTokens(pickedAssetName)
        val glob = tagGlob(pickedAssetName, releaseTag) ?: deriveGlob(pickedAssetName)

        if (variant == null && tokens.isEmpty() && glob == null) return null
        return VariantFingerprint(variant = variant, tokens = tokens, glob = glob)
    }

    fun serializeTokens(tokens: Set<String>): String? {
        if (tokens.isEmpty()) return null
        return tokens.sorted().joinToString("|")
    }

    fun deserializeTokens(serialized: String?): Set<String> {
        if (serialized.isNullOrBlank()) return emptySet()
        return serialized.split('|').filter { it.isNotBlank() }.toSet()
    }

    fun filterByPackageFlavor(
        assets: List<GithubAsset>,
        trackedPackageName: String,
    ): List<GithubAsset> {
        if (assets.isEmpty()) return assets
        val packageSegments =
            trackedPackageName.lowercase().split('.').filter { it.isNotBlank() }

        val packageFlavorTokens =
            packageSegments
                .filter { it in FLAVOR_TOKENS }
                .map(::canonicalFlavorToken)
                .toSet()

        return if (packageFlavorTokens.isNotEmpty()) {
            val matching =
                assets.filter { asset ->
                    extractTokens(asset.name).any { canonicalFlavorToken(it) in packageFlavorTokens }
                }
            matching.ifEmpty { assets }
        } else {
            val unflavoured =
                assets.filter { asset ->
                    extractTokens(asset.name).none { it in FLAVOR_TOKENS }
                }
            unflavoured.ifEmpty { assets }
        }
    }
}

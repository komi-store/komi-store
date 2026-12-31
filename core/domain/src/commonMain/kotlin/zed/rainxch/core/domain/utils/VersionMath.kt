package zed.rainxch.core.domain.utils

import zed.rainxch.core.domain.model.installation.ArtifactDigest
import zed.rainxch.core.domain.update.VersionCoordinate
import kotlin.time.Instant

object VersionMath {
    fun normalizeVersion(version: String?): String {
        if (version.isNullOrBlank()) return ""
        val cleaned = stripFullPrefix(version)
        val bodyPart = cleaned.substringBefore('+').trim()
        val plusMeta = cleaned.substringAfter('+', "").trim()
        val metaCommitHash = VersionCoordinate.extractCommitHashFromPlusMetadata(plusMeta)

        val calverNormalized = normalizeCalverHyphen(bodyPart)
        val separated = insertHyphenBeforeKnownMarker(calverNormalized)
        val deflavoured = stripBuildVariantSuffix(separated)
        val hasCommitHash =
            metaCommitHash != null || VersionCoordinate.classify(cleaned).commitHash != null
        return when {
            metaCommitHash != null -> "$deflavoured+$metaCommitHash"
            parseSemanticVersion(deflavoured) != null -> deflavoured
            hasCommitHash -> deflavoured
            isMarkerWithOpaqueSuffix(deflavoured) -> deflavoured
            hasHexTailAfterNumericPrefix(deflavoured) -> deflavoured
            else -> DOTTED_DIGIT_PATTERN.find(deflavoured)?.value ?: deflavoured
        }
    }

    private fun stripFullPrefix(version: String): String {
        val trimmed =
            version
                .trim()
                .removePrefix("refs/tags/")
                .trim()

        val wordMatch = VERSION_WORD_PREFIX.find(trimmed)
        val withoutWord = if (wordMatch != null) trimmed.substring(wordMatch.range.last + 1) else trimmed
        return withoutWord.removePrefix("v").removePrefix("V").trim()
    }

    private fun normalizeCalverHyphen(s: String): String {
        val m = CALVER_HYPHEN_PATTERN.matchEntire(s) ?: return s
        val year = m.groupValues[1]
        val month = m.groupValues[2].padStart(2, '0')
        val day = m.groupValues[3].padStart(2, '0')
        val tail = m.groupValues.getOrNull(4).orEmpty()
        val core = "$year.$month.$day"
        return if (tail.isNotEmpty()) "$core-$tail" else core
    }

    private fun stripBuildVariantSuffix(version: String): String {
        val parsed = parseSemanticVersion(version) ?: return version
        val pre = parsed.preRelease ?: return version
        if (!VersionCoordinate.isBuildVariantTail(pre)) return version
        return parsed.numbers.joinToString(".")
    }

    private fun insertHyphenBeforeKnownMarker(s: String): String {
        val match = ADJACENT_ALPHA_PATTERN.find(s) ?: return s
        val letterStart = match.range.first + 1
        val tail = s.substring(letterStart).lowercase()

        val isKnownMarker =
            KNOWN_PRE_RELEASE_PREFIXES.any { prefix ->
                tail.startsWith(prefix) &&
                    tail.getOrNull(prefix.length)?.isLetter() != true
            } || M_DIGIT_TAIL_PATTERN.containsMatchIn(tail)
        if (!isKnownMarker) return s
        return s.substring(0, letterStart) + "-" + s.substring(letterStart)
    }

    fun isVersionNewer(
        candidate: String?,
        current: String?,
    ): Boolean {
        val cmp = compareForOrdering(candidate, current)
        return cmp != null && cmp > 0
    }

    fun isProvenVersionDowngrade(
        installedVersion: String?,
        targetVersion: String?,
        installedPublishedAt: String? = null,
        targetPublishedAt: String? = null,
    ): Boolean {
        val comparable =
            !installedVersion.isNullOrBlank() &&
                !targetVersion.isNullOrBlank() &&
                !isExactSameVersion(installedVersion, targetVersion) &&
                !isSameVersion(installedVersion, targetVersion)
        if (!comparable) return false
        val instCoord = VersionCoordinate.classify(installedVersion)
        val targetCoord = VersionCoordinate.classify(targetVersion)
        val coreCmp = VersionCoordinate.compareCore(targetCoord, instCoord)
        val timelineDowngrade = isPublishedAtAfter(installedPublishedAt, targetPublishedAt)
        return when {
            coreCmp == null -> {
                timelineDowngrade
            }

            coreCmp < 0 -> {
                true
            }

            coreCmp > 0 -> {
                false
            }

            else -> {
                val instIsPre = VersionCoordinate.isPreRelease(instCoord)
                val targetIsPre = VersionCoordinate.isPreRelease(targetCoord)
                val sameSystemCmp = VersionCoordinate.compareSameSystem(targetCoord, instCoord)
                when {
                    !instIsPre && targetIsPre -> timelineDowngrade
                    sameSystemCmp == null -> timelineDowngrade
                    else -> sameSystemCmp < 0
                }
            }
        }
    }

    // Whether two versions share one well-defined numeric coordinate system and can be
    // compared without cross-system confusion (e.g. nightly-20261201 vs 1.5.0, or a
    // commit-hash suffix vs a release tag).
    fun versionsReconcilable(
        installed: String?,
        latest: String?,
    ): Boolean =
        VersionCoordinate.compareSameSystem(
            VersionCoordinate.classify(installed),
            VersionCoordinate.classify(latest),
        ) != null

    private fun isMarkerWithOpaqueSuffix(version: String): Boolean {
        val lower = version.lowercase()
        val marker = KNOWN_PRE_RELEASE_PREFIXES.firstOrNull { lower.startsWith(it) } ?: return false
        val rest = lower.substring(marker.length)
        if (rest.isEmpty()) return true
        if (rest.first() != '-' && rest.first() != '.') return false
        val suffix = rest.substring(1)
        if (suffix.all { it.isDigit() || it == '.' }) return false
        return suffix.isNotEmpty() && !suffix.all { it.isDigit() }
    }

    fun isOpaqueMarker(version: String?): Boolean = isMarkerWithOpaqueSuffix(normalizeVersion(version))

    fun isTimestampTrackedTag(version: String?): Boolean =
        !version.isNullOrBlank() && VersionCoordinate.classify(version) is VersionCoordinate.OpaqueOrRolling

    internal fun parsePublishedAtToInstant(raw: String?): Instant? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        return runCatching { Instant.parse(trimmed) }.getOrNull()
    }

    // Public comparison for callers outside this module (the update check needs it).
    fun publishedAtAfter(
        candidate: String?,
        baseline: String?,
    ): Boolean = isPublishedAtAfter(candidate, baseline)

    // A stored release timestamp only counts while it parses; a corrupt value must not win
    // over the freshly fetched window.
    fun publishedAtOrNull(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        return trimmed.takeIf { it.isNotEmpty() && parsePublishedAtToInstant(it) != null }
    }

    fun resolveEffectivePublishedAt(
        tagName: String?,
        releasePublishedAt: String?,
        assetUpdatedAt: String?,
        assetCreatedAt: String?,
    ): String? =
        if (VersionCoordinate.classify(tagName).isMutableRollingSlot) {
            publishedAtOrNull(assetUpdatedAt)
                ?: publishedAtOrNull(assetCreatedAt)
                ?: releasePublishedAt
        } else {
            releasePublishedAt
        }

    fun isPublishedAtAfter(
        candidate: String?,
        baseline: String?,
    ): Boolean {
        val candidateInstant = parsePublishedAtToInstant(candidate)
        val baselineInstant = parsePublishedAtToInstant(baseline)
        return candidateInstant != null && baselineInstant != null && candidateInstant > baselineInstant
    }

    fun assetBuildChanged(
        matchedReleaseId: Long?,
        matchedAssetId: Long?,
        matchedDigest: String?,
        matchedSize: Long?,
        storedReleaseId: Long?,
        storedAssetId: Long?,
        storedDigest: String?,
        storedSize: Long?,
    ): Boolean {
        val matchedNormalized = ArtifactDigest.normalize(matchedDigest)
        val storedNormalized = ArtifactDigest.normalize(storedDigest)
        if (matchedNormalized != null && storedNormalized != null) {
            return matchedNormalized != storedNormalized
        }
        return releaseObjectChanged(
            matchedReleaseId = matchedReleaseId,
            matchedAssetId = matchedAssetId,
            storedReleaseId = storedReleaseId,
            storedAssetId = storedAssetId,
        ) ||
            assetIdentityChanged(
                matchedDigest = matchedDigest,
                matchedSize = matchedSize,
                storedDigest = storedDigest,
                storedSize = storedSize,
            )
    }

    fun releaseObjectChanged(
        matchedReleaseId: Long?,
        matchedAssetId: Long?,
        storedReleaseId: Long?,
        storedAssetId: Long?,
    ): Boolean {
        if (matchedReleaseId != null && storedReleaseId != null && matchedReleaseId != storedReleaseId) {
            return true
        }
        if (matchedAssetId != null && storedAssetId != null && matchedAssetId != storedAssetId) {
            return true
        }
        return false
    }

    fun assetIdentityChanged(
        matchedDigest: String?,
        matchedSize: Long?,
        storedDigest: String?,
        storedSize: Long?,
    ): Boolean {
        val matchedNormalized = ArtifactDigest.normalize(matchedDigest)
        val storedNormalized = ArtifactDigest.normalize(storedDigest)
        if (matchedNormalized != null && storedNormalized != null) {
            return matchedNormalized != storedNormalized
        }
        if (matchedSize != null && storedSize != null) return matchedSize != storedSize
        return false
    }

    fun compareVersions(
        a: String?,
        b: String?,
    ): Int = compareForOrdering(a, b) ?: 0

    fun isSameVersion(
        a: String?,
        b: String?,
    ): Boolean {
        val coordA = VersionCoordinate.classify(a)
        val coordB = VersionCoordinate.classify(b)
        val sameSystemCmp = compareCoordinateWithNightlyOrdering(coordA, coordB)
        return when {
            sameSystemCmp != null -> {
                sameSystemCmp == 0
            }

            coordA is VersionCoordinate.OpaqueOrRolling &&
                coordB is VersionCoordinate.OpaqueOrRolling &&
                !coordA.isMutableRollingSlot &&
                !coordB.isMutableRollingSlot -> {
                isExactSameVersion(a, b) &&
                    VersionCoordinate.commitHashesMatch(coordA.commitHash, coordB.commitHash)
            }

            else -> {
                false
            }
        }
    }

    // 2.7.1 and nightly-2.7.1 count as the same version, but for someone on the nightly the stable release is a
    // new version, not a rebuild of the installed one.
    fun isRebuildCandidate(
        releaseTag: String?,
        installedTag: String?,
    ): Boolean {
        val leavesNightlyTag =
            VersionCoordinate.classify(installedTag) is VersionCoordinate.OpaqueOrRolling &&
                VersionCoordinate.classify(releaseTag) !is VersionCoordinate.OpaqueOrRolling
        return isExactSameVersion(releaseTag, installedTag) ||
            (!leavesNightlyTag && isSameVersion(releaseTag, installedTag))
    }

    // Ordering helper supporting #1417 nightly-prefixed semver tags against plain semver builds
    // without changing versionsReconcilable or UpdateArbiter's publish-time update checks.
    private fun compareForOrdering(
        a: String?,
        b: String?,
    ): Int? {
        val coordA = VersionCoordinate.classify(a)
        val coordB = VersionCoordinate.classify(b)
        val coordCmp = compareCoordinateWithNightlyOrdering(coordA, coordB)
        val opaqueNightlyVsSemver =
            coordCmp == null &&
                coordA is VersionCoordinate.OpaqueOrRolling &&
                coordA.orderedSubCoordinate == null &&
                coordA.raw.startsWith("nightly-", ignoreCase = true) &&
                coordB is VersionCoordinate.SemVerTuple
        return when {
            coordCmp != null -> coordCmp
            opaqueNightlyVsSemver -> normalizeVersion(a).compareTo(normalizeVersion(b))
            else -> null
        }
    }

    private fun compareCoordinateWithNightlyOrdering(
        a: VersionCoordinate,
        b: VersionCoordinate,
    ): Int? {
        val direct = VersionCoordinate.compareSameSystem(a, b)
        if (direct != null) return direct
        val aSemver = unwrapNightlySemver(a)
        val bSemver = unwrapNightlySemver(b)
        val oneSidePrefixed = (a is VersionCoordinate.OpaqueOrRolling) != (b is VersionCoordinate.OpaqueOrRolling)
        return if (oneSidePrefixed && aSemver != null && bSemver != null) {
            VersionCoordinate.compareSameSystem(aSemver, bSemver)
        } else {
            null
        }
    }

    private fun unwrapNightlySemver(coord: VersionCoordinate): VersionCoordinate.SemVerTuple? =
        when (coord) {
            is VersionCoordinate.SemVerTuple -> {
                coord
            }

            is VersionCoordinate.OpaqueOrRolling -> {
                coord.orderedSubCoordinate as? VersionCoordinate.SemVerTuple
                    ?: null.takeIf { coord.orderedPrefix != "nightly" }
            }

            else -> {
                null
            }
        }?.takeIf { coord is VersionCoordinate.SemVerTuple || (coord as? VersionCoordinate.OpaqueOrRolling)?.orderedPrefix == "nightly" }

    fun isExactSameVersion(
        a: String?,
        b: String?,
    ): Boolean {
        val cleanedA = stripCommonPrefixes(a) ?: return false
        val cleanedB = stripCommonPrefixes(b) ?: return false
        return cleanedA.equals(cleanedB, ignoreCase = true)
    }

    private fun stripCommonPrefixes(version: String?): String? {
        if (version.isNullOrBlank()) return null
        val cleaned = stripFullPrefix(version)
        return cleaned.takeIf { it.isNotEmpty() }
    }

    private data class SemanticVersion(
        val numbers: List<Long>,
        val preRelease: String?,
    )

    private fun parseSemanticVersion(version: String): SemanticVersion? {
        if (version.isEmpty()) return null
        val hyphenIndex = version.indexOf('-')
        val numberPart = if (hyphenIndex >= 0) version.substring(0, hyphenIndex) else version
        val preRelease =
            if (hyphenIndex >= 0 && hyphenIndex < version.length - 1) {
                version.substring(hyphenIndex + 1)
            } else {
                null
            }
        val parts = numberPart.split(".")
        val numbers = parts.mapNotNull { it.toLongOrNull() }
        if (numbers.isEmpty() || numbers.size != parts.size) return null
        return SemanticVersion(numbers, preRelease)
    }

    private val DOTTED_DIGIT_PATTERN = Regex("""\d+(?:\.\d+)*(?:-[\w.]+|[A-Za-z]+)?""")

    private val HEX_TAIL_AFTER_NUMERIC_PREFIX =
        Regex("""^\d+(?:\.\d+)*(?:\.)?([0-9a-f]{4,})$""", RegexOption.IGNORE_CASE)

    private fun hasHexTailAfterNumericPrefix(version: String): Boolean {
        val tail =
            HEX_TAIL_AFTER_NUMERIC_PREFIX.matchEntire(version)?.groupValues?.getOrNull(1)
                ?: return false
        return tail.count { it in 'a'..'f' || it in 'A'..'F' } >= 2
    }

    private val VERSION_WORD_PREFIX =
        Regex(
            """^(version|release|app|ver)\s*[-_/.]\s*""",
            RegexOption.IGNORE_CASE,
        )

    private val CALVER_HYPHEN_PATTERN =
        Regex("""^((?:19|20|21)\d{2})-(\d{1,2})-(\d{1,2})(?:[-.](.+))?$""")

    private val ADJACENT_ALPHA_PATTERN = Regex("""\d[A-Za-z]""")

    private val M_DIGIT_TAIL_PATTERN = Regex("""^m\d+""", RegexOption.IGNORE_CASE)

    private val SHORT_ALPHA_PRE_PATTERN = Regex("""^a\d+$""", RegexOption.IGNORE_CASE)

    private val SHORT_BETA_PRE_PATTERN = Regex("""^b\d+$""", RegexOption.IGNORE_CASE)

    private val COMMIT_HASH_PATTERN = Regex("""[0-9a-f]{7,40}""")

    private val KNOWN_PRE_RELEASE_PREFIXES =
        listOf(
            "alpha",
            "beta",
            "rc",
            "preview",
            "prerelease",
            "snapshot",
            "canary",
            "nightly",
            "rolling",
            "milestone",
            "ea",
            "dev",
            "pre",
        )

    fun isPreReleaseTag(tag: String?): Boolean {
        if (tag.isNullOrBlank()) return false
        val separated = insertHyphenBeforeKnownMarker(tag.replace('_', '-'))
        return VersionCoordinate.isPreRelease(VersionCoordinate.classify(tag)) ||
            PRE_RELEASE_MARKER_PATTERN.containsMatchIn(separated)
    }

    fun preReleaseMarkerLabel(tag: String?): String? {
        if (tag.isNullOrBlank()) return null
        val separated = insertHyphenBeforeKnownMarker(tag.replace('_', '-'))
        val match = PRE_RELEASE_MARKER_PATTERN.find(separated)
        if (match == null) {
            return shortAbPreLabel(VersionCoordinate.classify(tag))
        }
        val raw =
            match.groupValues
                .getOrNull(1)
                ?.lowercase()
                .orEmpty()
        return when {
            raw.startsWith("alpha") -> "Alpha"
            raw.startsWith("beta") -> "Beta"
            raw.startsWith("rc") -> "RC"
            raw == "preview" -> "Preview"
            raw == "prerelease" -> "Pre-release"
            raw == "snapshot" -> "Snapshot"
            raw == "canary" -> "Canary"
            raw == "nightly" -> "Nightly"
            raw == "rolling" -> "Rolling"
            raw == "continuous" -> "Continuous"
            raw == "ci" -> "CI"
            raw == "milestone" || raw.startsWith("m") -> "Milestone"
            raw == "ea" -> "Early Access"
            raw == "dev" -> "Dev"
            raw == "pre" -> "Pre"
            else -> null
        }
    }

    private fun shortAbPreLabel(coord: VersionCoordinate): String? {
        val pre =
            when (coord) {
                is VersionCoordinate.SemVerTuple -> coord.preRelease
                is VersionCoordinate.YearCalVer -> coord.preRelease
                is VersionCoordinate.PureInt, is VersionCoordinate.OpaqueOrRolling -> null
            } ?: return null
        val firstSeg = pre.substringBefore('.').substringBefore('-')
        return when {
            SHORT_ALPHA_PRE_PATTERN.matches(firstSeg) -> "Alpha"
            SHORT_BETA_PRE_PATTERN.matches(firstSeg) -> "Beta"
            else -> null
        }
    }

    private val PRE_RELEASE_MARKER_PATTERN =
        Regex(
            "\\b(alpha|beta|rc|preview|prerelease|snapshot|canary|nightly|rolling|milestone|ea|dev|pre|m\\d+)\\d*\\b",
            RegexOption.IGNORE_CASE,
        )

    fun detectScheme(version: String?): Scheme {
        if (version.isNullOrBlank()) return Scheme.Unknown
        val cleaned = stripFullPrefix(version).substringBefore('+').trim()
        if (cleaned.isEmpty()) return Scheme.Unknown
        return when (VersionCoordinate.classify(version)) {
            is VersionCoordinate.YearCalVer -> {
                Scheme.CalVer
            }

            is VersionCoordinate.SemVerTuple -> {
                Scheme.SemVer
            }

            is VersionCoordinate.PureInt -> {
                Scheme.SemVer
            }

            is VersionCoordinate.OpaqueOrRolling -> {
                if (COMMIT_HASH_PATTERN.matchEntire(cleaned) != null) Scheme.CommitHash else Scheme.Unknown
            }
        }
    }

    // The version an asset filename carries. Two names of one release can be ordered by it, but it
    // never overrides the bytes or the asset identity they disagree with.
    fun assetVersionInName(assetName: String?): String? {
        val fileName = assetName?.substringAfterLast('/')?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return AssetDottedVersion.find(stripAssetExtension(fileName))?.groupValues?.get(1)
    }

    // Missing trailing components count as zero, so 1.0 and 1.0.0 compare equal.
    fun compareAssetVersions(
        a: String,
        b: String,
    ): Int {
        val aParts = a.split('.')
        val bParts = b.split('.')
        for (index in 0 until maxOf(aParts.size, bParts.size)) {
            val aPart = aParts.getOrNull(index)?.toLongOrNull() ?: 0L
            val bPart = bParts.getOrNull(index)?.toLongOrNull() ?: 0L
            if (aPart != bPart) return aPart.compareTo(bPart)
        }
        return 0
    }

    // A numeric last segment is part of the version, not an extension.
    private fun stripAssetExtension(fileName: String): String {
        val dot = fileName.lastIndexOf('.')
        if (dot <= 0 || dot == fileName.length - 1) return fileName
        val extension = fileName.substring(dot + 1)
        return if (extension.any { it.isDigit() }) fileName else fileName.substring(0, dot)
    }

    private val AssetDottedVersion = Regex("""(?<![0-9A-Za-z])(?:[vV])?(\d+(?:\.\d+)+)""")

    enum class Scheme {
        SemVer,
        CalVer,
        CommitHash,
        Unknown,
    }
}

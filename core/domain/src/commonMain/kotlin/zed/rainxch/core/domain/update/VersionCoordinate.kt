package zed.rainxch.core.domain.update

enum class PostReleaseKind {
    PATCH,
    GIT_DESCRIBE,
}

data class PostRelease(
    val kind: PostReleaseKind,
    val rank: Long,
)

sealed interface VersionCoordinate {
    val commitHash: String?
    val isMutableRollingSlot: Boolean
    val hasCommitSnapshotLineage: Boolean

    fun baseNumericCoreOrNull(): List<Long>?

    data class SemVerTuple(
        val core: List<Long>,
        val preRelease: String? = null,
        val postRelease: PostRelease? = null,
        val nonPreReleaseSuffix: String? = null,
        override val commitHash: String? = null,
    ) : VersionCoordinate {
        override val isMutableRollingSlot: Boolean get() = false
        override val hasCommitSnapshotLineage: Boolean
            get() = postRelease?.kind == PostReleaseKind.GIT_DESCRIBE || commitHash != null

        override fun baseNumericCoreOrNull(): List<Long> = core
    }

    data class YearCalVer(
        val core: List<Long>,
        val preRelease: String? = null,
        val postRelease: PostRelease? = null,
        val nonPreReleaseSuffix: String? = null,
        override val commitHash: String? = null,
    ) : VersionCoordinate {
        override val isMutableRollingSlot: Boolean get() = false
        override val hasCommitSnapshotLineage: Boolean
            get() = postRelease?.kind == PostReleaseKind.GIT_DESCRIBE || commitHash != null

        override fun baseNumericCoreOrNull(): List<Long> = core
    }

    data class PureInt(
        val value: Long,
        override val commitHash: String? = null,
    ) : VersionCoordinate {
        override val isMutableRollingSlot: Boolean get() = false
        override val hasCommitSnapshotLineage: Boolean get() = commitHash != null

        override fun baseNumericCoreOrNull(): List<Long> = listOf(value)
    }

    data class OpaqueOrRolling(
        val raw: String,
        override val isMutableRollingSlot: Boolean = true,
        override val commitHash: String? = null,
        private val embeddedBaseCore: List<Long>? = null,
        val orderedPrefix: String? = null,
        val orderedSubCoordinate: VersionCoordinate? = null,
    ) : VersionCoordinate {
        override val hasCommitSnapshotLineage: Boolean
            get() = orderedSubCoordinate == null || orderedSubCoordinate.hasCommitSnapshotLineage

        override fun baseNumericCoreOrNull(): List<Long>? = embeddedBaseCore ?: orderedSubCoordinate?.baseNumericCoreOrNull()
    }

    companion object {
        private const val MIN_PREFIX_HASH_MATCH_LEN = 6

        fun classify(raw: String?): VersionCoordinate {
            val cleaned =
                raw
                    ?.trim()
                    ?.removePrefix("refs/tags/")
                    ?.trim()
                    .orEmpty()
            val body = cleaned.substringBefore('+').trim()
            val plusMeta = cleaned.substringAfter('+', "").trim()
            val metaHash = CoordinateGuard.extractCommitHashFromPlusMetadata(plusMeta)
            return if (body.isEmpty()) {
                OpaqueOrRolling(raw = "", isMutableRollingSlot = metaHash == null, commitHash = metaHash)
            } else {
                attachMetadataHash(CoordinateParser.classifyNonEmpty(body), metaHash)
            }
        }

        fun sameSystem(
            a: VersionCoordinate,
            b: VersionCoordinate,
        ): Boolean =
            when (a) {
                is SemVerTuple -> b is SemVerTuple
                is YearCalVer -> b is YearCalVer
                is PureInt -> b is PureInt
                is OpaqueOrRolling -> sameOrderedPrefixedSystem(a, b)
            }

        fun compareCore(
            a: VersionCoordinate,
            b: VersionCoordinate,
        ): Int? =
            when {
                a is SemVerTuple && b is SemVerTuple -> {
                    CoordinateOrdering.compareTuples(a.core, b.core)
                }

                a is YearCalVer && b is YearCalVer -> {
                    CoordinateOrdering.compareTuples(a.core, b.core)
                }

                a is PureInt && b is PureInt -> {
                    a.value.compareTo(b.value)
                }

                a is OpaqueOrRolling && b is OpaqueOrRolling && sameOrderedPrefixedSystem(a, b) -> {
                    compareCore(requireNotNull(a.orderedSubCoordinate), requireNotNull(b.orderedSubCoordinate))
                }

                else -> {
                    null
                }
            }

        fun compareCoreTuples(
            a: List<Long>,
            b: List<Long>,
        ): Int = CoordinateOrdering.compareTuples(a, b)

        fun compareSameSystem(
            a: VersionCoordinate,
            b: VersionCoordinate,
        ): Int? =
            when {
                a is PureInt && b is PureInt -> {
                    val cmp = a.value.compareTo(b.value)
                    if (cmp != 0) cmp else resolveEqualHashGate(a.commitHash, b.commitHash)
                }

                a is SemVerTuple && b is SemVerTuple -> {
                    CoordinateOrdering.compareWithSuffix(
                        a.core,
                        ParsedSuffix(a.preRelease, a.postRelease, a.nonPreReleaseSuffix, a.commitHash),
                        b.core,
                        ParsedSuffix(b.preRelease, b.postRelease, b.nonPreReleaseSuffix, b.commitHash),
                    )
                }

                a is YearCalVer && b is YearCalVer -> {
                    CoordinateOrdering.compareWithSuffix(
                        a.core,
                        ParsedSuffix(a.preRelease, a.postRelease, a.nonPreReleaseSuffix, a.commitHash),
                        b.core,
                        ParsedSuffix(b.preRelease, b.postRelease, b.nonPreReleaseSuffix, b.commitHash),
                    )
                }

                a is OpaqueOrRolling && b is OpaqueOrRolling && sameOrderedPrefixedSystem(a, b) -> {
                    val cmp =
                        compareSameSystem(
                            requireNotNull(a.orderedSubCoordinate),
                            requireNotNull(b.orderedSubCoordinate),
                        )
                    if (cmp == 0) resolveEqualHashGate(a.commitHash, b.commitHash) else cmp
                }

                else -> {
                    null
                }
            }

        fun isPreRelease(coord: VersionCoordinate): Boolean =
            when (coord) {
                is SemVerTuple -> coord.preRelease != null
                is YearCalVer -> coord.preRelease != null
                is PureInt, is OpaqueOrRolling -> false
            }

        fun comparePreRelease(
            a: String,
            b: String,
        ): Int = CoordinateOrdering.comparePreRelease(a, b)

        fun commitHashesMatch(
            a: String?,
            b: String?,
        ): Boolean {
            val ha = a?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            val hb = b?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            return when {
                ha == null || hb == null -> false
                ha == hb -> true
                else -> minOf(ha.length, hb.length) >= MIN_PREFIX_HASH_MATCH_LEN && (ha.startsWith(hb) || hb.startsWith(ha))
            }
        }

        internal fun extractCommitHashFromPlusMetadata(plusMeta: String): String? =
            CoordinateGuard.extractCommitHashFromPlusMetadata(plusMeta)

        internal fun isBuildVariantTail(rawTail: String): Boolean = CoordinateOrdering.isBuildVariantTail(rawTail)
    }
}

private fun sameOrderedPrefixedSystem(
    a: VersionCoordinate.OpaqueOrRolling,
    b: VersionCoordinate,
): Boolean =
    b is VersionCoordinate.OpaqueOrRolling &&
        a.orderedPrefix != null &&
        a.orderedPrefix == b.orderedPrefix &&
        a.orderedSubCoordinate != null &&
        b.orderedSubCoordinate != null &&
        VersionCoordinate.sameSystem(a.orderedSubCoordinate, b.orderedSubCoordinate)

private fun attachMetadataHash(
    coord: VersionCoordinate,
    metaHash: String?,
): VersionCoordinate =
    if (metaHash == null || coord.commitHash != null) {
        coord
    } else {
        when (coord) {
            is VersionCoordinate.SemVerTuple -> coord.copy(commitHash = metaHash)
            is VersionCoordinate.YearCalVer -> coord.copy(commitHash = metaHash)
            is VersionCoordinate.PureInt -> coord.copy(commitHash = metaHash)
            is VersionCoordinate.OpaqueOrRolling -> coord.copy(isMutableRollingSlot = false, commitHash = metaHash)
        }
    }

internal fun resolveEqualHashGate(
    aHash: String?,
    bHash: String?,
): Int? =
    when {
        aHash == null && bHash == null -> 0
        aHash != null && bHash != null && VersionCoordinate.commitHashesMatch(aHash, bHash) -> 0
        else -> null
    }

private data class ParsedSuffix(
    val preRelease: String? = null,
    val postRelease: PostRelease? = null,
    val nonPreReleaseSuffix: String? = null,
    val commitHash: String? = null,
)

private val ORDERED_CHANNEL_PREFIX_PATTERN =
    Regex(
        """^(?:v)?(nightly|build|canary|dev|preview|snapshot|latest|ci)[-._](.+)$""",
        RegexOption.IGNORE_CASE,
    )

private fun extractOrderedPrefixAndTail(body: String): Pair<String, String>? {
    val match = ORDERED_CHANNEL_PREFIX_PATTERN.matchEntire(body) ?: return null
    val prefix = match.groupValues[1].lowercase()
    val tail = match.groupValues[2].trim()
    return tail.takeIf { it.isNotEmpty() }?.let { prefix to it }
}

private object CoordinateGuard {
    private const val MIN_HEX_LETTERS = 2
    private const val MIN_OPAQUE_HEX_LEN = 7
    private const val MAX_OPAQUE_HEX_LEN = 40
    private const val MIN_BARE_NUMERIC_HASH_LEN = 9

    private val ROLLING_CHANNEL_PREFIX =
        Regex(
            """^(?:v)?(nightly|canary|rolling|continuous|ci|snapshot|latest|preview|dev|module)(?:[-._].*)?$""",
            RegexOption.IGNORE_CASE,
        )

    private val BUILD_OR_REV_SERIAL =
        Regex(
            """^(?:build[-._]?\d+(?:[-._a-zA-Z0-9]*)?|r\d+(?:[.-][0-9a-f]{4,})?)$""",
            RegexOption.IGNORE_CASE,
        )
    private val LINE_PREFIX_BEFORE_TUPLE =
        Regex("""^[A-Za-z][A-Za-z0-9]*[-_/]+(?=[vV]?\.?\d+[._]\d+)""")
    private val COMMIT_HASH_TOKEN = Regex("""^[0-9a-f]{7,40}$""", RegexOption.IGNORE_CASE)
    private val G_PREFIX_COMMIT_TOKEN = Regex("""^g([0-9a-f]{6,40})$""", RegexOption.IGNORE_CASE)
    private val EMBEDDED_G_HASH = Regex("""(?:^|[.-])g([0-9a-f]{6,40})(?:$|[.-])""", RegexOption.IGNORE_CASE)
    private val LEADING_NUMERIC_TUPLE = Regex("""^(\d+(?:\.\d+)+)""")
    private val HEX_TAIL_PATTERN = Regex("""^\d+(?:\.\d+)*(?:\.|-)?([0-9a-f]{4,})$""", RegexOption.IGNORE_CASE)
    private val REVISION_HASH_TAIL =
        Regex("""^.*(?:^|[.-])r\d+[.-]([0-9a-f]{4,})(?:[.-].*)?$""", RegexOption.IGNORE_CASE)

    fun isOpaqueOrSerial(body: String): Boolean =
        ROLLING_CHANNEL_PREFIX.matches(body) ||
            BUILD_OR_REV_SERIAL.matches(body) ||
            isBareCommitHash(body) ||
            REVISION_HASH_TAIL.matches(body) ||
            extractCommitHexTail(body) != null

    fun isBareCommitHash(body: String): Boolean {
        val len = body.length
        val hasHexLetter = body.any { it in 'a'..'f' || it in 'A'..'F' }
        val inRange = len in MIN_OPAQUE_HEX_LEN..MAX_OPAQUE_HEX_LEN && COMMIT_HASH_TOKEN.matches(body)
        return inRange && (hasHexLetter || (len >= MIN_BARE_NUMERIC_HASH_LEN && CoordinateParser.parseCompactDate(body) == null))
    }

    fun extractOpaqueCommitHash(body: String): String? {
        val trimmed = body.trim()
        return trimmed.takeIf { isBareCommitHash(it) }?.lowercase()
            ?: EMBEDDED_G_HASH
                .find(trimmed)
                ?.groupValues
                ?.getOrNull(1)
                ?.lowercase()
            ?: REVISION_HASH_TAIL
                .matchEntire(trimmed)
                ?.groupValues
                ?.getOrNull(1)
                ?.lowercase()
            ?: extractCommitHexTail(trimmed)
            ?: extractCommitHashFromSegments(trimmed.split('-', '.', '_'))
    }

    fun extractEmbeddedBaseCore(body: String): List<Long>? {
        val stripped = stripVPrefix(stripLinePrefix(body))
        val parts =
            LEADING_NUMERIC_TUPLE
                .find(stripped)
                ?.groupValues
                ?.getOrNull(1)
                ?.split('.')
        val parsed = parts?.mapNotNull { it.toLongOrNull() }
        return parsed?.takeIf { it.size == parts.size && it.size >= 2 }
    }

    fun extractCommitHashFromPlusMetadata(plusMeta: String): String? {
        val trimmed = plusMeta.trim()
        return if (trimmed.isEmpty()) null else extractCommitHashFromSegments(trimmed.split('.', '-', '_'))
    }

    fun looksLikeCommitHashSuffix(tail: String): Boolean {
        val trimmed = tail.trim()
        val hexMatch =
            COMMIT_HASH_TOKEN.matches(trimmed) &&
                trimmed.any { it in 'a'..'f' || it in 'A'..'F' } &&
                !CoordinateOrdering.isKnownSuffixKeyword(trimmed)
        return G_PREFIX_COMMIT_TOKEN.matches(trimmed) || hexMatch
    }

    fun stripLinePrefix(s: String): String {
        val match = LINE_PREFIX_BEFORE_TUPLE.find(s)
        return if (match != null) s.substring(match.range.last + 1) else s
    }

    fun stripVPrefix(s: String): String =
        when {
            s.startsWith("v.", ignoreCase = true) -> s.substring(2)
            s.startsWith("v", ignoreCase = true) -> s.substring(1)
            else -> s
        }.trim()

    private fun extractCommitHexTail(body: String): String? {
        val stripped = stripVPrefix(stripLinePrefix(body))
        val tail = HEX_TAIL_PATTERN.matchEntire(stripped)?.groupValues?.getOrNull(1)
        val valid =
            tail != null &&
                !CoordinateOrdering.isKnownSuffixKeyword(tail) &&
                tail.count { it in 'a'..'f' || it in 'A'..'F' } >= MIN_HEX_LETTERS
        return if (valid) tail.lowercase() else null
    }

    private fun extractCommitHashFromSegments(segments: List<String>): String? =
        segments.firstNotNullOfOrNull { rawSegment ->
            val seg = rawSegment.trim()
            val gHash = G_PREFIX_COMMIT_TOKEN.matchEntire(seg)?.groupValues?.getOrNull(1)
            val hasHex = seg.any { it in 'a'..'f' || it in 'A'..'F' }
            val isHexCommit = hasHex && COMMIT_HASH_TOKEN.matches(seg) && !CoordinateOrdering.isKnownSuffixKeyword(seg)
            when {
                gHash != null -> gHash.lowercase()
                isHexCommit -> seg.lowercase()
                else -> null
            }
        }
}

private object CoordinateParser {
    private const val MIN_CALVER_YEAR = 1970L
    private const val MAX_CALVER_YEAR = 2199L
    private const val MIN_MONTH = 1L
    private const val MAX_MONTH = 12L
    private const val MIN_DAY = 1L
    private const val MAX_DAY = 31L
    private const val GROUP_YEAR = 1
    private const val GROUP_MONTH = 2
    private const val GROUP_DAY = 3
    private const val GROUP_COMPACT_TAIL = 4
    private const val GROUP_SEPARATED_EXTRA = 4
    private const val GROUP_SEPARATED_TAIL = 5

    private val LEADING_PRE_WITH_TUPLE =
        Regex("""^(alpha|beta|rc|pre)[-._]v?\.?(\d+(?:[._]\d+)+(?:[-._a-zA-Z0-9]*)?)$""", RegexOption.IGNORE_CASE)
    private val COMPACT_DATE_PATTERN = Regex("""^((?:19|20|21)\d{2})(\d{2})(\d{2})(?:[-.](.+))?$""")
    private val SEPARATED_CALVER_PATTERN =
        Regex("""^((?:19|20|21)\d{2})[-.](\d{1,2})(?:[-.](\d{1,2}))?(?:\.(\d+))?(?:[-.](.+))?$""")
    private val EXPLICIT_SINGLE_V_SEGMENT = Regex("""^[vV]\.?(\d{1,3})$""")
    private val PURE_INT_PATTERN = Regex("""^\d+$""")

    fun classifyNonEmpty(body: String): VersionCoordinate {
        val leadingPre = LEADING_PRE_WITH_TUPLE.matchEntire(body)
        val strippedCalVer = CoordinateGuard.stripVPrefix(CoordinateGuard.stripLinePrefix(body))
        return when {
            CoordinateGuard.isBareCommitHash(body) -> {
                buildOpaque(body)
            }

            leadingPre != null -> {
                parseSemVerWithLeadingPre(leadingPre.groupValues[2], leadingPre.groupValues[1].lowercase())
                    ?: buildOpaque(body)
            }

            CoordinateGuard.isOpaqueOrSerial(body) -> {
                parseOrderedPrefixed(body) ?: buildOpaque(body)
            }

            else -> {
                parseCompactDate(strippedCalVer)
                    ?: parseSeparatedCalVer(strippedCalVer)
                    ?: parseSemVerTuple(body)
                    ?: body.takeIf { PURE_INT_PATTERN.matches(it) }?.toLongOrNull()?.let { VersionCoordinate.PureInt(it) }
                    ?: buildOpaque(body)
            }
        }
    }

    fun parseCompactDate(s: String): VersionCoordinate.YearCalVer? {
        val m = COMPACT_DATE_PATTERN.matchEntire(s) ?: return null
        val year = m.groupValues[GROUP_YEAR].toLongOrNull()
        val month = m.groupValues[GROUP_MONTH].toLongOrNull()
        val day = m.groupValues[GROUP_DAY].toLongOrNull()
        val valid =
            year != null &&
                month != null &&
                day != null &&
                year in MIN_CALVER_YEAR..MAX_CALVER_YEAR &&
                month in MIN_MONTH..MAX_MONTH &&
                day in MIN_DAY..MAX_DAY
        val tail = m.groupValues.getOrNull(GROUP_COMPACT_TAIL)?.takeIf { it.isNotEmpty() }
        return if (valid) buildCalVer(listOf(year, month, day), tail) else null
    }

    private fun parseOrderedPrefixed(body: String): VersionCoordinate.OpaqueOrRolling? {
        val (prefix, tail) = extractOrderedPrefixAndTail(body) ?: return null
        val strippedTail = CoordinateGuard.stripVPrefix(tail)
        val sub =
            parseCompactDate(strippedTail)
                ?: parseSeparatedCalVer(strippedTail)
                ?: parseSemVerTuple(tail)
                ?: tail.takeIf { PURE_INT_PATTERN.matches(it) }?.toLongOrNull()?.let { VersionCoordinate.PureInt(it) }
        return sub?.let { parsed ->
            VersionCoordinate.OpaqueOrRolling(
                raw = body,
                isMutableRollingSlot = false,
                commitHash = parsed.commitHash,
                orderedPrefix = prefix,
                orderedSubCoordinate = parsed,
            )
        }
    }

    private fun buildOpaque(body: String): VersionCoordinate.OpaqueOrRolling {
        val hash = CoordinateGuard.extractOpaqueCommitHash(body)
        val embeddedCore = if (hash != null) CoordinateGuard.extractEmbeddedBaseCore(body) else null
        return VersionCoordinate.OpaqueOrRolling(
            raw = body,
            isMutableRollingSlot = hash == null,
            commitHash = hash,
            embeddedBaseCore = embeddedCore,
        )
    }

    private fun parseSeparatedCalVer(s: String): VersionCoordinate.YearCalVer? {
        val m = SEPARATED_CALVER_PATTERN.matchEntire(s) ?: return null
        val year = m.groupValues[GROUP_YEAR].toLongOrNull()
        val month = m.groupValues[GROUP_MONTH].toLongOrNull()
        val day = m.groupValues[GROUP_DAY].takeIf { it.isNotEmpty() }?.toLongOrNull()
        val extra = m.groupValues[GROUP_SEPARATED_EXTRA].takeIf { it.isNotEmpty() }?.toLongOrNull()
        val valid =
            year != null &&
                month != null &&
                year in MIN_CALVER_YEAR..MAX_CALVER_YEAR &&
                month in MIN_MONTH..MAX_MONTH &&
                (day == null || day in MIN_DAY..MAX_DAY)
        val tail = m.groupValues.getOrNull(GROUP_SEPARATED_TAIL)?.takeIf { it.isNotEmpty() }
        return if (valid) buildCalVer(listOfNotNull(year, month, day, extra), tail) else null
    }

    private fun buildCalVer(
        core: List<Long>,
        rawTail: String?,
    ): VersionCoordinate.YearCalVer? {
        if (rawTail != null && CoordinateGuard.looksLikeCommitHashSuffix(rawTail)) return null
        val suffix = CoordinateOrdering.classifySuffix(rawTail)
        return VersionCoordinate.YearCalVer(core, suffix.preRelease, suffix.postRelease, suffix.nonPreReleaseSuffix, suffix.commitHash)
    }

    private fun parseSemVerWithLeadingPre(
        rest: String,
        leadingMarker: String,
    ): VersionCoordinate.SemVerTuple? {
        val base = parseSemVerTuple(rest) ?: return null
        val mergedPre = if (base.preRelease != null) "$leadingMarker.${base.preRelease}" else leadingMarker
        return base.copy(preRelease = mergedPre)
    }

    private fun parseSemVerTuple(body: String): VersionCoordinate.SemVerTuple? {
        val withoutLine = CoordinateGuard.stripLinePrefix(body)
        val singleV = EXPLICIT_SINGLE_V_SEGMENT.matchEntire(withoutLine)
        if (singleV != null) {
            return singleV.groupValues[1].toLongOrNull()?.let { VersionCoordinate.SemVerTuple(core = listOf(it, 0L)) }
        }
        val dotted = normalizeTupleSeparators(CoordinateGuard.stripVPrefix(withoutLine))
        val (coreStr, rawTail) = splitCoreAndTail(dotted)
        val core = parseCoreDigits(coreStr)
        val valid =
            core != null &&
                core.size >= 2 &&
                core[0] < MIN_CALVER_YEAR &&
                (rawTail == null || !CoordinateGuard.looksLikeCommitHashSuffix(rawTail))
        return if (valid) {
            val s = CoordinateOrdering.classifySuffix(rawTail)
            VersionCoordinate.SemVerTuple(core, s.preRelease, s.postRelease, s.nonPreReleaseSuffix, s.commitHash)
        } else {
            null
        }
    }
}

private val UNDERSCORE_VARIANT_SUFFIX_PATTERN = Regex("""^(\d+(?:\.\d+)+)_([A-Za-z][A-Za-z0-9]*)$""")
private val ADJACENT_ALPHA_SUFFIX_PATTERN = Regex("""^(\d+(?:\.\d+)+)([A-Za-z][A-Za-z0-9.]*)$""")

private fun normalizeTupleSeparators(s: String): String {
    val withNumericDots = s.replace(Regex("""(?<=\d)_(?=\d)"""), ".")
    val underVariant = UNDERSCORE_VARIANT_SUFFIX_PATTERN.matchEntire(withNumericDots)
    val withVariantHyphen =
        if (underVariant != null) "${underVariant.groupValues[1]}-${underVariant.groupValues[2]}" else withNumericDots
    val adjacent = ADJACENT_ALPHA_SUFFIX_PATTERN.matchEntire(withVariantHyphen)
    return if (adjacent != null) "${adjacent.groupValues[1]}-${adjacent.groupValues[2]}" else withVariantHyphen
}

private fun splitCoreAndTail(s: String): Pair<String, String?> {
    val hyphen = s.indexOf('-')
    return if (hyphen >= 0) s.substring(0, hyphen) to s.substring(hyphen + 1).takeIf { it.isNotEmpty() } else s to null
}

private fun parseCoreDigits(coreStr: String): List<Long>? {
    if (coreStr.isEmpty()) return null
    val parts = coreStr.split('.')
    val parsed = parts.mapNotNull { it.toLongOrNull() }
    return parsed.takeIf { it.size == parts.size && it.all { n -> n >= 0L } }
}

private object CoordinateOrdering {
    private val M_DIGIT_PRE = Regex("""^m\d+""", RegexOption.IGNORE_CASE)
    private val SHORT_AB_PRE = Regex("""^[ab]\d+$""", RegexOption.IGNORE_CASE)
    private val ALPHA_NUM_SPLIT = Regex("""([A-Za-z]+|\d+)""")
    private val PATCH_POST_RELEASE = Regex("""^(?:patch|hotfix|fix|rev|p)\.?(\d+)$""", RegexOption.IGNORE_CASE)
    private val GIT_DESCRIBE_TAIL = Regex("""^(\d+)-g([0-9a-f]{6,40})(?:[-.].*)?$""", RegexOption.IGNORE_CASE)

    private val KNOWN_PRE_PREFIXES =
        "alpha beta rc preview prerelease snapshot canary nightly rolling milestone ea dev pre".split(' ')

    private val NON_PRE_KNOWN_SUFFIXES = setOf("ci", "continuous")

    private val SINGLE_CHAR_VARIANT_LITERALS = setOf("f", "m", "l", "r", "d", "x")

    // Intentionally excludes "s" so SmartTube stable suffix "32.56s" stays distinct from beta "32.56".
    private val MULTI_CHAR_VARIANT_LITERALS =
        (
            "full mini minified lite release debug extended stable final prod production " +
                "gms nogms fdroid foss libre oss play gplay izzy github store " +
                "armv7 armv8 arm64 aarch64 armeabi v8a v7a x86 x64 x86_64 universal android ios"
        ).split(' ').toSet()

    fun isKnownSuffixKeyword(token: String): Boolean {
        val lower = token.lowercase()
        return lower in SINGLE_CHAR_VARIANT_LITERALS ||
            lower in MULTI_CHAR_VARIANT_LITERALS ||
            lower in NON_PRE_KNOWN_SUFFIXES ||
            matchesPrePrefixToken(lower, KNOWN_PRE_PREFIXES) ||
            M_DIGIT_PRE.matches(lower) ||
            SHORT_AB_PRE.matches(lower)
    }

    fun isBuildVariantTail(rawTail: String): Boolean {
        val lower = rawTail.trim().lowercase()
        if (lower.isEmpty() || lower.contains('.')) return false
        val segments = lower.split('-', '_').filter { it.isNotEmpty() }
        return when {
            segments.size == 1 -> segments[0] in SINGLE_CHAR_VARIANT_LITERALS || segments[0] in MULTI_CHAR_VARIANT_LITERALS
            segments.size > 1 -> segments.all { it.length >= 2 && it in MULTI_CHAR_VARIANT_LITERALS }
            else -> false
        }
    }

    fun classifySuffix(rawTail: String?): ParsedSuffix {
        val tail = rawTail?.trim()?.takeIf { it.isNotEmpty() } ?: return ParsedSuffix()
        val lower = tail.lowercase()
        val gitDescribe = GIT_DESCRIBE_TAIL.matchEntire(lower)
        val patchPost = PATCH_POST_RELEASE.matchEntire(lower)
        return when {
            gitDescribe != null -> {
                val rank = gitDescribe.groupValues[1].toLongOrNull()
                val hash = gitDescribe.groupValues[2]
                if (rank != null) {
                    ParsedSuffix(postRelease = PostRelease(PostReleaseKind.GIT_DESCRIBE, rank), commitHash = hash)
                } else {
                    ParsedSuffix(nonPreReleaseSuffix = lower, commitHash = hash)
                }
            }

            patchPost != null -> {
                val rank = patchPost.groupValues[1].toLongOrNull()
                if (rank != null) {
                    ParsedSuffix(postRelease = PostRelease(PostReleaseKind.PATCH, rank))
                } else {
                    ParsedSuffix(nonPreReleaseSuffix = lower)
                }
            }

            isBuildVariantTail(lower) -> {
                ParsedSuffix()
            }

            isPreReleaseSuffix(lower) -> {
                ParsedSuffix(preRelease = lower)
            }

            else -> {
                ParsedSuffix(nonPreReleaseSuffix = lower)
            }
        }
    }

    fun compareWithSuffix(
        aCore: List<Long>,
        aSuffix: ParsedSuffix,
        bCore: List<Long>,
        bSuffix: ParsedSuffix,
    ): Int? {
        val coreCmp = compareTuples(aCore, bCore)
        return if (coreCmp != 0) coreCmp else compareSuffixes(aSuffix, bSuffix)
    }

    fun compareTuples(
        a: List<Long>,
        b: List<Long>,
    ): Int {
        val maxLen = maxOf(a.size, b.size)
        for (i in 0 until maxLen) {
            val ai = a.getOrElse(i) { 0L }
            val bi = b.getOrElse(i) { 0L }
            if (ai != bi) return ai.compareTo(bi)
        }
        return 0
    }

    fun comparePreRelease(
        a: String,
        b: String,
    ): Int {
        val aParts = tokenizePreRelease(a)
        val bParts = tokenizePreRelease(b)
        val limit = minOf(aParts.size, bParts.size)
        for (i in 0 until limit) {
            val cmp = comparePrePart(aParts[i], bParts[i])
            if (cmp != 0) return cmp
        }
        return aParts.size.compareTo(bParts.size)
    }

    private fun isPreReleaseSuffix(lowerTail: String): Boolean {
        val firstSegment = lowerTail.substringBefore('.').substringBefore('-')
        return matchesPrePrefixToken(firstSegment, KNOWN_PRE_PREFIXES) ||
            M_DIGIT_PRE.matches(firstSegment) ||
            SHORT_AB_PRE.matches(firstSegment)
    }

    private fun compareSuffixes(
        a: ParsedSuffix,
        b: ParsedSuffix,
    ): Int? =
        when {
            a.preRelease != null && b.preRelease != null -> {
                val cmp = comparePreRelease(a.preRelease, b.preRelease)
                if (cmp != 0) cmp else resolveEqualHashGate(a.commitHash, b.commitHash)
            }

            a.preRelease != null -> {
                -1
            }

            b.preRelease != null -> {
                1
            }

            else -> {
                compareReleaseAndPostSuffixes(a, b)
            }
        }

    private fun compareReleaseAndPostSuffixes(
        a: ParsedSuffix,
        b: ParsedSuffix,
    ): Int? =
        when {
            a.postRelease != null && b.postRelease != null -> {
                if (a.postRelease.kind != b.postRelease.kind) {
                    null
                } else {
                    val rankCmp = a.postRelease.rank.compareTo(b.postRelease.rank)
                    if (rankCmp != 0) rankCmp else resolveEqualHashGate(a.commitHash, b.commitHash)
                }
            }

            a.postRelease != null && b.nonPreReleaseSuffix == null -> {
                1
            }

            b.postRelease != null && a.nonPreReleaseSuffix == null -> {
                -1
            }

            a.postRelease != null || b.postRelease != null -> {
                null
            }

            a.nonPreReleaseSuffix == b.nonPreReleaseSuffix -> {
                resolveEqualHashGate(a.commitHash, b.commitHash)
            }

            else -> {
                compareLabeledNonPreSuffixes(a, b)
            }
        }

    private fun tokenizePreRelease(s: String): List<String> =
        s
            .lowercase()
            .split('.', '-')
            .flatMap { segment ->
                ALPHA_NUM_SPLIT
                    .findAll(segment)
                    .map { it.value }
                    .toList()
                    .ifEmpty { listOf(segment) }
            }
}

private fun matchesPrePrefixToken(
    segment: String,
    prefixes: List<String>,
): Boolean =
    prefixes.any { prefix ->
        segment.startsWith(prefix) &&
            segment.substring(prefix.length).all { it.isDigit() }
    }

private val LABELED_NUMERIC_SUFFIX_PATTERN = Regex("""^([a-z]+)[.-]?(\d+(?:\.\d+)*)$""")

private fun compareLabeledNonPreSuffixes(
    a: ParsedSuffix,
    b: ParsedSuffix,
): Int? {
    val sa = a.nonPreReleaseSuffix
    val sb = b.nonPreReleaseSuffix
    val ma = sa?.let { LABELED_NUMERIC_SUFFIX_PATTERN.matchEntire(it) }
    val mb = sb?.let { LABELED_NUMERIC_SUFFIX_PATTERN.matchEntire(it) }
    val sameLabel = ma != null && mb != null && ma.groupValues[1] == mb.groupValues[1]
    return if (sameLabel) {
        val cmp = CoordinateOrdering.comparePreRelease(requireNotNull(sa), requireNotNull(sb))
        if (cmp != 0) cmp else resolveEqualHashGate(a.commitHash, b.commitHash)
    } else {
        null
    }
}

private fun comparePrePart(
    ap: String,
    bp: String,
): Int {
    val aNum = ap.toLongOrNull()
    val bNum = bp.toLongOrNull()
    return when {
        aNum != null && bNum != null -> aNum.compareTo(bNum)
        aNum != null -> -1
        bNum != null -> 1
        else -> ap.compareTo(bp)
    }
}

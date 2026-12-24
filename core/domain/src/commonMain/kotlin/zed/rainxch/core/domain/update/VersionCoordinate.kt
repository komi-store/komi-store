package zed.rainxch.core.domain.update

sealed interface VersionCoordinate {
    data class SemVerTuple(
        val core: List<Long>,
        val preRelease: String? = null,
        val nonPreReleaseSuffix: String? = null,
    ) : VersionCoordinate

    data class YearCalVer(
        val core: List<Long>,
        val preRelease: String? = null,
        val nonPreReleaseSuffix: String? = null,
    ) : VersionCoordinate

    data class PureInt(
        val value: Long,
    ) : VersionCoordinate

    data class OpaqueOrRolling(
        val raw: String,
    ) : VersionCoordinate

    companion object {
        fun classify(raw: String?): VersionCoordinate {
            val cleaned =
                raw
                    ?.trim()
                    ?.removePrefix("refs/tags/")
                    ?.trim()
                    .orEmpty()
            val body = cleaned.substringBefore('+').trim()
            return if (body.isEmpty()) OpaqueOrRolling("") else CoordinateParser.classifyNonEmpty(body)
        }

        fun sameSystem(
            a: VersionCoordinate,
            b: VersionCoordinate,
        ): Boolean =
            when (a) {
                is SemVerTuple -> b is SemVerTuple
                is YearCalVer -> b is YearCalVer
                is PureInt -> b is PureInt
                is OpaqueOrRolling -> false
            }

        fun compareCore(
            a: VersionCoordinate,
            b: VersionCoordinate,
        ): Int? =
            when {
                a is SemVerTuple && b is SemVerTuple -> CoordinateOrdering.compareTuples(a.core, b.core)
                a is YearCalVer && b is YearCalVer -> CoordinateOrdering.compareTuples(a.core, b.core)
                a is PureInt && b is PureInt -> a.value.compareTo(b.value)
                else -> null
            }

        fun compareSameSystem(
            a: VersionCoordinate,
            b: VersionCoordinate,
        ): Int? =
            when {
                a is PureInt && b is PureInt -> a.value.compareTo(b.value)
                a is SemVerTuple && b is SemVerTuple -> CoordinateOrdering.compareTupleWithSuffix(a, b)
                a is YearCalVer && b is YearCalVer -> CoordinateOrdering.compareCalVerWithSuffix(a, b)
                else -> null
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
    }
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

    private val HEX_TAIL_PATTERN =
        Regex("""^\d+(?:\.\d+)*(?:\.|-)?([0-9a-f]{4,})$""", RegexOption.IGNORE_CASE)

    private val REVISION_HASH_TAIL =
        Regex("""^.*(?:^|[.-])r\d+[.-][0-9a-f]{4,}.*$""", RegexOption.IGNORE_CASE)

    fun isOpaqueOrSerial(body: String): Boolean =
        ROLLING_CHANNEL_PREFIX.matches(body) ||
            BUILD_OR_REV_SERIAL.matches(body) ||
            isBareCommitHash(body) ||
            REVISION_HASH_TAIL.matches(body) ||
            hasCommitHexTail(body)

    fun isBareCommitHash(body: String): Boolean {
        val len = body.length
        if (len !in MIN_OPAQUE_HEX_LEN..MAX_OPAQUE_HEX_LEN || !COMMIT_HASH_TOKEN.matches(body)) {
            return false
        }
        val hasHexLetter = body.any { it in 'a'..'f' || it in 'A'..'F' }
        return hasHexLetter || (len >= MIN_BARE_NUMERIC_HASH_LEN && CoordinateParser.parseCompactDate(body) == null)
    }

    fun hasCommitHexTail(body: String): Boolean {
        val stripped = stripLineAndVPrefix(body)
        val tail = HEX_TAIL_PATTERN.matchEntire(stripped)?.groupValues?.getOrNull(1)
        return tail != null &&
            !CoordinateOrdering.isKnownSuffixKeyword(tail) &&
            tail.count { it in 'a'..'f' || it in 'A'..'F' } >= MIN_HEX_LETTERS
    }

    fun looksLikeCommitHashSuffix(tail: String): Boolean {
        val trimmed = tail.trim()
        val tokenMatch = COMMIT_HASH_TOKEN.matches(trimmed) && trimmed.any { it in 'a'..'f' || it in 'A'..'F' }
        return tokenMatch && !CoordinateOrdering.isKnownSuffixKeyword(trimmed)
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

    fun stripLineAndVPrefix(s: String): String = stripVPrefix(stripLinePrefix(s))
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
        Regex(
            """^(alpha|beta|rc|pre)[-._]v?\.?(\d+(?:[._]\d+)+(?:[-._a-zA-Z0-9]*)?)$""",
            RegexOption.IGNORE_CASE,
        )

    private val COMPACT_DATE_PATTERN =
        Regex("""^((?:19|20|21)\d{2})(\d{2})(\d{2})(?:[-.](.+))?$""")

    private val SEPARATED_CALVER_PATTERN =
        Regex("""^((?:19|20|21)\d{2})[-.](\d{1,2})(?:[-.](\d{1,2}))?(?:\.(\d+))?(?:[-.](.+))?$""")

    private val EXPLICIT_SINGLE_V_SEGMENT = Regex("""^[vV]\.?(\d{1,3})$""")

    private val PURE_INT_PATTERN = Regex("""^\d+$""")

    private val UNDERSCORE_VARIANT_SUFFIX = Regex("""^(\d+(?:\.\d+)+)_([A-Za-z][A-Za-z0-9]*)$""")

    private val ADJACENT_ALPHA_SUFFIX = Regex("""^(\d+(?:\.\d+)+)([A-Za-z][A-Za-z0-9.]*)$""")

    fun classifyNonEmpty(body: String): VersionCoordinate {
        val leadingPre = LEADING_PRE_WITH_TUPLE.matchEntire(body)
        if (leadingPre != null) {
            val marker = leadingPre.groupValues[1].lowercase()
            val rest = leadingPre.groupValues[2]
            return parseSemVerWithLeadingPre(rest, marker) ?: VersionCoordinate.OpaqueOrRolling(body)
        }
        return when {
            CoordinateGuard.isOpaqueOrSerial(body) -> {
                VersionCoordinate.OpaqueOrRolling(body)
            }

            else -> {
                parseYearCalVer(body)
                    ?: parseSemVerTuple(body)
                    ?: body.takeIf { PURE_INT_PATTERN.matches(it) }?.toLongOrNull()?.let { VersionCoordinate.PureInt(it) }
                    ?: VersionCoordinate.OpaqueOrRolling(body)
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
        return if (valid) {
            buildCalVer(listOf(year, month, day), tail)
        } else {
            null
        }
    }

    private fun parseYearCalVer(body: String): VersionCoordinate.YearCalVer? {
        val stripped = CoordinateGuard.stripLineAndVPrefix(body)
        return parseCompactDate(stripped) ?: parseSeparatedCalVer(stripped)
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
        return if (valid) {
            buildCalVer(listOfNotNull(year, month, day, extra), tail)
        } else {
            null
        }
    }

    private fun buildCalVer(
        core: List<Long>,
        rawTail: String?,
    ): VersionCoordinate.YearCalVer? {
        if (rawTail != null && CoordinateGuard.looksLikeCommitHashSuffix(rawTail)) return null
        val (pre, nonPre) = CoordinateOrdering.classifySuffix(rawTail)
        return VersionCoordinate.YearCalVer(core = core, preRelease = pre, nonPreReleaseSuffix = nonPre)
    }

    private fun parseSemVerWithLeadingPre(
        rest: String,
        leadingMarker: String,
    ): VersionCoordinate.SemVerTuple? {
        val base = parseSemVerTuple(rest) ?: return null
        val mergedPre =
            if (base.preRelease != null) {
                "$leadingMarker.${base.preRelease}"
            } else {
                leadingMarker
            }
        return base.copy(preRelease = mergedPre)
    }

    private fun parseSemVerTuple(body: String): VersionCoordinate.SemVerTuple? {
        val withoutLine = CoordinateGuard.stripLinePrefix(body)
        val singleV = EXPLICIT_SINGLE_V_SEGMENT.matchEntire(withoutLine)
        if (singleV != null) {
            val major = singleV.groupValues[1].toLongOrNull()
            return major?.let { VersionCoordinate.SemVerTuple(core = listOf(it, 0L)) }
        }
        val cleaned = CoordinateGuard.stripVPrefix(withoutLine)
        val dotted = normalizeTupleSeparators(cleaned)
        val (coreStr, rawTail) = splitCoreAndTail(dotted)
        val core = parseCoreDigits(coreStr)
        val valid =
            core != null &&
                core.size >= 2 &&
                core[0] < MIN_CALVER_YEAR &&
                (rawTail == null || !CoordinateGuard.looksLikeCommitHashSuffix(rawTail))
        return if (valid) {
            val (pre, nonPre) = CoordinateOrdering.classifySuffix(rawTail)
            VersionCoordinate.SemVerTuple(core = core, preRelease = pre, nonPreReleaseSuffix = nonPre)
        } else {
            null
        }
    }

    private fun normalizeTupleSeparators(s: String): String {
        val withNumericDots = s.replace(Regex("""(?<=\d)_(?=\d)"""), ".")
        val underVariant = UNDERSCORE_VARIANT_SUFFIX.matchEntire(withNumericDots)
        val withVariantHyphen =
            if (underVariant != null) {
                "${underVariant.groupValues[1]}-${underVariant.groupValues[2]}"
            } else {
                withNumericDots
            }
        val adjacent = ADJACENT_ALPHA_SUFFIX.matchEntire(withVariantHyphen)
        return if (adjacent != null) {
            "${adjacent.groupValues[1]}-${adjacent.groupValues[2]}"
        } else {
            withVariantHyphen
        }
    }

    private fun splitCoreAndTail(s: String): Pair<String, String?> {
        val hyphen = s.indexOf('-')
        return if (hyphen >= 0) {
            val tail = s.substring(hyphen + 1).takeIf { it.isNotEmpty() }
            s.substring(0, hyphen) to tail
        } else {
            s to null
        }
    }

    private fun parseCoreDigits(coreStr: String): List<Long>? {
        if (coreStr.isEmpty()) return null
        val parts = coreStr.split('.')
        val parsed = parts.mapNotNull { it.toLongOrNull() }
        return parsed.takeIf { it.size == parts.size && it.all { n -> n >= 0L } }
    }
}

private object CoordinateOrdering {
    private val M_DIGIT_PRE = Regex("""^m\d+""", RegexOption.IGNORE_CASE)
    private val SHORT_AB_PRE = Regex("""^[ab]\d+$""", RegexOption.IGNORE_CASE)
    private val ALPHA_NUM_SPLIT = Regex("""([A-Za-z]+|\d+)""")

    private val KNOWN_PRE_PREFIXES =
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

    private val BUILD_VARIANT_LITERALS =
        setOf(
            "f",
            "m",
            "l",
            "r",
            "d",
            "x",
            "full",
            "mini",
            "minified",
            "lite",
            "release",
            "debug",
            "extended",
            "stable",
            "final",
            "prod",
            "production",
            "gms",
            "fdroid",
            "github",
            "store",
            "armv7",
            "armv8",
            "arm64",
            "armeabi",
            "x86",
            "x64",
            "x86_64",
            "universal",
            "android",
            "ios",
        )

    fun isKnownSuffixKeyword(token: String): Boolean {
        val lower = token.lowercase()
        return lower in BUILD_VARIANT_LITERALS ||
            KNOWN_PRE_PREFIXES.any { lower.startsWith(it) } ||
            M_DIGIT_PRE.matches(lower) ||
            SHORT_AB_PRE.matches(lower)
    }

    fun classifySuffix(rawTail: String?): Pair<String?, String?> {
        val tail = rawTail?.trim()?.takeIf { it.isNotEmpty() } ?: return null to null
        val lower = tail.lowercase()
        return when {
            !lower.contains('.') && !lower.contains('-') && lower in BUILD_VARIANT_LITERALS -> null to null
            isPreReleaseSuffix(lower) -> lower to null
            else -> null to lower
        }
    }

    fun compareTupleWithSuffix(
        a: VersionCoordinate.SemVerTuple,
        b: VersionCoordinate.SemVerTuple,
    ): Int? {
        val coreCmp = compareTuples(a.core, b.core)
        return if (coreCmp != 0) {
            coreCmp
        } else {
            compareSuffixes(a.preRelease, a.nonPreReleaseSuffix, b.preRelease, b.nonPreReleaseSuffix)
        }
    }

    fun compareCalVerWithSuffix(
        a: VersionCoordinate.YearCalVer,
        b: VersionCoordinate.YearCalVer,
    ): Int? {
        val coreCmp = compareTuples(a.core, b.core)
        return if (coreCmp != 0) {
            coreCmp
        } else {
            compareSuffixes(a.preRelease, a.nonPreReleaseSuffix, b.preRelease, b.nonPreReleaseSuffix)
        }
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
        return KNOWN_PRE_PREFIXES.any { firstSegment.startsWith(it) } ||
            M_DIGIT_PRE.matches(firstSegment) ||
            SHORT_AB_PRE.matches(firstSegment)
    }

    private fun compareSuffixes(
        aPre: String?,
        aNonPre: String?,
        bPre: String?,
        bNonPre: String?,
    ): Int? =
        when {
            aPre == null && bPre == null -> if (aNonPre == bNonPre) 0 else null
            aPre == null -> 1
            bPre == null -> -1
            else -> comparePreRelease(aPre, bPre)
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
}

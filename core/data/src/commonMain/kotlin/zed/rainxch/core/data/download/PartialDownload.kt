package zed.rainxch.core.data.download

import zed.rainxch.core.domain.model.installation.ArtifactDigest
import zed.rainxch.core.domain.network.AssetIdentity
import java.io.File

object PartialNaming {
    const val PART_SUFFIX = ".part"
    const val META_SUFFIX = ".part.meta"

    private val LEGACY_PART = Regex("""\.part-[0-9A-Za-z-]+$""")

    fun part(safeName: String): String = "$safeName$PART_SUFFIX"

    fun meta(safeName: String): String = "$safeName$META_SUFFIX"

    fun isPartFile(fileName: String): Boolean =
        !isMetaFile(fileName) &&
            (fileName.endsWith(PART_SUFFIX) || LEGACY_PART.containsMatchIn(fileName))

    fun isMetaFile(fileName: String): Boolean = fileName.endsWith(META_SUFFIX)

    fun isLegacyPartFile(fileName: String): Boolean = !isMetaFile(fileName) && LEGACY_PART.containsMatchIn(fileName)

    fun assetNameOfPart(fileName: String): String? {
        if (isMetaFile(fileName)) return null
        val base =
            if (fileName.endsWith(PART_SUFFIX)) {
                fileName.removeSuffix(PART_SUFFIX)
            } else {
                fileName.replace(LEGACY_PART, "")
            }
        return base.takeIf { it.isNotEmpty() && it != fileName }
    }

    fun assetNameOfMeta(fileName: String): String? = if (isMetaFile(fileName)) fileName.removeSuffix(META_SUFFIX) else null
}

data class PartialIdentity(
    val assetId: Long,
    val digest: String?,
    val size: Long,
    val offset: Long? = null,
) {
    fun serialize(): String =
        buildString {
            append("assetId=").append(assetId).append('\n')
            append("digest=").append(digest.orEmpty()).append('\n')
            append("size=").append(size).append('\n')
            if (offset != null) {
                append("offset=").append(offset).append('\n')
            }
        }

    companion object {
        fun parse(text: String): PartialIdentity? {
            var assetId: Long? = null
            var size: Long? = null
            var digest: String? = null
            var offset: Long? = null

            for (rawLine in text.lineSequence()) {
                val line = rawLine.trim()
                if (line.isEmpty()) continue
                val separator = line.indexOf('=')
                if (separator <= 0) continue
                val key = line.substring(0, separator).trim()
                val value = line.substring(separator + 1).trim()
                when (key) {
                    "assetId" -> assetId = value.toLongOrNull()
                    "size" -> size = value.toLongOrNull()
                    "digest" -> digest = value.takeIf { it.isNotEmpty() }
                    "offset" -> offset = value.toLongOrNull()
                }
            }

            val parsedId = assetId ?: return null
            val parsedSize = size ?: return null
            return PartialIdentity(assetId = parsedId, digest = digest, size = parsedSize, offset = offset)
        }
    }
}

enum class PartialReuse {
    REUSE,

    DISCARD,
}

object PartialOwnership {
    fun decideReuse(
        partExists: Boolean,
        partLength: Long,
        meta: PartialIdentity?,
        incoming: PartialIdentity,
    ): PartialReuse {
        if (!partExists || partLength <= 0L) return PartialReuse.DISCARD
        if (meta == null) return PartialReuse.DISCARD

        val onDiskDigest = ArtifactDigest.normalize(meta.digest)
        val wantedDigest = ArtifactDigest.normalize(incoming.digest)
        if (onDiskDigest != null && wantedDigest != null) {
            return if (onDiskDigest == wantedDigest) PartialReuse.REUSE else PartialReuse.DISCARD
        }

        if (meta.assetId > 0L && incoming.assetId > 0L) {
            return if (meta.assetId == incoming.assetId) PartialReuse.REUSE else PartialReuse.DISCARD
        }

        return if (meta.size == incoming.size) PartialReuse.REUSE else PartialReuse.DISCARD
    }

    fun decideReuse(
        partExists: Boolean,
        partLength: Long,
        meta: PartialIdentity?,
        incoming: AssetIdentity?,
    ): PartialReuse {
        if (incoming == null) return PartialReuse.DISCARD
        return decideReuse(
            partExists = partExists,
            partLength = partLength,
            meta = meta,
            incoming =
                PartialIdentity(
                    assetId = incoming.assetId,
                    digest = incoming.digest,
                    size = incoming.size,
                ),
        )
    }
}

enum class RangeDecision {
    APPEND,

    COMPLETE,

    TRUNCATE_REWRITE,

    RESTART,

    UNEXPECTED,
}

data class ContentRange(
    val start: Long?,
    val total: Long?,
) {
    companion object {
        private val SPAN = Regex("""bytes +([0-9]+)-([0-9]+)/([0-9]+|\*)""", RegexOption.IGNORE_CASE)
        private val UNSATISFIED = Regex("""bytes +\*/([0-9]+)""", RegexOption.IGNORE_CASE)

        fun parse(
            value: String?,
            expectedSize: Long? = null,
        ): ContentRange? {
            val header = value?.trim() ?: return null
            val span = SPAN.matchEntire(header)
            return if (span == null) {
                val total =
                    UNSATISFIED
                        .matchEntire(header)
                        ?.groupValues
                        ?.last()
                        ?.toLongOrNull()
                total?.let { ContentRange(start = null, total = it) }
            } else {
                val (first, last, length) = span.destructured
                val start = first.toLongOrNull()
                val end = last.toLongOrNull()
                val total = if (length == "*") expectedSize?.takeIf { it > 0L } else length.toLongOrNull()
                when {
                    start == null || end == null || end < start -> null
                    total == null && length != "*" -> null
                    total != null && end >= total -> null
                    else -> ContentRange(start, total)
                }
            }
        }
    }
}

object RangeRequest {
    fun headerValue(partLength: Long): String? = if (partLength > 0L) "bytes=$partLength-" else null

    fun decide(
        statusCode: Int,
        partLength: Long,
        contentRange: ContentRange?,
    ): RangeDecision =
        when (statusCode) {
            // A 206 Content-Length describes only this span, not the complete file.
            206 -> if (contentRange?.start == partLength && contentRange.total != null) RangeDecision.APPEND else RangeDecision.RESTART

            // Nothing is left to send when the file ends exactly where the partial does.
            416 -> if (partLength > 0L && contentRange?.total == partLength) RangeDecision.COMPLETE else RangeDecision.RESTART

            200 -> if (partLength > 0L) RangeDecision.TRUNCATE_REWRITE else RangeDecision.APPEND

            else -> RangeDecision.UNEXPECTED
        }
}

enum class OrphanVerdict {
    KEEP,

    DROP_PART_ONLY,

    DROP_META_ONLY,
}

object OrphanPolicy {
    fun classify(
        partExists: Boolean,
        metaExists: Boolean,
        isClaimed: Boolean,
    ): OrphanVerdict {
        if (!partExists && !metaExists) return OrphanVerdict.KEEP
        if (isClaimed) return OrphanVerdict.KEEP

        if (partExists && !metaExists) return OrphanVerdict.DROP_PART_ONLY
        if (!partExists) return OrphanVerdict.DROP_META_ONLY

        return OrphanVerdict.KEEP
    }
}

object PartialOrphanScanner {
    fun reclaimOrphans(
        dir: File,
        liveNames: Set<String>,
    ): Int {
        if (!dir.isDirectory) return 0
        val names = dir.list()?.toList().orEmpty()
        // Strict orphan contract: every PartialNaming.isPartFile name participates in
        // claimed/orphan classification, including bare extensionless "name.part" files.
        val partNames = names.filter { PartialNaming.isPartFile(it) }
        val metaNames = names.filter { PartialNaming.isMetaFile(it) }
        val assetNames =
            (
                partNames.mapNotNull { PartialNaming.assetNameOfPart(it) } +
                    metaNames.mapNotNull { PartialNaming.assetNameOfMeta(it) }
            ).toSet()

        var removed = 0
        for (assetName in assetNames) {
            val part = File(dir, PartialNaming.part(assetName))
            val meta = File(dir, PartialNaming.meta(assetName))
            val verdict =
                OrphanPolicy.classify(
                    partExists = part.exists(),
                    metaExists = meta.exists(),
                    isClaimed = assetName in liveNames,
                )
            removed += applyVerdict(verdict, part, meta)
            if (assetName in liveNames) continue
            partNames
                .filter { PartialNaming.assetNameOfPart(it) == assetName && it != part.name }
                .map { File(dir, it) }
                .forEach { if (it.delete()) removed++ }
        }
        return removed
    }

    private fun applyVerdict(
        verdict: OrphanVerdict,
        part: File,
        meta: File,
    ): Int {
        var removed = 0
        when (verdict) {
            OrphanVerdict.KEEP -> Unit
            OrphanVerdict.DROP_PART_ONLY -> if (part.delete()) removed++
            OrphanVerdict.DROP_META_ONLY -> if (meta.delete()) removed++
        }
        return removed
    }
}

object PartialDisposal {
    private val TERMINAL_CLIENT_ERRORS = setOf(404, 410)

    fun shouldDiscardPartial(
        statusCode: Int?,
        explicitDiscard: Boolean,
    ): Boolean = explicitDiscard || (statusCode != null && statusCode in TERMINAL_CLIENT_ERRORS)
}

object PartialRetry {
    const val MAX_ATTEMPTS = 3

    private val BACKOFF_MILLIS = longArrayOf(1_000L, 4_000L, 16_000L)

    fun hasAttemptsLeft(attemptsMade: Int): Boolean = attemptsMade < MAX_ATTEMPTS

    fun backoffMillis(attemptsMade: Int): Long = BACKOFF_MILLIS[attemptsMade.coerceIn(0, BACKOFF_MILLIS.lastIndex)]
}

object FinishedFileReuse {
    fun digestToVerify(
        destinationExists: Boolean,
        destinationLength: Long,
        expectedDigest: String?,
        expectedSize: Long,
    ): String? {
        if (!destinationExists) return null
        if (expectedDigest.isNullOrBlank()) return null
        if (expectedSize > 0L && destinationLength != expectedSize) return null
        return expectedDigest
    }
}

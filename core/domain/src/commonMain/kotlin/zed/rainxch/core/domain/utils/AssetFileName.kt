package zed.rainxch.core.domain.utils

object AssetFileName {
    private val FORBIDDEN = Regex("""[^a-z0-9.\-]""")

    private val MULTI_UNDERSCORE = Regex("_+")

    private val FORBIDDEN_ON_DISK = Regex("""[\x00-\x1f\x7f:*?"<>|]""")

    private val SCOPED = Regex("""[a-z0-9.\-]*_[a-z0-9.\-]*_[a-z0-9._\-]*""")

    private val PARTIAL_SUFFIX = Regex("""\.part(?:\.meta|-[0-9a-z-]+)?$""")

    private const val MAX_COMPONENT_LEN = 64

    fun scoped(
        owner: String,
        repo: String,
        originalName: String,
    ): String {
        val safeOwner = sanitizeComponent(owner).take(MAX_COMPONENT_LEN)
        val safeRepo = sanitizeComponent(repo).take(MAX_COMPONENT_LEN)

        val originalLower = originalName.lowercase()
        val dotIndex = originalLower.lastIndexOf('.')
        val (body, ext) =
            if (dotIndex > 0 && dotIndex < originalLower.length - 1) {
                originalLower.substring(0, dotIndex) to originalLower.substring(dotIndex)
            } else {
                originalLower to ""
            }
        val safeBody = sanitizeComponent(body).take(MAX_COMPONENT_LEN)
        val safeExt = sanitizeExtension(ext)

        val ownerPart = safeOwner.ifBlank { "unknown" }
        val repoPart = safeRepo.ifBlank { "unknown" }
        val bodyPart = safeBody.ifBlank { "asset" }

        val joined = "${ownerPart}_${repoPart}_$bodyPart$safeExt"
        return MULTI_UNDERSCORE.replace(joined, "_")
    }

    fun isScoped(
        fileName: String,
        owner: String,
        repo: String,
    ): Boolean {
        val ownerPart = sanitizeComponent(owner).take(MAX_COMPONENT_LEN).ifBlank { "unknown" }
        val repoPart = sanitizeComponent(repo).take(MAX_COMPONENT_LEN).ifBlank { "unknown" }
        val expectedPrefix = MULTI_UNDERSCORE.replace("${ownerPart}_${repoPart}_", "_")
        return fileName.lowercase().startsWith(expectedPrefix)
    }

    // Also true for the partial files, which only add a suffix to the scoped name. A file of the user can have
    // such a name too, so only installers count.
    fun looksLikeDownload(fileName: String): Boolean =
        SCOPED.matches(fileName) && assetPlatformOf(fileName.replace(PARTIAL_SUFFIX, "")) != null

    fun readable(
        originalName: String,
        copy: Int = 0,
    ): String {
        val name =
            FORBIDDEN_ON_DISK
                .replace(originalName.substringAfterLast('/').substringAfterLast('\\'), "_")
                .trim { it.isWhitespace() || it == '.' }
                .ifEmpty { "asset" }
        if (copy == 0) return name
        val stem = name.substringBeforeLast('.').removeSuffix(".tar")
        return "$stem ($copy)${name.removePrefix(stem)}"
    }

    private fun sanitizeComponent(input: String): String {
        if (input.isBlank()) return ""
        val lowered = input.lowercase()

        val withoutSeparators =
            lowered.replace('/', '_').replace('\\', '_')

        val noDots = withoutSeparators.replace("..", "_")
        return FORBIDDEN.replace(noDots, "_")
    }

    private fun sanitizeExtension(ext: String): String {
        if (ext.isEmpty()) return ""

        val cleaned = FORBIDDEN.replace(ext, "")

        return if (cleaned.startsWith('.')) cleaned else ".$cleaned"
    }
}

package zed.rainxch.core.data.network

import io.ktor.http.Url
import zed.rainxch.core.domain.model.mirror.TrafficKind

enum class CustomTemplateValidationError {
    MUST_USE_HTTPS,
    INVALID_TEMPLATE,
}

@Suppress("TooManyFunctions")
object MirrorRewriter {
    private val rewriteHosts =
        setOf(
            "github.com",
            "raw.githubusercontent.com",
            "objects.githubusercontent.com",
        )

    private const val PLACEHOLDER_URL = "{url}"
    private const val PLACEHOLDER_OWNER = "{owner}"
    private const val PLACEHOLDER_REPO = "{repo}"
    private const val PLACEHOLDER_REF = "{ref}"
    private const val PLACEHOLDER_PATH = "{path}"

    fun shouldRewrite(url: String): Boolean =
        runCatching {
            val host = Url(url).host.lowercase()
            host in rewriteHosts
        }.getOrDefault(false)

    fun classify(url: String): TrafficKind? =
        runCatching {
            val parsed = Url(url)
            val host = parsed.host.lowercase()
            val path = parsed.encodedPath
            when {
                host == "objects.githubusercontent.com" -> TrafficKind.RELEASE_ASSET
                host == "github.com" && "/releases/download/" in path -> TrafficKind.RELEASE_ASSET
                host == "raw.githubusercontent.com" -> TrafficKind.RAW_FILE
                host == "github.com" && ("/raw/" in path || "/blob/" in path) -> TrafficKind.RAW_FILE
                else -> null
            }
        }.getOrNull()

    @Suppress("ReturnCount")
    fun validateCustomTemplate(template: String): CustomTemplateValidationError? {
        val trimmed = template.trim()
        if (!trimmed.startsWith("https://")) {
            return CustomTemplateValidationError.MUST_USE_HTTPS
        }
        if (trimmed.any { it.isWhitespace() } || !hasValidPlaceholders(trimmed)) {
            return CustomTemplateValidationError.INVALID_TEMPLATE
        }
        val probed = applyTemplate(trimmed, PROBE_URL) ?: return CustomTemplateValidationError.INVALID_TEMPLATE
        val parsed = runCatching { Url(probed) }.getOrNull() ?: return CustomTemplateValidationError.INVALID_TEMPLATE
        if (parsed.protocol.name != "https" || parsed.host.isBlank()) {
            return CustomTemplateValidationError.INVALID_TEMPLATE
        }
        return null
    }

    private fun hasValidPlaceholders(trimmed: String): Boolean {
        val urlPlaceholderCount = trimmed.split(PLACEHOLDER_URL).size - 1
        val decomposedTokens = listOf(PLACEHOLDER_OWNER, PLACEHOLDER_REPO, PLACEHOLDER_REF, PLACEHOLDER_PATH)
        val hasDecomposedAny = decomposedTokens.any { it in trimmed }
        val hasDecomposedAll = decomposedTokens.all { it in trimmed }
        return (urlPlaceholderCount == 1 && !hasDecomposedAny) || (urlPlaceholderCount == 0 && hasDecomposedAll)
    }

    fun supportedTrafficKinds(template: String): Set<TrafficKind> {
        if (validateCustomTemplate(template) != null) return emptySet()
        return if (PLACEHOLDER_URL in template) {
            setOf(TrafficKind.RELEASE_ASSET, TrafficKind.RAW_FILE)
        } else {
            setOf(TrafficKind.RAW_FILE)
        }
    }

    fun extractHost(
        templateOrUrl: String,
        fallback: String = "unknown",
    ): String {
        val sample =
            templateOrUrl
                .trim()
                .replace(PLACEHOLDER_URL, PROBE_URL)
                .replace(PLACEHOLDER_OWNER, "octocat")
                .replace(PLACEHOLDER_REPO, "Hello-World")
                .replace(PLACEHOLDER_REF, "master")
                .replace(PLACEHOLDER_PATH, "README")
        return runCatching { Url(sample).host.lowercase() }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: fallback
    }

    fun rewrite(
        originalUrl: String,
        template: String,
    ): String? = applyTemplate(template, originalUrl)

    fun applyTemplate(
        template: String,
        githubUrl: String,
    ): String? =
        when {
            PLACEHOLDER_URL in template -> template.replace(PLACEHOLDER_URL, githubUrl)
            PLACEHOLDER_OWNER in template -> applyDecomposedTemplate(template, githubUrl)
            else -> null
        }

    fun probeUrl(template: String?): String = mirrorProbeUrl(template) ?: PROBE_URL

    fun mirrorProbeUrl(template: String?): String? = if (template == null) PROBE_URL else applyTemplate(template, PROBE_URL)

    private const val PROBE_URL = "https://raw.githubusercontent.com/octocat/Hello-World/master/README"

    private fun applyDecomposedTemplate(
        template: String,
        githubUrl: String,
    ): String? {
        val parts = decompose(githubUrl) ?: return null
        return template
            .replace("{owner}", parts.owner)
            .replace("{repo}", parts.repo)
            .replace("{ref}", parts.ref)
            .replace("{path}", parts.path)
    }

    private data class Decomposed(
        val owner: String,
        val repo: String,
        val ref: String,
        val path: String,
    )

    private fun decompose(githubUrl: String): Decomposed? {
        val parsed = runCatching { Url(githubUrl) }.getOrNull() ?: return null
        val host = parsed.host.lowercase()
        val segments =
            parsed.encodedPath
                .trimStart('/')
                .split('/')
                .filter { it.isNotEmpty() }
        return when (host) {
            "raw.githubusercontent.com" -> {
                if (segments.size < 4) return null
                Decomposed(
                    owner = segments[0],
                    repo = segments[1],
                    ref = segments[2],
                    path = segments.drop(3).joinToString("/"),
                )
            }

            "github.com" -> {
                if (segments.size < 5) return null
                val verb = segments[2]
                if (verb != "raw" && verb != "blob") return null
                Decomposed(
                    owner = segments[0],
                    repo = segments[1],
                    ref = segments[3],
                    path = segments.drop(4).joinToString("/"),
                )
            }

            else -> {
                null
            }
        }
    }
}

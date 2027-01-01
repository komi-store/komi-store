package zed.rainxch.githubstore.app.deeplink

import io.ktor.http.Url
import io.ktor.http.decodeURLPart
import io.ktor.http.decodeURLQueryComponent

object DeepLinkParser {
    private val INVALID_CHARS = setOf('/', '\\', '?', '#', '@', ':', '*', '"', '<', '>', '|', '%', '&', '=')

    private val FORBIDDEN_PATTERNS = listOf("..", "~", "\u0000")

    private val EXCLUDED_PATHS =
        setOf(
            "about",
            "account",
            "admin",
            "api",
            "apps",
            "articles",
            "blog",
            "business",
            "collections",
            "contact",
            "dashboard",
            "enterprises",
            "events",
            "explore",
            "features",
            "home",
            "issues",
            "marketplace",
            "new",
            "notifications",
            "orgs",
            "pricing",
            "pulls",
            "search",
            "security",
            "settings",
            "showcases",
            "site",
            "sponsors",
            "topics",
            "trending",
            "team",
        )

    private val BASE64URL_RE = Regex("^[A-Za-z0-9_-]+$")

    private val PACKAGE_NAME_RE = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$")

    private const val MAX_PACKAGE_NAME_LENGTH = 255

    fun parse(uri: String): DeepLinkDestination {
        return when {
            uri == "githubstore://home" || uri == "githubstore://home/" -> {
                DeepLinkDestination.Home
            }

            uri == "githubstore://apps" || uri == "githubstore://apps/" || uri.startsWith("githubstore://apps?") -> {
                DeepLinkDestination.Apps
            }

            uri.startsWith("githubstore://auth?") || uri.startsWith("githubstore://auth/?") -> {
                parseAuthCallback(uri)
            }

            uri.startsWith("githubstore://repo/") -> {
                val path = uri.removePrefix("githubstore://repo/")
                parseOwnerRepo(decodePath(path))
            }

            uri.startsWith("https://github.com/") -> {
                val path =
                    uri
                        .removePrefix("https://github.com/")
                        .substringBefore('?')
                        .substringBefore('#')
                val decoded = decodePath(path)

                val parts = decoded.split("/").filter { it.isNotEmpty() }
                if (parts.size >= 2) {
                    val owner = parts[0]
                    val repo = parts[1].removeSuffix(".git")
                    if (isStrictlyValidOwnerRepo(owner, repo)) {
                        return DeepLinkDestination.Repository(owner, repo)
                    }
                }
                DeepLinkDestination.None
            }

            uri == "githubstore://tweaks/feedback" || uri == "githubstore://feedback" -> {
                DeepLinkDestination.Feedback
            }

            uri == "githubstore://tweaks" || uri == "githubstore://tweaks/" -> {
                DeepLinkDestination.Tweaks
            }

            uri == "githubstore://about" || uri == "githubstore://tweaks/app-info" -> {
                DeepLinkDestination.About
            }

            uri == "githubstore://tweaks/licenses" -> {
                DeepLinkDestination.TweaksLicenses
            }

            uri == "githubstore://search" || uri == "githubstore://search/" -> {
                DeepLinkDestination.Search
            }

            uri == "githubstore://favourites" || uri == "githubstore://favourites/" -> {
                DeepLinkDestination.Favourites
            }

            uri == "githubstore://recent" || uri == "githubstore://recent/" -> {
                DeepLinkDestination.RecentlyViewed
            }

            uri.startsWith("market://details?") -> {
                extractQueryParam(uri, "id")
                    ?.takeIf { it.length <= MAX_PACKAGE_NAME_LENGTH && PACKAGE_NAME_RE.matches(it) }
                    ?.let { DeepLinkDestination.MarketDetails(it) }
                    ?: DeepLinkDestination.None
            }

            uri.startsWith("https://github-store.org/app/") -> {
                extractQueryParam(uri, "repo")?.let { repoParam ->
                    parseOwnerRepo(repoParam)
                } ?: DeepLinkDestination.None
            }

            else -> {
                DeepLinkDestination.None
            }
        }
    }

    private fun decodePath(value: String): String = runCatching { value.decodeURLPart() }.getOrDefault(value)

    private fun decodeQueryValue(value: String): String =
        runCatching { value.decodeURLQueryComponent(plusIsSpace = true) }.getOrDefault(value)

    private fun parseOwnerRepo(path: String): DeepLinkDestination {
        val parts = path.split("/").filter { it.isNotEmpty() }
        return if (parts.size >= 2) {
            val owner = parts[0]
            val repo = parts[1].removeSuffix(".git")
            if (isStrictlyValidOwnerRepo(owner, repo)) {
                DeepLinkDestination.Repository(owner, repo)
            } else {
                DeepLinkDestination.None
            }
        } else {
            DeepLinkDestination.None
        }
    }

    private fun isStrictlyValidOwnerRepo(
        owner: String,
        repo: String,
    ): Boolean {
        if (owner.isEmpty() || repo.isEmpty()) {
            return false
        }

        if (owner.any { it in INVALID_CHARS } || repo.any { it in INVALID_CHARS }) {
            return false
        }

        if (FORBIDDEN_PATTERNS.any { pattern ->
                owner.contains(pattern, ignoreCase = true) ||
                    repo.contains(pattern, ignoreCase = true)
            }
        ) {
            return false
        }

        if (owner.any { it.isISOControl() } || repo.any { it.isISOControl() }) {
            return false
        }

        if (owner.contains(' ') || repo.contains(' ')) {
            return false
        }

        if (EXCLUDED_PATHS.contains(owner.lowercase())) {
            return false
        }

        if (owner.length > 39 || repo.length > 100) {
            return false
        }

        if (!owner.first().isLetterOrDigit() || !repo.first().isLetterOrDigit()) {
            return false
        }

        return true
    }

    private fun parseAuthCallback(uri: String): DeepLinkDestination {
        val state = extractQueryParam(uri, "state") ?: return DeepLinkDestination.None
        if (state.isEmpty() || state.length > 256 || !BASE64URL_RE.matches(state)) {
            return DeepLinkDestination.None
        }

        val handoff = extractQueryParam(uri, "handoff")
        if (handoff != null) {
            if (handoff.isEmpty() || handoff.length > 256 || !BASE64URL_RE.matches(handoff)) {
                return DeepLinkDestination.None
            }
            return DeepLinkDestination.AuthHandoff(handoffId = handoff, state = state)
        }

        val error = extractQueryParam(uri, "error")
        if (error != null) {
            val sanitized = error.take(64).filter { it.isLetterOrDigit() || it == '_' || it == '-' }
            if (sanitized.isEmpty()) return DeepLinkDestination.None
            return DeepLinkDestination.AuthError(reason = sanitized, state = state)
        }

        return DeepLinkDestination.None
    }

    private fun extractQueryParam(
        uri: String,
        key: String,
    ): String? {
        val parsed = runCatching { Url(uri).parameters[key] }.getOrNull()
        if (parsed != null) return parsed
        val queryStart = uri.indexOf('?')
        if (queryStart == -1) return null
        return uri
            .substring(queryStart + 1)
            .substringBefore('#')
            .split('&')
            .firstNotNullOfOrNull { param ->
                val keyValue = param.split('=', limit = 2)
                if (keyValue.size == 2 && keyValue[0] == key) decodeQueryValue(keyValue[1]) else null
            }
    }

    fun extractSupportedUrl(text: String): String? {
        val regex =
            """https?://(?:www\.)?(?:github\.com|github-store\.org)(?=[/\s?#]|$)[^\s<>"')\],;!]*""".toRegex(
                RegexOption.IGNORE_CASE,
            )
        // Not in the regex: ignoring case, Android would also match k and s against a non-ASCII range.
        return regex
            .find(text)
            ?.value
            ?.takeWhile { it < '\u0080' }
            ?.trimEnd('.')
    }
}

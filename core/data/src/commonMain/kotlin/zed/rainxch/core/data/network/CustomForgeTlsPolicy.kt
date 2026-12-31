package zed.rainxch.core.data.network

import io.ktor.http.Url
import zed.rainxch.core.data.mirror.BundledMirrors

// Restricts Android user-installed CA trust strictly to user-added private Forgejo instances.
// Public code hosts, the Komi backend, and all release/API mirrors always stay on system CAs only.
internal object CustomForgeTlsPolicy {
    private val PUBLIC_HOST_SUFFIXES =
        listOf(
            "github.com",
            "githubusercontent.com",
            "codeberg.org",
            "github-store.org",
            "komi-store.org",
        )

    private val EXCLUDED_EXACT_HOSTS: Set<String> by lazy {
        buildSet {
            extractHostOrNull(BACKEND_ORIGIN)?.let(::add)
            BundledMirrors.ALL.forEach { mirror ->
                mirror.urlTemplate?.let(::extractHostOrNull)?.let(::add)
            }
        }
    }

    fun allowsUserCa(
        host: String,
        extraMirrorHosts: Set<String> = emptySet(),
    ): Boolean {
        val normalized = normalizeHost(host)
        val isPublic =
            normalized == null ||
                PUBLIC_HOST_SUFFIXES.any { suffix -> normalized == suffix || normalized.endsWith(".$suffix") }
        val isExcludedMirror =
            normalized != null &&
                (
                    normalized in EXCLUDED_EXACT_HOSTS ||
                        extraMirrorHosts.any { candidate -> normalizeHost(candidate) == normalized }
                )
        return !isPublic && !isExcludedMirror
    }

    private fun normalizeHost(raw: String): String? {
        val trimmed = raw.trim().lowercase()
        if (trimmed.isEmpty()) return null
        val hostPart =
            if (trimmed.contains("://")) {
                extractHostOrNull(trimmed)
            } else {
                trimmed.substringBefore('/').substringBefore(':')
            }
        return hostPart?.removeSurrounding("[", "]")?.takeIf { it.isNotEmpty() }
    }

    private fun extractHostOrNull(rawUrl: String): String? {
        val probe = rawUrl.replace("{url}", "example.com")
        val normalized = if (probe.contains("://")) probe else "https://$probe"
        return runCatching { Url(normalized).host }
            .getOrNull()
            ?.removeSurrounding("[", "]")
            ?.lowercase()
            ?.takeIf { it.isNotEmpty() }
    }
}

package zed.rainxch.core.domain.utils

import zed.rainxch.core.domain.model.repository.RepositoryReference
import zed.rainxch.core.domain.model.repository.RepositorySource
import zed.rainxch.core.domain.model.transfer.ExportedApp

object RepositoryUrlParser {
    private val urlRegex =
        Regex(
            """^(?:https?://)?([^/\s]+)/([^/\s]+)/([^/\s?#]+)(?:[/?#].*)?$""",
            RegexOption.IGNORE_CASE,
        )

    private val knownForgejoHosts =
        setOf(
            "codeberg.org",
            "git.disroot.org",
            "gitea.com",
        )

    fun sourceForNativeImport(
        app: ExportedApp,
        additionalForgejoHosts: Set<String> = emptySet(),
    ): RepositorySource? {
        if (app.repoUrl.isBlank()) return RepositorySource.GitHub
        return parse(app.repoUrl, additionalForgejoHosts)
            ?.takeIf { ref ->
                // An imported file may only select a built-in forge or one configured on this device.
                val allowed = ref.source == RepositorySource.GitHub || isKnownForge(ref.source.host, additionalForgejoHosts)
                allowed && ref.owner.equals(app.repoOwner, ignoreCase = true) && ref.repo.equals(app.repoName, ignoreCase = true)
            }?.source
    }

    fun parse(
        rawUrl: String,
        additionalForgejoHosts: Set<String> = emptySet(),
    ): RepositoryReference? {
        val trimmed = rawUrl.trim().trimEnd('/')
        val match = urlRegex.matchEntire(trimmed) ?: return null
        val host = match.groupValues[1].lowercase()
        val owner = match.groupValues[2]
        val repo = stripGitSuffix(match.groupValues[3])
        if (owner.isEmpty() || repo.isEmpty()) return null

        val source =
            when {
                host == "github.com" || host == "www.github.com" -> RepositorySource.GitHub
                isKnownForge(host, additionalForgejoHosts) || looksLikeForgejoHost(host) -> RepositorySource.Forgejo(host)
                else -> return null
            }
        return RepositoryReference(source, owner, repo)
    }

    private fun isKnownForge(
        host: String,
        additionalForgejoHosts: Set<String>,
    ): Boolean = host in knownForgejoHosts || additionalForgejoHosts.any { it.trim().lowercase() == host }

    private fun stripGitSuffix(name: String): String =
        if (name.length > 4 && name.regionMatches(name.length - 4, ".git", 0, 4, ignoreCase = true)) {
            name.substring(0, name.length - 4)
        } else {
            name
        }

    private fun looksLikeForgejoHost(host: String): Boolean {
        val lower = host.lowercase()

        return lower.contains("forgejo") ||
            lower.contains("gitea") ||
            lower.startsWith("git.")
    }
}

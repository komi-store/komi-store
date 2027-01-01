package zed.rainxch.search.data.repository

import zed.rainxch.core.domain.model.account.HostNames
import zed.rainxch.core.domain.model.repository.RepositoryReference
import zed.rainxch.core.domain.model.repository.RepositorySource
import zed.rainxch.core.domain.utils.RepositoryUrlParser
import zed.rainxch.domain.model.SearchSource

private val FORGE_PATH_SEGMENT = Regex("""[A-Za-z0-9_.-]+""")

internal fun forgeSearchLink(
    query: String,
    source: SearchSource,
): RepositoryReference? {
    val url = query.trim()
    val selectedHost = (source as? SearchSource.Forgejo)?.host?.lowercase()
    val hosts = setOfNotNull(HostNames.CODEBERG, selectedHost)
    val reference = RepositoryUrlParser.parse(url, hosts) ?: return null
    val validPath =
        listOf(reference.owner, reference.repo).all { part ->
            part.matches(FORGE_PATH_SEGMENT) && part.any { it.isLetterOrDigit() }
        }
    // The shared parser also accepts guessed forge hosts. Only contact Codeberg or the selected forge.
    val supported = reference.source is RepositorySource.Forgejo && reference.source.host in hosts
    return reference.takeIf { supported && validPath && url.none { it.isWhitespace() } }
}

package zed.rainxch.core.data.network

import zed.rainxch.core.domain.model.account.HostNames
import zed.rainxch.core.domain.repository.HostTokenRepository
import kotlin.coroutines.cancellation.CancellationException

/**
 * Tokens for release asset downloads from forges other than GitHub (Forgejo, Gitea, Codeberg).
 * GitHub downloads keep using [GithubAssetAuth]. This matches what HostTokenInterceptor sends to
 * the forge APIs, so a private repo's asset downloads with the same token as its release list.
 */
object ForgeAssetAuth {
    /** The token saved under Tweaks > Access Tokens for [url]'s host, or null. HTTPS only. */
    suspend fun tokenFor(
        url: String,
        repository: HostTokenRepository?,
    ): String? {
        val host = tokenHostOf(url)
        if (repository == null || host == null) return null
        return try {
            repository.get(host)?.token?.takeIf { it.isNotBlank() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    /** The token store key for a non-GitHub HTTPS [url], or null when no forge token applies. */
    private fun tokenHostOf(url: String): String? {
        val authority =
            url
                .substringAfter("://")
                .substringBefore('/')
                .substringBefore('?')
                .substringBefore('#')
        val host = HostNames.apiHostToTokenHost(authority)
        val applies =
            url.startsWith("https://", ignoreCase = true) &&
                !GithubAssetAuth.isGithubHost(url) &&
                host.isNotBlank() &&
                host != HostNames.GITHUB
        return host.takeIf { applies }
    }
}

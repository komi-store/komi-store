package zed.rainxch.core.data.network

import io.ktor.http.URLProtocol
import io.ktor.http.Url
import io.ktor.http.authority
import zed.rainxch.core.data.data_source.TokenStore
import zed.rainxch.core.domain.model.account.HostNames
import zed.rainxch.core.domain.repository.HostTokenRepository

object AssetDownloadAuth {
    suspend fun authorizationFor(
        url: String,
        tokenStore: TokenStore,
        hostTokenRepository: HostTokenRepository?,
    ): String? {
        val parsed = runCatching { Url(url) }.getOrNull()
        return if (parsed == null || parsed.protocol != URLProtocol.HTTPS) {
            null
        } else {
            resolveAuthorizationHeader(url, parsed, tokenStore, hostTokenRepository)
        }
    }

    private suspend fun resolveAuthorizationHeader(
        url: String,
        parsed: Url,
        tokenStore: TokenStore,
        hostTokenRepository: HostTokenRepository?,
    ): String? {
        val githubOAuthToken =
            if (GithubAssetAuth.isGithubHost(url)) {
                tokenStore
                    .currentToken()
                    ?.accessToken
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
            } else {
                null
            }
        if (githubOAuthToken != null) {
            return "Bearer $githubOAuthToken"
        }
        val tokenHost = HostNames.apiHostToTokenHost(parsed.authority)
        val hostPat =
            if (tokenHost.isNotBlank()) {
                hostTokenRepository
                    ?.get(tokenHost)
                    ?.token
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
            } else {
                null
            }
        return hostPat?.let { "token $it" }
    }
}

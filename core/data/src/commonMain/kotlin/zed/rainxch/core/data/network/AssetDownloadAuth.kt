package zed.rainxch.core.data.network

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import zed.rainxch.core.data.data_source.TokenStore
import zed.rainxch.core.domain.repository.HostTokenRepository

// Addresses are read with OkHttp's own parser, so the host checked here is the host the request goes to.
internal object AssetDownloadAuth {
    private const val GITHUB = "https://github.com"
    private const val GITHUB_API = "https://api.github.com"

    suspend fun authorizationFor(
        url: String,
        tokenStore: TokenStore,
        hostTokenRepository: HostTokenRepository?,
    ): String? {
        val target = url.toHttpUrlOrNull()?.takeIf { it.isHttps }?.toString() ?: return null
        val accountToken =
            if (GithubAssetAuth.isGithubHost(target)) readToken { tokenStore.currentToken()?.accessToken } else null
        return accountToken?.let { "Bearer $it" }
            ?: readToken { hostTokenRepository?.savedTokenFor(target) }?.let { "token $it" }
    }

    fun isSameOrigin(
        first: String,
        second: String,
    ): Boolean {
        val origin = originOf(first)
        return origin != null && origin == originOf(second)
    }

    private fun originOf(url: String): Triple<String, String, Int>? = url.toHttpUrlOrNull()?.let { Triple(it.scheme, it.host, it.port) }

    // Not HostTokenRepository.get(): it drops "www." and "api." from the host it is asked for, and those are other hosts.
    private suspend fun HostTokenRepository.savedTokenFor(url: String): String? {
        val tokenUrl = if (isSameOrigin(url, GITHUB_API)) GITHUB else url
        return observeAll().first().firstOrNull { isSameOrigin("https://${it.host}", tokenUrl) }?.token
    }

    private suspend fun readToken(read: suspend () -> String?): String? =
        try {
            read()?.trim()?.takeIf { it.isNotEmpty() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
}

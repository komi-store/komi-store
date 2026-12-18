package zed.rainxch.core.data.network

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import zed.rainxch.core.data.data_source.TokenStore
import zed.rainxch.core.data.dto.GithubDeviceTokenSuccessDto
import zed.rainxch.core.data.services.DesktopDownloader
import zed.rainxch.core.data.services.FakeFileLocations
import zed.rainxch.core.domain.model.account.HostNames
import zed.rainxch.core.domain.model.account.HostToken
import zed.rainxch.core.domain.model.account.TokenValidation
import zed.rainxch.core.domain.repository.HostTokenRepository
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class AssetDownloadAuthTest {
    private val hostTokens = FakeHostTokenRepository()
    private val oauthStore = MutableTokenStore()

    @Test
    fun forgejo_host_token_is_sent_only_to_matching_https_host() =
        runBlocking {
            hostTokens.set("forgejo.example.org", "fj-pat")

            assertEquals(
                mapOf("Authorization" to "token fj-pat"),
                AssetDownloadAuth.resolveHeaders(
                    url = "https://forgejo.example.org/owner/repo/releases/download/v1.0/app.apk",
                    tokenStore = oauthStore,
                    hostTokenRepository = hostTokens,
                ),
            )
            assertEquals(
                emptyMap(),
                AssetDownloadAuth.resolveHeaders(
                    url = "https://other.example.org/owner/repo/releases/download/v1.0/app.apk",
                    tokenStore = oauthStore,
                    hostTokenRepository = hostTokens,
                ),
            )
            assertEquals(
                emptyMap(),
                AssetDownloadAuth.resolveHeaders(
                    url = "https://forgejo.example.org.evil.com/owner/repo/releases/download/v1.0/app.apk",
                    tokenStore = oauthStore,
                    hostTokenRepository = hostTokens,
                ),
            )
            assertEquals(
                emptyMap(),
                AssetDownloadAuth.resolveHeaders(
                    url = "https://sub.forgejo.example.org/owner/repo/releases/download/v1.0/app.apk",
                    tokenStore = oauthStore,
                    hostTokenRepository = hostTokens,
                ),
            )
            assertEquals(
                emptyMap(),
                AssetDownloadAuth.resolveHeaders(
                    url = "https://mirror.example.com/https://forgejo.example.org/owner/repo/releases/download/v1.0/app.apk",
                    tokenStore = oauthStore,
                    hostTokenRepository = hostTokens,
                ),
            )
        }

    @Test
    fun host_token_with_port_matches_only_that_port() =
        runBlocking {
            hostTokens.set("git.example.com:3000", "port-pat")

            assertEquals(
                mapOf("Authorization" to "token port-pat"),
                AssetDownloadAuth.resolveHeaders(
                    url = "https://git.example.com:3000/owner/repo/releases/download/v1/app.apk",
                    tokenStore = oauthStore,
                    hostTokenRepository = hostTokens,
                ),
            )
            assertEquals(
                emptyMap(),
                AssetDownloadAuth.resolveHeaders(
                    url = "https://git.example.com/owner/repo/releases/download/v1/app.apk",
                    tokenStore = oauthStore,
                    hostTokenRepository = hostTokens,
                ),
            )
        }

    @Test
    fun plain_http_never_receives_tokens() =
        runBlocking {
            hostTokens.set("forgejo.example.org", "fj-pat")
            oauthStore.token = GithubDeviceTokenSuccessDto(accessToken = "gh-oauth", tokenType = "bearer")

            assertEquals(
                emptyMap(),
                AssetDownloadAuth.resolveHeaders(
                    url = "http://forgejo.example.org/owner/repo/releases/download/v1/app.apk",
                    tokenStore = oauthStore,
                    hostTokenRepository = hostTokens,
                ),
            )
            assertEquals(
                emptyMap(),
                AssetDownloadAuth.resolveHeaders(
                    url = "http://github.com/owner/repo/releases/download/v1/app.apk",
                    tokenStore = oauthStore,
                    hostTokenRepository = hostTokens,
                ),
            )
        }

    @Test
    fun github_oauth_wins_over_host_pat_and_sets_octet_stream_on_api_host() =
        runBlocking {
            hostTokens.set("github.com", "gh-pat")
            oauthStore.token = GithubDeviceTokenSuccessDto(accessToken = "gh-oauth", tokenType = "bearer")

            assertEquals(
                mapOf(
                    "Authorization" to "Bearer gh-oauth",
                    "Accept" to "application/octet-stream",
                ),
                AssetDownloadAuth.resolveHeaders(
                    url = "https://api.github.com/repos/owner/repo/releases/assets/42",
                    tokenStore = oauthStore,
                    hostTokenRepository = hostTokens,
                ),
            )
            assertEquals(
                mapOf("Authorization" to "Bearer gh-oauth"),
                AssetDownloadAuth.resolveHeaders(
                    url = "https://github.com/owner/repo/releases/download/v1/app.apk",
                    tokenStore = oauthStore,
                    hostTokenRepository = hostTokens,
                ),
            )
        }

    @Test
    fun github_pat_applies_to_github_api_when_not_signed_in_but_not_cdn() =
        runBlocking {
            hostTokens.set("github.com", "gh-pat")

            assertEquals(
                mapOf(
                    "Authorization" to "token gh-pat",
                    "Accept" to "application/octet-stream",
                ),
                AssetDownloadAuth.resolveHeaders(
                    url = "https://api.github.com/repos/owner/repo/releases/assets/42",
                    tokenStore = oauthStore,
                    hostTokenRepository = hostTokens,
                ),
            )
            assertEquals(
                emptyMap(),
                AssetDownloadAuth.resolveHeaders(
                    url = "https://objects.githubusercontent.com/github-production-release-asset/42",
                    tokenStore = oauthStore,
                    hostTokenRepository = hostTokens,
                ),
            )
        }

    @Test
    fun desktop_downloader_request_attaches_forgejo_pat_and_range() =
        runBlocking {
            hostTokens.set("forgejo.example.org", "fj-pat")
            val downloader =
                DesktopDownloader(
                    files = FakeFileLocations(File(".")),
                    tokenStore = oauthStore,
                    digestVerifier = DesktopDigestVerifier(),
                    hostTokenRepository = hostTokens,
                )

            val request =
                downloader.buildRequest(
                    url = "https://forgejo.example.org/owner/repo/releases/download/v1.0/app.apk",
                    rangeHeader = "bytes=1024-",
                )

            assertEquals("token fj-pat", request.header("Authorization"))
            assertEquals("bytes=1024-", request.header("Range"))
            assertNull(request.header("Accept"))
        }

    private class MutableTokenStore : TokenStore {
        var token: GithubDeviceTokenSuccessDto? = null

        override fun tokenFlow(): Flow<GithubDeviceTokenSuccessDto?> = MutableStateFlow(token)

        override suspend fun currentToken(): GithubDeviceTokenSuccessDto? = token

        override fun blockingCurrentToken(): GithubDeviceTokenSuccessDto? = token

        override suspend fun save(token: GithubDeviceTokenSuccessDto) {
            this.token = token
        }

        override suspend fun clear() {
            token = null
        }

        override suspend fun isTokenExpired(): Boolean = false
    }

    private class FakeHostTokenRepository : HostTokenRepository {
        private val tokens = MutableStateFlow<List<HostToken>>(emptyList())

        override fun observeAll(): Flow<List<HostToken>> = tokens

        override suspend fun get(host: String): HostToken? {
            val normalized = HostNames.normalize(host)
            return tokens.value.firstOrNull { it.host == normalized }
        }

        override suspend fun set(
            host: String,
            token: String,
            displayName: String?,
        ) {
            val key = HostNames.normalize(host)
            tokens.value = tokens.value.filterNot { it.host == key } +
                HostToken(host = key, token = token, displayName = displayName, createdAtEpochMillis = 0L)
        }

        override suspend fun delete(host: String) {
            val key = HostNames.normalize(host)
            tokens.value = tokens.value.filterNot { it.host == key }
        }

        override suspend fun validate(
            host: String,
            token: String,
        ): Result<TokenValidation> = Result.failure(UnsupportedOperationException())
    }
}

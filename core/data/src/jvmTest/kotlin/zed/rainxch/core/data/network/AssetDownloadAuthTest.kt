package zed.rainxch.core.data.network

import kotlinx.coroutines.runBlocking
import zed.rainxch.core.data.scheduling.FakeHostTokenRepository
import zed.rainxch.core.data.scheduling.FakeTokenStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class AssetDownloadAuthTest {
    private val hostTokens = FakeHostTokenRepository()
    private val account = FakeTokenStore()

    private suspend fun authorizationFor(url: String): String? = AssetDownloadAuth.authorizationFor(url, account, hostTokens)

    @Test
    fun forgejo_host_token_is_sent_only_to_matching_https_host() =
        runBlocking {
            hostTokens.set("forgejo.example.org", "fj-pat")

            assertEquals("token fj-pat", authorizationFor("https://forgejo.example.org/o/r/releases/download/v1.0/app.apk"))
            assertNull(authorizationFor("https://other.example.org/o/r/releases/download/v1.0/app.apk"))
            assertNull(authorizationFor("https://forgejo.example.org.evil.com/o/r/releases/download/v1.0/app.apk"))
            assertNull(authorizationFor("https://sub.forgejo.example.org/o/r/releases/download/v1.0/app.apk"))
            assertNull(
                authorizationFor("https://mirror.example.com/https://forgejo.example.org/o/r/releases/download/v1.0/app.apk"),
            )
        }

    @Test
    fun host_token_with_port_matches_only_that_port() =
        runBlocking {
            hostTokens.set("git.example.com:3000", "port-pat")

            assertEquals("token port-pat", authorizationFor("https://git.example.com:3000/o/r/releases/download/v1/app.apk"))
            assertNull(authorizationFor("https://git.example.com/o/r/releases/download/v1/app.apk"))
        }

    @Test
    fun plain_http_never_receives_tokens() =
        runBlocking {
            hostTokens.set("forgejo.example.org", "fj-pat")
            account.setToken("gh-oauth")

            assertNull(authorizationFor("http://forgejo.example.org/o/r/releases/download/v1/app.apk"))
            assertNull(authorizationFor("http://github.com/o/r/releases/download/v1/app.apk"))
        }

    @Test
    fun github_oauth_wins_over_host_pat() =
        runBlocking {
            hostTokens.set("github.com", "gh-pat")
            account.setToken("gh-oauth")

            assertEquals("Bearer gh-oauth", authorizationFor("https://api.github.com/repos/o/r/releases/assets/42"))
            assertEquals("Bearer gh-oauth", authorizationFor("https://github.com/o/r/releases/download/v1/app.apk"))
        }

    @Test
    fun github_pat_applies_to_github_api_when_not_signed_in_but_not_cdn() =
        runBlocking {
            hostTokens.set("github.com", "gh-pat")

            assertEquals("token gh-pat", authorizationFor("https://api.github.com/repos/o/r/releases/assets/42"))
            assertNull(authorizationFor("https://objects.githubusercontent.com/github-production-release-asset/42"))
        }
}

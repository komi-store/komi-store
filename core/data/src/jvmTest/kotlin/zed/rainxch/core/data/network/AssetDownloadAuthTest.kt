package zed.rainxch.core.data.network

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import zed.rainxch.core.data.scheduling.FakeHostTokenRepository
import zed.rainxch.core.data.scheduling.FakeTokenStore
import zed.rainxch.core.domain.model.account.HostToken
import zed.rainxch.core.domain.repository.HostTokenRepository
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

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

    @Test
    fun a_github_pat_stays_on_the_usual_port_of_the_two_hosts_that_serve_assets() =
        runBlocking {
            hostTokens.set("github.com", "gh-pat")

            assertEquals("token gh-pat", authorizationFor("https://github.com:443/o/r/releases/download/v1/app.apk"))
            assertNull(authorizationFor("https://api.github.com:8443/repos/o/r/releases/assets/42"))
            assertNull(authorizationFor("https://raw.githubusercontent.com/o/r/main/app.apk"))
        }

    @Test
    fun www_and_api_names_are_other_hosts() =
        runBlocking {
            hostTokens.set("example.org", "fj-pat")

            assertNull(authorizationFor("https://www.example.org/o/r/releases/download/v1/app.apk"))
            assertNull(authorizationFor("https://api.example.org/o/r/releases/download/v1/app.apk"))
        }

    @Test
    fun an_ipv6_host_matches_with_its_port() =
        runBlocking {
            hostTokens.set("[fd00::5]:3000", "lan-pat")

            assertEquals("token lan-pat", authorizationFor("https://[fd00::5]:3000/o/r/releases/download/v1/app.apk"))
            assertNull(authorizationFor("https://[fd00::5]/o/r/releases/download/v1/app.apk"))
        }

    @Test
    fun an_address_that_only_looks_like_the_host_gets_nothing() =
        runBlocking {
            hostTokens.set("forgejo.example.org", "fj-pat")
            account.setToken("gh-oauth")

            assertNull(authorizationFor("https://forgejo.example.org@evil.com/app.apk"))
            assertNull(authorizationFor("""https://evil.com\@forgejo.example.org/app.apk"""))
            assertNull(authorizationFor("""https://evil.com\@github.com/app.apk"""))
            assertNull(authorizationFor("https://evil.com/?u=https://forgejo.example.org"))
            assertNull(authorizationFor("forgejo.example.org/app.apk"))
        }

    @Test
    fun a_token_store_that_fails_leaves_the_download_without_a_token() =
        runBlocking {
            val broken =
                object : HostTokenRepository by hostTokens {
                    override fun observeAll(): Flow<List<HostToken>> = flow { throw IOException("keystore") }
                }

            assertNull(AssetDownloadAuth.authorizationFor("https://forgejo.example.org/app.apk", account, broken))
        }

    @Test
    fun the_same_origin_is_the_same_scheme_host_and_port() {
        assertTrue(AssetDownloadAuth.isSameOrigin("https://git.example.org/a", "https://GIT.example.org:443/b"))
        assertFalse(AssetDownloadAuth.isSameOrigin("https://git.example.org/a", "http://git.example.org/a"))
        assertFalse(AssetDownloadAuth.isSameOrigin("https://git.example.org/a", "https://git.example.org:3000/a"))
        assertFalse(AssetDownloadAuth.isSameOrigin("https://git.example.org/a", "https://cdn.example.org/a"))
        assertFalse(AssetDownloadAuth.isSameOrigin("not an address", "not an address"))
    }
}

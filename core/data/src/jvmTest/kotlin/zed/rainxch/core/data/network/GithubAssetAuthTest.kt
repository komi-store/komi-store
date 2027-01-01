package zed.rainxch.core.data.network

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GithubAssetAuthTest {
    @Test
    fun host_of_extracts_ipv6_ipv4_and_domain_without_brackets_or_port() {
        assertEquals("::1", GithubAssetAuth.hostOf("http://[::1]:8080/releases/app.apk"))
        assertEquals("127.0.0.1", GithubAssetAuth.hostOf("http://127.0.0.1:8080/releases/app.apk"))
        assertEquals("github.com", GithubAssetAuth.hostOf("https://GitHub.com:443/owner/repo/releases"))
        assertNull(GithubAssetAuth.hostOf("not-a-url/path"))
    }

    @Test
    fun is_github_host_accepts_https_github_domains_only() {
        assertTrue(GithubAssetAuth.isGithubHost("https://github.com/owner/repo/releases/download/v1/app.apk"))
        assertTrue(GithubAssetAuth.isGithubHost("https://objects.githubusercontent.com/file.apk"))
        assertFalse(GithubAssetAuth.isGithubHost("http://github.com/owner/repo"))
        assertFalse(GithubAssetAuth.isGithubHost("https://[::1]:8080/github.com"))
    }
}

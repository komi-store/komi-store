package zed.rainxch.core.data.network

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CustomForgeTlsPolicyTest {
    @Test
    fun excludes_public_hosts_backend_and_mirrors_while_allowing_custom_forgejo() {
        assertFalse(CustomForgeTlsPolicy.allowsUserCa("github.com"))
        assertFalse(CustomForgeTlsPolicy.allowsUserCa("api.github.com"))
        assertFalse(CustomForgeTlsPolicy.allowsUserCa("raw.githubusercontent.com"))
        assertFalse(CustomForgeTlsPolicy.allowsUserCa("codeberg.org"))
        assertFalse(CustomForgeTlsPolicy.allowsUserCa("api.github-store.org"))
        assertFalse(CustomForgeTlsPolicy.allowsUserCa("ghfast.top"))
        assertFalse(CustomForgeTlsPolicy.allowsUserCa("gh-proxy.com"))
        assertFalse(CustomForgeTlsPolicy.allowsUserCa("fastly.jsdelivr.net"))
        assertFalse(CustomForgeTlsPolicy.allowsUserCa("custom-mirror.internal", setOf("custom-mirror.internal")))
        assertTrue(CustomForgeTlsPolicy.allowsUserCa("git.lan.example"))
        assertTrue(CustomForgeTlsPolicy.allowsUserCa("forge.my-homelab.local"))
    }
}

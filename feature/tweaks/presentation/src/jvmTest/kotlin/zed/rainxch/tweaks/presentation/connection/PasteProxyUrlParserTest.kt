package zed.rainxch.tweaks.presentation.connection

import zed.rainxch.tweaks.presentation.model.ProxyType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PasteProxyUrlParserTest {
    @Test
    fun parses_ipv6_and_ipv4_proxy_urls_without_truncating_host() {
        assertEquals(
            PastedProxy(type = ProxyType.HTTP, host = "::1", port = 8080, username = null, password = null),
            parseProxyUrl("http://[::1]:8080/path"),
        )
        assertEquals(
            PastedProxy(type = ProxyType.HTTP, host = "127.0.0.1", port = 8080, username = null, password = null),
            parseProxyUrl("http://127.0.0.1:8080"),
        )
        assertEquals(
            PastedProxy(type = ProxyType.SOCKS, host = "::1", port = 1080, username = "alice", password = "secret"),
            parseProxyUrl("socks5://alice:secret@[::1]:1080"),
        )
    }

    @Test
    fun decodes_utf8_credentials_and_rejects_missing_port() {
        assertEquals(
            PastedProxy(type = ProxyType.HTTP, host = "127.0.0.1", port = 3128, username = "中文", password = "密码"),
            parseProxyUrl("http://%E4%B8%AD%E6%96%87:%E5%AF%86%E7%A0%81@127.0.0.1:3128"),
        )
        assertNull(parseProxyUrl("http://127.0.0.1"))
        assertNull(parseProxyUrl("ftp://127.0.0.1:21"))
    }
}

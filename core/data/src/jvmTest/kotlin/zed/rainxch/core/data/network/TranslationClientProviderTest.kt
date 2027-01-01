package zed.rainxch.core.data.network

import com.sun.net.httpserver.HttpServer
import io.ktor.client.engine.cio.FailToConnectException
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import zed.rainxch.core.domain.model.settings.ProxyConfig
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class TranslationClientProviderTest {
    private val proxyConfig = MutableStateFlow<ProxyConfig?>(ProxyConfig.None)
    private val provider = TranslationClientProvider(proxyConfig)
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
    private val systemProxies = ProxySelector.getDefault()
    private val serverUrl get() = "http://127.0.0.1:${server.address.port}"

    @AfterTest
    fun tearDown() {
        ProxySelector.setDefault(systemProxies)
        provider.close()
        server.stop(0)
    }

    @Test
    fun https_uses_the_shared_client_whatever_the_setting() =
        runBlocking {
            assertSame(provider.client, provider.clientFor("https://api.openai.com/v1", allowInsecureHttp = false))
            assertSame(provider.client, provider.clientFor("HTTPS://192.168.1.10/v1", allowInsecureHttp = true))
        }

    @Test
    fun plain_http_is_refused_while_the_setting_is_off() {
        assertRefused("http://127.0.0.1:11434/v1", allowInsecureHttp = false)
        assertRefused("HTTP://192.168.1.10:11434/v1", allowInsecureHttp = false)
    }

    @Test
    fun plain_http_to_a_public_address_is_refused_even_with_the_setting_on() {
        assertRefused("http://8.8.8.8/v1", allowInsecureHttp = true)
        assertRefused("http://192.168.1.10@8.8.8.8/v1", allowInsecureHttp = true)
        assertRefused("http://[2001:4860:4860::8888]/v1", allowInsecureHttp = true)
        assertRefused("http://{@8.8.8.8/}@127.0.0.1/v1", allowInsecureHttp = true)
    }

    @Test
    fun the_local_client_reaches_no_public_server() {
        assertFailsWith<FailToConnectException> {
            runBlocking { provider.clientFor(serverUrl, allowInsecureHttp = true).get("http://8.8.8.8/v1") }
        }
    }

    @Test
    fun local_addresses_leave_out_public_ones_and_start_with_ipv4() =
        runBlocking {
            val addresses = listOf("fd00::1", "8.8.8.8", "192.168.1.10").map(InetAddress::getByName)

            assertEquals(listOf("192.168.1.10", "fd00:0:0:0:0:0:0:1"), LocalNetworkHostResolver.localAddressesIn(addresses))
            assertEquals(emptyList(), LocalNetworkHostResolver.localAddressesOf("8.8.8.8"))
        }

    @Test
    fun plain_http_is_refused_while_the_system_sends_it_through_a_proxy() {
        ProxySelector.setDefault(
            object : ProxySelector() {
                override fun select(uri: URI?): List<Proxy> = listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 1)))

                override fun connectFailed(
                    uri: URI?,
                    address: SocketAddress?,
                    failure: IOException?,
                ) = Unit
            },
        )

        assertRefused("http://192.168.1.10:11434/v1", allowInsecureHttp = true)
    }

    @Test
    fun an_address_without_a_scheme_is_refused() {
        assertRefused("8.8.8.8/v1", allowInsecureHttp = true)
        assertRefused("", allowInsecureHttp = true)
    }

    @Test
    fun a_local_server_answers_over_plain_http_without_the_proxy_set_in_the_app() =
        runBlocking {
            server.createContext("/v1/models") { exchange ->
                exchange.sendResponseHeaders(200, 2)
                exchange.responseBody.use { it.write("ok".toByteArray()) }
            }
            server.start()
            proxyConfig.value = ProxyConfig.Http(host = "127.0.0.1", port = 1)

            val client = provider.clientFor(serverUrl, allowInsecureHttp = true)

            assertEquals("ok", client.get("$serverUrl/v1/models").bodyAsText())
            assertEquals("ok", client.get("http://localhost:${server.address.port}/v1/models").bodyAsText())
        }

    @Test
    fun a_local_server_cannot_redirect_to_another_address() =
        runBlocking {
            server.createContext("/") { exchange ->
                exchange.responseHeaders.add("Location", "http://8.8.8.8/")
                exchange.sendResponseHeaders(302, -1)
                exchange.close()
            }
            server.start()

            val client = provider.clientFor(serverUrl, allowInsecureHttp = true)

            assertEquals(HttpStatusCode.Found, client.get(serverUrl).status)
        }

    private fun assertRefused(
        url: String,
        allowInsecureHttp: Boolean,
    ) {
        assertFailsWith<InsecureHttpNotAllowedException>(url) {
            runBlocking { provider.clientFor(url, allowInsecureHttp) }
        }
    }
}

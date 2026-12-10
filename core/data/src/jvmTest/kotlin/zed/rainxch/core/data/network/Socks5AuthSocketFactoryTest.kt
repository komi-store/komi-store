package zed.rainxch.core.data.network

import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import zed.rainxch.core.domain.model.settings.ProxyConfig
import java.io.DataInputStream
import java.io.IOException
import java.net.Authenticator
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

class Socks5AuthSocketFactoryTest {
    @Test
    fun test_f_concurrent_factories_keep_credentials_isolated_without_global_authenticator() {
        val authenticatorBefore = Authenticator.getDefault()
        LoopbackEchoServer().use { echoServer ->
            MockSocks5Server(
                validUsers = mapOf("alice" to "passA", "bob" to "passB"),
            ).use { socksServer ->
                val aliceFactory =
                    Socks5AuthSocketFactory(
                        proxyHost = "127.0.0.1",
                        proxyPort = socksServer.port,
                        username = "alice",
                        password = "passA",
                    )
                val bobFactory =
                    Socks5AuthSocketFactory(
                        proxyHost = "127.0.0.1",
                        proxyPort = socksServer.port,
                        username = "bob",
                        password = "passB",
                    )

                val pool = Executors.newFixedThreadPool(8)
                val startGate = CountDownLatch(1)
                val futures =
                    (0 until 12).map { idx ->
                        val isAlice = idx % 2 == 0
                        val factory = if (isAlice) aliceFactory else bobFactory
                        val payload = if (isAlice) "hello-alice-$idx\n" else "hello-bob-$idx\n"
                        pool.submit<String> {
                            startGate.await(5, TimeUnit.SECONDS)
                            factory.createSocket("127.0.0.1", echoServer.port).use { socket ->
                                socket.soTimeout = 5_000
                                val out = socket.getOutputStream()
                                out.write(payload.encodeToByteArray())
                                out.flush()
                                socket.getInputStream().bufferedReader().readLine() + "\n"
                            }
                        }
                    }
                startGate.countDown()
                val responses = futures.map { it.get(10, TimeUnit.SECONDS) }
                pool.shutdownNow()

                assertEquals(12, responses.size)
                responses.forEachIndexed { idx, line ->
                    val expected = if (idx % 2 == 0) "hello-alice-$idx\n" else "hello-bob-$idx\n"
                    assertEquals(expected, line)
                }
                assertEquals(6, socksServer.authenticatedUsers.count { it == "alice:passA" })
                assertEquals(6, socksServer.authenticatedUsers.count { it == "bob:passB" })
                assertSame(authenticatorBefore, Authenticator.getDefault())
            }
        }
    }

    @Test
    fun test_f_invalid_credentials_fail_with_io_exception_and_leave_authenticator_untouched() {
        val authenticatorBefore = Authenticator.getDefault()
        LoopbackEchoServer().use { echoServer ->
            MockSocks5Server(validUsers = mapOf("alice" to "passA")).use { socksServer ->
                val badFactory =
                    Socks5AuthSocketFactory(
                        proxyHost = "127.0.0.1",
                        proxyPort = socksServer.port,
                        username = "alice",
                        password = "wrong-password",
                    )
                val thrown =
                    assertFailsWith<IOException> {
                        badFactory.createSocket("127.0.0.1", echoServer.port).close()
                    }
                assertTrue(thrown.message.orEmpty().contains("authentication", ignoreCase = true))
                assertSame(authenticatorBefore, Authenticator.getDefault())
            }
        }
    }

    @Test
    fun test_f_socks5_ipv6_connect_request_encodes_atyp_ipv6_for_all_forms() {
        val loopbackFrame = Socks5Handshake.buildConnectRequest("::1", 443)
        assertEquals(22, loopbackFrame.size)
        assertEquals(Socks5Handshake.ATYP_IPV6, loopbackFrame[3])
        assertContentEquals(
            byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1),
            loopbackFrame.copyOfRange(4, 20),
        )
        assertEquals(1.toByte(), loopbackFrame[20])
        assertEquals(0xBB.toByte(), loopbackFrame[21])

        val compressed = Socks5Handshake.buildConnectRequest("2001:db8::1", 80)
        val bracketed = Socks5Handshake.buildConnectRequest("[2001:db8::1]", 80)
        assertEquals(Socks5Handshake.ATYP_IPV6, compressed[3])
        assertContentEquals(compressed, bracketed)
        assertContentEquals(
            byteArrayOf(0x20, 0x01, 0x0D, 0xB8.toByte(), 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1),
            compressed.copyOfRange(4, 20),
        )

        val mapped = Socks5Handshake.buildConnectRequest("::ffff:127.0.0.1", 8080)
        assertEquals(Socks5Handshake.ATYP_IPV6, mapped[3])
        assertContentEquals(
            byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xFF.toByte(), 0xFF.toByte(), 127, 0, 0, 1),
            mapped.copyOfRange(4, 20),
        )
    }

    @Test
    fun test_f_socks5_socket_factory_tunnels_ipv6_target_using_atyp_ipv6() {
        LoopbackEchoServer().use { echoServer ->
            MockSocks5Server(
                validUsers = mapOf("alice" to "passA"),
                mapIpv6LoopbackToIpv4 = true,
            ).use { socksServer ->
                val factory =
                    Socks5AuthSocketFactory(
                        proxyHost = "127.0.0.1",
                        proxyPort = socksServer.port,
                        username = "alice",
                        password = "passA",
                    )
                factory.createSocket("::1", echoServer.port).use { socket ->
                    socket.soTimeout = 5_000
                    val output = socket.getOutputStream()
                    output.write("ipv6-ping\n".encodeToByteArray())
                    output.flush()
                    val reply = socket.getInputStream().bufferedReader().readLine()
                    assertEquals("ipv6-ping", reply)
                }
                assertEquals(listOf(Socks5Handshake.ATYP_IPV6), socksServer.receivedAtyps)
            }
        }
    }

    @Test
    fun test_f_http_proxy_authenticator_stops_after_single_407_retry_without_loop() {
        runBlocking {
            Always407HttpProxy().use { proxy ->
                val client =
                    createPlatformHttpClient(
                        ProxyConfig.Http(
                            host = "127.0.0.1",
                            port = proxy.port,
                            username = "alice",
                            password = "wrong",
                        ),
                    )
                try {
                    val response = client.get("http://example.invalid/check")
                    assertEquals(HttpStatusCode.ProxyAuthenticationRequired, response.status)
                    assertEquals(2, proxy.requestCount.get(), "407 must attempt auth once then stop, not loop 21 times")
                    assertEquals(1, proxy.authenticatedRequests.get())
                } finally {
                    client.close()
                }
            }
        }
    }

    private class LoopbackEchoServer : AutoCloseable {
        private val server = ServerSocket(0, 0, InetAddress.getLoopbackAddress())
        val port: Int get() = server.localPort

        init {
            thread(isDaemon = true) {
                while (!server.isClosed) {
                    val client =
                        try {
                            server.accept()
                        } catch (_: IOException) {
                            break
                        }
                    thread(isDaemon = true) {
                        client.use { sock ->
                            try {
                                val line = sock.getInputStream().bufferedReader().readLine() ?: return@use
                                sock.getOutputStream().apply {
                                    write("$line\n".encodeToByteArray())
                                    flush()
                                }
                            } catch (_: IOException) {
                                // Client disconnected.
                            }
                        }
                    }
                }
            }
        }

        override fun close() = server.close()
    }

    private class MockSocks5Server(
        private val validUsers: Map<String, String>,
        private val mapIpv6LoopbackToIpv4: Boolean = false,
    ) : AutoCloseable {
        private val server = ServerSocket(0, 0, InetAddress.getLoopbackAddress())
        val port: Int get() = server.localPort
        val authenticatedUsers: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val receivedAtyps: MutableList<Byte> = Collections.synchronizedList(mutableListOf())

        init {
            thread(isDaemon = true) {
                while (!server.isClosed) {
                    val client =
                        try {
                            server.accept()
                        } catch (_: IOException) {
                            break
                        }
                    thread(isDaemon = true) {
                        handleClient(client)
                    }
                }
            }
        }

        private fun handleClient(client: Socket) {
            client.use { sock ->
                try {
                    val input = DataInputStream(sock.getInputStream())
                    val output = sock.getOutputStream()
                    if (negotiateAndAuthenticate(input, output)) {
                        val target = readConnectTarget(input) ?: return
                        relayToUpstream(sock, output, target.first, target.second)
                    }
                } catch (_: IOException) {
                    // Handshake or tunnel closed.
                }
            }
        }

        private fun negotiateAndAuthenticate(
            input: DataInputStream,
            output: java.io.OutputStream,
        ): Boolean {
            val ver = input.readByte()
            val methods = ByteArray(input.readUnsignedByte()).also { input.readFully(it) }
            if (ver != Socks5Handshake.VERSION_5 || !methods.contains(Socks5Handshake.METHOD_USER_PASS)) {
                output.write(byteArrayOf(Socks5Handshake.VERSION_5, 0xFF.toByte()))
                output.flush()
                return false
            }
            output.write(byteArrayOf(Socks5Handshake.VERSION_5, Socks5Handshake.METHOD_USER_PASS))
            output.flush()

            val authVer = input.readByte()
            val user = ByteArray(input.readUnsignedByte()).also { input.readFully(it) }.decodeToString()
            val pass = ByteArray(input.readUnsignedByte()).also { input.readFully(it) }.decodeToString()
            val accepted = authVer == Socks5Handshake.AUTH_VERSION_1 && validUsers[user] == pass
            if (accepted) {
                authenticatedUsers += "$user:$pass"
                output.write(byteArrayOf(Socks5Handshake.AUTH_VERSION_1, Socks5Handshake.STATUS_OK))
            } else {
                output.write(byteArrayOf(Socks5Handshake.AUTH_VERSION_1, 0xFF.toByte()))
            }
            output.flush()
            return accepted
        }

        private fun readConnectTarget(input: DataInputStream): Pair<String, Int>? {
            input.readByte()
            input.readByte()
            input.readByte()
            val atyp = input.readByte()
            receivedAtyps += atyp
            val targetHost =
                when (atyp) {
                    Socks5Handshake.ATYP_IPV4 -> {
                        val addr = ByteArray(4).also { input.readFully(it) }
                        InetAddress.getByAddress(addr).hostAddress
                    }

                    Socks5Handshake.ATYP_IPV6 -> {
                        val addr = ByteArray(16).also { input.readFully(it) }
                        val resolved = InetAddress.getByAddress(addr)
                        if (mapIpv6LoopbackToIpv4 && resolved.isLoopbackAddress) "127.0.0.1" else resolved.hostAddress
                    }

                    Socks5Handshake.ATYP_DOMAIN -> {
                        ByteArray(input.readUnsignedByte()).also { input.readFully(it) }.decodeToString()
                    }

                    else -> {
                        return null
                    }
                }
            return targetHost to input.readUnsignedShort()
        }

        private fun relayToUpstream(
            sock: Socket,
            output: java.io.OutputStream,
            targetHost: String,
            targetPort: Int,
        ) {
            Socket(targetHost, targetPort).use { upstream ->
                output.write(
                    byteArrayOf(
                        Socks5Handshake.VERSION_5,
                        Socks5Handshake.STATUS_OK,
                        0x00,
                        Socks5Handshake.ATYP_IPV4,
                        127,
                        0,
                        0,
                        1,
                        0,
                        0,
                    ),
                )
                output.flush()
                val forward =
                    thread(isDaemon = true) {
                        copyQuietly(sock.getInputStream(), upstream.getOutputStream())
                        try {
                            upstream.shutdownOutput()
                        } catch (_: IOException) {
                            // Stream already closed.
                        }
                    }
                copyQuietly(upstream.getInputStream(), output)
                output.flush()
                forward.join(2_000)
            }
        }

        private fun copyQuietly(
            source: java.io.InputStream,
            sink: java.io.OutputStream,
        ) {
            try {
                source.copyTo(sink)
            } catch (_: IOException) {
                // Stream closed.
            }
        }

        override fun close() = server.close()
    }

    private class Always407HttpProxy : AutoCloseable {
        private val server = ServerSocket(0, 0, InetAddress.getLoopbackAddress())
        val port: Int get() = server.localPort
        val requestCount = AtomicInteger(0)
        val authenticatedRequests = AtomicInteger(0)

        init {
            thread(isDaemon = true) {
                while (!server.isClosed) {
                    val client =
                        try {
                            server.accept()
                        } catch (_: IOException) {
                            break
                        }
                    thread(isDaemon = true) { answer407(client) }
                }
            }
        }

        private fun answer407(client: Socket) {
            client.use { sock ->
                try {
                    if (!consumeRequestAndCheckAuth(sock)) return
                    val resp =
                        "HTTP/1.1 407 Proxy Authentication Required\r\n" +
                            "Proxy-Authenticate: Basic realm=\"test\"\r\n" +
                            "Content-Length: 0\r\nConnection: close\r\n\r\n"
                    val output = sock.getOutputStream()
                    output.write(resp.encodeToByteArray())
                    output.flush()
                } catch (_: IOException) {
                    // Client closed.
                }
            }
        }

        private fun consumeRequestAndCheckAuth(sock: Socket): Boolean {
            val reader = sock.getInputStream().bufferedReader()
            if (reader.readLine() == null) return false
            requestCount.incrementAndGet()
            while (true) {
                val line = reader.readLine()
                if (line.isNullOrEmpty()) break
                if (line.startsWith("Proxy-Authorization:", ignoreCase = true)) {
                    authenticatedRequests.incrementAndGet()
                }
            }
            return true
        }

        override fun close() = server.close()
    }
}

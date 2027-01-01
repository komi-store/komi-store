package zed.rainxch.core.data.network

import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import javax.net.SocketFactory

// Instance-isolated SOCKS5 SocketFactory carrying per-client credentials without touching
// JVM-global java.net.Authenticator.setDefault.
internal class Socks5AuthSocketFactory(
    private val proxyHost: String,
    private val proxyPort: Int,
    private val username: String?,
    private val password: String?,
) : SocketFactory() {
    override fun createSocket(): Socket = Socks5TunnelSocket(proxyHost, proxyPort, username, password)

    override fun createSocket(
        host: String,
        port: Int,
    ): Socket =
        createAndInitSocket {
            connect(InetSocketAddress.createUnresolved(host, port), DEFAULT_CONNECT_TIMEOUT_MS)
        }

    override fun createSocket(
        host: String,
        port: Int,
        localHost: InetAddress,
        localPort: Int,
    ): Socket =
        createAndInitSocket {
            bind(InetSocketAddress(localHost, localPort))
            connect(InetSocketAddress.createUnresolved(host, port), DEFAULT_CONNECT_TIMEOUT_MS)
        }

    override fun createSocket(
        host: InetAddress,
        port: Int,
    ): Socket =
        createAndInitSocket {
            connect(InetSocketAddress(host, port), DEFAULT_CONNECT_TIMEOUT_MS)
        }

    override fun createSocket(
        address: InetAddress,
        port: Int,
        localAddress: InetAddress,
        localPort: Int,
    ): Socket =
        createAndInitSocket {
            bind(InetSocketAddress(localAddress, localPort))
            connect(InetSocketAddress(address, port), DEFAULT_CONNECT_TIMEOUT_MS)
        }

    @Suppress("TooGenericExceptionCaught")
    private inline fun createAndInitSocket(init: Socket.() -> Unit): Socket {
        val socket = createSocket()
        try {
            socket.init()
            return socket
        } catch (t: Throwable) {
            try {
                socket.close()
            } catch (_: IOException) {
                // Best-effort cleanup on failed bind/connect.
            }
            throw t
        }
    }

    private class Socks5TunnelSocket(
        private val proxyHost: String,
        private val proxyPort: Int,
        private val username: String?,
        private val password: String?,
    ) : Socket() {
        @Suppress("TooGenericExceptionCaught")
        override fun connect(
            endpoint: SocketAddress,
            timeout: Int,
        ) {
            val target = endpoint as? InetSocketAddress ?: throw IOException("Unsupported socket address: $endpoint")
            val previousTimeout = soTimeout
            try {
                super.connect(InetSocketAddress(proxyHost, proxyPort), timeout)
                soTimeout = if (timeout > 0) timeout else HANDSHAKE_TIMEOUT_MS
                performHandshake(target.hostString, target.port)
                soTimeout = previousTimeout
            } catch (error: IllegalArgumentException) {
                closeQuietly()
                throw IOException("Invalid SOCKS5 request", error)
            } catch (t: Throwable) {
                closeQuietly()
                throw t
            }
        }

        private fun performHandshake(
            targetHost: String,
            targetPort: Int,
        ) {
            val output = getOutputStream()
            val input = DataInputStream(getInputStream())
            negotiateAuth(input, output)
            sendConnect(input, output, targetHost, targetPort)
        }

        private fun negotiateAuth(
            input: DataInputStream,
            output: java.io.OutputStream,
        ) {
            val hasCredentials = !username.isNullOrEmpty()
            output.write(Socks5Handshake.buildGreeting(hasCredentials))
            output.flush()

            val greetingReply = ByteArray(METHOD_REPLY_BYTES)
            input.readFully(greetingReply)
            when (Socks5Handshake.parseMethodSelection(greetingReply[0], greetingReply[1])) {
                Socks5Handshake.SelectedMethod.NoAuth -> {
                    // Proxy accepted no-authentication mode.
                }

                Socks5Handshake.SelectedMethod.UsernamePassword -> {
                    authenticateUserPass(input, output)
                }

                Socks5Handshake.SelectedMethod.Rejected -> {
                    throw IOException("SOCKS5 proxy rejected authentication methods")
                }
            }
        }

        private fun authenticateUserPass(
            input: DataInputStream,
            output: java.io.OutputStream,
        ) {
            val user = username ?: throw IOException("SOCKS5 proxy requires authentication")
            output.write(Socks5Handshake.buildUserPassAuth(user, password.orEmpty()))
            output.flush()
            val authReply = ByteArray(AUTH_REPLY_BYTES)
            input.readFully(authReply)
            if (!Socks5Handshake.isAuthAccepted(authReply[0], authReply[1])) {
                throw IOException("SOCKS5 authentication failed")
            }
        }

        private fun sendConnect(
            input: DataInputStream,
            output: java.io.OutputStream,
            targetHost: String,
            targetPort: Int,
        ) {
            output.write(Socks5Handshake.buildConnectRequest(targetHost, targetPort))
            output.flush()

            val connectHeader = ByteArray(CONNECT_HEADER_BYTES)
            input.readFully(connectHeader)
            val parsed =
                Socks5Handshake.parseConnectReplyHeader(
                    connectHeader[0],
                    connectHeader[1],
                    connectHeader[CONNECT_ATYP_INDEX],
                )
            when (parsed) {
                is Socks5Handshake.ConnectReply.FixedTrailing -> {
                    input.readFully(ByteArray(parsed.bytesToRead))
                }

                Socks5Handshake.ConnectReply.DomainPrefixed -> {
                    val domainLen = input.readUnsignedByte()
                    input.readFully(ByteArray(domainLen + PORT_BYTES))
                }

                is Socks5Handshake.ConnectReply.Error -> {
                    throw IOException("SOCKS5 connect failed with code ${parsed.code}")
                }
            }
        }

        private fun closeQuietly() {
            try {
                close()
            } catch (_: IOException) {
                // Best-effort cleanup on failed tunnel handshake.
            }
        }
    }

    private companion object {
        const val DEFAULT_CONNECT_TIMEOUT_MS = 15_000
        const val HANDSHAKE_TIMEOUT_MS = 15_000
        const val METHOD_REPLY_BYTES = 2
        const val AUTH_REPLY_BYTES = 2
        const val CONNECT_HEADER_BYTES = 4
        const val CONNECT_ATYP_INDEX = 3
        const val PORT_BYTES = 2
    }
}

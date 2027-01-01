package zed.rainxch.auth.data.network

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.data.scheduling.AdapterSignal
import zed.rainxch.core.data.scheduling.AuthFreezeLease
import zed.rainxch.core.data.scheduling.NetworkAttemptContext
import zed.rainxch.core.data.scheduling.NetworkEgress
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.data.scheduling.NetworkGatewayConfig
import zed.rainxch.core.data.scheduling.NetworkSource
import zed.rainxch.core.data.scheduling.NetworkTrafficClass
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.scheduling.GatewayUiStatus
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class GitHubAuthApiCancellationAndGatewayTest {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterTest
    fun tearDown() {
        appScope.cancel()
    }

    @Test
    fun test_g_poll_device_token_via_backend_rethrows_cancellation_instead_of_swallowing() =
        runBlocking {
            HangingHttpServer().use { server ->
                val api = GitHubAuthApi(MutableStateFlow(ProxyConfig.None), appScope)
                val job =
                    async {
                        api.pollDeviceTokenViaBackend(
                            backendOrigin = "http://127.0.0.1:${server.port}",
                            deviceCode = "dev-code-1",
                        )
                    }
                withTimeout(5_000L) {
                    server.requestReceived.await()
                }
                job.cancel()

                var caughtCancellation = false
                try {
                    job.await()
                } catch (_: CancellationException) {
                    caughtCancellation = true
                }
                assertTrue(caughtCancellation, "pollDeviceTokenViaBackend must rethrow CancellationException")
            }
        }

    @Test
    fun test_g_auth_api_routes_requests_on_auth_control_pool_and_releases_lease() =
        runBlocking {
            val recordingGateway = RecordingAuthGateway()
            OkDeviceStartServer().use { server ->
                val api = GitHubAuthApi(MutableStateFlow(ProxyConfig.None), appScope, gateway = recordingGateway)
                val started = api.startDeviceFlowViaBackend("http://127.0.0.1:${server.port}")
                assertEquals("FREEZE-OK", started.userCode)
            }
            assertEquals(1, recordingGateway.admittedEgress.size)
            assertEquals(NetworkTrafficClass.AuthControl, recordingGateway.admittedEgress.single().trafficClass)
            assertEquals(NetworkSource.Auth, recordingGateway.admittedEgress.single().source)
            assertEquals(1, recordingGateway.releasedCount)
        }

    private class RecordingAuthGateway : NetworkGateway {
        override val config = NetworkGatewayConfig()
        override val availabilitySignals = MutableSharedFlow<Unit>()
        override val statusFlow = MutableStateFlow(GatewayUiStatus(isAuthFrozen = true))
        override val networkGeneration = 0L

        val admittedEgress = mutableListOf<NetworkEgress>()
        var releasedCount = 0

        override suspend fun admit(
            egress: NetworkEgress,
            context: NetworkAttemptContext,
        ): NetworkGateway.Admission {
            admittedEgress += egress
            val ctor = NetworkGateway.Lease::class.java.getDeclaredConstructor(Long::class.javaPrimitiveType)
            ctor.isAccessible = true
            return NetworkGateway.Admission.Grant(ctor.newInstance(admittedEgress.size.toLong()))
        }

        override suspend fun release(lease: NetworkGateway.Lease) {
            releasedCount += 1
        }

        override suspend fun reportSignal(
            egress: NetworkEgress,
            signal: AdapterSignal,
            context: NetworkAttemptContext?,
        ) = Unit

        override suspend fun acquireAuthFreeze(
            scope: AuthFreezeLease.Scope,
            timeoutMs: Long,
        ): AuthFreezeLease = error("unused")

        override suspend fun onNetworkGenerationChanged() = Unit

        override suspend fun resetSoftState() = Unit

        override suspend fun updateConfig(config: NetworkGatewayConfig): Boolean = true
    }

    private class HangingHttpServer : AutoCloseable {
        private val server = ServerSocket(0, 0, InetAddress.getLoopbackAddress())
        private val releaseLatch = CountDownLatch(1)
        val requestReceived = CompletableDeferred<Unit>()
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
                                sock.getInputStream().bufferedReader().readLine()
                                requestReceived.complete(Unit)
                                releaseLatch.await(10, TimeUnit.SECONDS)
                            } catch (_: Exception) {
                                // Closed on teardown.
                            }
                        }
                    }
                }
            }
        }

        override fun close() {
            releaseLatch.countDown()
            server.close()
        }
    }

    private class OkDeviceStartServer : AutoCloseable {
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
                    client.use { sock ->
                        val reader = sock.getInputStream().bufferedReader()
                        reader.readLine()
                        while (true) {
                            val line = reader.readLine()
                            if (line.isNullOrEmpty()) break
                        }
                        val body =
                            "{\"device_code\":\"dc\",\"user_code\":\"FREEZE-OK\"," +
                                "\"verification_uri\":\"https://github.com/login/device\",\"expires_in\":900}"
                        val response =
                            "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
                                "Content-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
                        sock.getOutputStream().apply {
                            write(response.encodeToByteArray())
                            flush()
                        }
                    }
                }
            }
        }

        override fun close() = server.close()
    }
}

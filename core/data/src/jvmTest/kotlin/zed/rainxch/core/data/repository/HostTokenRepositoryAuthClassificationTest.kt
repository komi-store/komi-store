package zed.rainxch.core.data.repository

import eu.anifantakis.lib.ksafe.KSafe
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import zed.rainxch.core.data.scheduling.AdapterSignal
import zed.rainxch.core.data.scheduling.AuthFreezeLease
import zed.rainxch.core.data.scheduling.NetworkAttemptContext
import zed.rainxch.core.data.scheduling.NetworkEgress
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.data.scheduling.NetworkGatewayConfig
import zed.rainxch.core.domain.scheduling.GatewayUiStatus
import java.io.IOException
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class HostTokenRepositoryAuthClassificationTest {
    @Test
    fun host_token_401_and_403_are_reported_as_target_terminal() =
        runBlocking {
            val directory = Files.createTempDirectory("host-token-auth-terminal").toFile()
            val ksafe = KSafe(fileName = "host_tokens_terminal", baseDir = directory)
            try {
                for ((status, expectedKind) in listOf(
                    HttpStatusCode.Unauthorized to AdapterSignal.TerminalKind.Unauthorized,
                    HttpStatusCode.Forbidden to AdapterSignal.TerminalKind.Forbidden,
                )) {
                    val gateway = RecordingAuthGateway()
                    val client = HttpClient(MockEngine { respond("{}", status) })
                    try {
                        val repository = HostTokenRepositoryImpl(ksafe = ksafe, httpClient = client, gateway = gateway)
                        val result = repository.validate("api.github.com", "bad-token")
                        assertTrue(result.isFailure)
                        val signal = assertIs<AdapterSignal.TargetTerminal>(gateway.signals.single().signal)
                        assertEquals(expectedKind, signal.kind)
                        assertEquals(
                            "auth:api.github.com",
                            gateway.signals
                                .single()
                                .egress.credentialGroup,
                        )
                    } finally {
                        client.close()
                    }
                }
            } finally {
                ksafe.close()
                directory.deleteRecursively()
            }
        }

    @Test
    fun host_token_429_preserves_retry_after_as_auth_rate_limit() =
        runBlocking {
            val directory = Files.createTempDirectory("host-token-auth-429").toFile()
            val ksafe = KSafe(fileName = "host_tokens_429", baseDir = directory)
            val gateway = RecordingAuthGateway()
            val client =
                HttpClient(
                    MockEngine {
                        respond(
                            "{ }",
                            HttpStatusCode.TooManyRequests,
                            headersOf(HttpHeaders.RetryAfter, "7"),
                        )
                    },
                )
            try {
                val repository = HostTokenRepositoryImpl(ksafe = ksafe, httpClient = client, gateway = gateway)
                val result = repository.validate("api.github.com", "rate-limited-token")
                assertTrue(result.isFailure)
                assertEquals(
                    AdapterSignal.RateLimited(retryAfterHeader = "7", retryAfterSeconds = 7L),
                    gateway.signals.single().signal,
                )
            } finally {
                client.close()
                ksafe.close()
                directory.deleteRecursively()
            }
        }

    @Test
    fun host_token_5xx_and_network_failures_are_hard_failures() =
        runBlocking {
            val directory = Files.createTempDirectory("host-token-auth-hardfail").toFile()
            val ksafe = KSafe(fileName = "host_tokens_hardfail", baseDir = directory)
            try {
                val gateway = RecordingAuthGateway()
                val serverErrorClient =
                    HttpClient(MockEngine { respond("{}", HttpStatusCode.InternalServerError) })
                try {
                    val repository =
                        HostTokenRepositoryImpl(ksafe = ksafe, httpClient = serverErrorClient, gateway = gateway)
                    assertTrue(repository.validate("api.github.com", "token").isFailure)
                    assertEquals(
                        AdapterSignal.HardFail("http500", isConnectivityError = false),
                        gateway.signals.single().signal,
                    )
                } finally {
                    serverErrorClient.close()
                }

                val networkGateway = RecordingAuthGateway()
                val networkClient =
                    HttpClient(
                        MockEngine {
                            throw IOException("socket down")
                        },
                    )
                try {
                    val repository =
                        HostTokenRepositoryImpl(ksafe = ksafe, httpClient = networkClient, gateway = networkGateway)
                    assertTrue(repository.validate("api.github.com", "token").isFailure)
                    assertEquals(
                        AdapterSignal.HardFail("IOException", isConnectivityError = true),
                        networkGateway.signals.single().signal,
                    )
                } finally {
                    networkClient.close()
                }
            } finally {
                ksafe.close()
                directory.deleteRecursively()
            }
        }

    private data class RecordedSignal(
        val egress: NetworkEgress,
        val signal: AdapterSignal,
    )

    private class RecordingAuthGateway : NetworkGateway {
        override val config = NetworkGatewayConfig()
        override val availabilitySignals = MutableSharedFlow<Unit>()
        override val statusFlow = MutableStateFlow(GatewayUiStatus())
        override val networkGeneration = 0L
        val signals = mutableListOf<RecordedSignal>()
        private var nextLeaseId = 1L

        override suspend fun admit(
            egress: NetworkEgress,
            context: NetworkAttemptContext,
        ): NetworkGateway.Admission {
            val constructor =
                NetworkGateway.Lease::class.java.getDeclaredConstructor(Long::class.javaPrimitiveType)
            constructor.isAccessible = true
            return NetworkGateway.Admission.Grant(
                constructor.newInstance(nextLeaseId++) as NetworkGateway.Lease,
            )
        }

        override suspend fun release(lease: NetworkGateway.Lease) = Unit

        override suspend fun reportSignal(
            egress: NetworkEgress,
            signal: AdapterSignal,
            context: NetworkAttemptContext?,
        ) {
            signals += RecordedSignal(egress, signal)
        }

        override suspend fun acquireAuthFreeze(
            scope: AuthFreezeLease.Scope,
            timeoutMs: Long,
        ): AuthFreezeLease = error("unused")

        override suspend fun onNetworkGenerationChanged() = Unit

        override suspend fun resetSoftState() = Unit

        override suspend fun updateConfig(config: NetworkGatewayConfig): Boolean = true
    }
}

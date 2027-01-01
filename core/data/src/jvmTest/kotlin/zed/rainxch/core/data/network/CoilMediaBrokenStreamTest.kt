package zed.rainxch.core.data.network

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.cancel
import io.ktor.utils.io.readBuffer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.data.scheduling.CredentialGenerationTracker
import zed.rainxch.core.data.scheduling.DefaultEgressCooldownSource
import zed.rainxch.core.data.scheduling.DefaultNetworkGateway
import zed.rainxch.core.data.scheduling.FakeHostTokenRepository
import zed.rainxch.core.data.scheduling.FakeMonotonicClock
import zed.rainxch.core.data.scheduling.FakeRateLimitRepository
import zed.rainxch.core.data.scheduling.FakeTokenStore
import zed.rainxch.core.data.scheduling.NetworkGatewayConfig
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class CoilMediaBrokenStreamTest {
    private val uncaught = CopyOnWriteArrayList<Throwable>()
    private val previousHandler = Thread.getDefaultUncaughtExceptionHandler()

    @BeforeTest
    fun recordUncaughtExceptions() {
        Thread.setDefaultUncaughtExceptionHandler { _, failure -> uncaught += failure }
    }

    @AfterTest
    fun restoreHandler() {
        Thread.setDefaultUncaughtExceptionHandler(previousHandler)
    }

    @Test
    fun aReaderThatLeavesASmallPictureNeverCrashesTheApp() =
        withPictures(body = { ByteReadChannel(ByteArray(PICTURE_BYTES)) }) { client ->
            repeat(READERS) {
                client.prepareGet(PICTURE_URL).execute { it.bodyAsChannel().cancel() }
            }
        }

    @Test
    fun aConnectionThatBreaksMidPictureOnlyFailsItsReader() =
        withPictures(body = { ByteChannel().apply { cancel(IOException("connection reset")) } }) { client ->
            assertFailsWith<IOException> {
                client.prepareGet(PICTURE_URL).execute { it.bodyAsChannel().readBuffer().size }
            }
        }

    private fun withPictures(
        body: () -> ByteReadChannel,
        read: suspend (HttpClient) -> Unit,
    ) = runBlocking<Unit> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val gateway = gateway(scope)
        val base = HttpClient(MockEngine { respond(body()) })
        val provider = CoilHttpClientProvider.createForTesting(base, gateway, scope)
        try {
            read(provider.client)
            withTimeout(5_000L) {
                while (gateway.activeCountForSource("media:$HOST") > 0) delay(10L)
            }
            delay(SETTLE_MS)
            assertEquals(emptyList(), uncaught.toList())
        } finally {
            provider.close()
            base.close()
            scope.cancel()
        }
    }

    private fun gateway(scope: CoroutineScope): DefaultNetworkGateway {
        val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
        return DefaultNetworkGateway(
            cooldownSource =
                DefaultEgressCooldownSource(
                    rateLimitRepository = FakeRateLimitRepository(),
                    credentialTracker =
                        CredentialGenerationTracker(FakeTokenStore("gho_token"), FakeHostTokenRepository(), scope = null),
                    monotonicClock = clock,
                    backendSnapshotProvider = { BackendRateLimitTracker.Snapshot() },
                    scope = null,
                ),
            monotonicClock = clock,
            scope = scope,
            initialConfig = NetworkGatewayConfig(requestsPerWindow = 1_000),
        )
    }

    private companion object {
        const val HOST = "raw.githubusercontent.com"
        const val PICTURE_URL = "https://$HOST/demo/icon.png"
        const val PICTURE_BYTES = 2_048
        const val READERS = 200
        const val SETTLE_MS = 200L
    }
}

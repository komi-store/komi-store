package zed.rainxch.core.data.repository

import eu.anifantakis.lib.ksafe.KSafe
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import zed.rainxch.core.data.scheduling.CredentialGenerationTracker
import zed.rainxch.core.data.scheduling.DefaultEgressCooldownSource
import zed.rainxch.core.data.scheduling.DefaultNetworkGateway
import zed.rainxch.core.data.scheduling.FakeHostTokenRepository
import zed.rainxch.core.data.scheduling.FakeMonotonicClock
import zed.rainxch.core.data.scheduling.FakeRateLimitRepository
import zed.rainxch.core.data.scheduling.FakeTokenStore
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class HostTokenRepositoryLazyGatewayTest {
    @Test
    fun construction_defers_gateway_resolution_until_the_first_validation() =
        runBlocking {
            val tempDir = Files.createTempDirectory("komi-host-token-lazy-gateway")
            val ksafe = KSafe(fileName = "tokens_lazy", baseDir = tempDir.toFile())
            val client =
                HttpClient(
                    MockEngine { request ->
                        when (request.url.host) {
                            "codeberg.org" -> respond("""{"login":"lazy-login"}""", HttpStatusCode.OK)
                            else -> respond("{}", HttpStatusCode.BadRequest)
                        }
                    },
                )
            var resolutions = 0
            try {
                val repo =
                    HostTokenRepositoryImpl(
                        ksafe = ksafe,
                        httpClientProvider = { client },
                        gatewayProvider = {
                            resolutions += 1
                            newGateway()
                        },
                    )
                assertEquals(0, resolutions, "construction must not resolve the gateway")

                val lazyResult = assertNotNull(repo.validate("codeberg.org", "tok").getOrNull())
                assertEquals(1, resolutions, "the first validation must resolve the gateway once")
                assertEquals("lazy-login", lazyResult.login)

                val eagerRepo =
                    HostTokenRepositoryImpl(
                        ksafe = ksafe,
                        httpClient = client,
                        gateway = newGateway(),
                    )
                val eagerResult = assertNotNull(eagerRepo.validate("codeberg.org", "tok").getOrNull())
                assertEquals(eagerResult, lazyResult)

                val _ = repo.validate("codeberg.org", "tok").getOrThrow()
                repo.get("codeberg.org")
                assertEquals(1, resolutions, "the gateway executor must stay lazy and reused")
            } finally {
                client.close()
                ksafe.close()
                tempDir.toFile().deleteRecursively()
            }
        }

    private fun newGateway(): DefaultNetworkGateway {
        val clock = FakeMonotonicClock(initialMonotonicMs = 1_000L)
        val credentials =
            CredentialGenerationTracker(
                FakeTokenStore(),
                FakeHostTokenRepository(),
            )
        return DefaultNetworkGateway(
            cooldownSource = DefaultEgressCooldownSource(FakeRateLimitRepository(), credentials, clock),
            monotonicClock = clock,
        )
    }
}

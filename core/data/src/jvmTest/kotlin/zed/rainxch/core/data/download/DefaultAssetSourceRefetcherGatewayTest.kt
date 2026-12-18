package zed.rainxch.core.data.download

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import zed.rainxch.core.data.network.BackgroundRequest
import zed.rainxch.core.data.scheduling.AdapterSignal
import zed.rainxch.core.data.scheduling.AuthFreezeLease
import zed.rainxch.core.data.scheduling.NetworkAttemptContext
import zed.rainxch.core.data.scheduling.NetworkEgress
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.data.scheduling.NetworkGatewayConfig
import zed.rainxch.core.data.scheduling.NetworkSource
import zed.rainxch.core.data.scheduling.NetworkTrafficClass
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.GatewayUiStatus
import zed.rainxch.core.domain.scheduling.TaskDemand
import zed.rainxch.core.domain.system.DownloadSpec
import zed.rainxch.core.domain.system.InstallPolicy
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DefaultAssetSourceRefetcherGatewayTest {
    @Test
    fun refetchUsesInteractiveUiForForegroundAndBatchScanForBackgroundRequests() =
        runBlocking {
            val httpCalls = AtomicInteger(0)
            val engine =
                MockEngine {
                    httpCalls.incrementAndGet()
                    respond(
                        content = SAMPLE_RELEASES_JSON,
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                }
            val client =
                HttpClient(engine) {
                    defaultRequest {
                        url("https://api.github.com")
                    }
                    install(ContentNegotiation) {
                        json(Json { ignoreUnknownKeys = true })
                    }
                }
            val recordingLogger = RecordingTestLogger()
            try {
                val gateway = RecordingGateway()
                val refetcher =
                    DefaultAssetSourceRefetcher(
                        httpClient = { client },
                        logger = recordingLogger,
                        gateway = gateway,
                    )

                // 1. Foreground refetch enters InteractiveUi + ForegroundNeeded (warms ChannelGate to Normal).
                val fgResult1 = refetcher.refetch(sampleSpec())
                assertNotNull(fgResult1, "Foreground refetch 1 returned null; logs=${recordingLogger.logs}")
                assertEquals("v2.0.0", fgResult1.releaseTag)
                assertEquals("https://github.com/acme/app/releases/download/v2.0.0/app.apk", fgResult1.asset.downloadUrl)
                val fgResult2 = refetcher.refetch(sampleSpec())
                assertNotNull(fgResult2, "Foreground refetch 2 returned null; logs=${recordingLogger.logs}")
                assertEquals(2, gateway.admitted.size)
                assertEquals(NetworkTrafficClass.InteractiveUi, gateway.admitted[0].trafficClass)
                assertEquals(NetworkSource.Details, gateway.admitted[0].source)
                assertEquals(TaskDemand.ForegroundNeeded, gateway.contexts[0].demand)
                assertEquals(0, gateway.activeCountForSource("api.github.com"))

                // 2. Background refetch (inside BackgroundRequest) enters BatchScan + SpareCapacityOnly once Normal.
                val bgResult = withContext(BackgroundRequest()) { refetcher.refetch(sampleSpec()) }
                assertNotNull(bgResult, "Background refetch returned null; logs=${recordingLogger.logs}")
                assertEquals(3, gateway.admitted.size)
                assertEquals(NetworkTrafficClass.BatchScan, gateway.admitted[2].trafficClass)
                assertEquals(NetworkSource.UpdateCheck, gateway.admitted[2].source)
                assertEquals(TaskDemand.SpareCapacityOnly, gateway.contexts[2].demand)
                assertEquals(3, httpCalls.get())
            } finally {
                client.close()
            }
        }

    @Test
    fun refetchReturnsNullWithoutHttpCallWhenGatewayRefusesAdmission() =
        runBlocking {
            val httpCalls = AtomicInteger(0)
            val engine =
                MockEngine {
                    httpCalls.incrementAndGet()
                    respond(content = "[]", status = HttpStatusCode.OK)
                }
            val client = HttpClient(engine)
            try {
                val refusingGateway =
                    object : NetworkGateway {
                        override val config: NetworkGatewayConfig = NetworkGatewayConfig()
                        override val availabilitySignals: SharedFlow<Unit> = MutableSharedFlow()
                        override val statusFlow: StateFlow<GatewayUiStatus> = MutableStateFlow(GatewayUiStatus())
                        override val networkGeneration: Long = 0L

                        override suspend fun admit(
                            egress: NetworkEgress,
                            context: NetworkAttemptContext,
                        ): NetworkGateway.Admission = NetworkGateway.Admission.FailFast(FailureCode.CooldownActive, reason = "cooldown")

                        override suspend fun release(lease: NetworkGateway.Lease) = Unit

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

                val refetcher =
                    DefaultAssetSourceRefetcher(
                        httpClient = { client },
                        logger = SilentLogger,
                        gateway = refusingGateway,
                    )

                val result = refetcher.refetch(sampleSpec())
                assertNull(result)
                assertEquals(0, httpCalls.get(), "Refused gateway admission must never send HTTP requests")
            } finally {
                client.close()
            }
        }

    private fun sampleSpec(): DownloadSpec =
        DownloadSpec(
            packageName = "com.acme.app",
            repoOwner = "acme",
            repoName = "app",
            asset =
                GithubAsset(
                    id = 100L,
                    name = "app.apk",
                    contentType = "application/vnd.android.package-archive",
                    size = 1_024L,
                    downloadUrl = "https://github.com/acme/app/releases/download/v1.0.0/app.apk",
                    digest = null,
                ),
            displayAppName = "Acme App",
            installPolicy = InstallPolicy.AlwaysInstall,
            releaseTag = "v1.0.0",
        )

    private class RecordingTestLogger : KomiStoreLogger {
        val logs = mutableListOf<String>()

        override fun debug(message: String) = Unit

        override fun info(message: String) = Unit

        override fun warn(
            message: String,
            throwable: Throwable?,
        ) {
            logs += "WARN: $message"
        }

        override fun error(
            message: String,
            throwable: Throwable?,
        ) {
            logs += "ERROR: $message"
        }
    }

    private object SilentLogger : KomiStoreLogger {
        override fun debug(message: String) = Unit

        override fun info(message: String) = Unit

        override fun warn(
            message: String,
            throwable: Throwable?,
        ) = Unit

        override fun error(
            message: String,
            throwable: Throwable?,
        ) = Unit
    }

    private companion object {
        private val SAMPLE_RELEASES_JSON =
            """
            [
              {
                "id": 999,
                "tag_name": "v2.0.0",
                "name": "Release 2.0.0",
                "draft": false,
                "prerelease": false,
                "published_at": "2026-01-01T00:00:00Z",
                "created_at": "2026-01-01T00:00:00Z",
                "tarball_url": "https://api.github.com/repos/acme/app/tarball/v2.0.0",
                "zipball_url": "https://api.github.com/repos/acme/app/zipball/v2.0.0",
                "html_url": "https://github.com/acme/app/releases/tag/v2.0.0",
                "assets": [
                  {
                    "id": 200,
                    "name": "app.apk",
                    "content_type": "application/vnd.android.package-archive",
                    "size": 2048,
                    "browser_download_url": "https://github.com/acme/app/releases/download/v2.0.0/app.apk",
                    "download_count": 5,
                    "digest": "sha256:88d4266fd4e6338d13b845fcf289579d209c897823b9217da3e161936f031589"
                  }
                ]
              }
            ]
            """.trimIndent()
    }
}

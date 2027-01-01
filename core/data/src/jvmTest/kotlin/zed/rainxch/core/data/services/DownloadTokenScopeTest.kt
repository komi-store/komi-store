package zed.rainxch.core.data.services

import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.Severity
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import zed.rainxch.core.data.download.PartialIdentity
import zed.rainxch.core.data.download.PartialNaming
import zed.rainxch.core.data.network.StreamDigestVerifier
import zed.rainxch.core.data.scheduling.FakeHostTokenRepository
import zed.rainxch.core.data.scheduling.RecordingDiagnosticReporter
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.network.AssetIdentity
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DownloadTokenScopeTest {
    private val dir = Files.createTempDirectory("komi-dl-token").toFile()
    private val hostTokens = FakeHostTokenRepository()
    private val diagnostics = RecordingDiagnosticReporter()
    private val requests = CopyOnWriteArrayList<Request>()
    private val identity = AssetIdentity(assetId = 7L, size = BODY.size.toLong())

    private val sentTokens: List<String?> get() = requests.map { it.header("Authorization") }

    @AfterTest
    fun deleteDownloads() {
        dir.deleteRecursively()
    }

    @Test
    fun a_redirect_to_another_host_or_port_or_to_http_drops_the_token_for_good() =
        runBlocking {
            hostTokens.set("forge.example.org", TOKEN)
            hostTokens.set("forge.example.org:8443", "port-pat")
            hostTokens.set("cdn.example.net", "cdn-pat")

            for (elsewhere in listOf("https://cdn.example.net/f", "https://forge.example.org:8443/f", "http://forge.example.org/f")) {
                requests.clear()
                download(FORGE_ASSET) { request ->
                    when (request.url.toString()) {
                        FORGE_ASSET -> redirectTo(elsewhere)
                        elsewhere -> redirectTo("https://forge.example.org/back")
                        else -> wholeFile()
                    }
                }
                assertEquals(listOf("token $TOKEN", null, null), sentTokens, elsewhere)
            }
        }

    @Test
    fun a_redirect_inside_the_same_host_keeps_the_token() =
        runBlocking {
            hostTokens.set("forge.example.org", TOKEN)

            download(FORGE_ASSET) { request ->
                if (request.url.toString() == FORGE_ASSET) redirectTo("/attachments/42") else wholeFile()
            }

            assertEquals(listOf<String?>("token $TOKEN", "token $TOKEN"), sentTokens)
            assertEquals("https://forge.example.org/attachments/42", requests.last().url.toString())
        }

    @Test
    fun a_mirror_never_gets_a_token() =
        runBlocking {
            hostTokens.set("mirror.example.net", "mirror-pat")
            hostTokens.set("github.com", TOKEN)
            val source = "https://github.com/o/r/releases/download/v1/app.apk"

            download("https://mirror.example.net/$source", isMirrorAttempt = true) { request ->
                if (request.url.host == "github.com") wholeFile() else redirectTo(source)
            }

            assertEquals(listOf<String?>(null, null), sentTokens)
        }

    @Test
    fun the_github_asset_api_is_asked_for_the_file_with_a_saved_token() =
        runBlocking {
            hostTokens.set("github.com", TOKEN)

            download("https://api.github.com/repos/o/r/releases/assets/7") { wholeFile() }

            assertEquals(listOf<String?>("token $TOKEN"), sentTokens)
            assertEquals("application/octet-stream", requests.single().header("Accept"))
        }

    @Test
    fun a_resumed_and_retried_download_still_carries_the_token() =
        runBlocking {
            hostTokens.set("forge.example.org", TOKEN)
            writeFirstHalf()

            download(FORGE_ASSET, identity) {
                if (requests.size == 1) status(500) else secondHalf(BODY.copyOfRange(HALF, BODY.size))
            }

            assertEquals(listOf<String?>("token $TOKEN", "token $TOKEN"), sentTokens)
            assertEquals(listOf<String?>("bytes=$HALF-", "bytes=$HALF-"), requests.map { it.header("Range") })
            assertContentEquals(BODY, File(dir, NAME).readBytes())
        }

    @Test
    fun a_failed_download_leaves_the_token_out_of_logs_diagnostics_and_the_partial() =
        runBlocking {
            hostTokens.set("forge.example.org", TOKEN)
            writeFirstHalf()
            val logged = CopyOnWriteArrayList<String>()
            val usualWriters = Logger.config.logWriterList
            Logger.addLogWriter(
                object : LogWriter() {
                    override fun log(
                        severity: Severity,
                        message: String,
                        tag: String,
                        throwable: Throwable?,
                    ) {
                        logged += message + throwable?.stackTraceToString().orEmpty()
                    }
                },
            )
            try {
                assertFailsWith<Exception> {
                    download(FORGE_ASSET, identity) {
                        if (requests.size == 1) secondHalf(BODY.copyOfRange(HALF, HALF + 1)) else status(500)
                    }
                }
            } finally {
                Logger.setLogWriters(usualWriters)
            }

            assertEquals(listOf<String?>("token $TOKEN", "token $TOKEN"), sentTokens)
            assertTrue(logged.isNotEmpty())
            assertTrue(diagnostics.events.isNotEmpty())
            val written = logged + diagnostics.events.map { it.toString() } + File(dir, PartialNaming.meta(NAME)).readText()
            for (text in written) assertFalse(TOKEN in text, text)
        }

    private suspend fun download(
        url: String,
        identity: AssetIdentity? = null,
        isMirrorAttempt: Boolean = false,
        answer: (Request) -> Response.Builder,
    ) {
        val downloader =
            DesktopDownloader(
                files = FakeFileLocations(dir),
                tokenStore = FakeTokenStore(),
                digestVerifier = StreamDigestVerifier,
                hostTokenRepository = hostTokens,
                diagnosticReporter = diagnostics,
                proxyConfigProvider = { ProxyConfig.None },
                downloadClientFactory = { OkHttpClient.Builder().addInterceptor(answering(answer)).build() },
            )
        val _ =
            downloader
                .downloadRouted(
                    url = url,
                    suggestedFileName = NAME,
                    bypassMirror = !isMirrorAttempt,
                    identity = identity,
                    isMirrorAttempt = isMirrorAttempt,
                ).toList()
    }

    private fun answering(answer: (Request) -> Response.Builder) =
        Interceptor { chain ->
            val request = chain.request()
            requests += request
            answer(request).request(request).build()
        }

    private fun status(code: Int) =
        Response
            .Builder()
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("test")

    private fun redirectTo(location: String) = status(302).header("Location", location)

    private fun wholeFile() = status(200).body(BODY.toResponseBody())

    private fun secondHalf(bytes: ByteArray) =
        status(206)
            .header("Content-Range", "bytes $HALF-${BODY.size - 1}/${BODY.size}")
            .body(bytes.toResponseBody())

    private fun writeFirstHalf() {
        File(dir, PartialNaming.part(NAME)).writeBytes(BODY.copyOfRange(0, HALF))
        File(dir, PartialNaming.meta(NAME)).writeText(
            PartialIdentity(assetId = identity.assetId, digest = null, size = identity.size).serialize(),
        )
    }

    private companion object {
        const val TOKEN = "forge-pat"
        const val NAME = "app.apk"
        const val FORGE_ASSET = "https://forge.example.org/o/r/releases/download/v1/app.apk"
        const val HALF = 5
        val BODY = ByteArray(10) { it.toByte() }
    }
}

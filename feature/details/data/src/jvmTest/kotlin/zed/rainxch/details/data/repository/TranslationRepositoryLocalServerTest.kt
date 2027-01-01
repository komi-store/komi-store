package zed.rainxch.details.data.repository

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import zed.rainxch.core.data.network.InsecureHttpNotAllowedException
import zed.rainxch.core.data.network.TranslationClientProvider
import zed.rainxch.core.data.scheduling.MonotonicClock
import zed.rainxch.core.data.scheduling.NetworkAttemptContext
import zed.rainxch.core.data.scheduling.NetworkEgress
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.data.scheduling.NetworkTrafficClass
import zed.rainxch.core.data.scheduling.createInMemoryNetworkGateway
import zed.rainxch.core.data.services.LocalizationManager
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.model.settings.TranslationProvider
import zed.rainxch.core.domain.repository.TweaksRepository
import zed.rainxch.core.domain.scheduling.TaskDemand
import zed.rainxch.core.domain.scheduling.TaskWaitReason
import java.lang.reflect.Proxy
import java.net.InetAddress
import java.net.InetSocketAddress
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class TranslationRepositoryLocalServerTest {
    private val clientProvider = TranslationClientProvider(MutableStateFlow(ProxyConfig.None))
    private val requestedPaths = mutableListOf<String>()
    private var status = 200
    private var answer = """{"choices":[{"message":{"content":"Hallo"}}]}"""
    private val server =
        HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            createContext("/") { exchange ->
                requestedPaths += exchange.requestURI.toString()
                val body = answer.toByteArray()
                exchange.sendResponseHeaders(status, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            start()
        }

    @AfterTest
    fun tearDown() {
        clientProvider.close()
        server.stop(0)
    }

    @Test
    fun a_plain_http_server_translates_while_insecure_http_is_allowed() =
        runBlocking {
            val result = repository(allowInsecureHttp = true).translate("Hello", "de", "auto")

            assertEquals("Hallo", result.translatedText)
            assertEquals(listOf("/v1/chat/completions"), requestedPaths)
        }

    @Test
    fun a_plain_http_server_gets_nothing_while_insecure_http_is_off() {
        assertFailsWith<InsecureHttpNotAllowedException> {
            runBlocking { repository(allowInsecureHttp = false).translate("Hello", "de", "auto") }
        }
        assertEquals(emptyList(), requestedPaths)
    }

    @Test
    fun failed_descriptions_do_not_block_the_service_for_a_readme() =
        runBlocking {
            val gateway = RecordingGateway()
            val repository = repository(allowInsecureHttp = true, TranslationProvider.LIBRE_TRANSLATE, gateway)
            status = 500
            repeat(4) { assertFailsWith<RuntimeException> { repository.translateInBackground("Hello", "de") } }
            assertEquals(setOf(NetworkTrafficClass.BatchScan to TaskDemand.NormalProgress), gateway.leases.toSet())

            status = 200
            answer = """{"translatedText":"Hallo"}"""
            assertEquals("Hallo", repository.translate("Hello", "de", "auto").translatedText)
            assertEquals("Hallo", repository.translateInBackground("Hello", "de"))
        }

    @Test
    fun a_refused_description_is_null_and_sends_nothing() =
        runBlocking {
            val gateway = RecordingGateway(refuse = true)
            val repository = repository(allowInsecureHttp = true, TranslationProvider.LIBRE_TRANSLATE, gateway)

            assertNull(repository.translateInBackground("Hello", "de"))
            assertEquals(emptyList(), requestedPaths)
        }

    private fun repository(
        allowInsecureHttp: Boolean,
        provider: TranslationProvider = TranslationProvider.OPENAI_COMPATIBLE,
        gateway: NetworkGateway? = null,
    ) = TranslationRepositoryImpl(
        localizationManager = EnglishLocalizationManager,
        clientProvider = clientProvider,
        tweaksRepository = tweaks(allowInsecureHttp, provider),
        gateway = gateway,
    )

    private fun tweaks(
        allowInsecureHttp: Boolean,
        provider: TranslationProvider,
    ): TweaksRepository {
        val values =
            mapOf(
                "getTranslationProvider" to provider,
                "getLibreTranslateBaseUrl" to "http://127.0.0.1:${server.address.port}",
                "getLibreTranslateApiKey" to "",
                "getOpenAiBaseUrl" to "http://127.0.0.1:${server.address.port}/v1/",
                "getOpenAiModel" to "test-model",
                "getOpenAiApiKey" to "",
                "getOpenAiPrompt" to "",
                "getAllowInsecureHttp" to allowInsecureHttp,
            )
        val type = TweaksRepository::class.java
        return Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, _ ->
            flowOf(values.getValue(method.name))
        } as TweaksRepository
    }

    private object EnglishLocalizationManager : LocalizationManager {
        override fun getCurrentLanguageCode() = "en"

        override fun getPrimaryLanguageCode() = "en"

        override fun getSystemLanguageTag() = "en-US"

        override fun setActiveLanguageTag(tag: String?) = Unit
    }

    private class RecordingGateway(
        private val refuse: Boolean = false,
        private val delegate: NetworkGateway = createInMemoryNetworkGateway(FixedClock),
    ) : NetworkGateway by delegate {
        val leases = mutableListOf<Pair<NetworkTrafficClass, TaskDemand>>()

        override suspend fun <T> withLease(
            egress: NetworkEgress,
            context: NetworkAttemptContext,
            onWait: (TaskWaitReason) -> Unit,
            onGranted: () -> Unit,
            block: suspend () -> T,
        ): NetworkGateway.LeaseOutcome<T> {
            leases += egress.trafficClass to context.demand
            if (refuse) return NetworkGateway.LeaseOutcome.Refused(NetworkGateway.Admission.WaitSignal("test"))
            return delegate.withLease(egress, context, onWait, onGranted, block)
        }
    }

    private object FixedClock : MonotonicClock {
        override val sleepWakeGeneration = MutableStateFlow(0L)

        override fun nowMs(): Long = 1_000L

        override fun wallNowMs(): Long = 1_000L
    }
}

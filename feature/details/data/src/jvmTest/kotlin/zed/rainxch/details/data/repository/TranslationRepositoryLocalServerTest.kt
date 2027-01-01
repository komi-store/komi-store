package zed.rainxch.details.data.repository

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import zed.rainxch.core.data.network.InsecureHttpNotAllowedException
import zed.rainxch.core.data.network.TranslationClientProvider
import zed.rainxch.core.data.services.LocalizationManager
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.model.settings.TranslationProvider
import zed.rainxch.core.domain.repository.TweaksRepository
import java.lang.reflect.Proxy
import java.net.InetAddress
import java.net.InetSocketAddress
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class TranslationRepositoryLocalServerTest {
    private val clientProvider = TranslationClientProvider(MutableStateFlow(ProxyConfig.None))
    private val requestedPaths = mutableListOf<String>()
    private val server =
        HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            createContext("/") { exchange ->
                requestedPaths += exchange.requestURI.toString()
                val body = """{"choices":[{"message":{"content":"Hallo"}}]}""".toByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong())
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

    private fun repository(allowInsecureHttp: Boolean) =
        TranslationRepositoryImpl(
            localizationManager = EnglishLocalizationManager,
            clientProvider = clientProvider,
            tweaksRepository = tweaks(allowInsecureHttp),
        )

    private fun tweaks(allowInsecureHttp: Boolean): TweaksRepository {
        val values =
            mapOf(
                "getTranslationProvider" to TranslationProvider.OPENAI_COMPATIBLE,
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

        override fun setActiveLanguageTag(tag: String?) = Unit
    }
}

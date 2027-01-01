package zed.rainxch.details.data.translation

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class TranslationProviderProtocolTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun baidu_parses_the_translation_result() =
        runBlocking {
            val engine =
                MockEngine {
                    respond(
                        content =
                            """{"from":"en","to":"zh","trans_result":[{"src":"hello","dst":"你好"}]}""",
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }
            val translator =
                BaiduTranslator(
                    httpClient = { HttpClient(engine) },
                    json = json,
                    appId = "app",
                    appSecret = "secret",
                )

            val result = translator.translate("hello", "zh-CN", "en")

            assertEquals("你好", result.translatedText)
            assertEquals("en", result.detectedSourceLanguage)
        }

    @Test
    fun openai_compatible_collects_the_sse_stream() =
        runBlocking {
            var authorization: String? = null
            val engine =
                MockEngine { request ->
                    authorization = request.headers[HttpHeaders.Authorization]
                    respond(
                        content =
                            """
                            data: {"choices":[{"delta":{"role":"assistant","content":null}}]}

                            data: ping

                            data:


                            data: {"choices":[{"delta":{"content":"你"}}]}

                            data: {"choices":[{"delta":{"content":"好"}}]}

                            data: [DONE]

                            """.trimIndent(),
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "text/event-stream"),
                    )
                }
            val translator =
                OpenAiCompatibleTranslator(
                    httpClient = { HttpClient(engine) },
                    json = json,
                    endpoint = "https://example.test/v1/chat/completions",
                    model = "test-model",
                    apiKey = "test-key",
                )

            val result = translator.translate("hello", "zh-CN", "en")

            assertEquals("你好", result.translatedText)
            assertEquals("Bearer test-key", authorization)
        }

    @Test
    fun openai_compatible_rejects_a_truncated_completion() =
        runBlocking {
            val engine =
                MockEngine {
                    respond(
                        content = """{"choices":[{"finish_reason":"length","message":{"content":"partial"}}]}""",
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }
            val translator =
                OpenAiCompatibleTranslator(
                    httpClient = { HttpClient(engine) },
                    json = json,
                    endpoint = "https://example.test/v1/chat/completions",
                    model = "test-model",
                )

            assertFailsWith<TranslationResponseTruncatedException> {
                translator.translate("hello", "zh-CN", "en")
            }
            Unit
        }

    @Test
    fun openai_compatible_rejects_a_stream_that_fails_halfway() =
        runBlocking {
            val endings =
                listOf(
                    """{"error":{"message":"overloaded"},"choices":[{"delta":{"content":""},"finish_reason":"error"}]}""",
                    """{"error":{"message":"overloaded"}}""",
                    """{"choices":[{"delta":{},"finish_reason":"content_filter"}]}""",
                )
            endings.forEach { ending ->
                assertFailsWith<TranslationResponseTruncatedException>(ending) {
                    answering("""data: {"error":null,"choices":[{"delta":{"content":"partial"}}]}""" + "\n\ndata: $ending\n\n")
                        .translate("hello", "zh-CN", "en")
                }
            }
        }

    @Test
    fun openai_compatible_drops_the_reasoning_and_keeps_the_edge_spaces() =
        runBlocking {
            val answer = """{"choices":[{"message":{"content":"<think>The word is hello.</think>\n\n你好"}}]}"""

            assertEquals("   你好\n", answering(answer).translate("   hello\n", "zh-CN", "en").translatedText)
        }

    @Test
    fun openai_compatible_sends_a_temperature_only_when_it_is_set() =
        runBlocking {
            val bodies = mutableListOf<String>()
            val answer = """{"choices":[{"message":{"content":"你好"}}]}"""

            val _ = answering(answer, bodies = bodies).translate("hello", "zh-CN", "en")
            val _ = answering(answer, temperature = 0, bodies = bodies).translate("hello", "zh-CN", "en")

            assertEquals(listOf(false, true), bodies.map { "\"temperature\":0" in it })
        }

    @Test
    fun openai_compatible_accepts_a_non_streaming_json_response() =
        runBlocking {
            val engine =
                MockEngine {
                    respond(
                        content = """{"choices":[{"message":{"content":"你好"}}]}""",
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }
            val translator =
                OpenAiCompatibleTranslator(
                    httpClient = { HttpClient(engine) },
                    json = json,
                    endpoint = "https://example.test/v1/chat/completions",
                    model = "test-model",
                )

            val result = translator.translate("hello", "zh-CN", "en")

            assertEquals("你好", result.translatedText)
        }

    @Test
    fun openai_completions_url_accepts_a_base_url_or_the_full_endpoint() {
        val expected = "https://example.test/v1/chat/completions"

        assertEquals(expected, openAiCompletionsUrl("https://example.test/v1"))
        assertEquals(expected, openAiCompletionsUrl("https://example.test/v1/"))
        assertEquals(expected, openAiCompletionsUrl(expected))
        assertEquals("$expected?api-version=1", openAiCompletionsUrl("$expected?api-version=1"))
        assertEquals("$expected?api-version=1", openAiCompletionsUrl("https://example.test/v1?api-version=1"))
    }

    private fun answering(
        content: String,
        temperature: Int? = null,
        bodies: MutableList<String> = mutableListOf(),
    ) = OpenAiCompatibleTranslator(
        httpClient = {
            HttpClient(
                MockEngine { request ->
                    bodies += request.body.toByteArray().decodeToString()
                    respond(content = content, status = HttpStatusCode.OK)
                },
            )
        },
        json = json,
        endpoint = "https://example.test/v1/chat/completions",
        model = "test-model",
        temperature = temperature,
    )
}

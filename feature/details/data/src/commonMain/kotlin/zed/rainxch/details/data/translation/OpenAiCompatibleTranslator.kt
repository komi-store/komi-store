package zed.rainxch.details.data.translation

import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import zed.rainxch.core.domain.model.settings.OpenAiTranslationPrompt
import zed.rainxch.core.domain.model.settings.SupportedTranslationLanguages
import zed.rainxch.details.domain.model.TranslationResult

internal class TranslationResponseException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

class TranslationResponseTruncatedException(
    message: String,
) : RuntimeException(message)

@Suppress("SwallowedException", "TooManyFunctions")
internal class OpenAiCompatibleTranslator(
    private val httpClient: suspend () -> HttpClient,
    private val json: Json,
    private val endpoint: String,
    private val model: String,
    private val apiKey: String? = null,
    private val userAgent: String? = null,
    private val promptTemplate: String? = null,
    private val temperature: Int? = null,
) : Translator {
    override val maxChunkSize: Int = 2_000

    override suspend fun translate(
        text: String,
        targetLanguage: String,
        sourceLanguage: String,
    ): TranslationResult {
        requireConfigured()
        val prompt = buildPrompt(targetLanguage, sourceLanguage, text)
        val response = postCompletion(prompt)
        if (!response.status.isSuccess()) {
            throw RuntimeException(
                "Translation HTTP ${response.status.value}: ${response.bodyAsText().take(200)}",
            )
        }

        val body = response.bodyAsText()
        val translated =
            if (body.lineSequence().any { it.startsWith("data:") }) {
                readStreamingResponse(body)
            } else {
                readCompleteResponse(body)
            }

        val answer = (if (REASONING_END in text) translated else translated.substringAfter(REASONING_END)).trim()
        if (answer.isEmpty()) throw TranslationResponseException("Translation response is empty")

        // Models drop the spaces at the edges, which can be the indentation of a list item or a code line.
        return TranslationResult(
            translatedText = text.takeWhile(Char::isWhitespace) + answer + text.takeLastWhile(Char::isWhitespace),
            detectedSourceLanguage = null,
        )
    }

    private fun requireConfigured() {
        if (endpoint.isBlank() || model.isBlank()) {
            throw TranslationProviderNotConfiguredException(
                "OpenAI-compatible endpoint/model not configured",
            )
        }
    }

    private fun buildPrompt(
        targetLanguage: String,
        sourceLanguage: String,
        text: String,
    ): String {
        val targetName =
            SupportedTranslationLanguages.findByCode(targetLanguage)?.displayName
                ?: targetLanguage
        val sourceName =
            SupportedTranslationLanguages
                .findByCode(sourceLanguage)
                ?.displayName
                ?.takeIf { sourceLanguage.isNotBlank() && sourceLanguage != "auto" }
        return OpenAiTranslationPrompt.render(
            template = promptTemplate.orEmpty(),
            targetLanguage = targetName,
            sourceLanguage = sourceName,
            text = text,
        )
    }

    private suspend fun postCompletion(prompt: String): HttpResponse =
        httpClient().post(endpoint) {
            timeout {
                requestTimeoutMillis = COMPLETION_TIMEOUT_MS
                socketTimeoutMillis = COMPLETION_TIMEOUT_MS
            }
            contentType(ContentType.Application.Json)
            userAgent?.let { header("User-Agent", it) }
            apiKey?.let { header("Authorization", "Bearer $it") }
            setBody(
                buildJsonObject {
                    put("model", model)
                    temperature?.let { put("temperature", it) }
                    put("stream", true)
                    put(
                        "messages",
                        buildJsonArray {
                            add(
                                buildJsonObject {
                                    put("role", "user")
                                    put("content", prompt)
                                },
                            )
                        },
                    )
                }.toString(),
            )
        }

    @Suppress("ThrowsCount")
    private fun readCompleteResponse(body: String): String {
        val root =
            try {
                json.parseToJsonElement(body) as? JsonObject
            } catch (e: SerializationException) {
                throw TranslationResponseException("Translation response is not valid JSON: ${e.message}", e)
            } catch (e: IllegalArgumentException) {
                throw TranslationResponseException("Translation response is not valid JSON: ${e.message}", e)
            } ?: throw TranslationResponseException("Translation response is not a JSON object")
        if (root.isIncomplete()) {
            throw TranslationResponseTruncatedException(
                "Translation response was cut off by the provider",
            )
        }
        return root
            .choicesMessage()
            ?.messageContent()
            ?: throw TranslationResponseException("Translation response missing message content")
    }

    private fun readStreamingResponse(body: String): String {
        val content = StringBuilder()
        var truncated = false
        for (line in body.lineSequence()) {
            if (!line.startsWith("data:")) continue
            val payload = line.removePrefix("data:").trim()
            if (payload == "[DONE]") break
            val root = parseStreamFrame(payload)
            if (root?.isIncomplete() == true) truncated = true
            val delta = root?.choicesMessage()?.messageContent()
            if (!delta.isNullOrEmpty()) content.append(delta)
        }
        if (truncated) {
            throw TranslationResponseTruncatedException(
                "Translation response was cut off by the provider",
            )
        }
        if (content.isEmpty()) {
            throw TranslationResponseException("Translation response missing streamed message content")
        }
        return content.toString()
    }

    @Suppress("ReturnCount")
    private fun parseStreamFrame(payload: String): JsonObject? {
        if (payload.isEmpty()) return null
        return try {
            json.parseToJsonElement(payload) as? JsonObject
        } catch (e: SerializationException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    private fun JsonObject.messageContent(): String? = this["content"].textContent()

    private fun JsonElement?.textContent(): String? =
        when (this) {
            is JsonPrimitive -> {
                takeIf { it.isString }?.content
            }

            is JsonArray -> {
                mapNotNull { (it as? JsonObject)?.get("text").textContent() }
                    .joinToString("")
                    .takeIf { it.isNotEmpty() }
            }

            else -> {
                null
            }
        }

    private fun JsonObject.firstChoice(): JsonObject? = (this["choices"] as? JsonArray)?.firstOrNull() as? JsonObject

    @Suppress("ReturnCount")
    private fun JsonObject.finishReason(): String? {
        val choices = this["choices"] as? JsonArray ?: return null
        val choice = choices.firstOrNull() as? JsonObject ?: return null
        val raw = choice["finish_reason"] ?: return null
        return (raw as? JsonPrimitive)
            ?.takeIf { it.isString }
            ?.content
    }

    private fun JsonObject.isIncomplete(): Boolean = (this["error"] ?: JsonNull) != JsonNull || finishReason() in INCOMPLETE_FINISH_REASONS

    private fun JsonObject.choicesMessage(): JsonObject? {
        val choice = firstChoice()
        return (choice?.get("message") as? JsonObject) ?: (choice?.get("delta") as? JsonObject)
    }

    private companion object {
        private const val COMPLETION_TIMEOUT_MS = 180_000L
        private const val REASONING_END = "</think>"

        // A failed stream keeps HTTP status 200, and every service names the reason its own way.
        private val INCOMPLETE_FINISH_REASONS =
            setOf(
                "length",
                "error",
                "aborted",
                "content_filter",
                "sensitive",
                "network_error",
                "insufficient_system_resource",
                "model_context_window_exceeded",
            )
    }
}

internal fun openAiCompletionsUrl(baseUrl: String): String {
    val path = baseUrl.substringBefore('?').trimEnd('/')
    val query = baseUrl.substringAfter('?', missingDelimiterValue = "")
    val endpoint = if (path.endsWith(COMPLETIONS_PATH)) path else path + COMPLETIONS_PATH
    return if (query.isEmpty()) endpoint else "$endpoint?$query"
}

private const val COMPLETIONS_PATH = "/chat/completions"

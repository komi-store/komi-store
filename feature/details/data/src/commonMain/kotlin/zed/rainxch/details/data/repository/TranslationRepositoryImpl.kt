package zed.rainxch.details.data.repository

import io.ktor.client.HttpClient
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import zed.rainxch.core.data.network.TranslationClientProvider
import zed.rainxch.core.data.scheduling.AdapterSignal
import zed.rainxch.core.data.scheduling.GatewayHttpExecutor
import zed.rainxch.core.data.scheduling.NetworkAttemptContext
import zed.rainxch.core.data.scheduling.NetworkEgress
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.data.scheduling.NetworkSource
import zed.rainxch.core.data.scheduling.NetworkTrafficClass
import zed.rainxch.core.data.services.LocalizationManager
import zed.rainxch.core.domain.model.settings.OpenAiCompatibleDefaults
import zed.rainxch.core.domain.model.settings.TranslationProvider
import zed.rainxch.core.domain.repository.TweaksRepository
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.TaskDemand
import zed.rainxch.details.data.translation.BaiduTranslator
import zed.rainxch.details.data.translation.DeeplTranslator
import zed.rainxch.details.data.translation.GoogleTranslator
import zed.rainxch.details.data.translation.LibreTranslator
import zed.rainxch.details.data.translation.MicrosoftTranslator
import zed.rainxch.details.data.translation.OpenAiCompatibleTranslator
import zed.rainxch.details.data.translation.Translator
import zed.rainxch.details.data.translation.YoudaoTranslator
import zed.rainxch.details.data.translation.openAiCompletionsUrl
import zed.rainxch.details.domain.model.TranslationResult
import zed.rainxch.details.domain.repository.TranslationRepository
import kotlin.time.Clock

@Suppress("TooManyFunctions")
class TranslationRepositoryImpl(
    private val localizationManager: LocalizationManager,
    private val clientProvider: TranslationClientProvider,
    private val tweaksRepository: TweaksRepository,
    private val gateway: NetworkGateway? = null,
) : TranslationRepository {
    private val httpClient: HttpClient get() = clientProvider.client
    private val gatewayExecutor: GatewayHttpExecutor? = gateway?.let { GatewayHttpExecutor(it) }

    private val json =
        Json {
            ignoreUnknownKeys = true
            isLenient = true
        }

    private val googleTranslator: GoogleTranslator =
        GoogleTranslator(httpClient = { httpClient }, json = json)

    private val indexTranslateTranslator: OpenAiCompatibleTranslator =
        OpenAiCompatibleTranslator(
            httpClient = { httpClient },
            json = json,
            endpoint = "https://index-translate.bilibili.com/v1/chat/completions",
            model = "Index-Translate-35B-A3B",
            userAgent = "Index-Translate-Client/1.0",
            temperature = 0,
        )

    private val cacheMutex = Mutex()
    private val cache = LinkedHashMap<CacheKey, CachedTranslation>(MAX_CACHE_SIZE, 0.75f, true)

    override suspend fun translate(
        text: String,
        targetLanguage: String,
        sourceLanguage: String,
    ): TranslationResult {
        val provider = tweaksRepository.getTranslationProvider().first()
        val providerConfig = providerCacheConfig(provider)
        val cacheKey = CacheKey(provider, providerConfig, text, targetLanguage, sourceLanguage)

        cacheMutex.withLock {
            cache[cacheKey]?.let { cached ->
                if (!cached.isExpired()) return cached.result
                cache.remove(cacheKey)
            }
        }

        val protection = protectFromTranslation(text)

        val translator = resolveTranslator(provider)
        val providerHost = resolveProviderHost(provider)
        val chunks = chunkText(protection.maskedText, translator.maxChunkSize)
        val translated = StringBuilder()
        var detectedLang: String? = null

        for ((index, chunk) in chunks.withIndex()) {
            val (body, delimiter) = chunk
            if (body.isBlank()) {
                translated.append(body)
            } else {
                val response =
                    executeTranslatedChunk(provider, providerHost, index) {
                        translator.translate(body, targetLanguage, sourceLanguage)
                    }
                translated.append(response.translatedText)
                if (detectedLang == null) detectedLang = response.detectedSourceLanguage
            }
            translated.append(delimiter)
        }

        val result =
            TranslationResult(
                translatedText = restoreProtectedSpans(translated.toString(), protection.spans),
                detectedSourceLanguage = detectedLang,
            )

        cacheMutex.withLock {
            if (cache.size >= MAX_CACHE_SIZE) {
                val firstKey = cache.keys.first()
                cache.remove(firstKey)
            }
            cache[cacheKey] = CachedTranslation(result)
        }
        return result
    }

    // For texts nobody is waiting for. Returns null when the gateway refused and nothing was sent.
    suspend fun translateInBackground(
        text: String,
        targetLanguage: String,
    ): String? {
        val provider = tweaksRepository.getTranslationProvider().first()
        val translator = resolveTranslator(provider)
        val host = resolveProviderHost(provider)
        val request = suspend { translator.translate(text, targetLanguage, "auto").translatedText }
        if (gatewayExecutor == null || host == null) return request()
        val name = provider.name.lowercase()
        val execution =
            gatewayExecutor.execute(
                egress =
                    NetworkEgress(
                        host = host,
                        credentialGroup = "translation:$name",
                        trafficClass = NetworkTrafficClass.BatchScan,
                        source = NetworkSource.Browse,
                        sourceKey = "translation:$name",
                    ),
                context =
                    NetworkAttemptContext(
                        operationId = "translate-descriptions:$name",
                        owner = "TranslationRepository",
                        demand = TaskDemand.NormalProgress,
                        userInitiated = false,
                    ),
                // A hard failure would suspend the service for the README that the user wants translated.
                classifyError = { AdapterSignal.SoftGlitch("descriptionTranslation") to FailureCode.NetworkUnreachable },
                block = request,
            )
        return when (execution) {
            is GatewayHttpExecutor.Execution.Completed -> execution.value
            is GatewayHttpExecutor.Execution.Failed -> throw execution.error
            is GatewayHttpExecutor.Execution.Refused -> null
        }
    }

    private suspend fun providerCacheConfig(provider: TranslationProvider): String =
        when (provider) {
            TranslationProvider.OPENAI_COMPATIBLE -> {
                val baseUrl = openAiBaseUrl()
                val model = tweaksRepository.getOpenAiModel().first()
                val prompt = tweaksRepository.getOpenAiPrompt().first()
                "$baseUrl|$model|${prompt.hashCode()}"
            }

            else -> {
                ""
            }
        }

    private fun protectFromTranslation(text: String): TranslationProtection {
        val spans = mutableListOf<String>()
        var masked = text

        masked =
            Regex("```[\\s\\S]*?```", RegexOption.MULTILINE).replace(masked) { match ->
                replaceWithMarker(spans, match.value)
            }

        masked =
            Regex("<[^/!][a-zA-Z0-9]*[^>]*?/>").replace(masked) { match ->
                replaceWithMarker(spans, match.value)
            }
        masked =
            Regex(
                "<(a|img|picture|source|video|audio|svg)\\b[^>]*>[\\s\\S]*?</\\1>",
                RegexOption.IGNORE_CASE,
            ).replace(masked) { match ->
                replaceWithMarker(spans, match.value)
            }
        masked =
            Regex("<img\\b[^>]*>", RegexOption.IGNORE_CASE).replace(masked) { match ->
                replaceWithMarker(spans, match.value)
            }

        masked =
            Regex("\\]\\(([^)]+)\\)").replace(masked) { match ->
                val url = match.groupValues[1]
                "](" + replaceWithMarker(spans, url) + ")"
            }

        masked =
            Regex("https?://[^\\s<>\")]+").replace(masked) { match ->
                replaceWithMarker(spans, match.value)
            }

        masked =
            Regex(
                "\\[!(?:NOTE|TIP|IMPORTANT|WARNING|CAUTION)\\]",
                RegexOption.IGNORE_CASE,
            ).replace(masked) { match ->
                replaceWithMarker(spans, match.value)
            }

        return TranslationProtection(masked, spans)
    }

    private fun replaceWithMarker(
        spans: MutableList<String>,
        value: String,
    ): String {
        val idx = spans.size
        spans += value

        return "⟦TR_${idx}_END⟧"
    }

    private fun restoreProtectedSpans(
        translated: String,
        spans: List<String>,
    ): String {
        if (spans.isEmpty()) return translated
        var result = translated
        spans.forEachIndexed { i, original ->

            val pattern = Regex("⟦\\s*TR_\\s*${i}\\s*_END\\s*⟧")
            result = pattern.replaceFirst(result, Regex.escapeReplacement(original))
        }
        return result
    }

    private data class TranslationProtection(
        val maskedText: String,
        val spans: List<String>,
    )

    override fun getDeviceLanguageCode(): String = localizationManager.getPrimaryLanguageCode()

    private suspend fun executeTranslatedChunk(
        provider: TranslationProvider,
        host: String?,
        chunkIndex: Int,
        block: suspend () -> TranslationResult,
    ): TranslationResult {
        if (gatewayExecutor == null || host == null) return block()
        val egress =
            NetworkEgress(
                host = host,
                credentialGroup = "translation:${provider.name.lowercase()}",
                trafficClass = NetworkTrafficClass.InteractiveUi,
                source = NetworkSource.Details,
                sourceKey = "translation:${provider.name.lowercase()}",
            )
        val context =
            NetworkAttemptContext(
                operationId = "translate:${provider.name.lowercase()}:$chunkIndex",
                owner = "TranslationRepository",
                demand = TaskDemand.ForegroundNeeded,
                userInitiated = true,
            )
        return when (val exec = gatewayExecutor.execute(egress, context, block = block)) {
            is GatewayHttpExecutor.Execution.Completed -> exec.value
            is GatewayHttpExecutor.Execution.Failed -> throw exec.error
            is GatewayHttpExecutor.Execution.Refused -> error("Translation refused by gateway: ${exec.admission}")
        }
    }

    private suspend fun openAiBaseUrl(): String =
        tweaksRepository
            .getOpenAiBaseUrl()
            .first()
            .trim()
            .ifBlank { OpenAiCompatibleDefaults.BASE_URL }

    private suspend fun resolveProviderHost(provider: TranslationProvider): String? =
        when (provider) {
            TranslationProvider.INDEX_TRANSLATE -> {
                "index-translate.bilibili.com"
            }

            // The gateway suspends a host after three failures and probes it on port 443, which a home
            // server doesn't answer, so a corrected setting would stay blocked for minutes.
            TranslationProvider.OPENAI_COMPATIBLE -> {
                null
            }

            TranslationProvider.BAIDU -> {
                "fanyi-api.baidu.com"
            }

            TranslationProvider.GOOGLE -> {
                "translate.googleapis.com"
            }

            TranslationProvider.YOUDAO -> {
                "openapi.youdao.com"
            }

            TranslationProvider.DEEPL -> {
                "api-free.deepl.com"
            }

            TranslationProvider.MICROSOFT -> {
                "api.cognitive.microsofttranslator.com"
            }

            TranslationProvider.LIBRE_TRANSLATE -> {
                val configured = tweaksRepository.getLibreTranslateBaseUrl().first()
                val baseUrl = configured.takeIf { it.isNotBlank() } ?: LIBRE_TRANSLATE_DEFAULT_URL
                baseUrl
                    .removePrefix("https://")
                    .removePrefix("http://")
                    .substringBefore('/')
                    .ifBlank { "translate.disroot.org" }
            }
        }

    private suspend fun resolveTranslator(provider: TranslationProvider): Translator =
        when (provider) {
            TranslationProvider.INDEX_TRANSLATE -> {
                indexTranslateTranslator
            }

            TranslationProvider.OPENAI_COMPATIBLE -> {
                val endpoint = openAiCompletionsUrl(openAiBaseUrl())
                val allowInsecureHttp = tweaksRepository.getAllowInsecureHttp().first()
                OpenAiCompatibleTranslator(
                    httpClient = { clientProvider.clientFor(endpoint, allowInsecureHttp) },
                    json = json,
                    endpoint = endpoint,
                    model = tweaksRepository.getOpenAiModel().first(),
                    apiKey = tweaksRepository.getOpenAiApiKey().first().takeIf { it.isNotBlank() },
                    promptTemplate = tweaksRepository.getOpenAiPrompt().first(),
                )
            }

            TranslationProvider.BAIDU -> {
                val appId = tweaksRepository.getBaiduAppId().first()
                val appSecret = tweaksRepository.getBaiduAppSecret().first()
                BaiduTranslator(
                    httpClient = { httpClient },
                    json = json,
                    appId = appId,
                    appSecret = appSecret,
                )
            }

            TranslationProvider.GOOGLE -> {
                googleTranslator
            }

            TranslationProvider.YOUDAO -> {
                val appKey = tweaksRepository.getYoudaoAppKey().first()
                val appSecret = tweaksRepository.getYoudaoAppSecret().first()
                YoudaoTranslator(
                    httpClient = { httpClient },
                    json = json,
                    appKey = appKey,
                    appSecret = appSecret,
                )
            }

            TranslationProvider.LIBRE_TRANSLATE -> {
                val configured = tweaksRepository.getLibreTranslateBaseUrl().first()
                val baseUrl = configured.takeIf { it.isNotBlank() } ?: LIBRE_TRANSLATE_DEFAULT_URL
                val apiKey = tweaksRepository.getLibreTranslateApiKey().first().takeIf { it.isNotBlank() }
                LibreTranslator(
                    httpClient = { httpClient },
                    json = json,
                    baseUrl = baseUrl,
                    apiKey = apiKey,
                )
            }

            TranslationProvider.DEEPL -> {
                val authKey = tweaksRepository.getDeeplAuthKey().first()
                DeeplTranslator(
                    httpClient = { httpClient },
                    json = json,
                    authKey = authKey,
                )
            }

            TranslationProvider.MICROSOFT -> {
                val key = tweaksRepository.getMicrosoftTranslatorKey().first()
                val region = tweaksRepository.getMicrosoftTranslatorRegion().first()
                MicrosoftTranslator(
                    httpClient = { httpClient },
                    json = json,
                    subscriptionKey = key,
                    subscriptionRegion = region,
                )
            }
        }

    companion object {
        private const val MAX_CACHE_SIZE = 50
        private const val CACHE_TTL_MS = 30 * 60 * 1000L

        private const val LIBRE_TRANSLATE_DEFAULT_URL = "https://translate.disroot.org"
    }

    private class CachedTranslation(
        val result: TranslationResult,
        private val timestamp: Long = Clock.System.now().toEpochMilliseconds(),
    ) {
        fun isExpired(): Boolean = Clock.System.now().toEpochMilliseconds() - timestamp > CACHE_TTL_MS
    }

    private data class CacheKey(
        val provider: TranslationProvider,
        val providerConfig: String,
        val text: String,
        val targetLanguage: String,
        val sourceLanguage: String,
    )
}

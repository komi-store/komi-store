package zed.rainxch.details.data.translation

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.data.local.db.dao.CacheDao
import zed.rainxch.core.data.local.db.entities.CacheEntryEntity
import zed.rainxch.core.data.services.LocalizationManager
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.settings.TranslationProvider
import zed.rainxch.core.domain.repository.DescriptionTranslator
import zed.rainxch.core.domain.repository.TweaksRepository
import zed.rainxch.core.domain.scheduling.RequestResidency
import zed.rainxch.core.domain.scheduling.RequestResidencyElement
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

// Translates the descriptions that stay on the screen. Two requests may run at once, so the cards on
// the screen don't wait for the ones that were scrolled past. [translate] returns null when the
// network gateway refused and nothing was sent.
internal class DescriptionTranslatorImpl(
    private val translate: suspend (text: String, target: String) -> String?,
    private val tweaksRepository: TweaksRepository,
    private val localizationManager: LocalizationManager,
    private val cacheDao: () -> CacheDao,
    private val logger: KomiStoreLogger,
    scope: CoroutineScope,
    private val restTime: Duration = 500.milliseconds,
    private val pause: Duration = 1.minutes,
) : DescriptionTranslator {
    private val _translations = MutableStateFlow<Map<String, String>>(emptyMap())
    override val translations: StateFlow<Map<String, String>> = _translations.asStateFlow()

    // Counted, because two cards can show the same description. [onScreen] has only the ones that stayed.
    private val visible = MutableStateFlow<Map<String, Int>>(emptyMap())
    private val onScreen = MutableStateFlow<Map<String, Int>>(emptyMap())
    private val inFlight = MutableStateFlow<Set<String>>(emptySet())
    private val failures = MutableStateFlow<Map<String, Int>>(emptyMap())
    private val failedInARow = MutableStateFlow(0)

    // Null while nothing is translated: the setting is off, or the service gets a pause.
    private val activeTarget = MutableStateFlow<String?>(null)

    override val pending: StateFlow<Set<String>> =
        combine(visible, _translations, failures, activeTarget) { shown, translated, failed, target ->
            if (target == null) emptySet() else waiting(shown.keys, translated.keys, failed, target).toSet()
        }.stateIn(scope, SharingStarted.WhileSubscribed(), emptySet())

    init {
        scope.launch(RequestResidencyElement(RequestResidency.BackgroundResident)) {
            settings().collectLatest { settings ->
                activeTarget.value = null
                if (settings == null) {
                    _translations.value = emptyMap()
                } else {
                    translateWhatIsShown(settings.target)
                }
            }
        }
    }

    override suspend fun keepTranslated(description: String) =
        visible.holding(description) {
            delay(restTime)
            onScreen.holding(description) { awaitCancellation() }
        }

    private fun settings(): Flow<Settings?> =
        combine(
            tweaksRepository.getAutoTranslateEnabled(),
            tweaksRepository.getAutoTranslateTargetLang(),
            tweaksRepository.getAppLanguage(),
            tweaksRepository.getTranslationProvider(),
        ) { enabled, picked, appLanguage, provider ->
            if (enabled) {
                Settings(descriptionTarget(picked, appLanguage, localizationManager.getSystemLanguageTag()), provider)
            } else {
                null
            }
        }.distinctUntilChanged()

    private suspend fun translateWhatIsShown(target: String) =
        coroutineScope {
            val keyPrefix = "description:$target:"
            _translations.value = readSaved(keyPrefix)
            failures.value = emptyMap()
            inFlight.value = emptySet()
            failedInARow.value = 0
            activeTarget.value = target
            val slots = Semaphore(MAX_REQUESTS)
            while (true) {
                slots.acquire()
                val texts = awaitNextBatch(target)
                inFlight.update { it + texts }
                launch {
                    try {
                        translateBatch(texts, target, keyPrefix)
                    } finally {
                        inFlight.update { it - texts.toSet() }
                        slots.release()
                    }
                }
            }
        }

    private suspend fun awaitNextBatch(target: String): List<String> {
        while (true) {
            combine(onScreen, inFlight, activeTarget) { shown, _, _ ->
                // A text that failed gets new tries when it is shown again.
                failures.update { failed -> failed.filterKeys { it in shown } }
                nextBatch(target)
            }.first { it.isNotEmpty() }
            // The cards of one screen arrive one after another.
            delay(GATHER_TIME)
            val texts = nextBatch(target)
            if (texts.isNotEmpty()) return texts
        }
    }

    private suspend fun translateBatch(
        texts: List<String>,
        target: String,
        keyPrefix: String,
    ) {
        val answer = request(batchRequest(texts), target)
        val translated = answer?.let { batchAnswer(it, texts.size) }
        if (translated != null) {
            save(keyPrefix, texts.zip(translated).toMap())
        } else if (answer != null) {
            failures.update { failed -> failed + texts.associateWith { (failed[it] ?: 0) + 1 } }
        }
        val failedRequests = failedInARow.updateAndGet { if (answer?.isBlank() == true) it + 1 else 0 }
        if (answer == null || failedRequests >= FAILURES_BEFORE_PAUSE) {
            failedInARow.value = 0
            activeTarget.value = null
            delay(pause)
            activeTarget.value = target
        }
    }

    // Texts that failed go alone and last, so that one bad text can't hold up the others.
    private fun nextBatch(target: String): List<String> {
        if (activeTarget.value == null) return emptyList()
        val failed = failures.value
        val waiting = waiting(onScreen.value.keys - inFlight.value, _translations.value.keys, failed, target)
        return firstBatchOf(waiting.filter { it !in failed })
            .ifEmpty { listOfNotNull(waiting.minByOrNull { failed.getValue(it) }) }
    }

    private fun waiting(
        shown: Set<String>,
        translated: Set<String>,
        failed: Map<String, Int>,
        target: String,
    ): List<String> =
        shown.filter { text ->
            val language = descriptionLanguage(text)
            text !in translated &&
                language != null &&
                language != target.substringBefore('-') &&
                fitsInBatch(text) &&
                (failed[text] ?: 0) < MAX_TRIES
        }

    // Blank means that the request failed.
    @Suppress("TooGenericExceptionCaught")
    private suspend fun request(
        text: String,
        target: String,
    ): String? =
        try {
            withTimeout(REQUEST_TIMEOUT) { translate(text, target) }
        } catch (e: CancellationException) {
            // A timeout, or a proxy change closed the HTTP client. Neither may end the worker.
            currentCoroutineContext().ensureActive()
            logger.warn("Description translation stopped: ${e.message}")
            ""
        } catch (e: Exception) {
            logger.warn("Description translation failed: ${e.message}")
            ""
        }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun readSaved(keyPrefix: String): Map<String, String> =
        try {
            cacheDao()
                .getValidByPrefix(keyPrefix, Clock.System.now().toEpochMilliseconds())
                .associate { it.key.removePrefix(keyPrefix) to it.jsonData }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn("Reading saved description translations failed: ${e.message}")
            emptyMap()
        }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun save(
        keyPrefix: String,
        translated: Map<String, String>,
    ) {
        _translations.update { it + translated }
        val now = Clock.System.now()
        try {
            translated.forEach { (original, translation) ->
                cacheDao().put(
                    CacheEntryEntity(
                        key = keyPrefix + original,
                        jsonData = translation,
                        cachedAt = now.toEpochMilliseconds(),
                        expiresAt = (now + KEEP_TIME).toEpochMilliseconds(),
                    ),
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn("Saving description translations failed: ${e.message}")
        }
    }

    private data class Settings(
        val target: String,
        // Only here so that a change of the service starts over at once.
        val provider: TranslationProvider,
    )

    private companion object {
        // The gateway admits this many background requests to one host and keeps a third for the user's own.
        const val MAX_REQUESTS = 2
        const val MAX_TRIES = 3
        const val FAILURES_BEFORE_PAUSE = 2
        val GATHER_TIME = 100.milliseconds
        val REQUEST_TIMEOUT = 60.seconds
        val KEEP_TIME = 365.days
    }
}

private suspend fun MutableStateFlow<Map<String, Int>>.holding(
    description: String,
    block: suspend () -> Unit,
) {
    update { shown -> shown + (description to (shown[description] ?: 0) + 1) }
    try {
        block()
    } finally {
        update { shown ->
            val left = shown.getValue(description) - 1
            if (left == 0) shown - description else shown + (description to left)
        }
    }
}

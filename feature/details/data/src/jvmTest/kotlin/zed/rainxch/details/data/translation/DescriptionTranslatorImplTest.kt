package zed.rainxch.details.data.translation

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.data.local.db.dao.CacheDao
import zed.rainxch.core.data.local.db.entities.CacheEntryEntity
import zed.rainxch.core.data.services.LocalizationManager
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.settings.TranslationProvider
import zed.rainxch.core.domain.repository.TweaksRepository
import java.io.IOException
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class DescriptionTranslatorImplTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val enabled = MutableStateFlow(true)
    private val target = MutableStateFlow<String?>("de")
    private val dao = MemoryCacheDao()
    private val requests = CopyOnWriteArrayList<String>()

    @AfterTest
    fun tearDown() = scope.cancel()

    @Test
    fun nothing_is_read_or_sent_while_the_setting_is_off() =
        runBlocking {
            enabled.value = false
            val translator = translator()
            show(translator, "A music player")
            delay(SETTLE)

            assertEquals(emptyList(), requests)
            assertEquals(0, dao.reads)
            assertEquals(emptyMap(), translator.translations.value)
        }

    @Test
    fun the_cards_of_one_screen_go_in_one_request() =
        runBlocking {
            val translator = translatorThatStartsWith("A music player", "A weather app")
            translator.awaitKeys("A music player", "A weather app")

            assertEquals(listOf("1. A music player\n2. A weather app"), requests)
            assertEquals("de A weather app", translator.translations.value["A weather app"])
        }

    @Test
    fun saved_translations_come_back_without_a_request_and_a_changed_text_is_new() =
        runBlocking {
            val first = translator()
            show(first, "A music player")
            first.awaitKeys("A music player")
            until { dao.rows.size == 1 }
            requests.clear()

            val restarted = translator()
            show(restarted, "A music player", "A better music player")
            restarted.awaitKeys("A music player", "A better music player")

            assertEquals(listOf("A better music player"), requests)
        }

    @Test
    fun a_text_in_the_target_language_is_never_sent() =
        runBlocking {
            target.value = "zh-TW"
            val translator = translator()
            show(translator, "一款音乐播放器", "123", "A music player")
            translator.awaitKeys("A music player")
            delay(SETTLE)

            assertEquals(listOf("A music player"), requests)
            assertEquals(setOf("A music player"), translator.translations.value.keys)
        }

    @Test
    fun after_a_mixed_up_answer_the_texts_go_one_by_one() =
        runBlocking {
            val translator = translatorThatStartsWith("One", "Two") { text -> if ('\n' in text) "1. one and two" else "de $text" }
            translator.awaitKeys("One", "Two")

            assertEquals(listOf("1. One\n2. Two", "One", "Two"), requests)
            assertEquals("de Two", translator.translations.value["Two"])
        }

    @Test
    fun a_text_that_always_fails_does_not_hold_up_others_and_is_given_up() =
        runBlocking {
            val translator =
                translatorThatStartsWith("Bad", "Good") { text ->
                    if ("Bad" in text) throw IOException("refused") else translateAll(text)
                }
            translator.awaitKeys("Good")
            until { requests.count { it == "Bad" } == 2 }
            delay(SETTLE)

            assertEquals(2, requests.count { it == "Bad" })
        }

    @Test
    fun a_text_that_was_given_up_is_tried_again_when_it_is_shown_again() =
        runBlocking {
            var online = false
            val translator = translator { text -> if (online) translateAll(text) else throw IOException("offline") }
            val card = show(translator, "A music player")
            until { requests.size == 3 }
            delay(SETTLE)
            assertEquals(3, requests.size)

            online = true
            card.cancelAndJoin()
            delay(SETTLE)
            show(translator, "A music player")
            translator.awaitKeys("A music player")
        }

    @Test
    fun a_refusal_by_the_gateway_is_not_a_failure() =
        runBlocking {
            val translator = translator { text -> if (requests.size <= 5) null else translateAll(text) }
            show(translator, "A music player")
            translator.awaitKeys("A music player")

            assertEquals(6, requests.size)
        }

    @Test
    fun a_text_that_only_flies_past_is_not_sent_and_a_sent_one_is_kept() =
        runBlocking {
            val answer = CompletableDeferred<Unit>()
            val translator =
                translator(restTime = 1.seconds) { text ->
                    answer.await()
                    translateAll(text)
                }
            val quick = show(translator, "Scrolled past")
            val slow = show(translator, "Was read")
            delay(50)
            quick.cancelAndJoin()
            until { requests.isNotEmpty() }
            slow.cancelAndJoin()
            answer.complete(Unit)
            translator.awaitKeys("Was read")

            assertEquals(listOf("Was read"), requests)
        }

    @Test
    fun the_screen_does_not_wait_for_cards_that_were_scrolled_past() =
        runBlocking {
            val slowAnswer = CompletableDeferred<Unit>()
            val translator =
                translator { text ->
                    if ("Scrolled" in text || "Third" in text) slowAnswer.await()
                    translateAll(text)
                }
            val gone = show(translator, "Scrolled past")
            until { requests.size == 1 }
            gone.cancelAndJoin()
            show(translator, "On the screen")
            translator.awaitKeys("On the screen")
            assertEquals(setOf("On the screen"), translator.translations.value.keys)

            show(translator, "Third")
            until { requests.size == 3 }
            show(translator, "Fourth")
            delay(SETTLE)
            assertEquals(listOf("Scrolled past", "On the screen", "Third"), requests)

            slowAnswer.complete(Unit)
            translator.awaitKeys("Scrolled past", "On the screen", "Third", "Fourth")
        }

    @Test
    fun the_same_text_on_two_cards_is_sent_once_and_stays_until_both_are_gone() =
        runBlocking {
            enabled.value = false
            val translator = translator()
            val first = show(translator, "A music player")
            show(translator, "A music player")
            delay(SETTLE)
            first.cancelAndJoin()
            enabled.value = true
            translator.awaitKeys("A music player")

            assertEquals(listOf("A music player"), requests)
        }

    @Test
    fun a_new_target_drops_the_running_request_and_switching_off_shows_the_originals() =
        runBlocking {
            val firstRequest = CompletableDeferred<Unit>()
            val translator =
                translator { text ->
                    if (requests.size == 1) {
                        firstRequest.complete(Unit)
                        delay(10.seconds)
                    }
                    translateAll(text)
                }
            show(translator, "A music player")
            firstRequest.await()
            target.value = "fr"
            translator.awaitKeys("A music player")
            until { dao.rows.isNotEmpty() }
            assertEquals(setOf("description:fr:A music player"), dao.rows.keys.toSet())

            enabled.value = false
            until { translator.translations.value.isEmpty() }
        }

    @Test
    fun a_closed_client_or_a_broken_database_does_not_end_the_worker() =
        runBlocking {
            dao.broken = true
            val translator =
                translator { text -> if (requests.size == 1) throw CancellationException("client closed") else translateAll(text) }
            show(translator, "A music player")
            translator.awaitKeys("A music player")
            show(translator, "A weather app")
            translator.awaitKeys("A music player", "A weather app")
        }

    @Test
    fun a_text_is_pending_until_its_translation_arrives() =
        runBlocking {
            target.value = "zh-CN"
            val answer = CompletableDeferred<Unit>()
            val translator =
                translator { text ->
                    answer.await()
                    translateAll(text)
                }
            show(translator, "A music player", "一款音乐播放器", "123")
            translator.awaitPending("A music player")

            answer.complete(Unit)
            translator.awaitPending()
            assertEquals(setOf("A music player"), translator.translations.value.keys)
        }

    @Test
    fun a_text_is_pending_as_soon_as_it_is_shown() =
        runBlocking {
            val translator = translator(restTime = 1.minutes)
            val card = show(translator, "A music player")
            translator.awaitPending("A music player")
            assertEquals(emptyList(), requests)

            card.cancelAndJoin()
            translator.awaitPending()
        }

    @Test
    fun a_text_is_not_pending_any_more_after_the_last_try() =
        runBlocking {
            val answer = CompletableDeferred<Unit>()
            val translator =
                translator {
                    answer.await()
                    throw IOException("offline")
                }
            show(translator, "A music player")
            translator.awaitPending("A music player")

            answer.complete(Unit)
            until { requests.size == 3 }
            translator.awaitPending()
            delay(SETTLE)
            assertEquals(emptySet(), translator.pending.value)
        }

    @Test
    fun nothing_is_pending_during_a_pause_or_with_the_setting_off() =
        runBlocking {
            val answer = CompletableDeferred<Unit>()
            val refused =
                translator(pause = 1.minutes) {
                    answer.await()
                    null
                }
            show(refused, "A music player")
            refused.awaitPending("A music player")
            answer.complete(Unit)
            refused.awaitPending()

            val slow = translator { awaitCancellation() }
            show(slow, "A weather app")
            slow.awaitPending("A weather app")
            enabled.value = false
            slow.awaitPending()
        }

    private fun translateAll(text: String): String =
        text.lines().joinToString("\n") { line ->
            val number = Regex("^\\d+\\. ").find(line)?.value.orEmpty()
            "${number}de ${line.removePrefix(number)}"
        }

    private fun translator(
        restTime: Duration = 10.milliseconds,
        pause: Duration = 20.milliseconds,
        answer: suspend (String) -> String? = { translateAll(it) },
    ) = DescriptionTranslatorImpl(
        translate = { text, _ ->
            requests += text
            answer(text)
        },
        tweaksRepository = tweaks(),
        localizationManager = EnglishSystem,
        cacheDao = { dao },
        logger = SilentLogger,
        scope = scope,
        restTime = restTime,
        pause = pause,
    )

    // The cards gather while the switch is off, so a slow machine can't split them into two requests.
    private suspend fun translatorThatStartsWith(
        vararg descriptions: String,
        answer: suspend (String) -> String? = { translateAll(it) },
    ): DescriptionTranslatorImpl {
        enabled.value = false
        val translator = translator(answer = answer)
        show(translator, *descriptions)
        delay(SETTLE)
        enabled.value = true
        return translator
    }

    private fun show(
        translator: DescriptionTranslatorImpl,
        vararg descriptions: String,
    ): Job =
        scope.launch {
            descriptions.forEach { description ->
                launch { translator.keepTranslated(description) }
                delay(2)
            }
        }

    private suspend fun DescriptionTranslatorImpl.awaitKeys(vararg originals: String) {
        withTimeout(20.seconds) { translations.first { it.keys.containsAll(originals.toList()) } }
    }

    private suspend fun DescriptionTranslatorImpl.awaitPending(vararg originals: String) {
        withTimeout(20.seconds) { pending.first { it == originals.toSet() } }
    }

    private suspend fun until(condition: () -> Boolean) =
        withTimeout(20.seconds) {
            while (!condition()) delay(5)
        }

    private fun tweaks(): TweaksRepository {
        val values =
            mapOf(
                "getAutoTranslateEnabled" to enabled,
                "getAutoTranslateTargetLang" to target,
                "getAppLanguage" to MutableStateFlow<String?>(null),
                "getTranslationProvider" to MutableStateFlow(TranslationProvider.GOOGLE),
            )
        val type = TweaksRepository::class.java
        return Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, _ ->
            values.getValue(method.name)
        } as TweaksRepository
    }

    private class MemoryCacheDao : CacheDao {
        val rows = ConcurrentHashMap<String, CacheEntryEntity>()

        @Volatile
        var reads = 0

        @Volatile
        var broken = false

        override suspend fun getValid(
            key: String,
            now: Long,
        ) = rows[key]

        override suspend fun getAny(key: String) = rows[key]

        override suspend fun getValidByPrefix(
            prefix: String,
            now: Long,
        ): List<CacheEntryEntity> {
            reads++
            if (broken) throw IOException("database")
            return rows.values.filter { it.key.startsWith(prefix) && it.expiresAt > now }
        }

        override suspend fun put(entry: CacheEntryEntity) {
            if (broken) throw IOException("database")
            rows[entry.key] = entry
        }

        override suspend fun delete(key: String) = Unit

        override suspend fun deleteIfMatches(
            key: String,
            cachedAt: Long,
        ) = Unit

        override suspend fun deleteByPrefix(prefix: String) = Unit

        override suspend fun deleteExpired(now: Long) = Unit

        override suspend fun deleteAll() = Unit
    }

    private object EnglishSystem : LocalizationManager {
        override fun getCurrentLanguageCode() = "en"

        override fun getPrimaryLanguageCode() = "en"

        override fun getSystemLanguageTag() = "en-US"

        override fun setActiveLanguageTag(tag: String?) = Unit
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
        val SETTLE = 250.milliseconds
    }
}

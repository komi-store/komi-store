package zed.rainxch.githubstore

import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.domain.model.appearance.AccentId
import zed.rainxch.core.domain.model.appearance.AppPersonality
import zed.rainxch.core.domain.model.appearance.ContentWidth
import zed.rainxch.core.domain.model.appearance.MangaPaperId
import zed.rainxch.core.domain.model.error.RateLimitInfo
import zed.rainxch.core.domain.system.DatabaseRecoverySource
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class MainViewModelOnboardingTest {
    private val storedPersonality = MutableStateFlow(AppPersonality.CLASSIC)
    private val storedAccent = MutableStateFlow(AccentId.CRIMSON)
    private val storedPaper = MutableStateFlow(MangaPaperId.DAY)
    private val storedCompleted = MutableStateFlow(false)
    private val writes = CopyOnWriteArrayList<Pair<String, Any?>>()

    @Test
    fun chosen_look_stays_visible_while_the_saved_values_arrive_one_by_one() {
        withViewModel {
            onAction(MainAction.SelectOnboardingPersonality(AppPersonality.MANGA))
            onAction(MainAction.SelectOnboardingAccent(AccentId.COBALT))
            onAction(MainAction.CompleteThemeOnboarding(AppPersonality.MANGA, AccentId.COBALT))
            assertLook(AppPersonality.MANGA, AccentId.COBALT)

            storedPaper.value = MangaPaperId.NIGHT
            awaitState { it.mangaPaper == MangaPaperId.NIGHT }
            assertLook(AppPersonality.MANGA, AccentId.COBALT)

            storedAccent.value = AccentId.COBALT
            awaitState { it.accent == AccentId.COBALT }
            assertLook(AppPersonality.MANGA, AccentId.COBALT)

            storedPersonality.value = AppPersonality.MANGA
            awaitState { it.personality == AppPersonality.MANGA }
            assertLook(AppPersonality.MANGA, AccentId.COBALT)
        }
    }

    @Test
    fun answer_is_saved_after_the_chosen_look() {
        withViewModel {
            onAction(MainAction.CompleteThemeOnboarding(AppPersonality.MANGA, AccentId.COBALT))

            awaitWrites(
                "setPersonality" to AppPersonality.MANGA,
                "setAccentId" to AccentId.COBALT,
                "setThemeOnboardingCompleted" to true,
            )
        }
    }

    @Test
    fun skip_drops_the_preview_and_saves_only_the_answer() {
        withViewModel {
            onAction(MainAction.SelectOnboardingPersonality(AppPersonality.MANGA))
            onAction(MainAction.SelectOnboardingAccent(AccentId.COBALT))
            onAction(MainAction.SkipThemeOnboarding)

            assertLook(AppPersonality.CLASSIC, AccentId.CRIMSON)
            awaitWrites("setThemeOnboardingCompleted" to true)
        }
    }

    @Test
    fun later_change_in_tweaks_replaces_the_chosen_look() {
        withViewModel {
            onAction(MainAction.CompleteThemeOnboarding(AppPersonality.CLASSIC, AccentId.CRIMSON))
            storedCompleted.value = true

            storedPersonality.value = AppPersonality.MANGA
            storedAccent.value = AccentId.SUN
            awaitState { it.personality == AppPersonality.MANGA && it.accent == AccentId.SUN }
            assertLook(AppPersonality.MANGA, AccentId.SUN)
        }
    }

    @Test
    fun answered_install_is_not_asked() {
        storedCompleted.value = true
        withViewModel(isAsked = false) {
            assertFalse(state.value.showThemeOnboarding)
        }
    }

    private fun MainViewModel.assertLook(
        personality: AppPersonality,
        accent: AccentId,
    ) {
        val current = state.value
        assertEquals(personality, current.onboardingPreviewPersonality ?: current.personality)
        assertEquals(accent, current.onboardingPreviewAccent ?: current.accent)
        assertFalse(current.showThemeOnboarding)
    }

    private suspend fun MainViewModel.awaitState(predicate: (MainState) -> Boolean) {
        withTimeout(5_000L) { state.first { predicate(it) } }
    }

    private suspend fun awaitWrites(vararg expected: Pair<String, Any?>) {
        withTimeout(5_000L) { while (writes.size < expected.size) delay(10L) }
        assertEquals(expected.toList(), writes.toList())
    }

    private fun withViewModel(
        isAsked: Boolean = true,
        block: suspend MainViewModel.() -> Unit,
    ) {
        runBlocking {
            withContext(Dispatchers.Main) {
                val viewModel = createViewModel()
                try {
                    viewModel.awaitState { it.isAppearanceLoaded && it.personality == storedPersonality.value }
                    assertEquals(isAsked, viewModel.state.value.showThemeOnboarding)
                    viewModel.block()
                } finally {
                    viewModel.viewModelScope.cancel()
                }
            }
        }
    }

    private fun createViewModel(): MainViewModel =
        MainViewModel(
            tweaksRepository =
                stub(
                    answers =
                        mapOf(
                            "getPersonality" to storedPersonality,
                            "getAccentId" to storedAccent,
                            "getMangaPaper" to storedPaper,
                            "getAmoledTheme" to MutableStateFlow(false),
                            "getIsDarkTheme" to MutableStateFlow<Boolean?>(null),
                            "getAppLanguage" to MutableStateFlow<String?>(null),
                            "getThemeOnboardingCompleted" to storedCompleted,
                            "getScrollbarEnabled" to MutableStateFlow(false),
                            "getContentWidth" to MutableStateFlow(ContentWidth.COMPACT),
                        ),
                    onOther = { method, argument -> writes += method to argument },
                ),
            userSessionRepository =
                stub(
                    mapOf(
                        "isUserLoggedIn" to emptyFlow<Boolean>(),
                        "getLastKnownSession" to null,
                        "getSessionExpiredEvent" to MutableSharedFlow<Unit>(),
                    ),
                ),
            rateLimitRepository =
                stub(
                    mapOf(
                        "getRateLimitState" to MutableStateFlow<RateLimitInfo?>(null),
                        "getRateLimitExhaustedEvent" to MutableSharedFlow<RateLimitInfo>(),
                    ),
                ),
            logger = stub(emptyMap()),
            localizationManager = stub(emptyMap()),
            databaseRecoverySource =
                stub(mapOf("getRecoveryNotice" to MutableStateFlow<DatabaseRecoverySource.Notice?>(null))),
        )

    private inline fun <reified T : Any> stub(
        answers: Map<String, Any?>,
        noinline onOther: (method: String, argument: Any?) -> Unit = { _, _ -> },
    ): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, args ->
            if (method.name in answers) {
                answers[method.name]
            } else {
                onOther(method.name, args?.firstOrNull())
            }
        } as T
}

package zed.rainxch.tweaks.presentation.feedback

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.CreationExtras
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.domain.helpers.BrowserHelper
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.account.SessionSnapshot
import zed.rainxch.core.domain.model.account.UserProfile
import zed.rainxch.core.domain.model.installation.InstallerType
import zed.rainxch.core.domain.repository.TweaksRepository
import zed.rainxch.core.domain.repository.UserSessionRepository
import zed.rainxch.core.domain.system.AppVersionInfo
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Suppress("LongMethod")
class FeedbackDismissCancelTest {
    @Test
    fun dismissCancelsInFlightDiagnosticsCollectionAndReopenResumes() =
        runBlocking {
            val collectCalls = AtomicInteger(0)
            val firstCollectEntered = CompletableDeferred<Unit>()
            val firstCollectCancelled = CompletableDeferred<Boolean>()

            val tweaksRepo =
                Proxy.newProxyInstance(
                    TweaksRepository::class.java.classLoader,
                    arrayOf(TweaksRepository::class.java),
                ) { _, method, _ ->
                    when (method.name) {
                        "getInstallerType" -> {
                            flow {
                                val call = collectCalls.incrementAndGet()
                                if (call == 1) {
                                    firstCollectEntered.complete(Unit)
                                    try {
                                        delay(60_000L)
                                    } catch (e: CancellationException) {
                                        firstCollectCancelled.complete(true)
                                        throw e
                                    }
                                }
                                emit(InstallerType.DEFAULT)
                            }
                        }

                        "getAppLanguage" -> {
                            flowOf("en")
                        }

                        "getThemeColor" -> {
                            flowOf(null)
                        }

                        "getIsDarkTheme" -> {
                            flowOf(true)
                        }

                        "getAmoledTheme" -> {
                            flowOf(false)
                        }

                        else -> {
                            emptyFlow<Any>()
                        }
                    }
                } as TweaksRepository

            val sessionRepo =
                object : UserSessionRepository {
                    override fun isUserLoggedIn(): Flow<Boolean> = MutableStateFlow(false)

                    override fun getUser(): Flow<UserProfile?> = MutableStateFlow(null)

                    override suspend fun isCurrentlyUserLoggedIn(): Boolean = false

                    override val lastKnownSession: SessionSnapshot? = null

                    override suspend fun primeSession() = Unit

                    override fun clearLastKnownSession() = Unit

                    override val sessionExpiredEvent = MutableSharedFlow<Unit>()

                    override suspend fun notifySessionExpired(tokenKey: String?) = Unit

                    override suspend fun notifyRequestSucceeded(tokenKey: String?) = Unit

                    override suspend fun logout() = Unit
                }

            val browserHelper =
                Proxy.newProxyInstance(
                    BrowserHelper::class.java.classLoader,
                    arrayOf(BrowserHelper::class.java),
                ) { _, _, _ -> Unit } as BrowserHelper

            val versionInfo =
                object : AppVersionInfo {
                    override val versionName: String = "1.0.0-test"
                    override val versionCode: Int = 100
                }

            val logger =
                object : KomiStoreLogger {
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

            val vm = FeedbackViewModel(browserHelper, tweaksRepo, sessionRepo, versionInfo, logger)
            val store = attachToStore(vm)
            try {
                withTimeout(5_000L) { firstCollectEntered.await() }
                vm.onAction(FeedbackAction.OnDismiss)

                assertTrue(withTimeout(5_000L) { firstCollectCancelled.await() })
                assertNull(vm.state.value.diagnostics)

                vm.startDiagnosticsCollection()
                withTimeout(5_000L) {
                    while (vm.state.value.diagnostics == null) delay(10L)
                }
                assertNotNull(vm.state.value.diagnostics)
                assertEquals(
                    "1.0.0-test",
                    vm.state.value.diagnostics
                        ?.appVersion,
                )
                assertEquals(2, collectCalls.get())
            } finally {
                store.clear()
            }
        }

    private fun attachToStore(vm: ViewModel): ViewModelStore {
        val store = ViewModelStore()
        val factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(
                    modelClass: KClass<T>,
                    extras: CreationExtras,
                ): T = vm as T
            }
        ViewModelProvider.create(store, factory)[vm::class]
        return store
    }
}

package zed.rainxch.auth.presentation

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.CreationExtras
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zed.rainxch.auth.domain.repository.AuthPath
import zed.rainxch.auth.domain.repository.AuthenticationRepository
import zed.rainxch.auth.domain.repository.DeviceFlowStart
import zed.rainxch.auth.domain.repository.DevicePollResult
import zed.rainxch.auth.domain.repository.PollOutcome
import zed.rainxch.auth.domain.repository.WebAuthRegistration
import zed.rainxch.auth.presentation.model.AuthLoginState
import zed.rainxch.core.domain.helpers.BrowserHelper
import zed.rainxch.core.domain.helpers.ClipboardHelper
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.account.github.GithubDeviceStart
import zed.rainxch.core.domain.model.account.github.GithubDeviceTokenSuccess
import zed.rainxch.core.domain.scheduling.AuthFreezeController
import zed.rainxch.core.domain.scheduling.AuthFreezeHandle
import java.util.concurrent.atomic.AtomicInteger
import kotlin.reflect.KClass
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class AuthenticationViewModelControlTest {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterTest
    fun tearDown() {
        appScope.cancel()
    }

    @Test
    fun test_g_auth_vm_cancels_access_token_collector_and_releases_freeze_on_clear() =
        runBlocking {
            val activeCollectors = AtomicInteger(0)
            val collectorStarted = CompletableDeferred<Unit>()
            val collectorStopped = CompletableDeferred<Unit>()
            val tokenFlow = MutableStateFlow<String?>(null)
            val freezeController = RecordingAuthFreezeController()
            val repo =
                FakeAuthRepository(
                    accessTokenFlow =
                        tokenFlow
                            .onStart {
                                activeCollectors.incrementAndGet()
                                collectorStarted.complete(Unit)
                            }.onCompletion {
                                activeCollectors.decrementAndGet()
                                collectorStopped.complete(Unit)
                            },
                    onRegisterWebAuth = {
                        Result.success(WebAuthRegistration(authUrl = "https://auth.test", state = "state-1"))
                    },
                )
            val vm = createViewModel(repo, freezeController)
            val store = attachToStore(vm)

            val uiCollector = launch { vm.state.collect {} }
            withTimeout(5_000L) { collectorStarted.await() }
            assertEquals(1, activeCollectors.get())

            vm.onAction(AuthenticationAction.StartWebAuth)
            withTimeout(5_000L) {
                while (freezeController.activeCount.get() < 1) delay(10L)
            }
            assertTrue(freezeController.activeCount.get() == 1)

            // Clearing the ViewModelStore cancels viewModelScope (cancelling accessTokenFlow collection)
            // and invokes onCleared() to release the AuthFreeze lease.
            uiCollector.cancel()
            store.clear()

            withTimeout(5_000L) {
                collectorStopped.await()
                while (freezeController.activeCount.get() != 0) delay(10L)
            }
            assertEquals(0, activeCollectors.get())
            assertEquals(0, freezeController.activeCount.get())
            assertTrue(freezeController.releaseCalls.get() >= 1)
        }

    @Test
    fun test_g_auth_vm_single_flight_start_and_poll_release_freeze_on_success() {
        runBlocking {
            val startCalls = AtomicInteger(0)
            val startEntered = CompletableDeferred<Unit>()
            val releaseStart = CompletableDeferred<Unit>()
            val pollCalls = AtomicInteger(0)
            val pollEntered = CompletableDeferred<Unit>()
            val releasePoll = CompletableDeferred<Unit>()
            val freezeController = RecordingAuthFreezeController()
            val repo =
                FakeAuthRepository(
                    accessTokenFlow = MutableStateFlow(null),
                    onStartDeviceFlow = {
                        startCalls.incrementAndGet()
                        startEntered.complete(Unit)
                        releaseStart.await()
                        sampleDeviceStart()
                    },
                    onPollOnce = { _, path ->
                        pollCalls.incrementAndGet()
                        pollEntered.complete(Unit)
                        releasePoll.await()
                        PollOutcome(
                            result = DevicePollResult.Success(GithubDeviceTokenSuccess("gho_test", "bearer")),
                            path = path,
                        )
                    },
                )
            val vm = createViewModel(repo, freezeController)
            val store = attachToStore(vm)
            val stateCollector = launch { vm.state.collect {} }
            try {
                vm.onAction(AuthenticationAction.StartLogin)
                withTimeout(5_000L) { startEntered.await() }
                vm.onAction(AuthenticationAction.StartLogin)
                delay(30L)
                assertEquals(1, startCalls.get())
                assertEquals(1, freezeController.activeCount.get())

                releaseStart.complete(Unit)
                withTimeout(5_000L) { while (vm.state.value.loginState !is AuthLoginState.DevicePrompt) delay(10L) }

                vm.onAction(AuthenticationAction.PollNow)
                withTimeout(5_000L) { pollEntered.await() }
                vm.onAction(AuthenticationAction.PollNow)
                delay(30L)
                assertEquals(1, pollCalls.get())

                releasePoll.complete(Unit)
                withTimeout(5_000L) {
                    while (freezeController.activeCount.get() != 0 || vm.state.value.loginState !is AuthLoginState.LoggedIn) {
                        delay(10L)
                    }
                }
                assertEquals(0, freezeController.activeCount.get())
                assertIs<AuthLoginState.LoggedIn>(vm.state.value.loginState)
            } finally {
                stateCollector.cancel()
                store.clear()
            }
        }
    }

    @Test
    fun test_g_auth_vm_cancel_auth_releases_freeze_immediately() {
        runBlocking {
            val freezeController = RecordingAuthFreezeController()
            val vm = createViewModel(FakeAuthRepository(MutableStateFlow(null)), freezeController)
            val store = attachToStore(vm)
            val stateCollector = launch { vm.state.collect {} }
            try {
                vm.onAction(AuthenticationAction.StartWebAuth)
                withTimeout(5_000L) { while (freezeController.activeCount.get() < 1) delay(10L) }
                vm.onAction(AuthenticationAction.CancelAuth)
                withTimeout(5_000L) { while (freezeController.activeCount.get() != 0) delay(10L) }
                assertEquals(0, freezeController.activeCount.get())
                assertFalse(vm.state.value.isWebAuthInFlight)
            } finally {
                stateCollector.cancel()
                store.clear()
            }
        }
    }

    private fun <VM : ViewModel> attachToStore(vm: VM): ViewModelStore {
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

    private fun sampleDeviceStart(): DeviceFlowStart =
        DeviceFlowStart(
            start =
                GithubDeviceStart(
                    deviceCode = "dev-123",
                    userCode = "ABCD-EFGH",
                    verificationUri = "https://github.com/login/device",
                    expiresInSec = 600,
                    intervalSec = 60,
                ),
            path = AuthPath.Backend,
        )

    private fun createViewModel(
        repo: AuthenticationRepository,
        freezeController: AuthFreezeController,
    ): AuthenticationViewModel =
        AuthenticationViewModel(
            authenticationRepository = repo,
            browserHelper = NoOpBrowserHelper,
            clipboardHelper = NoOpClipboardHelper,
            scope = appScope,
            logger = NoOpLogger,
            savedStateHandle = SavedStateHandle(),
            authFreezeController = freezeController,
        )

    private class RecordingAuthFreezeController : AuthFreezeController {
        val activeCount = AtomicInteger(0)
        val releaseCalls = AtomicInteger(0)

        override suspend fun acquireAuthFreeze(): AuthFreezeHandle {
            activeCount.incrementAndGet()
            var active = true
            return object : AuthFreezeHandle {
                override val isActive: Boolean
                    get() = active

                override suspend fun release() {
                    if (active) {
                        active = false
                        activeCount.decrementAndGet()
                        releaseCalls.incrementAndGet()
                    }
                }
            }
        }
    }

    private class FakeAuthRepository(
        override val accessTokenFlow: Flow<String?>,
        private val onStartDeviceFlow: suspend () -> DeviceFlowStart = { error("unused") },
        private val onPollOnce: suspend (String, AuthPath) -> PollOutcome = { _, path ->
            PollOutcome(DevicePollResult.Pending, path)
        },
        private val onRegisterWebAuth: suspend () -> Result<WebAuthRegistration> = {
            Result.success(WebAuthRegistration(authUrl = "https://auth.test/go", state = "st"))
        },
    ) : AuthenticationRepository {
        override suspend fun startDeviceFlow(): DeviceFlowStart = onStartDeviceFlow()

        override suspend fun awaitDeviceToken(start: GithubDeviceStart): GithubDeviceTokenSuccess = error("unused")

        override suspend fun pollDeviceTokenOnce(
            deviceCode: String,
            path: AuthPath,
        ): PollOutcome = onPollOnce(deviceCode, path)

        override suspend fun signInWithPat(token: String): Result<Unit> = Result.success(Unit)

        override suspend fun registerWebAuth(): Result<WebAuthRegistration> = onRegisterWebAuth()

        override suspend fun exchangeWebAuthHandoff(handoffId: String): Result<String> = Result.success("tok")
    }

    private object NoOpBrowserHelper : BrowserHelper {
        override fun openUrl(
            url: String,
            onFailure: (error: String) -> Unit,
        ) = Unit
    }

    private object NoOpClipboardHelper : ClipboardHelper {
        override fun copy(
            label: String,
            text: String,
        ) = Unit

        override fun getText(): String? = null
    }

    private object NoOpLogger : KomiStoreLogger {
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
}

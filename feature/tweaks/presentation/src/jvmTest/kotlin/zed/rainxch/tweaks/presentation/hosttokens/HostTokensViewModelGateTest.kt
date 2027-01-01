package zed.rainxch.tweaks.presentation.hosttokens

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.CreationExtras
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.account.HostToken
import zed.rainxch.core.domain.model.account.SessionSnapshot
import zed.rainxch.core.domain.model.account.TokenValidation
import zed.rainxch.core.domain.model.account.UserProfile
import zed.rainxch.core.domain.network.LocalNetworkAccessGate
import zed.rainxch.core.domain.network.LocalNetworkAccessResult
import zed.rainxch.core.domain.repository.HostTokenRepository
import zed.rainxch.core.domain.repository.UserSessionRepository
import java.util.concurrent.atomic.AtomicInteger
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HostTokensViewModelGateTest {
    @Test
    fun validateExistingAbortsBeforeNetworkProbeWhenLanGateDenies() =
        runBlocking<Unit> {
            val host = "git.local"
            val validateCalls = AtomicInteger(0)
            val gatedHosts = mutableListOf<String>()
            val repo =
                FakeHostTokenRepo(
                    initial = listOf(HostToken(host = host, token = "tok_12345678", createdAtEpochMillis = 0L)),
                    validateCalls = validateCalls,
                )
            val store = ViewModelStore()
            val vm =
                createViewModel(
                    store = store,
                    repo = repo,
                    gate =
                        LocalNetworkAccessGate { target ->
                            gatedHosts += target
                            LocalNetworkAccessResult.Denied
                        },
                )
            try {
                vm.onAction(HostTokensAction.OnValidate(host))
                withTimeout(2_000L) {
                    while (vm.state.value.validationByHost[host] == null || host in vm.state.value.validatingHosts) {
                        delay(10L)
                    }
                }

                assertEquals(listOf(host), gatedHosts)
                assertEquals(0, validateCalls.get(), "repository.validate must not run when LAN access is denied")
                assertFalse(host in vm.state.value.validatingHosts, "validatingHosts must clear cleanly")
                assertTrue(
                    vm.state.value.validationByHost[host]
                        ?.errorMessage
                        ?.isNotBlank() == true,
                )
            } finally {
                store.clear()
            }
        }

    @Test
    fun validateExistingProceedsWhenLanGateGrants() =
        runBlocking {
            val host = "git.local"
            val validateCalls = AtomicInteger(0)
            val repo =
                FakeHostTokenRepo(
                    initial = listOf(HostToken(host = host, token = "tok_12345678", createdAtEpochMillis = 0L)),
                    validateCalls = validateCalls,
                )
            val store = ViewModelStore()
            val vm =
                createViewModel(
                    store = store,
                    repo = repo,
                    gate = LocalNetworkAccessGate { LocalNetworkAccessResult.Granted },
                )
            try {
                vm.onAction(HostTokensAction.OnValidate(host))
                withTimeout(2_000L) {
                    while (vm.state.value.validationByHost[host] == null || host in vm.state.value.validatingHosts) {
                        delay(10L)
                    }
                }

                assertEquals(1, validateCalls.get())
                assertTrue(
                    vm.state.value.validationByHost[host]
                        ?.isSuccess == true,
                )
                assertFalse(host in vm.state.value.validatingHosts)
            } finally {
                store.clear()
            }
        }

    private fun createViewModel(
        store: ViewModelStore,
        repo: HostTokenRepository,
        gate: LocalNetworkAccessGate,
    ): HostTokensViewModel {
        val factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(
                    modelClass: KClass<T>,
                    extras: CreationExtras,
                ): T = HostTokensViewModel(repo, FakeUserSessionRepo, NoOpLogger, gate) as T
            }
        return ViewModelProvider.create(store, factory)[HostTokensViewModel::class]
    }

    private class FakeHostTokenRepo(
        initial: List<HostToken>,
        private val validateCalls: AtomicInteger,
    ) : HostTokenRepository {
        private val tokens = MutableStateFlow(initial)

        override fun observeAll(): Flow<List<HostToken>> = tokens

        override suspend fun get(host: String): HostToken? = tokens.value.firstOrNull { it.host == host }

        override suspend fun set(
            host: String,
            token: String,
            displayName: String?,
        ) {
            tokens.value = tokens.value.filterNot { it.host == host } + HostToken(host, token, displayName, 0L)
        }

        override suspend fun delete(host: String) {
            tokens.value = tokens.value.filterNot { it.host == host }
        }

        override suspend fun validate(
            host: String,
            token: String,
        ): Result<TokenValidation> {
            validateCalls.incrementAndGet()
            return Result.success(TokenValidation(login = "alice", scopes = listOf("repo"), rateLimitRemaining = 100))
        }
    }

    private object FakeUserSessionRepo : UserSessionRepository {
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

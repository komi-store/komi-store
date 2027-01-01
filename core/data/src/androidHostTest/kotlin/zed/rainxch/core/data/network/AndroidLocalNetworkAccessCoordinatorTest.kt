package zed.rainxch.core.data.network

import android.os.Build
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.network.LocalNetworkAccessGate
import zed.rainxch.core.domain.network.LocalNetworkAccessResult
import zed.rainxch.core.domain.network.ProxyTestOutcome
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Suppress("MagicNumber")
class AndroidLocalNetworkAccessCoordinatorTest {
    @Test
    fun concurrentPassiveAndActiveRequestsShareSingleFlightDialog() =
        runBlocking {
            val granted = AtomicBoolean(false)
            val launches = AtomicInteger(0)
            val launched = CompletableDeferred<Unit>()
            val coordinator =
                AndroidLocalNetworkAccessCoordinator(
                    sdkInt = Build.VERSION_CODES.CINNAMON_BUN,
                    checkGranted = { granted.get() },
                    isLocalHost = { true },
                    mainDispatcher = Dispatchers.Unconfined,
                )
            val token =
                coordinator.attach(
                    launchPermission = {
                        launches.incrementAndGet()
                        val _ = launched.complete(Unit)
                    },
                    shouldShowRationale = { false },
                )

            val passive = async { coordinator.requestAccessIfNeeded() }
            withTimeout(2_000L) { launched.await() }
            val active = async { coordinator.ensureAccessForHost("http://[fe80::1]:3000/") }

            assertEquals(1, launches.get(), "concurrent callers must share one in-flight permission prompt")
            granted.set(true)
            coordinator.onPermissionResult(token = token, granted = true)

            assertEquals(LocalNetworkAccessResult.Granted, withTimeout(2_000L) { passive.await() })
            assertEquals(LocalNetworkAccessResult.Granted, withTimeout(2_000L) { active.await() })
        }

    @Test
    fun detachUnblocksSuspendedCallerEvenAfterNewActivityAttached() =
        runBlocking {
            val launched = CompletableDeferred<Unit>()
            val coordinator =
                AndroidLocalNetworkAccessCoordinator(
                    sdkInt = Build.VERSION_CODES.CINNAMON_BUN,
                    checkGranted = { false },
                    isLocalHost = { true },
                    mainDispatcher = Dispatchers.Unconfined,
                )
            val oldToken =
                coordinator.attach(
                    launchPermission = { val _ = launched.complete(Unit) },
                    shouldShowRationale = { true },
                )

            val waiting = async { coordinator.ensureAccessForHost("192.168.1.10") }
            withTimeout(2_000L) { launched.await() }

            val newLaunches = AtomicInteger(0)
            val newToken =
                coordinator.attach(
                    launchPermission = { newLaunches.incrementAndGet() },
                    shouldShowRationale = { false },
                )
            coordinator.detach(oldToken)

            assertEquals(LocalNetworkAccessResult.Denied, withTimeout(2_000L) { waiting.await() })

            val secondLaunched = CompletableDeferred<Unit>()
            val activeToken =
                coordinator.attach(
                    launchPermission = {
                        newLaunches.incrementAndGet()
                        val _ = secondLaunched.complete(Unit)
                    },
                    shouldShowRationale = { false },
                )
            val second = async { coordinator.ensureAccessForHost("10.0.0.5") }
            withTimeout(2_000L) { secondLaunched.await() }
            coordinator.onPermissionResult(token = activeToken, granted = false)
            assertEquals(LocalNetworkAccessResult.DeniedPermanently, withTimeout(2_000L) { second.await() })
            assertTrue(newLaunches.get() >= 1)
            coordinator.detach(newToken)
            coordinator.detach(activeToken)
        }

    @Test
    fun deniedDistinguishesFirstDenialFromPermanentDenialAndSkipsPublicHosts() =
        runBlocking {
            var rationale = true
            val launches = AtomicInteger(0)
            var currentToken: Any? = null
            val coordinator =
                AndroidLocalNetworkAccessCoordinator(
                    sdkInt = Build.VERSION_CODES.CINNAMON_BUN,
                    checkGranted = { false },
                    mainDispatcher = Dispatchers.Unconfined,
                )
            currentToken =
                coordinator.attach(
                    launchPermission = {
                        launches.incrementAndGet()
                        coordinator.onPermissionResult(token = requireNotNull(currentToken), granted = false)
                    },
                    shouldShowRationale = { rationale },
                )

            assertEquals(LocalNetworkAccessResult.Granted, coordinator.ensureAccessForHost("8.8.8.8"))
            assertEquals(0, launches.get(), "public IP must not prompt for LAN access")

            assertEquals(LocalNetworkAccessResult.Denied, coordinator.ensureAccessForHost("nas.local"))
            rationale = false
            assertEquals(LocalNetworkAccessResult.DeniedPermanently, coordinator.ensureAccessForHost("http://[fe80::1]:8443/"))
            assertEquals(2, launches.get())
            assertEquals("mirror.lan", LocalNetworkHostResolver.extractHost("https://mirror.lan:8443/{url}"))
            assertEquals("fe80::1", LocalNetworkHostResolver.extractHost("fe80::1"))
        }

    @Test
    fun proxyTesterGatesLocalProxyBeforeMakingNetworkCall() =
        runBlocking {
            val gatedHosts = mutableListOf<String>()
            val gate =
                LocalNetworkAccessGate { host ->
                    gatedHosts += host
                    LocalNetworkAccessResult.Denied
                }
            val tester = ProxyTesterImpl(localNetworkAccessGate = gate)

            val outcome = tester.test(ProxyConfig.Http(host = "192.168.1.20", port = 7890))

            assertEquals(ProxyTestOutcome.Failure.LocalNetworkDenied, outcome)
            assertEquals(listOf("192.168.1.20"), gatedHosts)
        }
}

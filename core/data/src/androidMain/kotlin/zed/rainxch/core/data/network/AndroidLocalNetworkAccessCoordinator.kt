package zed.rainxch.core.data.network

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import zed.rainxch.core.domain.network.LocalNetworkAccessGate
import zed.rainxch.core.domain.network.LocalNetworkAccessResult

// Single-flight coordinator shared by passive LAN host observers and active probes (forge token
// validation, proxy tests) so only one ACCESS_LOCAL_NETWORK system dialog is launched at a time
// and Activity teardown never leaves callers suspended indefinitely.
class AndroidLocalNetworkAccessCoordinator(
    private val sdkInt: Int = Build.VERSION.SDK_INT,
    private val checkGranted: () -> Boolean,
    private val isLocalHost: suspend (String) -> Boolean = { hostOrUrl ->
        LocalNetworkHostResolver.isLocalNetworkHost(hostOrUrl)
    },
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
) : LocalNetworkAccessGate {
    constructor(context: Context) : this(
        sdkInt = Build.VERSION.SDK_INT,
        checkGranted = {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN &&
                context.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) ==
                PackageManager.PERMISSION_GRANTED
        },
    )

    private class Binding(
        val launchPermission: () -> Unit,
        val shouldShowRationale: () -> Boolean,
    )

    private val lock = Any()
    private var activeBinding: Binding? = null
    private var inFlight: CompletableDeferred<LocalNetworkAccessResult>? = null
    private var inFlightOwner: Binding? = null

    fun attach(
        launchPermission: () -> Unit,
        shouldShowRationale: () -> Boolean,
    ): Any {
        val binding = Binding(launchPermission = launchPermission, shouldShowRationale = shouldShowRationale)
        synchronized(lock) {
            activeBinding = binding
        }
        return binding
    }

    fun detach(token: Any) {
        val orphaned: CompletableDeferred<LocalNetworkAccessResult>? =
            synchronized(lock) {
                if (activeBinding === token) {
                    activeBinding = null
                }
                if (inFlightOwner === token) {
                    val pending = inFlight
                    inFlight = null
                    inFlightOwner = null
                    pending
                } else {
                    null
                }
            }
        if (orphaned != null) {
            val resolved =
                if (checkGrantedSafe()) {
                    LocalNetworkAccessResult.Granted
                } else {
                    LocalNetworkAccessResult.Denied
                }
            val _ = orphaned.complete(resolved)
        }
    }

    fun onPermissionResult(
        token: Any,
        granted: Boolean,
    ) {
        val (pending, binding) =
            synchronized(lock) {
                if (inFlightOwner !== token) {
                    null to null
                } else {
                    val currentPending = inFlight
                    val owner = inFlightOwner
                    inFlight = null
                    inFlightOwner = null
                    currentPending to owner
                }
            }
        if (pending == null) return
        val result =
            if (granted || checkGrantedSafe()) {
                LocalNetworkAccessResult.Granted
            } else {
                val showRationale = runCatching { binding?.shouldShowRationale?.invoke() == true }.getOrDefault(true)
                if (showRationale) {
                    LocalNetworkAccessResult.Denied
                } else {
                    LocalNetworkAccessResult.DeniedPermanently
                }
            }
        val _ = pending.complete(result)
    }

    override suspend fun ensureAccessForHost(hostOrUrl: String): LocalNetworkAccessResult =
        if (sdkInt < Build.VERSION_CODES.CINNAMON_BUN || checkGrantedSafe() || !isLocalHost(hostOrUrl)) {
            LocalNetworkAccessResult.Granted
        } else {
            requestAccessIfNeeded()
        }

    suspend fun requestAccessIfNeeded(): LocalNetworkAccessResult =
        if (sdkInt < Build.VERSION_CODES.CINNAMON_BUN || checkGrantedSafe()) {
            LocalNetworkAccessResult.Granted
        } else {
            val (deferred, launchOwner) = acquireOrJoinInFlight()
            if (deferred == null) {
                LocalNetworkAccessResult.Denied
            } else {
                awaitInFlight(deferred, launchOwner)
            }
        }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun awaitInFlight(
        deferred: CompletableDeferred<LocalNetworkAccessResult>,
        launchOwner: Binding?,
    ): LocalNetworkAccessResult {
        if (launchOwner != null) {
            try {
                withContext(mainDispatcher) {
                    launchOwner.launchPermission()
                }
            } catch (e: CancellationException) {
                clearInFlightIfMatching(deferred, LocalNetworkAccessResult.Denied)
                throw e
            } catch (_: Throwable) {
                clearInFlightIfMatching(deferred, LocalNetworkAccessResult.Denied)
                return LocalNetworkAccessResult.Denied
            }
        }
        return deferred.await()
    }

    private fun acquireOrJoinInFlight(): Pair<CompletableDeferred<LocalNetworkAccessResult>?, Binding?> =
        synchronized(lock) {
            val existing = inFlight
            val binding = activeBinding
            when {
                existing != null -> {
                    existing to null
                }

                binding == null -> {
                    null to null
                }

                else -> {
                    val created = CompletableDeferred<LocalNetworkAccessResult>()
                    inFlight = created
                    inFlightOwner = binding
                    created to binding
                }
            }
        }

    private fun clearInFlightIfMatching(
        deferred: CompletableDeferred<LocalNetworkAccessResult>,
        fallback: LocalNetworkAccessResult,
    ) {
        synchronized(lock) {
            if (inFlight === deferred) {
                inFlight = null
                inFlightOwner = null
            }
        }
        val _ = deferred.complete(fallback)
    }

    private fun checkGrantedSafe(): Boolean = runCatching(checkGranted).getOrDefault(false)
}

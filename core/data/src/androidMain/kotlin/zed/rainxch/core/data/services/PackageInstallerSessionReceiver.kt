package zed.rainxch.core.data.services

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.koin.core.component.KoinComponent
import zed.rainxch.core.domain.system.DownloadOrchestrator
import zed.rainxch.core.domain.system.InstallFailureReason
import zed.rainxch.core.domain.system.SystemInstallReconciler
import zed.rainxch.core.domain.system.SystemInstallSerializer
import java.util.concurrent.ConcurrentHashMap

internal data class TrackedInstallSession(
    val sessionId: Int,
    val packageName: String?,
    val createdAtMs: Long,
    val initialCallback: CompletableDeferred<Intent>,
)

// Tracks live PackageInstaller.Session ids across confirmation prompt handoff and final result.
internal object PackageInstallerSessionRegistry {
    private val sessionsById = ConcurrentHashMap<Int, TrackedInstallSession>()
    private val abandonedIds: MutableSet<Int> = ConcurrentHashMap.newKeySet()

    fun register(
        sessionId: Int,
        packageName: String?,
        createdAtMs: Long = System.currentTimeMillis(),
    ): TrackedInstallSession {
        val session =
            TrackedInstallSession(
                sessionId = sessionId,
                packageName = packageName,
                createdAtMs = createdAtMs,
                initialCallback = CompletableDeferred(),
            )
        sessionsById[sessionId] = session
        return session
    }

    fun get(sessionId: Int): TrackedInstallSession? = sessionsById[sessionId]

    fun unregister(sessionId: Int): TrackedInstallSession? = sessionsById.remove(sessionId)

    // Android reports an abandoned session as cancelled, often once the next install has begun.
    fun abandon(
        packageInstaller: PackageInstaller,
        sessionId: Int,
    ) {
        val _ = sessionsById.remove(sessionId)
        abandonedIds += sessionId
        val _ = runCatching { packageInstaller.abandonSession(sessionId) }
    }

    fun isAbandoned(sessionId: Int): Boolean = sessionId in abandonedIds

    fun isTracked(sessionId: Int): Boolean = sessionsById.containsKey(sessionId)

    fun hasActiveSession(packageName: String): Boolean = sessionsById.values.any { it.packageName == packageName }

    fun activeSessionIds(): Set<Int> = sessionsById.keys.toSet()

    internal fun clearForTests() {
        sessionsById.clear()
        abandonedIds.clear()
    }
}

class PackageInstallerSessionReceiver :
    BroadcastReceiver(),
    KoinComponent {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Suppress("TooGenericExceptionCaught")
    override fun onReceive(
        context: Context?,
        intent: Intent?,
    ) {
        if (intent == null || !intent.hasExtra(PackageInstaller.EXTRA_STATUS)) return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        if (status != PackageInstaller.STATUS_SUCCESS && PackageInstallerSessionRegistry.isAbandoned(sessionId)) {
            Logger.d { "PackageInstallerSessionReceiver: ignoring status=$status of abandoned session=$sessionId" }
            return
        }
        val tracked = if (sessionId >= 0) PackageInstallerSessionRegistry.get(sessionId) else null
        val packageName =
            intent.getStringExtra(PackageInstaller.EXTRA_PACKAGE_NAME)?.takeIf { it.isNotBlank() }
                ?: tracked?.packageName
        val statusMessage = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)

        // Deliver the initial callback to the waiting AndroidInstaller coroutine.
        // For STATUS_PENDING_USER_ACTION we keep the session registered so the final
        // STATUS_SUCCESS / STATUS_FAILURE_* broadcast after user confirmation is handled below.
        val deliveredToInitialWaiter =
            tracked != null && !tracked.initialCallback.isCompleted && tracked.initialCallback.complete(Intent(intent))

        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Logger.d { "PackageInstallerSessionReceiver: pending user action for session=$sessionId pkg=$packageName" }
        } else {
            if (sessionId >= 0) {
                val _ = PackageInstallerSessionRegistry.unregister(sessionId)
            }
            if (!deliveredToInitialWaiter) {
                val pendingResult = goAsync()
                scope.launch {
                    try {
                        handleTerminalResultAfterPrompt(
                            status = status,
                            sessionId = sessionId,
                            packageName = packageName,
                            statusMessage = statusMessage,
                        )
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        Logger.e(t) {
                            "PackageInstallerSessionReceiver: failed handling terminal status=$status for $packageName"
                        }
                    } finally {
                        pendingResult.finish()
                    }
                }
            }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    internal suspend fun handleTerminalResultAfterPrompt(
        status: Int,
        sessionId: Int,
        packageName: String?,
        statusMessage: String?,
    ) {
        val serializer = runCatching { getKoin().getOrNull<SystemInstallSerializer>() }.getOrNull()
        val reconciler = runCatching { getKoin().getOrNull<SystemInstallReconciler>() }.getOrNull()
        val orchestrator = runCatching { getKoin().getOrNull<DownloadOrchestrator>() }.getOrNull()

        when (status) {
            PackageInstaller.STATUS_SUCCESS -> {
                Logger.i { "PackageInstallerSessionReceiver: session=$sessionId succeeded for $packageName" }
                packageName?.let { serializer?.markCompleted(it) }
                try {
                    val _ = reconciler?.reconcilePendingSystemInstalls()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Logger.w(t) { "PackageInstallerSessionReceiver: reconcile failed for $packageName" }
                }
            }

            PackageInstaller.STATUS_FAILURE_ABORTED -> {
                // User cancelled confirmation: keep the parked APK and pending state without error.
                Logger.i { "PackageInstallerSessionReceiver: session=$sessionId aborted by user for $packageName" }
                packageName?.let { pkg ->
                    serializer?.markCompleted(pkg)
                    orchestrator?.reportInstallCancelled(pkg)
                }
            }

            else -> {
                val reason = mapPackageInstallerFailureReason(status)
                Logger.w {
                    "PackageInstallerSessionReceiver: session=$sessionId failed (status=$status reason=$reason) " +
                        "for $packageName: $statusMessage"
                }
                packageName?.let { pkg ->
                    serializer?.markCompleted(pkg)
                    orchestrator?.reportInstallFailure(
                        packageName = pkg,
                        reason = reason,
                        detail = statusMessage?.takeIf { it.isNotBlank() },
                    )
                }
            }
        }
    }

    companion object {
        const val ACTION_SESSION_INSTALL_RESULT = "zed.rainxch.githubstore.SESSION_INSTALL_RESULT"

        internal fun mapPackageInstallerFailureReason(status: Int): InstallFailureReason =
            when (status) {
                PackageInstaller.STATUS_FAILURE_CONFLICT -> InstallFailureReason.CONFLICT
                PackageInstaller.STATUS_FAILURE_STORAGE -> InstallFailureReason.STORAGE
                PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> InstallFailureReason.INCOMPATIBLE
                PackageInstaller.STATUS_FAILURE_BLOCKED -> InstallFailureReason.BLOCKED
                PackageInstaller.STATUS_FAILURE_INVALID -> InstallFailureReason.INVALID
                else -> InstallFailureReason.UNKNOWN
            }
    }
}

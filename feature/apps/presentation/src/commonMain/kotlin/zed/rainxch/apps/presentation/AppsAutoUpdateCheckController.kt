package zed.rainxch.apps.presentation

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.installation.isNeverChecked
import zed.rainxch.core.domain.model.installation.isReallyInstalled
import zed.rainxch.core.domain.model.installation.isRecheckPending
import zed.rainxch.core.domain.repository.InstalledAppsRepository
import zed.rainxch.core.domain.repository.TweaksRepository
import zed.rainxch.core.domain.scheduling.TaskDemand
import zed.rainxch.core.domain.scheduling.UpdateTasks
import zed.rainxch.core.domain.use_cases.SyncInstalledAppsUseCase
import kotlin.time.Clock

// App-scope owner for the automatic update checks while the app is open.
//
// The first frame and every visit to the library ask for a check, one at a time; the actual work
// runs in appScope so leaving the library screen never cancels it. Cold-start sync is chained before
// the AppsUpdateCheckPolicy gate: update-check switch enabled, oldest tracked check older than
// the threshold, and no failure backoff active.
class AppsAutoUpdateCheckController(
    private val appScope: CoroutineScope,
    private val syncInstalledAppsUseCase: () -> SyncInstalledAppsUseCase,
    private val installedAppsRepository: () -> InstalledAppsRepository,
    private val tweaksRepository: TweaksRepository,
    private val updateTasks: () -> UpdateTasks,
    private val logger: KomiStoreLogger,
    private val nowMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    enum class Trigger {
        FirstFrame,
        LibraryEntered,
    }

    data class State(
        val isCheckingForUpdates: Boolean = false,
        val lastCheckedTimestamp: Long? = null,
    )

    private val runGate = Mutex()
    private var hasSynced = false
    private var cooldownState = AppsUpdateCheckPolicy.CooldownState()

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    fun onFirstFramePainted() {
        request(Trigger.FirstFrame)
    }

    fun onLibraryEntered() {
        request(Trigger.LibraryEntered)
    }

    private fun request(trigger: Trigger) {
        appScope.launch {
            runAutoCheckIfDue(trigger)
        }
    }

    // Returns true when a check actually ran (the gate passed). A trigger that comes while another
    // one is still running is dropped.
    suspend fun runAutoCheckIfDue(trigger: Trigger): Boolean {
        if (!runGate.tryLock()) return false
        return try {
            withContext(Dispatchers.IO) { runAutoCheckOnIo(trigger) }
        } finally {
            runGate.unlock()
        }
    }

    @Suppress("LongMethod", "ReturnCount", "TooGenericExceptionCaught")
    private suspend fun runAutoCheckOnIo(trigger: Trigger): Boolean {
        var checkStarted = false
        try {
            val isColdStart = !hasSynced
            if (isColdStart) syncInstalledApps()

            val updateCheckEnabled = tweaksRepository.getUpdateCheckEnabled().first()
            if (!updateCheckEnabled) {
                logger.debug("Skipping auto-check: update checks are disabled")
                return false
            }

            val apps = installedAppsRepository.invoke().getAllInstalledApps().first()
            // Rows without an answer have their own check below. One that never gets an answer must not check all at every start.
            val oldestTrackedCheckMs =
                apps.filter { it.updateCheckEnabled && it.lastCheckedAt > 0L }.minOfOrNull { it.lastCheckedAt } ?: 0L
            val now = nowMs()
            if (!AppsUpdateCheckPolicy.shouldAutoCheck(now, oldestTrackedCheckMs, cooldownState)) {
                logger.debug("Skipping auto-check: cooldown or failure backoff still active")
                return checkUnansweredApps(apps)
            }
            if (!isColdStart) syncInstalledApps()

            checkStarted = true
            _state.value = _state.value.copy(isCheckingForUpdates = true)
            val outcome =
                updateTasks
                    .invoke()
                    .checkAll(demand = TaskDemand.NormalProgress, userInitiated = false)
                    .await()
            val completedAt = nowMs()
            val settlement =
                AppsUpdateCheckPolicy.settleOutcome(
                    outcome = outcome,
                    completedAtMs = completedAt,
                    currentState = cooldownState,
                )
            cooldownState = settlement.cooldownState
            settlement.updatedLastCheckedTimestamp?.let { checkedAt ->
                _state.value =
                    _state.value.copy(
                        lastCheckedTimestamp = checkedAt,
                    )
            }
            logger.debug(
                "Auto update check finished ($trigger): ${outcome::class.simpleName}, " +
                    "checkedAt=${settlement.updatedLastCheckedTimestamp}",
            )
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error("Auto update check failed ($trigger): ${e.message}", e)
            return false
        } finally {
            if (checkStarted) {
                _state.value = _state.value.copy(isCheckingForUpdates = false)
            }
        }
    }

    // The cooldown is about apps that had their check. Someone who just picked an older release or linked an app
    // expects its update here.
    private suspend fun checkUnansweredApps(apps: List<InstalledApp>): Boolean {
        val checks =
            apps
                .filter { (it.isNeverChecked || it.isRecheckPending) && it.isReallyInstalled() }
                .map { updateTasks.invoke().checkWindow(it.packageName, demand = TaskDemand.NormalProgress) }
        checks.forEach { it.await() }
        return checks.isNotEmpty()
    }

    private suspend fun syncInstalledApps() {
        syncInstalledAppsUseCase()().onFailure { error ->
            logger.warn("Auto update check: installed-app sync failed; continuing with persisted rows: ${error.message}")
        }
        hasSynced = true
    }
}

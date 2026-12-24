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
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.repository.InstalledAppsRepository
import zed.rainxch.core.domain.repository.TweaksRepository
import zed.rainxch.core.domain.scheduling.TaskDemand
import zed.rainxch.core.domain.scheduling.UpdateTasks
import zed.rainxch.core.domain.use_cases.SyncInstalledAppsUseCase
import kotlin.time.Clock

/**
 * App-scope owner for the single automatic update check of a process lifetime.
 *
 * The first-frame or first-library-entry signal claims the one trigger; the actual work runs in
 * [appScope] so leaving the library screen never cancels it. Cold-start sync is chained before
 * the [AppsUpdateCheckPolicy] gate: update-check switch enabled, oldest tracked check older than
 * the threshold, and no failure backoff active.
 */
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

    private val triggerGate = Mutex()
    private var triggerClaimed = false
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
            runAutoCheckOnce(trigger)
        }
    }

    /**
     * Claims the process-lifetime trigger and runs at most one automatic check for it.
     * Returns true when a check actually ran (the gate passed).
     */
    suspend fun runAutoCheckOnce(trigger: Trigger): Boolean {
        val claimed =
            triggerGate.withLock {
                if (triggerClaimed) {
                    false
                } else {
                    triggerClaimed = true
                    true
                }
            }
        if (!claimed) return false
        logger.debug("Auto update check trigger claimed: $trigger")
        return runClaimedAutoCheck(trigger)
    }

    private suspend fun runClaimedAutoCheck(trigger: Trigger): Boolean =
        withContext(Dispatchers.IO) {
            runClaimedAutoCheckOnIo(trigger)
        }

    @Suppress("LongMethod", "ReturnCount", "TooGenericExceptionCaught")
    private suspend fun runClaimedAutoCheckOnIo(trigger: Trigger): Boolean {
        var checkStarted = false
        try {
            val syncResult = syncInstalledAppsUseCase()()
            syncResult.onFailure { error ->
                logger.warn("Auto update check: installed-app sync failed; continuing with persisted rows: ${error.message}")
            }

            val updateCheckEnabled = tweaksRepository.getUpdateCheckEnabled().first()
            if (!updateCheckEnabled) {
                logger.debug("Skipping auto-check: update checks are disabled")
                return false
            }

            val oldestTrackedCheckMs =
                installedAppsRepository
                    .invoke()
                    .getAllInstalledApps()
                    .first()
                    .filter { it.updateCheckEnabled }
                    .minOfOrNull { it.lastCheckedAt } ?: 0L
            val now = nowMs()
            if (!AppsUpdateCheckPolicy.shouldAutoCheck(now, oldestTrackedCheckMs, cooldownState)) {
                logger.debug("Skipping auto-check: cooldown or failure backoff still active")
                return false
            }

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
}

@file:Suppress("TooGenericExceptionCaught")

package zed.rainxch.core.data.services

import co.touchlab.kermit.Logger
import eu.anifantakis.lib.ksafe.KSafe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import zed.rainxch.core.data.data_source.TokenStore
import zed.rainxch.core.data.dto.GithubRepoNetworkModel
import zed.rainxch.core.data.local.db.dao.ExternalLinkDao
import zed.rainxch.core.data.mappers.toSummary
import zed.rainxch.core.data.network.BackgroundRequest
import zed.rainxch.core.data.network.GitHubClientProvider
import zed.rainxch.core.data.secure.safeGet
import zed.rainxch.core.data.secure.safePut
import zed.rainxch.core.domain.model.account.github.GithubRepoSummary
import zed.rainxch.core.domain.model.error.RateLimitException
import zed.rainxch.core.domain.model.installation.DeviceApp
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.system.SystemArchitecture
import zed.rainxch.core.domain.network.Downloader
import zed.rainxch.core.domain.repository.InstalledAppsRepository
import zed.rainxch.core.domain.repository.RateLimitRepository
import zed.rainxch.core.domain.system.ApkInspector
import zed.rainxch.core.domain.system.ExternalLinkState
import zed.rainxch.core.domain.system.InstalledRepoMatcher
import zed.rainxch.core.domain.system.Installer
import zed.rainxch.core.domain.system.PackageMonitor

private const val MAX_APPS_PER_RUN = 60
private const val MAX_REPOS_FIRST_QUERY = 3
private const val MAX_REPOS_FALLBACK_QUERY = 3
private const val ATTEMPT_RETRY_MS = 24L * 60L * 60L * 1000L

@Suppress("LongParameterList", "TooManyFunctions")
class InstalledAppRecognizer(
    packageMonitor: PackageMonitor,
    clientProvider: GitHubClientProvider,
    rateLimitRepository: RateLimitRepository,
    tokenStore: TokenStore,
    installer: Installer,
    downloader: Downloader,
    apkInspector: ApkInspector,
    installedAppsRepository: InstalledAppsRepository,
    private val externalLinkDao: ExternalLinkDao,
    private val ksafe: KSafe,
) : InstalledRepoMatcher {
    private val packageMonitor = packageMonitor
    private val installer = installer
    private val installedAppsRepository = installedAppsRepository
    private val rateLimitRepository = rateLimitRepository
    private val quota = InstalledAppQuotaTracker(rateLimitRepository, tokenStore)
    private val search = InstalledAppRepoSearch(clientProvider, quota)
    private val prober =
        InstalledAppRepoProber(
            clientProvider = clientProvider,
            quota = quota,
            downloader = downloader,
            apkInspector = apkInspector,
            installedAppsRepository = installedAppsRepository,
        )
    private val mutex = Mutex()
    private val matchScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val reactiveAttempted = mutableSetOf<String>()

    private sealed interface Outcome {
        data object Recognized : Outcome

        data object DefinitiveNoMatch : Outcome

        data object Transient : Outcome

        data object Stop : Outcome
    }

    suspend fun recognizeInstalledApps() {
        if (!packageMonitor.canEnumerateInstalledPackages()) return
        var selected: List<DeviceApp> = emptyList()
        var trackedCount = 0
        var now = 0L
        mutex.withLock {
            if (rateLimitRepository.isCurrentlyLimited()) return
            quota.syncFromRepository()
            now = nowMillis()
            val trackedApps = installedAppsRepository.getAllInstalledApps().first()
            trackedCount = trackedApps.size
            selected = selectCandidates(trackedApps, now)
        }
        Logger.i { "Installed app recognizer: ${selected.size} candidate app(s), $trackedCount tracked" }
        runBatch(selected, now)
    }

    private suspend fun selectCandidates(
        trackedApps: List<InstalledApp>,
        now: Long,
    ): List<DeviceApp> {
        val tracked = trackedApps.mapTo(mutableSetOf()) { it.packageName }
        val trustedFingerprints =
            trackedApps
                .mapNotNull {
                    it.signingFingerprint
                        ?.trim()
                        ?.lowercase()
                        ?.takeIf(String::isNotEmpty)
                }.toSet()
        val installedFingerprints =
            if (trustedFingerprints.isEmpty()) {
                emptyMap()
            } else {
                packageMonitor.getInstalledSigningFingerprints()
            }
        val installed =
            packageMonitor
                .getAllInstalledApps()
                .sortedWith(
                    compareBy<DeviceApp> {
                        candidatePriority(it, installedFingerprints[it.packageName], trustedFingerprints)
                    }.thenBy { it.appName.lowercase() },
                )
        val apps = mutableListOf<DeviceApp>()
        for (app in installed) {
            if (apps.size >= MAX_APPS_PER_RUN) break
            val eligible =
                app.packageName !in tracked &&
                    appLabelIsUseful(app) &&
                    decisionAllows(app.packageName, now) &&
                    shouldAttempt(app, now)
            if (eligible) apps.add(app)
        }
        return apps
    }

    override fun matchReposAsync(repos: List<GithubRepoSummary>) {
        if (repos.isEmpty() || !packageMonitor.canEnumerateInstalledPackages()) return
        matchScope.launch(BackgroundRequest()) {
            mutex.withLock {
                runReactiveMatching(repos)
            }
        }
    }

    @Suppress("CyclomaticComplexMethod", "LongMethod", "LoopWithTooManyJumpStatements")
    private suspend fun runReactiveMatching(repos: List<GithubRepoSummary>) {
        if (rateLimitRepository.isCurrentlyLimited()) return
        quota.syncFromRepository()
        val now = nowMillis()
        val tracked =
            installedAppsRepository
                .getAllInstalledApps()
                .first()
                .mapTo(mutableSetOf()) { it.packageName }
        val untracked =
            packageMonitor
                .getAllInstalledApps()
                .filter {
                    it.packageName !in tracked &&
                        appLabelIsUseful(it) &&
                        decisionAllows(it.packageName, now)
                }
        if (untracked.isEmpty()) return
        val deviceArch = installer.detectSystemArchitecture()
        repoLoop@ for (repo in repos) {
            val candidates = untracked.filter { labelMatchesRepo(it.appName, repo) }
            for (app in candidates) {
                if (rateLimitRepository.isCurrentlyLimited()) break@repoLoop
                val key = "${repo.id}:${app.packageName}"
                if (!reactiveAttempted.add(key)) continue
                val outcome = reactiveProbe(app, repo, deviceArch, now, key)
                when (outcome) {
                    Outcome.Recognized -> {
                        Logger.i {
                            "Installed app recognizer linked ${app.packageName} (${app.appName}) from ${repo.fullName}"
                        }
                    }

                    Outcome.DefinitiveNoMatch -> {
                        markAttempt(app, now)
                    }

                    Outcome.Transient -> {
                        reactiveAttempted.remove(key)
                        break@repoLoop
                    }

                    Outcome.Stop -> {
                        break@repoLoop
                    }
                }
            }
        }
    }

    private suspend fun reactiveProbe(
        app: DeviceApp,
        repo: GithubRepoSummary,
        deviceArch: SystemArchitecture,
        now: Long,
        key: String,
    ): Outcome =
        try {
            recognizeWithRepo(app, repo, deviceArch, now)
        } catch (e: CancellationException) {
            reactiveAttempted.remove(key)
            throw e
        } catch (_: CoreBudgetExhausted) {
            reactiveAttempted.remove(key)
            Logger.i { "Installed app recognizer paused: core API quota reserve reached" }
            Outcome.Stop
        } catch (e: RateLimitException) {
            reactiveAttempted.remove(key)
            Logger.w { "Installed app recognizer stopped on rate limit: ${e.message}" }
            Outcome.Stop
        } catch (t: Throwable) {
            reactiveAttempted.remove(key)
            Logger.w(t) { "Installed app recognition failed for ${app.packageName}: ${t.message}" }
            Outcome.Transient
        }

    @Suppress("ReturnCount")
    private suspend fun recognizeWithRepo(
        app: DeviceApp,
        repo: GithubRepoSummary,
        deviceArch: SystemArchitecture,
        now: Long,
    ): Outcome {
        if (installedAppsRepository.getAppByPackage(app.packageName) != null) return Outcome.DefinitiveNoMatch
        val target = buildTarget(app, deviceArch) ?: return Outcome.DefinitiveNoMatch
        return when (prober.tryRepo(target, repo, now)) {
            RepoOutcome.Matched -> Outcome.Recognized
            RepoOutcome.NotMatching -> Outcome.DefinitiveNoMatch
            RepoOutcome.Transient -> Outcome.Transient
        }
    }

    suspend fun recognizePackage(packageName: String) {
        if (!packageMonitor.canEnumerateInstalledPackages()) return
        val selected = mutex.withLock { selectPackage(packageName) } ?: return
        runBatch(listOf(selected.first), selected.second)
    }

    @Suppress("ReturnCount")
    private suspend fun selectPackage(packageName: String): Pair<DeviceApp, Long>? {
        if (rateLimitRepository.isCurrentlyLimited()) return null
        quota.syncFromRepository()
        if (installedAppsRepository.getAppByPackage(packageName) != null) return null
        val now = nowMillis()
        if (!decisionAllows(packageName, now)) return null
        val app =
            packageMonitor
                .getAllInstalledApps()
                .firstOrNull { it.packageName == packageName }
                ?: return null
        return if (appLabelIsUseful(app) && shouldAttempt(app, now)) app to now else null
    }

    @Suppress("LongMethod")
    private suspend fun runBatch(
        apps: List<DeviceApp>,
        now: Long,
    ) {
        for (app in apps) {
            var outcome: Outcome? = null
            var pause = false
            mutex.withLock {
                if (rateLimitRepository.isCurrentlyLimited()) {
                    pause = true
                    return@withLock
                }
                outcome = recognizeSafely(app, now, onPause = { pause = true })
                if (outcome == Outcome.DefinitiveNoMatch) {
                    Logger.d { "Installed app recognizer no match for ${app.packageName} (${app.appName})" }
                    markAttempt(app, now)
                }
            }
            when (outcome) {
                Outcome.Recognized -> {
                    Logger.i { "Installed app recognizer linked ${app.packageName} (${app.appName})" }
                }

                Outcome.DefinitiveNoMatch, Outcome.Transient, Outcome.Stop, null -> {
                }
            }
            if (pause || outcome == Outcome.Transient) break
        }
    }

    private suspend fun recognizeSafely(
        app: DeviceApp,
        now: Long,
        onPause: () -> Unit,
    ): Outcome? =
        try {
            recognizeOne(app, now)
        } catch (e: CancellationException) {
            throw e
        } catch (_: CoreBudgetExhausted) {
            Logger.i { "Installed app recognizer paused: core API quota reserve reached" }
            onPause()
            null
        } catch (e: RateLimitException) {
            Logger.w { "Installed app recognizer stopped on rate limit: ${e.message}" }
            onPause()
            null
        } catch (t: Throwable) {
            Logger.w(t) { "Installed app recognition failed for ${app.packageName}: ${t.message}" }
            Outcome.Transient
        }

    @Suppress("CyclomaticComplexMethod", "LongMethod", "LoopWithTooManyJumpStatements", "ReturnCount")
    private suspend fun recognizeOne(
        app: DeviceApp,
        now: Long,
    ): Outcome {
        if (installedAppsRepository.getAppByPackage(app.packageName) != null) return Outcome.DefinitiveNoMatch
        val target = buildTarget(app) ?: return Outcome.DefinitiveNoMatch
        val queries = buildQueries(app.appName)
        if (queries.isEmpty()) return Outcome.DefinitiveNoMatch
        val triedRepos = mutableSetOf<String>()
        for ((queryIndex, query) in queries.withIndex()) {
            val repos = searchForQuery(app, query) ?: return Outcome.Transient
            val maxForQuery = if (queryIndex == 0) MAX_REPOS_FIRST_QUERY else MAX_REPOS_FALLBACK_QUERY
            val ranked = rankCandidates(app.appName, repos, allowUntexted = queryIndex == 0)
            val outcome = probeRankedTargets(target, ranked, maxForQuery, triedRepos, now)
            if (outcome != null) return outcome
            if (isRecognized(app.packageName)) return Outcome.Recognized
        }
        return Outcome.DefinitiveNoMatch
    }

    private suspend fun searchForQuery(
        app: DeviceApp,
        query: String,
    ): List<GithubRepoNetworkModel>? =
        try {
            search.searchRepos(query)
        } catch (e: RateLimitException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Logger.w(t) { "Installed app recognizer search failed for '${app.packageName}' query '$query'" }
            null
        }

    @Suppress("CyclomaticComplexMethod", "LoopWithTooManyJumpStatements", "ReturnCount", "ThrowsCount")
    private suspend fun probeRankedTargets(
        target: RecognitionTarget,
        ranked: List<GithubRepoNetworkModel>,
        maxForQuery: Int,
        triedRepos: MutableSet<String>,
        now: Long,
    ): Outcome? {
        var triedThisQuery = 0
        for (repo in ranked) {
            if (triedThisQuery >= maxForQuery) break
            val summary = repo.toSummary()
            val fullName = "${summary.owner.login}/${summary.name}"
            if (!triedRepos.add(fullName)) continue
            triedThisQuery++
            val outcome = probeRepo(target, summary, fullName, now)
            when (outcome) {
                RepoOutcome.Matched -> return Outcome.Recognized
                RepoOutcome.Transient -> return Outcome.Transient
                RepoOutcome.NotMatching -> Unit
            }
        }
        return null
    }

    private suspend fun probeRepo(
        target: RecognitionTarget,
        summary: GithubRepoSummary,
        fullName: String,
        now: Long,
    ): RepoOutcome =
        try {
            prober.tryRepo(target, summary, now)
        } catch (e: CancellationException) {
            throw e
        } catch (e: CoreBudgetExhausted) {
            throw e
        } catch (e: RateLimitException) {
            throw e
        } catch (t: Throwable) {
            Logger.w(t) { "Installed app recognizer repo probe failed for $fullName: ${t.message}" }
            RepoOutcome.Transient
        }

    private suspend fun buildTarget(
        app: DeviceApp,
        deviceArch: SystemArchitecture = installer.detectSystemArchitecture(),
    ): RecognitionTarget? {
        val moduleInfo =
            try {
                packageMonitor.getInstalledPackageInfo(app.packageName)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            } ?: return null
        val fingerprint =
            moduleInfo.signingFingerprint?.takeIf { it.isNotBlank() }
                ?: app.signingFingerprint?.takeIf { it.isNotBlank() }
        return fingerprint?.let { RecognitionTarget(app, moduleInfo, it, deviceArch) }
    }

    private suspend fun isRecognized(packageName: String): Boolean = installedAppsRepository.getAppByPackage(packageName) != null

    private suspend fun decisionAllows(
        packageName: String,
        now: Long,
    ): Boolean {
        val row =
            try {
                externalLinkDao.get(packageName)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            } ?: return true
        return when (row.state) {
            ExternalLinkState.NEVER_ASK.name -> false
            ExternalLinkState.SKIPPED.name -> row.skipExpiresAt != null && row.skipExpiresAt <= now
            else -> true
        }
    }

    private suspend fun shouldAttempt(
        app: DeviceApp,
        now: Long,
    ): Boolean {
        val stored =
            try {
                ksafe.safeGet<String?>(attemptKey(app.packageName), null)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            }
        val parts = stored?.split(':').orEmpty()
        val storedVersion = parts.getOrNull(0)?.toLongOrNull()
        val attemptedAt = parts.getOrNull(1)?.toLongOrNull()
        return if (storedVersion != null && attemptedAt != null && storedVersion == app.versionCode) {
            now - attemptedAt >= ATTEMPT_RETRY_MS
        } else {
            true
        }
    }

    private suspend fun markAttempt(
        app: DeviceApp,
        now: Long,
    ) {
        try {
            ksafe.safePut(attemptKey(app.packageName), "${app.versionCode}:$now")
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
        }
    }

    private fun attemptKey(packageName: String): String = "installed_recognizer_attempt_v2_$packageName"
}

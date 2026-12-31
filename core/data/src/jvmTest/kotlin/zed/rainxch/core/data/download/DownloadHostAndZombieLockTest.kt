package zed.rainxch.core.data.download

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.data.scheduling.RecordingDiagnosticReporter
import zed.rainxch.core.data.services.DefaultDownloadOrchestrator
import zed.rainxch.core.data.services.DesktopShutdownFlushRegistry
import zed.rainxch.core.data.services.FakeTokenStore
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.model.installation.DownloadProgress
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.network.AssetIdentity
import zed.rainxch.core.domain.network.Downloader
import zed.rainxch.core.domain.repository.InstalledAppsRepository
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.SchedulingFallbackEvent
import zed.rainxch.core.domain.system.DownloadSpec
import zed.rainxch.core.domain.system.DownloadStage
import zed.rainxch.core.domain.system.InstallOutcome
import zed.rainxch.core.domain.system.InstallPolicy
import zed.rainxch.core.domain.system.Installer
import zed.rainxch.core.domain.system.MultiSourceDownloader
import zed.rainxch.core.domain.system.PendingInstallNotice
import zed.rainxch.core.domain.system.PendingInstallNotifier
import zed.rainxch.core.domain.system.SystemInstallSerializer
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class DownloadHostAndZombieLockTest {
    @Test
    fun zombieFileKeyLockRechecksL1AndL2ThenReportsWarnAndFails() =
        runBlocking {
            val reporter = RecordingDiagnosticReporter()
            val rechecks = CopyOnWriteArrayList<Int>()
            val lock = DownloadFileKeyLock(reporter, l1TimeoutMs = 20L, l2TimeoutMs = 40L, onStageRecheck = { rechecks.add(it) })
            val holderEntered = CompletableDeferred<Unit>()
            val releaseHolder = CompletableDeferred<Unit>()
            val holderJob =
                launch {
                    lock.withFileKeyLock("same.apk", operationId = "holder") {
                        holderEntered.complete(Unit)
                        releaseHolder.await()
                    }
                }

            holderEntered.await()
            val error = assertFailsWith<DownloadFailureException> { lock.withFileKeyLock<Unit>("same.apk") { error("file key is stuck") } }
            releaseHolder.complete(Unit)
            holderJob.join()

            assertEquals(FailureCode.ResourceStuck, error.failureCode)
            assertEquals(listOf(DownloadFileKeyLock.STAGE_L1, DownloadFileKeyLock.STAGE_L2), rechecks)
            val warn =
                reporter.events
                    .filterIsInstance<SchedulingFallbackEvent>()
                    .single { it.fallbackKind == DownloadFileKeyLock.FALLBACK_FILE_KEY_STUCK }
            assertEquals(DiagnosticSeverity.WARN, warn.severity)
        }

    @Test
    fun aDownloadWaitsForAnotherOneThatWritesTheSameFile() =
        runBlocking {
            val dir = Files.createTempDirectory("komi-dl-same-name").toFile()
            try {
                val lock = DownloadFileKeyLock(l1TimeoutMs = 20L, l2TimeoutMs = 40L)
                val gateway = RecordingGateway()
                val executor = DownloadGatewayExecutor(gateway = gateway, fileKeyLock = lock, digestVerifier = PassDigestVerifier)
                val holderEntered = CompletableDeferred<Unit>()
                val releaseHolder = CompletableDeferred<Unit>()
                val holderJob =
                    launch {
                        lock.withFileKeyLock("${dir.absolutePath}|same.apk", operationId = "holder") {
                            holderEntered.complete(Unit)
                            releaseHolder.await()
                        }
                    }
                holderEntered.await()

                val queued = Channel<DownloadProgress>(Channel.UNLIMITED)

                fun CoroutineScope.launchDownload(id: String) =
                    launch {
                        executor.executeDownload(
                            request =
                                DownloadTransferRequest(
                                    downloadId = id,
                                    initialUrl = "https://objects.githubusercontent.com/same.apk",
                                    safeName = "same.apk",
                                    targetDir = dir,
                                    bypassMirror = true,
                                    identity = null,
                                    onQueued = { queued.trySend(it) },
                                ),
                            isCancelled = { false },
                            registerCall = {},
                            callFactory = { FakeHttpCall(FakeHttpResponse(200, 4L, bodyBytes = "data".toByteArray())) },
                            emit = {},
                        )
                    }

                val cancelled = launchDownload("dl-cancelled")
                assertTrue(withTimeout(5_000L) { queued.receive() }.isQueued)
                cancelled.cancel()
                withTimeout(5_000L) { cancelled.join() }

                val waiting = launchDownload("dl-waiting")
                assertTrue(withTimeout(5_000L) { queued.receive() }.isQueued)
                delay(150L)
                assertTrue(waiting.isActive, "waiting for the file must outlast the zombie limit")
                assertTrue(gateway.admitted.isEmpty(), "File-key lock must run before requesting any gateway lease")

                releaseHolder.complete(Unit)
                holderJob.join()
                withTimeout(5_000L) { waiting.join() }
                assertTrue(File(dir, "same.apk").exists())
            } finally {
                dir.deleteRecursively()
            }
        }

    @Test
    fun orchestratorBoundsConcurrencyToThreeAndHandlesExternalHandoffWithoutSystemInstall() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val activeCount = AtomicInteger(0)
                val maxObserved = AtomicInteger(0)
                val releaseGate = CompletableDeferred<Unit>()
                val threeStarted = CompletableDeferred<Unit>()
                val installCalls = AtomicInteger(0)

                val downloader =
                    object : Downloader by stubProxy(Downloader::class.java) {
                        override suspend fun getDownloadedFilePath(fileName: String): String = "/tmp/$fileName"

                        override suspend fun reclaimOrphanedPartials(claimedNames: Set<String>): Int = 0
                    }
                val multiSource =
                    object : MultiSourceDownloader {
                        override fun download(
                            githubUrl: String,
                            suggestedFileName: String?,
                            identity: AssetIdentity?,
                        ): Flow<DownloadProgress> =
                            flow {
                                val current = activeCount.incrementAndGet()
                                maxObserved.accumulateAndGet(current, ::maxOf)
                                if (current >= 3) threeStarted.complete(Unit)
                                try {
                                    releaseGate.await()
                                    emit(DownloadProgress(100L, 100L, 100))
                                } finally {
                                    activeCount.decrementAndGet()
                                }
                            }
                    }
                val installer =
                    object : Installer by stubProxy(Installer::class.java) {
                        override suspend fun install(
                            filePath: String,
                            extOrMime: String,
                            allowUserActionPrompt: Boolean,
                        ): InstallOutcome {
                            installCalls.incrementAndGet()
                            return InstallOutcome.COMPLETED
                        }
                    }
                val orchestrator =
                    DefaultDownloadOrchestrator(
                        downloader = downloader,
                        multiSourceDownloader = multiSource,
                        assetSourceRefetcher =
                            object : AssetSourceRefetcher {
                                override suspend fun refetch(spec: DownloadSpec): DownloadSpec? = null
                            },
                        digestVerifier = PassDigestVerifier,
                        installer = installer,
                        installedAppsRepository = NoOpInstalledAppsRepo,
                        pendingInstallNotifier = NoOpPendingNotifier,
                        appScope = scope,
                        systemInstallSerializer = NoOpInstallSerializer,
                        tokenStore = FakeTokenStore(),
                    )

                repeat(5) { idx ->
                    orchestrator.enqueue(sampleSpec("pkg.$idx", InstallPolicy.ExternalHandoff))
                }
                withTimeout(3_000L) { threeStarted.await() }
                delay(50L)
                assertEquals(3, maxObserved.get(), "Orchestrator Semaphore must cap concurrent downloads at 3")

                // Downgrade parks an ExternalHandoff when the user leaves the screen instead of losing it.
                orchestrator.downgradeToDeferred("pkg.0")
                assertEquals(InstallPolicy.DeferUntilUserAction, orchestrator.downloads.value["pkg.0"]?.installPolicy)

                releaseGate.complete(Unit)
                withTimeout(5_000L) {
                    orchestrator.downloads.first { map ->
                        map.size == 5 && map.values.all { it.stage == DownloadStage.AwaitingInstall }
                    }
                }
                assertEquals(0, installCalls.get(), "ExternalHandoff must park at AwaitingInstall without invoking system install")
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun desktopShutdownFlushRegistryFlushesWithinTimeoutAndPersistsPartMetaOffset() =
        runBlocking {
            val dir = Files.createTempDirectory("komi-dl-shutdown").toFile()
            try {
                val metaFile = File(dir, PartialNaming.meta("desktop.dmg"))
                val identity =
                    PartialIdentity(
                        assetId = 77L,
                        digest = "sha256:ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                        size = 10_000L,
                    )
                val registry = DesktopShutdownFlushRegistry(registerRuntimeHook = false)

                registry.onStreamOpened("fast-stream") {
                    DownloadTransferSupport.writeIdentity(metaFile, identity.copy(offset = 4_096L))
                }
                registry.onStreamOpened("hung-stream") {
                    Thread.sleep(2_000L)
                }

                val startNs = System.nanoTime()
                val flushed = registry.flushAllForShutdown(timeoutMs = 150L)
                val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L

                assertEquals(1, flushed, "Fast stream must flush while hung stream times out safely")
                assertTrue(elapsedMs < 1_000L, "Shutdown flush must obey bounded timeout; elapsed=${elapsedMs}ms")
                val persisted = DownloadTransferSupport.readIdentity(metaFile)
                assertNotNull(persisted)
                assertEquals(4_096L, persisted.offset)
            } finally {
                dir.deleteRecursively()
            }
        }

    private fun sampleSpec(
        pkg: String,
        policy: InstallPolicy,
    ): DownloadSpec =
        DownloadSpec(
            packageName = pkg,
            repoOwner = "acme",
            repoName = pkg,
            asset =
                GithubAsset(
                    id = 1L,
                    name = "$pkg.apk",
                    contentType = "application/vnd.android.package-archive",
                    size = 100L,
                    downloadUrl = "https://github.com/acme/$pkg/releases/download/v1/$pkg.apk",
                    digest = null,
                ),
            displayAppName = pkg,
            installPolicy = policy,
            releaseTag = "v1.0.0",
        )
}

private object NoOpPendingNotifier : PendingInstallNotifier {
    override fun notifyPending(notice: PendingInstallNotice) = Unit

    override fun clearPending(packageName: String) = Unit
}

private object NoOpInstallSerializer : SystemInstallSerializer {
    override suspend fun awaitFreeAndMarkPending(
        packageName: String,
        timeoutMs: Long,
    ) = Unit

    override fun markCompleted(packageName: String) = Unit

    override fun onAppResumed() = Unit
}

private object NoOpInstalledAppsRepo : InstalledAppsRepository by stubProxy(InstalledAppsRepository::class.java) {
    override suspend fun getAppByPackage(packageName: String): InstalledApp? = null

    override suspend fun updatePendingStatus(
        packageName: String,
        isPending: Boolean,
    ) = Unit

    override fun getAllInstalledApps(): Flow<List<InstalledApp>> = flowOf(emptyList())
}

internal fun <T : Any> stubProxy(clazz: Class<T>): T =
    clazz.cast(
        Proxy.newProxyInstance(clazz.classLoader, arrayOf<Class<*>>(clazz)) { proxy, method, args ->
            when (method.name) {
                "toString" -> "stub-${clazz.simpleName}"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                else -> null
            }
        },
    )

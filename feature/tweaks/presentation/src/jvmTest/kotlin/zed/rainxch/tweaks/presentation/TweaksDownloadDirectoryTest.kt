package zed.rainxch.tweaks.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.CreationExtras
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.domain.diagnostics.DiagnosticSessionController
import zed.rainxch.core.domain.helpers.ShareManager
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.network.DownloadArchiveExporter
import zed.rainxch.core.domain.network.DownloadDirectoryStatus
import zed.rainxch.core.domain.network.DownloadTargetResolver
import zed.rainxch.core.domain.network.DownloadTargetSnapshot
import zed.rainxch.core.domain.network.LocalNetworkAccessGate
import zed.rainxch.core.domain.network.ProxyTester
import zed.rainxch.core.domain.network.TargetDirectoryStatus
import zed.rainxch.core.domain.network.TranslationModelCatalog
import zed.rainxch.core.domain.repository.CacheRepository
import zed.rainxch.core.domain.repository.ExternalInstallerRepository
import zed.rainxch.core.domain.repository.ProxyRepository
import zed.rainxch.core.domain.repository.SeenReposRepository
import zed.rainxch.core.domain.repository.TweaksRepository
import zed.rainxch.core.domain.scheduling.UpdateTasks
import zed.rainxch.core.domain.system.AggressiveOemDetector
import zed.rainxch.core.domain.system.AppVersionInfo
import zed.rainxch.core.domain.system.FileLocationsProvider
import zed.rainxch.core.domain.system.InstallerStatusProvider
import zed.rainxch.core.domain.system.UpdateScheduleManager
import java.io.File
import java.io.IOException
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TweaksDownloadDirectoryTest {
    @Test
    fun firstTimeCustomSubdirectoryIsCreatedBeforePersisting() =
        runBlocking {
            val root = Files.createTempDirectory("komi-tweaks-dir").toFile()
            val custom = File(root, "custom-downloads")
            try {
                val saved = mutableListOf<String>()
                val tweaks =
                    Proxy.newProxyInstance(
                        TweaksRepository::class.java.classLoader,
                        arrayOf(TweaksRepository::class.java),
                    ) { _, method, args ->
                        when (method.name) {
                            "setCustomDownloadDirectory" -> {
                                saved += args[0] as String
                                Unit
                            }

                            else -> {
                                null
                            }
                        }
                    } as TweaksRepository
                val resolver =
                    object : DownloadTargetResolver {
                        override suspend fun resolveForNewDownload(): DownloadTargetSnapshot =
                            DownloadTargetSnapshot(directoryPath = custom.absolutePath, isCustomDirectory = true)

                        override suspend fun verifyWritable(snapshot: DownloadTargetSnapshot): TargetDirectoryStatus =
                            TargetDirectoryStatus.Ready

                        override fun observeDownloadDirectoryStatus(): Flow<DownloadDirectoryStatus> =
                            flowOf(
                                DownloadDirectoryStatus(
                                    configuredDirectory = custom.absolutePath,
                                    effectiveDirectory = custom.absolutePath,
                                    isCustomDirectory = true,
                                ),
                            )
                    }
                val viewModel = createViewModel(tweaks = tweaks, resolver = resolver)
                val store = attachToStore(viewModel)
                try {
                    viewModel.onAction(TweaksAction.OnDownloadDirectoryPicked(custom.absolutePath))
                    withTimeout(5_000L) {
                        while (saved.isEmpty()) delay(10L)
                    }
                    assertTrue(custom.isDirectory, "the selected custom subdirectory must be created first")
                    assertEquals(listOf(custom.absolutePath), saved)
                } finally {
                    store.clear()
                }
            } finally {
                root.deleteRecursively()
            }
        }

    @Test
    fun exitingInternalFallbackPersistsFalseAndRefreshesTheResolver() =
        runBlocking {
            val root = Files.createTempDirectory("komi-tweaks-fallback").toFile()
            try {
                val fallbackWrites = mutableListOf<Boolean>()
                var resolverResolves = 0
                var internalFallbackActive = true
                val tweaks =
                    Proxy.newProxyInstance(
                        TweaksRepository::class.java.classLoader,
                        arrayOf(TweaksRepository::class.java),
                    ) { _, method, args ->
                        when (method.name) {
                            "setInternalDownloadFallbackActive" -> {
                                fallbackWrites += args[0] as Boolean
                                internalFallbackActive = args[0] as Boolean
                                Unit
                            }

                            else -> {
                                null
                            }
                        }
                    } as TweaksRepository
                val states =
                    kotlinx.coroutines.flow.MutableStateFlow(
                        DownloadDirectoryStatus(
                            effectiveDirectory = root.absolutePath,
                            isInternalFallbackActive = true,
                        ),
                    )
                val resolver =
                    object : DownloadTargetResolver {
                        override suspend fun resolveForNewDownload(): DownloadTargetSnapshot {
                            resolverResolves += 1
                            states.value =
                                states.value.copy(isInternalFallbackActive = internalFallbackActive)
                            return DownloadTargetSnapshot(directoryPath = root.absolutePath)
                        }

                        override suspend fun verifyWritable(snapshot: DownloadTargetSnapshot): TargetDirectoryStatus =
                            TargetDirectoryStatus.Ready

                        override fun observeDownloadDirectoryStatus(): Flow<DownloadDirectoryStatus> = states
                    }
                val viewModel = createViewModel(tweaks = tweaks, resolver = resolver)
                val store = attachToStore(viewModel)
                try {
                    viewModel.onAction(TweaksAction.OnExitInternalDownloadFallback)
                    withTimeout(5_000L) {
                        while (fallbackWrites.isEmpty() || resolverResolves < 1) delay(10L)
                    }
                    assertEquals(listOf(false), fallbackWrites)
                    assertTrue(resolverResolves >= 1)
                } finally {
                    store.clear()
                }
            } finally {
                root.deleteRecursively()
            }
        }

    @Test
    fun eachFolderResetClearsOnlyItsOwnSetting() =
        runBlocking {
            val calls = CopyOnWriteArrayList<String>()
            val tweaks =
                Proxy.newProxyInstance(
                    TweaksRepository::class.java.classLoader,
                    arrayOf(TweaksRepository::class.java),
                ) { _, method, args ->
                    when (method.name) {
                        "setDownloadDirectory" -> {
                            calls += "archives=${args[0]}"
                            Unit
                        }

                        "setCustomDownloadDirectory", "resetDownloadDirectoryToDefault" -> {
                            calls += "downloads"
                            Unit
                        }

                        else -> {
                            null
                        }
                    }
                } as TweaksRepository
            val resolver =
                object : DownloadTargetResolver {
                    override suspend fun resolveForNewDownload(): DownloadTargetSnapshot = DownloadTargetSnapshot(directoryPath = "default")

                    override suspend fun verifyWritable(snapshot: DownloadTargetSnapshot): TargetDirectoryStatus =
                        TargetDirectoryStatus.Ready

                    override fun observeDownloadDirectoryStatus(): Flow<DownloadDirectoryStatus> = flowOf(DownloadDirectoryStatus())
                }
            val viewModel = createViewModel(tweaks = tweaks, resolver = resolver)
            val store = attachToStore(viewModel)
            try {
                viewModel.onAction(TweaksAction.OnResetArchiveDirectory)
                withTimeout(5_000L) {
                    while (calls.isEmpty()) delay(10L)
                }
                assertEquals(listOf("archives=null"), calls.toList())

                viewModel.onAction(TweaksAction.OnResetDownloadDirectory)
                withTimeout(5_000L) {
                    while (calls.size < 2) delay(10L)
                }
                assertEquals(listOf("archives=null", "downloads"), calls.toList())
            } finally {
                store.clear()
            }
        }

    @Test
    fun archiveExportCountsTheFilesThatCouldNotBeCopied() =
        runBlocking {
            val root = Files.createTempDirectory("komi-tweaks-export").toFile()
            try {
                val downloads = File(root, "downloads").apply { mkdirs() }
                listOf("first.apk", "locked.apk", "third.apk").forEach { File(downloads, it).writeText("apk") }
                val resolver =
                    object : DownloadTargetResolver {
                        override suspend fun resolveForNewDownload(): DownloadTargetSnapshot =
                            DownloadTargetSnapshot(directoryPath = downloads.absolutePath)

                        override suspend fun verifyWritable(snapshot: DownloadTargetSnapshot): TargetDirectoryStatus =
                            TargetDirectoryStatus.Ready

                        override fun observeDownloadDirectoryStatus(): Flow<DownloadDirectoryStatus> = flowOf(DownloadDirectoryStatus())
                    }
                val exporter =
                    object : DownloadArchiveExporter {
                        override suspend fun exportCompletedDownload(
                            sourceFilePath: String,
                            destinationUri: String,
                        ): Result<Unit> =
                            if (sourceFilePath.endsWith("locked.apk")) {
                                Result.failure(IOException("locked"))
                            } else {
                                Result.success(Unit)
                            }
                    }
                val savedDestination = loadArchiveDestinationUri()
                val viewModel =
                    createViewModel(
                        tweaks = stub(TweaksRepository::class.java),
                        resolver = resolver,
                        exporter = exporter,
                    )
                val store = attachToStore(viewModel)
                try {
                    viewModel.onAction(TweaksAction.OnArchiveDestinationPicked(File(root, "archive").absolutePath))
                    viewModel.onAction(TweaksAction.OnExportCompletedDownloads)
                    val event = withTimeout(5_000L) { viewModel.events.first() }
                    assertEquals(TweaksEvent.OnArchiveExportFinished(exported = 2, total = 3), event)
                } finally {
                    store.clear()
                    saveArchiveDestinationUri(savedDestination)
                }
            } finally {
                root.deleteRecursively()
            }
        }

    private fun createViewModel(
        tweaks: TweaksRepository,
        resolver: DownloadTargetResolver,
        exporter: DownloadArchiveExporter = stub(DownloadArchiveExporter::class.java),
    ): TweaksViewModel =
        TweaksViewModel(
            tweaksRepository = tweaks,
            translationModelCatalog = stub(TranslationModelCatalog::class.java),
            externalInstallerRepository = stub(ExternalInstallerRepository::class.java),
            appVersionInfo = stub(AppVersionInfo::class.java),
            installerStatusProvider = stub(InstallerStatusProvider::class.java),
            proxyRepository = stub(ProxyRepository::class.java),
            proxyTester = stub(ProxyTester::class.java),
            localNetworkAccessGate = stub(LocalNetworkAccessGate::class.java),
            updateScheduleManager = stub(UpdateScheduleManager::class.java),
            seenReposRepository = stub(SeenReposRepository::class.java),
            logger = stub(KomiStoreLogger::class.java),
            aggressiveOemDetector = stub(AggressiveOemDetector::class.java),
            cacheRepository = stub(CacheRepository::class.java),
            diagnosticSession = stub(DiagnosticSessionController::class.java),
            shareManager = stub(ShareManager::class.java),
            updateTasks = stub(UpdateTasks::class.java),
            downloadTargetResolver = resolver,
            downloadArchiveExporter = exporter,
            fileLocationsProvider = stub(FileLocationsProvider::class.java),
        )

    private fun <T : Any> stub(interfaceType: Class<T>): T =
        interfaceType.cast(
            Proxy.newProxyInstance(
                interfaceType.classLoader,
                arrayOf(interfaceType),
            ) { _, method, _ ->
                when {
                    method.name == "toString" -> "stub ${interfaceType.simpleName}"
                    method.name == "hashCode" -> System.identityHashCode(interfaceType)
                    method.name == "equals" -> false
                    method.returnType == Boolean::class.javaPrimitiveType || method.returnType == Boolean::class.java -> false
                    else -> null
                }
            },
        )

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

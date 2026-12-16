package zed.rainxch.core.data.download

import kotlinx.coroutines.runBlocking
import zed.rainxch.core.data.scheduling.RecordingDiagnosticReporter
import zed.rainxch.core.data.services.DesktopDownloader
import zed.rainxch.core.data.services.DesktopFileLocationsProvider
import zed.rainxch.core.data.services.FakeFileLocations
import zed.rainxch.core.data.services.FakeTokenStore
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.model.system.Platform
import zed.rainxch.core.domain.network.DownloadTargetSnapshot
import zed.rainxch.core.domain.network.TargetDirectoryStatus
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.SchedulingFallbackEvent
import java.io.File
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DownloadTargetAndStoragePreflightTest {
    @Test
    fun targetResolverSnapshotsDirectoryAndRefusesUnavailableTargetWithoutFallback() =
        runBlocking {
            val defaultDir = Files.createTempDirectory("komi-default-dl").toFile()
            val customDirA = Files.createTempDirectory("komi-custom-a").toFile()
            val customDirB = Files.createTempDirectory("komi-custom-b").toFile()
            try {
                val activeCustom = AtomicReference<String?>(customDirA.absolutePath)
                val writable = AtomicReference<TargetDirectoryStatus>(TargetDirectoryStatus.Ready)
                val resolver =
                    DefaultDownloadTargetResolver(
                        defaultDirProvider = { defaultDir.absolutePath },
                        customDirProvider = { activeCustom.get() },
                        directoryProbe = { writable.get() },
                    )

                val snap = resolver.resolveForNewDownload()
                assertEquals(customDirA.absolutePath, snap.directoryPath)
                assertTrue(snap.isCustomDirectory)

                // Mid-flight setting change to B does not mutate the locked snapshot A.
                activeCustom.set(customDirB.absolutePath)
                assertEquals(customDirA.absolutePath, snap.directoryPath)

                // When snapshot directory becomes unavailable, downloader must fail with InsufficientStorage
                // + targetDirectoryUnavailable = true and NEVER fall back to defaultDir.
                writable.set(TargetDirectoryStatus.Unavailable("SD card removed"))
                val reporter = RecordingDiagnosticReporter()
                val downloader =
                    DesktopDownloader(
                        files = FakeFileLocations(defaultDir),
                        tokenStore = FakeTokenStore(),
                        digestVerifier = PassDigestVerifier,
                        diagnosticReporter = reporter,
                        targetResolver = resolver,
                    )

                val failure =
                    assertFailsWith<DownloadFailureException> {
                        downloader
                            .download(
                                url = "https://objects.githubusercontent.com/app.apk",
                                suggestedFileName = "app.apk",
                                bypassMirror = true,
                                identity = null,
                                targetDirSnapshot = snap.directoryPath,
                            ).collect {}
                    }

                assertEquals(FailureCode.InsufficientStorage, failure.failureCode)
                assertTrue(failure.targetDirectoryUnavailable)
                assertTrue(defaultDir.listFiles().orEmpty().isEmpty(), "Must never silently write to default volume")
                val event =
                    reporter.events
                        .filterIsInstance<SchedulingFallbackEvent>()
                        .single { it.fallbackKind == "DownloadTargetUnavailable" }
                assertEquals(DiagnosticSeverity.WARN, event.severity)
            } finally {
                defaultDir.deleteRecursively()
                customDirA.deleteRecursively()
                customDirB.deleteRecursively()
            }
        }

    @Test
    fun desktopSpacePreflightEnforcesSameStore50MbAndCrossStore10MbPlus20MbRules() =
        runBlocking {
            val targetDir = File("/fake/target")
            val dbDir = File("/fake/db")
            val reporter = RecordingDiagnosticReporter()
            val mb = 1024L * 1024L

            // Same store: expected 100MB, reusable 40MB -> remaining 60MB -> requires 60 + 50 = 110MB.
            val sameStoreOk =
                DesktopDownloadStoragePreflight(
                    dbDirProvider = { dbDir },
                    reporter = reporter,
                    fileStoreProbe =
                        object : FileStoreSpaceProbe {
                            override fun probe(dir: File): FileStoreInfo = FileStoreInfo("vol-C", 110L * mb)
                        },
                )
            sameStoreOk.ensureSpaceForDownload(targetDir, 100L * mb, 40L * mb, "same-ok")

            val sameStoreFail =
                DesktopDownloadStoragePreflight(
                    dbDirProvider = { dbDir },
                    reporter = reporter,
                    fileStoreProbe =
                        object : FileStoreSpaceProbe {
                            override fun probe(dir: File): FileStoreInfo = FileStoreInfo("vol-C", 110L * mb - 1L)
                        },
                )
            val sameErr =
                assertFailsWith<DownloadFailureException> {
                    sameStoreFail.ensureSpaceForDownload(targetDir, 100L * mb, 40L * mb, "same-fail")
                }
            assertEquals(FailureCode.InsufficientStorage, sameErr.failureCode)

            // Cross store: remaining 60MB -> target needs 60 + 10 = 70MB, DB needs >= 20MB.
            val crossStoreOk =
                DesktopDownloadStoragePreflight(
                    dbDirProvider = { dbDir },
                    reporter = reporter,
                    fileStoreProbe =
                        object : FileStoreSpaceProbe {
                            override fun probe(dir: File): FileStoreInfo =
                                if (dir == targetDir) FileStoreInfo("vol-D", 70L * mb) else FileStoreInfo("vol-C", 20L * mb)
                        },
                )
            crossStoreOk.ensureSpaceForDownload(targetDir, 100L * mb, 40L * mb, "cross-ok")

            val crossDbShort =
                DesktopDownloadStoragePreflight(
                    dbDirProvider = { dbDir },
                    reporter = reporter,
                    fileStoreProbe =
                        object : FileStoreSpaceProbe {
                            override fun probe(dir: File): FileStoreInfo =
                                if (dir == targetDir) FileStoreInfo("vol-D", 200L * mb) else FileStoreInfo("vol-C", 19L * mb)
                        },
                )
            val dbErr =
                assertFailsWith<DownloadFailureException> {
                    crossDbShort.ensureSpaceForDownload(targetDir, 100L * mb, 40L * mb, "cross-db-short")
                }
            assertEquals(FailureCode.InsufficientStorage, dbErr.failureCode)
            assertEquals(
                2,
                reporter.events
                    .filterIsInstance<SchedulingFallbackEvent>()
                    .count { it.fallbackKind == StorageManagerDownloadPreflight.FALLBACK_INSUFFICIENT_STORAGE },
            )
        }

    @Test
    fun storageManagerPreflightAllocatesOrFallsBackToUsableSpaceWithoutSkipping() =
        runBlocking {
            val targetDir = File("/fake/android/downloads")
            val reporter = RecordingDiagnosticReporter()
            val allocatedBytes = AtomicInteger(0)

            // 1. StorageManager succeeds with allocatable >= remaining.
            val smPreflight =
                StorageManagerDownloadPreflight(
                    allocationApi =
                        object : StorageAllocationApi {
                            override fun getAllocatableBytes(targetDir: File): Long = 5_000L

                            override fun allocateBytes(
                                targetDir: File,
                                bytes: Long,
                            ): StorageAllocationApi.AllocationOutcome {
                                allocatedBytes.set(bytes.toInt())
                                return StorageAllocationApi.AllocationOutcome.Allocated
                            }
                        },
                    usableSpaceProvider = { 0L },
                    reporter = reporter,
                )
            smPreflight.ensureSpaceForDownload(targetDir, expectedTotalBytes = 10_000L, reusablePartBytes = 6_000L, downloadId = "a1")
            assertEquals(4_000, allocatedBytes.get(), "Must allocate only the remaining delta")

            // 2. StorageManager unavailable/fallback must still enforce usableSpace (never skip preflight).
            val fallbackPreflight =
                StorageManagerDownloadPreflight(
                    allocationApi =
                        object : StorageAllocationApi {
                            override fun getAllocatableBytes(targetDir: File): Long = 10_000L

                            override fun allocateBytes(
                                targetDir: File,
                                bytes: Long,
                            ): StorageAllocationApi.AllocationOutcome =
                                StorageAllocationApi.AllocationOutcome.FallbackRequired("security_exception")
                        },
                    usableSpaceProvider = { 1_000L },
                    reporter = reporter,
                )
            val err =
                assertFailsWith<DownloadFailureException> {
                    fallbackPreflight.ensureSpaceForDownload(targetDir, 10_000L, 6_000L, "a2")
                }
            assertEquals(FailureCode.InsufficientStorage, err.failureCode)
        }

    @Test
    fun atomicFileFinalizerRetriesWindowsLockBackoffAndPreservesPartOnExhaustion() =
        runBlocking {
            val dir = Files.createTempDirectory("komi-dl-finalize-lock").toFile()
            try {
                // Case 1: Transient AccessDeniedException on first 2 attempts, succeeds on 3rd.
                val part1 = File(dir, PartialNaming.part("win.exe")).apply { writeBytes("ok-exe".toByteArray()) }
                val dest1 = File(dir, "win.exe")
                val meta1 = File(dir, PartialNaming.meta("win.exe")).apply { writeText("size=6") }
                val delays1 = CopyOnWriteArrayList<Long>()
                val tries1 = AtomicInteger(0)
                val finalizer1 =
                    AtomicFileFinalizer(
                        delayFn = { delays1.add(it) },
                        moveAction = { src, dst ->
                            if (tries1.incrementAndGet() <= 2) {
                                throw AccessDeniedException(src.absolutePath, dst.absolutePath, "Defender scan lock")
                            }
                            DownloadTransferSupport.moveAtomicDefault(src, dst)
                        },
                    )
                finalizer1.finalizePart(part1, dest1, meta1, "win-1")
                assertEquals(listOf(100L, 300L), delays1)
                assertTrue(dest1.exists())
                assertFalse(part1.exists())
                assertFalse(meta1.exists())

                // Case 2: Persistent lock exhausts all 3 retries (100, 300, 800), keeps .part, reports WARN.
                val part2 = File(dir, PartialNaming.part("stuck.exe")).apply { writeBytes("keep-me".toByteArray()) }
                val dest2 = File(dir, "stuck.exe")
                val meta2 = File(dir, PartialNaming.meta("stuck.exe")).apply { writeText("size=7") }
                val delays2 = CopyOnWriteArrayList<Long>()
                val reporter = RecordingDiagnosticReporter()
                val finalizer2 =
                    AtomicFileFinalizer(
                        reporter = reporter,
                        delayFn = { delays2.add(it) },
                        moveAction = { src, dst ->
                            throw AccessDeniedException(src.absolutePath, dst.absolutePath, "Persistent lock")
                        },
                    )
                val err =
                    assertFailsWith<DownloadFailureException> {
                        finalizer2.finalizePart(part2, dest2, meta2, "win-2")
                    }
                assertEquals(FailureCode.ResourceStuck, err.failureCode)
                assertEquals(listOf(100L, 300L, 800L), delays2)
                assertTrue(part2.exists(), "Persisted .part bytes must NOT be deleted when rename remains locked")
                assertEquals("keep-me", part2.readText())
                val warn =
                    reporter.events
                        .filterIsInstance<SchedulingFallbackEvent>()
                        .single { it.fallbackKind == AtomicFileFinalizer.FALLBACK_FINALIZE_LOCKED }
                assertEquals(DiagnosticSeverity.WARN, warn.severity)
            } finally {
                dir.deleteRecursively()
            }
        }

    @Test
    fun clearCacheFilesNeverDeletesDownloadDirectoriesOrInFlightPartFiles() {
        val root = Files.createTempDirectory("komi-cache-isolation").toFile()
        try {
            val appDownloads = File(root, "app-downloads").apply { mkdirs() }
            val userDownloads = File(root, "user-downloads").apply { mkdirs() }
            val tempCache = File(root, "temp-cache").apply { mkdirs() }

            val activePart = File(userDownloads, "app.apk.part").apply { writeBytes(ByteArray(128)) }
            val completedApp = File(appDownloads, "installed.apk").apply { writeBytes(ByteArray(256)) }
            val tempFile = File(tempCache, "scratch.tmp").apply { writeBytes(ByteArray(64)) }

            val provider =
                DesktopFileLocationsProvider(
                    platform = Platform.WINDOWS,
                    appDownloadsDirOverride = appDownloads,
                    userDownloadsDirOverride = userDownloads,
                    tempCacheDirOverride = tempCache,
                )

            assertEquals(64L, provider.getCacheSizeBytes(), "Cache size must count only temp cache dir")
            assertTrue(provider.clearCacheFiles())
            assertFalse(tempFile.exists(), "Temp cache must be cleared")
            assertTrue(activePart.exists(), "In-flight .part in userDownloadsDir must remain untouched")
            assertTrue(completedApp.exists(), "Files in appDownloadsDir must remain untouched")
        } finally {
            root.deleteRecursively()
        }
    }
}

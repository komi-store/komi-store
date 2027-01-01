package zed.rainxch.core.domain.use_cases

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.installation.DeviceApp
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.installation.ParkedInstallDisposal
import zed.rainxch.core.domain.model.installation.SystemPackageInfo
import zed.rainxch.core.domain.model.installation.testInstalledApp
import zed.rainxch.core.domain.model.smart_detect.MatchingPreview
import zed.rainxch.core.domain.model.system.Platform
import zed.rainxch.core.domain.model.update.RefreshedReleaseResult
import zed.rainxch.core.domain.repository.InstalledAppsRepository
import zed.rainxch.core.domain.scheduling.TaskDemand
import zed.rainxch.core.domain.system.PackageMonitor

private data class DiscardCall(
    val packageName: String,
    val expectedPath: String?,
)

class SyncInstalledAppsUseCaseParkTest {
    @Test
    fun a_system_install_time_settles_a_park_the_version_fields_cannot_prove() = runBlocking {
        val parked =
            parked(
                installedVersionCode = 100L,
                latestVersionCode = 300L,
            ).copy(
                pendingInstallVersion = "2.0.0",
                pendingInstallVersionCode = 200L,
                pendingInstallReleaseId = 7L,
                pendingInstallAssetId = 8L,
                pendingInstallAssetDigest = "sha256:ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                pendingInstallStartedAt = 1_000L,
            )
        val repo = RecordingInstalledAppsRepository(listOf(parked))
        val monitor =
            FakePackageMonitor(
                packageName = parked.packageName,
                systemInfo =
                    systemInfo(
                        packageName = parked.packageName,
                        versionName = "2.0.0",
                        versionCode = 200L,
                        lastUpdateTime = 2_000L,
                    ),
                allPackageNames = (1..20).map { "com.example.filler$it" }.toSet() + parked.packageName,
            )

        SyncInstalledAppsUseCase(monitor, repo, Platform.ANDROID, NoOpLogger)()

        val settled = repo.updatedApps.last()
        assertFalse(settled.isPendingInstall)
        assertEquals(2_000L, settled.boundAt)
        assertEquals(2_000L, settled.lastUpdatedAt)
        assertNull(settled.pendingInstallStartedAt)
        assertEquals("2.0.0", settled.installedVersion)
    }

    // xyz.nextalone.nagram: a park of build 1261 stayed while the device was updated outside the
    // store to 1263. Android refuses the downgrade, so the park can never land and must go.
    @Test
    fun a_park_below_the_build_an_external_update_installed_is_discarded() = runBlocking {
        val parked =
            parked(
                packageName = "xyz.nextalone.nagram",
                installedVersion = "1261",
                installedVersionName = "13.3.1",
                installedVersionCode = 1263L,
                latestVersion = "1261",
                latestVersionCode = 1261L,
                pendingFilePath = "/data/nagram-1261.apk",
            ).copy(
                pendingInstallVersion = "1261",
                pendingInstallVersionCode = 1261L,
                pendingInstallReleaseId = 463105646L,
                pendingInstallAssetId = 811875213L,
                pendingInstallAssetDigest = "sha256:0de68a4efc5d948f52a1e0fbe46a4c2257b9ac0d3703601dc39aa1560d38a6d5",
                pendingInstallStartedAt = null,
            )
        val repo = RecordingInstalledAppsRepository(listOf(parked))
        val monitor =
            FakePackageMonitor(
                packageName = parked.packageName,
                systemInfo = systemInfo(parked.packageName, versionName = "13.3.1", versionCode = 1263L),
                allPackageNames = (1..20).map { "com.example.filler$it" }.toSet() + parked.packageName,
            )

        SyncInstalledAppsUseCase(monitor, repo, Platform.ANDROID, NoOpLogger)()

        assertEquals(listOf(DiscardCall(parked.packageName, "/data/nagram-1261.apk")), repo.discardCalls)
        assertTrue(repo.deletedPackages.isEmpty(), "the row stays; only the park goes")
        assertTrue(repo.updatedApps.isEmpty(), "the park must not be settled as if it had landed")
    }

    @Test
    fun parkedUpdateSurvivesTheLibrarySyncWhileTheTargetIsNotOnTheSystem() = runBlocking {
        val parked = parked()
        val repo = RecordingInstalledAppsRepository(listOf(parked))
        val monitor = FakePackageMonitor(
            packageName = parked.packageName,
            systemInfo = systemInfo(parked.packageName, versionName = "1.0.0", versionCode = 100L),
        )

        SyncInstalledAppsUseCase(monitor, repo, Platform.ANDROID, NoOpLogger)()

        assertTrue(repo.discardedPackages.isEmpty(), "the park must not be discarded")
        assertTrue(repo.updatedApps.isEmpty(), "the record must be left as it was")
        assertTrue(repo.pendingPathWrites.isEmpty(), "the pointer must not be cleared")
        assertEquals("/data/parked.apk", repo.apps.single().pendingInstallFilePath)
        assertTrue(repo.apps.single().isPendingInstall)
    }

    @Test
    fun parkedUpdateSurvivesTheLibrarySyncWhenTheSystemReportsNoInfo() = runBlocking {
        val parked = parked()
        val repo = RecordingInstalledAppsRepository(listOf(parked))
        val monitor = FakePackageMonitor(packageName = parked.packageName, systemInfo = null)

        SyncInstalledAppsUseCase(monitor, repo, Platform.ANDROID, NoOpLogger)()

        assertTrue(repo.updatedApps.isEmpty())
        assertTrue(repo.discardedPackages.isEmpty())
        assertTrue(repo.pendingPathWrites.isEmpty())
    }

    @Test
    fun parkedUpdateSurvivesTheLibrarySyncWhenTheLookupFails() = runBlocking {
        val parked = parked()
        val repo = RecordingInstalledAppsRepository(listOf(parked))
        val monitor = FakePackageMonitor(
            packageName = parked.packageName,
            systemInfo = null,
            lookupFails = true,
        )

        SyncInstalledAppsUseCase(monitor, repo, Platform.ANDROID, NoOpLogger)()

        assertTrue(repo.updatedApps.isEmpty())
        assertTrue(repo.discardedPackages.isEmpty())
        assertTrue(repo.pendingPathWrites.isEmpty())
    }

    @Test
    fun parkedUpdateIsDiscardedOnlyOnceTheTargetReachesTheSystem() = runBlocking {
        val parked = parked()
        val repo = RecordingInstalledAppsRepository(listOf(parked))
        val monitor = FakePackageMonitor(
            packageName = parked.packageName,
            systemInfo = systemInfo(parked.packageName, versionName = "2.0.0", versionCode = 200L),
        )

        SyncInstalledAppsUseCase(monitor, repo, Platform.ANDROID, NoOpLogger)()

        assertFalse(repo.updatedApps.single().isPendingInstall)
        assertFalse(repo.updatedApps.single().isUpdateAvailable)
        assertEquals(listOf(parked.packageName), repo.discardedPackages)
        assertEquals(listOf(DiscardCall(parked.packageName, "/data/parked.apk")), repo.discardCalls)
        assertTrue(
            repo.pendingPathWrites.isEmpty(),
            "the park must be cleared through the discard, not by clearing the path alone",
        )
    }

    @Test
    fun parkedUpdateIsDiscardedWhenTheSystemIsAheadOfTheTarget() = runBlocking {
        val parked = parked()
        val repo = RecordingInstalledAppsRepository(listOf(parked))
        val monitor = FakePackageMonitor(
            packageName = parked.packageName,
            systemInfo = systemInfo(parked.packageName, versionName = "3.0.0", versionCode = 300L),
        )

        SyncInstalledAppsUseCase(monitor, repo, Platform.ANDROID, NoOpLogger)()

        assertEquals(listOf(parked.packageName), repo.discardedPackages)
    }

    @Test
    fun parkedUpdateWithAnUnprovableTargetSurvivesWhileTheNameIsUnchanged() = runBlocking {
        val parked = parked(latestVersionCode = null)
        val repo = RecordingInstalledAppsRepository(listOf(parked))
        val monitor = FakePackageMonitor(
            packageName = parked.packageName,
            systemInfo = systemInfo(parked.packageName, versionName = "1.0.0", versionCode = 100L),
        )

        SyncInstalledAppsUseCase(monitor, repo, Platform.ANDROID, NoOpLogger)()

        assertTrue(repo.updatedApps.isEmpty(), "the record must be left as it was")
        assertTrue(repo.discardedPackages.isEmpty(), "the park must not be discarded")
    }

    @Test
    fun parkedUpdateWithAnUnprovableTargetConvergesWhenTheNameMoved() = runBlocking {
        val parked = parked(latestVersionCode = null)
        val repo = RecordingInstalledAppsRepository(listOf(parked))
        val monitor = FakePackageMonitor(
            packageName = parked.packageName,
            systemInfo = systemInfo(parked.packageName, versionName = "2.0.0", versionCode = 100L),
        )

        SyncInstalledAppsUseCase(monitor, repo, Platform.ANDROID, NoOpLogger)()

        assertEquals("2.0.0", repo.updatedApps.single().installedVersion)
        assertEquals(listOf(parked.packageName), repo.discardedPackages)
    }

    @Test
    fun deletingAnUninstalledRowDiscardsItsParkBeforeTheRowGoes() = runBlocking {
        val abandoned = parked(packageName = "com.example.abandoned", installedAt = 0L).copy(pendingInstallStartedAt = 0L)
        val tracked = parked(
            packageName = "com.example.tracked",
            isPendingInstall = false,
            pendingFilePath = null,
        )
        val repo = RecordingInstalledAppsRepository(listOf(abandoned, tracked))
        val monitor = FakePackageMonitor(
            packageName = tracked.packageName,
            systemInfo = null,
            allPackageNames =
                setOf(tracked.packageName) + (1..19).map { "com.example.filler$it" },
        )

        SyncInstalledAppsUseCase(monitor, repo, Platform.ANDROID, NoOpLogger)()

        assertEquals(
            listOf(
                "commit",
                "discard:${abandoned.packageName}:/data/parked.apk",
                "delete:${abandoned.packageName}",
            ),
            repo.cleanupLog,
        )
        assertEquals(listOf(DiscardCall(abandoned.packageName, "/data/parked.apk")), repo.discardCalls)
    }

    @Test
    fun aFirstInstallThatWaitsGoesAfterAWeekAndAStartedOneAfterADay() = runBlocking {
        val now = System.currentTimeMillis()
        val day = 24 * 60 * 60 * 1_000L
        val old = parked(packageName = "com.example.old", installedAt = now - 8 * day)
        val waiting = parked(packageName = "com.example.waiting", installedAt = now - 2 * day)
        val started =
            parked(packageName = "com.example.started", installedAt = now - 2 * day)
                .copy(pendingInstallStartedAt = now - 2 * day)
        val repo = RecordingInstalledAppsRepository(listOf(old, waiting, started))
        val monitor = FakePackageMonitor(
            packageName = old.packageName,
            systemInfo = null,
            allPackageNames = (1..20).map { "com.example.filler$it" }.toSet(),
        )

        SyncInstalledAppsUseCase(monitor, repo, Platform.ANDROID, NoOpLogger)()

        assertEquals(listOf(old.packageName, started.packageName), repo.deletedPackages)
        assertEquals(
            listOf(DiscardCall(old.packageName, "/data/parked.apk"), DiscardCall(started.packageName, "/data/parked.apk")),
            repo.discardCalls,
        )
    }

    @Test
    fun aFirstInstallNextToACopyFromElsewhereWaitsAWeekAndLeavesNoRow() = runBlocking {
        val now = System.currentTimeMillis()
        val day = 24 * 60 * 60 * 1_000L
        val waiting = parked(installedVersion = "", installedVersionCode = 0L, installedAt = now - 2 * day)
        val fromElsewhere = systemInfo(waiting.packageName, "3.0.0", 300L, lastUpdateTime = now - 30 * day)
        val repo = RecordingInstalledAppsRepository(listOf(waiting))
        val sync =
            SyncInstalledAppsUseCase(FakePackageMonitor(waiting.packageName, fromElsewhere), repo, Platform.ANDROID, NoOpLogger)

        sync()

        assertEquals(listOf(waiting), repo.apps)
        assertEquals(emptyList(), repo.discardCalls)

        repo.apps = listOf(waiting.copy(installedAt = now - 8 * day))
        sync()

        assertEquals(listOf(waiting.packageName), repo.deletedPackages)
        assertEquals(emptyList(), repo.pendingStatusWrites)
    }

    @Test
    fun aParkThatIsNotGoneKeepsItsRow() = runBlocking {
        val abandoned = parked(packageName = "com.example.abandoned", installedAt = 0L).copy(pendingInstallStartedAt = 0L)
        val repo = RecordingInstalledAppsRepository(listOf(abandoned))
        repo.discardOutcome = ParkedInstallDisposal.Retained
        val monitor = FakePackageMonitor(
            packageName = abandoned.packageName,
            systemInfo = null,
            allPackageNames = (1..20).map { "com.example.filler$it" }.toSet(),
        )

        SyncInstalledAppsUseCase(monitor, repo, Platform.ANDROID, NoOpLogger)()

        assertEquals(listOf(abandoned.packageName), repo.discardedPackages)
        assertTrue(
            repo.deletedPackages.isEmpty(),
            "the row is the only handle to a parked file that is not gone, so it must stay",
        )
    }

    @Test
    fun aRowWithNoParkedFileIsStillCheckedBeforeItsRowGoes() = runBlocking {
        val abandoned = parked(
            packageName = "com.example.abandoned",
            isPendingInstall = false,
            pendingFilePath = null,
        )
        val tracked = parked(
            packageName = "com.example.tracked",
            isPendingInstall = false,
            pendingFilePath = null,
        )
        val repo = RecordingInstalledAppsRepository(listOf(abandoned, tracked))
        val monitor = FakePackageMonitor(
            packageName = tracked.packageName,
            systemInfo = null,
            allPackageNames =
                setOf(tracked.packageName) + (1..19).map { "com.example.filler$it" },
        )

        SyncInstalledAppsUseCase(monitor, repo, Platform.ANDROID, NoOpLogger)()

        assertEquals(listOf(DiscardCall(abandoned.packageName, null)), repo.discardCalls)
        assertEquals(listOf(abandoned.packageName), repo.deletedPackages)
    }

    @Test
    fun aParkedFileOnARowWithoutThePendingFlagSurvivesUntilTheTargetLands() = runBlocking {
        val ready = parked(isPendingInstall = false)
        val repo = RecordingInstalledAppsRepository(listOf(ready))
        val monitor = FakePackageMonitor(
            packageName = ready.packageName,
            systemInfo = systemInfo(ready.packageName, versionName = "1.0.0", versionCode = 100L),
            allPackageNames =
                setOf(ready.packageName) + (1..19).map { "com.example.filler$it" },
        )

        SyncInstalledAppsUseCase(monitor, repo, Platform.ANDROID, NoOpLogger)()

        assertTrue(repo.discardedPackages.isEmpty(), "the file is still what the user needs")
        assertEquals("/data/parked.apk", repo.apps.single().pendingInstallFilePath)
    }

    @Test
    fun aParkedFileOnARowWithoutThePendingFlagGoesOnceTheTargetLands() = runBlocking {
        val ready = parked(isPendingInstall = false)
        val repo = RecordingInstalledAppsRepository(listOf(ready))
        val monitor = FakePackageMonitor(
            packageName = ready.packageName,
            systemInfo = systemInfo(ready.packageName, versionName = "2.0.0", versionCode = 200L),
            allPackageNames =
                setOf(ready.packageName) + (1..19).map { "com.example.filler$it" },
        )

        SyncInstalledAppsUseCase(monitor, repo, Platform.ANDROID, NoOpLogger)()

        assertEquals(listOf(DiscardCall(ready.packageName, "/data/parked.apk")), repo.discardCalls)
        assertTrue(repo.deletedPackages.isEmpty(), "the row is not part of the discard")
    }

    @Test
    fun aPendingFlagWithoutAParkResolvesInsteadOfHoldingTheRow() = runBlocking {
        val orphaned = parked(pendingFilePath = null)
        val repo = RecordingInstalledAppsRepository(listOf(orphaned))
        val monitor = FakePackageMonitor(
            packageName = orphaned.packageName,
            systemInfo = systemInfo(orphaned.packageName, versionName = "1.0.0", versionCode = 100L),
            allPackageNames =
                setOf(orphaned.packageName) + (1..19).map { "com.example.filler$it" },
        )

        SyncInstalledAppsUseCase(monitor, repo, Platform.ANDROID, NoOpLogger)()

        assertEquals(listOf(orphaned.packageName to false), repo.pendingStatusWrites)
        assertTrue(repo.discardedPackages.isEmpty())
    }

    @Test
    fun aFreshParkIsLeftAloneBeforeItsInstallIsAttempted() = runBlocking {
        val fresh = parked(installedAt = System.currentTimeMillis())
        val repo = RecordingInstalledAppsRepository(listOf(fresh))
        val monitor = FakePackageMonitor(
            packageName = fresh.packageName,
            systemInfo = null,
            allPackageNames = (1..20).map { "com.example.filler$it" }.toSet(),
        )

        SyncInstalledAppsUseCase(monitor, repo, Platform.ANDROID, NoOpLogger)()

        assertTrue(repo.discardedPackages.isEmpty())
        assertTrue(repo.deletedPackages.isEmpty())
        assertTrue(repo.updatedApps.isEmpty())
        assertTrue(repo.pendingStatusWrites.isEmpty())
    }

    @Test
    fun tabletSameVersionCodeUnhandedParkSurvivesForegroundResumeWithoutSettlementOrDeletion() = runBlocking {
        val parkedSelfUpdate =
            parked(
                packageName = "zed.rainxch.githubstore",
                installedVersion = "testbuild-all-prs-20261211",
                installedVersionName = "1.9.4",
                installedVersionCode = 23L,
                latestVersion = "testbuild-all-prs-20261218",
                latestVersionCode = 23L,
                pendingFilePath = "/data/testbuild-20261218.apk",
                isPendingInstall = true,
            ).copy(
                pendingInstallVersion = "testbuild-all-prs-20261218",
                installedAssetDigest = "sha256:7d5181a337284df2f09cbdd577b891627b76020abf25a3f2f32ffb74d7df8607",
                pendingInstallAssetId = 897592740L,
                pendingInstallAssetDigest = "sha256:a87b590a317e864177479247689fe9082106e52d7e65dbb6b738f1d29432d7d4",
                pendingInstallVersionCode = 23L,
                pendingInstallStartedAt = null,
            )
        val repo = RecordingInstalledAppsRepository(listOf(parkedSelfUpdate))
        val monitor =
            FakePackageMonitor(
                packageName = parkedSelfUpdate.packageName,
                systemInfo =
                    SystemPackageInfo(
                        packageName = parkedSelfUpdate.packageName,
                        versionName = "1.9.4",
                        versionCode = 23L,
                        isInstalled = true,
                        signingFingerprint = "SHA",
                        lastUpdateTime = 1_797_000_178_122L,
                    ),
                allPackageNames =
                    setOf(parkedSelfUpdate.packageName) + (1..19).map { "com.example.filler$it" },
            )

        SyncInstalledAppsUseCase(monitor, repo, Platform.ANDROID, NoOpLogger)()

        assertTrue(repo.updatedApps.isEmpty(), "unhanded same-versionCode park must not settle on resume")
        assertTrue(repo.discardCalls.isEmpty(), "unhanded parked APK must never be deleted on resume")
        assertTrue(repo.pendingStatusWrites.isEmpty())
        val surviving = repo.apps.single()
        assertEquals("testbuild-all-prs-20261211", surviving.installedVersion)
        assertEquals("/data/testbuild-20261218.apk", surviving.pendingInstallFilePath)
        assertTrue(surviving.isPendingInstall)
    }

    @Test
    fun retainedSettledParkedFileOnSameVersionCodeIsCleanedUpOnNextSync() = runBlocking {
        val retained =
            parked(
                packageName = "zed.rainxch.githubstore",
                installedVersion = "testbuild-all-prs-20261218",
                installedVersionName = "1.9.4",
                installedVersionCode = 23L,
                latestVersion = "testbuild-all-prs-20261218",
                latestVersionCode = 23L,
                pendingFilePath = "/data/testbuild-20261218.apk",
                isPendingInstall = false,
            ).copy(
                pendingInstallVersion = "testbuild-all-prs-20261218",
                boundAt = 2_000L,
                pendingInstallReleaseId = null,
                pendingInstallAssetId = null,
                pendingInstallAssetDigest = null,
                pendingInstallStartedAt = null,
                pendingInstallVersionCode = null,
            )
        val repo = RecordingInstalledAppsRepository(listOf(retained))
        val monitor =
            FakePackageMonitor(
                packageName = retained.packageName,
                systemInfo = systemInfo(retained.packageName, versionName = "1.9.4", versionCode = 23L),
                allPackageNames =
                    setOf(retained.packageName) + (1..19).map { "com.example.filler$it" },
            )

        SyncInstalledAppsUseCase(monitor, repo, Platform.ANDROID, NoOpLogger)()

        assertEquals(
            listOf(DiscardCall(retained.packageName, "/data/testbuild-20261218.apk")),
            repo.discardCalls,
        )
    }

    @Test
    fun archivedAppPreservesRowAndCloudBindingDespiteNewerLastUpdateTime() = runBlocking {
        val digest = "sha256:ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        val boundArchived =
            parked(
                packageName = "com.example.archived",
                installedVersion = "1.0.0",
                installedVersionName = "1.0.0",
                installedVersionCode = 100L,
                latestVersion = "1.0.0",
                latestVersionCode = 100L,
                pendingFilePath = null,
                isPendingInstall = false,
                installedAt = 1_000L,
            ).copy(
                installedReleaseId = 42L,
                installedAssetId = 99L,
                installedAssetDigest = digest,
                boundAt = 1_000L,
                isUpdateAvailable = false,
            )
        val repo = RecordingInstalledAppsRepository(listOf(boundArchived))
        val monitor =
            FakePackageMonitor(
                packageName = boundArchived.packageName,
                systemInfo =
                    SystemPackageInfo(
                        packageName = boundArchived.packageName,
                        versionName = "1.0.0",
                        versionCode = 100L,
                        isInstalled = true,
                        signingFingerprint = "SHA",
                        lastUpdateTime = 9_000L,
                        apkPath = null,
                        apkSizeBytes = null,
                        isArchived = true,
                    ),
                allPackageNames =
                    setOf(boundArchived.packageName) + (1..19).map { "com.example.filler$it" },
            )

        SyncInstalledAppsUseCase(monitor, repo, Platform.ANDROID, NoOpLogger)()

        assertTrue(repo.deletedPackages.isEmpty(), "archived app row must never be deleted")
        assertTrue(repo.updatedApps.isEmpty(), "archiving must not rewrite or unbind an intact cloud binding")
        val surviving = repo.apps.single()
        assertEquals(42L, surviving.installedReleaseId)
        assertEquals(99L, surviving.installedAssetId)
        assertEquals(digest, surviving.installedAssetDigest)
        assertEquals(1_000L, surviving.boundAt)
    }

    private fun parked(
        packageName: String = "com.example.app",
        installedVersion: String = "1.0.0",
        installedVersionName: String = "1.0.0",
        installedVersionCode: Long = 100L,
        latestVersion: String? = "2.0.0",
        latestVersionCode: Long? = 200L,
        pendingFilePath: String? = "/data/parked.apk",
        isPendingInstall: Boolean = true,
        installedAt: Long = 1_000L,
    ): InstalledApp =
        testInstalledApp(
            packageName = packageName,
            installedVersion = installedVersion,
            installedVersionName = installedVersionName,
            installedVersionCode = installedVersionCode,
            latestVersion = latestVersion,
            latestVersionCode = latestVersionCode,
            pendingInstallFilePath = pendingFilePath,
            isPendingInstall = isPendingInstall,
            installedAt = installedAt,
            latestReleasePublishedAt = "2026-08-01T00:00:00Z",
        )

    private fun systemInfo(
        packageName: String,
        versionName: String,
        versionCode: Long,
        lastUpdateTime: Long? = null,
    ): SystemPackageInfo = SystemPackageInfo(
        packageName = packageName,
        versionName = versionName,
        versionCode = versionCode,
        isInstalled = true,
        signingFingerprint = "SHA",
        lastUpdateTime = lastUpdateTime,
    )

    private class FakePackageMonitor(
        private val packageName: String,
        private val systemInfo: SystemPackageInfo?,
        private val lookupFails: Boolean = false,
        private val allPackageNames: Set<String> = setOf(packageName),
    ) : PackageMonitor {
        override suspend fun isPackageInstalled(packageName: String): Boolean = true

        override suspend fun getInstalledPackageInfo(packageName: String): SystemPackageInfo? {
            if (lookupFails) error("package lookup failed for $packageName")
            return systemInfo?.takeIf { it.packageName == packageName }
        }

        override suspend fun getAllInstalledPackageNames(): Set<String> = allPackageNames

        override suspend fun getAllInstalledApps(): List<DeviceApp> = emptyList()

        override fun canEnumerateInstalledPackages(): Boolean = true
    }

    private object NoOpLogger : KomiStoreLogger {
        override fun debug(message: String) = Unit

        override fun info(message: String) = Unit

        override fun warn(
            message: String,
            throwable: Throwable?,
        ) = Unit

        override fun error(message: String, throwable: Throwable?) = Unit
    }

    private class RecordingInstalledAppsRepository(initial: List<InstalledApp>) :
        InstalledAppsRepository {
        var apps: List<InstalledApp> = initial
        val updatedApps = mutableListOf<InstalledApp>()
        val pendingPathWrites = mutableListOf<String?>()
        val pendingStatusWrites = mutableListOf<Pair<String, Boolean>>()
        val discardCalls = mutableListOf<DiscardCall>()
        val deletedPackages = mutableListOf<String>()

        val cleanupLog = mutableListOf<String>()

        var discardOutcome: ParkedInstallDisposal = ParkedInstallDisposal.Discarded

        val discardedPackages: List<String> get() = discardCalls.map { it.packageName }

        override suspend fun resolveTrackedRelease(
            packageName: String,
        ): zed.rainxch.core.domain.utils.ResolvedRelease? = null

        override fun getAllInstalledApps(): Flow<List<InstalledApp>> = flow { emit(apps) }

        override suspend fun updateApp(app: InstalledApp) {
            updatedApps += app
            apps = apps.map { if (it.packageName == app.packageName) app else it }
        }

        override suspend fun checkForUpdatesWithReleases(
            packageName: String,
            releases: List<zed.rainxch.core.domain.model.account.github.GithubRelease>,
        ): Boolean = false

        override suspend fun checkForUpdatesResult(
            packageName: String,
            demand: TaskDemand?,
            userInitiated: Boolean,
        ): zed.rainxch.core.domain.model.update.UpdateCheckResult =
            zed.rainxch.core.domain.model.update.UpdateCheckResult(
                zed.rainxch.core.domain.model.update.UpdateAvailability.UpToDate,
                zed.rainxch.core.domain.model.update.UpdateReason.UP_TO_DATE,
            )

        override suspend fun checkForUpdatesWithReleasesResult(
            packageName: String,
            releases: List<zed.rainxch.core.domain.model.account.github.GithubRelease>,
        ): zed.rainxch.core.domain.model.update.UpdateCheckResult =
            zed.rainxch.core.domain.model.update.UpdateCheckResult(
                zed.rainxch.core.domain.model.update.UpdateAvailability.UpToDate,
                zed.rainxch.core.domain.model.update.UpdateReason.UP_TO_DATE,
            )

        override suspend fun recordRefreshedRelease(
            packageName: String,
            release: zed.rainxch.core.domain.model.account.github.GithubRelease,
            asset: zed.rainxch.core.domain.model.account.github.GithubAsset,
        ): RefreshedReleaseResult = RefreshedReleaseResult.NotTracked

        override suspend fun setPendingInstallFilePath(
            packageName: String,
            path: String?,
            version: String?,
            assetName: String?,
        ) {
            pendingPathWrites += path
        }

        override suspend fun discardParkedInstall(
            packageName: String,
            expectedPath: String?,
        ): ParkedInstallDisposal {
            discardCalls += DiscardCall(packageName, expectedPath)
            cleanupLog += "discard:$packageName:${expectedPath ?: "none"}"
            return discardOutcome
        }

        override suspend fun stageInstall(
            packageName: String,
            path: String,
            version: String?,
            assetName: String?,
            releaseId: Long?,
            assetId: Long?,
            releasePublishedAt: String?,
            assetDigest: String?,
            versionCode: Long?,
        ) = Unit

        override fun getAppsWithUpdates(): Flow<List<InstalledApp>> = emptyFlow()

        override fun getUpdateCount(): Flow<Int> = flowOf(0)

        override suspend fun getAppByPackage(packageName: String): InstalledApp? =
            apps.find { it.packageName == packageName }

        override suspend fun getAppByRepoId(repoId: Long): InstalledApp? = null

        override fun getAppByRepoIdAsFlow(repoId: Long): Flow<InstalledApp?> = flowOf(null)

        override suspend fun getAppsByRepoId(repoId: Long): List<InstalledApp> = emptyList()

        override fun getAppsByRepoIdAsFlow(repoId: Long): Flow<List<InstalledApp>> = emptyFlow()

        override suspend fun isAppInstalled(repoId: Long): Boolean = false

        override suspend fun saveInstalledApp(app: InstalledApp) = Unit

        override suspend fun deleteInstalledApp(packageName: String) {
            deletedPackages += packageName
            cleanupLog += "delete:$packageName"
            apps = apps.filterNot { it.packageName == packageName }
        }

        override suspend fun checkForUpdates(
            packageName: String,
            demand: TaskDemand?,
            userInitiated: Boolean,
        ): Boolean = false

        override suspend fun checkAllForUpdates(
            demand: TaskDemand,
            userInitiated: Boolean,
        ) = Unit

        override suspend fun updateAppVersion(
            packageName: String,
            newTag: String,
            newReleaseId: Long?,
            newAssetId: Long?,
            newAssetDigest: String?,
            newReleasePublishedAt: String?,
            newAssetName: String?,
            newAssetUrl: String?,
            newVersionName: String,
            newVersionCode: Long,
            signingFingerprint: String?,
            isPendingInstall: Boolean,
            pendingInstallFilePath: String?,
            startedAt: Long,
        ) = Unit

        override suspend fun clearInstallBinding(packageName: String) = Unit

        override suspend fun updateInstalledVersion(
            packageName: String,
            installedVersion: String,
            installedVersionName: String?,
            installedVersionCode: Long,
            isUpdateAvailable: Boolean,
        ) = Unit

        override suspend fun updateSigningFingerprint(
            packageName: String,
            signingFingerprint: String,
        ) = Unit

        override suspend fun updatePendingStatus(packageName: String, isPending: Boolean) {
            pendingStatusWrites += packageName to isPending
        }

        override suspend fun setIncludePreReleases(packageName: String, enabled: Boolean) = Unit

        override suspend fun setUpdateCheckEnabled(packageName: String, enabled: Boolean) = Unit

        override suspend fun setAssetFilter(
            packageName: String,
            regex: String?,
            fallbackToOlderReleases: Boolean,
        ) = Unit

        override suspend fun setDetectAssetRebuildsInRelease(
            packageName: String,
            enabled: Boolean,
        ) = Unit

        override suspend fun setPreferredVariant(
            packageName: String,
            variant: String?,
            tokens: String?,
            glob: String?,
            pickedIndex: Int?,
            siblingCount: Int?,
        ) = Unit

        override suspend fun clearPreferredVariant(packageName: String) = Unit

        override suspend fun setSkippedReleaseTag(packageName: String, tag: String?) = Unit

        override fun getAppsWithSkippedReleaseTag(): Flow<List<InstalledApp>> = emptyFlow()

        override suspend fun previewMatchingAssets(
            owner: String,
            repo: String,
            regex: String?,
            includePreReleases: Boolean,
            fallbackToOlderReleases: Boolean,
        ): MatchingPreview = error("previewMatchingAssets is not part of the sync path")

        override suspend fun <R> executeInTransaction(block: suspend () -> R): R {
            val result = block()
            cleanupLog += "commit"
            return result
        }
    }
}

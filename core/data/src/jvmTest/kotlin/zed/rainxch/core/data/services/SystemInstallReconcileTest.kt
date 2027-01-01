package zed.rainxch.core.data.services

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.data.download.AssetSourceRefetcher
import zed.rainxch.core.data.dto.GithubDeviceTokenSuccessDto
import zed.rainxch.core.data.scheduling.FakeTokenStore
import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.model.apk.ApkPackageInfo
import zed.rainxch.core.domain.model.installation.DownloadProgress
import zed.rainxch.core.domain.model.installation.InstallSource
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.installation.ParkedInstallDisposal
import zed.rainxch.core.domain.model.installation.SystemPackageInfo
import zed.rainxch.core.domain.model.installation.settleInstallFromEvent
import zed.rainxch.core.domain.model.installation.stageInstall
import zed.rainxch.core.domain.model.system.SystemArchitecture
import zed.rainxch.core.domain.network.AssetIdentity
import zed.rainxch.core.domain.network.DigestVerifier
import zed.rainxch.core.domain.network.Downloader
import zed.rainxch.core.domain.repository.InstalledAppsRepository
import zed.rainxch.core.domain.system.DownloadSpec
import zed.rainxch.core.domain.system.DownloadStage
import zed.rainxch.core.domain.system.InstallFailedException
import zed.rainxch.core.domain.system.InstallFailureReason
import zed.rainxch.core.domain.system.InstallOutcome
import zed.rainxch.core.domain.system.InstallPolicy
import zed.rainxch.core.domain.system.Installer
import zed.rainxch.core.domain.system.InstallerInfoExtractor
import zed.rainxch.core.domain.system.MultiSourceDownloader
import zed.rainxch.core.domain.system.PackageMonitor
import zed.rainxch.core.domain.system.PendingInstallNotice
import zed.rainxch.core.domain.system.PendingInstallNotifier
import zed.rainxch.core.domain.system.SystemInstallReconcileOutcome
import zed.rainxch.core.domain.system.SystemInstallSerializer
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

// HO-1 core: the ON_RESUME reconciliation entry for system-delegated installs.
class SystemInstallReconcileTest {
    @Test
    fun target_version_installed_settles_pending_row_and_cleans_parked_apk() =
        runBlocking {
            withFixture { file, repo, monitor, serializer, notifier, orchestrator ->
                repo.apps[PKG] = pendingApp(file)
                monitor.info = SystemPackageInfo(PKG, "3.4.1", 3041L, isInstalled = true, signingFingerprint = null)

                val result = orchestrator.reconcilePendingSystemInstalls()

                assertEquals(listOf(PKG), result.settledPackages)
                assertTrue(result.changed)
                val row = repo.apps[PKG]!!
                assertFalse(row.isPendingInstall)
                assertNull(row.pendingInstallStartedAt)
                assertNull(row.pendingInstallFilePath)
                assertNull(row.pendingInstallVersion)
                assertEquals(listOf(PKG), repo.settlementWrites.map { it.packageName })
                assertEquals(listOf(PKG), serializer.releaseCalls)
                assertTrue(PKG in notifier.cleared)
                assertFalse(file.exists(), "a successfully settled parked APK must be deleted")

                val second = orchestrator.reconcilePendingSystemInstalls()
                assertTrue(second.items.isEmpty(), "a settled package is no longer a pending candidate")
                assertEquals(1, repo.settlementWrites.size, "settlement must be idempotent")
                assertEquals(1, serializer.releaseCalls.size)
            }
        }

    @Test
    fun cancelled_install_releases_gate_returns_parked_and_keeps_apk() =
        runBlocking {
            withFixture { file, repo, monitor, serializer, notifier, orchestrator ->
                repo.apps[PKG] = pendingApp(file)
                monitor.info = SystemPackageInfo(PKG, "3.4.0", 3040L, isInstalled = true, signingFingerprint = null)

                val result = orchestrator.reconcilePendingSystemInstalls()

                assertEquals(listOf(PKG), result.returnedToParkedPackages)
                assertTrue(result.changed)
                val row = repo.apps[PKG]!!
                assertTrue(row.isPendingInstall, "the row stays parked, not marked installed")
                assertNull(row.pendingInstallStartedAt, "the hand-off marker is cleared")
                assertEquals(file.absolutePath, row.pendingInstallFilePath)
                assertEquals("v3.4.1", row.pendingInstallVersion)
                assertTrue(file.exists(), "the downloaded parked APK must never be deleted on cancellation")
                assertTrue(repo.settlementWrites.isEmpty())
                assertEquals(listOf(PKG), serializer.releaseCalls)
                assertNull(serializer.held)

                val second = orchestrator.reconcilePendingSystemInstalls()
                assertEquals(SystemInstallReconcileOutcome.STILL_PENDING, second.itemFor(PKG)?.outcome)
                assertEquals(1, serializer.releaseCalls.size, "a parked row must not be released twice")
                assertTrue(file.exists())
            }
        }

    @Test
    fun not_installed_package_releases_gate_and_returns_parked() =
        runBlocking {
            withFixture { file, repo, monitor, serializer, _, orchestrator ->
                repo.apps[PKG] = pendingApp(file)
                monitor.info = null

                val result = orchestrator.reconcilePendingSystemInstalls()

                assertEquals(listOf(PKG), result.returnedToParkedPackages)
                assertNull(repo.apps[PKG]!!.pendingInstallStartedAt)
                assertTrue(repo.apps[PKG]!!.isPendingInstall)
                assertTrue(file.exists())
                assertEquals(listOf(PKG), serializer.releaseCalls)
            }
        }

    @Test
    fun undetermined_system_query_does_not_mutate_or_release_the_gate() =
        runBlocking {
            withFixture { file, repo, monitor, serializer, _, orchestrator ->
                repo.apps[PKG] = pendingApp(file)
                monitor.failure = IOException("package manager unavailable")

                val result = orchestrator.reconcilePendingSystemInstalls()

                assertEquals(SystemInstallReconcileOutcome.STILL_PENDING, result.itemFor(PKG)?.outcome)
                assertTrue(repo.updatedApps.isEmpty())
                assertTrue(repo.settlementWrites.isEmpty())
                assertTrue(serializer.releaseCalls.isEmpty())
                assertTrue(file.exists())
                assertTrue(repo.apps[PKG]!!.pendingInstallStartedAt != null)
            }
        }

    @Test
    fun parked_row_never_handed_to_the_system_is_left_untouched() =
        runBlocking {
            withFixture { file, repo, monitor, serializer, _, orchestrator ->
                repo.apps[PKG] = pendingApp(file, startedAt = null)
                monitor.info = SystemPackageInfo(PKG, "3.4.0", 3040L, isInstalled = true, signingFingerprint = null)

                val result = orchestrator.reconcilePendingSystemInstalls()

                assertEquals(SystemInstallReconcileOutcome.STILL_PENDING, result.itemFor(PKG)?.outcome)
                assertTrue(repo.updatedApps.isEmpty())
                assertTrue(serializer.releaseCalls.isEmpty())
                assertTrue(file.exists())
                assertNull(repo.apps[PKG]!!.pendingInstallStartedAt)
            }
        }

    @Test
    fun ordinary_install_pending_path_is_not_touched_while_installer_is_in_flight_then_rolls_back() =
        runBlocking {
            withFixture(
                installer = SuspendingTestInstaller(),
                prepareOldApp = true,
            ) { file, repo, monitor, serializer, notifier, orchestrator, installer ->
                orchestrator.enqueue(spec(InstallPolicy.DeferUntilUserAction))
                withTimeout(5_000L) {
                    orchestrator.downloads.first { it[PKG]?.stage == DownloadStage.AwaitingInstall }
                }
                val installerJob = launch(Dispatchers.Default) { orchestrator.installPending(PKG) }
                withTimeout(5_000L) { installer.started.await() }

                assertEquals(
                    DownloadStage.Installing,
                    orchestrator.downloads.value
                        .getValue(PKG)
                        .stage,
                )
                monitor.info = SystemPackageInfo(PKG, "3.4.0", 3040L, isInstalled = true, signingFingerprint = null)

                val duringInstall = orchestrator.reconcilePendingSystemInstalls()
                assertEquals(SystemInstallReconcileOutcome.STILL_PENDING, duringInstall.itemFor(PKG)?.outcome)
                assertEquals(0, monitor.queries, "an in-flight install must not query the system or release the gate")
                assertTrue(serializer.releaseCalls.isEmpty())
                assertTrue(file.exists())
                assertTrue(repo.apps[PKG]!!.pendingInstallStartedAt != null)

                installer.gate.complete(Unit)
                installerJob.join()

                val entryAfterInstall = orchestrator.downloads.value.getValue(PKG)
                assertEquals(DownloadStage.Completed, entryAfterInstall.stage)
                assertEquals(InstallOutcome.DELEGATED_TO_SYSTEM, entryAfterInstall.installOutcome)

                val rolledBack = orchestrator.reconcilePendingSystemInstalls()
                assertEquals(listOf(PKG), rolledBack.returnedToParkedPackages)
                val entry = orchestrator.downloads.value.getValue(PKG)
                assertEquals(DownloadStage.AwaitingInstall, entry.stage)
                assertNull(entry.installOutcome)
                assertTrue(file.exists(), "the parked APK stays on disk for a retry")
                assertNull(repo.apps[PKG]!!.pendingInstallStartedAt)
                assertTrue(repo.updatedApps.isNotEmpty())
                assertEquals(listOf(PKG), serializer.releaseCalls)
            }
        }

    @Test
    fun always_install_delegated_entry_settles_when_target_is_installed() =
        runBlocking {
            withFixture(prepareOldApp = true) { file, repo, monitor, serializer, notifier, orchestrator ->
                monitor.info = SystemPackageInfo(PKG, "3.4.1", 3041L, isInstalled = true, signingFingerprint = null)
                orchestrator.enqueue(spec(InstallPolicy.AlwaysInstall))
                withTimeout(5_000L) {
                    orchestrator.downloads.first {
                        it[PKG]?.stage == DownloadStage.Completed &&
                            it[PKG]?.installOutcome == InstallOutcome.DELEGATED_TO_SYSTEM
                    }
                }
                assertTrue(repo.apps[PKG]!!.pendingInstallStartedAt != null)

                val result = orchestrator.reconcilePendingSystemInstalls()

                assertEquals(listOf(PKG), result.settledPackages)
                val entry = orchestrator.downloads.value.getValue(PKG)
                assertEquals(DownloadStage.Completed, entry.stage)
                assertEquals(InstallOutcome.COMPLETED, entry.installOutcome)
                assertFalse(repo.apps[PKG]!!.isPendingInstall)
                assertFalse(file.exists(), "the parked APK of the delegated install is cleaned on success")
                assertEquals(listOf(PKG), serializer.releaseCalls)
                assertTrue(PKG in notifier.cleared)

                val second = orchestrator.reconcilePendingSystemInstalls()
                assertTrue(second.items.isEmpty())
                assertEquals(1, serializer.releaseCalls.size)
            }
        }

    @Test
    fun always_install_delegated_entry_rolls_back_to_parked_on_cancel() =
        runBlocking {
            withFixture(prepareOldApp = true) { file, repo, monitor, serializer, _, orchestrator ->
                monitor.info = SystemPackageInfo(PKG, "3.4.0", 3040L, isInstalled = true, signingFingerprint = null)
                orchestrator.enqueue(spec(InstallPolicy.AlwaysInstall))
                withTimeout(5_000L) {
                    orchestrator.downloads.first {
                        it[PKG]?.stage == DownloadStage.Completed &&
                            it[PKG]?.installOutcome == InstallOutcome.DELEGATED_TO_SYSTEM
                    }
                }

                val result = orchestrator.reconcilePendingSystemInstalls()

                assertEquals(listOf(PKG), result.returnedToParkedPackages)
                val entry = orchestrator.downloads.value.getValue(PKG)
                assertEquals(DownloadStage.AwaitingInstall, entry.stage)
                assertNull(entry.installOutcome)
                val row = repo.apps[PKG]!!
                assertTrue(row.isPendingInstall)
                assertNull(row.pendingInstallStartedAt)
                assertEquals(file.absolutePath, row.pendingInstallFilePath, "the rollback must persist the parked path")
                assertEquals("v3.4.1", row.pendingInstallVersion)
                assertEquals("app.apk", row.pendingInstallAssetName)
                assertTrue(file.exists(), "the parked APK must survive the rollback")
                assertEquals(listOf(PKG), serializer.releaseCalls)

                val second = orchestrator.reconcilePendingSystemInstalls()
                assertEquals(SystemInstallReconcileOutcome.STILL_PENDING, second.itemFor(PKG)?.outcome)
                assertEquals(1, serializer.releaseCalls.size)
                assertTrue(file.exists())
            }
        }

    @Test
    fun a_failure_reported_after_the_entry_is_gone_is_kept_with_the_waiting_file() =
        runBlocking {
            withFixture { file, repo, _, _, _, orchestrator ->
                repo.apps[PKG] = pendingApp(file)

                orchestrator.reportInstallFailure(PKG, InstallFailureReason.STORAGE, "no space")

                val entry = orchestrator.downloads.value.getValue(PKG)
                assertEquals(DownloadStage.Failed, entry.stage)
                assertEquals(InstallFailureReason.STORAGE, entry.installFailureReason)
                assertEquals("v3.4.1", entry.releaseTag)
                assertEquals(file.absolutePath, entry.filePath)
                val row = repo.apps[PKG]!!
                assertTrue(row.isPendingInstall)
                assertNull(row.pendingInstallStartedAt)
                assertTrue(file.exists())

                val outcome = orchestrator.installPending(PKG)

                assertEquals(InstallOutcome.DELEGATED_TO_SYSTEM, outcome)
                assertNull(
                    orchestrator.downloads.value
                        .getValue(PKG)
                        .installFailureReason,
                    "a new try starts clean",
                )
            }
        }

    @Test
    fun a_failure_of_a_file_newer_than_the_offer_does_not_take_the_offers_link() =
        runBlocking {
            withFixture { file, repo, _, _, _, orchestrator ->
                repo.apps[PKG] = pendingApp(file).copy(latestVersion = "v3.4.0", latestAssetId = 6L)

                orchestrator.reportInstallFailure(PKG, InstallFailureReason.STORAGE, "no space")

                val entry = orchestrator.downloads.value.getValue(PKG)
                assertEquals("v3.4.1", entry.releaseTag)
                assertEquals("", entry.downloadUrl)
                assertEquals(0L, entry.assetSize)
            }
        }

    @Test
    fun a_cancelled_install_waits_again_without_an_error() =
        runBlocking {
            withFixture { file, repo, _, _, _, orchestrator ->
                repo.apps[PKG] = pendingApp(file)

                orchestrator.reportInstallCancelled(PKG)

                assertTrue(orchestrator.downloads.value.isEmpty())
                val row = repo.apps[PKG]!!
                assertTrue(row.isPendingInstall)
                assertNull(row.pendingInstallStartedAt)
                assertTrue(file.exists())
            }
        }

    @Test
    fun an_install_from_the_library_that_fails_at_once_keeps_its_reason() =
        runBlocking {
            val blocked =
                object : BaseTestInstaller() {
                    override suspend fun install(
                        filePath: String,
                        extOrMime: String,
                        allowUserActionPrompt: Boolean,
                    ): InstallOutcome = throw InstallFailedException(InstallFailureReason.BLOCKED, "blocked")
                }
            withFixture(installer = blocked) { file, repo, _, _, _, orchestrator ->
                repo.apps[PKG] = pendingApp(file, startedAt = null)

                assertNull(orchestrator.installPending(PKG))

                val entry = orchestrator.downloads.value.getValue(PKG)
                assertEquals(DownloadStage.Failed, entry.stage)
                assertEquals(InstallFailureReason.BLOCKED, entry.installFailureReason)
                assertNull(repo.apps[PKG]!!.pendingInstallStartedAt)
                assertTrue(file.exists())
            }
        }

    @Test
    fun always_install_alias_key_background_run_install_adopts_new_and_updates_existing_app() =
        runBlocking {
            val completedInstaller =
                object : BaseTestInstaller() {
                    override suspend fun install(
                        filePath: String,
                        extOrMime: String,
                        allowUserActionPrompt: Boolean,
                    ): InstallOutcome = InstallOutcome.COMPLETED

                    override fun getApkInfoExtractor(): InstallerInfoExtractor =
                        object : InstallerInfoExtractor {
                            override suspend fun extractPackageInfo(filePath: String): ApkPackageInfo =
                                ApkPackageInfo(
                                    packageName = "com.zed.app",
                                    versionName = "2.0.0",
                                    versionCode = 200L,
                                    appName = "Zed App",
                                    signingFingerprint = "fp-1",
                                )
                        }
                }
            withFixture(installer = completedInstaller, prepareOldApp = false) { _, repo, _, _, _, orchestrator ->
                val aliasSpec =
                    spec(InstallPolicy.AlwaysInstall).copy(
                        packageName = "zed/app",
                        repoOwner = "zed",
                        repoName = "app",
                        releaseTag = "v2.0.0",
                    )
                orchestrator.enqueue(aliasSpec)
                withTimeout(5_000L) {
                    orchestrator.downloads.first {
                        it["zed/app"]?.stage == DownloadStage.Completed &&
                            it["zed/app"]?.installOutcome == InstallOutcome.COMPLETED
                    }
                }

                val adopted = repo.apps["com.zed.app"]
                assertTrue(adopted != null, "runInstall AlwaysInstall must adopt untracked alias install into DB")
                assertFalse(adopted.isPendingInstall)
                assertFalse(adopted.isUpdateAvailable)
                assertEquals("v2.0.0", adopted.installedVersion)

                // Subsequent reinstall/update via alias key must also update the existing DB row.
                orchestrator.dismiss("zed/app")
                repo.apps["com.zed.app"] = adopted.copy(installedVersion = "v1.0.0", isUpdateAvailable = true)
                orchestrator.enqueue(aliasSpec.copy(releaseTag = "v2.1.0"))
                withTimeout(5_000L) {
                    orchestrator.downloads.first {
                        it["zed/app"]?.stage == DownloadStage.Completed &&
                            it["zed/app"]?.releaseTag == "v2.1.0"
                    }
                }
                val updated = repo.apps["com.zed.app"]!!
                assertEquals("v2.1.0", updated.installedVersion)
                assertFalse(updated.isPendingInstall)
                assertFalse(updated.isUpdateAvailable)
            }
        }

    @Test
    fun reconcile_merges_alias_key_into_real_package_single_pass_when_real_package_sorts_first() =
        runBlocking {
            val zedInstaller =
                object : BaseTestInstaller() {
                    override suspend fun install(
                        filePath: String,
                        extOrMime: String,
                        allowUserActionPrompt: Boolean,
                    ): InstallOutcome = InstallOutcome.DELEGATED_TO_SYSTEM

                    override fun getApkInfoExtractor(): InstallerInfoExtractor =
                        object : InstallerInfoExtractor {
                            override suspend fun extractPackageInfo(filePath: String): ApkPackageInfo =
                                ApkPackageInfo(
                                    packageName = "com.zed.app",
                                    versionName = "3.4.1",
                                    versionCode = 3041L,
                                    appName = "Zed App",
                                    signingFingerprint = null,
                                )
                        }
                }
            withFixture(installer = zedInstaller, prepareOldApp = false) { file, repo, monitor, serializer, _, orchestrator ->
                // "com.zed.app" sorts lexicographically BEFORE "zed/app".
                monitor.info = SystemPackageInfo("com.zed.app", "3.4.1", 3041L, isInstalled = true, signingFingerprint = null)
                val aliasSpec =
                    spec(InstallPolicy.AlwaysInstall).copy(
                        packageName = "zed/app",
                        repoOwner = "zed",
                        repoName = "app",
                    )
                orchestrator.enqueue(aliasSpec)
                withTimeout(5_000L) {
                    orchestrator.downloads.first {
                        it["zed/app"]?.stage == DownloadStage.Completed &&
                            it["zed/app"]?.installOutcome == InstallOutcome.DELEGATED_TO_SYSTEM
                    }
                }
                assertTrue(repo.apps["com.zed.app"]?.isPendingInstall == true)
                assertEquals("com.zed.app", serializer.held, "the system reports the result by package")

                val result = orchestrator.reconcilePendingSystemInstalls()

                assertEquals(listOf("com.zed.app"), result.settledPackages)
                assertEquals(1, result.items.size, "Alias key must be merged into realPkg for single-pass reconcile")
                assertFalse(repo.apps["com.zed.app"]!!.isPendingInstall)
                assertNull(orchestrator.downloads.value["zed/app"], "Settled alias entry must be dismissed from memory")
                assertFalse(file.exists(), "Parked APK must be deleted once on settlement")
                assertTrue("com.zed.app" in serializer.releaseCalls)
                assertTrue("zed/app" in serializer.releaseCalls)
            }
        }

    @Test
    fun sameVersionCodeCancelReturnsToParkedInsteadOfSettling() =
        runBlocking {
            withFixture { file, repo, monitor, _, _, orchestrator ->
                val parked =
                    baseApp().copy(
                        installedVersion = "testbuild-all-prs-20261211",
                        installedVersionName = "1.9.4",
                        installedVersionCode = 23L,
                        installedAssetDigest = "sha256:cba06b5736faf67e54b07b561eae94395e774c517a7d910a54369e1263ccfbd4",
                        latestVersion = "testbuild-all-prs-20261218",
                        latestVersionCode = 23L,
                        isPendingInstall = true,
                        pendingInstallFilePath = file.absolutePath,
                        pendingInstallVersion = "testbuild-all-prs-20261218",
                        pendingInstallAssetName = "androidApp-debug.apk",
                        pendingInstallAssetDigest = "sha256:11507a0e2f5e69d5dfa40a62a1bd7b6ee57e6bcd85c67c9b8431b36fff21c437",
                        pendingInstallVersionCode = 23L,
                        pendingInstallStartedAt = 5_000L,
                    )
                repo.apps[PKG] = parked
                monitor.info =
                    SystemPackageInfo(
                        packageName = PKG,
                        versionName = "1.9.4",
                        versionCode = 23L,
                        isInstalled = true,
                        signingFingerprint = null,
                        lastUpdateTime = 1_000L,
                    )

                val result = orchestrator.reconcilePendingSystemInstalls()

                assertEquals(listOf(PKG), result.returnedToParkedPackages)
                assertTrue(result.settledPackages.isEmpty())
                val updated = repo.apps[PKG]!!
                assertTrue(updated.isPendingInstall)
                assertNull(updated.pendingInstallStartedAt)
                assertEquals("testbuild-all-prs-20261211", updated.installedVersion)
                assertTrue(file.exists(), "Cancelled same-versionCode install must keep parked APK")
            }
        }

    @Test
    fun downgradeCancelReturnsToParkedInsteadOfSettling() =
        runBlocking {
            withFixture { file, repo, monitor, _, _, orchestrator ->
                val parked =
                    baseApp().copy(
                        installedVersion = "v2.5.0",
                        installedVersionName = "2.5.0",
                        installedVersionCode = 25L,
                        latestVersion = "v2.5.0",
                        latestVersionCode = 25L,
                        isPendingInstall = true,
                        pendingInstallFilePath = file.absolutePath,
                        pendingInstallVersion = "v2.3.0",
                        pendingInstallAssetName = "app-2.3.0.apk",
                        pendingInstallVersionCode = 23L,
                        pendingInstallStartedAt = 5_000L,
                    )
                repo.apps[PKG] = parked
                monitor.info =
                    SystemPackageInfo(
                        packageName = PKG,
                        versionName = "2.5.0",
                        versionCode = 25L,
                        isInstalled = true,
                        signingFingerprint = null,
                        lastUpdateTime = 1_000L,
                    )

                val result = orchestrator.reconcilePendingSystemInstalls()

                assertEquals(listOf(PKG), result.returnedToParkedPackages)
                assertTrue(result.settledPackages.isEmpty())
                val updated = repo.apps[PKG]!!
                assertTrue(updated.isPendingInstall)
                assertNull(updated.pendingInstallStartedAt)
                assertEquals("v2.5.0", updated.installedVersion)
                assertTrue(file.exists(), "Cancelled downgrade install must keep parked APK")
            }
        }

    @Test
    fun completedSilentInstallPromotesIdentityAndDiscardsParkedApk() =
        runBlocking {
            val completedInstaller =
                object : BaseTestInstaller() {
                    override suspend fun install(
                        filePath: String,
                        extOrMime: String,
                        allowUserActionPrompt: Boolean,
                    ): InstallOutcome = InstallOutcome.COMPLETED

                    override fun getApkInfoExtractor(): InstallerInfoExtractor =
                        object : InstallerInfoExtractor {
                            override suspend fun extractPackageInfo(filePath: String): ApkPackageInfo =
                                ApkPackageInfo(
                                    packageName = PKG,
                                    versionName = "1.9.4",
                                    versionCode = 23L,
                                    appName = "App",
                                    signingFingerprint = null,
                                )
                        }
                }
            withFixture(installer = completedInstaller) { file, repo, _, _, notifier, orchestrator ->
                repo.apps[PKG] =
                    baseApp().copy(
                        installedVersion = "testbuild-all-prs-20261211",
                        installedVersionName = "1.9.4",
                        installedVersionCode = 23L,
                        installedAssetDigest = "sha256:cba06b5736faf67e54b07b561eae94395e774c517a7d910a54369e1263ccfbd4",
                        latestVersion = "testbuild-all-prs-20261218",
                        latestVersionCode = 23L,
                        latestAssetDigest = "sha256:11507a0e2f5e69d5dfa40a62a1bd7b6ee57e6bcd85c67c9b8431b36fff21c437",
                        isPendingInstall = true,
                        pendingInstallFilePath = file.absolutePath,
                        pendingInstallVersion = "testbuild-all-prs-20261218",
                        pendingInstallAssetName = "androidApp-debug.apk",
                        pendingInstallReleaseId = 99L,
                        pendingInstallAssetId = 7L,
                        pendingInstallAssetDigest = "sha256:11507a0e2f5e69d5dfa40a62a1bd7b6ee57e6bcd85c67c9b8431b36fff21c437",
                        pendingInstallVersionCode = 23L,
                        pendingInstallStartedAt = null,
                    )

                val outcome = orchestrator.installPending(PKG)

                assertEquals(InstallOutcome.COMPLETED, outcome)
                val settled = repo.apps[PKG]!!
                assertFalse(settled.isPendingInstall)
                assertEquals("testbuild-all-prs-20261218", settled.installedVersion)
                assertEquals("sha256:11507a0e2f5e69d5dfa40a62a1bd7b6ee57e6bcd85c67c9b8431b36fff21c437", settled.installedAssetDigest)
                assertNull(settled.pendingInstallReleaseId)
                assertNull(settled.pendingInstallAssetDigest)
                assertNull(settled.pendingInstallStartedAt)
                assertNull(settled.pendingInstallVersionCode)
                assertNull(settled.pendingInstallFilePath)
                assertTrue(PKG in repo.discardWrites, "COMPLETED install must discard parked APK")
                assertFalse(file.exists(), "Parked APK must be deleted from disk after COMPLETED install")
                assertTrue(PKG in notifier.cleared)
            }
        }

    private suspend fun withFixture(
        installer: Installer? = null,
        prepareOldApp: Boolean = false,
        block: suspend (
            file: File,
            repo: ReconcileTestRepository,
            monitor: TestPackageMonitor,
            serializer: RecordingSerializer,
            notifier: RecordingPendingInstallNotifier,
            orchestrator: DefaultDownloadOrchestrator,
        ) -> Unit,
    ) {
        withFixture(installer, prepareOldApp) { file, repo, monitor, serializer, notifier, orchestrator, _ ->
            block(file, repo, monitor, serializer, notifier, orchestrator)
        }
    }

    private suspend fun withFixture(
        installer: Installer? = null,
        prepareOldApp: Boolean = false,
        block: suspend (
            file: File,
            repo: ReconcileTestRepository,
            monitor: TestPackageMonitor,
            serializer: RecordingSerializer,
            notifier: RecordingPendingInstallNotifier,
            orchestrator: DefaultDownloadOrchestrator,
            installer: SuspendingTestInstaller,
        ) -> Unit,
    ) {
        val root = Files.createTempDirectory("komi-reconcile-test").toFile()
        val file = File(root, "app.apk").apply { writeBytes(ByteArray(16)) }
        val repo = ReconcileTestRepository()
        val monitor = TestPackageMonitor()
        val serializer = RecordingSerializer()
        val notifier = RecordingPendingInstallNotifier()
        val suspendingInstaller = (installer as? SuspendingTestInstaller) ?: SuspendingTestInstaller()
        val actualInstaller = installer ?: BaseTestInstaller()
        if (prepareOldApp) {
            repo.apps[PKG] = installedApp()
        }
        val orchestrator =
            orchestrator(
                repo = repo,
                monitor = monitor,
                serializer = serializer,
                installer = actualInstaller,
                notifier = notifier,
                filePath = file.absolutePath,
                scope = CoroutineScope(currentCoroutineContext()),
            )
        try {
            block(file, repo, monitor, serializer, notifier, orchestrator, suspendingInstaller)
        } finally {
            root.deleteRecursively()
        }
    }

    @Suppress("LongParameterList")
    private fun orchestrator(
        repo: ReconcileTestRepository,
        monitor: TestPackageMonitor,
        serializer: RecordingSerializer,
        installer: Installer,
        notifier: RecordingPendingInstallNotifier,
        filePath: String,
        scope: CoroutineScope,
    ): DefaultDownloadOrchestrator =
        DefaultDownloadOrchestrator(
            downloader = TestDownloader(filePath),
            multiSourceDownloader = TestMultiSourceDownloader,
            assetSourceRefetcher = StubAssetSourceRefetcher,
            digestVerifier = TestDigestVerifier,
            installer = installer,
            installedAppsRepository = repo,
            pendingInstallNotifier = notifier,
            appScope = scope,
            systemInstallSerializer = serializer,
            tokenStore = FakeTokenStore(),
            packageMonitor = monitor,
        )

    private fun spec(policy: InstallPolicy): DownloadSpec =
        DownloadSpec(
            packageName = PKG,
            repoOwner = "acme",
            repoName = "app",
            repoId = 4242L,
            asset =
                GithubAsset(
                    id = 7L,
                    name = "app.apk",
                    contentType = "application/vnd.android.package-archive",
                    size = 1_000L,
                    downloadUrl = "https://github.com/acme/app/releases/download/v3.4.1/app.apk",
                    digest = null,
                ),
            displayAppName = "App",
            installPolicy = policy,
            releaseTag = "v3.4.1",
            releaseId = 99L,
        )

    private fun baseApp() =
        InstalledApp(
            packageName = PKG,
            repoId = 4242L,
            repoName = "app",
            repoOwner = "acme",
            repoOwnerAvatarUrl = "",
            repoDescription = null,
            primaryLanguage = null,
            repoUrl = "https://github.com/acme/app",
            installedVersion = "v3.4.0",
            installedAssetName = "app.apk",
            installedAssetUrl = "https://github.com/acme/app/releases/download/v3.4.0/app.apk",
            latestVersion = "v3.4.1",
            latestAssetName = "app.apk",
            latestAssetUrl = "https://github.com/acme/app/releases/download/v3.4.1/app.apk",
            latestAssetSize = 1_000L,
            latestReleaseId = 99L,
            latestAssetId = 7L,
            latestAssetDigest = "sha256:11507a0e2f5e69d5dfa40a62a1bd7b6ee57e6bcd85c67c9b8431b36fff21c437",
            appName = "App",
            installSource = InstallSource.THIS_APP,
            installedAt = 0L,
            lastCheckedAt = 0L,
            lastUpdatedAt = 0L,
            isUpdateAvailable = true,
            signingFingerprint = null,
            systemArchitecture = "UNKNOWN",
            fileExtension = "apk",
            installedVersionName = "3.4.0",
            installedVersionCode = 3040L,
            latestVersionName = "3.4.1",
            latestVersionCode = 3041L,
        )

    private fun installedApp() = baseApp()

    private fun pendingApp(
        file: File,
        startedAt: Long? = 1_000L,
    ) = baseApp().copy(
        isPendingInstall = true,
        installedVersion = "v3.4.0",
        installedVersionName = "3.4.0",
        installedVersionCode = 3040L,
        pendingInstallFilePath = file.absolutePath,
        pendingInstallVersion = "v3.4.1",
        pendingInstallAssetName = "app.apk",
        pendingInstallReleaseId = 99L,
        pendingInstallAssetId = 7L,
        pendingInstallAssetDigest = "sha256:11507a0e2f5e69d5dfa40a62a1bd7b6ee57e6bcd85c67c9b8431b36fff21c437",
        pendingInstallStartedAt = startedAt,
        pendingInstallVersionCode = 3041L,
    )

    private companion object {
        const val PKG = "com.example.reconcile"
    }
}

private data class SettlementWrite(
    val packageName: String,
    val tag: String,
    val versionName: String,
    val versionCode: Long,
)

private class ReconcileTestRepository(
    private val base: FakeInstalledAppsRepository = FakeInstalledAppsRepository(),
) : InstalledAppsRepository by base {
    val apps = linkedMapOf<String, InstalledApp>()
    val updatedApps = mutableListOf<InstalledApp>()
    val settlementWrites = mutableListOf<SettlementWrite>()
    val discardWrites = mutableListOf<String>()
    val handoffWrites = mutableListOf<Long>()

    override fun getAllInstalledApps(): Flow<List<InstalledApp>> = flowOf(apps.values.toList())

    override suspend fun getAppByPackage(packageName: String): InstalledApp? = apps[packageName]

    override suspend fun saveInstalledApp(app: InstalledApp) {
        apps[app.packageName] = app
    }

    override suspend fun deleteInstalledApp(packageName: String) {
        apps.remove(packageName)
    }

    override suspend fun updateApp(app: InstalledApp) {
        apps[app.packageName] = app
        updatedApps += app
    }

    override suspend fun recordInstallHandoff(
        packageName: String,
        startedAt: Long,
    ) {
        handoffWrites += startedAt
        base.recordInstallHandoff(packageName, startedAt)
        apps[packageName]?.takeIf { it.isPendingInstall }?.let {
            apps[packageName] = it.copy(pendingInstallStartedAt = startedAt)
        }
    }

    override suspend fun settleInstallFromEvent(
        packageName: String,
        tag: String,
        versionName: String,
        versionCode: Long,
        at: Long,
    ) {
        settlementWrites += SettlementWrite(packageName, tag, versionName, versionCode)
        val current = apps[packageName] ?: return
        apps[packageName] = current.settleInstallFromEvent(tag, versionName, versionCode, at)
    }

    override suspend fun updatePendingStatus(
        packageName: String,
        isPending: Boolean,
    ) {
        apps[packageName]?.let { apps[packageName] = it.copy(isPendingInstall = isPending) }
    }

    override suspend fun setPendingInstallFilePath(
        packageName: String,
        path: String?,
        version: String?,
        assetName: String?,
    ) {
        apps[packageName]?.let {
            apps[packageName] =
                it.copy(
                    pendingInstallFilePath = path,
                    pendingInstallVersion = version ?: it.pendingInstallVersion,
                    pendingInstallAssetName = assetName ?: it.pendingInstallAssetName,
                )
        }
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
    ) {
        val current = apps[packageName] ?: return
        apps[packageName] =
            current
                .stageInstall(
                    releaseId = releaseId,
                    assetId = assetId,
                    assetDigest = assetDigest,
                    releasePublishedAt = releasePublishedAt,
                    startedAt = null,
                    pendingInstallVersionCode = versionCode,
                ).copy(
                    pendingInstallFilePath = path,
                    pendingInstallVersion = version,
                    pendingInstallAssetName = assetName,
                )
    }

    override suspend fun discardParkedInstall(
        packageName: String,
        expectedPath: String?,
    ): ParkedInstallDisposal {
        discardWrites += packageName
        expectedPath?.let { path ->
            val file = File(path)
            if (file.exists() && !file.delete()) return ParkedInstallDisposal.Retained
        }
        apps[packageName]?.let {
            apps[packageName] =
                it.copy(
                    pendingInstallFilePath = null,
                    pendingInstallVersion = null,
                    pendingInstallAssetName = null,
                )
        }
        return ParkedInstallDisposal.Discarded
    }

    override suspend fun <R> executeInTransaction(block: suspend () -> R): R = block()
}

private class TestPackageMonitor : PackageMonitor {
    var info: SystemPackageInfo? = null
    var failure: Exception? = null
    var queries: Int = 0

    override suspend fun isPackageInstalled(packageName: String): Boolean =
        info?.let { it.packageName == packageName && it.isInstalled } ?: false

    override suspend fun getInstalledPackageInfo(packageName: String): SystemPackageInfo? {
        queries += 1
        failure?.let { throw it }
        return info?.takeIf { it.packageName == packageName }
    }

    override suspend fun getAllInstalledPackageNames(): Set<String> = setOfNotNull(info?.packageName)

    override suspend fun getAllInstalledApps(): List<zed.rainxch.core.domain.model.installation.DeviceApp> = emptyList()

    override fun canEnumerateInstalledPackages(): Boolean = true
}

private class RecordingSerializer : SystemInstallSerializer {
    var held: String? = null
    val releaseCalls = mutableListOf<String>()
    val markCompletedCalls = mutableListOf<String>()
    var resumedCalls: Int = 0

    override suspend fun awaitFreeAndMarkPending(
        packageName: String,
        timeoutMs: Long,
    ) {
        held = packageName
    }

    override fun markCompleted(packageName: String) {
        markCompletedCalls += packageName
        held = null
    }

    override fun releasePending(packageName: String) {
        releaseCalls += packageName
        if (held == packageName) held = null
    }

    override fun onAppResumed() {
        resumedCalls += 1
        held = null
    }
}

private class SuspendingTestInstaller(
    private val delegate: Installer = BaseTestInstaller(),
) : Installer by delegate {
    val started = CompletableDeferred<Unit>()
    val gate = CompletableDeferred<Unit>()

    override suspend fun install(
        filePath: String,
        extOrMime: String,
        allowUserActionPrompt: Boolean,
    ): InstallOutcome {
        started.complete(Unit)
        gate.await()
        return InstallOutcome.DELEGATED_TO_SYSTEM
    }
}

private open class BaseTestInstaller : Installer {
    override suspend fun isSupported(extOrMime: String): Boolean = true

    override suspend fun ensurePermissionsOrThrow(extOrMime: String) = Unit

    override suspend fun install(
        filePath: String,
        extOrMime: String,
        allowUserActionPrompt: Boolean,
    ): InstallOutcome = InstallOutcome.DELEGATED_TO_SYSTEM

    override fun uninstall(packageName: String) = Unit

    override fun isAssetInstallable(assetName: String): Boolean = true

    override fun choosePrimaryAsset(assets: List<GithubAsset>): GithubAsset? = assets.firstOrNull()

    override fun detectSystemArchitecture(): SystemArchitecture = SystemArchitecture.UNKNOWN

    override fun isObtainiumInstalled(): Boolean = false

    override fun openInObtainium(
        repoUrl: String,
        onOpenInstaller: () -> Unit,
    ) = Unit

    override fun isAppManagerInstalled(): Boolean = false

    override fun openInAppManager(
        filePath: String,
        onOpenInstaller: () -> Unit,
    ) = Unit

    override fun getApkInfoExtractor(): InstallerInfoExtractor = FixedApkExtractor

    override fun openApp(packageName: String): Boolean = false

    override fun openWithExternalInstaller(filePath: String) = Unit
}

private object FixedApkExtractor : InstallerInfoExtractor {
    override suspend fun extractPackageInfo(filePath: String): ApkPackageInfo =
        ApkPackageInfo(
            packageName = "com.example.reconcile",
            versionName = "3.4.1",
            versionCode = 3041L,
            appName = "App",
            signingFingerprint = null,
        )
}

private class TestDownloader(
    private val filePath: String,
) : Downloader {
    override fun download(
        url: String,
        suggestedFileName: String?,
        bypassMirror: Boolean,
        identity: AssetIdentity?,
    ): Flow<DownloadProgress> = error("multi-source downloader is used by the download path")

    override suspend fun saveToFile(
        url: String,
        suggestedFileName: String?,
    ): String = error("saveToFile is not part of this test")

    override suspend fun getDownloadedFilePath(fileName: String): String? = filePath

    override suspend fun cancelDownload(fileName: String): Boolean = false

    override suspend fun discardPartial(fileName: String): Boolean = false

    override suspend fun reclaimOrphanedPartials(claimedNames: Set<String>): Int = 0
}

private object TestMultiSourceDownloader : MultiSourceDownloader {
    override fun download(
        githubUrl: String,
        suggestedFileName: String?,
        identity: AssetIdentity?,
    ): Flow<DownloadProgress> = flowOf(DownloadProgress(bytesDownloaded = 1_000L, totalBytes = 1_000L, percent = 100))
}

private object TestDigestVerifier : DigestVerifier {
    override suspend fun verify(
        filePath: String,
        expectedDigest: String,
    ): String? = null

    override suspend fun computeSha256(filePath: String): String? =
        "sha256:9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08"
}

private object StubAssetSourceRefetcher : AssetSourceRefetcher {
    override suspend fun refetch(spec: DownloadSpec): DownloadSpec? = null
}

private class RecordingPendingInstallNotifier : PendingInstallNotifier {
    val notified = mutableListOf<String>()
    val cleared = mutableListOf<String>()

    override fun notifyPending(notice: PendingInstallNotice) {
        notified += notice.packageName
    }

    override fun clearPending(packageName: String) {
        cleared += packageName
    }
}

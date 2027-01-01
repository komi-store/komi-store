package zed.rainxch.core.data.services

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import zed.rainxch.core.data.data_source.TokenStore
import zed.rainxch.core.data.download.AssetRefetchOutcome
import zed.rainxch.core.data.download.AssetSourceRefetcher
import zed.rainxch.core.data.download.DownloadDiagnostics
import zed.rainxch.core.data.download.DownloadFailureKind
import zed.rainxch.core.data.dto.GithubDeviceTokenSuccessDto
import zed.rainxch.core.data.mirror.RoutePlanSnapshot
import zed.rainxch.core.data.network.ProxyManager
import zed.rainxch.core.data.scheduling.RecordingDiagnosticReporter
import zed.rainxch.core.domain.diagnostics.DiagnosticReporter
import zed.rainxch.core.domain.diagnostics.DiagnosticSeverity
import zed.rainxch.core.domain.diagnostics.NoOpDiagnosticReporter
import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.model.apk.ApkPackageInfo
import zed.rainxch.core.domain.model.installation.DownloadProgress
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.installation.ParkedInstallDisposal
import zed.rainxch.core.domain.model.mirror.MirrorPreference
import zed.rainxch.core.domain.model.smart_detect.MatchingPreview
import zed.rainxch.core.domain.model.system.SystemArchitecture
import zed.rainxch.core.domain.network.AssetIdentity
import zed.rainxch.core.domain.network.DigestVerifier
import zed.rainxch.core.domain.network.Downloader
import zed.rainxch.core.domain.repository.InstalledAppsRepository
import zed.rainxch.core.domain.scheduling.FailureCode
import zed.rainxch.core.domain.scheduling.SchedulingFallbackEvent
import zed.rainxch.core.domain.system.DownloadSpec
import zed.rainxch.core.domain.system.DownloadStage
import zed.rainxch.core.domain.system.InstallOutcome
import zed.rainxch.core.domain.system.InstallPolicy
import zed.rainxch.core.domain.system.Installer
import zed.rainxch.core.domain.system.InstallerInfoExtractor
import zed.rainxch.core.domain.system.MultiSourceDownloader
import zed.rainxch.core.domain.system.PendingInstallNotice
import zed.rainxch.core.domain.system.PendingInstallNotifier
import zed.rainxch.core.domain.system.SystemInstallSerializer
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DefaultDownloadOrchestratorDigestRefetchTest {
    private val digest =
        "sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"

    private fun spec(policy: InstallPolicy = InstallPolicy.DeferUntilUserAction) =
        DownloadSpec(
            packageName = "net.cozic.joplin",
            repoOwner = "laurent22",
            repoName = "joplin",
            asset =
                GithubAsset(
                    id = 42L,
                    name = "joplin-3.4.1.apk",
                    contentType = "application/vnd.android.package-archive",
                    size = 1_000L,
                    downloadUrl =
                        "https://github.com/laurent22/joplin/releases/download/v3.4.1/joplin-3.4.1.apk",
                    digest = digest,
                ),
            displayAppName = "Joplin",
            installPolicy = policy,
            releaseTag = "v3.4.1",
        )

    private fun orchestrator(
        downloader: Downloader,
        multi: MultiSourceDownloader,
        verifier: DigestVerifier,
        scope: CoroutineScope,
        diagnosticReporter: DiagnosticReporter = NoOpDiagnosticReporter,
    ) = DefaultDownloadOrchestrator(
        downloader = downloader,
        multiSourceDownloader = multi,
        assetSourceRefetcher = SignedOutAssetSourceRefetcher,
        digestVerifier = verifier,
        installer = StubInstaller,
        installedAppsRepository = FakeInstalledAppsRepository(),
        pendingInstallNotifier = StubNotifier,
        appScope = scope,
        systemInstallSerializer = StubInstallSerializer,
        tokenStore = StubTokenStore,
        diagnosticReporter = diagnosticReporter,
    )

    @Test
    fun bytes_that_fail_verification_are_refetched_from_the_source_and_the_download_proceeds() =
        runBlocking {
            val downloader = TrackingDownloader()
            val multi = TrackingMultiSource()
            val verifier = HandedVerifier("Digest mismatch (mirror bytes)", null)

            val orchestrator = orchestrator(downloader, multi, verifier, scope = this)
            orchestrator.enqueue(spec())

            val entry =
                withTimeout(AWAIT_MS) {
                    orchestrator.downloads.first {
                        it["net.cozic.joplin"]?.stage == DownloadStage.AwaitingInstall
                    }
                }["net.cozic.joplin"]!!

            assertEquals(1, multi.calls.size, "the first attempt goes through the multi-source path")
            assertEquals(1, downloader.calls.size, "exactly one direct attempt")
            assertTrue(downloader.calls.single().bypassMirror, "the re-fetch must bypass the mirror")
            assertEquals(1, downloader.discardedPartials.size, "the partial is cleared before re-fetching")
            assertEquals(2, verifier.calls.size, "the mirror bytes and the source bytes are both checked")
            assertEquals(DownloadStage.AwaitingInstall, entry.stage)
        }

    @Test
    fun a_source_refetch_that_still_mismatches_is_an_integrity_failure() =
        runBlocking {
            val downloader = TrackingDownloader()
            val multi = TrackingMultiSource()
            val verifier = HandedVerifier("Digest mismatch (mirror bytes)", "still mismatched")

            val orchestrator = orchestrator(downloader, multi, verifier, scope = this)
            orchestrator.enqueue(spec())

            val entry =
                withTimeout(AWAIT_MS) {
                    orchestrator.downloads.first {
                        it["net.cozic.joplin"]?.stage == DownloadStage.Failed
                    }
                }["net.cozic.joplin"]!!

            assertEquals(1, downloader.calls.size, "the source is tried exactly once")
            assertEquals(2, verifier.calls.size)
            assertEquals(FailureCode.ChecksumMismatch, entry.failureCode)
        }

    @Test
    fun a_source_refetch_without_a_connection_names_the_connection_and_not_the_sign_in() =
        runBlocking {
            val downloader =
                object : TrackingDownloader() {
                    override fun download(
                        url: String,
                        suggestedFileName: String?,
                        bypassMirror: Boolean,
                        identity: AssetIdentity?,
                    ): Flow<DownloadProgress> = throw IOException("Connection reset")
                }
            val orchestrator =
                orchestrator(downloader, TrackingMultiSource(), HandedVerifier("Digest mismatch (mirror bytes)"), scope = this)
            orchestrator.enqueue(spec())

            val entry =
                withTimeout(AWAIT_MS) {
                    orchestrator.downloads.first {
                        it["net.cozic.joplin"]?.stage == DownloadStage.Failed
                    }
                }["net.cozic.joplin"]!!

            assertEquals(FailureCode.NetworkUnreachable, entry.failureCode)
        }

    @Test
    fun disallowed_direct_refetch_on_digest_mismatch_deletes_corrupt_file_and_reports_error() =
        runBlocking {
            val saved = ProxyManager.captureTestSnapshot()
            val dir = Files.createTempDirectory("komi-digest-no-direct").toFile()
            try {
                ProxyManager.setRoutePlan(
                    RoutePlanSnapshot(preference = MirrorPreference.PinnedSingle("gh_proxy_com", onlyThisMirror = true)),
                )
                val corruptFile = File(dir, "laurent22_joplin_joplin-3.4.1.apk").apply { writeText("bad-bytes") }
                val downloader =
                    object : TrackingDownloader() {
                        override suspend fun getDownloadedFilePath(fileName: String): String? =
                            corruptFile.takeIf { it.exists() }?.absolutePath
                    }
                val multi = TrackingMultiSource()
                val verifier = HandedVerifier("Digest mismatch (mirror bytes)")
                val reporter = RecordingDiagnosticReporter()

                val orchestrator = orchestrator(downloader, multi, verifier, scope = this, diagnosticReporter = reporter)
                orchestrator.enqueue(spec())

                val entry =
                    withTimeout(AWAIT_MS) {
                        orchestrator.downloads.first {
                            it["net.cozic.joplin"]?.stage == DownloadStage.Failed
                        }
                    }["net.cozic.joplin"]!!

                assertEquals(FailureCode.MirrorFailed, entry.failureCode)
                assertEquals(0, downloader.calls.size, "Must not fall back to Direct when direct is disallowed")
                assertFalse(corruptFile.exists(), "Corrupt file must be deleted before failing")
                val errors =
                    reporter.events
                        .filterIsInstance<SchedulingFallbackEvent>()
                        .filter { it.fallbackKind == DownloadDiagnostics.KIND_TRANSFER_FAILED }
                assertEquals(1, errors.size)
                assertEquals(DownloadFailureKind.DigestMismatch.wireName, errors.single().detailCode)
                assertEquals(DiagnosticSeverity.ERROR, errors.single().severity)
            } finally {
                ProxyManager.restoreTestSnapshot(saved)
                dir.deleteRecursively()
            }
        }

    private object SignedOutAssetSourceRefetcher : AssetSourceRefetcher {
        override suspend fun refetch(spec: DownloadSpec): DownloadSpec? = null

        override suspend fun refetchOutcome(spec: DownloadSpec): AssetRefetchOutcome =
            AssetRefetchOutcome.Unverifiable(FailureCode.AuthRequired)
    }

    private companion object {
        const val AWAIT_MS = 10_000L
    }

    private open class TrackingDownloader : Downloader {
        data class Call(
            val url: String,
            val bypassMirror: Boolean,
        )

        val calls = mutableListOf<Call>()
        val discardedPartials = mutableListOf<String>()

        override fun download(
            url: String,
            suggestedFileName: String?,
            bypassMirror: Boolean,
            identity: AssetIdentity?,
        ): Flow<DownloadProgress> {
            calls += Call(url, bypassMirror)
            return flowOf(
                DownloadProgress(bytesDownloaded = 1_000L, totalBytes = 1_000L, percent = 100),
            )
        }

        override suspend fun saveToFile(
            url: String,
            suggestedFileName: String?,
        ): String = error("saveToFile is not part of this path")

        override suspend fun getDownloadedFilePath(fileName: String): String? = "/tmp/komi-refetch-test/$fileName"

        override suspend fun cancelDownload(fileName: String): Boolean = false

        override suspend fun discardPartial(fileName: String): Boolean {
            discardedPartials += fileName
            return true
        }

        override suspend fun reclaimOrphanedPartials(claimedNames: Set<String>): Int = 0
    }

    private class TrackingMultiSource : MultiSourceDownloader {
        val calls = mutableListOf<String>()

        override fun download(
            githubUrl: String,
            suggestedFileName: String?,
            identity: AssetIdentity?,
        ): Flow<DownloadProgress> {
            calls += githubUrl
            return flowOf(
                DownloadProgress(bytesDownloaded = 1_000L, totalBytes = 1_000L, percent = 100),
            )
        }
    }

    private class HandedVerifier(
        vararg results: String?,
    ) : DigestVerifier {
        private val queue = ArrayDeque(results.toList())
        val calls = mutableListOf<String>()

        override suspend fun verify(
            filePath: String,
            expectedDigest: String,
        ): String? {
            calls += filePath
            return queue.removeFirstOrNull()
        }

        override suspend fun computeSha256(filePath: String): String? = null
    }

    private object StubInstaller : Installer {
        override suspend fun isSupported(extOrMime: String): Boolean = false

        override suspend fun ensurePermissionsOrThrow(extOrMime: String) = error("a deferred download must not install")

        override suspend fun install(
            filePath: String,
            extOrMime: String,
            allowUserActionPrompt: Boolean,
        ): InstallOutcome = error("a deferred download must not install")

        override fun uninstall(packageName: String) = Unit

        override fun isAssetInstallable(assetName: String): Boolean = false

        override fun choosePrimaryAsset(assets: List<GithubAsset>): GithubAsset? = null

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

        override fun getApkInfoExtractor(): InstallerInfoExtractor = NoOpExtractor

        override fun openApp(packageName: String): Boolean = false

        override fun openWithExternalInstaller(filePath: String) = Unit
    }

    private object NoOpExtractor : InstallerInfoExtractor {
        override suspend fun extractPackageInfo(filePath: String): ApkPackageInfo? = null
    }

    private object StubNotifier : PendingInstallNotifier {
        override fun notifyPending(notice: PendingInstallNotice) = Unit

        override fun clearPending(packageName: String) = Unit
    }

    private object StubInstallSerializer : SystemInstallSerializer {
        override suspend fun awaitFreeAndMarkPending(
            packageName: String,
            timeoutMs: Long,
        ) = Unit

        override fun markCompleted(packageName: String) = Unit

        override fun onAppResumed() = Unit
    }

    private object StubTokenStore : TokenStore {
        override fun tokenFlow(): Flow<GithubDeviceTokenSuccessDto?> = emptyFlow()

        override suspend fun currentToken(): GithubDeviceTokenSuccessDto? = null

        override fun blockingCurrentToken(): GithubDeviceTokenSuccessDto? = null

        override suspend fun save(token: GithubDeviceTokenSuccessDto) = Unit

        override suspend fun clear() = Unit

        override suspend fun isTokenExpired(): Boolean = false
    }
}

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
import zed.rainxch.core.data.download.AssetSourceGoneException
import zed.rainxch.core.data.download.AssetSourceRefetcher
import zed.rainxch.core.data.download.DownloadFailureException
import zed.rainxch.core.data.download.DownloadHttpStatusException
import zed.rainxch.core.data.download.assetReplacementFor
import zed.rainxch.core.data.dto.GithubDeviceTokenSuccessDto
import zed.rainxch.core.data.mirror.RoutePlanSnapshot
import zed.rainxch.core.data.network.ProxyManager
import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.model.account.github.GithubRelease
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
import zed.rainxch.core.domain.utils.AssetFileName
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

// The host is asked once where a gone asset lives now. The download, the digest check, the parked
// record and the notification then follow the replacement. When nothing moved, the failure stands.
class DefaultDownloadOrchestratorAssetRefetchTest {
    private companion object {
        const val PKG = "zed.rainxch.githubstore"
        const val OLD_TAG = "testbuild-all-prs-20261008"
        const val NEW_TAG = "testbuild-all-prs-20261009"
        const val OLD_URL =
            "https://github.com/illumiat/komi-store/releases/download/$OLD_TAG/composeApp-debug.apk"
        const val NEW_URL =
            "https://github.com/illumiat/komi-store/releases/download/$NEW_TAG/composeApp-debug.apk"
        const val RENAMED_URL =
            "https://github.com/illumiat/komi-store/releases/download/$OLD_TAG/komi-store-latest.apk"
        const val OLD_DIGEST =
            "sha256:1111111111111111111111111111111111111111111111111111111111111111"
        const val NEW_DIGEST =
            "sha256:2222222222222222222222222222222222222222222222222222222222222222"
        const val AWAIT_MS = 10_000L
    }

    private fun oldAsset() =
        GithubAsset(
            id = 42L,
            name = "composeApp-debug.apk",
            contentType = "application/vnd.android.package-archive",
            size = 1_000L,
            downloadUrl = OLD_URL,
            digest = OLD_DIGEST,
        )

    private fun newAsset() =
        GithubAsset(
            id = 43L,
            name = "composeApp-debug.apk",
            contentType = "application/vnd.android.package-archive",
            size = 1_000L,
            downloadUrl = NEW_URL,
            digest = NEW_DIGEST,
        )

    private fun spec(): DownloadSpec =
        DownloadSpec(
            packageName = PKG,
            repoOwner = "illumiat",
            repoName = "komi-store",
            asset = oldAsset(),
            displayAppName = "Komi Store",
            installPolicy = InstallPolicy.DeferUntilUserAction,
            releaseTag = OLD_TAG,
        )

    @Suppress("LongParameterList")
    private fun orchestrator(
        downloader: Downloader,
        multi: MultiSourceDownloader,
        verifier: DigestVerifier,
        repo: InstalledAppsRepository,
        notifier: PendingInstallNotifier,
        refetcher: AssetSourceRefetcher,
        scope: CoroutineScope,
        tokenStore: TokenStore = StubTokenStore,
    ) = DefaultDownloadOrchestrator(
        downloader = downloader,
        multiSourceDownloader = multi,
        assetSourceRefetcher = refetcher,
        digestVerifier = verifier,
        installer = StubInstaller,
        installedAppsRepository = repo,
        pendingInstallNotifier = notifier,
        appScope = scope,
        systemInstallSerializer = StubInstallSerializer,
        tokenStore = tokenStore,
    )

    @Test
    fun localFatalFailureDoesNotRetryViaTheAuthenticatedAssetApi() =
        runBlocking {
            val multi =
                FatalMultiSource(
                    DownloadFailureException(
                        failureCode = FailureCode.InsufficientStorage,
                        targetDirectoryUnavailable = true,
                        message = "local download directory unavailable",
                    ),
                )
            val downloader = TrackingDownloader()
            val refetcher = RecordingRefetcher(null)
            val orchestrator =
                orchestrator(
                    downloader = downloader,
                    multi = multi,
                    verifier = RecordingVerifier(),
                    repo = FakeInstalledAppsRepository(),
                    notifier = RecordingNotifier(),
                    refetcher = refetcher,
                    scope = this,
                    tokenStore = AuthenticatedTokenStore,
                )

            orchestrator.enqueue(spec())
            val entry =
                withTimeout(AWAIT_MS) {
                    orchestrator.downloads.first { it[PKG]?.stage == DownloadStage.Failed }
                }[PKG]!!

            assertEquals(1, multi.calls.size, "the primary download is attempted once")
            assertEquals(0, refetcher.calls.size, "a local fatal failure must not refetch the asset")
            assertEquals(FailureCode.Unexpected, entry.failureCode)
        }

    @Test
    fun retryableDownloadFailureStillFallsBackToTheAuthenticatedAssetApi() =
        runBlocking {
            val multi =
                FatalMultiSource(
                    DownloadFailureException(
                        failureCode = FailureCode.NetworkUnreachable,
                        message = "temporary network failure",
                    ),
                )
            val downloader = TrackingDownloader()
            val refetcher = RecordingRefetcher(null)
            val orchestrator =
                orchestrator(
                    downloader = downloader,
                    multi = multi,
                    verifier = RecordingVerifier(),
                    repo = FakeInstalledAppsRepository(),
                    notifier = RecordingNotifier(),
                    refetcher = refetcher,
                    scope = this,
                    tokenStore = AuthenticatedTokenStore,
                )

            orchestrator.enqueue(spec())
            val entry =
                withTimeout(AWAIT_MS) {
                    orchestrator.downloads.first { it[PKG]?.stage == DownloadStage.Failed }
                }[PKG]!!

            assertEquals(1, multi.calls.size)
            assertEquals(0, refetcher.calls.size)
            assertEquals(1, downloader.directUrls.size)
        }

    @Test
    fun aFailedDownloadKeepsItsCodeAndNeverTheInternalText(): Unit =
        runBlocking {
            val storageFull = DownloadFailureException(FailureCode.InsufficientStorage, message = "need 5 bytes, available 1 bytes")
            val refused = DownloadFailureException(FailureCode.NetworkUnreachable, message = "channelSuspended")
            val forbidden = DownloadFailureException(FailureCode.AuthRequired, message = "HTTP 403")
            val stalled = IOException("Download stalled")
            val withDirect =
                mapOf(
                    storageFull to FailureCode.InsufficientStorage,
                    refused to FailureCode.NetworkUnreachable,
                    forbidden to FailureCode.Unexpected,
                    stalled to FailureCode.NetworkUnreachable,
                    DownloadHttpStatusException(500) to FailureCode.Unexpected,
                )
            val onlyMirrors =
                mapOf(
                    storageFull to FailureCode.InsufficientStorage,
                    refused to FailureCode.MirrorFailed,
                    forbidden to FailureCode.MirrorFailed,
                    stalled to FailureCode.MirrorFailed,
                )
            val saved = ProxyManager.captureTestSnapshot()
            try {
                ProxyManager.setRoutePlan(RoutePlanSnapshot(preference = MirrorPreference.DirectOnly))
                for ((failure, code) in withDirect) assertFailsWithCode(failure, code)
                ProxyManager.setRoutePlan(
                    RoutePlanSnapshot(preference = MirrorPreference.PinnedSingle("gh_proxy_com", onlyThisMirror = true)),
                )
                for ((failure, code) in onlyMirrors) assertFailsWithCode(failure, code)
            } finally {
                ProxyManager.restoreTestSnapshot(saved)
            }
        }

    private suspend fun CoroutineScope.assertFailsWithCode(
        failure: Exception,
        code: FailureCode,
    ) {
        val orchestrator =
            orchestrator(
                downloader = TrackingDownloader(),
                multi = FatalMultiSource(failure),
                verifier = RecordingVerifier(),
                repo = FakeInstalledAppsRepository(),
                notifier = RecordingNotifier(),
                refetcher = RecordingRefetcher(null),
                scope = this,
            )

        orchestrator.enqueue(spec())
        val entry =
            withTimeout(AWAIT_MS) {
                orchestrator.downloads.first { it[PKG]?.stage == DownloadStage.Failed }
            }[PKG]!!

        assertEquals(code, entry.failureCode, "failure=$failure")
        assertNull(entry.errorMessage)
    }

    @Test
    fun theGoneAssetIsRefetchedFromTheHostAndTheDownloadEndsOnTheReplacement() =
        runBlocking {
            val downloader = TrackingDownloader()
            val multi = ThrowingOnceMultiSource()
            val verifier = RecordingVerifier()
            val repo = FakeInstalledAppsRepository()
            val notifier = RecordingNotifier()
            val refetcher =
                RecordingRefetcher(
                    spec().copy(asset = newAsset(), releaseTag = NEW_TAG, releaseId = 99L),
                )
            val orchestrator = orchestrator(downloader, multi, verifier, repo, notifier, refetcher, scope = this)

            orchestrator.enqueue(spec())
            val entry =
                withTimeout(AWAIT_MS) {
                    orchestrator.downloads.first { it[PKG]?.stage == DownloadStage.AwaitingInstall }
                }[PKG]!!

            assertEquals(
                listOf(OLD_URL, NEW_URL),
                multi.calls,
                "the dead URL is abandoned for the replacement the host handed back",
            )
            assertEquals(1, refetcher.calls.size, "the host is asked exactly once")
            assertEquals(
                listOf(NEW_DIGEST),
                verifier.expectedDigests,
                "the replacement's digest is the one verified",
            )
            assertEquals(
                NEW_TAG,
                repo.pendingPathVersion,
                "the parked record names the replacement's release, not the dead one",
            )
            assertEquals(
                listOf(NEW_TAG),
                notifier.versionTags,
                "the notification names the replacement's release too",
            )
            assertEquals(
                NEW_URL,
                entry.downloadUrl,
                "the entry records the replacement, so a later retry starts from truth",
            )
            assertEquals(NEW_TAG, entry.releaseTag)
            assertEquals(43L, entry.assetId)
            assertEquals(NEW_DIGEST, entry.assetDigest)
            assertEquals(99L, entry.releaseId)
            assertEquals(
                AssetIdentity(assetId = 43L, digest = NEW_DIGEST, size = 1_000L),
                multi.identities.last(),
                "the retry resumes only bytes of the replacement",
            )
            assertEquals(DownloadStage.AwaitingInstall, entry.stage)
        }

    @Test
    fun whenNothingMovedTheFailureStandsJustAsItWas() =
        runBlocking {
            val downloader = TrackingDownloader()
            val multi = ThrowingOnceMultiSource()
            val verifier = RecordingVerifier()
            val repo = FakeInstalledAppsRepository()
            val notifier = RecordingNotifier()
            val refetcher = RecordingRefetcher(null)
            val orchestrator = orchestrator(downloader, multi, verifier, repo, notifier, refetcher, scope = this)

            orchestrator.enqueue(spec())
            val entry =
                withTimeout(AWAIT_MS) {
                    orchestrator.downloads.first { it[PKG]?.stage == DownloadStage.Failed }
                }[PKG]!!

            assertEquals(listOf(OLD_URL), multi.calls, "the dead URL is attempted only once")
            assertEquals(1, refetcher.calls.size)
            assertEquals(FailureCode.AssetExpired, entry.failureCode)
        }

    @Test
    fun aDeadLinkSaysWhenOnlySigningInCanFindTheFile() =
        runBlocking {
            val downloader = TrackingDownloader()
            val multi = ThrowingOnceMultiSource()
            val repo = FakeInstalledAppsRepository()
            val refetcher = RecordingRefetcher(null, AssetRefetchOutcome.Unverifiable(FailureCode.AuthRequired))
            val orchestrator =
                orchestrator(downloader, multi, RecordingVerifier(), repo, RecordingNotifier(), refetcher, scope = this)

            orchestrator.enqueue(spec())
            val entry =
                withTimeout(AWAIT_MS) {
                    orchestrator.downloads.first { it[PKG]?.stage == DownloadStage.Failed }
                }[PKG]!!

            assertEquals(FailureCode.AuthRequired, entry.failureCode)
        }

    @Test
    fun aBrokenMirrorIsReportedAsSuchUnlessAFreshLookConfirmsTheFileIsGone(): Unit =
        runBlocking {
            val expected =
                mapOf(
                    AssetRefetchOutcome.Unverifiable(FailureCode.AuthRequired) to FailureCode.MirrorFailed,
                    AssetRefetchOutcome.Unchanged to FailureCode.MirrorFailed,
                    AssetRefetchOutcome.Removed to FailureCode.AssetExpired,
                )
            for ((outcome, code) in expected) {
                val orchestrator =
                    orchestrator(
                        downloader = TrackingDownloader(),
                        multi = FatalMultiSource(AssetSourceGoneException(200, failureCode = FailureCode.MirrorFailed)),
                        verifier = RecordingVerifier(),
                        repo = FakeInstalledAppsRepository(),
                        notifier = RecordingNotifier(),
                        refetcher = RecordingRefetcher(null, outcome),
                        scope = this,
                    )

                orchestrator.enqueue(spec())
                val entry =
                    withTimeout(AWAIT_MS) {
                        orchestrator.downloads.first { it[PKG]?.stage == DownloadStage.Failed }
                    }[PKG]!!

                assertEquals(code, entry.failureCode, "outcome=$outcome")
            }
        }

    @Test
    fun aRebuiltFileInTheSameReleaseIsReportedAsReplaced() =
        runBlocking {
            val downloader = TrackingDownloader()
            val multi = ThrowingOnceMultiSource()
            val repo = FakeInstalledAppsRepository()
            val refetcher = RecordingRefetcher(spec().copy(asset = newAsset()))
            val orchestrator =
                orchestrator(downloader, multi, RecordingVerifier(), repo, RecordingNotifier(), refetcher, scope = this)

            orchestrator.enqueue(spec())
            val entry =
                withTimeout(AWAIT_MS) {
                    orchestrator.downloads.first { it[PKG]?.stage == DownloadStage.AwaitingInstall }
                }[PKG]!!

            assertTrue(entry.isFileReplaced)
        }

    @Test
    fun aRenamedAssetIsFoundByResolvingTheTrackedRelease() =
        runBlocking {
            val downloader = TrackingDownloader()
            val multi = ThrowingOnceMultiSource()
            val verifier = RecordingVerifier()
            val renamed =
                newAsset().copy(
                    id = 44L,
                    name = "komi-store-latest.apk",
                    downloadUrl = RENAMED_URL,
                )
            val resolved =
                zed.rainxch.core.domain.utils.ResolvedRelease(
                    release = release(tag = OLD_TAG, assets = listOf(renamed)),
                    primaryAsset = renamed,
                    variantWasLost = false,
                )
            val repo = FakeInstalledAppsRepository(trackedRelease = resolved)
            val notifier = RecordingNotifier()
            val refetcher = RecordingRefetcher(null)
            val orchestrator = orchestrator(downloader, multi, verifier, repo, notifier, refetcher, scope = this)

            orchestrator.enqueue(spec())
            val entry =
                withTimeout(AWAIT_MS) {
                    orchestrator.downloads.first { it[PKG]?.stage == DownloadStage.AwaitingInstall }
                }[PKG]!!

            assertEquals(
                listOf(OLD_URL, RENAMED_URL),
                multi.calls,
                "the renamed asset is retried at its new URL",
            )
            assertEquals(listOf(PKG), repo.resolvedPackages, "the tracked release is resolved once")
            assertEquals(
                listOf(NEW_DIGEST),
                verifier.expectedDigests,
                "the renamed asset's digest is the one verified",
            )
            assertEquals(OLD_TAG, entry.releaseTag)
            assertEquals(44L, entry.assetId)
            val scopedName = AssetFileName.scoped(entry.repoOwner, entry.repoName, renamed.name)
            assertEquals(scopedName, multi.destinations.last())
            assertEquals(downloader.getDownloadedFilePath(scopedName), entry.filePath)
            assertEquals(renamed.name, entry.assetName)
            assertEquals(renamed.name, repo.pendingAssetName)
        }

    @Test
    fun aTrackedReleaseWithAnotherTagIsNotSwappedIn() =
        runBlocking {
            val downloader = TrackingDownloader()
            val multi = ThrowingOnceMultiSource()
            val verifier = RecordingVerifier()
            val latest = newAsset().copy(id = 44L, name = "komi-store-latest.apk")
            val resolved =
                zed.rainxch.core.domain.utils.ResolvedRelease(
                    release = release(tag = NEW_TAG, assets = listOf(latest)),
                    primaryAsset = latest,
                    variantWasLost = false,
                )
            val repo = FakeInstalledAppsRepository(trackedRelease = resolved)
            val notifier = RecordingNotifier()
            val refetcher = RecordingRefetcher(null)
            val orchestrator = orchestrator(downloader, multi, verifier, repo, notifier, refetcher, scope = this)

            orchestrator.enqueue(spec())
            val entry =
                withTimeout(AWAIT_MS) {
                    orchestrator.downloads.first { it[PKG]?.stage == DownloadStage.Failed }
                }[PKG]!!

            assertEquals(listOf(OLD_URL), multi.calls, "a version nobody picked is never downloaded")
            assertEquals(listOf(PKG), repo.resolvedPackages)
            assertEquals(FailureCode.AssetExpired, entry.failureCode)
        }

    @Test
    fun aReuploadedAssetInsideTheSameReleaseIsTheReplacement() {
        val replacement = newAsset().copy(downloadUrl = NEW_URL)
        val window =
            listOf(
                release(tag = OLD_TAG, assets = listOf(replacement)),
            )

        val refetched = assetReplacementFor(spec(), window)

        assertEquals(replacement, refetched?.asset)
        assertEquals(OLD_TAG, refetched?.releaseTag, "a re-upload does not move the release")
    }

    @Test
    fun aRebuiltNightlyBringsItsOwnTime() {
        val nightly = spec().copy(releaseTag = "nightly", releasePublishedAt = "2026-10-01T00:00:00Z")
        val replacement = newAsset().copy(updatedAt = "2026-10-03T00:00:00Z")
        val window = listOf(release(tag = "nightly", assets = listOf(replacement)))

        assertEquals("2026-10-03T00:00:00Z", assetReplacementFor(nightly, window)?.releasePublishedAt)
    }

    @Test
    fun aDeletedReleaseFallsToTheNewestCarryingTheSameName() {
        val window =
            listOf(
                release(tag = NEW_TAG, assets = listOf(newAsset()), publishedAt = "2026-10-09T08:02:05Z"),
                release(
                    tag = "older",
                    assets = listOf(newAsset().copy(downloadUrl = "https://example.invalid/older.apk")),
                    publishedAt = "2026-10-01T00:00:00Z",
                ),
            )

        val refetched = assetReplacementFor(spec(), window)

        assertEquals(newAsset(), refetched?.asset)
        assertEquals(NEW_TAG, refetched?.releaseTag)
        assertEquals("2026-10-09T08:02:05Z", refetched?.releasePublishedAt)
    }

    @Test
    fun theSameUrlIsNoReplacementAtAll() {
        val window = listOf(release(tag = OLD_TAG, assets = listOf(oldAsset())))

        assertEquals(null, assetReplacementFor(spec(), window))
    }

    @Test
    fun anUnrelatedAssetNameIsNoReplacementEither() {
        val window =
            listOf(
                release(tag = NEW_TAG, assets = listOf(newAsset().copy(name = "composeApp-release.apk"))),
            )

        assertEquals(null, assetReplacementFor(spec(), window))
    }

    private fun release(
        tag: String,
        assets: List<GithubAsset>,
        publishedAt: String = "2026-10-08T00:00:00Z",
    ) = GithubRelease(
        id = tag.hashCode().toLong(),
        tagName = tag,
        name = tag,
        publishedAt = publishedAt,
        description = null,
        assets = assets,
        tarballUrl = "",
        zipballUrl = "",
        htmlUrl = "",
    )

    private class ThrowingOnceMultiSource : MultiSourceDownloader {
        val calls = mutableListOf<String>()
        val destinations = mutableListOf<String?>()
        val identities = mutableListOf<AssetIdentity?>()

        override fun download(
            githubUrl: String,
            suggestedFileName: String?,
            identity: AssetIdentity?,
        ): Flow<DownloadProgress> {
            calls += githubUrl
            destinations += suggestedFileName
            identities += identity
            if (githubUrl == OLD_URL) {
                throw AssetSourceGoneException(404)
            }
            return flowOf(
                DownloadProgress(bytesDownloaded = 1_000L, totalBytes = 1_000L, percent = 100),
            )
        }
    }

    private class FatalMultiSource(
        private val failure: Throwable,
    ) : MultiSourceDownloader {
        val calls = mutableListOf<String>()

        override fun download(
            githubUrl: String,
            suggestedFileName: String?,
            identity: AssetIdentity?,
        ): Flow<DownloadProgress> {
            calls += githubUrl
            throw failure
        }
    }

    private class RecordingRefetcher(
        private val result: DownloadSpec?,
        private val outcome: AssetRefetchOutcome? = null,
    ) : AssetSourceRefetcher {
        val calls = mutableListOf<DownloadSpec>()

        override suspend fun refetchOutcome(spec: DownloadSpec): AssetRefetchOutcome = outcome ?: super.refetchOutcome(spec)

        override suspend fun refetch(spec: DownloadSpec): DownloadSpec? {
            calls += spec
            return result
        }
    }

    private class RecordingVerifier : DigestVerifier {
        val expectedDigests = mutableListOf<String>()

        override suspend fun verify(
            filePath: String,
            expectedDigest: String,
        ): String? {
            expectedDigests += expectedDigest
            return null
        }

        override suspend fun computeSha256(filePath: String): String? = null
    }

    private class TrackingDownloader : Downloader {
        val directUrls = mutableListOf<String>()

        override fun download(
            url: String,
            suggestedFileName: String?,
            bypassMirror: Boolean,
            identity: AssetIdentity?,
        ): Flow<DownloadProgress> {
            directUrls += url
            error("the direct fallback is not part of these paths")
        }

        override suspend fun discardPartial(fileName: String): Boolean = false

        override suspend fun reclaimOrphanedPartials(claimedNames: Set<String>): Int = 0

        override suspend fun saveToFile(
            url: String,
            suggestedFileName: String?,
        ): String = error("saveToFile is not part of this path")

        override suspend fun getDownloadedFilePath(fileName: String): String = "/tmp/komi-refetch-test/$fileName"

        override suspend fun cancelDownload(fileName: String): Boolean = false
    }

    private class RecordingNotifier : PendingInstallNotifier {
        val versionTags = mutableListOf<String>()

        override fun notifyPending(notice: PendingInstallNotice) {
            versionTags += notice.versionTag
        }

        override fun clearPending(packageName: String) = Unit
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

    private object AuthenticatedTokenStore : TokenStore {
        private val token =
            GithubDeviceTokenSuccessDto(
                accessToken = "test-token",
                tokenType = "bearer",
            )

        override fun tokenFlow(): Flow<GithubDeviceTokenSuccessDto?> = flowOf(token)

        override suspend fun currentToken(): GithubDeviceTokenSuccessDto? = token

        override fun blockingCurrentToken(): GithubDeviceTokenSuccessDto? = token

        override suspend fun save(token: GithubDeviceTokenSuccessDto) = Unit

        override suspend fun clear() = Unit

        override suspend fun isTokenExpired(): Boolean = false
    }
}

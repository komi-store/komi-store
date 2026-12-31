@file:Suppress("MagicNumber", "TooManyFunctions", "LongMethod", "MaxLineLength")

package zed.rainxch.core.data.update

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import zed.rainxch.core.data.local.db.AppDatabase
import zed.rainxch.core.data.local.db.DatabaseTestFixtures.inMemoryDatabase
import zed.rainxch.core.data.mappers.toDomain
import zed.rainxch.core.data.repository.FakeDigestVerifier
import zed.rainxch.core.data.repository.NoopLogger
import zed.rainxch.core.data.repository.testApp
import zed.rainxch.core.data.repository.testAsset
import zed.rainxch.core.data.repository.testRelease
import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.installation.SystemPackageInfo
import zed.rainxch.core.domain.model.system.Platform
import zed.rainxch.core.domain.model.update.UpdateAvailability
import zed.rainxch.core.domain.repository.InstalledAppsRepository
import zed.rainxch.core.domain.system.Installer
import zed.rainxch.core.domain.system.PackageMonitor
import zed.rainxch.core.domain.update.AssetCandidate
import zed.rainxch.core.domain.update.AssetPlatformMatcher
import zed.rainxch.core.domain.update.IngressGate
import zed.rainxch.core.domain.update.LocalProbeRequest
import zed.rainxch.core.domain.update.ObservationBatch
import zed.rainxch.core.domain.update.RawAssetEntry
import zed.rainxch.core.domain.update.RawReleaseEntry
import zed.rainxch.core.domain.update.RawWindowInput
import zed.rainxch.core.domain.update.SourceContractProfile
import zed.rainxch.core.domain.update.toRawReleaseEntry
import zed.rainxch.core.domain.use_cases.SyncInstalledAppsUseCase
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class SyncProvenanceAndStoreTest {
    private val apkMatcher =
        object : AssetPlatformMatcher {
            override fun isInstallable(assetName: String): Boolean = assetName.endsWith(".apk", ignoreCase = true)

            override fun choosePrimary(candidates: List<AssetCandidate>): AssetCandidate? = candidates.firstOrNull()
        }

    @Test
    fun v21_legacy_row_with_provenance_but_null_bound_at_anchors_then_detects_same_version_external_reinstall() =
        runBlocking {
            val pkg = "com.example.v21"
            val initialApp =
                sampleDomainApp(pkg).copy(
                    installedVersion = "1.0.0",
                    installedVersionName = "1.0.0",
                    installedVersionCode = 100L,
                    installedReleaseId = 55L,
                    installedAssetId = 551L,
                    installedAssetDigest = "sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                    boundAt = null,
                    lastUpdatedAt = 500L,
                )
            val repo = InMemorySyncRepo(initialApp)
            val systemInfo =
                MutableStateFlow(
                    SystemPackageInfo(
                        packageName = pkg,
                        versionName = "1.0.0",
                        versionCode = 100L,
                        isInstalled = true,
                        signingFingerprint = null,
                        lastUpdateTime = 10_000L,
                    ),
                )
            val monitor = DynamicPackageMonitor(pkg, systemInfo)
            val useCase = SyncInstalledAppsUseCase(monitor, repo, Platform.ANDROID, NoopLogger)

            // First sync backfills boundAt from system lastUpdateTime (not lastUpdatedAt).
            assertTrue(useCase().isSuccess)
            val anchored = assertNotNull(repo.getAppByPackage(pkg))
            assertEquals(10_000L, anchored.boundAt)
            assertEquals(55L, anchored.installedReleaseId)

            // External same-version reinstall bumps lastUpdateTime > boundAt -> detected and clears old binding.
            systemInfo.value = systemInfo.value.copy(lastUpdateTime = 20_000L)
            assertTrue(useCase().isSuccess)
            val afterReinstall = assertNotNull(repo.getAppByPackage(pkg))
            assertNull(afterReinstall.installedReleaseId)
            assertNull(afterReinstall.installedAssetId)
            assertNull(afterReinstall.installedAssetDigest)
            assertEquals(20_000L, afterReinstall.boundAt)
        }

    @Test
    fun local_probe_counts_hashless_sibling_variant_size_before_proving_bytes_different() =
        runBlocking {
            val pkg = "com.example.multivariant"
            val monitor =
                MapPackageMonitor(
                    mapOf(
                        pkg to
                            SystemPackageInfo(
                                packageName = pkg,
                                versionName = "nightly",
                                versionCode = 10L,
                                isInstalled = true,
                                signingFingerprint = null,
                                apkPath = "/data/app/app-armeabi.apk",
                                apkSizeBytes = 10_000L,
                                lastUpdateTime = 5_000L,
                            ),
                    ),
                )
            val port = LocalProbePort(monitor, FakeDigestVerifier(), NoopLogger)
            val batch =
                requireNotNull(
                    IngressGate.admit(
                        RawWindowInput(
                            batchId = "multi-variant",
                            observedAtMonotonicMs = 1L,
                            sourceProfile = SourceContractProfile.githubDirect(),
                            rawReleases =
                                listOf(
                                    RawReleaseEntry(
                                        id = 100L,
                                        tagName = "nightly",
                                        publishedAt = "2026-06-01T00:00:00Z",
                                        assets =
                                            listOf(
                                                RawAssetEntry(
                                                    id = 1001L,
                                                    name = "app-arm64.apk",
                                                    downloadUrl = "https://example.invalid/arm64.apk",
                                                    downloadSize = 12_000L,
                                                    downloadDigest = null,
                                                ),
                                                RawAssetEntry(
                                                    id = 1002L,
                                                    name = "app-armeabi-v7a.apk",
                                                    downloadUrl = "https://example.invalid/armeabi.apk",
                                                    downloadSize = 10_000L,
                                                    downloadDigest = null,
                                                ),
                                            ),
                                    ),
                                ),
                        ),
                    ),
                )
            val release = batch.releases.single()
            val targetArm64 = release.assets.first { it.name == "app-arm64.apk" }
            val resultMatchingSibling =
                port.probe(
                    app = sampleDomainApp(pkg),
                    request = LocalProbeRequest(targetRelease = release, targetAsset = targetArm64, searchReleases = batch.releases),
                    matcher = apkMatcher,
                )
            assertFalse(
                resultMatchingSibling.bytesProvenDifferent,
                "hashless sibling variant with identical byte size must prevent false size-mismatch proof",
            )

            // When no installable asset in the fetched window has localSize (9_999L), bytes are proven different.
            val diffMonitor =
                MapPackageMonitor(
                    mapOf(
                        pkg to
                            SystemPackageInfo(
                                packageName = pkg,
                                versionName = "nightly",
                                versionCode = 10L,
                                isInstalled = true,
                                signingFingerprint = null,
                                apkPath = "/data/app/old.apk",
                                apkSizeBytes = 9_999L,
                                lastUpdateTime = 5_000L,
                            ),
                    ),
                )
            val diffPort = LocalProbePort(diffMonitor, FakeDigestVerifier(), NoopLogger)
            val resultDifferentAll =
                diffPort.probe(
                    app = sampleDomainApp(pkg),
                    request = LocalProbeRequest(targetRelease = release, targetAsset = targetArm64, searchReleases = batch.releases),
                    matcher = apkMatcher,
                )
            assertTrue(resultDifferentAll.bytesProvenDifferent)
        }

    @Test
    fun update_store_persists_adopted_tag_for_rule1_and_rule2_even_when_local_digest_is_stored() =
        withGateway { db, store, _ ->
            val localDigest = "sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
            // Rule 1: device versionName matches latest tag even with stored local digest -> saved to DB.
            val pkg1 = "com.example.rule1"
            db.installedAppDao.insertApp(
                testApp(packageName = pkg1).copy(
                    installedVersion = "1.0.0",
                    installedVersionName = "2.0.0",
                    installedReleaseId = null,
                    installedAssetId = null,
                    installedAssetDigest = localDigest,
                ),
            )
            val gateway1 =
                buildGateway(
                    store = store,
                    monitor =
                        MapPackageMonitor(
                            mapOf(
                                pkg1 to
                                    SystemPackageInfo(
                                        packageName = pkg1,
                                        versionName = "2.0.0",
                                        versionCode = 200L,
                                        isInstalled = true,
                                        signingFingerprint = null,
                                    ),
                            ),
                        ),
                )
            val batch1 =
                admitBatch(
                    SourceContractProfile.githubDirect(),
                    listOf(
                        testRelease(
                            id = 20L,
                            tag = "v2.0.0",
                            publishedAt = "2026-06-10T00:00:00Z",
                            assets =
                                listOf(
                                    testAsset(
                                        id = 201L,
                                        name = "app-2.0.0.apk",
                                        size = 10_000L,
                                        digest = "sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
                                    ),
                                ),
                        ),
                    ),
                )
            val res1 = gateway1.check(assertNotNull(store.snapshot(pkg1)), batch1, recordUnmatched = true, operationId = "rule1")
            assertEquals(UpdateAvailability.UpToDate, res1.availability)
            val row1 = assertNotNull(db.installedAppDao.getAppByPackage(pkg1))
            assertEquals("v2.0.0", row1.installedVersion)
            assertEquals(localDigest, row1.installedAssetDigest)
            assertNotNull(row1.updateCheckMetadataJson)

            // Rule 2: device versionName matches an intermediate release newer than storedTag -> saved to DB while offering newer update.
            val pkg2 = "com.example.rule2"
            db.installedAppDao.insertApp(
                testApp(packageName = pkg2).copy(
                    installedVersion = "1.0.0",
                    installedVersionName = "1.5.0",
                    installedReleaseId = null,
                    installedAssetId = null,
                    installedAssetDigest = localDigest,
                ),
            )
            val gateway2 =
                buildGateway(
                    store = store,
                    monitor =
                        MapPackageMonitor(
                            mapOf(
                                pkg2 to
                                    SystemPackageInfo(
                                        packageName = pkg2,
                                        versionName = "1.5.0",
                                        versionCode = 150L,
                                        isInstalled = true,
                                        signingFingerprint = null,
                                    ),
                            ),
                        ),
                )
            val batch2 =
                admitBatch(
                    SourceContractProfile.githubDirect(),
                    listOf(
                        testRelease(id = 30L, tag = "v2.0.0", publishedAt = "2026-06-20T00:00:00Z"),
                        testRelease(id = 25L, tag = "v1.5.0", publishedAt = "2026-06-10T00:00:00Z"),
                    ),
                )
            val res2 = gateway2.check(assertNotNull(store.snapshot(pkg2)), batch2, recordUnmatched = true, operationId = "rule2")
            assertEquals(UpdateAvailability.UpdateAvailable, res2.availability)
            val row2 = assertNotNull(db.installedAppDao.getAppByPackage(pkg2))
            assertEquals("v1.5.0", row2.installedVersion)
            assertEquals(localDigest, row2.installedAssetDigest)
            assertEquals("v2.0.0", row2.latestVersion)
        }

    @Test
    fun gateway_accepts_direct_github_in_background_even_when_update_shown_and_unlocks_forgejo_and_24h_backend() =
        withGateway { db, store, _ ->
            val pkg = "com.example.pulled"
            val storedLatestTime = "2026-06-10T12:00:00Z"
            val storedMs = Instant.parse(storedLatestTime).toEpochMilliseconds()
            db.installedAppDao.insertApp(
                testApp(packageName = pkg).copy(
                    installedVersion = "1.0.0",
                    isUpdateAvailable = true,
                    latestVersion = "2.0.0",
                    latestReleaseId = 200L,
                    latestAssetId = 2001L,
                    latestAssetName = "app-2.0.0.apk",
                    latestReleasePublishedAt = storedLatestTime,
                ),
            )

            // Direct GitHub response in background (userInitiated = false) with pulled 2.0.0 must be accepted.
            val directBatch =
                admitBatch(
                    SourceContractProfile.githubDirect(),
                    listOf(testRelease(id = 100L, tag = "1.0.0", publishedAt = "2026-06-01T00:00:00Z")),
                )
            val gatewayYoung = buildGateway(store, nowMs = { storedMs + 3_600_000L })
            val directResult =
                gatewayYoung.check(
                    snapshot = assertNotNull(store.snapshot(pkg)),
                    batch = directBatch,
                    recordUnmatched = true,
                    operationId = "bg-direct",
                    userInitiated = false,
                )
            assertEquals(UpdateAvailability.UpToDate, directResult.availability)
            assertFalse(assertNotNull(db.installedAppDao.getAppByPackage(pkg)).isUpdateAvailable)

            // Backend cache < 24h predating stored latest triggers directGitHubFallback hook and accepts official answer.
            val pkgHook = "com.example.hook"
            db.installedAppDao.insertApp(
                testApp(packageName = pkgHook).copy(
                    installedVersion = "1.0.0",
                    isUpdateAvailable = true,
                    latestVersion = "2.0.0",
                    latestReleaseId = 200L,
                    latestAssetId = 2001L,
                    latestAssetName = "app-2.0.0.apk",
                    latestReleasePublishedAt = storedLatestTime,
                ),
            )
            val staleBackendBatch =
                admitBatch(
                    SourceContractProfile.komiBackend(),
                    listOf(testRelease(id = 100L, tag = "1.0.0", publishedAt = "2026-06-01T00:00:00Z")),
                )
            var fallbackCalls = 0
            val hookResult =
                gatewayYoung.check(
                    snapshot = assertNotNull(store.snapshot(pkgHook)),
                    batch = staleBackendBatch,
                    recordUnmatched = true,
                    operationId = "backend-fallback",
                    userInitiated = false,
                    directGitHubFallback = {
                        fallbackCalls += 1
                        directBatch
                    },
                )
            assertEquals(1, fallbackCalls)
            assertEquals(UpdateAvailability.UpToDate, hookResult.availability)

            // Forgejo and >= 24h backend both unlock WindowRegressionGuard directly.
            val storedRow = assertNotNull(db.installedAppDao.getAppByPackage(pkgHook)).copy(latestReleasePublishedAt = storedLatestTime)
            val forgejoBatch =
                admitBatch(
                    SourceContractProfile.forgejo("codeberg.org"),
                    listOf(testRelease(id = 100L, tag = "1.0.0", publishedAt = "2026-06-01T00:00:00Z")),
                )
            assertFalse(WindowRegressionGuard.shouldGuard(storedRow, forgejoBatch, forced = null, nowMs = storedMs + 1_000L))
            assertFalse(
                WindowRegressionGuard.shouldGuard(
                    storedRow,
                    staleBackendBatch,
                    forced = null,
                    nowMs = storedMs + WindowRegressionGuard.STORED_RELEASE_GUARD_TTL_MS,
                ),
            )
            assertTrue(
                WindowRegressionGuard.shouldGuard(
                    storedRow,
                    staleBackendBatch,
                    forced = null,
                    nowMs = storedMs + WindowRegressionGuard.STORED_RELEASE_GUARD_TTL_MS - 1_000L,
                ),
            )
        }

    @Test
    fun a_rolling_release_asks_github_only_when_the_backend_copy_has_an_older_file() =
        withGateway { db, store, _ ->
            val pkg = "com.example.rolling"
            val uploadedAt = "2026-06-10T12:00:00Z"
            db.installedAppDao.insertApp(
                testApp(packageName = pkg).copy(
                    installedVersion = "nightly",
                    includePreReleases = true,
                    latestVersion = "nightly",
                    latestReleaseId = 100L,
                    latestAssetId = 1002L,
                    latestAssetName = "app.apk",
                    latestReleasePublishedAt = uploadedAt,
                ),
            )
            val row = assertNotNull(db.installedAppDao.getAppByPackage(pkg))
            val nowMs = Instant.parse(uploadedAt).toEpochMilliseconds() + 3_600_000L

            fun backendCopy(
                assetId: Long,
                fileTime: String,
            ) = admitBatch(
                SourceContractProfile.komiBackend(),
                listOf(
                    testRelease(
                        id = 100L,
                        tag = "nightly",
                        publishedAt = "2024-01-01T00:00:00Z",
                        assets = listOf(testAsset(id = assetId, tag = "nightly", name = "app.apk").copy(updatedAt = fileTime)),
                    ),
                ),
            )

            assertFalse(WindowRegressionGuard.shouldDirectQueryGitHub(row, backendCopy(1002L, uploadedAt), matched = null, nowMs = nowMs))
            assertTrue(
                WindowRegressionGuard.shouldDirectQueryGitHub(
                    row,
                    backendCopy(1001L, "2026-06-09T12:00:00Z"),
                    matched = null,
                    nowMs = nowMs,
                ),
            )
        }

    private fun withGateway(block: suspend (AppDatabase, UpdateStore, UpdateGateway) -> Unit) =
        runBlocking {
            val db = inMemoryDatabase()
            try {
                val store = UpdateStore(db)
                val gateway = buildGateway(store)
                block(db, store, gateway)
            } finally {
                db.close()
            }
        }

    private fun buildGateway(
        store: UpdateStore,
        monitor: PackageMonitor = MapPackageMonitor(emptyMap()),
        nowMs: () -> Long = { 1_800_000_000_000L },
    ): UpdateGateway =
        UpdateGateway(
            localProbePort = LocalProbePort(monitor, FakeDigestVerifier(), NoopLogger),
            installer = FakeApkInstaller,
            store = store,
            logger = NoopLogger,
            nowMs = nowMs,
        )

    private fun admitBatch(
        profile: SourceContractProfile,
        releases: List<zed.rainxch.core.domain.model.account.github.GithubRelease>,
    ): ObservationBatch =
        requireNotNull(
            IngressGate.admit(
                RawWindowInput(
                    batchId = "store-test-batch",
                    observedAtMonotonicMs = 1L,
                    sourceProfile = profile,
                    rawReleases = releases.map { it.toRawReleaseEntry() },
                ),
            ),
        )

    private fun sampleDomainApp(pkg: String): InstalledApp = testApp(packageName = pkg).toDomain()

    private object FakeApkInstaller : Installer by unsupportedProxy(Installer::class.java) {
        override fun isAssetInstallable(assetName: String): Boolean = assetName.endsWith(".apk", ignoreCase = true)

        override fun choosePrimaryAsset(assets: List<GithubAsset>): GithubAsset? = assets.firstOrNull()
    }

    private class MapPackageMonitor(
        private val packages: Map<String, SystemPackageInfo>,
    ) : PackageMonitor by unsupportedProxy(PackageMonitor::class.java) {
        override suspend fun getInstalledPackageInfo(packageName: String): SystemPackageInfo? = packages[packageName]
    }

    private class DynamicPackageMonitor(
        private val targetPkg: String,
        private val infoFlow: MutableStateFlow<SystemPackageInfo>,
    ) : PackageMonitor by unsupportedProxy(PackageMonitor::class.java) {
        override fun canEnumerateInstalledPackages(): Boolean = true

        override suspend fun getAllInstalledPackageNames(): Set<String> =
            buildSet {
                add(targetPkg)
                repeat(25) { add("com.system.filler.$it") }
            }

        override suspend fun getInstalledPackageInfo(packageName: String): SystemPackageInfo? =
            if (packageName == targetPkg) infoFlow.value else null
    }

    private class InMemorySyncRepo(
        initial: InstalledApp,
    ) : InstalledAppsRepository by unsupportedProxy(InstalledAppsRepository::class.java) {
        private val rows = MutableStateFlow(mapOf(initial.packageName to initial))

        override fun getAllInstalledApps(): Flow<List<InstalledApp>> = rows.map { it.values.toList() }

        override suspend fun getAppByPackage(packageName: String): InstalledApp? = rows.value[packageName]

        override suspend fun <R> executeInTransaction(block: suspend () -> R): R = block()

        override suspend fun anchorInstallTimestampIfUnset(
            packageName: String,
            installedAt: Long,
        ) {
            val current = rows.value[packageName] ?: return
            if (current.boundAt == null) {
                rows.value = rows.value + (packageName to current.copy(boundAt = installedAt))
            }
        }

        override suspend fun updateApp(app: InstalledApp) {
            rows.value = rows.value + (app.packageName to app)
        }
    }
}

private fun <T : Any> unsupportedProxy(interfaceType: Class<T>): T =
    requireNotNull(
        interfaceType.cast(
            Proxy.newProxyInstance(interfaceType.classLoader, arrayOf<Class<*>>(interfaceType)) { proxy, method, args ->
                when (method.name) {
                    "toString" -> "unsupported ${interfaceType.simpleName}"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.firstOrNull()
                    else -> throw UnsupportedOperationException("${interfaceType.simpleName}.${method.name} not stubbed")
                }
            },
        ),
    )

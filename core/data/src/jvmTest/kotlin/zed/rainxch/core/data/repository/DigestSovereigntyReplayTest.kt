package zed.rainxch.core.data.repository

import kotlinx.coroutines.runBlocking
import zed.rainxch.core.data.local.db.AppDatabase
import zed.rainxch.core.data.local.db.DatabaseTestFixtures.inMemoryDatabase
import zed.rainxch.core.domain.model.installation.DeviceApp
import zed.rainxch.core.domain.model.installation.SystemPackageInfo
import zed.rainxch.core.domain.model.system.Platform
import zed.rainxch.core.domain.network.DigestVerifier
import zed.rainxch.core.domain.system.PackageMonitor
import zed.rainxch.core.domain.use_cases.SyncInstalledAppsUseCase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours

class DigestSovereigntyReplayTest {
    @Test
    fun prerelease_is_excluded_when_include_prereleases_is_false_and_rebuilt_detected_when_true() =
        withRepo { repo, db ->
            db.installedAppDao.insertApp(
                testApp(installed = "1.0.0-beta.1", installedCode = 100L).copy(
                    includePreReleases = false,
                    installedReleaseId = 500L,
                    installedAssetId = 5000L,
                    installedAssetDigest = DIGEST_A,
                    installedReleasePublishedAt = OCT_1,
                ),
            )
            val rebuiltPreRelease =
                testRelease(
                    id = 500L,
                    tag = "v1.0.0-beta.1",
                    publishedAt = OCT_2,
                    isPrerelease = true,
                    assets = listOf(testAsset(id = 5001L, tag = "v1.0.0-beta.1", digest = DIGEST_B)),
                )

            val excluded = repo.checkForUpdatesWithReleases(PKG, listOf(rebuiltPreRelease))
            assertFalse(excluded)

            repo.setIncludePreReleases(PKG, true)
            val hasUpdate = repo.checkForUpdatesWithReleases(PKG, listOf(rebuiltPreRelease))

            assertTrue(hasUpdate)
            val row = assertNotNull(db.installedAppDao.getAppByPackage(PKG))
            assertTrue(row.isUpdateAvailable)
            assertEquals(5001L, row.latestAssetId)
            assertEquals(DIGEST_B, row.latestAssetDigest)
        }

    @Test
    fun backend_stale_older_asset_id_in_same_release_does_not_regress_stored_latest() =
        withRepo { repo, db ->
            db.installedAppDao.insertApp(
                testApp(installed = "2.0.0", installedCode = 200L).copy(
                    installedReleaseId = 100L,
                    installedAssetId = 899L,
                    installedAssetDigest = DIGEST_A,
                    installedReleasePublishedAt = OCT_1,
                    latestVersion = "2.0.0",
                    latestReleaseId = 100L,
                    latestAssetId = 900L,
                    latestAssetDigest = DIGEST_B,
                    latestReleasePublishedAt = (Clock.System.now() - 1.hours).toString(),
                    isUpdateAvailable = true,
                ),
            )
            val staleBackendRelease =
                testRelease(
                    id = 100L,
                    tag = "2.0.0",
                    publishedAt = OCT_1,
                    assets = listOf(testAsset(id = 899L, tag = "2.0.0", digest = DIGEST_A)),
                )

            val hasUpdate = repo.checkForUpdatesWithReleases(PKG, listOf(staleBackendRelease))

            assertTrue(hasUpdate)
            val row = assertNotNull(db.installedAppDao.getAppByPackage(PKG))
            assertTrue(row.isUpdateAvailable)
            assertEquals(900L, row.latestAssetId)
            assertEquals(DIGEST_B, row.latestAssetDigest)
        }

    @Test
    fun unbound_same_tag_split_apk_is_exempt_and_never_hashes_disk() {
        val verifier = FakeDigestVerifier(digest = DIGEST_B)
        val monitor =
            FakePackageMonitor(
                info =
                    testPackageInfo(versionName = "1.0.0", versionCode = 100L).copy(
                        apkSizeBytes = 1_000L,
                        isSplitApk = true,
                        lastUpdateTime = 50_000L,
                    ),
            )
        withRepo(packageMonitor = monitor, digestVerifier = verifier) { repo, db ->
            db.installedAppDao.insertApp(testApp(installed = "1.0.0", installedCode = 100L))
            val release =
                testRelease(
                    id = 100L,
                    tag = "1.0.0",
                    publishedAt = OCT_1,
                    assets = listOf(testAsset(id = 1000L, tag = "1.0.0", size = 2_048L, digest = DIGEST_A)),
                )

            val hasUpdate = repo.checkForUpdatesWithReleases(PKG, listOf(release))

            assertFalse(hasUpdate)
            assertTrue(verifier.computed.isEmpty(), "Split APK must never trigger disk SHA-256")
        }
    }

    @Test
    fun unbound_same_tag_size_mismatch_stays_quiet_with_zero_hashing() {
        val verifier = FakeDigestVerifier(digest = DIGEST_A)
        val monitor =
            FakePackageMonitor(
                info =
                    testPackageInfo(versionName = "1.0.0", versionCode = 100L).copy(
                        apkSizeBytes = 1_000L,
                        isSplitApk = false,
                        lastUpdateTime = 50_000L,
                    ),
            )
        withRepo(packageMonitor = monitor, digestVerifier = verifier) { repo, db ->
            db.installedAppDao.insertApp(testApp(installed = "1.0.0", installedCode = 100L))
            val release =
                testRelease(
                    id = 100L,
                    tag = "1.0.0",
                    publishedAt = OCT_1,
                    assets = listOf(testAsset(id = 1000L, tag = "1.0.0", size = 2_048L, digest = DIGEST_A)),
                )

            val hasUpdate = repo.checkForUpdatesWithReleases(PKG, listOf(release))

            // Different bytes on an unbound row only say the install came from elsewhere.
            assertFalse(hasUpdate)
            assertTrue(verifier.computed.isEmpty(), "O(1) stat size mismatch must skip disk SHA-256")
            assertFalse(assertNotNull(db.installedAppDao.getAppByPackage(PKG)).isUpdateAvailable)
        }
    }

    @Test
    fun unbound_same_tag_multi_variant_claims_sibling_pins_variant_and_has_zero_ping_pong() {
        val verifier = FakeDigestVerifier(digest = DIGEST_B)
        val monitor =
            FakePackageMonitor(
                info =
                    testPackageInfo(versionName = "1.0.0", versionCode = 100L).copy(
                        apkSizeBytes = 3_000L,
                        isSplitApk = false,
                        lastUpdateTime = 55_000L,
                    ),
            )
        withRepo(packageMonitor = monitor, digestVerifier = verifier) { repo, db ->
            db.installedAppDao.insertApp(testApp(installed = "1.0.0", installedCode = 100L))
            val arm64 = testAsset(id = 1001L, tag = "1.0.0", name = "app-v1.0.0-arm64-v8a.apk", size = 2_000L, digest = DIGEST_A)
            val universal = testAsset(id = 1002L, tag = "1.0.0", name = "app-v1.0.0-universal.apk", size = 3_000L, digest = DIGEST_B)
            val release =
                testRelease(
                    id = 100L,
                    tag = "1.0.0",
                    publishedAt = OCT_1,
                    assets = listOf(arm64, universal),
                )

            val firstCheck = repo.checkForUpdatesWithReleases(PKG, listOf(release))

            assertFalse(firstCheck)
            assertEquals(1, verifier.computed.size)
            val afterFirst = assertNotNull(db.installedAppDao.getAppByPackage(PKG))
            assertFalse(afterFirst.isUpdateAvailable)
            assertEquals(1002L, afterFirst.installedAssetId)
            assertEquals(DIGEST_B, afterFirst.installedAssetDigest)
            assertEquals("app-v1.0.0-universal.apk", afterFirst.installedAssetName)
            assertEquals(1002L, afterFirst.latestAssetId)
            assertEquals(DIGEST_B, afterFirst.latestAssetDigest)
            assertEquals(55_000L, afterFirst.boundAt)
            assertEquals("universal", afterFirst.preferredAssetTokens)
            assertNotNull(afterFirst.assetGlobPattern)
            assertEquals(1, afterFirst.pickedAssetIndex)

            val secondCheck = repo.checkForUpdatesWithReleases(PKG, listOf(release))

            assertFalse(secondCheck)
            assertEquals(1, verifier.computed.size, "Second check must not re-hash or ping-pong")
            val afterSecond = assertNotNull(db.installedAppDao.getAppByPackage(PKG))
            assertFalse(afterSecond.isUpdateAvailable)
            assertEquals(1002L, afterSecond.installedAssetId)
            assertEquals(1002L, afterSecond.latestAssetId)
        }
    }

    @Test
    fun unbound_same_tag_same_size_different_digest_caches_local_digest_stays_quiet_and_skips_second_hash() {
        val verifier = FakeDigestVerifier(digest = DIGEST_LOCAL)
        val monitor =
            FakePackageMonitor(
                info =
                    testPackageInfo(versionName = "1.0.0", versionCode = 100L).copy(
                        apkSizeBytes = 2_048L,
                        isSplitApk = false,
                        lastUpdateTime = 60_000L,
                    ),
            )
        withRepo(packageMonitor = monitor, digestVerifier = verifier) { repo, db ->
            db.installedAppDao.insertApp(testApp(installed = "1.0.0", installedCode = 100L))
            val release =
                testRelease(
                    id = 100L,
                    tag = "1.0.0",
                    publishedAt = OCT_1,
                    assets = listOf(testAsset(id = 1000L, tag = "1.0.0", size = 2_048L, digest = DIGEST_A)),
                )

            val firstCheck = repo.checkForUpdatesWithReleases(PKG, listOf(release))

            assertFalse(firstCheck)
            assertEquals(1, verifier.computed.size)
            val afterFirst = assertNotNull(db.installedAppDao.getAppByPackage(PKG))
            assertFalse(afterFirst.isUpdateAvailable)
            assertNull(afterFirst.installedAssetId)
            assertEquals(DIGEST_LOCAL, afterFirst.installedAssetDigest)
            assertEquals(60_000L, afterFirst.boundAt)

            val secondCheck = repo.checkForUpdatesWithReleases(PKG, listOf(release))

            assertFalse(secondCheck, "the cached local digest is not a release binding")
            assertEquals(1, verifier.computed.size, "Cached local digest must prevent repeated disk SHA-256")
        }
    }

    @Test
    fun corrupt_stored_digest_is_healed_on_same_tag_reclaim() {
        val verifier = FakeDigestVerifier(digest = DIGEST_A)
        val monitor =
            FakePackageMonitor(
                info =
                    testPackageInfo(versionName = "1.0.0", versionCode = 100L).copy(
                        apkSizeBytes = 2_048L,
                        isSplitApk = false,
                        lastUpdateTime = 70_000L,
                    ),
            )
        withRepo(packageMonitor = monitor, digestVerifier = verifier) { repo, db ->
            db.installedAppDao.insertApp(
                testApp(installed = "1.0.0", installedCode = 100L).copy(
                    installedAssetDigest = "sha256:corrupt",
                ),
            )
            val release =
                testRelease(
                    id = 100L,
                    tag = "1.0.0",
                    publishedAt = OCT_1,
                    assets = listOf(testAsset(id = 1000L, tag = "1.0.0", size = 2_048L, digest = DIGEST_A)),
                )

            val hasUpdate = repo.checkForUpdatesWithReleases(PKG, listOf(release))

            assertFalse(hasUpdate)
            val row = assertNotNull(db.installedAppDao.getAppByPackage(PKG))
            assertEquals(DIGEST_A, row.installedAssetDigest)
            assertEquals(1000L, row.installedAssetId)
        }
    }

    @Test
    fun package_monitor_security_exception_is_isolated_and_remote_update_still_persists() {
        val throwingMonitor =
            FakePackageMonitor(
                info = null,
                onLookup = { throw SecurityException("binder denied") },
            )
        withRepo(packageMonitor = throwingMonitor) { repo, db ->
            db.installedAppDao.insertApp(testApp(installed = "1.0.0", installedCode = 100L))
            val release =
                testRelease(
                    id = 200L,
                    tag = "2.0.0",
                    publishedAt = OCT_2,
                    assets = listOf(testAsset(id = 2000L, tag = "2.0.0", digest = DIGEST_B)),
                )

            val hasUpdate = repo.checkForUpdatesWithReleases(PKG, listOf(release))

            assertTrue(hasUpdate)
            val row = assertNotNull(db.installedAppDao.getAppByPackage(PKG))
            assertTrue(row.isUpdateAvailable)
            assertEquals("2.0.0", row.latestVersion)
        }
    }

    @Test
    fun bound_same_asset_id_with_different_local_size_reports_update_with_zero_hashing() {
        val verifier = FakeDigestVerifier(digest = DIGEST_A)
        val monitor =
            FakePackageMonitor(
                info =
                    testPackageInfo(versionName = "1.0.0", versionCode = 100L).copy(
                        apkSizeBytes = 1_000L,
                        isSplitApk = false,
                        lastUpdateTime = 80_000L,
                    ),
            )
        withRepo(packageMonitor = monitor, digestVerifier = verifier) { repo, db ->
            db.installedAppDao.insertApp(
                testApp(installed = "1.0.0", installedCode = 100L).copy(
                    installedReleaseId = 99L,
                    installedAssetId = 900L,
                    installedAssetDigest = null,
                    installedReleasePublishedAt = OCT_1,
                ),
            )
            val release =
                testRelease(
                    id = 100L,
                    tag = "1.0.0",
                    publishedAt = OCT_2,
                    assets = listOf(testAsset(id = 900L, tag = "1.0.0", size = 2_048L, digest = DIGEST_A)),
                )

            val hasUpdate = repo.checkForUpdatesWithReleases(PKG, listOf(release))

            assertTrue(hasUpdate)
            assertTrue(verifier.computed.isEmpty(), "Bound O(1) stat mismatch must skip disk SHA-256")
            assertTrue(assertNotNull(db.installedAppDao.getAppByPackage(PKG)).isUpdateAvailable)
        }
    }

    @Test
    fun sync_installed_apps_anchors_unbound_row_and_unbinds_consecutive_same_version_reinstalls() {
        val monitor = MutableEnumerableMonitor()
        withRepo(packageMonitor = monitor) { repo, db ->
            val sync =
                SyncInstalledAppsUseCase(
                    packageMonitor = monitor,
                    installedAppsRepository = repo,
                    platform = Platform.ANDROID,
                    logger = NoopLogger,
                )

            // 1. Unbound row with null boundAt gets silently anchored to system lastUpdateTime.
            db.installedAppDao.insertApp(
                testApp(packageName = PKG_UNBOUND, installed = "1.0.0", installedCode = 100L).copy(
                    installedVersionName = "1.0.0",
                    boundAt = null,
                ),
            )
            // 2. Bound row that will be replaced externally with the same version twice in a row.
            db.installedAppDao.insertApp(
                testApp(packageName = PKG, installed = "1.0.0", installedCode = 100L).copy(
                    installedVersionName = "1.0.0",
                    installedReleaseId = 100L,
                    installedAssetId = 1000L,
                    installedAssetDigest = DIGEST_A,
                    boundAt = 10_000L,
                ),
            )
            monitor.packages[PKG_UNBOUND] =
                testPackageInfo(packageName = PKG_UNBOUND, versionName = "1.0.0", versionCode = 100L).copy(
                    lastUpdateTime = 12_000L,
                )
            monitor.packages[PKG] =
                testPackageInfo(packageName = PKG, versionName = "1.0.0", versionCode = 100L).copy(
                    lastUpdateTime = 20_000L,
                )

            assertTrue(sync().isSuccess)

            val anchoredUnbound = assertNotNull(db.installedAppDao.getAppByPackage(PKG_UNBOUND))
            assertEquals(12_000L, anchoredUnbound.boundAt)
            val afterFirstExternal = assertNotNull(db.installedAppDao.getAppByPackage(PKG))
            assertNull(afterFirstExternal.installedAssetId)
            assertNull(afterFirstExternal.installedAssetDigest)
            assertEquals(20_000L, afterFirstExternal.boundAt)

            // Re-cache a local digest at 20_000L, then simulate a second same-version sideload at 30_000L.
            db.installedAppDao.setLocalInstalledDigest(
                packageName = PKG,
                digest = DIGEST_LOCAL,
                boundAt = 20_000L,
            )
            monitor.packages[PKG] =
                testPackageInfo(packageName = PKG, versionName = "1.0.0", versionCode = 100L).copy(
                    lastUpdateTime = 30_000L,
                )

            assertTrue(sync().isSuccess)

            val afterSecondExternal = assertNotNull(db.installedAppDao.getAppByPackage(PKG))
            assertNull(afterSecondExternal.installedAssetDigest)
            assertEquals(30_000L, afterSecondExternal.boundAt)
        }
    }

    private fun withRepo(
        packageMonitor: PackageMonitor = FakePackageMonitor(),
        digestVerifier: DigestVerifier = FakeDigestVerifier(),
        block: suspend (InstalledAppsRepositoryImpl, AppDatabase) -> Unit,
    ) = runBlocking {
        val db = inMemoryDatabase()
        try {
            val repo =
                testRepository(
                    db = db,
                    packageMonitor = packageMonitor,
                    digestVerifier = digestVerifier,
                )
            block(repo, db)
        } finally {
            db.close()
        }
    }

    private class MutableEnumerableMonitor : PackageMonitor {
        val packages = linkedMapOf<String, SystemPackageInfo>()

        override suspend fun isPackageInstalled(packageName: String): Boolean = packages.containsKey(packageName)

        override suspend fun getInstalledPackageInfo(packageName: String): SystemPackageInfo? = packages[packageName]

        override suspend fun getAllInstalledPackageNames(): Set<String> = packages.keys.toSet()

        override suspend fun getAllInstalledApps(): List<DeviceApp> = emptyList()

        override fun canEnumerateInstalledPackages(): Boolean = true
    }

    private companion object {
        const val PKG = "com.example.app"
        const val PKG_UNBOUND = "com.example.unbound"
        const val OCT_1 = "2026-10-01T00:00:00Z"
        const val OCT_2 = "2026-10-02T00:00:00Z"
        const val DIGEST_A = "sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        const val DIGEST_B = "sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        const val DIGEST_LOCAL = "sha256:cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc"
    }
}

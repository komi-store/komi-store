package zed.rainxch.core.data.repository

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import zed.rainxch.core.data.local.db.DatabaseTestFixtures.inMemoryDatabase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PendingInstallSettlementHistoryTest {
    @Test
    fun updateAppVersionPendingDoesNotMutateBaselineOrWriteHistory() =
        runBlocking {
            val db = inMemoryDatabase()
            try {
                val repo = testRepository(db)
                db.installedAppDao.insertApp(
                    testApp(packageName = PKG, installed = "testbuild-20261211", installedCode = 23L).copy(
                        installedVersionName = "1.9.4",
                        installedAssetDigest = "sha256:cba06b5736faf67e54b07b561eae94395e774c517a7d910a54369e1263ccfbd4",
                        installedAssetUrl = "https://dl/20261211.apk",
                        boundAt = 1_000L,
                    ),
                )

                repo.updateAppVersion(
                    packageName = PKG,
                    newTag = "testbuild-20261218",
                    newReleaseId = 200L,
                    newAssetId = 201L,
                    newAssetDigest = "sha256:11507a0e2f5e69d5dfa40a62a1bd7b6ee57e6bcd85c67c9b8431b36fff21c437",
                    newReleasePublishedAt = "2026-12-18T00:00:00Z",
                    newAssetName = "androidApp-debug.apk",
                    newAssetUrl = "https://dl/20261218.apk",
                    newVersionName = "1.9.4",
                    newVersionCode = 23L,
                    signingFingerprint = "SHA",
                    isPendingInstall = true,
                    pendingInstallFilePath = "/tmp/testbuild-20261218.apk",
                    startedAt = 5_000L,
                )

                val staged = repo.getAppByPackage(PKG)!!
                assertTrue(staged.isPendingInstall)
                assertEquals("testbuild-20261211", staged.installedVersion)
                assertEquals(23L, staged.installedVersionCode)
                assertEquals("sha256:cba06b5736faf67e54b07b561eae94395e774c517a7d910a54369e1263ccfbd4", staged.installedAssetDigest)
                assertEquals(1_000L, staged.boundAt)
                assertEquals("/tmp/testbuild-20261218.apk", staged.pendingInstallFilePath)
                assertEquals("testbuild-20261218", staged.pendingInstallVersion)
                assertEquals("androidApp-debug.apk", staged.pendingInstallAssetName)
                assertEquals("sha256:11507a0e2f5e69d5dfa40a62a1bd7b6ee57e6bcd85c67c9b8431b36fff21c437", staged.pendingInstallAssetDigest)
                assertEquals(5_000L, staged.pendingInstallStartedAt)
                assertEquals(23L, staged.pendingInstallVersionCode)
                assertTrue(
                    db.updateHistoryDao
                        .getHistoryForApp(PKG)
                        .first()
                        .isEmpty(),
                )
            } finally {
                db.close()
            }
        }

    @Test
    fun settleInstallFromEventWritesExactlyOneHistoryRecordIdempotently() =
        runBlocking {
            val db = inMemoryDatabase()
            try {
                val repo = testRepository(db)
                db.installedAppDao.insertApp(
                    testApp(packageName = PKG, installed = "testbuild-20261211", installedCode = 23L).copy(
                        installedVersionName = "1.9.4",
                        installedAssetDigest = "sha256:cba06b5736faf67e54b07b561eae94395e774c517a7d910a54369e1263ccfbd4",
                        installedAssetUrl = "https://dl/20261211.apk",
                        latestVersion = "testbuild-20261218",
                        latestAssetUrl = "https://dl/20261218.apk",
                        latestVersionCode = 23L,
                        isPendingInstall = true,
                        pendingInstallFilePath = "/tmp/testbuild-20261218.apk",
                        pendingInstallVersion = "testbuild-20261218",
                        pendingInstallAssetName = "androidApp-debug.apk",
                        pendingInstallReleaseId = 200L,
                        pendingInstallAssetId = 201L,
                        pendingInstallAssetDigest = "sha256:11507a0e2f5e69d5dfa40a62a1bd7b6ee57e6bcd85c67c9b8431b36fff21c437",
                        pendingInstallStartedAt = 5_000L,
                        pendingInstallVersionCode = 23L,
                    ),
                )

                repo.settleInstallFromEvent(
                    packageName = PKG,
                    tag = "testbuild-20261218",
                    versionName = "1.9.4",
                    versionCode = 23L,
                    at = 6_000L,
                )
                repo.settleInstallFromEvent(
                    packageName = PKG,
                    tag = "testbuild-20261218",
                    versionName = "1.9.4",
                    versionCode = 23L,
                    at = 6_500L,
                )

                val settled = repo.getAppByPackage(PKG)!!
                assertFalse(settled.isPendingInstall)
                assertEquals("testbuild-20261218", settled.installedVersion)
                assertEquals("sha256:11507a0e2f5e69d5dfa40a62a1bd7b6ee57e6bcd85c67c9b8431b36fff21c437", settled.installedAssetDigest)
                assertEquals("https://dl/20261218.apk", settled.installedAssetUrl)
                assertNull(settled.pendingInstallAssetDigest)
                assertNull(settled.pendingInstallStartedAt)
                assertNull(settled.pendingInstallVersionCode)
                val history = db.updateHistoryDao.getHistoryForApp(PKG).first()
                assertEquals(1, history.size, "Concurrent/duplicate settlements must write exactly one history entry")
                assertEquals("testbuild-20261211", history.single().fromVersion)
                assertEquals("testbuild-20261218", history.single().toVersion)
                assertTrue(history.single().success)
            } finally {
                db.close()
            }
        }

    private companion object {
        const val PKG = "zed.rainxch.githubstore"
    }
}

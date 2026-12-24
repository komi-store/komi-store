package zed.rainxch.core.data.local.db.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow
import zed.rainxch.core.data.local.db.entities.InstalledAppEntity

@Dao
interface InstalledAppDao {
    @Query(
        "SELECT packageName, sourceHost FROM installed_apps WHERE updateCheckEnabled = 1 ORDER BY installedAt DESC",
    )
    suspend fun getEnabledUpdateTargets(): List<EnabledUpdateTarget>

    @Query("SELECT * FROM installed_apps ORDER BY installedAt DESC")
    fun getAllInstalledApps(): Flow<List<InstalledAppEntity>>

    @Query(
        "SELECT * FROM installed_apps " +
            "WHERE isUpdateAvailable = 1 AND updateCheckEnabled = 1 AND isPendingInstall = 0 " +
            "ORDER BY lastCheckedAt DESC",
    )
    fun getAppsWithUpdates(): Flow<List<InstalledAppEntity>>

    @Query("SELECT * FROM installed_apps WHERE packageName = :packageName")
    suspend fun getAppByPackage(packageName: String): InstalledAppEntity?

    @Query("SELECT * FROM installed_apps WHERE repoId = :repoId")
    suspend fun getAppByRepoId(repoId: Long): InstalledAppEntity?

    @Query("SELECT * FROM installed_apps WHERE repoId = :repoId")
    fun getAppByRepoIdAsFlow(repoId: Long): Flow<InstalledAppEntity?>

    @Query("SELECT * FROM installed_apps WHERE repoId = :repoId ORDER BY installedAt DESC")
    suspend fun getAppsByRepoId(repoId: Long): List<InstalledAppEntity>

    @Query("SELECT * FROM installed_apps WHERE repoId = :repoId ORDER BY installedAt DESC")
    fun getAppsByRepoIdAsFlow(repoId: Long): Flow<List<InstalledAppEntity>>

    @Query(
        "SELECT COUNT(*) FROM installed_apps WHERE isUpdateAvailable = 1 AND updateCheckEnabled = 1 AND isPendingInstall = 0",
    )
    fun getUpdateCount(): Flow<Int>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertApp(app: InstalledAppEntity)

    @Update
    suspend fun updateApp(app: InstalledAppEntity)

    @Delete
    suspend fun deleteApp(app: InstalledAppEntity)

    @Query("DELETE FROM installed_apps WHERE packageName = :packageName")
    suspend fun deleteByPackageName(packageName: String)

    @Query("SELECT packageName FROM installed_apps")
    suspend fun getTrackedPackageNames(): List<String>

    @Query(
        """
    UPDATE installed_apps
    SET isUpdateAvailable = :available,
        latestVersion = :version,
        latestAssetName = :assetName,
        latestAssetUrl = :assetUrl,
        latestAssetSize = :assetSize,
        latestReleaseId = :releaseId,
        latestAssetId = :assetId,
        latestAssetDigest = :assetDigest,
        releaseNotes = :releaseNotes,
        lastCheckedAt = :timestamp,
        latestVersionName = :latestVersionName,
        latestVersionCode = :latestVersionCode,
        latestReleasePublishedAt = :latestReleasePublishedAt,
        updateCheckMetadataJson = :updateCheckMetadataJson
    WHERE packageName = :packageName
""",
    )
    @Suppress("LongParameterList")
    suspend fun updateVersionInfo(
        packageName: String,
        available: Boolean,
        version: String?,
        assetName: String?,
        assetUrl: String?,
        assetSize: Long?,
        releaseId: Long?,
        assetId: Long?,
        assetDigest: String?,
        releaseNotes: String?,
        timestamp: Long,
        latestVersionName: String?,
        latestVersionCode: Long?,
        latestReleasePublishedAt: String?,
        updateCheckMetadataJson: String?,
    ): Int

    @Query(
        """
        UPDATE installed_apps
           SET updateCheckMetadataJson = :updateCheckMetadataJson,
               lastCheckedAt = :timestamp
         WHERE packageName = :packageName
        """,
    )
    suspend fun updateCheckMetadata(
        packageName: String,
        updateCheckMetadataJson: String,
        timestamp: Long,
    ): Int

    @Query("UPDATE installed_apps SET includePreReleases = :enabled WHERE packageName = :packageName")
    suspend fun updateIncludePreReleases(
        packageName: String,
        enabled: Boolean,
    )

    @Query("UPDATE installed_apps SET detectAssetRebuildsInRelease = :enabled WHERE packageName = :packageName")
    suspend fun updateDetectAssetRebuildsInRelease(
        packageName: String,
        enabled: Boolean,
    )

    @Query("UPDATE installed_apps SET updateCheckEnabled = :enabled WHERE packageName = :packageName")
    suspend fun updateUpdateCheckEnabled(
        packageName: String,
        enabled: Boolean,
    ): Int

    @Query(
        """
        UPDATE installed_apps
           SET assetFilterRegex = :regex,
               fallbackToOlderReleases = :fallback
         WHERE packageName = :packageName
        """,
    )
    suspend fun updateAssetFilter(
        packageName: String,
        regex: String?,
        fallback: Boolean,
    )

    @Query(
        """
        UPDATE installed_apps
           SET preferredAssetVariant = :variant,
               preferredAssetTokens = :tokens,
               assetGlobPattern = :glob,
               pickedAssetIndex = :pickedIndex,
               pickedAssetSiblingCount = :siblingCount,
               preferredVariantStale = 0
         WHERE packageName = :packageName
        """,
    )
    suspend fun updatePreferredVariant(
        packageName: String,
        variant: String?,
        tokens: String?,
        glob: String?,
        pickedIndex: Int?,
        siblingCount: Int?,
    )

    @Query(
        """
        UPDATE installed_apps
           SET preferredVariantStale = :stale
         WHERE packageName = :packageName
        """,
    )
    suspend fun updateVariantStaleness(
        packageName: String,
        stale: Boolean,
    )

    @Query("UPDATE installed_apps SET lastCheckedAt = :timestamp WHERE packageName = :packageName")
    suspend fun updateLastChecked(
        packageName: String,
        timestamp: Long,
    )

    @Query(
        """
        UPDATE installed_apps
           SET isUpdateAvailable = 0,
               updateCheckMetadataJson = :updateCheckMetadataJson,
               lastCheckedAt = :timestamp
         WHERE packageName = :packageName
        """,
    )
    suspend fun clearUpdateFlagKeepBaseline(
        packageName: String,
        timestamp: Long,
        updateCheckMetadataJson: String,
    ): Int

    @Query(
        """
        UPDATE installed_apps
           SET skippedReleaseTag = :tag,
               isUpdateAvailable = CASE WHEN :clearAvailableAndMetadata THEN 0 ELSE isUpdateAvailable END,
               updateCheckMetadataJson = CASE WHEN :clearAvailableAndMetadata THEN NULL ELSE updateCheckMetadataJson END
         WHERE packageName = :packageName
        """,
    )
    suspend fun setSkippedReleaseTag(
        packageName: String,
        tag: String?,
        clearAvailableAndMetadata: Boolean = false,
    )

    @Query(
        """
        SELECT * FROM installed_apps
         WHERE skippedReleaseTag IS NOT NULL
         ORDER BY appName COLLATE NOCASE ASC
        """,
    )
    fun getAppsWithSkippedReleaseTag(): Flow<List<InstalledAppEntity>>

    @Query(
        """
        UPDATE installed_apps
           SET installedVersion = :installedVersion,
               installedVersionName = :installedVersionName,
               installedVersionCode = :installedVersionCode,
               isUpdateAvailable = :isUpdateAvailable,
               updateCheckMetadataJson = NULL
         WHERE packageName = :packageName
        """,
    )
    suspend fun updateInstalledVersion(
        packageName: String,
        installedVersion: String,
        installedVersionName: String?,
        installedVersionCode: Long,
        isUpdateAvailable: Boolean,
    )

    @Query(
        """
        UPDATE installed_apps
           SET signingFingerprint = :signingFingerprint
         WHERE packageName = :packageName
        """,
    )
    suspend fun updateSigningFingerprint(
        packageName: String,
        signingFingerprint: String,
    )

    @Query(
        """
        UPDATE installed_apps
           SET installedReleaseId = NULL,
               installedAssetId = NULL,
               installedAssetDigest = NULL,
               installedReleasePublishedAt = NULL,
               installedAssetName = NULL,
               installedAssetUrl = NULL,
               boundAt = NULL
         WHERE packageName = :packageName
        """,
    )
    suspend fun clearInstallBinding(packageName: String)

    // Must not touch the pending identity: callers clear the path before the system confirms the install.
    @Query(
        """
        UPDATE installed_apps
           SET pendingInstallFilePath = :path,
               pendingInstallVersion = :version,
               pendingInstallAssetName = :assetName,
               isPendingInstall = CASE WHEN :path IS NULL THEN 0 ELSE 1 END
         WHERE packageName = :packageName
        """,
    )
    suspend fun updatePendingInstallFilePath(
        packageName: String,
        path: String?,
        version: String?,
        assetName: String?,
    )

    @Query(
        """
        UPDATE installed_apps
           SET boundAt = :installedAt
         WHERE packageName = :packageName
           AND boundAt IS NULL
        """,
    )
    suspend fun anchorInstallTimestampIfUnset(
        packageName: String,
        installedAt: Long,
    )

    @Query(
        """
        UPDATE installed_apps
           SET installedAssetDigest = :digest,
               boundAt = COALESCE(:boundAt, boundAt)
         WHERE packageName = :packageName
        """,
    )
    suspend fun setLocalInstalledDigest(
        packageName: String,
        digest: String,
        boundAt: Long?,
    )

    @Query(
        """
        UPDATE installed_apps
           SET installedVersion = :installedVersion,
               installedVersionName = :installedVersionName,
               installedVersionCode = :installedVersionCode,
               installedReleaseId = :releaseId,
               installedAssetId = :assetId,
               installedAssetDigest = :digest,
               installedReleasePublishedAt = :publishedAt,
               installedAssetName = COALESCE(:assetName, installedAssetName),
               boundAt = :boundAt
         WHERE packageName = :packageName
        """,
    )
    @Suppress("LongParameterList")
    suspend fun adoptMatchedTagWithIdentity(
        packageName: String,
        installedVersion: String,
        installedVersionName: String?,
        installedVersionCode: Long,
        releaseId: Long?,
        assetId: Long?,
        digest: String,
        publishedAt: String?,
        boundAt: Long,
        assetName: String? = null,
    )

    @Query(
        """
        UPDATE installed_apps
           SET installedReleasePublishedAt = :publishedAt
         WHERE packageName = :packageName
        """,
    )
    suspend fun setInstalledReleasePublishedAt(
        packageName: String,
        publishedAt: String?,
    )

    // Discarding a park drops every trace of the target: a leftover identity or start time
    // would be adopted by the next unrelated install.
    @Query(
        """
        UPDATE installed_apps
           SET pendingInstallFilePath = NULL,
               pendingInstallVersion = NULL,
               pendingInstallAssetName = NULL,
               pendingInstallReleaseId = NULL,
               pendingInstallAssetId = NULL,
               pendingInstallAssetDigest = NULL,
               pendingInstallReleasePublishedAt = NULL,
               pendingInstallStartedAt = NULL,
               pendingInstallVersionCode = NULL,
               isPendingInstall = 0
         WHERE packageName = :packageName
           AND pendingInstallFilePath IS :path
        """,
    )
    suspend fun clearPendingInstallIfPathMatches(
        packageName: String,
        path: String?,
    )

    // Parking a finished download for the user must not start the expiry clock: the 24h
    // window starts only when the APK is handed to the installer.
    @Query(
        """
        UPDATE installed_apps
           SET pendingInstallFilePath = :path,
               pendingInstallVersion = :version,
               pendingInstallAssetName = :assetName,
               pendingInstallReleaseId = :releaseId,
               pendingInstallAssetId = :assetId,
               pendingInstallAssetDigest = :digest,
               pendingInstallReleasePublishedAt = :releasePublishedAt,
               pendingInstallStartedAt = NULL,
               pendingInstallVersionCode = :versionCode,
               isPendingInstall = 1
         WHERE packageName = :packageName
        """,
    )
    @Suppress("LongParameterList")
    suspend fun stageInstall(
        packageName: String,
        path: String,
        version: String?,
        assetName: String?,
        releaseId: Long?,
        assetId: Long?,
        releasePublishedAt: String?,
        digest: String?,
        versionCode: Long? = null,
    )

    @Query(
        """
        UPDATE installed_apps
           SET isUpdateAvailable = 0,
               latestVersion = NULL,
               latestAssetName = NULL,
               latestAssetUrl = NULL,
               latestAssetSize = NULL,
               latestReleaseId = NULL,
               latestAssetId = NULL,
               latestAssetDigest = NULL,
               latestVersionName = NULL,
               latestVersionCode = NULL,
               latestReleasePublishedAt = NULL,
               releaseNotes = NULL,
               lastCheckedAt = :timestamp,
               updateCheckMetadataJson = NULL
         WHERE packageName = :packageName
        """,
    )
    suspend fun clearUpdateCheckMetadata(
        packageName: String,
        timestamp: Long,
    ): Int

    // Clears group-3 latest observation fields when selection policy changes without touching lastCheckedAt.
    @Query(
        """
        UPDATE installed_apps
           SET isUpdateAvailable = 0,
               latestVersion = NULL,
               latestAssetName = NULL,
               latestAssetUrl = NULL,
               latestAssetSize = NULL,
               latestReleaseId = NULL,
               latestAssetId = NULL,
               latestAssetDigest = NULL,
               latestVersionName = NULL,
               latestVersionCode = NULL,
               latestReleasePublishedAt = NULL,
               releaseNotes = NULL,
               updateCheckMetadataJson = NULL
         WHERE packageName = :packageName
        """,
    )
    suspend fun clearLatestObservationSnapshot(packageName: String): Int
}

data class EnabledUpdateTarget(
    val packageName: String,
    val sourceHost: String?,
)

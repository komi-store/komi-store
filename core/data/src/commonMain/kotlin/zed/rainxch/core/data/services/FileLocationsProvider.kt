package zed.rainxch.core.data.services

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

@Suppress("TooManyFunctions")
interface FileLocationsProvider {
    fun appDownloadsDir(): String

    fun userDownloadsDir(): String

    fun externalDownloadsDir(): String = userDownloadsDir()

    fun internalDownloadsDir(): String = userDownloadsDir()

    fun isInternalDownloadFallbackActive(): Boolean = false

    fun observeInternalDownloadFallback(): Flow<Boolean> = flowOf(false)

    fun activateInternalDownloadFallback() = Unit

    fun setInternalDownloadFallbackActive(active: Boolean) = Unit

    fun setExecutableIfNeeded(path: String)

    fun getCacheSizeBytes(): Long

    fun clearCacheFiles(): Boolean

    fun clearDownloadCacheFiles(): Boolean = true
}

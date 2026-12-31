package zed.rainxch.core.data.repository

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import zed.rainxch.core.data.cache.CacheManager
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.repository.CacheRepository
import zed.rainxch.core.domain.system.FileLocationsProvider

class CacheRepositoryImpl(
    private val logger: KomiStoreLogger,
    private val fileLocationsProvider: FileLocationsProvider,
    private val cacheManager: CacheManager,
) : CacheRepository {
    private val refresh = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    override fun observeCacheSize(): Flow<Long> =
        flow {
            emit(fileLocationsProvider.getCacheSizeBytes())
            refresh.collect { emit(fileLocationsProvider.getCacheSizeBytes()) }
        }.flowOn(Dispatchers.IO)

    override suspend fun clearCache() {
        fileLocationsProvider.clearCacheFiles()
        fileLocationsProvider.clearDownloadCacheFiles()
        cacheManager.clearAll()
        refresh.emit(Unit)
        logger.debug("Cache cleared successfully")
    }

    override suspend fun canSaveArchivesTo(path: String): Boolean =
        withContext(Dispatchers.IO) { fileLocationsProvider.archivesDir(path) == path }
}

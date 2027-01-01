package zed.rainxch.core.data.repository

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import zed.rainxch.core.data.cache.CacheManager
import zed.rainxch.core.data.download.CustomFolderDownloads
import zed.rainxch.core.data.download.DownloadFileKeyLock
import zed.rainxch.core.data.download.FilesInUse
import zed.rainxch.core.data.download.PartialNaming
import zed.rainxch.core.data.local.db.dao.InstalledAppDao
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.repository.CacheRepository
import zed.rainxch.core.domain.system.DownloadOrchestrator
import zed.rainxch.core.domain.system.DownloadStage
import zed.rainxch.core.domain.system.FileLocationsProvider
import zed.rainxch.core.domain.utils.AssetFileName
import java.io.File

@Suppress("LongParameterList")
class CacheRepositoryImpl(
    private val logger: KomiStoreLogger,
    private val fileLocationsProvider: FileLocationsProvider,
    private val cacheManager: CacheManager,
    private val installedAppsDao: InstalledAppDao,
    private val downloadOrchestrator: DownloadOrchestrator,
    private val fileKeyLock: DownloadFileKeyLock,
    private val customFolderDownloads: CustomFolderDownloads,
    private val filesInUse: FilesInUse? = null,
    private val isLibraryTemporary: () -> Boolean = { false },
    private val deleteFile: (File) -> Boolean = { it.delete() },
) : CacheRepository {
    private val refresh = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    override fun observeCacheSize(): Flow<Long> =
        flow {
            emit(clearableSizeBytes())
            refresh.collect { emit(clearableSizeBytes()) }
        }.flowOn(Dispatchers.IO)

    override suspend fun clearCache(): Boolean =
        withContext(Dispatchers.IO) {
            val files = clearableFiles()
            check(!isLibraryTemporary()) { "Nothing may be deleted while the library is only temporary" }
            val (deleted, locked) = files.partition(deleteFile)
            customFolderDownloads.remove(deleted.mapTo(HashSet()) { it.path })
            cacheManager.clearAll()
            refresh.emit(Unit)
            logger.debug("Cache cleared: ${deleted.size} files deleted, ${locked.size} could not be deleted")
            locked.isEmpty()
        }

    override suspend fun canSaveArchivesTo(path: String): Boolean =
        withContext(Dispatchers.IO) { fileLocationsProvider.archivesDir(path) == path }

    private suspend fun clearableSizeBytes(): Long = clearableFiles().sumOf { it.length() }

    private suspend fun clearableFiles(): List<File> {
        // Listed first, so that a download that finishes meanwhile is not in the list.
        val files = (fileLocationsProvider.clearableFiles() + customFolderDownloads.paths()).distinct().map(::File)
        val namesInUse = namesInUse()
        // A stand-in library is empty and cannot say which files still wait. Only the read above tells which one is open.
        if (isLibraryTemporary()) return emptyList()
        return files.filter { file ->
            val name = PartialNaming.assetNameOfMeta(file.name) ?: PartialNaming.assetNameOfPart(file.name) ?: file.name
            val folder = file.absoluteFile.parentFile
            folder != null &&
                file.isFile &&
                name !in namesInUse &&
                !fileKeyLock.isLocked(DownloadFileKeyLock.fileKey(folder, name))
        }
    }

    // The library is read last: a file leaves the other two only after its row names it.
    private suspend fun namesInUse(): Set<String> {
        val unfinished =
            downloadOrchestrator.downloads.value.values
                .filter { it.stage !in FINISHED_STAGES }
        val withoutEntry = filesInUse?.names().orEmpty()
        val waiting = installedAppsDao.getAllInstalledApps().first().mapNotNull { it.pendingInstallFilePath }
        return buildSet {
            addAll(withoutEntry)
            waiting.forEach { add(File(it).name) }
            unfinished.forEach { download ->
                add(AssetFileName.scoped(download.repoOwner, download.repoName, download.assetName))
                download.filePath?.let { add(File(it).name) }
            }
        }
    }

    private companion object {
        val FINISHED_STAGES = setOf(DownloadStage.Completed, DownloadStage.Cancelled, DownloadStage.Failed)
    }
}

package zed.rainxch.core.data.download

import eu.anifantakis.lib.ksafe.KSafe
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import zed.rainxch.core.data.secure.safeGet
import zed.rainxch.core.data.secure.safePut
import zed.rainxch.core.domain.system.FileLocationsProvider
import java.io.File

// A folder the user picked can hold their own files too, so Clear may only delete what is listed here.
class CustomFolderDownloads(
    private val ksafe: KSafe,
    private val fileLocationsProvider: FileLocationsProvider,
) {
    private val mutex = Mutex()

    suspend fun paths(): List<String> = ksafe.safeGet<List<String>>(K_PATHS, emptyList())

    suspend fun add(file: File) {
        if (file.absoluteFile.parent == fileLocationsProvider.userDownloadsDir()) return
        mutex.withLock {
            val saved = paths().filter { File(it).exists() }
            if (file.absolutePath !in saved) ksafe.safePut(K_PATHS, saved + file.absolutePath)
        }
    }

    suspend fun remove(deleted: Set<String>) {
        mutex.withLock {
            val saved = paths()
            val remaining = saved - deleted
            if (remaining.size != saved.size) ksafe.safePut(K_PATHS, remaining)
        }
    }

    private companion object {
        const val K_PATHS = "custom_folder_downloads"
    }
}

package zed.rainxch.core.data.services

import android.content.Context
import android.os.Environment
import android.util.Log
import eu.anifantakis.lib.ksafe.KSafe
import eu.anifantakis.lib.ksafe.KSafeWriteMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.merge
import zed.rainxch.core.data.download.DownloadDirectoryFallbackKeys
import zed.rainxch.core.data.secure.safeGetFlow
import java.io.File
import java.util.WeakHashMap

@Suppress("TooManyFunctions")
class AndroidFileLocationsProvider(
    private val context: Context,
    private val ksafe: KSafe = defaultKsafe(context.applicationContext ?: context),
) : zed.rainxch.core.data.services.FileLocationsProvider {
    @Volatile
    private var _cachedDownloadsDir: String? = null

    @Volatile
    private var _lastKnownExternalDir: String? = null

    private val fallbackState = MutableStateFlow(readPersistedFallback())

    override fun appDownloadsDir(): String {
        if (isInternalDownloadFallbackActive()) {
            val internal = internalDownloadsDirFile()
            ensureUsable(internal)
            return internal.absolutePath
        }

        _cachedDownloadsDir?.let { cached ->
            if (File(cached).isDirectory) return cached
            synchronized(this) {
                if (_cachedDownloadsDir == cached) _cachedDownloadsDir = null
            }
        }

        synchronized(this) {
            _cachedDownloadsDir?.let { cached ->
                if (File(cached).isDirectory) return cached
                _cachedDownloadsDir = null
            }
            val resolved = resolveDownloadsDir()
            if (resolved != null) {
                _cachedDownloadsDir = resolved.absolutePath
                return resolved.absolutePath
            }

            // The internal directory is only a fallback path; do not permanently cache it here.
            // The downloader marks the sticky internal fallback explicitly and reports diagnostics.
            val internal = internalDownloadsDirFile()
            ensureUsable(internal)
            return internal.absolutePath
        }
    }

    private fun resolveDownloadsDir(): File? {
        val candidates =
            listOfNotNull(
                runCatching { context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) }.getOrNull(),
                runCatching {
                    context.getExternalFilesDir(null)?.let { File(it, "downloads") }
                }.getOrNull(),
            )
        for (dir in candidates) {
            _lastKnownExternalDir = dir.absolutePath
            val ready = ensureUsable(dir)
            if (ready != null) {
                Log.i(TAG, "Downloads dir resolved: ${ready.absolutePath}")
                return ready
            }
            Log.w(TAG, "Downloads dir candidate unusable: ${dir.absolutePath}")
        }
        return null
    }

    private fun ensureUsable(dir: File): File? {
        return try {
            if (!dir.exists() && !dir.mkdirs() && !dir.exists()) {
                return null
            }
            if (!dir.isDirectory || !dir.canWrite()) return null
            dir
        } catch (t: Throwable) {
            Log.w(TAG, "Failed probing ${dir.absolutePath}: ${t.message}")
            null
        }
    }

    override fun userDownloadsDir(): String {
        return appDownloadsDir()
    }

    override fun externalDownloadsDir(): String {
        val candidates =
            listOfNotNull(
                runCatching { context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) }.getOrNull(),
                runCatching {
                    context.getExternalFilesDir(null)?.let { File(it, "downloads") }
                }.getOrNull(),
                _lastKnownExternalDir?.let(::File),
            )
        val external = candidates.firstOrNull() ?: run {
            val internal = internalDownloadsDirFile()
            ensureUsable(internal)
            return internal.absolutePath
        }
        _lastKnownExternalDir = external.absolutePath
        return external.absolutePath
    }

    override fun internalDownloadsDir(): String = internalDownloadsDirFile().absolutePath

    override fun isInternalDownloadFallbackActive(): Boolean {
        val persisted =
            runCatching {
                ksafe.getDirect(
                    DownloadDirectoryFallbackKeys.INTERNAL_FALLBACK_ACTIVE,
                    false,
                )
            }.getOrElse { fallbackState.value }
        fallbackState.value = persisted
        return persisted
    }

    override fun observeInternalDownloadFallback(): Flow<Boolean> =
        merge(
            ksafe.safeGetFlow(DownloadDirectoryFallbackKeys.INTERNAL_FALLBACK_ACTIVE, false),
            fallbackState,
        ).distinctUntilChanged()

    override fun activateInternalDownloadFallback() {
        setInternalDownloadFallbackActive(active = true)
    }

    override fun setInternalDownloadFallbackActive(active: Boolean) {
        runCatching {
            ksafe.putDirect(
                DownloadDirectoryFallbackKeys.INTERNAL_FALLBACK_ACTIVE,
                active,
                KSafeWriteMode.Plain,
            )
        }.onFailure { Log.w(TAG, "Failed to persist internal download fallback state", it) }
        fallbackState.value = active
        _cachedDownloadsDir = null
        Log.i(TAG, "Internal download fallback active=$active")
    }

    override fun setExecutableIfNeeded(path: String) {

    }

    // Keep cache clearing strictly isolated from download directories so clearing app cache
    // never deletes in-flight .part files or completed packages.
    private fun tempCacheDir(): File = File(context.cacheDir, TEMP_CACHE_SUBDIR)

    override fun getCacheSizeBytes(): Long = calculateDirSize(tempCacheDir())

    override fun clearCacheFiles(): Boolean = deleteDirectoryContents(tempCacheDir())

    // The cache-clear action is allowed to clean abandoned download directories on both the
    // external default path and the internal fallback path. In-flight cleanup itself is handled
    // by the downloader's file-key lock; clearing cache is an explicit user action.
    override fun clearDownloadCacheFiles(): Boolean {
        val dirs =
            buildSet {
                add(internalDownloadsDirFile())
                runCatching { context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) }.getOrNull()?.let(::add)
                runCatching {
                    context.getExternalFilesDir(null)?.let { File(it, "downloads") }
                }.getOrNull()?.let(::add)
                _lastKnownExternalDir?.let { add(File(it)) }
                _cachedDownloadsDir?.let { add(File(it)) }
            }
        var allDeleted = true
        for (dir in dirs) {
            if (!deleteDirectoryContents(dir)) allDeleted = false
        }
        return allDeleted
    }

    private fun internalDownloadsDirFile(): File = File(context.filesDir, "downloads")

    private fun readPersistedFallback(): Boolean =
        runCatching {
            ksafe.getDirect(
                DownloadDirectoryFallbackKeys.INTERNAL_FALLBACK_ACTIVE,
                false,
            )
        }.getOrDefault(false)

    private fun calculateDirSize(dir: File): Long {
        if (!dir.exists()) return 0L
        var size = 0L
        dir.listFiles()?.forEach { file ->
            size += if (file.isDirectory) calculateDirSize(file) else file.length()
        }
        return size
    }

    private fun deleteDirectoryContents(dir: File): Boolean {
        if (!dir.exists()) return true
        var allDeleted = true
        dir.listFiles()?.forEach { file ->
            if (file.isDirectory) {
                if (!deleteDirectoryContents(file)) allDeleted = false
                if (!file.delete()) allDeleted = false
            } else {
                if (!file.delete()) allDeleted = false
            }
        }
        return allDeleted
    }

    private companion object {
        const val TAG = "AndroidFileLocations"
        const val TEMP_CACHE_SUBDIR = "komi_temp_cache"
        val sharedDefaultKsafe = WeakHashMap<Context, KSafe>()

        fun defaultKsafe(context: Context): KSafe =
            synchronized(sharedDefaultKsafe) {
                sharedDefaultKsafe.getOrPut(context) {
                    KSafe(
                        context = context,
                        fileName = "ghs_download_fallback",
                    )
                }
            }
    }
}

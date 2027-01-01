package zed.rainxch.core.data.services

import co.touchlab.kermit.Logger
import zed.rainxch.core.domain.model.system.Platform
import zed.rainxch.core.domain.system.FileLocationsProvider
import zed.rainxch.core.domain.utils.AssetFileName
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission

@Suppress("TooManyFunctions")
class DesktopFileLocationsProvider(
    private val platform: Platform,
    private val appDownloadsDirOverride: File? = null,
    private val userDownloadsDirOverride: File? = null,
    private val tempCacheDirOverride: File? = null,
) : FileLocationsProvider {
    override fun appDownloadsDir(): String {
        val baseDir =
            appDownloadsDirOverride ?: when (platform) {
                Platform.WINDOWS -> {
                    val appData =
                        System.getenv("LOCALAPPDATA")
                            ?: (System.getProperty("user.home") + "\\AppData\\Local")
                    File(appData, "GithubStore\\Downloads")
                }

                Platform.MACOS -> {
                    val home = System.getProperty("user.home")
                    File(home, "Library/Caches/GithubStore/Downloads")
                }

                Platform.LINUX -> {
                    val cacheHome =
                        System.getenv("XDG_CACHE_HOME")
                            ?: (System.getProperty("user.home") + "/.cache")
                    File(cacheHome, "githubstore/downloads")
                }

                else -> {
                    File(System.getProperty("user.home"), ".githubstore/downloads")
                }
            }

        if (!baseDir.exists()) {
            baseDir.mkdirs()
        }

        return baseDir.absolutePath
    }

    override fun setExecutableIfNeeded(path: String) {
        if (platform == Platform.LINUX || platform == Platform.MACOS) {
            try {
                val file = File(path)
                val filePath = file.toPath()

                val perms = Files.getPosixFilePermissions(filePath).toMutableSet()

                perms.add(PosixFilePermission.OWNER_EXECUTE)
                perms.add(PosixFilePermission.GROUP_EXECUTE)
                perms.add(PosixFilePermission.OTHERS_EXECUTE)

                Files.setPosixFilePermissions(filePath, perms)
            } catch (e: Exception) {
                try {
                    Runtime.getRuntime().exec(arrayOf("chmod", "+x", path)).waitFor()
                } catch (e2: Exception) {
                    println("Warning: Could not set executable permission on $path")
                }
            }
        }
    }

    override fun userDownloadsDir(): String {
        val appSubdirName = "Komi Store Downloads"
        val downloadsDir =
            userDownloadsDirOverride ?: when (platform) {
                Platform.WINDOWS -> {
                    val userProfile =
                        System.getenv("USERPROFILE")
                            ?: System.getProperty("user.home")
                    File(userProfile, "Downloads").resolve(appSubdirName)
                }

                Platform.MACOS -> {
                    val home = System.getProperty("user.home")
                    File(home, "Downloads").resolve(appSubdirName)
                }

                Platform.LINUX -> {
                    val xdgDownloads = getXdgDownloadsDir()
                    val baseDir =
                        if (xdgDownloads != null) {
                            File(xdgDownloads)
                        } else {
                            val home = System.getProperty("user.home")
                            File(home, "Downloads")
                        }
                    baseDir.resolve(appSubdirName)
                }

                else -> {
                    File(System.getProperty("user.home"), "Downloads").resolve(appSubdirName)
                }
            }

        if (!downloadsDir.exists()) {
            downloadsDir.mkdirs()
        }

        return downloadsDir.absolutePath
    }

    override fun archivesDir(picked: String?): String {
        val downloads = File(userDownloadsDir())
        // Clear empties these two, so an archive saved inside them would not last.
        val emptiedByClear = listOf(downloads, File(appDownloadsDir())).map { it.canonicalFile }
        val dir = picked?.let { File(it) }?.takeIf { it.isDirectory && Files.isWritable(it.toPath()) }
        return if (dir != null && emptiedByClear.none { dir.canonicalFile.startsWith(it) }) dir.path else downloads.parent
    }

    fun tempCacheDir(): File =
        tempCacheDirOverride ?: when (platform) {
            Platform.WINDOWS -> {
                val appData =
                    System.getenv("LOCALAPPDATA")
                        ?: (System.getProperty("user.home") + "\\AppData\\Local")
                File(appData, "GithubStore\\Cache")
            }

            Platform.MACOS -> {
                val home = System.getProperty("user.home")
                File(home, "Library/Caches/GithubStore/TempCache")
            }

            Platform.LINUX -> {
                val cacheHome =
                    System.getenv("XDG_CACHE_HOME")
                        ?: (System.getProperty("user.home") + "/.cache")
                File(cacheHome, "githubstore/temp_cache")
            }

            else -> {
                File(System.getProperty("user.home"), ".githubstore/temp_cache")
            }
        }

    // People keep their own files next to Komi's downloads, and a subfolder can be the download folder
    // they picked or an app they unpacked. What Komi finished in a picked folder is listed on its own.
    override fun clearableFiles(): List<String> {
        val downloads = filesIn(File(userDownloadsDir())).filter { AssetFileName.looksLikeDownload(it.name) }
        return (filesIn(tempCacheDir()) + filesIn(File(appDownloadsDir())) + downloads).map { it.absolutePath }
    }

    private fun filesIn(dir: File): List<File> = dir.listFiles().orEmpty().filter { it.isFile }

    private fun getXdgDownloadsDir(): String? {
        return try {
            val userDirsFile =
                File(
                    System.getProperty("user.home"),
                    ".config/user-dirs.dirs",
                )

            if (userDirsFile.exists()) {
                userDirsFile.readLines().forEach { line ->
                    if (line.trim().startsWith("XDG_DOWNLOAD_DIR=")) {
                        val path =
                            line
                                .substringAfter("=")
                                .trim()
                                .removeSurrounding("\"")
                                .replace("\$HOME", System.getProperty("user.home"))
                        return path
                    }
                }
            }
            null
        } catch (e: Exception) {
            Logger.w { "Failed to read XDG user dirs: ${e.message}" }
            null
        }
    }
}

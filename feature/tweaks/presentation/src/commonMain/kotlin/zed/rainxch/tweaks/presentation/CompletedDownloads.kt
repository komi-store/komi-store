package zed.rainxch.tweaks.presentation

import java.io.File

internal fun collectCompletedDownloads(directories: Iterable<String>): List<File> =
    directories
        .filter { it.isNotBlank() }
        .flatMap { path -> File(path).listFiles()?.toList().orEmpty() }
        .filter { file -> file.isFile && !isPartialDownload(file.name) }
        .distinctBy { file -> file.absolutePath }

private fun isPartialDownload(name: String): Boolean {
    val lower = name.lowercase()
    return lower.endsWith(".part") || lower.endsWith(".part.meta")
}

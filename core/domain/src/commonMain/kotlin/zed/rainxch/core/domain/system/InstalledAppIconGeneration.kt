package zed.rainxch.core.domain.system

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

object InstalledAppIconGeneration {
    private val _versions = MutableStateFlow<Map<String, Long>>(emptyMap())
    val versions: StateFlow<Map<String, Long>> = _versions.asStateFlow()

    fun current(packageName: String): Long = _versions.value[packageName] ?: 0L

    fun bump(packageName: String) {
        if (packageName.isBlank()) return
        _versions.update { current ->
            val next = (current[packageName] ?: 0L) + 1L
            current + (packageName to next)
        }
    }
}

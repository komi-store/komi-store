package zed.rainxch.core.presentation.components.markdown

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import zed.rainxch.core.domain.network.MediaPayloadTooLargeException

object OversizedMarkdownImageRegistry {
    private val _knownOversizedUrls = MutableStateFlow<Set<String>>(emptySet())
    val knownOversizedUrls: StateFlow<Set<String>> = _knownOversizedUrls.asStateFlow()

    private val _approvedUrls = MutableStateFlow<Set<String>>(emptySet())
    val approvedUrls: StateFlow<Set<String>> = _approvedUrls.asStateFlow()

    private val _observedBytes = MutableStateFlow<Map<String, Long>>(emptyMap())
    val observedBytes: StateFlow<Map<String, Long>> = _observedBytes.asStateFlow()

    fun markOversized(
        cleanUrl: String,
        bytesObserved: Long? = null,
    ) {
        _knownOversizedUrls.update { it + cleanUrl }
        if (bytesObserved != null && bytesObserved > 0L) {
            _observedBytes.update { it + (cleanUrl to bytesObserved) }
        }
    }

    fun approve(cleanUrl: String) {
        _approvedUrls.update { it + cleanUrl }
    }

    fun shouldShortCircuit(cleanUrl: String): Boolean = cleanUrl in _knownOversizedUrls.value && cleanUrl !in _approvedUrls.value

    internal fun clearForTesting() {
        _knownOversizedUrls.value = emptySet()
        _approvedUrls.value = emptySet()
        _observedBytes.value = emptyMap()
    }
}

internal fun findOversizeException(throwable: Throwable?): MediaPayloadTooLargeException? =
    generateSequence(throwable) { it.cause }
        .filterIsInstance<MediaPayloadTooLargeException>()
        .firstOrNull()

package zed.rainxch.core.domain.repository

import kotlinx.coroutines.flow.StateFlow

interface DescriptionTranslator {
    // Original text to its translation. Empty while automatic translation is off.
    val translations: StateFlow<Map<String, String>>

    // Originals on the screen whose translation is on its way. Empty while the service gets a pause.
    val pending: StateFlow<Set<String>>

    // Runs until it is cancelled: call it for as long as the description is on the screen.
    suspend fun keepTranslated(description: String)
}

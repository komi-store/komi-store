package zed.rainxch.core.domain.system

import kotlinx.coroutines.flow.StateFlow

interface DatabaseRecoverySource {
    val recoveryNotice: StateFlow<Notice?>

    fun consumeRecoveryNotice(): Notice?

    data class Notice(
        val fromVersion: Int,
        val backupPath: String,
        val droppedTables: Set<String> = emptySet(),
        val wasRecreated: Boolean,
    )
}

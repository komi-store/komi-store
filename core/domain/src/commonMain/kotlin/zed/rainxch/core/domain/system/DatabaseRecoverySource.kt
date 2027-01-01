package zed.rainxch.core.domain.system

import kotlinx.coroutines.flow.StateFlow

interface DatabaseRecoverySource {
    val recoveryNotice: StateFlow<Notice?>

    // While true, the library is an empty stand-in. Nothing may be deleted because it is missing there: the
    // stored database can still know it. Decided when the database opens, so ask only after a first read.
    val isTemporarySession: Boolean

    fun consumeRecoveryNotice(): Notice?

    data class Notice(
        val outcome: Outcome,
        val backupPath: String?,
    )

    enum class Outcome {
        RESTORED,
        PARTLY_RESTORED,
        STARTED_EMPTY,

        // The stored database could not be opened and was left as it is; this session runs on a temporary one.
        UNAVAILABLE,
    }
}

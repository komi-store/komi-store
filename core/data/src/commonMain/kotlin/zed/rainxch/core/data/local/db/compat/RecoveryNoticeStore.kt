package zed.rainxch.core.data.local.db.compat

import zed.rainxch.core.domain.system.DatabaseRecoverySource.Notice
import zed.rainxch.core.domain.system.DatabaseRecoverySource.Outcome

// A recovery often runs in a background process that has no screen, so its notice waits in a file
// next to the database until the user has seen it.
internal class RecoveryNoticeStore(
    private val files: DatabaseFileOperations,
) {
    fun save(
        databasePath: String,
        notice: Notice,
    ) {
        files.writeText(noticePath(databasePath), "${notice.outcome.name}\n${notice.backupPath.orEmpty()}")
    }

    fun load(databasePath: String): Notice? {
        val lines = files.readText(noticePath(databasePath))?.lines().orEmpty()
        val outcome = Outcome.entries.firstOrNull { it.name == lines.firstOrNull() }
        return outcome?.let { Notice(it, lines.getOrNull(1)?.ifBlank { null }) }
    }

    fun clear(databasePath: String) {
        files.delete(noticePath(databasePath))
    }

    private fun noticePath(databasePath: String): String = "$databasePath.notice"
}

internal fun DatabaseConversionResult.toNotice(): Notice? =
    when (this) {
        is DatabaseConversionResult.SalvagedFromNewer -> {
            val outcome =
                when {
                    skippedTables.any { it in LIBRARY_TABLES } && filledTables.none { it in LIBRARY_TABLES } -> {
                        Outcome.STARTED_EMPTY
                    }

                    skippedTables.any { it in DatabaseSchema.CURRENT.contract.required } -> {
                        Outcome.PARTLY_RESTORED
                    }

                    else -> {
                        Outcome.RESTORED
                    }
                }
            Notice(outcome, backupPath)
        }

        is DatabaseConversionResult.Recreated -> {
            Notice(Outcome.STARTED_EMPTY, backupPath)
        }

        is DatabaseConversionResult.BackedUpForUpgrade,
        is DatabaseConversionResult.NoConversion,
        -> {
            null
        }
    }

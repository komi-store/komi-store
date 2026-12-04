package zed.rainxch.core.data.local.db.compat

import zed.rainxch.core.data.local.db.AppDatabase

internal sealed interface DatabaseGateState {
    data object Preparing : DatabaseGateState

    data class Ready(
        val database: AppDatabase,
    ) : DatabaseGateState

    data class Recoverable(
        val failure: DatabaseConversionBlockedException,
    ) : DatabaseGateState

    data class Blocked(
        val cause: Throwable,
    ) : DatabaseGateState
}

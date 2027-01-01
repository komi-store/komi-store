package zed.rainxch.core.data.local.db.compat

internal fun beforeCrash(action: (Throwable) -> Unit) {
    val previous = Thread.getDefaultUncaughtExceptionHandler()
    Thread.setDefaultUncaughtExceptionHandler { thread, crash ->
        val _ = runCatching { action(crash) }
        previous?.uncaughtException(thread, crash)
    }
}

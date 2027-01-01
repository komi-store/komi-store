package zed.rainxch.core.domain.system

interface SystemInstallSerializer {
    suspend fun awaitFreeAndMarkPending(
        packageName: String,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    )

    fun markCompleted(packageName: String)

    // Package-aware release used by the install reconciler. Legacy implementations only expose
    // markCompleted; the default keeps them source-compatible with the existing gate semantics.
    fun releasePending(packageName: String) {
        markCompleted(packageName)
    }

    fun onAppResumed()

    companion object {
        const val DEFAULT_TIMEOUT_MS: Long = 15_000L
    }
}

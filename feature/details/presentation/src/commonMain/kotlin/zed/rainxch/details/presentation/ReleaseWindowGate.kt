package zed.rainxch.details.presentation

internal enum class ReleaseWindowOwner {
    Initial,
    Deferred,
    Retry,
    Refresh,
}

internal data class ReleaseWindowLease(
    val pageGeneration: Long,
    val windowToken: Long,
    val owner: ReleaseWindowOwner,
)

// Single authority for Details read lifecycle: coordinates exclusive release windows,
// page-generation invalidation on SceneRegistry teardown/reload, and README write ownership.
// All operations are O(1) in-memory and synchronized because Job.invokeOnCompletion callbacks
// and coroutine continuations may run on arbitrary dispatcher threads.
internal class ReleaseWindowGate {
    private val lock = Any()
    private var pageGeneration: Long = 0L
    private var windowSequence: Long = 0L
    private var readmeSequence: Long = 0L
    private var activeLease: ReleaseWindowLease? = null

    val currentPageGeneration: Long
        get() = synchronized(lock) { pageGeneration }

    val currentWindowToken: Long
        get() = synchronized(lock) { windowSequence }

    val activeOwner: ReleaseWindowOwner?
        get() = synchronized(lock) { activeLease?.owner }

    fun advancePageGeneration(): Long =
        synchronized(lock) {
            activeLease = null
            windowSequence++
            readmeSequence++
            ++pageGeneration
        }

    fun tryAcquire(owner: ReleaseWindowOwner): ReleaseWindowLease? =
        synchronized(lock) {
            if (activeLease != null) return null
            val lease =
                ReleaseWindowLease(
                    pageGeneration = pageGeneration,
                    windowToken = ++windowSequence,
                    owner = owner,
                )
            activeLease = lease
            lease
        }

    // Allows an explicit user Refresh to supersede an in-flight slow Initial window once the header
    // is visible, while still serializing against active user-initiated Refresh/Retry/Deferred windows.
    fun tryAcquireOrPreemptInitial(owner: ReleaseWindowOwner): ReleaseWindowLease? =
        synchronized(lock) {
            val current = activeLease
            if (current != null && current.owner != ReleaseWindowOwner.Initial) return null
            val lease =
                ReleaseWindowLease(
                    pageGeneration = pageGeneration,
                    windowToken = ++windowSequence,
                    owner = owner,
                )
            activeLease = lease
            lease
        }

    fun release(lease: ReleaseWindowLease) {
        synchronized(lock) {
            if (activeLease == lease) {
                activeLease = null
            }
        }
    }

    fun isActive(lease: ReleaseWindowLease): Boolean =
        synchronized(lock) {
            lease.pageGeneration == pageGeneration && activeLease == lease
        }

    fun isWindowCurrent(
        pageGen: Long,
        windowToken: Long,
    ): Boolean =
        synchronized(lock) {
            pageGen == pageGeneration && windowToken == windowSequence
        }

    fun isPageCurrent(pageGen: Long): Boolean =
        synchronized(lock) {
            pageGen == pageGeneration
        }

    fun nextReadmeToken(): Long =
        synchronized(lock) {
            ++readmeSequence
        }

    fun isReadmeCurrent(
        pageGen: Long,
        readmeToken: Long,
    ): Boolean =
        synchronized(lock) {
            pageGen == pageGeneration && readmeToken == readmeSequence
        }
}

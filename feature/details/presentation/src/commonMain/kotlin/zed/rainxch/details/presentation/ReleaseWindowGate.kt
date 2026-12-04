package zed.rainxch.details.presentation

internal class ReleaseWindowGate {
    private var sequence: Long = 0L
    private var active: Long? = null

    fun tryAcquire(): Long? {
        if (active != null) return null
        val token = ++sequence
        active = token
        return token
    }

    fun release(token: Long) {
        if (active == token) active = null
    }

    fun reset() {
        active = null
    }

    fun isActive(token: Long): Boolean = active == token
}

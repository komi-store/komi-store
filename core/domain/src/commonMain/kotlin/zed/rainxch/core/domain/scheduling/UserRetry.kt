package zed.rainxch.core.domain.scheduling

import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

// Marks the requests of a Retry or pull-to-refresh tap. They may pass a short pause that other requests respect.
object UserRetry :
    CoroutineContext.Element,
    CoroutineContext.Key<UserRetry> {
    override val key: CoroutineContext.Key<*> get() = this
}

fun userRetryIf(isTapped: Boolean): CoroutineContext = if (isTapped) UserRetry else EmptyCoroutineContext

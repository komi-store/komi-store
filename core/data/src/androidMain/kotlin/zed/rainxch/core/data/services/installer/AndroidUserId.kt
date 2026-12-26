package zed.rainxch.core.data.services.installer

// UserHandle.getUserId and PER_USER_RANGE are hidden from the public Android SDK.
private const val UIDS_PER_USER = 100_000

internal fun userIdForUid(uid: Int): Int = uid / UIDS_PER_USER

package zed.rainxch.core.domain.repository

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import zed.rainxch.core.domain.model.mirror.MirrorConfig
import zed.rainxch.core.domain.model.mirror.MirrorPreference
import zed.rainxch.core.domain.model.mirror.MirrorRemoved

@Suppress("TooManyFunctions")
interface MirrorRepository {
    fun observeCatalog(): Flow<List<MirrorConfig>>

    suspend fun refreshCatalog(): Result<Unit>

    suspend fun refreshCatalog(userInitiated: Boolean): Result<Unit> = refreshCatalog()

    fun notifyMirrorFailureRefreshIfDue() {}

    fun observePreference(): Flow<MirrorPreference>

    fun observePreferredFirstId(): Flow<String?> = flowOf(null)

    suspend fun setPreference(pref: MirrorPreference)

    fun observeCustomTemplate(): Flow<String>

    suspend fun setCustomTemplate(template: String)

    fun observeMeasuredLatencies(): Flow<Map<String, Int>>

    suspend fun measureLatencies(): Result<Map<String, Int>>

    suspend fun measureLatencies(userInitiated: Boolean): Result<Map<String, Int>> = measureLatencies()

    fun observeRemovedNotices(): Flow<MirrorRemoved>

    suspend fun markRemovedNoticeShown(notice: MirrorRemoved) {}
}

package zed.rainxch.core.data.repository

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import co.touchlab.kermit.Logger
import eu.anifantakis.lib.ksafe.KSafe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import zed.rainxch.core.data.secure.KSafeMigrationGate
import zed.rainxch.core.data.secure.safeDelete
import zed.rainxch.core.data.secure.safeGet
import zed.rainxch.core.data.secure.safeGetFlow
import zed.rainxch.core.data.secure.safePut
import zed.rainxch.core.domain.repository.AnnouncementsCacheStore
import java.io.IOException

class AnnouncementsCacheStoreImpl(
    private val ksafe: KSafe,
    private val legacyDataStore: DataStore<Preferences>,
    appScope: CoroutineScope,
) : AnnouncementsCacheStore {
    private val logger = Logger.withTag("AnnouncementsCacheStore")
    private val migrationGate = KSafeMigrationGate(appScope) { migrateIfNeeded() }

    override fun getCachedPayload(): Flow<String?> =
        flow {
            migrationGate.await()
            emitAll(
                ksafe.safeGetFlow<String?>(K_CACHED_PAYLOAD, null).map { it?.takeIf { v -> v.isNotEmpty() } },
            )
        }

    override suspend fun setCachedPayload(payload: String?) {
        migrationGate.await()
        if (payload == null) {
            ksafe.safeDelete(K_CACHED_PAYLOAD)
        } else {
            ksafe.safePut(K_CACHED_PAYLOAD, payload)
        }
    }

    private suspend fun migrateIfNeeded() {
        val existing = ksafe.safeGet<String?>(K_CACHED_PAYLOAD, null)
        val legacy =
            try {
                legacyDataStore.data.first()[stringPreferencesKey("announcements_cached_payload")]
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            }
        if (!legacy.isNullOrEmpty()) {
            if (existing == null) {
                if (!ksafe.safePut(K_CACHED_PAYLOAD, legacy)) return
            }
            try {
                legacyDataStore.edit {
                    it.remove(stringPreferencesKey("announcements_cached_payload"))
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: IOException) {
                logger.w("legacy clear failed: ${e.message}")
            }
        }
    }

    private companion object {
        const val K_CACHED_PAYLOAD = "announcements_cached_payload"
    }
}

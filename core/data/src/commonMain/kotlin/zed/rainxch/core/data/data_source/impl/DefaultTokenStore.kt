package zed.rainxch.core.data.data_source.impl

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import eu.anifantakis.lib.ksafe.KSafe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import zed.rainxch.core.data.data_source.TokenStore
import zed.rainxch.core.data.dto.GithubDeviceTokenSuccessDto
import zed.rainxch.core.data.secure.KSafeMigrationGate
import zed.rainxch.core.data.secure.safeDelete
import zed.rainxch.core.data.secure.safeGet
import zed.rainxch.core.data.secure.safeGetFlow
import zed.rainxch.core.data.secure.safePut
import kotlin.time.Clock

class DefaultTokenStore(
    private val ksafe: KSafe,
    private val legacyDataStore: DataStore<Preferences>,
) : TokenStore {
    private val tokenKey = TOKEN_KEY_NAME
    private val legacyKey = stringPreferencesKey("token")
    private val json = Json { ignoreUnknownKeys = true }
    private val migrationGate = KSafeMigrationGate { migrateIfNeeded() }

    override suspend fun save(token: GithubDeviceTokenSuccessDto) {
        migrationGate.await()
        val stamped =
            token.copy(
                savedAtEpochMillis = token.savedAtEpochMillis ?: Clock.System.now().toEpochMilliseconds(),
            )
        ksafe.safePut(tokenKey, stamped)
    }

    override fun tokenFlow(): Flow<GithubDeviceTokenSuccessDto?> =
        flow {
            migrationGate.await()
            emitAll(ksafe.safeGetFlow<GithubDeviceTokenSuccessDto?>(tokenKey, null))
        }

    override suspend fun currentToken(): GithubDeviceTokenSuccessDto? {
        migrationGate.await()
        return ksafe.safeGet<GithubDeviceTokenSuccessDto?>(tokenKey, null)
    }

    override fun blockingCurrentToken(): GithubDeviceTokenSuccessDto? = runBlocking { currentToken() }

    override suspend fun clear() {
        migrationGate.await()
        ksafe.safeDelete(tokenKey)
        try {
            legacyDataStore.edit { it.remove(legacyKey) }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            // Best-effort cleanup of legacy key.
        }
    }

    override suspend fun isTokenExpired(): Boolean {
        val token = currentToken() ?: return true
        val savedAt = token.savedAtEpochMillis ?: return false
        val expiresIn = token.expiresIn ?: return false
        val expiresAtMillis = savedAt + (expiresIn * 1000L)
        return Clock.System.now().toEpochMilliseconds() > expiresAtMillis
    }

    private suspend fun migrateIfNeeded() {
        val existing = ksafe.safeGet<GithubDeviceTokenSuccessDto?>(tokenKey, null)
        val legacyRaw = if (existing == null) readLegacyTokenRaw() else null
        val parsed =
            legacyRaw?.let { raw ->
                runCatching { json.decodeFromString(GithubDeviceTokenSuccessDto.serializer(), raw) }.getOrNull()
            }
        if (parsed != null && ksafe.safePut(tokenKey, parsed)) {
            clearLegacyToken()
        }
    }

    private suspend fun readLegacyTokenRaw(): String? =
        try {
            legacyDataStore.data.first()[legacyKey]
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }

    private suspend fun clearLegacyToken() {
        try {
            legacyDataStore.edit { it.remove(legacyKey) }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            // Ignore legacy cleanup failure after successful KSafe write.
        }
    }

    private companion object {
        const val TOKEN_KEY_NAME = "github_token"
    }
}

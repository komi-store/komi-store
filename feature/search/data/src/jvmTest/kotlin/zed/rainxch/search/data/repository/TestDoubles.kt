package zed.rainxch.search.data.repository

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import zed.rainxch.core.data.data_source.TokenStore
import zed.rainxch.core.data.dto.GithubDeviceTokenSuccessDto
import zed.rainxch.core.data.local.db.dao.CacheDao
import zed.rainxch.core.data.local.db.entities.CacheEntryEntity
import zed.rainxch.core.domain.model.account.HostToken
import zed.rainxch.core.domain.model.account.SessionSnapshot
import zed.rainxch.core.domain.model.account.TokenValidation
import zed.rainxch.core.domain.model.account.UserProfile
import zed.rainxch.core.domain.repository.HostTokenRepository
import zed.rainxch.core.domain.repository.UserSessionRepository

internal class FakeTokenStore(
    private val token: GithubDeviceTokenSuccessDto?,
) : TokenStore {
    override fun tokenFlow(): Flow<GithubDeviceTokenSuccessDto?> = flowOf(token)

    override suspend fun currentToken(): GithubDeviceTokenSuccessDto? = token

    override fun blockingCurrentToken(): GithubDeviceTokenSuccessDto? = token

    override suspend fun save(token: GithubDeviceTokenSuccessDto) = Unit

    override suspend fun clear() = Unit

    override suspend fun isTokenExpired(): Boolean = false
}

internal class EmptyCacheDao : CacheDao {
    override suspend fun getValid(
        key: String,
        now: Long,
    ): CacheEntryEntity? = null

    override suspend fun getAny(key: String): CacheEntryEntity? = null

    override suspend fun getValidByPrefix(
        prefix: String,
        now: Long,
    ): List<CacheEntryEntity> = emptyList()

    override suspend fun put(entry: CacheEntryEntity) = Unit

    override suspend fun delete(key: String) = Unit

    override suspend fun deleteIfMatches(
        key: String,
        cachedAt: Long,
    ) = Unit

    override suspend fun deleteByPrefix(prefix: String) = Unit

    override suspend fun deleteExpired(now: Long) = Unit

    override suspend fun deleteAll() = Unit
}

internal class FakeUserSessionRepository : UserSessionRepository {
    override fun isUserLoggedIn(): Flow<Boolean> = flowOf(false)

    override fun getUser(): Flow<UserProfile?> = flowOf(null)

    override suspend fun isCurrentlyUserLoggedIn(): Boolean = false

    override val lastKnownSession: SessionSnapshot? = null

    override suspend fun primeSession() = Unit

    override fun clearLastKnownSession() = Unit

    override val sessionExpiredEvent: SharedFlow<Unit> = MutableSharedFlow()

    override suspend fun notifySessionExpired(tokenKey: String?) = Unit

    override suspend fun notifyRequestSucceeded(tokenKey: String?) = Unit

    override suspend fun logout() = Unit
}

internal class FakeHostTokenRepository : HostTokenRepository {
    override fun observeAll(): Flow<List<HostToken>> = emptyFlow()

    override suspend fun get(host: String): HostToken? = null

    override suspend fun set(
        host: String,
        token: String,
        displayName: String?,
    ) = Unit

    override suspend fun delete(host: String) = Unit

    override suspend fun validate(
        host: String,
        token: String,
    ): Result<TokenValidation> = Result.failure(UnsupportedOperationException())
}

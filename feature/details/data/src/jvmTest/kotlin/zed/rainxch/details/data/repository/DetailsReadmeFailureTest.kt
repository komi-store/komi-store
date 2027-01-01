package zed.rainxch.details.data.repository

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import zed.rainxch.core.data.cache.CacheManager
import zed.rainxch.core.data.data_source.TokenStore
import zed.rainxch.core.data.dto.GithubDeviceTokenSuccessDto
import zed.rainxch.core.data.local.db.dao.CacheDao
import zed.rainxch.core.data.local.db.entities.CacheEntryEntity
import zed.rainxch.core.data.network.BackendApiClient
import zed.rainxch.core.data.network.HttpStatusException
import zed.rainxch.core.data.services.LocalizationManager
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.settings.ProxyConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class DetailsReadmeFailureTest {
    @Test
    fun missingReadmeIsEmptyAndNotAFailure() =
        runBlocking {
            assertNull(repository(HttpStatusCode.NotFound).getReadme("acme", "app", "main"))
        }

    @Test
    fun serverErrorIsAFailureAndNotAnEmptyReadme() =
        runBlocking {
            val error =
                assertFailsWith<HttpStatusException> {
                    repository(HttpStatusCode.InternalServerError).getReadme("acme", "app", "main")
                }
            assertEquals(500, error.statusCode)
        }

    @Test
    fun serverErrorServesTheSavedReadme() =
        runBlocking {
            val saved =
                CacheEntryEntity(
                    key = "details:readme:v4:acme/app",
                    jsonData = """{"content":"saved text","languageCode":"en","path":"README.md"}""",
                    cachedAt = 1L,
                    expiresAt = 2L,
                )
            assertEquals(
                Triple("saved text", "en", "README.md"),
                repository(HttpStatusCode.InternalServerError, saved).getReadme("acme", "app", "main"),
            )
        }

    private fun repository(
        status: HttpStatusCode,
        saved: CacheEntryEntity? = null,
    ) = DetailsRepositoryImpl(
        httpClientProvider = { HttpClient(MockEngine { respond("", status) }) },
        backendApiClient =
            BackendApiClient(
                proxyConfigFlow = MutableStateFlow(ProxyConfig.None),
                tokenStore = SignedOutTokenStore,
                clientFactory = { HttpClient(MockEngine { respond("", status) }) },
            ),
        localizationManager = EnglishLocalization,
        logger = SilentLogger,
        cacheManager = CacheManager(SingleEntryCacheDao(saved)),
        forgejoClientRegistry = null,
        tokenStore = SignedOutTokenStore,
    )

    private class SingleEntryCacheDao(
        private var entry: CacheEntryEntity?,
    ) : CacheDao {
        override suspend fun getValid(
            key: String,
            now: Long,
        ): CacheEntryEntity? = getAny(key)?.takeIf { it.expiresAt > now }

        override suspend fun getAny(key: String): CacheEntryEntity? = entry?.takeIf { it.key == key }

        override suspend fun getValidByPrefix(
            prefix: String,
            now: Long,
        ): List<CacheEntryEntity> = emptyList()

        override suspend fun put(entry: CacheEntryEntity) {
            this.entry = entry
        }

        override suspend fun delete(key: String) = Unit

        override suspend fun deleteIfMatches(
            key: String,
            cachedAt: Long,
        ) = Unit

        override suspend fun deleteByPrefix(prefix: String) = Unit

        override suspend fun deleteExpired(now: Long) = Unit

        override suspend fun deleteAll() = Unit
    }

    private object SignedOutTokenStore : TokenStore {
        override fun tokenFlow(): Flow<GithubDeviceTokenSuccessDto?> = flowOf(null)

        override suspend fun currentToken(): GithubDeviceTokenSuccessDto? = null

        override fun blockingCurrentToken(): GithubDeviceTokenSuccessDto? = null

        override suspend fun save(token: GithubDeviceTokenSuccessDto) = Unit

        override suspend fun clear() = Unit

        override suspend fun isTokenExpired(): Boolean = false
    }

    private object EnglishLocalization : LocalizationManager {
        override fun getCurrentLanguageCode(): String = "en"

        override fun getPrimaryLanguageCode(): String = "en"

        override fun getSystemLanguageTag(): String = "en-US"

        override fun setActiveLanguageTag(tag: String?) = Unit
    }

    private object SilentLogger : KomiStoreLogger {
        override fun debug(message: String) = Unit

        override fun info(message: String) = Unit

        override fun warn(
            message: String,
            throwable: Throwable?,
        ) = Unit

        override fun error(
            message: String,
            throwable: Throwable?,
        ) = Unit
    }
}

package zed.rainxch.core.data.network

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import zed.rainxch.core.domain.model.account.HostNames
import zed.rainxch.core.domain.model.account.HostToken
import zed.rainxch.core.domain.model.account.TokenValidation
import zed.rainxch.core.domain.repository.HostTokenRepository
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ForgeAssetAuthTest {
    private val store = FakeHostTokenRepository()

    @Test
    fun usesTheTokenSavedForASelfHostedForge() =
        runBlocking {
            store.set("git.example.com", "gitea-token", null)
            assertEquals(
                "gitea-token",
                ForgeAssetAuth.tokenFor("https://git.example.com/owner/app/releases/download/v1/app.apk", store),
            )
        }

    @Test
    fun keepsThePortOfTheHost() =
        runBlocking {
            store.set("git.example.com:3000", "port-token", null)
            assertEquals(
                "port-token",
                ForgeAssetAuth.tokenFor("https://git.example.com:3000/attachments/abc", store),
            )
        }

    @Test
    fun leavesGithubAndPlainHttpAlone() =
        runBlocking {
            store.set(HostNames.GITHUB, "gh-token", null)
            store.set("git.example.com", "gitea-token", null)
            assertNull(ForgeAssetAuth.tokenFor("https://github.com/o/r/releases/download/v1/a.apk", store))
            assertNull(ForgeAssetAuth.tokenFor("https://objects.githubusercontent.com/x", store))
            assertNull(ForgeAssetAuth.tokenFor("http://git.example.com/o/r/a.apk", store))
        }

    @Test
    fun returnsNullWithoutASavedToken() =
        runBlocking {
            assertNull(ForgeAssetAuth.tokenFor("https://codeberg.org/o/r/releases/download/v1/a.apk", store))
            assertNull(ForgeAssetAuth.tokenFor("https://codeberg.org/o/r/a.apk", null))
        }

    private class FakeHostTokenRepository : HostTokenRepository {
        private val tokens = MutableStateFlow<List<HostToken>>(emptyList())

        override fun observeAll(): Flow<List<HostToken>> = tokens

        override suspend fun get(host: String): HostToken? {
            val normalized = HostNames.normalize(host)
            return tokens.value.firstOrNull { it.host == normalized }
        }

        override suspend fun set(
            host: String,
            token: String,
            displayName: String?,
        ) {
            val key = HostNames.normalize(host)
            tokens.value = tokens.value.filterNot { it.host == key } +
                HostToken(host = key, token = token, displayName = displayName, createdAtEpochMillis = 0L)
        }

        override suspend fun delete(host: String) {
            val key = HostNames.normalize(host)
            tokens.value = tokens.value.filterNot { it.host == key }
        }

        override suspend fun validate(
            host: String,
            token: String,
        ): Result<TokenValidation> = Result.failure(UnsupportedOperationException())
    }
}

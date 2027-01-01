package zed.rainxch.core.data.repository

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import zed.rainxch.core.data.local.db.DatabaseTestFixtures
import zed.rainxch.core.data.network.BackendApiClient
import zed.rainxch.core.data.scheduling.FakeTokenStore
import zed.rainxch.core.domain.model.error.StarUpdateException
import zed.rainxch.core.domain.model.system.Platform
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class StarUpdateFailureTest {
    @Test
    fun a_star_change_that_github_refuses_fails_with_its_status_code() =
        runBlocking<Unit> {
            val db = DatabaseTestFixtures.inMemoryDatabase()
            var answer = HttpStatusCode.OK
            val client = HttpClient(MockEngine { respond("", answer) })
            val backend = BackendApiClient(MutableStateFlow(OFFLINE_PROXY), FakeTokenStore(), clientFactory = { client })
            try {
                val repository =
                    StarredRepositoryImpl(
                        starredRepoDao = db.starredReposDao,
                        installedAppsDao = db.installedAppDao,
                        platform = Platform.ANDROID,
                        backendApiClient = backend,
                        httpClientOverride = client,
                    )

                listOf(401, 403, 404, 500).forEach { code ->
                    answer = HttpStatusCode.fromValue(code)
                    listOf(true, false).forEach { starred ->
                        val error = repository.setStarred("acme", "app", starred).exceptionOrNull()
                        assertEquals(code, assertIs<StarUpdateException>(error).statusCode)
                    }
                }
            } finally {
                backend.close()
                client.close()
                db.close()
            }
        }
}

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
import zed.rainxch.core.domain.model.error.ActionNotAllowedException
import zed.rainxch.core.domain.model.system.Platform
import kotlin.test.Test
import kotlin.test.assertIs

class StarForbiddenTest {
    @Test
    fun a_star_that_github_forbids_fails_as_not_allowed_for_the_account() =
        runBlocking<Unit> {
            val db = DatabaseTestFixtures.inMemoryDatabase()
            val client = HttpClient(MockEngine { respond("", HttpStatusCode.Forbidden) })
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

                assertIs<ActionNotAllowedException>(repository.setStarred("acme", "app", starred = true).exceptionOrNull())
            } finally {
                backend.close()
                client.close()
                db.close()
            }
        }
}

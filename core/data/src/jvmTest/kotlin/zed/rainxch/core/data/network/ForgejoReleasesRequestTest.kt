package zed.rainxch.core.data.network

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ForgejoReleasesRequestTest {
    @Test
    fun a_repo_with_releases_turned_off_has_no_releases() =
        runBlocking {
            assertEquals(Result.success(emptyList()), releases(HttpStatusCode.NotFound))
        }

    @Test
    fun any_other_error_is_still_a_failure() =
        runBlocking {
            assertTrue(releases(HttpStatusCode.InternalServerError).isFailure)
        }

    private suspend fun releases(status: HttpStatusCode) =
        HttpClient(MockEngine { respondError(status) })
            .use { it.getForgejoReleases("https://codeberg.org/api/v1/repos/team/app/releases", perPage = 50, page = 1) }
}

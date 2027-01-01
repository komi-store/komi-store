package zed.rainxch.core.data.repository

import io.ktor.http.HttpStatusCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class StarStateTest {
    @Test
    fun no_content_means_starred() {
        assertEquals(true, starStateOf(HttpStatusCode.NoContent))
    }

    @Test
    fun not_found_means_not_starred() {
        assertEquals(false, starStateOf(HttpStatusCode.NotFound))
    }

    @Test
    fun signed_out_or_an_error_means_unknown() {
        assertNull(starStateOf(HttpStatusCode.Unauthorized))
        assertNull(starStateOf(HttpStatusCode.Forbidden))
        assertNull(starStateOf(HttpStatusCode.InternalServerError))
    }
}

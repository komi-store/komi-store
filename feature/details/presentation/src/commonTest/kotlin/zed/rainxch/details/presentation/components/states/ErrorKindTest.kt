package zed.rainxch.details.presentation.components.states

import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals

class ErrorKindTest {
    @Test
    fun a_failed_connection_is_offline_whatever_its_text_says() {
        assertEquals(ErrorKind.OFFLINE, IOException("unexpected end of stream on https://api.github-store.org/...").toErrorKind())
        assertEquals(ErrorKind.OFFLINE, IOException("Failed to connect to /10.0.0.1:40429").toErrorKind())
        assertEquals(ErrorKind.OFFLINE, IOException().toErrorKind())
    }

    @Test
    fun an_http_status_picks_the_matching_card() {
        assertEquals(ErrorKind.NOT_FOUND, Exception("HTTP 404: Not Found").toErrorKind())
        assertEquals(ErrorKind.RATE_LIMIT, Exception("HTTP 429: Too Many Requests").toErrorKind())
        assertEquals(ErrorKind.GENERIC, Exception("HTTP 500: Internal Server Error").toErrorKind())
        assertEquals(ErrorKind.GENERIC, Exception().toErrorKind())
    }
}

package zed.rainxch.core.data.repository

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class StarStatusTest {
    @Test
    fun noContentMeansStarred() {
        assertEquals(true, starStatusFromHttpCode(204))
    }

    @Test
    fun notFoundMeansNotStarred() {
        assertEquals(false, starStatusFromHttpCode(404))
    }

    @Test
    fun signedOutOrErrorMeansUnknown() {
        assertNull(starStatusFromHttpCode(401))
        assertNull(starStatusFromHttpCode(403))
        assertNull(starStatusFromHttpCode(500))
    }
}

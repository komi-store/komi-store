package zed.rainxch.core.presentation.components.adaptive

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AdaptiveDetailStateAndTeardownTest {
    @Test
    fun routeKeyRoundTripsAllFieldsIncludingPackageName() {
        val originalArgs =
            AdaptiveDetailArgs(
                repositoryId = 42L,
                owner = "komi-store",
                repo = "komi-store",
                isComingFromUpdate = true,
                sourceHost = "codeberg.org",
                packageName = "zed.rainxch.githubstore.debug",
            )
        val encoded = originalArgs.encodeToRouteKey()
        val restored = decodeAdaptiveDetailArgs(encoded)
        assertNotNull(restored)
        assertEquals(originalArgs, restored)
        assertNull(decodeAdaptiveDetailArgs("not-valid-json"))
    }

    @Test
    fun adaptiveDetailArgsMatchesComparesPackageName() {
        val base =
            AdaptiveDetailArgs(
                repositoryId = 42L,
                owner = "acme",
                repo = "app",
                sourceHost = null,
                packageName = "com.acme.app.free",
            )
        val samePackage = base.copy(isComingFromUpdate = true)
        val differentPackage = base.copy(packageName = "com.acme.app.pro")
        val nullPackage = base.copy(packageName = null)

        assertTrue(base.matches(samePackage))
        assertFalse(base.matches(differentPackage))
        assertFalse(base.matches(nullPackage))
    }
}

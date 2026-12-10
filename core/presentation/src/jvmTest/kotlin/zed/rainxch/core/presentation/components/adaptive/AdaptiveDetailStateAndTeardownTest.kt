package zed.rainxch.core.presentation.components.adaptive

import androidx.compose.runtime.saveable.SaverScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AdaptiveDetailStateAndTeardownTest {
    private val saverScope = SaverScope { true }

    @Test
    fun saverRoundTripsAllFieldsIncludingPackageName() {
        val originalArgs =
            AdaptiveDetailArgs(
                repositoryId = 42L,
                owner = "komi-store",
                repo = "komi-store",
                isComingFromUpdate = true,
                sourceHost = "codeberg.org",
                packageName = "zed.rainxch.githubstore.debug",
            )
        val saved = with(AdaptiveListDetailStateSaver) { saverScope.save(AdaptiveListDetailState(originalArgs)) }
        assertNotNull(saved)
        val restored = AdaptiveListDetailStateSaver.restore(saved)
        assertNotNull(restored)
        assertEquals(originalArgs, restored.currentArgs)

        val emptySaved = with(AdaptiveListDetailStateSaver) { saverScope.save(AdaptiveListDetailState(null)) }
        assertNotNull(emptySaved)
        val emptyRestored = AdaptiveListDetailStateSaver.restore(emptySaved)
        assertNotNull(emptyRestored)
        assertNull(emptyRestored.currentArgs)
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

package zed.rainxch.core.presentation.components.adaptive

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.CreationExtras
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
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

    @Test
    fun openPageIsKeptUntilAnotherOneIsChosenOrThePaneCloses() {
        val pane = DetailPaneViewModel()
        val first = openPage(pane, "first")

        // A rotation or a page on top only takes the pane out of the composition.
        pane.keepOnly("first")
        assertSame(first, openPage(pane, "first"))
        assertFalse(first.isCleared)

        val second = openPage(pane, "second")
        pane.keepOnly("second")
        assertTrue(first.isCleared)
        assertFalse(second.isCleared)

        pane.keepOnly(null)
        assertTrue(second.isCleared)
        assertNotSame(second, openPage(pane, "second"))
    }

    @Test
    fun removedNavigationEntryClearsTheOpenPage() {
        val entryStore = ViewModelStore()
        val pane = entryStore.viewModel { DetailPaneViewModel() }
        val page = openPage(pane, "first")

        entryStore.clear()

        assertTrue(page.isCleared)
    }

    private fun openPage(
        pane: DetailPaneViewModel,
        contentKey: String,
    ): PageViewModel = pane.ownerOf(contentKey).viewModelStore.viewModel { PageViewModel() }

    private inline fun <reified VM : ViewModel> ViewModelStore.viewModel(noinline create: () -> VM): VM =
        ViewModelProvider
            .create(
                store = this,
                factory =
                    object : ViewModelProvider.Factory {
                        @Suppress("UNCHECKED_CAST")
                        override fun <T : ViewModel> create(
                            modelClass: KClass<T>,
                            extras: CreationExtras,
                        ): T = create() as T
                    },
            )[VM::class]

    private class PageViewModel : ViewModel() {
        var isCleared = false
            private set

        override fun onCleared() {
            isCleared = true
        }
    }
}

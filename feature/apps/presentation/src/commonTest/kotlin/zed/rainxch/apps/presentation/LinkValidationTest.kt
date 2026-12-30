package zed.rainxch.apps.presentation

import zed.rainxch.apps.presentation.model.DeviceAppUi
import zed.rainxch.apps.presentation.model.GithubRepoInfoUi
import zed.rainxch.apps.presentation.model.LinkStep
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LinkValidationTest {
    @Test
    fun release_lookup_failure_unlocks_both_link_paths_without_losing_the_selection() {
        val app = DeviceAppUi("org.example.app", "App", "1", 1L, null)
        val url = "https://codeberg.org/team/app"
        for (step in listOf(LinkStep.EnterUrl, LinkStep.SmartMatch)) {
            val checking =
                AppsState(
                    showLinkSheet = true,
                    linkStep = step,
                    selectedDeviceApp = app,
                    repoUrl = url,
                    isValidatingRepo = true,
                    linkValidationStatus = "Checking release",
                    fetchedRepoInfo = GithubRepoInfoUi(1L, "app", "team", "", null, null, url, "v2"),
                    linkSourceHost = "codeberg.org",
                )

            val failed = checking.linkValidationFailed("Retry")

            assertFalse(failed.isValidatingRepo)
            assertNull(failed.linkValidationStatus)
            assertNull(failed.fetchedRepoInfo)
            assertNull(failed.linkSourceHost)
            assertEquals("Retry", failed.repoValidationError)
            assertTrue(failed.showLinkSheet)
            assertEquals(step, failed.linkStep)
            assertEquals(app, failed.selectedDeviceApp)
            assertEquals(url, failed.repoUrl)
        }
    }
}

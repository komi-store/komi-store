package zed.rainxch.core.data.repository

import zed.rainxch.core.domain.system.InstallerKind
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DeltaScanInstallerFilterTest {
    @Test
    fun system_and_store_installers_are_excluded_from_delta_scan() {
        assertTrue(isExcludedFromDeltaScan(InstallerKind.SYSTEM))
        assertTrue(isExcludedFromDeltaScan(InstallerKind.STORE_PLAY))
        assertTrue(isExcludedFromDeltaScan(InstallerKind.STORE_AURORA))
        assertTrue(isExcludedFromDeltaScan(InstallerKind.STORE_GALAXY))
        assertTrue(isExcludedFromDeltaScan(InstallerKind.STORE_OEM_OTHER))
        assertTrue(isExcludedFromDeltaScan(InstallerKind.GITHUB_STORE_SELF))
    }

    @Test
    fun sideloaded_and_github_friendly_installers_remain_eligible_for_delta_scan() {
        assertFalse(isExcludedFromDeltaScan(InstallerKind.STORE_OBTAINIUM))
        assertFalse(isExcludedFromDeltaScan(InstallerKind.STORE_FDROID))
        assertFalse(isExcludedFromDeltaScan(InstallerKind.SIDELOAD))
        assertFalse(isExcludedFromDeltaScan(InstallerKind.BROWSER))
        assertFalse(isExcludedFromDeltaScan(InstallerKind.UNKNOWN))
    }
}

package zed.rainxch.core.domain.model.installation

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ParkedBytesMatchTest {
    @Test
    fun parkedDigestEqualInstalledSettles() {
        assertTrue(
            parkedBytesMatch(
                installedHash = "sha256:ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                parkedDigest = "sha256:BA7816BF8F01CFEA414140DE5DAE2223B00361A396177A9CB410FF61F20015AD",
                parkedFileHash = null,
                releaseDigest = null,
            ),
        )
    }

    @Test
    fun parkedDigestDifferentKeepsPark() {
        assertFalse(
            parkedBytesMatch(
                installedHash = "sha256:ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                parkedDigest = "sha256:cb8379ac2098aa165029e3938a51da0bcecfc008fd6795f401178647f96c5b34",
                parkedFileHash = "sha256:ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                releaseDigest = "sha256:ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            ),
        )
    }

    @Test
    fun parkedFileEqualInstalledSettlesWithoutParkedDigest() {
        assertTrue(
            parkedBytesMatch(
                installedHash = "sha256:ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                parkedDigest = null,
                parkedFileHash = "sha256:ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                releaseDigest = "sha256:cb8379ac2098aa165029e3938a51da0bcecfc008fd6795f401178647f96c5b34",
            ),
        )
    }

    @Test
    fun releaseDigestEqualInstalledSettlesAsLastResort() {
        assertTrue(
            parkedBytesMatch(
                installedHash = "sha256:ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                parkedDigest = null,
                parkedFileHash = "sha256:cb8379ac2098aa165029e3938a51da0bcecfc008fd6795f401178647f96c5b34",
                releaseDigest = "sha256:ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            ),
        )
    }

    @Test
    fun noInstalledHashNeverSettles() {
        assertFalse(
            parkedBytesMatch(
                installedHash = null,
                parkedDigest = "sha256:ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                parkedFileHash = "sha256:ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                releaseDigest = "sha256:ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            ),
        )
    }
}

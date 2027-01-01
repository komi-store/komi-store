@file:Suppress("FunctionNaming")

package zed.rainxch.core.data.services

import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

@RunWith(RobolectricTestRunner::class)
class SigningFingerprintTest {
    @Test
    fun multiple_signers_pick_first_apk_contents_signer() {
        val certA = "cert-primary".encodeToByteArray()
        val certB = "cert-secondary".encodeToByteArray()
        val historyOld = "cert-history-old".encodeToByteArray()

        val selected =
            SigningFingerprint.selectActiveSignerBytes(
                hasMultipleSigners = true,
                apkContentsSigners = listOf(certA, certB),
                signingCertificateHistory = listOf(historyOld),
            )

        assertContentEquals(certA, selected)
    }

    @Test
    fun single_signer_rotation_picks_latest_certificate_from_history() {
        val originalKey = "cert-v1-original".encodeToByteArray()
        val rotatedKey = "cert-v2-rotated".encodeToByteArray()

        val selected =
            SigningFingerprint.selectActiveSignerBytes(
                hasMultipleSigners = false,
                apkContentsSigners = listOf(originalKey),
                signingCertificateHistory = listOf(originalKey, rotatedKey),
            )

        assertContentEquals(rotatedKey, selected)
        assertNotEquals(
            SigningFingerprint.sha256(originalKey),
            SigningFingerprint.sha256(rotatedKey),
        )
    }

    @Test
    fun single_signer_falls_back_to_apk_contents_signer_when_history_is_empty() {
        val currentKey = "cert-current".encodeToByteArray()

        val selected =
            SigningFingerprint.selectActiveSignerBytes(
                hasMultipleSigners = false,
                apkContentsSigners = listOf(currentKey),
                signingCertificateHistory = emptyList(),
            )

        assertContentEquals(currentKey, selected)
    }

    @Test
    fun missing_certificates_return_null() {
        val selected =
            SigningFingerprint.selectActiveSignerBytes(
                hasMultipleSigners = false,
                apkContentsSigners = null,
                signingCertificateHistory = null,
            )

        assertNull(selected)
    }

    @Test
    fun sha256_formats_uppercase_colon_separated_hex() {
        val expectedAbcSha256 =
            "BA:78:16:BF:8F:01:CF:EA:41:41:40:DE:5D:AE:22:23:" +
                "B0:03:61:A3:96:17:7A:9C:B4:10:FF:61:F2:00:15:AD"

        assertEquals(expectedAbcSha256, SigningFingerprint.sha256("abc".encodeToByteArray()))
    }
}

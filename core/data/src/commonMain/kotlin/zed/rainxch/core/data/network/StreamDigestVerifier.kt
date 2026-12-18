package zed.rainxch.core.data.network

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import zed.rainxch.core.domain.model.installation.ArtifactDigest
import java.io.File
import java.security.MessageDigest

internal object StreamDigestVerifier {
    private const val BUFFER_BYTES = 64 * 1024
    private const val HEX_CHARS = "0123456789abcdef"
    private const val BYTE_MASK = 0xFF
    private const val HIGH_NIBBLE_SHIFT = 4
    private const val LOW_NIBBLE_MASK = 0x0F

    @Suppress("ReturnCount", "TooGenericExceptionCaught")
    suspend fun verify(
        filePath: String,
        expectedDigest: String,
    ): String? =
        withContext(Dispatchers.IO) {
            val file = File(filePath)
            if (!file.exists()) return@withContext "File not found: $filePath"
            val expected =
                ArtifactDigest.normalize(expectedDigest)
                    ?: return@withContext "Digest mismatch (invalid expected digest: $expectedDigest)"
            val actual =
                try {
                    computeHex(file)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    return@withContext "Digest computation failed: ${e.message}"
                }
            if (actual == expected) null else "Digest mismatch (expected $expected, got $actual)"
        }

    @Suppress("TooGenericExceptionCaught")
    suspend fun computeSha256(filePath: String): String? =
        withContext(Dispatchers.IO) {
            try {
                val file = File(filePath)
                if (!file.exists()) return@withContext null
                "sha256:${computeHex(file)}"
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }

    private suspend fun computeHex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { stream ->
            val buf = ByteArray(BUFFER_BYTES)
            while (true) {
                currentCoroutineContext().ensureActive()
                val read = stream.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        return bytesToLowerHex(digest.digest())
    }

    private fun bytesToLowerHex(bytes: ByteArray): String {
        val chars = CharArray(bytes.size * 2)
        for (index in bytes.indices) {
            val unsigned = bytes[index].toInt() and BYTE_MASK
            chars[index * 2] = HEX_CHARS[unsigned ushr HIGH_NIBBLE_SHIFT]
            chars[index * 2 + 1] = HEX_CHARS[unsigned and LOW_NIBBLE_MASK]
        }
        return chars.concatToString()
    }
}

package zed.rainxch.core.data.network

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import zed.rainxch.core.domain.model.installation.ArtifactDigest
import zed.rainxch.core.domain.network.DigestVerifier
import java.io.File
import java.security.MessageDigest

object StreamDigestVerifier : DigestVerifier {
    private const val BUFFER_BYTES = 64 * 1024

    @Suppress("ReturnCount", "TooGenericExceptionCaught")
    override suspend fun verify(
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
    override suspend fun computeSha256(filePath: String): String? =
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
        return digest.digest().toHexString()
    }
}

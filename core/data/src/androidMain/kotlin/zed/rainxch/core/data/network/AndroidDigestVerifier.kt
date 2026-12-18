package zed.rainxch.core.data.network

import zed.rainxch.core.domain.network.DigestVerifier

class AndroidDigestVerifier : DigestVerifier {
    override suspend fun verify(
        filePath: String,
        expectedDigest: String,
    ): String? = StreamDigestVerifier.verify(filePath, expectedDigest)

    override suspend fun computeSha256(filePath: String): String? = StreamDigestVerifier.computeSha256(filePath)
}

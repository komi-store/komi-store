package zed.rainxch.core.data.services

import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import java.security.MessageDigest

internal object SigningFingerprint {
    private val COLON_UPPER_HEX =
        HexFormat {
            upperCase = true
            bytes.byteSeparator = ":"
        }

    fun fromInstalledPackage(
        packageManager: PackageManager,
        packageName: String,
    ): String? =
        runCatching {
            val info = packageManager.getPackageInfoCompat(packageName, signingFlagsCompat())
            fromPackageInfo(info)
        }.getOrNull()

    fun fromPackageInfo(info: PackageInfo): String? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val sigInfo = info.signingInfo
            val cert =
                if (sigInfo != null) {
                    selectActiveSignerBytes(
                        hasMultipleSigners = sigInfo.hasMultipleSigners(),
                        apkContentsSigners = sigInfo.apkContentsSigners?.map { it.toByteArray() },
                        signingCertificateHistory = sigInfo.signingCertificateHistory?.map { it.toByteArray() },
                    )
                } else {
                    null
                }
            if (cert != null) {
                return sha256(cert)
            }
        }
        @Suppress("DEPRECATION")
        return info.signatures
            ?.firstOrNull()
            ?.toByteArray()
            ?.let(::sha256)
    }

    internal fun selectActiveSignerBytes(
        hasMultipleSigners: Boolean,
        apkContentsSigners: List<ByteArray>?,
        signingCertificateHistory: List<ByteArray>?,
    ): ByteArray? =
        if (hasMultipleSigners) {
            apkContentsSigners?.firstOrNull()
        } else {
            signingCertificateHistory?.lastOrNull()
                ?: apkContentsSigners?.firstOrNull()
        }

    internal fun sha256(bytes: ByteArray): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(bytes)
            .toHexString(COLON_UPPER_HEX)
}

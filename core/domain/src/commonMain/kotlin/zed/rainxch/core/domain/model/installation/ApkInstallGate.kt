package zed.rainxch.core.domain.model.installation

import zed.rainxch.core.domain.model.apk.ApkPackageInfo

sealed interface ApkInstallDecision {
    data object Proceed : ApkInstallDecision

    data class PackageMismatch(
        val expectedPackageName: String,
        val actualPackageName: String,
    ) : ApkInstallDecision

    data class SignerConflict(
        val expectedFingerprint: String,
        val actualFingerprint: String?,
    ) : ApkInstallDecision

    data class VersionCodeDowngrade(
        val installedVersionCode: Long,
        val candidateVersionCode: Long,
    ) : ApkInstallDecision
}

object ApkInstallGate {
    fun evaluate(
        expectedPackageName: String?,
        existingTarget: InstalledApp?,
        apkInfo: ApkPackageInfo?,
        allowDowngrade: Boolean = false,
        allowSignerOverride: Boolean = false,
    ): ApkInstallDecision {
        if (apkInfo == null) return ApkInstallDecision.Proceed
        val expectedPkg = expectedPackageName?.trim()?.takeIf { it.isNotEmpty() }
        val actualPkg = apkInfo.packageName.trim()
        val expectedSigner = existingTarget?.signingFingerprint?.trim()?.takeIf { it.isNotEmpty() }
        val actualSigner = apkInfo.signingFingerprint?.trim()?.takeIf { it.isNotEmpty() }
        val signerMismatch =
            !allowSignerOverride &&
                expectedSigner != null &&
                actualSigner != null &&
                !expectedSigner.equals(actualSigner, ignoreCase = true)
        val installedCode = existingTarget?.installedVersionCode ?: 0L
        val candidateCode = apkInfo.versionCode
        val codeDowngrade =
            !allowDowngrade &&
                existingTarget != null &&
                installedCode > 0L &&
                candidateCode in 1L until installedCode
        return when {
            expectedPkg != null && actualPkg != expectedPkg -> {
                ApkInstallDecision.PackageMismatch(expectedPkg, actualPkg)
            }

            signerMismatch -> {
                ApkInstallDecision.SignerConflict(expectedSigner, actualSigner)
            }

            codeDowngrade -> {
                ApkInstallDecision.VersionCodeDowngrade(installedCode, candidateCode)
            }

            else -> {
                ApkInstallDecision.Proceed
            }
        }
    }
}

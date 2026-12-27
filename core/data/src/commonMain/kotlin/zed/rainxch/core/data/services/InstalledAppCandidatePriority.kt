package zed.rainxch.core.data.services

import zed.rainxch.core.domain.model.installation.DeviceApp

private const val PRIORITY_TRUSTED_FINGERPRINT = 0
private const val PRIORITY_TRUSTED_ORIGIN = 1
private const val PRIORITY_BROWSER_ORIGIN = 2
private const val PRIORITY_DEFAULT = 3
private const val PRIORITY_OTHER_ORIGIN = 4
private const val PRIORITY_STORE_INSTALLER = 5
private const val PRIORITY_UPDATED_SYSTEM_APP = 6
private const val MIN_PACKAGE_LABEL_LENGTH = 4

private val STORE_INSTALLERS = setOf("com.android.vending", "com.apkpure.aegon")

private val BROWSER_ORIGIN_KEYWORDS =
    listOf(
        "browser",
        "chrome",
        "chromium",
        "firefox",
        "quetta",
        "brave",
        "opera",
        "ironfox",
        "mull",
        "tor",
        "edge",
    )

@Suppress("ReturnCount")
internal fun candidatePriority(
    app: DeviceApp,
    fingerprint: String?,
    trustedFingerprints: Set<String>,
): Int {
    if (app.isUpdatedSystemApp) return PRIORITY_UPDATED_SYSTEM_APP
    val installer = app.installerPackageName?.lowercase()
    val origin = app.originatingPackageName?.lowercase()
    if (installer in STORE_INSTALLERS) return PRIORITY_STORE_INSTALLER
    val fp = fingerprint?.trim()?.lowercase()
    if (fp != null && fp in trustedFingerprints) return PRIORITY_TRUSTED_FINGERPRINT
    if (origin != null && isTrustedOrigin(origin)) return PRIORITY_TRUSTED_ORIGIN
    if (installer != null && isFdroidInstaller(installer)) return PRIORITY_TRUSTED_ORIGIN
    if (origin != null && isBrowserOrigin(origin)) return PRIORITY_BROWSER_ORIGIN
    if (labelMatchesPackageName(app)) return PRIORITY_DEFAULT
    if (origin != null && origin !in STORE_INSTALLERS) return PRIORITY_OTHER_ORIGIN
    return PRIORITY_DEFAULT
}

private fun isFdroidInstaller(installer: String): Boolean =
    installer.contains("fdroid") || installer.contains("obtainium") || installer.contains("droidify")

private fun isTrustedOrigin(origin: String): Boolean =
    origin.contains("githubstore") ||
        origin.contains("fdroid") ||
        origin.contains("obtainium") ||
        origin.contains("droidify") ||
        origin.contains("apkupdater") ||
        origin.contains("assistant")

private fun isBrowserOrigin(origin: String): Boolean = BROWSER_ORIGIN_KEYWORDS.any { origin.contains(it) }

private fun labelMatchesPackageName(app: DeviceApp): Boolean {
    val label = normalizeName(app.appName)
    if (label.length < MIN_PACKAGE_LABEL_LENGTH) return false
    val pkg = app.packageName.lowercase().filter { it.isLetterOrDigit() }
    return pkg.contains(label)
}

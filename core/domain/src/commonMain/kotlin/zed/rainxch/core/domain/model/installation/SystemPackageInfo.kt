package zed.rainxch.core.domain.model.installation

data class SystemPackageInfo(
    val packageName: String,
    val versionName: String,
    val versionCode: Long,
    val isInstalled: Boolean,
    val signingFingerprint: String?,
    // The system's install/update time, when the platform exposes it.
    val lastUpdateTime: Long? = null,
    // Null on desktop, which has no installed APK to read.
    val apkPath: String? = null,
) {
    companion object {
        const val UNKNOWN_VERSION_NAME: String = "unknown"
    }
}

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
    // O(1) stat() file size of the single installed base APK when not a split install.
    val apkSizeBytes: Long? = null,
    // True when Android installed this package as a split APK bundle.
    val isSplitApk: Boolean = false,
    // True when Android 15+ has archived the package and stripped its full APK.
    val isArchived: Boolean = false,
) {
    companion object {
        const val UNKNOWN_VERSION_NAME: String = "unknown"
    }
}

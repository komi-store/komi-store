package zed.rainxch.core.data.services.installer

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.ParcelFileDescriptor
import androidx.core.content.pm.PackageInfoCompat
import co.touchlab.kermit.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import zed.rainxch.core.data.services.dhizuku.DhizukuInstallerServiceImpl
import zed.rainxch.core.data.services.dhizuku.DhizukuServiceManager
import zed.rainxch.core.data.services.getPackageArchiveInfoCompat
import zed.rainxch.core.data.services.root.RootServiceManager
import zed.rainxch.core.data.services.shizuku.ShizukuServiceManager
import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.model.installation.InstallerAttribution
import zed.rainxch.core.domain.model.installation.InstallerType
import zed.rainxch.core.domain.model.system.SystemArchitecture
import zed.rainxch.core.domain.repository.TweaksRepository
import zed.rainxch.core.domain.system.InstallOutcome
import zed.rainxch.core.domain.system.Installer
import zed.rainxch.core.domain.system.InstallerInfoExtractor
import java.io.File

class SilentInstallerDispatcher(
    private val androidContext: Context,
    private val androidInstaller: Installer,
    private val shizukuServiceManager: ShizukuServiceManager,
    private val dhizukuServiceManager: DhizukuServiceManager,
    private val rootServiceManager: RootServiceManager,
    private val tweaksRepository: TweaksRepository,
    private val scope: CoroutineScope,
) : Installer {
    companion object {
        private const val TAG = "SilentInstaller"
        private const val PREFERENCE_WAIT_MS = 750L
        private const val SILENT_READY_WAIT_MS = 5_000L
    }

    @Volatile
    private var cachedInstallerType: InstallerType = InstallerType.DEFAULT

    @Volatile
    private var cachedInstallerAttribution: InstallerAttribution = InstallerAttribution.SystemDefault

    @Volatile
    private var cachedExternalInstallerPackage: String = ""

    fun observeInstallerPreference() {
        scope.launch {
            tweaksRepository.getInstallerType().collect { type ->
                cachedInstallerType = type
                Logger.d(tag = TAG) { "Installer type changed to: $type" }
            }
        }
        scope.launch {
            tweaksRepository.getInstallerAttribution().collect { attribution ->
                cachedInstallerAttribution = attribution
                Logger.d(tag = TAG) { "Installer attribution changed to: $attribution" }
            }
        }
        scope.launch {
            tweaksRepository.getExternalInstallerPackage().collect { packageName ->
                cachedExternalInstallerPackage = packageName
                Logger.d(tag = TAG) { "External installer package changed to: $packageName" }
            }
        }
    }

    override suspend fun isSupported(extOrMime: String): Boolean = androidInstaller.isSupported(extOrMime)

    override fun isAssetInstallable(assetName: String): Boolean = androidInstaller.isAssetInstallable(assetName)

    override fun choosePrimaryAsset(assets: List<GithubAsset>): GithubAsset? = androidInstaller.choosePrimaryAsset(assets)

    override fun detectSystemArchitecture(): SystemArchitecture = androidInstaller.detectSystemArchitecture()

    override fun isObtainiumInstalled(): Boolean = androidInstaller.isObtainiumInstalled()

    override fun openInObtainium(
        repoUrl: String,
        onOpenInstaller: () -> Unit,
    ) = androidInstaller.openInObtainium(repoUrl, onOpenInstaller)

    override fun isAppManagerInstalled(): Boolean = androidInstaller.isAppManagerInstalled()

    override fun openInAppManager(
        filePath: String,
        onOpenInstaller: () -> Unit,
    ) = androidInstaller.openInAppManager(filePath, onOpenInstaller)

    override fun getApkInfoExtractor(): InstallerInfoExtractor = androidInstaller.getApkInfoExtractor()

    override fun openApp(packageName: String): Boolean = androidInstaller.openApp(packageName)

    override fun openWithExternalInstaller(filePath: String) = androidInstaller.openWithExternalInstaller(filePath)

    override fun hasActiveInstallSession(packageName: String): Boolean = androidInstaller.hasActiveInstallSession(packageName)

    override suspend fun ensurePermissionsOrThrow(extOrMime: String) {
        refreshPreferenceSnapshot()
        Logger.d(tag = TAG) {
            "ensurePermissionsOrThrow() - extOrMime=$extOrMime, cachedType=$cachedInstallerType"
        }
        if (resolveActiveBackend() != Backend.DEFAULT) {
            Logger.d(tag = TAG) { "Silent backend active - skipping unknown sources permission check" }
            return
        }
        // The picked app installs; runStandardInstall still checks if handing off fails.
        if (cachedInstallerType == InstallerType.THIRD_PARTY && cachedExternalInstallerPackage.isNotBlank()) {
            Logger.d(tag = TAG) { "Third-party installer picked - skipping unknown sources permission check" }
            return
        }
        androidInstaller.ensurePermissionsOrThrow(extOrMime)
    }

    override suspend fun install(
        filePath: String,
        extOrMime: String,
        allowUserActionPrompt: Boolean,
    ): InstallOutcome {
        refreshPreferenceSnapshot()
        Logger.d(tag = TAG) {
            "install() called - filePath=$filePath, extOrMime=$extOrMime, cached=$cachedInstallerType, prompt=$allowUserActionPrompt"
        }
        val thirdPartyOutcome = if (allowUserActionPrompt) tryThirdPartyInstall(filePath) else null
        return thirdPartyOutcome
            ?: trySilentInstallWithBackend(filePath)
            ?: runStandardInstall(filePath, extOrMime, allowUserActionPrompt)
    }

    private fun tryThirdPartyInstall(filePath: String): InstallOutcome? {
        val packageName = cachedExternalInstallerPackage
        if (cachedInstallerType != InstallerType.THIRD_PARTY || packageName.isBlank()) return null
        val launched = ExternalInstallerLauncher(androidContext).launch(filePath, packageName)
        if (!launched) {
            Logger.d(tag = TAG) { "Third-party installer $packageName could not be opened, falling back" }
        }
        return if (launched) InstallOutcome.DELEGATED_TO_SYSTEM else null
    }

    private suspend fun trySilentInstallWithBackend(filePath: String): InstallOutcome? {
        val backend = resolveActiveBackend()
        if (backend == Backend.DEFAULT) return null
        return trySilentInstall(filePath, backend)
    }

    private suspend fun runStandardInstall(
        filePath: String,
        extOrMime: String,
        allowUserActionPrompt: Boolean,
    ): InstallOutcome {
        Logger.d(tag = TAG) { "Falling back to standard AndroidInstaller for: $filePath" }
        if (allowUserActionPrompt) {
            androidInstaller.ensurePermissionsOrThrow(extOrMime)
        }
        return androidInstaller.install(filePath, extOrMime, allowUserActionPrompt)
    }

    override fun uninstall(packageName: String) {
        Logger.d(tag = TAG) { "uninstall() called - packageName=$packageName, cached=$cachedInstallerType" }

        scope.launch(Dispatchers.IO) {
            refreshPreferenceSnapshot()
            when (val backend = resolveActiveBackend()) {
                Backend.SHIZUKU, Backend.DHIZUKU, Backend.ROOT -> {
                    silentUninstall(packageName, backend)
                }

                Backend.DEFAULT -> {
                    androidInstaller.uninstall(packageName)
                }
            }
        }
    }

    private suspend fun refreshPreferenceSnapshot() {
        withTimeoutOrNull(PREFERENCE_WAIT_MS) {
            coroutineScope {
                val installerType = async { tweaksRepository.getInstallerType().first() }
                val attribution = async { tweaksRepository.getInstallerAttribution().first() }
                val externalPackage = async { tweaksRepository.getExternalInstallerPackage().first() }
                cachedInstallerType = installerType.await()
                cachedInstallerAttribution = attribution.await()
                cachedExternalInstallerPackage = externalPackage.await()
            }
        }
    }

    private suspend fun trySilentInstall(
        filePath: String,
        backend: Backend,
    ): InstallOutcome? {
        Logger.d(tag = TAG) { "Routing install through $backend" }
        val installerAttribution = cachedInstallerAttribution.resolvePackageName()
        return try {
            val file = File(filePath)
            val (expectedPkg, expectedVc) = readApkIdentity(filePath)
            val first =
                withContext(Dispatchers.IO) {
                    runInstall(file, backend, installerAttribution, expectedPkg, expectedVc)
                }

            val resolved =
                if (
                    backend == Backend.DHIZUKU &&
                    first == DhizukuInstallerServiceImpl.STATUS_PENDING_USER_ACTION_REQUIRED &&
                    !installerAttribution.isNullOrBlank()
                ) {
                    Logger.w(tag = TAG) {
                        "Dhizuku returned PENDING_USER_ACTION with attribution=$installerAttribution; retrying without attribution"
                    }
                    withContext(Dispatchers.IO) {
                        runInstall(file, backend, null, expectedPkg, expectedVc)
                    }
                } else {
                    first
                }
            when {
                resolved == null -> {
                    Logger.w(tag = TAG) { "$backend service is null, will fall back" }
                    null
                }

                resolved == 0 -> {
                    InstallOutcome.COMPLETED
                }

                else -> {
                    Logger.w(tag = TAG) { "$backend install returned $resolved, will fall back" }
                    null
                }
            }
        } catch (e: Exception) {
            Logger.e(tag = TAG) { "$backend install exception, falling back: ${e.javaClass.simpleName}: ${e.message}" }
            null
        }
    }

    private suspend fun runInstall(
        file: File,
        backend: Backend,
        installerAttribution: String?,
        expectedPkg: String?,
        expectedVc: Long,
    ): Int? =
        when (backend) {
            Backend.SHIZUKU -> {
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                    val service = shizukuServiceManager.getService() ?: return@use null
                    service.installPackage(pfd, file.length(), installerAttribution)
                }
            }

            Backend.DHIZUKU -> {
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                    val service = dhizukuServiceManager.getService() ?: return@use null
                    service.installPackage(pfd, file.length(), expectedPkg, expectedVc, installerAttribution)
                }
            }

            Backend.ROOT -> {
                rootServiceManager.installPackage(file, installerAttribution)
            }

            Backend.DEFAULT -> {
                null
            }
        }

    private fun readApkIdentity(filePath: String): Pair<String?, Long> {
        val info =
            try {
                androidContext.packageManager.getPackageArchiveInfoCompat(filePath, 0)
            } catch (e: Exception) {
                Logger.w(tag = TAG) { "getPackageArchiveInfo($filePath) failed: ${e.message}" }
                null
            } ?: return null to -1L
        val versionCode = PackageInfoCompat.getLongVersionCode(info)
        return info.packageName to versionCode
    }

    private suspend fun silentUninstall(
        packageName: String,
        backend: Backend,
    ) {
        // pm uninstall --user removes an app that came with the phone; the system dialog only removes its update.
        if (backend != Backend.DHIZUKU && isSystemApp(packageName)) {
            androidInstaller.uninstall(packageName)
            return
        }
        try {
            val result =
                when (backend) {
                    Backend.SHIZUKU -> {
                        val service = shizukuServiceManager.getService()
                        service?.uninstallPackage(packageName)
                    }

                    Backend.DHIZUKU -> {
                        val service = dhizukuServiceManager.getService()
                        service?.uninstallPackage(packageName)
                    }

                    Backend.ROOT -> {
                        rootServiceManager.uninstallPackage(packageName)
                    }

                    Backend.DEFAULT -> {
                        null
                    }
                }
            if (result == null || result != 0) {
                Logger.w(tag = TAG) { "$backend uninstall failed (result=$result), falling back" }
                androidInstaller.uninstall(packageName)
            }
        } catch (e: Exception) {
            Logger.e(tag = TAG) { "$backend uninstall exception, falling back: ${e.message}" }
            androidInstaller.uninstall(packageName)
        }
    }

    private fun isSystemApp(packageName: String): Boolean =
        try {
            val flags = androidContext.packageManager.getApplicationInfo(packageName, 0).flags
            flags and ApplicationInfo.FLAG_SYSTEM != 0
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }

    private suspend fun resolveActiveBackend(): Backend =
        when (cachedInstallerType) {
            InstallerType.THIRD_PARTY -> {
                Backend.DEFAULT
            }

            InstallerType.SHIZUKU -> {
                if (shizukuServiceManager.awaitReady(SILENT_READY_WAIT_MS)) Backend.SHIZUKU else Backend.DEFAULT
            }

            InstallerType.DHIZUKU -> {
                if (dhizukuServiceManager.awaitReady(SILENT_READY_WAIT_MS)) Backend.DHIZUKU else Backend.DEFAULT
            }

            InstallerType.ROOT -> {
                if (rootServiceManager.awaitReady(SILENT_READY_WAIT_MS)) Backend.ROOT else Backend.DEFAULT
            }

            InstallerType.DEFAULT -> {
                Backend.DEFAULT
            }
        }

    private enum class Backend { DEFAULT, SHIZUKU, DHIZUKU, ROOT }
}

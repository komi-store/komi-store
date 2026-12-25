package zed.rainxch.core.data.services

import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.app.PendingIntentCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.content.IntentCompat
import androidx.core.net.toUri
import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.model.system.SystemArchitecture
import zed.rainxch.core.domain.system.InstallOutcome
import zed.rainxch.core.domain.system.Installer
import zed.rainxch.core.domain.system.InstallerInfoExtractor
import zed.rainxch.core.domain.utils.AssetArchitectureMatcher
import zed.rainxch.core.domain.utils.AssetSelector
import zed.rainxch.core.domain.utils.isAndroidApk
import java.io.File
import kotlin.uuid.Uuid

@Suppress("TooManyFunctions")
class AndroidInstaller(
    private val context: Context,
    private val installerInfoExtractor: InstallerInfoExtractor,
    private val sessionCallbackTimeoutMs: Long = DEFAULT_SESSION_CALLBACK_TIMEOUT_MS,
) : Installer {
    override fun getApkInfoExtractor(): InstallerInfoExtractor = installerInfoExtractor

    override fun detectSystemArchitecture(): SystemArchitecture {
        val arch = Build.SUPPORTED_ABIS.firstOrNull() ?: return SystemArchitecture.UNKNOWN
        return when {
            arch.contains("arm64") || arch.contains("aarch64") -> SystemArchitecture.AARCH64
            arch.contains("armeabi") -> SystemArchitecture.ARM
            arch.contains("x86_64") -> SystemArchitecture.X86_64
            arch.contains("x86") -> SystemArchitecture.X86
            else -> SystemArchitecture.UNKNOWN
        }
    }

    override fun isAssetInstallable(assetName: String): Boolean {
        if (!isAndroidApk(assetName)) return false
        val systemArch = detectSystemArchitecture()
        return isArchitectureCompatible(assetName.lowercase(), systemArch)
    }

    private fun isArchitectureCompatible(
        assetName: String,
        systemArch: SystemArchitecture,
    ): Boolean = AssetArchitectureMatcher.isCompatible(assetName, systemArch)

    override fun choosePrimaryAsset(assets: List<GithubAsset>): GithubAsset? {
        if (assets.isEmpty()) return null
        val systemArch = detectSystemArchitecture()
        val androidApks = assets.filter { asset -> isAndroidApk(asset.name) }
        if (androidApks.isEmpty()) return null
        val compatibleAssets =
            androidApks.filter { asset ->
                isArchitectureCompatible(asset.name.lowercase(), systemArch)
            }
        val assetsToConsider = compatibleAssets.ifEmpty { androidApks }
        val isTv = context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
        return AssetSelector.choose(
            assets = assetsToConsider,
            deviceArch = systemArch,
            extensionPriority = listOf(".apk"),
            preferTv = isTv,
        )
    }

    override suspend fun isSupported(extOrMime: String): Boolean {
        val ext = extOrMime.lowercase().removePrefix(".")
        return ext == "apk"
    }

    override suspend fun ensurePermissionsOrThrow(extOrMime: String) {
        val pm = context.packageManager
        if (!pm.canRequestPackageInstalls()) {
            val intent =
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                    data = "package:${context.packageName}".toUri()
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            context.startActivity(intent)
            throw IllegalStateException("Please enable 'Install unknown apps' for this app in Settings and try again.")
        }
    }

    override suspend fun install(
        filePath: String,
        extOrMime: String,
        allowUserActionPrompt: Boolean,
    ): InstallOutcome {
        val file = File(filePath)
        check(file.exists()) { "APK file not found: $filePath" }
        if (!allowUserActionPrompt && !canRequestInstallsSafely()) {
            return InstallOutcome.USER_ACTION_REQUIRED
        }
        return installViaSession(file = file, allowUserActionPrompt = allowUserActionPrompt)
    }

    private suspend fun installViaSession(
        file: File,
        allowUserActionPrompt: Boolean,
    ): InstallOutcome =
        withContext(Dispatchers.IO) {
            Logger.d { "Installing APK via PackageInstaller.Session: ${file.absolutePath}" }
            val packageInstaller = context.packageManager.packageInstaller
            val targetPackageName = extractTargetPackageName(file.absolutePath)
            val params = buildSessionParams(file.length(), targetPackageName)

            val callbackAction = "$ACTION_SESSION_INSTALL_PREFIX.${Uuid.random()}"
            val resultDeferred = CompletableDeferred<Intent>()
            val receiver =
                object : BroadcastReceiver() {
                    override fun onReceive(
                        ctx: Context?,
                        intent: Intent?,
                    ) {
                        if (intent != null && intent.hasExtra(PackageInstaller.EXTRA_STATUS)) {
                            val _ = resultDeferred.complete(intent)
                        }
                    }
                }

            ContextCompat.registerReceiver(
                context,
                receiver,
                IntentFilter(callbackAction),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            try {
                val sessionId = commitSingleApkSession(packageInstaller, params, file, callbackAction)
                val callback =
                    withTimeoutOrNull(sessionCallbackTimeoutMs) { resultDeferred.await() }
                        ?: error("PackageInstaller session $sessionId timed out before delivering result")
                handleSessionCallback(
                    packageInstaller = packageInstaller,
                    sessionId = sessionId,
                    callback = callback,
                    allowUserActionPrompt = allowUserActionPrompt,
                )
            } finally {
                val _ = runCatching { context.unregisterReceiver(receiver) }
            }
        }

    internal fun buildSessionParams(
        apkSizeBytes: Long,
        targetPackageName: String?,
    ): PackageInstaller.SessionParams =
        PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setSize(apkSizeBytes)
            targetPackageName?.let(::setAppPackageName)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                setPackageSource(PackageInstaller.PACKAGE_SOURCE_STORE)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val _ = runCatching { setRequestUpdateOwnership(true) }
            }
        }

    internal fun buildCallbackPendingIntent(
        sessionId: Int,
        callbackAction: String,
    ): PendingIntent {
        val callbackIntent = Intent(callbackAction).setPackage(context.packageName)
        return PendingIntentCompat.getBroadcast(
            context,
            sessionId,
            callbackIntent,
            PendingIntent.FLAG_UPDATE_CURRENT,
            true,
        ) ?: error("Unable to build mutable session callback PendingIntent")
    }

    private fun commitSingleApkSession(
        packageInstaller: PackageInstaller,
        params: PackageInstaller.SessionParams,
        file: File,
        callbackAction: String,
    ): Int {
        var sessionId = -1
        var session: PackageInstaller.Session? = null
        var committed = false
        try {
            sessionId = packageInstaller.createSession(params)
            session = packageInstaller.openSession(sessionId)
            session.openWrite(BASE_APK_ENTRY, 0L, file.length()).use { out ->
                file.inputStream().use { input ->
                    input.copyTo(out)
                }
                out.flush()
                session.fsync(out)
            }
            val pendingIntent = buildCallbackPendingIntent(sessionId = sessionId, callbackAction = callbackAction)
            session.commit(pendingIntent.intentSender)
            committed = true
            return sessionId
        } finally {
            val _ = runCatching { session?.close() }
            if (!committed && sessionId >= 0) {
                val _ = runCatching { packageInstaller.abandonSession(sessionId) }
            }
        }
    }

    private fun handleSessionCallback(
        packageInstaller: PackageInstaller,
        sessionId: Int,
        callback: Intent,
        allowUserActionPrompt: Boolean,
    ): InstallOutcome {
        val status = callback.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        return when (status) {
            PackageInstaller.STATUS_SUCCESS -> {
                Logger.d { "PackageInstaller session $sessionId completed silently" }
                InstallOutcome.COMPLETED
            }

            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val pendingSessionId = callback.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, sessionId)
                handlePendingUserAction(
                    packageInstaller = packageInstaller,
                    pendingSessionId = pendingSessionId,
                    callback = callback,
                    allowUserActionPrompt = allowUserActionPrompt,
                )
            }

            else -> {
                val message =
                    callback
                        .getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                        .orEmpty()
                        .ifBlank { "unknown error" }
                error("PackageInstaller failed (status=$status): $message")
            }
        }
    }

    private fun handlePendingUserAction(
        packageInstaller: PackageInstaller,
        pendingSessionId: Int,
        callback: Intent,
        allowUserActionPrompt: Boolean,
    ): InstallOutcome {
        if (!allowUserActionPrompt) {
            // Unattended background callers must never launch an Activity; abandon immediately
            // so the active session quota is not leaked.
            val _ = runCatching { packageInstaller.abandonSession(pendingSessionId) }
            Logger.i { "PackageInstaller session $pendingSessionId requires user action; abandoned in background" }
            return InstallOutcome.USER_ACTION_REQUIRED
        }
        val confirmIntent =
            IntentCompat.getParcelableExtra(callback, Intent.EXTRA_INTENT, Intent::class.java)
                ?: run {
                    val _ = runCatching { packageInstaller.abandonSession(pendingSessionId) }
                    error("PackageInstaller requested user action without confirmation intent")
                }
        confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(confirmIntent)
        Logger.d { "PackageInstaller confirmation prompt launched for session $pendingSessionId" }
        return InstallOutcome.DELEGATED_TO_SYSTEM
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun extractTargetPackageName(filePath: String): String? =
        try {
            installerInfoExtractor
                .extractPackageInfo(filePath)
                ?.packageName
                ?.takeIf { it.isNotBlank() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.w(e) { "Failed to extract APK package name before PackageInstaller.Session creation" }
            null
        }

    private fun canRequestInstallsSafely(): Boolean = runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(false)

    override fun uninstall(packageName: String) {
        Logger.d { "Requesting uninstall for: $packageName" }
        val intent =
            Intent(Intent.ACTION_DELETE).apply {
                data = "package:$packageName".toUri()
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        try {
            context.startActivity(intent)
        } catch (e: Exception) {
            Logger.w { "Failed to start uninstall for $packageName: ${e.message}" }
        }
    }

    override fun isObtainiumInstalled(): Boolean =
        try {
            context.packageManager.getPackageInfo("dev.imranr.obtainium.fdroid", 0)
            true
        } catch (e: Exception) {
            try {
                context.packageManager.getPackageInfo("dev.imranr.obtainium", 0)
                true
            } catch (e: Exception) {
                false
            }
        }

    override fun openInObtainium(
        repoOwner: String,
        repoName: String,
        onOpenInstaller: () -> Unit,
    ) {
        val obtainiumUrl = "obtainium://add/https://github.com/$repoOwner/$repoName"
        val intent =
            Intent(Intent.ACTION_VIEW).apply {
                data = obtainiumUrl.toUri()
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        try {
            context.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            onOpenInstaller()
        }
    }

    override fun isAppManagerInstalled(): Boolean =
        try {
            context.packageManager.getPackageInfo("io.github.muntashirakon.AppManager", 0)
            true
        } catch (e: Exception) {
            false
        }

    override fun openApp(packageName: String): Boolean {
        val launchIntent = context.packageManager.getLaunchIntentForPackage(packageName)
        return if (launchIntent != null) {
            try {
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(launchIntent)
                true
            } catch (e: ActivityNotFoundException) {
                Logger.w { "Failed to launch $packageName: ${e.message}" }
                false
            }
        } else {
            Logger.w { "No launch intent found for $packageName" }
            false
        }
    }

    override fun openWithExternalInstaller(filePath: String) {
        val file = File(filePath)
        if (!file.exists()) {
            throw IllegalStateException("APK file not found: $filePath")
        }

        Logger.d { "Opening APK with external installer: $filePath" }

        val authority = "${context.packageName}.fileprovider"
        val fileUri: Uri = FileProvider.getUriForFile(context, authority, file)

        val intent =
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(fileUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }

        val chooser =
            Intent.createChooser(intent, null).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        context.startActivity(chooser)
    }

    override fun openInAppManager(
        filePath: String,
        onOpenInstaller: () -> Unit,
    ) {
        val file = File(filePath)
        if (!file.exists()) {
            throw IllegalStateException("APK file not found: $filePath")
        }

        Logger.d { "Opening APK in AppManager: $filePath" }

        val authority = "${context.packageName}.fileprovider"
        val fileUri: Uri = FileProvider.getUriForFile(context, authority, file)

        val intent =
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(fileUri, "application/vnd.android.package-archive")
                setPackage("io.github.muntashirakon.AppManager")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }

        try {
            context.startActivity(intent)
            Logger.d { "APK opened in AppManager" }
        } catch (_: ActivityNotFoundException) {
            onOpenInstaller()
        }
    }

    companion object {
        internal const val ACTION_SESSION_INSTALL_PREFIX = "zed.rainxch.githubstore.SESSION_INSTALL_RESULT"
        private const val BASE_APK_ENTRY = "base.apk"
        private const val DEFAULT_SESSION_CALLBACK_TIMEOUT_MS = 60_000L
    }
}

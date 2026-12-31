package zed.rainxch.core.data.services

import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.core.content.IntentCompat
import androidx.core.net.toUri
import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import zed.rainxch.core.domain.model.account.github.GithubAsset
import zed.rainxch.core.domain.model.system.SystemArchitecture
import zed.rainxch.core.domain.system.InstallFailedException
import zed.rainxch.core.domain.system.InstallFailureReason
import zed.rainxch.core.domain.system.InstallOutcome
import zed.rainxch.core.domain.system.Installer
import zed.rainxch.core.domain.system.InstallerInfoExtractor
import java.io.File

@Suppress("TooManyFunctions")
class AndroidInstaller(
    private val context: Context,
    private val installerInfoExtractor: InstallerInfoExtractor,
    private val sessionCallbackTimeoutMs: Long = DEFAULT_SESSION_CALLBACK_TIMEOUT_MS,
) : Installer {
    private val apkSelector =
        AndroidApkSelector(
            abis = Build.SUPPORTED_ABIS.toList(),
            preferTv = context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK),
        )

    override fun getApkInfoExtractor(): InstallerInfoExtractor = installerInfoExtractor

    override fun detectSystemArchitecture(): SystemArchitecture = apkSelector.preferredArchitecture

    override fun isAssetInstallable(assetName: String): Boolean = apkSelector.isInstallable(assetName)

    override fun choosePrimaryAsset(assets: List<GithubAsset>): GithubAsset? = apkSelector.choose(assets)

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
            throw InstallFailedException(
                InstallFailureReason.PERMISSION,
                "Please enable 'Install unknown apps' for this app in Settings and try again.",
            )
        }
    }

    override suspend fun install(
        filePath: String,
        extOrMime: String,
        allowUserActionPrompt: Boolean,
    ): InstallOutcome {
        val file = File(filePath)
        check(file.exists()) { "APK file not found: $filePath" }
        return when {
            allowUserActionPrompt && tryOpenThirdPartyDefaultApkInstaller(file) -> {
                InstallOutcome.DELEGATED_TO_SYSTEM
            }

            !allowUserActionPrompt && !canRequestInstallsSafely() -> {
                InstallOutcome.USER_ACTION_REQUIRED
            }

            else -> {
                installViaSession(file = file, allowUserActionPrompt = allowUserActionPrompt)
            }
        }
    }

    override fun hasActiveInstallSession(packageName: String): Boolean =
        packageName.isNotBlank() &&
            (
                PackageInstallerSessionRegistry.hasActiveSession(packageName) ||
                    runCatching {
                        context.packageManager.packageInstaller.mySessions.any { session ->
                            session.appPackageName == packageName && (session.isActive || session.isSealed)
                        }
                    }.getOrDefault(false)
            )

    private fun tryOpenThirdPartyDefaultApkInstaller(file: File): Boolean {
        val authority = "${context.packageName}.fileprovider"
        val fileUri = runCatching { FileProvider.getUriForFile(context, authority, file) }.getOrNull()
        val resolved =
            fileUri?.let { uri ->
                val probeIntent = Intent(Intent.ACTION_VIEW).apply { setDataAndType(uri, APK_MIME_TYPE) }
                resolveDefaultActivityCompat(probeIntent)
            }
        val canLaunch =
            fileUri != null &&
                resolved != null &&
                isUserInstalledThirdPartyApkHandler(resolved, context.packageName)
        return if (!canLaunch) {
            false
        } else {
            val launchIntent =
                Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(fileUri, APK_MIME_TYPE)
                    setPackage(resolved.packageName)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            runCatching {
                context.startActivity(launchIntent)
                Logger.d { "Delegated manual APK install to third-party default handler: ${resolved.packageName}" }
                true
            }.getOrElse { error ->
                Logger.w(error) {
                    "Failed to launch third-party default APK handler ${resolved.packageName}; falling back to session"
                }
                false
            }
        }
    }

    private fun resolveDefaultActivityCompat(intent: Intent): ActivityInfo? =
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager
                    .resolveActivity(
                        intent,
                        PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()),
                    )?.activityInfo
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo
            }
        }.getOrNull()

    private suspend fun installViaSession(
        file: File,
        allowUserActionPrompt: Boolean,
    ): InstallOutcome =
        withContext(Dispatchers.IO) {
            Logger.d { "Installing APK via PackageInstaller.Session: ${file.absolutePath}" }
            val packageInstaller = context.packageManager.packageInstaller
            val targetPackageName = extractTargetPackageName(file.absolutePath)
            prepareSessionSlot(packageInstaller, targetPackageName)
            val params = buildSessionParams(file.length(), targetPackageName)
            val tracked = commitSingleApkSession(packageInstaller, params, file, targetPackageName)
            val sessionId = tracked.sessionId
            val callback = withTimeoutOrNull(sessionCallbackTimeoutMs) { tracked.initialCallback.await() }
            if (callback != null) {
                handleSessionCallback(
                    packageInstaller = packageInstaller,
                    sessionId = sessionId,
                    callback = callback,
                    allowUserActionPrompt = allowUserActionPrompt,
                )
            } else {
                resolveTimedOutSession(
                    packageInstaller = packageInstaller,
                    sessionId = sessionId,
                    targetPackageName = targetPackageName,
                    sessionCreatedAtMs = tracked.createdAtMs,
                )
            }
        }

    private fun resolveTimedOutSession(
        packageInstaller: PackageInstaller,
        sessionId: Int,
        targetPackageName: String?,
        sessionCreatedAtMs: Long,
    ): InstallOutcome {
        val _ = PackageInstallerSessionRegistry.unregister(sessionId)
        val sessionGone = runCatching { packageInstaller.getSessionInfo(sessionId) == null }.getOrDefault(false)
        if (sessionGone && isPackageUpdatedSince(context, targetPackageName, sessionCreatedAtMs)) {
            Logger.i {
                "PackageInstaller session $sessionId disappeared after timeout but " +
                    "$targetPackageName lastUpdateTime >= $sessionCreatedAtMs; treating as COMPLETED"
            }
            return InstallOutcome.COMPLETED
        }
        val _ = runCatching { packageInstaller.abandonSession(sessionId) }
        error("PackageInstaller session $sessionId timed out before delivering result")
    }

    private fun prepareSessionSlot(
        packageInstaller: PackageInstaller,
        targetPackageName: String?,
    ) {
        val sessions = runCatching { packageInstaller.mySessions }.getOrElse { emptyList() }
        if (sessions.isEmpty()) return
        val abandonedIds = mutableSetOf<Int>()
        if (!targetPackageName.isNullOrBlank()) {
            sessions
                .filter { it.appPackageName == targetPackageName }
                .forEach { stale ->
                    abandonedIds += stale.sessionId
                    val _ = PackageInstallerSessionRegistry.unregister(stale.sessionId)
                    val _ = runCatching { packageInstaller.abandonSession(stale.sessionId) }
                    Logger.i {
                        "AndroidInstaller: abandoned previous session ${stale.sessionId} " +
                            "for $targetPackageName before reinstall"
                    }
                }
        }
        val remaining = sessions.filterNot { it.sessionId in abandonedIds }
        val idsToPrune = selectOverflowSessionIdsToAbandon(remaining, MAX_SESSIONS_BEFORE_PRUNE)
        idsToPrune.forEach { oldId ->
            val _ = PackageInstallerSessionRegistry.unregister(oldId)
            val _ = runCatching { packageInstaller.abandonSession(oldId) }
            Logger.i { "AndroidInstaller: pruned oldest session $oldId to stay below system session cap" }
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

    internal fun buildCallbackPendingIntent(sessionId: Int): PendingIntent {
        val callbackIntent =
            Intent(context, PackageInstallerSessionReceiver::class.java).apply {
                action = PackageInstallerSessionReceiver.ACTION_SESSION_INSTALL_RESULT
            }
        val flags =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
        return PendingIntent.getBroadcast(
            context,
            sessionId,
            callbackIntent,
            flags,
        )
    }

    private fun commitSingleApkSession(
        packageInstaller: PackageInstaller,
        params: PackageInstaller.SessionParams,
        file: File,
        targetPackageName: String?,
    ): TrackedInstallSession {
        var sessionId = -1
        var session: PackageInstaller.Session? = null
        var committed = false
        try {
            sessionId = packageInstaller.createSession(params)
            val tracked = PackageInstallerSessionRegistry.register(sessionId = sessionId, packageName = targetPackageName)
            session = packageInstaller.openSession(sessionId)
            session.openWrite(BASE_APK_ENTRY, 0L, file.length()).use { out ->
                file.inputStream().use { input ->
                    input.copyTo(out)
                }
                out.flush()
                session.fsync(out)
            }
            val pendingIntent = buildCallbackPendingIntent(sessionId = sessionId)
            session.commit(pendingIntent.intentSender)
            committed = true
            return tracked
        } finally {
            val _ = runCatching { session?.close() }
            if (!committed && sessionId >= 0) {
                val _ = PackageInstallerSessionRegistry.unregister(sessionId)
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
                val _ = PackageInstallerSessionRegistry.unregister(sessionId)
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
                val _ = PackageInstallerSessionRegistry.unregister(sessionId)
                val message =
                    callback
                        .getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                        .orEmpty()
                        .ifBlank { "unknown error" }
                throw InstallFailedException(
                    PackageInstallerSessionReceiver.mapPackageInstallerFailureReason(status),
                    "PackageInstaller failed (status=$status): $message",
                )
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
            val _ = PackageInstallerSessionRegistry.unregister(pendingSessionId)
            val _ = runCatching { packageInstaller.abandonSession(pendingSessionId) }
            Logger.i { "PackageInstaller session $pendingSessionId requires user action; abandoned in background" }
            return InstallOutcome.USER_ACTION_REQUIRED
        }
        val confirmIntent =
            IntentCompat.getParcelableExtra(callback, Intent.EXTRA_INTENT, Intent::class.java)
                ?: run {
                    val _ = PackageInstallerSessionRegistry.unregister(pendingSessionId)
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
        repoUrl: String,
        onOpenInstaller: () -> Unit,
    ) {
        val obtainiumUrl = "obtainium://add/$repoUrl"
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
                setDataAndType(fileUri, APK_MIME_TYPE)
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
                setDataAndType(fileUri, APK_MIME_TYPE)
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
        internal const val ACTION_SESSION_INSTALL_PREFIX = PackageInstallerSessionReceiver.ACTION_SESSION_INSTALL_RESULT
        private const val APK_MIME_TYPE = "application/vnd.android.package-archive"
        private const val BASE_APK_ENTRY = "base.apk"
        private const val DEFAULT_SESSION_CALLBACK_TIMEOUT_MS = 60_000L
        internal const val ORPHAN_SESSION_AGE_MS = 10L * 60L * 1_000L
        internal const val MAX_SESSIONS_BEFORE_PRUNE = 40

        internal fun isUserInstalledThirdPartyApkHandler(
            activityInfo: ActivityInfo,
            selfPackageName: String,
        ): Boolean {
            val pkg = activityInfo.packageName.orEmpty()
            val cls = activityInfo.name.orEmpty()
            val appFlags = activityInfo.applicationInfo?.flags
            val isResolver =
                cls.contains("ResolverActivity", ignoreCase = true) ||
                    cls.contains("ChooserActivity", ignoreCase = true)
            val isSystem =
                appFlags == null ||
                    (appFlags and ApplicationInfo.FLAG_SYSTEM) != 0 ||
                    (appFlags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
            return pkg.isNotBlank() &&
                pkg != selfPackageName &&
                pkg != "android" &&
                !isResolver &&
                !isSystem
        }

        internal fun isPackageUpdatedSince(
            context: Context,
            packageName: String?,
            sinceMillis: Long,
        ): Boolean {
            val pkg = packageName?.takeIf { it.isNotBlank() }
            val info =
                pkg?.let {
                    runCatching {
                        context.packageManager.getPackageInfoCompat(
                            packageName = it,
                            flags = 0,
                            includeArchived = true,
                        )
                    }.getOrNull()
                }
            return info != null && info.lastUpdateTime >= sinceMillis
        }

        internal data class OrphanSessionCandidate(
            val sessionId: Int,
            val appPackageName: String?,
            val isActive: Boolean,
            val isSealed: Boolean,
            val createdMillis: Long,
        )

        internal fun shouldAbandonOrphanSession(
            candidate: OrphanSessionCandidate,
            nowMillis: Long,
            pendingPackages: Set<String>,
            trackedSessionIds: Set<Int>,
        ): Boolean {
            val isTrackedInMemory = candidate.sessionId in trackedSessionIds
            val hasPendingRow = candidate.appPackageName != null && candidate.appPackageName in pendingPackages
            return (!candidate.isActive && !candidate.isSealed) ||
                (!isTrackedInMemory && !hasPendingRow && nowMillis - candidate.createdMillis >= ORPHAN_SESSION_AGE_MS)
        }

        private fun PackageInstaller.SessionInfo.createdMillisCompat(): Long =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                createdMillis
            } else {
                0L
            }

        internal fun selectOverflowSessionIdsToAbandon(
            sessions: List<PackageInstaller.SessionInfo>,
            maxRetained: Int = MAX_SESSIONS_BEFORE_PRUNE,
        ): List<Int> {
            val overflow = sessions.size - (maxRetained - 1)
            if (overflow <= 0) return emptyList()
            return sessions
                .sortedWith(
                    compareBy<PackageInstaller.SessionInfo> { it.createdMillisCompat() }
                        .thenBy { it.sessionId },
                ).take(overflow)
                .map { it.sessionId }
        }

        fun cleanupOrphanedSessions(
            context: Context,
            pendingPackages: Set<String>,
            nowMillis: Long = System.currentTimeMillis(),
        ) {
            val packageInstaller =
                runCatching { context.packageManager.packageInstaller }.getOrNull() ?: return
            val trackedIds = PackageInstallerSessionRegistry.activeSessionIds()
            val sessions = runCatching { packageInstaller.mySessions }.getOrElse { emptyList() }
            val abandonedIds = mutableSetOf<Int>()
            sessions.forEach { info ->
                val abandon =
                    shouldAbandonOrphanSession(
                        candidate =
                            OrphanSessionCandidate(
                                sessionId = info.sessionId,
                                appPackageName = info.appPackageName,
                                isActive = info.isActive,
                                isSealed = info.isSealed,
                                createdMillis = info.createdMillisCompat(),
                            ),
                        nowMillis = nowMillis,
                        pendingPackages = pendingPackages,
                        trackedSessionIds = trackedIds,
                    )
                if (abandon) {
                    abandonedIds += info.sessionId
                    val _ = PackageInstallerSessionRegistry.unregister(info.sessionId)
                    val _ = runCatching { packageInstaller.abandonSession(info.sessionId) }
                    Logger.i {
                        "AndroidInstaller: abandoned orphaned session ${info.sessionId} " +
                            "(pkg=${info.appPackageName}, active=${info.isActive}, sealed=${info.isSealed})"
                    }
                }
            }
            val remaining = sessions.filterNot { it.sessionId in abandonedIds }
            selectOverflowSessionIdsToAbandon(remaining, MAX_SESSIONS_BEFORE_PRUNE).forEach { oldId ->
                val _ = PackageInstallerSessionRegistry.unregister(oldId)
                val _ = runCatching { packageInstaller.abandonSession(oldId) }
                Logger.i { "AndroidInstaller: pruned overflow session $oldId during cleanup" }
            }
        }
    }
}

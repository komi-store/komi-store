package zed.rainxch.core.data.services.root

import android.content.Context
import android.os.Process
import androidx.core.content.edit
import co.touchlab.kermit.Logger
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import zed.rainxch.core.data.services.installer.userIdForUid
import zed.rainxch.core.data.services.root.model.RootStatus
import java.io.File

open class RootServiceManager(
    private val context: Context,
    private val scope: CoroutineScope,
) {
    private val userId = userIdForUid(Process.myUid())

    private val prefs by lazy {
        context.getSharedPreferences(ROOT_PREFS, Context.MODE_PRIVATE)
    }

    private fun wasGrantedBefore(): Boolean = prefs.getBoolean(KEY_GRANTED_BEFORE, false)

    private fun rememberGranted(granted: Boolean) {
        if (prefs.getBoolean(KEY_GRANTED_BEFORE, false) != granted) {
            prefs.edit { putBoolean(KEY_GRANTED_BEFORE, granted) }
        }
    }

    private val _status = MutableStateFlow(RootStatus.NOT_AVAILABLE)
    val status: StateFlow<RootStatus> = _status.asStateFlow()

    @Volatile
    private var configured = false

    fun initialize() {
        configureDefaultShell()
        scope.launch(Dispatchers.IO) { refreshStatusBlocking() }
    }

    fun refreshStatus() {
        configureDefaultShell()
        scope.launch(Dispatchers.IO) { refreshStatusBlocking() }
    }

    open suspend fun awaitReady(timeoutMs: Long = DEFAULT_READY_TIMEOUT_MS): Boolean {
        configureDefaultShell()
        val refreshed = CompletableDeferred<Unit>()
        val job =
            scope.launch(Dispatchers.IO) {
                try {
                    refreshStatusBlocking()
                } finally {
                    refreshed.complete(Unit)
                }
            }
        job.invokeOnCompletion { refreshed.complete(Unit) }
        val ready =
            withTimeoutOrNull(timeoutMs) {
                refreshed.await()
                _status.value == RootStatus.READY
            }
        return ready ?: (_status.value == RootStatus.READY)
    }

    fun requestPermission() {
        configureDefaultShell()
        scope.launch(Dispatchers.IO) {
            Logger.d(tag = TAG) { "requestPermission() - forcing main shell creation" }
            try {
                val shell = Shell.getShell()
                Logger.d(tag = TAG) { "requestPermission() - shell rootStatus=${shell.status}" }
            } catch (e: Exception) {
                Logger.w(tag = TAG) { "requestPermission() - getShell failed: ${e.javaClass.simpleName}: ${e.message}" }
            }
            refreshStatusBlocking()
        }
    }

    open suspend fun installPackage(
        apkFile: File,
        installerPackageName: String?,
    ): Int? =
        withContext(Dispatchers.IO) {
            configureDefaultShell()
            if (!isRootGranted()) {
                Logger.w(tag = TAG) { "installPackage() - root not granted, aborting" }
                return@withContext null
            }
            val safeInstaller = installerPackageName?.takeIf { it.isNotBlank() }
            if (safeInstaller != null && !PACKAGE_NAME_PATTERN.matches(safeInstaller)) {
                Logger.w(tag = TAG) {
                    "installPackage() - rejecting non-conformant installerPackageName='$safeInstaller'"
                }
                return@withContext STATUS_FAILURE
            }

            val tmpPath = "/data/local/tmp/ghs_${System.currentTimeMillis()}_${(0..Int.MAX_VALUE).random()}.apk"
            val srcPath = shellQuote(apkFile.absolutePath)
            val tmpPathQuoted = shellQuote(tmpPath)

            try {
                val copyRes = Shell.cmd("cp $srcPath $tmpPathQuoted && chmod 644 $tmpPathQuoted").exec()
                if (!copyRes.isSuccess) {
                    Logger.e(tag = TAG) {
                        "installPackage() - staging copy failed: exit=${copyRes.code} out='${copyRes.out.joinToString(
                            "\n",
                        )}' err='${copyRes.err.joinToString("\n")}'"
                    }
                    return@withContext STATUS_FAILURE
                }

                val command =
                    buildString {
                        append("pm install --user $userId ")
                        if (safeInstaller != null) append("-i ").append(safeInstaller).append(' ')
                        append("-r ")
                        append(tmpPathQuoted)
                    }
                Logger.d(tag = TAG) { "installPackage() - executing: $command" }
                val result = Shell.cmd(command).exec()
                val stdout = result.out.joinToString("\n").trim()
                val stderr = result.err.joinToString("\n").trim()
                Logger.d(tag = TAG) { "installPackage() - exit=${result.code} stdout='$stdout' stderr='$stderr'" }
                if (result.isSuccess && stdout.contains("Success")) {
                    STATUS_SUCCESS
                } else {
                    Logger.w(tag = TAG) { "installPackage() - pm reported failure: stdout='$stdout' stderr='$stderr'" }
                    STATUS_FAILURE
                }
            } finally {
                Shell.cmd("rm -f $tmpPathQuoted").submit()
            }
        }

    open suspend fun uninstallPackage(packageName: String): Int? =
        withContext(Dispatchers.IO) {
            configureDefaultShell()
            if (!isRootGranted()) {
                Logger.w(tag = TAG) { "uninstallPackage() - root not granted, aborting" }
                return@withContext null
            }
            if (!PACKAGE_NAME_PATTERN.matches(packageName)) {
                Logger.w(tag = TAG) {
                    "uninstallPackage() - rejecting non-conformant packageName='$packageName'"
                }
                return@withContext STATUS_FAILURE
            }
            val result = Shell.cmd("pm uninstall --user $userId $packageName").exec()
            val stdout = result.out.joinToString("\n").trim()
            Logger.d(tag = TAG) { "uninstallPackage($packageName) - exit=${result.code} stdout='$stdout'" }
            if (result.isSuccess && stdout.contains("Success")) STATUS_SUCCESS else STATUS_FAILURE
        }

    private fun refreshStatusBlocking() {
        val computed = computeStatus()
        if (_status.value != computed) {
            Logger.d(tag = TAG) { "refreshStatus() - $computed (was ${_status.value})" }
        }
        _status.value = computed
    }

    private fun computeStatus(): RootStatus {
        Shell.getCachedShell()?.let { shell ->
            rememberGranted(shell.isRoot)
            return if (shell.isRoot) RootStatus.READY else RootStatus.NOT_AVAILABLE
        }
        return when (Shell.isAppGrantedRoot()) {
            true -> {
                rememberGranted(true)
                RootStatus.READY
            }

            // false/null on a fresh process (no shell created yet) is unreliable. If root
            // was granted before, trust the su manager's persistent grant instead of
            // re-prompting on every launch (GH#705). A real revoke is caught lazily when
            // an install actually spawns the shell (isRootGranted below).
            else -> {
                if (wasGrantedBefore()) RootStatus.READY else RootStatus.PERMISSION_NEEDED
            }
        }
    }

    // Establishes the root shell and reports whether root is actually granted. With a
    // persistent su grant this is silent (no prompt); if the grant was revoked the shell
    // comes back non-root and we forget the remembered grant so the status corrects.
    private fun isRootGranted(): Boolean =
        try {
            val granted = Shell.getShell().isRoot
            rememberGranted(granted)
            granted
        } catch (e: Exception) {
            Logger.w(tag = TAG) { "isRootGranted() - getShell failed: ${e.message}" }
            false
        }

    private fun configureDefaultShell() {
        if (configured) return
        synchronized(this) {
            if (configured) return
            try {
                Shell.setDefaultBuilder(
                    Shell.Builder
                        .create()
                        .setTimeout(SHELL_TIMEOUT_SECONDS),
                )
            } catch (e: IllegalStateException) {
                Logger.d(tag = TAG) { "configureDefaultShell() - main shell already constructed, skipping setDefaultBuilder" }
            }
            configured = true
        }
    }

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    companion object {
        private const val TAG = "RootServiceManager"
        private const val ROOT_PREFS = "ghs_root_prefs"
        private const val KEY_GRANTED_BEFORE = "root_granted_before"
        private const val STATUS_SUCCESS = 0
        private const val STATUS_FAILURE = -1
        private const val SHELL_TIMEOUT_SECONDS = 10L
        const val DEFAULT_READY_TIMEOUT_MS = 5_000L

        private val PACKAGE_NAME_PATTERN =
            Regex("""^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+$""")
    }
}

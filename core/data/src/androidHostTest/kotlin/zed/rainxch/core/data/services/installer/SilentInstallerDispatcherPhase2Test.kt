package zed.rainxch.core.data.services.installer

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import zed.rainxch.core.data.services.dhizuku.DhizukuServiceManager
import zed.rainxch.core.data.services.root.RootServiceManager
import zed.rainxch.core.data.services.shizuku.ShizukuServiceManager
import zed.rainxch.core.domain.model.installation.InstallerAttribution
import zed.rainxch.core.domain.model.installation.InstallerType
import zed.rainxch.core.domain.repository.TweaksRepository
import zed.rainxch.core.domain.system.InstallOutcome
import zed.rainxch.core.domain.system.Installer
import java.io.File
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Suppress("MagicNumber")
class SilentInstallerDispatcherPhase2Test {
    private val context: Context
        get() = RuntimeEnvironment.getApplication()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun coldDispatcherWaitsForTheFirstInstallerPreferenceAndUsesTheSilentBackend() =
        runBlocking {
            val installedFiles = mutableListOf<File>()
            val root =
                object : RootServiceManager(context, scope) {
                    override suspend fun awaitReady(timeoutMs: Long): Boolean = true

                    override suspend fun installPackage(
                        apkFile: File,
                        installerPackageName: String?,
                    ): Int? {
                        installedFiles += apkFile
                        return 0
                    }
                }
            val dispatcher =
                SilentInstallerDispatcher(
                    androidContext = context,
                    androidInstaller =
                        object : Installer by unsupported(Installer::class.java) {
                            override suspend fun ensurePermissionsOrThrow(extOrMime: String) {
                                error("system installer must not be used for a silent backend")
                            }

                            override suspend fun install(
                                filePath: String,
                                extOrMime: String,
                                allowUserActionPrompt: Boolean,
                            ): InstallOutcome = error("system installer must not be used for a silent backend")
                        },
                    shizukuServiceManager = ShizukuServiceManager(context),
                    dhizukuServiceManager = DhizukuServiceManager(context),
                    rootServiceManager = root,
                    tweaksRepository = DelayedTweaksRepository(),
                    scope = scope,
                )
            val apk = File(context.cacheDir, "cold-start.apk").apply { writeBytes(byteArrayOf(1, 2, 3)) }

            val outcome = dispatcher.install(apk.absolutePath, "apk")

            assertEquals(InstallOutcome.COMPLETED, outcome)
            assertEquals(listOf(apk), installedFiles)
        }

    @Test
    fun shizukuAndDhizukuAwaitReadyReturnTheirCurrentNotReadyState() =
        runBlocking {
            assertFalse(ShizukuServiceManager(context).awaitReady(100L))
            assertFalse(DhizukuServiceManager(context).awaitReady(100L))
        }
}

@Suppress("MagicNumber")
private class DelayedTweaksRepository : TweaksRepository by unsupported(TweaksRepository::class.java) {
    override fun getInstallerType(): Flow<InstallerType> =
        flow {
            delay(80L)
            emit(InstallerType.ROOT)
        }

    override fun getInstallerAttribution(): Flow<InstallerAttribution> = flowOf(InstallerAttribution.SystemDefault)

    override fun getExternalInstallerPackage(): Flow<String> = flowOf("")
}

private fun <T : Any> unsupported(interfaceType: Class<T>): T =
    requireNotNull(
        interfaceType.cast(
            Proxy.newProxyInstance(interfaceType.classLoader, arrayOf<Class<*>>(interfaceType)) { proxy, method, args ->
                when (method.name) {
                    "toString" -> "unsupported ${interfaceType.simpleName}"

                    "hashCode" -> System.identityHashCode(proxy)

                    "equals" -> proxy === args?.firstOrNull()

                    else -> throw UnsupportedOperationException(
                        "${interfaceType.simpleName}.${method.name} is outside this fixture",
                    )
                }
            },
        ),
    ) {
        "the proxy for ${interfaceType.name} must implement the interface it was created for"
    }

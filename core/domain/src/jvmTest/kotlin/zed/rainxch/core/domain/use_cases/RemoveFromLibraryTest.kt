package zed.rainxch.core.domain.use_cases

import kotlinx.coroutines.runBlocking
import zed.rainxch.core.domain.model.installation.InstalledApp
import zed.rainxch.core.domain.model.installation.ParkedInstallDisposal
import zed.rainxch.core.domain.model.installation.testInstalledApp
import zed.rainxch.core.domain.repository.ExternalImportRepository
import zed.rainxch.core.domain.repository.InstalledAppsRepository
import zed.rainxch.core.domain.system.ExternalDecisionSnapshot
import zed.rainxch.core.domain.system.ExternalLinkState
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class RemoveFromLibraryTest {
    private var row: InstalledApp? = null
    private var decision: ExternalDecisionSnapshot? = null

    private val installedApps =
        proxy(InstalledAppsRepository::class.java) { name, args ->
            when (name) {
                "getAppByPackage" -> {
                    row
                }

                "discardParkedInstall" -> {
                    row = row?.copy(isPendingInstall = false, pendingInstallFilePath = null)
                    ParkedInstallDisposal.Discarded
                }

                "deleteInstalledApp" -> {
                    row = null
                    Unit
                }

                "saveInstalledApp" -> {
                    row = args[0] as InstalledApp
                    Unit
                }

                else -> {
                    error("unexpected call: $name")
                }
            }
        }

    private val externalImport =
        proxy(ExternalImportRepository::class.java) { name, args ->
            when (name) {
                "snapshotDecision" -> {
                    decision
                }

                "unlink" -> {
                    decision = null
                    Unit
                }

                "skipPackage" -> {
                    decision = snapshot(ExternalLinkState.NEVER_ASK, owner = null)
                    Unit
                }

                "restoreDecision" -> {
                    decision = args[0] as ExternalDecisionSnapshot
                    Unit
                }

                else -> {
                    error("unexpected call: $name")
                }
            }
        }

    @Test
    fun undo_brings_back_the_row_with_its_settings_and_removes_the_skip() =
        runBlocking {
            val tracked =
                testInstalledApp(packageName = PACKAGE_NAME, pendingInstallFilePath = null).copy(
                    includePreReleases = true,
                    assetFilterRegex = "arm64",
                    skippedReleaseTag = "v3",
                    updateCheckEnabled = false,
                )
            val linked = snapshot(ExternalLinkState.MATCHED, owner = "acme")
            row = tracked.copy(isPendingInstall = true, pendingInstallFilePath = "/tmp/alpha.apk")
            decision = linked

            val removed = installedApps.removeFromLibrary(PACKAGE_NAME, externalImport)

            assertNull(row)
            assertEquals(ExternalLinkState.NEVER_ASK, decision?.state)

            installedApps.undoRemoveFromLibrary(assertNotNull(removed), externalImport)

            assertEquals(tracked, row)
            assertEquals(linked, decision)
        }

    @Test
    fun undo_without_an_earlier_decision_leaves_no_skip_behind() =
        runBlocking {
            row = testInstalledApp(packageName = PACKAGE_NAME, pendingInstallFilePath = null)

            val removed = installedApps.removeFromLibrary(PACKAGE_NAME, externalImport)
            installedApps.undoRemoveFromLibrary(assertNotNull(removed), externalImport)

            assertNotNull(row)
            assertNull(decision)
        }

    @Test
    fun an_app_that_was_never_installed_has_no_undo() =
        runBlocking {
            row =
                testInstalledApp(packageName = PACKAGE_NAME, pendingInstallFilePath = null).copy(
                    installedVersion = "",
                    isPendingInstall = true,
                    pendingInstallFilePath = "/tmp/alpha.apk",
                )

            assertNull(installedApps.removeFromLibrary(PACKAGE_NAME, externalImport))
            assertNull(row)
        }

    private fun snapshot(
        state: ExternalLinkState,
        owner: String?,
    ) = ExternalDecisionSnapshot(
        packageName = PACKAGE_NAME,
        state = state,
        repoOwner = owner,
        repoName = owner?.let { "alpha" },
        matchSource = null,
        matchConfidence = null,
        skipExpiresAt = null,
    )

    @Suppress("UNCHECKED_CAST")
    private fun <T> proxy(
        type: Class<T>,
        answer: (name: String, args: Array<out Any?>) -> Any?,
    ): T =
        Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args ->
            answer(method.name, args.orEmpty())
        } as T

    private companion object {
        const val PACKAGE_NAME = "com.acme.alpha"
    }
}

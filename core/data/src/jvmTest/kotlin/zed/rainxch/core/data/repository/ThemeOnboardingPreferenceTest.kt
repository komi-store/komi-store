package zed.rainxch.core.data.repository

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import eu.anifantakis.lib.ksafe.KSafe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import zed.rainxch.core.data.secure.safePut
import zed.rainxch.core.domain.model.appearance.AppPersonality
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ThemeOnboardingPreferenceTest {
    @Test
    fun fresh_install_requires_theme_onboarding_and_persists_selection() =
        runBlocking {
            withTweaksRepository { _, repo ->
                assertFalse(repo.getThemeOnboardingCompleted().first())
                assertEquals(AppPersonality.MANGA, repo.getPersonality().first())

                repo.setPersonality(AppPersonality.CLASSIC)
                repo.setThemeOnboardingCompleted(true)

                assertTrue(repo.getThemeOnboardingCompleted().first())
                assertEquals(AppPersonality.CLASSIC, repo.getPersonality().first())
            }
        }

    @Test
    fun existing_user_with_seen_whats_new_skips_theme_onboarding() =
        runBlocking {
            withTweaksRepository(
                seed = { ksafe ->
                    ksafe.safePut("last_seen_whats_new_version_code", 23)
                },
            ) { _, repo ->
                assertTrue(repo.getThemeOnboardingCompleted().first())
            }
        }

    @Test
    fun existing_user_with_saved_personality_skips_theme_onboarding() =
        runBlocking {
            withTweaksRepository(
                seed = { ksafe ->
                    ksafe.safePut("app_personality", AppPersonality.CLASSIC.name)
                },
            ) { _, repo ->
                assertTrue(repo.getThemeOnboardingCompleted().first())
                assertEquals(AppPersonality.CLASSIC, repo.getPersonality().first())
            }
        }

    private suspend fun withTweaksRepository(
        seed: suspend (KSafe) -> Unit = {},
        block: suspend (KSafe, TweaksRepositoryImpl) -> Unit,
    ) {
        val tempDir = Files.createTempDirectory("tweaks-onboarding").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val previousVault = System.getProperty("ksafe.jvm.keyVault")
        System.setProperty("ksafe.jvm.keyVault", "software")
        try {
            val ksafe = KSafe(fileName = "prefs_test", baseDir = tempDir)
            seed(ksafe)
            val dataStore =
                PreferenceDataStoreFactory.create(
                    scope = scope,
                    produceFile = { File(tempDir, "legacy.preferences_pb") },
                )
            val repo = TweaksRepositoryImpl(ksafe = ksafe, legacyDataStore = dataStore)
            block(ksafe, repo)
        } finally {
            scope.coroutineContext[Job]?.cancelAndJoin()
            if (previousVault == null) {
                System.clearProperty("ksafe.jvm.keyVault")
            } else {
                System.setProperty("ksafe.jvm.keyVault", previousVault)
            }
            tempDir.deleteRecursively()
        }
    }
}

package zed.rainxch.core.data.repository

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import eu.anifantakis.lib.ksafe.KSafe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import zed.rainxch.core.domain.model.appearance.AccentId
import zed.rainxch.core.domain.model.appearance.AppPersonality
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ThemeOnboardingPreferenceTest {
    @Test
    fun new_install_starts_in_classic_and_is_asked() {
        withSettings {
            val app = startApp()

            assertFalse(app.getThemeOnboardingCompleted().first())
            assertEquals(AppPersonality.CLASSIC, app.getPersonality().first())
        }
    }

    @Test
    fun skipping_keeps_classic_and_does_not_ask_again() {
        withSettings {
            startApp().setThemeOnboardingCompleted(true)

            val nextStart = startApp()
            assertTrue(nextStart.getThemeOnboardingCompleted().first())
            assertEquals(AppPersonality.CLASSIC, nextStart.getPersonality().first())
        }
    }

    @Test
    fun chosen_look_survives_the_next_start() {
        withSettings {
            val firstStart = startApp()
            firstStart.setPersonality(AppPersonality.MANGA)
            firstStart.setAccentId(AccentId.COBALT)
            firstStart.setThemeOnboardingCompleted(true)

            val nextStart = startApp()
            assertTrue(nextStart.getThemeOnboardingCompleted().first())
            assertEquals(AppPersonality.MANGA, nextStart.getPersonality().first())
            assertEquals(AccentId.COBALT, nextStart.getAccentId().first())
        }
    }

    @Test
    fun closing_before_answering_asks_again_at_the_next_start() {
        withSettings {
            val firstStart = startApp()
            assertFalse(firstStart.getThemeOnboardingCompleted().first())
            firstStart.setLastSeenWhatsNewVersionCode(40)

            val nextStart = startApp()
            assertFalse(nextStart.getThemeOnboardingCompleted().first())
            assertEquals(AppPersonality.CLASSIC, nextStart.getPersonality().first())
        }
    }

    @Test
    fun updated_install_without_a_saved_look_keeps_manga_and_is_not_asked() {
        withSettings {
            ksafe.put(TweaksRepositoryImpl.MIGRATION_MARKER, true)

            val app = startApp()
            assertTrue(app.getThemeOnboardingCompleted().first())
            assertEquals(AppPersonality.MANGA, app.getPersonality().first())
        }
    }

    @Test
    fun updated_install_keeps_its_saved_look_and_is_not_asked() {
        AppPersonality.entries.forEach { saved ->
            withSettings {
                ksafe.put(TweaksRepositoryImpl.MIGRATION_MARKER, true)
                ksafe.put(TweaksRepositoryImpl.K_PERSONALITY, saved.name)

                val app = startApp()
                assertTrue(app.getThemeOnboardingCompleted().first())
                assertEquals(saved, app.getPersonality().first())
            }
        }
    }

    @Test
    fun update_from_before_the_settings_migration_keeps_manga_and_is_not_asked() {
        withSettings {
            legacyDataStore.edit { it[booleanPreferencesKey("amoled_theme")] = true }

            val app = startApp()
            assertTrue(app.getThemeOnboardingCompleted().first())
            assertEquals(AppPersonality.MANGA, app.getPersonality().first())
            assertTrue(app.getAmoledTheme().first())
        }
    }

    @Test
    fun unreadable_old_settings_ask_nobody_and_leave_the_decision_to_the_next_start() {
        withSettings {
            val app = startApp(UnreadableDataStore)
            assertTrue(app.getThemeOnboardingCompleted().first())
            assertEquals(AppPersonality.MANGA, app.getPersonality().first())

            assertFalse(startApp().getThemeOnboardingCompleted().first())
        }
    }

    private class Settings(
        val ksafe: KSafe,
        val legacyDataStore: DataStore<Preferences>,
    ) {
        fun startApp(legacy: DataStore<Preferences> = legacyDataStore) = TweaksRepositoryImpl(ksafe = ksafe, legacyDataStore = legacy)
    }

    private object UnreadableDataStore : DataStore<Preferences> {
        override val data: Flow<Preferences> = flow { throw IOException("unreadable") }

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences = throw IOException("unreadable")
    }

    private fun withSettings(block: suspend Settings.() -> Unit) {
        runBlocking {
            val tempDir = Files.createTempDirectory("tweaks-onboarding").toFile()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val previousVault = System.getProperty("ksafe.jvm.keyVault")
            System.setProperty("ksafe.jvm.keyVault", "software")
            try {
                val dataStore =
                    PreferenceDataStoreFactory.create(
                        scope = scope,
                        produceFile = { File(tempDir, "legacy.preferences_pb") },
                    )
                Settings(KSafe(fileName = "prefs_test", baseDir = tempDir), dataStore).block()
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
}

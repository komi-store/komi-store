package zed.rainxch.core.data.repository

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import eu.anifantakis.lib.ksafe.KSafe
import eu.anifantakis.lib.ksafe.KSafeWriteMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import zed.rainxch.core.domain.model.appearance.AppPersonality

// Decides once, on the first start, whether this is a new install. It has to run before the settings migration,
// which leaves its marker in new installs too. Plain values stay readable when the key store is not.
internal suspend fun prepareThemeOnboarding(
    ksafe: KSafe,
    legacyDataStore: DataStore<Preferences>,
) {
    try {
        val completed =
            ksafe.get<Boolean?>(TweaksRepositoryImpl.K_THEME_ONBOARDING_COMPLETED, null)
                ?: wasUsedBefore(ksafe, legacyDataStore).also {
                    ksafe.put(TweaksRepositoryImpl.K_THEME_ONBOARDING_COMPLETED, it, KSafeWriteMode.Plain)
                }
        if (!completed && ksafe.getKeyInfo(TweaksRepositoryImpl.K_PERSONALITY) == null) {
            ksafe.put(TweaksRepositoryImpl.K_PERSONALITY, AppPersonality.CLASSIC.name, KSafeWriteMode.Plain)
        }
    } catch (ce: CancellationException) {
        throw ce
    } catch (_: Throwable) {
        // Without readable settings nobody is asked and no look is changed. The next start decides.
    }
}

// getKeyInfo also finds values that can't be decrypted right now, where get would return the default.
private suspend fun wasUsedBefore(
    ksafe: KSafe,
    legacyDataStore: DataStore<Preferences>,
): Boolean =
    listOf(
        TweaksRepositoryImpl.MIGRATION_MARKER,
        TweaksRepositoryImpl.K_PERSONALITY,
        TweaksRepositoryImpl.K_THEME,
        TweaksRepositoryImpl.K_LAST_SEEN_WHATS_NEW_VERSION_CODE,
    ).any { ksafe.getKeyInfo(it) != null } ||
        legacyDataStore.data
            .first()
            .asMap()
            .isNotEmpty()

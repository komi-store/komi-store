package zed.rainxch.core.data.repository

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import eu.anifantakis.lib.ksafe.KSafe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import zed.rainxch.core.data.network.ProxyManager
import zed.rainxch.core.data.secure.safeGet
import zed.rainxch.core.data.secure.safePut
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.model.settings.ProxyScope
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProxyRepositorySingleKeyMigrationTest {
    @Test
    fun fresh_install_makes_every_scope_follow_the_main_connection() =
        withTempEnv("proxy_fresh") { ksafe, dataStore ->
            val repo = ProxyRepositoryImpl(ksafe, dataStore, NoopLogger)

            assertEquals(ProxyConfig.System, repo.getMasterProxyConfig().first())
            for (scope in ProxyScope.entries) {
                assertEquals(ProxyConfig.System, repo.getProxyConfig(scope).first())
                assertTrue(repo.getUseMaster(scope).first(), "$scope must follow the main connection")
            }
            assertTrue(ksafe.safeGet(ProxyRepositoryImpl.MIGRATION_MARKER_V3, false))
        }

    @Test
    fun update_from_main_keeps_the_saved_choice_of_every_scope() =
        withTempEnv("proxy_keep_flags") { ksafe, dataStore ->
            ksafe.safePut(ProxyRepositoryImpl.MIGRATION_MARKER_V1, true)
            ksafe.safePut(ProxyRepositoryImpl.MIGRATION_MARKER_MASTER_V2, true)
            writeLegacyFiveKeys(ksafe, ProxyRepositoryImpl.LEGACY_MASTER_KEYS, type = "system")
            ksafe.safePut(ProxyRepositoryImpl.useMasterKeyFor(ProxyScope.DISCOVERY), true)
            ksafe.safePut(ProxyRepositoryImpl.useMasterKeyFor(ProxyScope.DOWNLOAD), false)
            ksafe.safePut(ProxyRepositoryImpl.useMasterKeyFor(ProxyScope.TRANSLATION), true)

            val repo = ProxyRepositoryImpl(ksafe, dataStore, NoopLogger)

            assertEquals(ProxyConfig.System, repo.getMasterProxyConfig().first())
            assertTrue(repo.getUseMaster(ProxyScope.DISCOVERY).first())
            assertFalse(repo.getUseMaster(ProxyScope.DOWNLOAD).first())
            assertTrue(repo.getUseMaster(ProxyScope.TRANSLATION).first())
        }

    @Test
    fun roundtrips_all_proxy_variants_including_nullable_credentials_with_real_ksafe() =
        withTempEnv("proxy_roundtrip") { ksafe, dataStore ->
            val repo = ProxyRepositoryImpl(ksafe, dataStore, NoopLogger)
            val variants =
                listOf(
                    ProxyConfig.Http(host = "127.0.0.1", port = 8080, username = null, password = null),
                    ProxyConfig.Http(host = "proxy.example.com", port = 3128, username = "alice", password = "secret"),
                    ProxyConfig.Socks(host = "::1", port = 1080, username = null, password = null),
                    ProxyConfig.None,
                    ProxyConfig.System,
                )

            for (cfg in variants) {
                repo.setProxyConfig(ProxyScope.DISCOVERY, cfg)
                assertEquals(cfg, repo.getProxyConfig(ProxyScope.DISCOVERY).first())
                repo.setMasterProxyConfig(cfg)
                assertEquals(cfg, repo.getMasterProxyConfig().first())
            }
        }

    @Test
    fun migrates_legacy_five_keys_for_all_scopes_and_master_losslessly_and_cleans_old_keys() =
        withTempEnv("proxy_5key_to_v3") { ksafe, dataStore ->
            seedAllLegacyFiveKeys(ksafe)
            val repo = ProxyRepositoryImpl(ksafe, dataStore, NoopLogger)

            assertEquals(
                ProxyConfig.Http("127.0.0.1", 8080, null, null),
                repo.getProxyConfig(ProxyScope.DISCOVERY).first(),
            )
            assertEquals(
                ProxyConfig.Socks("10.0.0.2", 1080, "dl", "pw"),
                repo.getProxyConfig(ProxyScope.DOWNLOAD).first(),
            )
            assertEquals(ProxyConfig.None, repo.getProxyConfig(ProxyScope.TRANSLATION).first())
            assertEquals(
                ProxyConfig.Http("master.local", 8888, null, null),
                repo.getMasterProxyConfig().first(),
            )

            assertTrue(ksafe.safeGet(ProxyRepositoryImpl.MIGRATION_MARKER_V3, false))
            assertAllLegacyKeysDeleted(ksafe)
        }

    private suspend fun seedAllLegacyFiveKeys(ksafe: KSafe) {
        ksafe.safePut(ProxyRepositoryImpl.MIGRATION_MARKER_V1, true)
        ksafe.safePut(ProxyRepositoryImpl.MIGRATION_MARKER_MASTER_V2, true)
        writeLegacyFiveKeys(ksafe, ProxyRepositoryImpl.legacyKeysFor(ProxyScope.DISCOVERY), "http", "127.0.0.1", 8080)
        writeLegacyFiveKeys(ksafe, ProxyRepositoryImpl.legacyKeysFor(ProxyScope.DOWNLOAD), "socks", "10.0.0.2", 1080, "dl", "pw")
        writeLegacyFiveKeys(ksafe, ProxyRepositoryImpl.legacyKeysFor(ProxyScope.TRANSLATION), "none")
        writeLegacyFiveKeys(ksafe, ProxyRepositoryImpl.LEGACY_MASTER_KEYS, "http", "master.local", 8888)
    }

    private suspend fun assertAllLegacyKeysDeleted(ksafe: KSafe) {
        for (scope in ProxyScope.entries) {
            for (key in ProxyRepositoryImpl.legacyKeysFor(scope).all) {
                assertNull(ksafe.safeGet<String?>(key, null), "Legacy key $key should be deleted")
            }
        }
        for (key in ProxyRepositoryImpl.LEGACY_MASTER_KEYS.all) {
            assertNull(ksafe.safeGet<String?>(key, null), "Legacy master key $key should be deleted")
        }
    }

    @Test
    fun legacy_five_keys_without_master_v2_derive_majority_from_in_memory_snapshot_without_rereading_deleted_keys() =
        withTempEnv("proxy_v2_majority") { ksafe, dataStore ->
            ksafe.safePut(ProxyRepositoryImpl.MIGRATION_MARKER_V1, true)
            val sharedProxy = ProxyConfig.Socks("127.0.0.1", 1080, null, null)
            writeLegacyFiveKeys(
                ksafe,
                ProxyRepositoryImpl.legacyKeysFor(ProxyScope.DISCOVERY),
                type = "socks",
                host = "127.0.0.1",
                port = 1080,
            )
            writeLegacyFiveKeys(
                ksafe,
                ProxyRepositoryImpl.legacyKeysFor(ProxyScope.DOWNLOAD),
                type = "socks",
                host = "127.0.0.1",
                port = 1080,
            )
            writeLegacyFiveKeys(
                ksafe,
                ProxyRepositoryImpl.legacyKeysFor(ProxyScope.TRANSLATION),
                type = "none",
            )

            val repo = ProxyRepositoryImpl(ksafe, dataStore, NoopLogger)

            assertEquals(sharedProxy, repo.getMasterProxyConfig().first())
            assertTrue(repo.getUseMaster(ProxyScope.DISCOVERY).first())
            assertTrue(repo.getUseMaster(ProxyScope.DOWNLOAD).first())
            assertFalse(repo.getUseMaster(ProxyScope.TRANSLATION).first())
            assertTrue(ksafe.safeGet(ProxyRepositoryImpl.MIGRATION_MARKER_V3, false))
        }

    @Test
    fun failed_safe_put_keeps_legacy_keys_and_retries_idempotently() =
        withTempEnv("proxy_retry_idempotent") { ksafe, _ ->
            ksafe.safePut(ProxyRepositoryImpl.MIGRATION_MARKER_V1, true)
            ksafe.safePut(ProxyRepositoryImpl.MIGRATION_MARKER_MASTER_V2, true)
            writeLegacyFiveKeys(
                ksafe,
                ProxyRepositoryImpl.legacyKeysFor(ProxyScope.DISCOVERY),
                type = "http",
                host = "127.0.0.1",
                port = 8080,
            )
            writeLegacyFiveKeys(
                ksafe,
                ProxyRepositoryImpl.legacyKeysFor(ProxyScope.DOWNLOAD),
                type = "socks",
                host = "127.0.0.1",
                port = 1080,
            )

            val firstRunOk =
                migrateFiveKeysToSingleKeyV3(
                    ksafe = ksafe,
                    logger = NoopLogger,
                    writeScopeV3 = { scope, config ->
                        if (scope == ProxyScope.DOWNLOAD) {
                            false
                        } else {
                            ksafe.safePut(ProxyRepositoryImpl.v3KeyFor(scope), config)
                        }
                    },
                    writeMasterV3 = { master -> ksafe.safePut(ProxyRepositoryImpl.MASTER_CONFIG_V3_KEY, master) },
                )

            assertFalse(firstRunOk, "Partial write failure must not signal full migration success")
            assertFalse(ksafe.safeGet(ProxyRepositoryImpl.MIGRATION_MARKER_V3, false))
            assertNull(ksafe.safeGet<String?>(ProxyRepositoryImpl.legacyKeysFor(ProxyScope.DISCOVERY).type, null))
            assertEquals(
                "socks",
                ksafe.safeGet<String?>(ProxyRepositoryImpl.legacyKeysFor(ProxyScope.DOWNLOAD).type, null),
            )

            val secondRunOk =
                migrateFiveKeysToSingleKeyV3(
                    ksafe = ksafe,
                    logger = NoopLogger,
                    writeScopeV3 = { scope, config -> ksafe.safePut(ProxyRepositoryImpl.v3KeyFor(scope), config) },
                    writeMasterV3 = { master -> ksafe.safePut(ProxyRepositoryImpl.MASTER_CONFIG_V3_KEY, master) },
                )

            assertTrue(secondRunOk)
            assertEquals(
                ProxyConfig.Http("127.0.0.1", 8080),
                ksafe.safeGet<ProxyConfig>(ProxyRepositoryImpl.v3KeyFor(ProxyScope.DISCOVERY), ProxyConfig.System),
            )
            assertEquals(
                ProxyConfig.Socks("127.0.0.1", 1080),
                ksafe.safeGet<ProxyConfig>(ProxyRepositoryImpl.v3KeyFor(ProxyScope.DOWNLOAD), ProxyConfig.System),
            )
            assertNull(ksafe.safeGet<String?>(ProxyRepositoryImpl.legacyKeysFor(ProxyScope.DOWNLOAD).type, null))
        }

    @Test
    fun rapid_proxy_switches_never_emit_transient_system_fallback() =
        withTempEnv("proxy_no_tear") { ksafe, dataStore ->
            val repo = ProxyRepositoryImpl(ksafe, dataStore, NoopLogger)
            val initial = ProxyConfig.Http("127.0.0.1", 8080, "u1", "p1")
            repo.setProxyConfig(ProxyScope.DISCOVERY, initial)
            assertEquals(initial, repo.getProxyConfig(ProxyScope.DISCOVERY).first())

            val observed = mutableListOf<ProxyConfig>()
            val collectorScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val job =
                collectorScope.launch {
                    repo.getProxyConfig(ProxyScope.DISCOVERY).collect { observed += it }
                }
            try {
                delay(50)
                val sequence =
                    listOf(
                        ProxyConfig.Socks("127.0.0.1", 1080, "u2", "p2"),
                        ProxyConfig.Http("10.0.0.1", 3128, null, null),
                        ProxyConfig.None,
                        ProxyConfig.Socks("127.0.0.1", 1081, null, null),
                    )
                for (cfg in sequence) {
                    repo.setProxyConfig(ProxyScope.DISCOVERY, cfg)
                    delay(20)
                }
                delay(50)
                assertFalse(
                    observed.any { it == ProxyConfig.System },
                    "Atomic single-key storage must never tear into ProxyConfig.System; observed=$observed",
                )
            } finally {
                job.cancel()
                collectorScope.cancel()
            }
        }

    private suspend fun writeLegacyFiveKeys(
        ksafe: KSafe,
        keys: LegacyFiveKeys,
        type: String,
        host: String? = null,
        port: Int? = null,
        username: String? = null,
        password: String? = null,
    ) {
        ksafe.safePut(keys.type, type)
        if (host != null) ksafe.safePut(keys.host, host)
        if (port != null) ksafe.safePut(keys.port, port)
        if (username != null) ksafe.safePut(keys.username, username)
        if (password != null) ksafe.safePut(keys.password, password)
    }

    private fun withTempEnv(
        name: String,
        block: suspend (KSafe, DataStore<Preferences>) -> Unit,
    ) = runBlocking {
        val tempDir = Files.createTempDirectory(name).toFile()
        val dsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val savedProxy = ProxyManager.captureTestSnapshot()
        try {
            val ksafe = KSafe(fileName = name, baseDir = tempDir)
            val dataStore =
                PreferenceDataStoreFactory.create(scope = dsScope) {
                    File(tempDir, "$name.preferences_pb")
                }
            block(ksafe, dataStore)
        } finally {
            ProxyManager.restoreTestSnapshot(savedProxy)
            dsScope.cancel()
            tempDir.deleteRecursively()
        }
    }
}

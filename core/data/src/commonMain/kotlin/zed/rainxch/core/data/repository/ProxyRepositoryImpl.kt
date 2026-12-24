package zed.rainxch.core.data.repository

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import eu.anifantakis.lib.ksafe.KSafe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import zed.rainxch.core.data.network.ProxyManager
import zed.rainxch.core.data.secure.KSafeMigrationGate
import zed.rainxch.core.data.secure.safeDelete
import zed.rainxch.core.data.secure.safeGet
import zed.rainxch.core.data.secure.safeGetFlow
import zed.rainxch.core.data.secure.safePut
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.model.settings.ProxyConfig
import zed.rainxch.core.domain.model.settings.ProxyScope
import zed.rainxch.core.domain.repository.ProxyRepository

@Serializable
internal data class StoredMasterProxy(
    val config: ProxyConfig? = null,
)

class ProxyRepositoryImpl(
    private val ksafe: KSafe,
    private val legacyDataStore: DataStore<Preferences>,
    private val logger: KomiStoreLogger,
) : ProxyRepository {
    private val migrationGate =
        KSafeMigrationGate {
            migrateToV3IfNeeded()
        }

    override fun getProxyConfig(scope: ProxyScope): Flow<ProxyConfig> =
        flow {
            migrationGate.await()
            emitAll(ksafe.safeGetFlow<ProxyConfig>(v3KeyFor(scope), ProxyConfig.System))
        }

    override suspend fun setProxyConfig(
        scope: ProxyScope,
        config: ProxyConfig,
    ) {
        migrationGate.await()
        // KSafe encrypt + disk writes are blocking; keep them off the caller's thread
        // (the save handler runs on the main dispatcher) so saving doesn't freeze the UI.
        withContext(Dispatchers.IO) {
            ksafe.safePut(v3KeyFor(scope), config)
            ProxyManager.setConfig(scope, config)
        }
    }

    override fun getMasterProxyConfig(): Flow<ProxyConfig?> =
        flow {
            migrationGate.await()
            emitAll(
                ksafe
                    .safeGetFlow(MASTER_CONFIG_V3_KEY, StoredMasterProxy(null))
                    .map { it.config },
            )
        }

    override suspend fun setMasterProxyConfig(config: ProxyConfig) {
        migrationGate.await()
        withContext(Dispatchers.IO) {
            ksafe.safePut(MASTER_CONFIG_V3_KEY, StoredMasterProxy(config))
        }
    }

    override fun getUseMaster(scope: ProxyScope): Flow<Boolean> =
        flow {
            migrationGate.await()
            emitAll(ksafe.safeGetFlow(useMasterKeyFor(scope), false))
        }

    override suspend fun setUseMaster(
        scope: ProxyScope,
        useMaster: Boolean,
    ) {
        migrationGate.await()
        withContext(Dispatchers.IO) {
            ksafe.safePut(useMasterKeyFor(scope), useMaster)
        }
    }

    private suspend fun migrateToV3IfNeeded() {
        if (ksafe.safeGet(MIGRATION_MARKER_V3, false)) return
        val dataStoreOk = migrateLegacyDataStoreTo5KeyIfNeeded()
        val singleKeyOk =
            migrateFiveKeysToSingleKeyV3(
                ksafe = ksafe,
                logger = logger,
                writeScopeV3 = { scope, config -> ksafe.safePut(v3KeyFor(scope), config) },
                writeMasterV3 = { master -> ksafe.safePut(MASTER_CONFIG_V3_KEY, master) },
            )
        if (dataStoreOk && singleKeyOk) {
            ksafe.safePut(MIGRATION_MARKER_V3, true)
        }
    }

    private suspend fun migrateLegacyDataStoreTo5KeyIfNeeded(): Boolean {
        if (ksafe.safeGet(MIGRATION_MARKER_V1, false)) return true
        val snapshot = readLegacyDataStoreSnapshot()
        return if (snapshot == null) {
            false
        } else {
            var anyFailure = false
            val keysToClear = mutableListOf<Preferences.Key<*>>()
            for (scope in ProxyScope.entries) {
                val result = copyScopeFromDataStore(snapshot, scope)
                if (!result.succeeded) anyFailure = true
                keysToClear += result.migratedLegacyKeys
            }
            if (keysToClear.isNotEmpty() && !clearLegacyDataStoreKeys(keysToClear)) {
                anyFailure = true
            }
            if (!anyFailure) {
                ksafe.safePut(MIGRATION_MARKER_V1, true)
            }
            !anyFailure
        }
    }

    private suspend fun readLegacyDataStoreSnapshot(): Preferences? =
        try {
            legacyDataStore.data.first()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }

    private suspend fun clearLegacyDataStoreKeys(scopeKeys: List<Preferences.Key<*>>): Boolean {
        val allKeys =
            scopeKeys +
                listOf(
                    stringPreferencesKey("proxy_type"),
                    stringPreferencesKey("proxy_host"),
                    intPreferencesKey("proxy_port"),
                    stringPreferencesKey("proxy_username"),
                    stringPreferencesKey("proxy_password"),
                )
        return try {
            legacyDataStore.edit { prefs -> allKeys.forEach { prefs.remove(it) } }
            true
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            false
        }
    }

    private suspend fun copyScopeFromDataStore(
        snapshot: Preferences,
        scope: ProxyScope,
    ): DataStoreScopeCopyResult {
        val keys = legacyKeysFor(scope)
        val prefix = scopePrefix(scope)
        val typeLegacyKey = stringPreferencesKey("${prefix}_proxy_type")
        val scopeType = snapshot[typeLegacyKey]
        val type = scopeType ?: snapshot[stringPreferencesKey("proxy_type")]
        return when {
            type == null -> {
                DataStoreScopeCopyResult(succeeded = true, migratedLegacyKeys = emptyList())
            }

            !ksafe.safePut(keys.type, type) -> {
                DataStoreScopeCopyResult(succeeded = false, migratedLegacyKeys = emptyList())
            }

            else -> {
                val cleared = mutableListOf<Preferences.Key<*>>()
                if (scopeType != null) cleared += typeLegacyKey
                var ok =
                    copyLegacyPref(
                        snapshot,
                        stringPreferencesKey("${prefix}_proxy_host"),
                        stringPreferencesKey("proxy_host"),
                        keys.host,
                        cleared,
                    )
                ok =
                    copyLegacyPref(
                        snapshot,
                        intPreferencesKey("${prefix}_proxy_port"),
                        intPreferencesKey("proxy_port"),
                        keys.port,
                        cleared,
                    ) && ok
                ok =
                    copyLegacyPref(
                        snapshot,
                        stringPreferencesKey("${prefix}_proxy_username"),
                        stringPreferencesKey("proxy_username"),
                        keys.username,
                        cleared,
                    ) && ok
                ok =
                    copyLegacyPref(
                        snapshot,
                        stringPreferencesKey("${prefix}_proxy_password"),
                        stringPreferencesKey("proxy_password"),
                        keys.password,
                        cleared,
                    ) && ok
                DataStoreScopeCopyResult(ok, cleared)
            }
        }
    }

    private suspend inline fun <reified T : Any> copyLegacyPref(
        snapshot: Preferences,
        scopedKey: Preferences.Key<T>,
        globalKey: Preferences.Key<T>,
        ksafeKey: String,
        cleared: MutableList<Preferences.Key<*>>,
    ): Boolean {
        val value = snapshot[scopedKey] ?: snapshot[globalKey] ?: return true
        val saved = ksafe.safePut(ksafeKey, value)
        if (saved) cleared += scopedKey
        return saved
    }

    internal companion object {
        const val MIGRATION_MARKER_V1 = "__migrated_proxy_v1__"
        const val MIGRATION_MARKER_MASTER_V2 = "__migrated_proxy_master_v2__"
        const val MIGRATION_MARKER_V3 = "proxy_single_key_v3_migrated"
        const val MASTER_CONFIG_V3_KEY = "master_proxy_config_v3"
        const val MAX_PORT = 65535

        fun scopePrefix(scope: ProxyScope): String =
            when (scope) {
                ProxyScope.DISCOVERY -> "discovery"
                ProxyScope.DOWNLOAD -> "download"
                ProxyScope.TRANSLATION -> "translation"
            }

        fun v3KeyFor(scope: ProxyScope): String = "${scopePrefix(scope)}_proxy_config_v3"

        fun useMasterKeyFor(scope: ProxyScope): String = "${scopePrefix(scope)}_proxy_use_master"

        internal fun legacyKeysFor(scope: ProxyScope): LegacyFiveKeys {
            val prefix = scopePrefix(scope)
            return LegacyFiveKeys(
                type = "${prefix}_proxy_type",
                host = "${prefix}_proxy_host",
                port = "${prefix}_proxy_port",
                username = "${prefix}_proxy_username",
                password = "${prefix}_proxy_password",
            )
        }

        internal val LEGACY_MASTER_KEYS =
            LegacyFiveKeys(
                type = "master_proxy_type",
                host = "master_proxy_host",
                port = "master_proxy_port",
                username = "master_proxy_username",
                password = "master_proxy_password",
            )
    }
}

private data class DataStoreScopeCopyResult(
    val succeeded: Boolean,
    val migratedLegacyKeys: List<Preferences.Key<*>>,
)

internal data class LegacyFiveKeys(
    val type: String,
    val host: String,
    val port: String,
    val username: String,
    val password: String,
) {
    val all: List<String> get() = listOf(type, host, port, username, password)
}

private data class LegacyFiveKeySnapshot(
    val hasAnyKey: Boolean,
    val config: ProxyConfig?,
)

private data class LegacyRawFields(
    val type: String,
    val host: String?,
    val port: Int?,
    val username: String?,
    val password: String?,
)

private data class MasterMigrationContext(
    val masterSnapshot: LegacyFiveKeySnapshot,
    val masterTarget: ProxyConfig?,
    val masterV2Done: Boolean,
    val effectiveScopes: Map<ProxyScope, ProxyConfig>,
    val scopesOk: Boolean,
)

// Single linear migration pass: snapshot all old 5-key groups once before any deletion so
// master majority calculation never re-reads already-deleted legacy keys, and delete a group's
// legacy keys only after its v3 write returns true.
internal suspend fun migrateFiveKeysToSingleKeyV3(
    ksafe: KSafe,
    logger: KomiStoreLogger,
    writeScopeV3: suspend (ProxyScope, ProxyConfig) -> Boolean,
    writeMasterV3: suspend (StoredMasterProxy) -> Boolean,
): Boolean {
    val scopeSnapshots =
        ProxyScope.entries.associateWith { scope ->
            readLegacySnapshot(ksafe, ProxyRepositoryImpl.legacyKeysFor(scope), logger)
        }
    val masterSnapshot = readLegacySnapshot(ksafe, ProxyRepositoryImpl.LEGACY_MASTER_KEYS, logger)
    val masterV2Done = ksafe.safeGet(ProxyRepositoryImpl.MIGRATION_MARKER_MASTER_V2, false)

    val scopesOk = migrateLegacyScopes(ksafe, scopeSnapshots, writeScopeV3)
    val effectiveScopes = resolveEffectiveScopes(ksafe, scopeSnapshots)
    val hasAnyScopeData =
        scopeSnapshots.values.any { it.hasAnyKey } || effectiveScopes.values.any { it != ProxyConfig.System }
    val masterTarget =
        when {
            masterSnapshot.hasAnyKey -> masterSnapshot.config
            !masterV2Done && hasAnyScopeData -> computeMajorityMaster(effectiveScopes)
            else -> null
        }

    val masterOk =
        migrateLegacyMaster(
            ksafe = ksafe,
            context = MasterMigrationContext(masterSnapshot, masterTarget, masterV2Done, effectiveScopes, scopesOk),
            writeMasterV3 = writeMasterV3,
        )
    return scopesOk && masterOk
}

private suspend fun migrateLegacyScopes(
    ksafe: KSafe,
    scopeSnapshots: Map<ProxyScope, LegacyFiveKeySnapshot>,
    writeScopeV3: suspend (ProxyScope, ProxyConfig) -> Boolean,
): Boolean {
    var allSucceeded = true
    for (scope in ProxyScope.entries) {
        val snap = scopeSnapshots.getValue(scope)
        if (!snap.hasAnyKey) continue
        val target = snap.config ?: ProxyConfig.System
        if (writeScopeV3(scope, target)) {
            deleteLegacyKeys(ksafe, ProxyRepositoryImpl.legacyKeysFor(scope))
        } else {
            allSucceeded = false
        }
    }
    return allSucceeded
}

private suspend fun resolveEffectiveScopes(
    ksafe: KSafe,
    scopeSnapshots: Map<ProxyScope, LegacyFiveKeySnapshot>,
): Map<ProxyScope, ProxyConfig> =
    ProxyScope.entries.associateWith { scope ->
        val snap = scopeSnapshots.getValue(scope)
        if (snap.hasAnyKey) {
            snap.config ?: ProxyConfig.System
        } else {
            ksafe.safeGet(ProxyRepositoryImpl.v3KeyFor(scope), ProxyConfig.System)
        }
    }

private suspend fun migrateLegacyMaster(
    ksafe: KSafe,
    context: MasterMigrationContext,
    writeMasterV3: suspend (StoredMasterProxy) -> Boolean,
): Boolean =
    when {
        context.masterTarget != null -> {
            if (!writeMasterV3(StoredMasterProxy(context.masterTarget))) {
                false
            } else {
                if (context.masterSnapshot.hasAnyKey) deleteLegacyKeys(ksafe, ProxyRepositoryImpl.LEGACY_MASTER_KEYS)
                if (context.masterV2Done) true else persistMasterV2Flags(ksafe, context.effectiveScopes, context.masterTarget)
            }
        }

        context.masterSnapshot.hasAnyKey -> {
            deleteLegacyKeys(ksafe, ProxyRepositoryImpl.LEGACY_MASTER_KEYS)
            true
        }

        else -> {
            if (!context.masterV2Done && context.scopesOk) {
                ksafe.safePut(ProxyRepositoryImpl.MIGRATION_MARKER_MASTER_V2, true)
            }
            true
        }
    }

private suspend fun persistMasterV2Flags(
    ksafe: KSafe,
    effectiveScopes: Map<ProxyScope, ProxyConfig>,
    masterTarget: ProxyConfig,
): Boolean {
    var allUseMasterOk = true
    for (scope in ProxyScope.entries) {
        val matches = effectiveScopes.getValue(scope) == masterTarget
        if (!ksafe.safePut(ProxyRepositoryImpl.useMasterKeyFor(scope), matches)) {
            allUseMasterOk = false
        }
    }
    if (allUseMasterOk) {
        ksafe.safePut(ProxyRepositoryImpl.MIGRATION_MARKER_MASTER_V2, true)
    }
    return allUseMasterOk
}

private suspend fun readLegacySnapshot(
    ksafe: KSafe,
    keys: LegacyFiveKeys,
    logger: KomiStoreLogger,
): LegacyFiveKeySnapshot {
    val type = ksafe.safeGet<String?>(keys.type, null)
    val host = ksafe.safeGet<String?>(keys.host, null)
    val port = ksafe.safeGet<Int?>(keys.port, null)
    val user = ksafe.safeGet<String?>(keys.username, null)
    val pass = ksafe.safeGet<String?>(keys.password, null)
    val hasAny = type != null || host != null || port != null || user != null || pass != null
    val config = type?.let { parseLegacyConfig(LegacyRawFields(it, host, port, user, pass), logger) }
    return LegacyFiveKeySnapshot(hasAnyKey = hasAny, config = config)
}

private suspend fun deleteLegacyKeys(
    ksafe: KSafe,
    keys: LegacyFiveKeys,
) {
    keys.all.forEach { key -> ksafe.safeDelete(key) }
}

private fun computeMajorityMaster(configs: Map<ProxyScope, ProxyConfig>): ProxyConfig {
    val tieBreakOrder = listOf(ProxyScope.DOWNLOAD, ProxyScope.DISCOVERY, ProxyScope.TRANSLATION)
    val counts = configs.values.groupingBy { it }.eachCount()
    val maxCount = counts.values.maxOrNull() ?: 0
    val winners = counts.filterValues { it == maxCount }.keys
    return tieBreakOrder.firstNotNullOfOrNull { scope ->
        configs[scope]?.takeIf { it in winners }
    } ?: ProxyConfig.System
}

private fun parseLegacyConfig(
    raw: LegacyRawFields,
    logger: KomiStoreLogger,
): ProxyConfig =
    when (raw.type) {
        "system" -> {
            ProxyConfig.System
        }

        "none" -> {
            ProxyConfig.None
        }

        "http" -> {
            val validHost = raw.host?.takeIf { it.isNotBlank() }
            val validPort = raw.port?.takeIf { it in 1..ProxyRepositoryImpl.MAX_PORT }
            if (validHost != null && validPort != null) {
                ProxyConfig.Http(validHost, validPort, raw.username, raw.password)
            } else {
                logger.warn("Malformed HTTP proxy (host=${raw.host} port=${raw.port}); fallback System")
                ProxyConfig.System
            }
        }

        "socks" -> {
            val validHost = raw.host?.takeIf { it.isNotBlank() }
            val validPort = raw.port?.takeIf { it in 1..ProxyRepositoryImpl.MAX_PORT }
            if (validHost != null && validPort != null) {
                ProxyConfig.Socks(validHost, validPort, raw.username, raw.password)
            } else {
                logger.warn("Malformed SOCKS proxy (host=${raw.host} port=${raw.port}); fallback System")
                ProxyConfig.System
            }
        }

        else -> {
            ProxyConfig.System
        }
    }

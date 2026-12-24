package zed.rainxch.core.data.mirror

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import eu.anifantakis.lib.ksafe.KSafe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlin.time.Clock
import kotlin.time.Instant
import zed.rainxch.core.data.dto.MirrorEntry
import zed.rainxch.core.data.dto.MirrorListResponse
import zed.rainxch.core.data.network.GatewayNetworkRunner
import zed.rainxch.core.data.network.MirrorApiClient
import zed.rainxch.core.data.network.MirrorRewriter
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.data.scheduling.NetworkSource
import zed.rainxch.core.data.scheduling.NetworkTrafficClass
import zed.rainxch.core.data.secure.MigrationEntry
import zed.rainxch.core.data.secure.migrateDataStoreToKSafe
import zed.rainxch.core.data.secure.safeDelete
import zed.rainxch.core.data.secure.safeGet
import zed.rainxch.core.data.secure.safeGetFlow
import zed.rainxch.core.data.secure.safePut
import zed.rainxch.core.domain.model.mirror.MirrorConfig
import zed.rainxch.core.domain.model.mirror.MirrorPreference
import zed.rainxch.core.domain.model.mirror.MirrorRemoved
import zed.rainxch.core.domain.model.mirror.MirrorStatus
import zed.rainxch.core.domain.model.mirror.MirrorType
import zed.rainxch.core.domain.model.mirror.TrafficKind
import zed.rainxch.core.domain.network.MirrorLatencyProbe
import zed.rainxch.core.domain.repository.MirrorRepository
import zed.rainxch.core.domain.scheduling.RequestResidency
import zed.rainxch.core.domain.scheduling.RequestResidencyElement
import zed.rainxch.core.domain.scheduling.TaskDemand

@Suppress("TooManyFunctions")
class MirrorRepositoryImpl(
    private val ksafe: KSafe,
    private val legacyDataStore: DataStore<Preferences>,
    private val apiClient: MirrorApiClient,
    private val latencyProbe: MirrorLatencyProbe,
    appScope: CoroutineScope,
    gateway: NetworkGateway? = null,
) : MirrorRepository {
    private val networkRunner = GatewayNetworkRunner(gateway)
    private val json = Json { ignoreUnknownKeys = true }

    private val _catalog = MutableStateFlow<List<MirrorConfig>>(emptyList())
    private val _measuredLatencies = MutableStateFlow<Map<String, Int>>(emptyMap())
    private val _removedNotices = MutableSharedFlow<MirrorRemoved>(
        replay = 1,
        extraBufferCapacity = 4,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    private val migrationDeferred = CompletableDeferred<Unit>()
    private val catalogLoaded = CompletableDeferred<Unit>()

    init {
        appScope.launch {
            val _ =
                runCatching {
                    migrateDataStoreToKSafe(
                    legacy = legacyDataStore,
                    ksafe = ksafe,
                    markerKey = MIGRATION_MARKER,
                    entries = listOf(
                        MigrationEntry(
                            legacyKey = stringPreferencesKey("mirror_preferred_id"),
                            ksafeKey = K_PREFERRED
                        ),
                        MigrationEntry(
                            legacyKey = stringPreferencesKey("mirror_custom_template"),
                            ksafeKey = K_CUSTOM_TEMPLATE
                        ),
                        MigrationEntry(
                            legacyKey = stringPreferencesKey("mirror_cached_list_json"),
                            ksafeKey = K_CACHED_JSON
                        ),
                        MigrationEntry(
                            legacyKey = longPreferencesKey("mirror_cached_list_at"),
                            ksafeKey = K_CACHED_AT
                        ),
                    ),
                )
            }
            migrationDeferred.complete(Unit)
            try {
                val cachedEntries = readCachedMirrorEntries()
                _catalog.value = readCachedCatalogOrBundled(cachedEntries)
                resetDeprecatedPreferenceIfNeeded(cachedEntries)
            } finally {
                catalogLoaded.complete(Unit)
            }
        }
    }

    override fun observeCatalog(): Flow<List<MirrorConfig>> =
        flow {
            catalogLoaded.await()
            emitAll(_catalog)
        }

    override suspend fun refreshCatalog(): Result<Unit> = refreshCatalog(userInitiated = false)

    override suspend fun refreshCatalog(userInitiated: Boolean): Result<Unit> =
        withContext(currentCoroutineContext()[RequestResidencyElement] ?: RequestResidencyElement(RequestResidency.BackgroundResident)) {
            networkRunner
                .runBackendResult(
                    owner = "MirrorRepository",
                    operationId = "mirrors-list",
                    source = NetworkSource.Browse,
                    trafficClass = NetworkTrafficClass.InteractiveUi,
                    demand = TaskDemand.NormalProgress,
                    userInitiated = userInitiated,
                ) {
                    apiClient.fetchList()
                }.onSuccess { response ->
                    val activeMirrors = response.mirrors.filterNot { it.id in DEPRECATED_MIRROR_IDS }
                    val configs = activeMirrors.map { it.toDomain() }.withBundledDirect()
                    val previousCatalog = _catalog.value
                    _catalog.value = configs
                    ksafe.safePut(
                        K_CACHED_JSON,
                        json.encodeToString(MirrorListResponse.serializer(), response.copy(mirrors = activeMirrors)),
                    )
                    ksafe.safePut(K_CACHED_AT, Clock.System.now().toEpochMilliseconds())
                    checkSelectedMirrorStillExists(fresh = configs, previous = previousCatalog)
                }.map { }
        }

    override fun observePreference(): Flow<MirrorPreference> =
        flow {
            migrationDeferred.await()
            emitAll(
                combine(
                    ksafe.safeGetFlow(K_ROUTING_MODE, ""),
                    ksafe.safeGetFlow(K_AUTO_POOL_IDS, ""),
                    ksafe.safeGetFlow(K_PREFERRED, MirrorConfig.DIRECT_ID),
                    ksafe.safeGetFlow(K_CUSTOM_TEMPLATE, ""),
                    _catalog,
                ) { routingMode, autoPoolRaw, preferredId, customTemplate, catalog ->
                    resolvePreference(
                        routingMode = routingMode,
                        autoPoolRaw = autoPoolRaw,
                        preferredId = preferredId,
                        customTemplate = customTemplate,
                        catalog = catalog.ifEmpty { BundledMirrors.ALL },
                    )
                },
            )
        }

    override suspend fun setPreference(pref: MirrorPreference) {
        migrationDeferred.await()
        val currentCatalog = _catalog.value.ifEmpty { BundledMirrors.ALL }
        val customTemplate = ksafe.safeGet(K_CUSTOM_TEMPLATE, "")
        if (!RouteSelector.hasValidReleaseAssetRoute(pref, currentCatalog, customTemplate)) {
            return
        }
        when (pref) {
            MirrorPreference.DirectOnly -> {
                ksafe.safePut(K_ROUTING_MODE, MODE_DIRECT_ONLY)
                ksafe.safePut(K_PREFERRED, MirrorConfig.DIRECT_ID)
            }

            is MirrorPreference.PinnedSingle -> {
                ksafe.safePut(K_ROUTING_MODE, MODE_PINNED_SINGLE)
                ksafe.safePut(K_PREFERRED, pref.id)
            }

            is MirrorPreference.AutoPool -> {
                ksafe.safePut(K_ROUTING_MODE, MODE_AUTO_POOL)
                ksafe.safePut(K_AUTO_POOL_IDS, encodePoolIds(pref.enabledIds))
            }
        }
    }

    override fun observeCustomTemplate(): Flow<String> =
        flow {
            migrationDeferred.await()
            emitAll(ksafe.safeGetFlow(K_CUSTOM_TEMPLATE, ""))
        }

    override suspend fun setCustomTemplate(template: String) {
        migrationDeferred.await()
        val trimmed = template.trim()
        val currentCatalog = _catalog.value.ifEmpty { BundledMirrors.ALL }
        if (trimmed.isEmpty()) {
            ksafe.safeDelete(K_CUSTOM_TEMPLATE)
            reconcileAfterCustomTemplateChange(currentCatalog, "")
            return
        }
        if (MirrorRewriter.validateCustomTemplate(trimmed) != null) return
        ksafe.safePut(K_CUSTOM_TEMPLATE, trimmed)
        reconcileAfterCustomTemplateChange(currentCatalog, trimmed)
    }

    override fun observeMeasuredLatencies(): Flow<Map<String, Int>> = _measuredLatencies.asStateFlow()

    override suspend fun measureLatencies(): Result<Map<String, Int>> =
        measureLatencies(userInitiated = false)

    override suspend fun measureLatencies(userInitiated: Boolean): Result<Map<String, Int>> =
        try {
            catalogLoaded.await()
            val pref = observePreference().first()
            val customTemplate = observeCustomTemplate().first()
            val effective = RouteSelector.effectiveCatalog(_catalog.value, customTemplate)
            val allowedIds = RouteSelector.effectiveProbeIds(pref, effective, customTemplate)
            val targets = effective.filter { it.id in allowedIds }
            val measured = latencyProbe.probe(targets, userInitiated)
            _measuredLatencies.value = measured
            Result.success(measured)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }

    override fun observeRemovedNotices(): Flow<MirrorRemoved> = _removedNotices.asSharedFlow()

    @Suppress("ReturnCount")
    private fun resolvePreference(
        routingMode: String,
        autoPoolRaw: String,
        preferredId: String,
        customTemplate: String,
        catalog: List<MirrorConfig>,
    ): MirrorPreference {
        if (routingMode.isBlank()) {
            return migrateLegacyPreference(preferredId, customTemplate)
        }
        return when (routingMode) {
            MODE_DIRECT_ONLY -> {
                MirrorPreference.DirectOnly
            }

            MODE_PINNED_SINGLE -> {
                resolvePinnedPreference(preferredId, customTemplate)
            }

            MODE_AUTO_POOL -> {
                val parsed = decodePoolIds(autoPoolRaw)
                val ids = if (parsed.isEmpty()) RouteSelector.defaultAutoPoolIds(catalog, customTemplate) else parsed
                if (RouteSelector.hasValidReleaseAssetRoute(MirrorPreference.AutoPool(ids), catalog, customTemplate)) {
                    MirrorPreference.AutoPool(ids)
                } else {
                    MirrorPreference.AutoPool(ids + MirrorConfig.DIRECT_ID)
                }
            }

            else -> {
                MirrorPreference.DirectOnly
            }
        }
    }

    private fun migrateLegacyPreference(
        preferredId: String,
        customTemplate: String,
    ): MirrorPreference =
        when {
            preferredId.isBlank() || preferredId == MirrorConfig.DIRECT_ID -> {
                MirrorPreference.DirectOnly
            }

            preferredId == MirrorConfig.CUSTOM_ID -> {
                if (TrafficKind.RELEASE_ASSET in MirrorRewriter.supportedTrafficKinds(customTemplate)) {
                    MirrorPreference.PinnedSingle(MirrorConfig.CUSTOM_ID)
                } else {
                    MirrorPreference.DirectOnly
                }
            }

            preferredId in DEPRECATED_MIRROR_IDS -> {
                MirrorPreference.DirectOnly
            }

            else -> {
                MirrorPreference.PinnedSingle(preferredId)
            }
        }

    private fun resolvePinnedPreference(
        preferredId: String,
        customTemplate: String,
    ): MirrorPreference {
        val id = preferredId.ifBlank { MirrorConfig.DIRECT_ID }
        return when {
            id in DEPRECATED_MIRROR_IDS -> {
                MirrorPreference.DirectOnly
            }

            id == MirrorConfig.CUSTOM_ID &&
                TrafficKind.RELEASE_ASSET !in MirrorRewriter.supportedTrafficKinds(customTemplate) -> {
                MirrorPreference.DirectOnly
            }

            else -> {
                MirrorPreference.PinnedSingle(id)
            }
        }
    }

    private suspend fun reconcileAfterCustomTemplateChange(
        catalog: List<MirrorConfig>,
        newTemplate: String,
    ) {
        val pref = observePreference().first()
        when (pref) {
            is MirrorPreference.PinnedSingle -> {
                if (pref.id == MirrorConfig.CUSTOM_ID &&
                    !RouteSelector.hasValidReleaseAssetRoute(pref, catalog, newTemplate)
                ) {
                    setPreference(MirrorPreference.DirectOnly)
                }
            }

            is MirrorPreference.AutoPool -> {
                if (newTemplate.isEmpty() && MirrorConfig.CUSTOM_ID in pref.enabledIds) {
                    val remaining = pref.enabledIds - MirrorConfig.CUSTOM_ID
                    val next =
                        if (RouteSelector.hasValidReleaseAssetRoute(MirrorPreference.AutoPool(remaining), catalog, "")) {
                            remaining
                        } else {
                            remaining + MirrorConfig.DIRECT_ID
                        }
                    setPreference(MirrorPreference.AutoPool(next))
                }
            }

            MirrorPreference.DirectOnly -> {}
        }
    }

    private suspend fun readCachedCatalogOrBundled(cachedEntries: List<MirrorEntry>? = null): List<MirrorConfig> =
        catalogFrom(cachedEntries ?: readCachedMirrorEntries())

    private suspend fun readCachedMirrorEntries(): List<MirrorEntry>? {
        val cachedJson = runCatching {
            ksafe.safeGet(key = K_CACHED_JSON, defaultValue = "")
        }.getOrDefault("")
        if (cachedJson.isBlank()) return null
        return runCatching {
            json.decodeFromString(
                deserializer = MirrorListResponse.serializer(),
                string = cachedJson
            ).mirrors
        }.getOrNull()
    }

    private fun catalogFrom(cachedEntries: List<MirrorEntry>?): List<MirrorConfig> =
        if (cachedEntries == null) {
            BundledMirrors.ALL.sortedBy { it.status.ordinal }
        } else {
            cachedEntries
                .filterNot { it.id in DEPRECATED_MIRROR_IDS }
                .map { it.toDomain() }
                .sortedBy { it.status.ordinal }
                .withBundledDirect()
        }

    private suspend fun resetDeprecatedPreferenceIfNeeded(cachedEntries: List<MirrorEntry>?) {
        val preferredId = ksafe.safeGet(K_PREFERRED, MirrorConfig.DIRECT_ID)
        if (preferredId in DEPRECATED_MIRROR_IDS) {
            val displayName =
                cachedEntries?.firstOrNull { it.id == preferredId }?.name
                    ?: DEPRECATED_MIRROR_NAMES[preferredId]
                    ?: preferredId
            setPreference(MirrorPreference.DirectOnly)
            _removedNotices.tryEmit(MirrorRemoved(displayName = displayName))
        }
        val autoPoolRaw = ksafe.safeGet(K_AUTO_POOL_IDS, "")
        if (autoPoolRaw.isNotBlank()) {
            val rawIds = autoPoolRaw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            val deprecatedInPool = rawIds.filter { it in DEPRECATED_MIRROR_IDS }
            if (deprecatedInPool.isNotEmpty()) {
                val cleaned = rawIds - DEPRECATED_MIRROR_IDS
                val currentCatalog = _catalog.value.ifEmpty { BundledMirrors.ALL }
                val customTemplate = ksafe.safeGet(K_CUSTOM_TEMPLATE, "")
                val nextIds =
                    if (RouteSelector.hasValidReleaseAssetRoute(MirrorPreference.AutoPool(cleaned), currentCatalog, customTemplate)) {
                        cleaned
                    } else {
                        cleaned + MirrorConfig.DIRECT_ID
                    }
                ksafe.safePut(K_AUTO_POOL_IDS, encodePoolIds(nextIds))
            }
        }
    }

    private suspend fun checkSelectedMirrorStillExists(
        fresh: List<MirrorConfig>,
        previous: List<MirrorConfig>,
    ) {
        val pref = observePreference().first()
        val freshIds = fresh.mapTo(HashSet()) { it.id }
        when (pref) {
            is MirrorPreference.PinnedSingle -> {
                if (pref.id == MirrorConfig.DIRECT_ID || pref.id == MirrorConfig.CUSTOM_ID) return
                if (pref.id !in freshIds) {
                    val previousName = previous.firstOrNull { it.id == pref.id }?.name ?: pref.id
                    setPreference(MirrorPreference.DirectOnly)
                    _removedNotices.tryEmit(MirrorRemoved(displayName = previousName))
                }
            }

            is MirrorPreference.AutoPool -> {
                val removedIds =
                    pref.enabledIds.filter { id ->
                        id != MirrorConfig.DIRECT_ID && id != MirrorConfig.CUSTOM_ID && id !in freshIds
                    }
                if (removedIds.isEmpty()) return
                val customTemplate = ksafe.safeGet(K_CUSTOM_TEMPLATE, "")
                val remaining = pref.enabledIds - removedIds.toSet()
                val nextIds =
                    if (RouteSelector.hasValidReleaseAssetRoute(MirrorPreference.AutoPool(remaining), fresh, customTemplate)) {
                        remaining
                    } else {
                        remaining + MirrorConfig.DIRECT_ID
                    }
                setPreference(MirrorPreference.AutoPool(nextIds))
                removedIds.forEach { id ->
                    val previousName = previous.firstOrNull { it.id == id }?.name ?: id
                    _removedNotices.tryEmit(MirrorRemoved(displayName = previousName))
                }
            }

            MirrorPreference.DirectOnly -> {}
        }
    }

    private fun decodePoolIds(raw: String): Set<String> =
        raw
            .split(',')
            .map { it.trim() }
            .filterTo(LinkedHashSet()) { it.isNotEmpty() && it !in DEPRECATED_MIRROR_IDS }

    private fun encodePoolIds(ids: Set<String>): String =
        ids
            .asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && it !in DEPRECATED_MIRROR_IDS }
            .sorted()
            .joinToString(",")

    private fun MirrorEntry.toDomain(): MirrorConfig =
        MirrorConfig(
            id = id,
            name = name,
            urlTemplate = urlTemplate,
            type = when (type) {
                "official" -> MirrorType.OFFICIAL
                else -> MirrorType.COMMUNITY
            },
            status = when (status) {
                "ok" -> MirrorStatus.OK
                "degraded" -> MirrorStatus.DEGRADED
                "down" -> MirrorStatus.DOWN
                else -> MirrorStatus.UNKNOWN
            },
            latencyMs = latencyMs,
            lastCheckedAt = lastCheckedAt?.let { runCatching { Instant.parse(it) }.getOrNull() },
            trafficKinds = trafficKinds
                ?.mapNotNull { TrafficKind.fromWire(it) }
                ?.toSet()
                ?.ifEmpty { null }
                ?: setOf(TrafficKind.RELEASE_ASSET, TrafficKind.RAW_FILE),
        )

    private companion object {
        const val MIGRATION_MARKER = "__migrated_mirror_v1__"
        const val K_ROUTING_MODE = "mirror_routing_mode"
        const val K_AUTO_POOL_IDS = "mirror_auto_pool_ids"
        const val K_PREFERRED = "mirror_preferred_id"
        const val K_CUSTOM_TEMPLATE = "mirror_custom_template"
        const val K_CACHED_JSON = "mirror_cached_list_json"
        const val K_CACHED_AT = "mirror_cached_list_at"
        const val MODE_DIRECT_ONLY = "direct_only"
        const val MODE_AUTO_POOL = "auto_pool"
        const val MODE_PINNED_SINGLE = "pinned_single"
        val DEPRECATED_MIRROR_IDS = setOf("moeyy_xyz", "ghps_cc", "gh_99988866_xyz")
        val DEPRECATED_MIRROR_NAMES =
            mapOf(
                "moeyy_xyz" to "github.moeyy.xyz",
                "ghps_cc" to "ghps.cc",
                "gh_99988866_xyz" to "gh.api.99988866.xyz",
            )
    }
}

// The backend catalog can leave out Direct, and the picker only offers what the catalog lists.
internal fun List<MirrorConfig>.withBundledDirect(): List<MirrorConfig> =
    if (any { it.id == "direct" }) {
        this
    } else {
        BundledMirrors.ALL.filter { it.id == "direct" } + this
    }

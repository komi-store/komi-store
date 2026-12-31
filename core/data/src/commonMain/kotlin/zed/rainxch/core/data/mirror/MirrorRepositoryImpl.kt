package zed.rainxch.core.data.mirror

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import eu.anifantakis.lib.ksafe.KSafe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.time.TimeSource
import zed.rainxch.core.data.dto.MirrorEntry
import zed.rainxch.core.data.dto.MirrorListResponse
import zed.rainxch.core.data.network.GatewayNetworkRunner
import zed.rainxch.core.data.network.MirrorApiClient
import zed.rainxch.core.data.network.MirrorRewriter
import zed.rainxch.core.data.scheduling.MonotonicClock
import zed.rainxch.core.data.scheduling.NetworkGateway
import zed.rainxch.core.data.scheduling.NetworkSource
import zed.rainxch.core.data.scheduling.NetworkTrafficClass
import zed.rainxch.core.data.secure.KSafeMigrationGate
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

@Suppress("TooManyFunctions", "LongParameterList")
class MirrorRepositoryImpl(
    private val ksafe: KSafe,
    private val legacyDataStore: DataStore<Preferences>,
    private val apiClient: MirrorApiClient,
    private val latencyProbe: MirrorLatencyProbe,
    private val appScope: CoroutineScope,
    gateway: NetworkGateway? = null,
    monotonicClock: MonotonicClock? = null,
    private val epochNowMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) : MirrorRepository {
    private val networkRunner = GatewayNetworkRunner(gateway)
    private val json = Json { ignoreUnknownKeys = true }
    private val monotonicOrigin = TimeSource.Monotonic.markNow()
    private val nowMonotonicMs: () -> Long =
        monotonicClock?.let { clock -> { clock.nowMs() } }
            ?: { monotonicOrigin.elapsedNow().inWholeMilliseconds }
    private val failureRefreshMutex = Mutex()
    private var nextFailureRefreshAllowedAtMs: Long = Long.MIN_VALUE

    private val _catalog = MutableStateFlow<List<MirrorConfig>>(emptyList())
    private val _measuredLatencies = MutableStateFlow<Map<String, Int>>(emptyMap())
    private val removedNoticesMutex = Mutex()
    private val migrationGate =
        KSafeMigrationGate(appScope) {
            migrateDataStoreToKSafe(
                legacy = legacyDataStore,
                ksafe = ksafe,
                markerKey = MIGRATION_MARKER,
                entries =
                    listOf(
                        MigrationEntry(
                            legacyKey = stringPreferencesKey("mirror_preferred_id"),
                            ksafeKey = K_PREFERRED,
                        ),
                        MigrationEntry(
                            legacyKey = stringPreferencesKey("mirror_custom_template"),
                            ksafeKey = K_CUSTOM_TEMPLATE,
                        ),
                        MigrationEntry(
                            legacyKey = stringPreferencesKey("mirror_cached_list_json"),
                            ksafeKey = K_CACHED_JSON,
                        ),
                        MigrationEntry(
                            legacyKey = longPreferencesKey("mirror_cached_list_at"),
                            ksafeKey = K_CACHED_AT,
                        ),
                    ),
            )
        }
    private val catalogLoaded = CompletableDeferred<Unit>()

    init {
        appScope.launch {
            migrationGate.await()
            try {
                val cachedEntries = readCachedMirrorEntries()
                _catalog.value = readCachedCatalogOrBundled(cachedEntries)
                resetDeprecatedPreferenceIfNeeded(cachedEntries)
                resetDeadCustomMirrorIfNeeded()
                persistLegacyMigrationIfNeeded()
            } finally {
                catalogLoaded.complete(Unit)
            }
            refreshCatalogIfStaleInBackground()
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
                    ksafe.safePut(K_CACHED_AT, epochNowMs())
                    checkSelectedMirrorStillExists(fresh = configs, previous = previousCatalog)
                }.map { }
        }

    override fun notifyMirrorFailureRefreshIfDue() {
        appScope.launch {
            val claimed =
                failureRefreshMutex.withLock {
                    val nowMs = nowMonotonicMs()
                    if (nowMs < nextFailureRefreshAllowedAtMs) {
                        false
                    } else {
                        nextFailureRefreshAllowedAtMs = nowMs + FAILURE_REFRESH_COOLDOWN_MS
                        true
                    }
                }
            if (claimed) {
                refreshCatalog(userInitiated = false)
            }
        }
    }

    override fun observePreferredFirstId(): Flow<String?> =
        flow {
            migrationGate.await()
            emitAll(
                combine(
                    ksafe.safeGetFlow(K_ROUTING_MODE, ""),
                    ksafe.safeGetFlow(K_AUTO_POOL_IDS, ""),
                    ksafe.safeGetFlow(K_PREFERRED, MirrorConfig.DIRECT_ID),
                    ksafe.safeGetFlow(K_PREFERRED_FIRST_ID, ""),
                    ksafe.safeGetFlow(K_CUSTOM_TEMPLATE, ""),
                ) { routingMode, autoPoolRaw, preferredId, storedPreferredFirst, customTemplate ->
                    resolvePreferredFirstId(routingMode, autoPoolRaw, preferredId, storedPreferredFirst, customTemplate)
                },
            )
        }

    override fun observePreference(): Flow<MirrorPreference> =
        flow {
            migrationGate.await()
            emitAll(
                combine(
                    combine(
                        ksafe.safeGetFlow(K_ROUTING_MODE, ""),
                        ksafe.safeGetFlow(K_AUTO_POOL_IDS, ""),
                        ksafe.safeGetFlow(K_PREFERRED, MirrorConfig.DIRECT_ID),
                        ksafe.safeGetFlow(K_PINNED_ONLY_THIS_MIRROR, false),
                    ) { routingMode, autoPoolRaw, preferredId, onlyThisMirror ->
                        StoredRoutingPrefs(routingMode, autoPoolRaw, preferredId, onlyThisMirror)
                    },
                    ksafe.safeGetFlow(K_CUSTOM_TEMPLATE, ""),
                    _catalog,
                ) { stored, customTemplate, catalog ->
                    resolvePreference(
                        routingMode = stored.routingMode,
                        autoPoolRaw = stored.autoPoolRaw,
                        preferredId = stored.preferredId,
                        onlyThisMirror = stored.onlyThisMirror,
                        customTemplate = customTemplate,
                        catalog = catalog.ifEmpty { BundledMirrors.ALL },
                    )
                },
            )
        }

    override suspend fun setPreference(pref: MirrorPreference) {
        migrationGate.await()
        val currentCatalog = _catalog.value.ifEmpty { BundledMirrors.ALL }
        val customTemplate = ksafe.safeGet(K_CUSTOM_TEMPLATE, "")
        if (!RouteSelector.hasValidReleaseAssetRoute(pref, currentCatalog, customTemplate)) {
            return
        }
        when (pref) {
            MirrorPreference.DirectOnly -> {
                ksafe.safePut(K_ROUTING_MODE, MODE_DIRECT_ONLY)
                ksafe.safePut(K_PREFERRED, MirrorConfig.DIRECT_ID)
                ksafe.safePut(K_PINNED_ONLY_THIS_MIRROR, false)
                ksafe.safeDelete(K_PREFERRED_FIRST_ID)
            }

            is MirrorPreference.PinnedSingle -> {
                ksafe.safePut(K_ROUTING_MODE, MODE_PINNED_SINGLE)
                ksafe.safePut(K_PREFERRED, pref.id)
                ksafe.safePut(K_PINNED_ONLY_THIS_MIRROR, pref.onlyThisMirror)
                ksafe.safeDelete(K_PREFERRED_FIRST_ID)
            }

            is MirrorPreference.AutoPool -> {
                ksafe.safePut(K_ROUTING_MODE, MODE_AUTO_POOL)
                ksafe.safePut(K_AUTO_POOL_IDS, encodePoolIds(pref.enabledIds))
                val currentPreferredFirst = ksafe.safeGet(K_PREFERRED_FIRST_ID, "")
                if (currentPreferredFirst.isNotBlank() && currentPreferredFirst !in pref.enabledIds) {
                    ksafe.safeDelete(K_PREFERRED_FIRST_ID)
                }
            }
        }
    }

    override fun observeCustomTemplate(): Flow<String> =
        flow {
            migrationGate.await()
            emitAll(ksafe.safeGetFlow(K_CUSTOM_TEMPLATE, ""))
        }

    override suspend fun setCustomTemplate(template: String) {
        migrationGate.await()
        val trimmed = template.trim()
        val currentCatalog = _catalog.value.ifEmpty { BundledMirrors.ALL }
        if (trimmed.isEmpty()) {
            ksafe.safeDelete(K_CUSTOM_TEMPLATE)
            reconcileAfterCustomTemplateChange(currentCatalog, "")
            return
        }
        if (MirrorRewriter.validateCustomTemplate(trimmed) != null) return
        val previousTemplate = ksafe.safeGet(K_CUSTOM_TEMPLATE, "").trim()
        ksafe.safePut(K_CUSTOM_TEMPLATE, trimmed)
        reconcileAfterCustomTemplateChange(currentCatalog, trimmed, createdNew = previousTemplate.isEmpty())
    }

    override fun observeMeasuredLatencies(): Flow<Map<String, Int>> = _measuredLatencies.asStateFlow()

    override suspend fun measureLatencies(): Result<Map<String, Int>> =
        measureLatencies(userInitiated = false)

    override suspend fun measureLatencies(userInitiated: Boolean): Result<Map<String, Int>> =
        try {
            catalogLoaded.await()
            val customTemplate = observeCustomTemplate().first()
            val effective = RouteSelector.effectiveCatalog(_catalog.value, customTemplate)
            val measured = latencyProbe.probe(effective, userInitiated)
            _measuredLatencies.value = measured
            Result.success(measured)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }

    override fun observeRemovedNotices(): Flow<MirrorRemoved> =
        flow {
            migrationGate.await()
            var emitted = emptySet<String>()
            ksafe.safeGetFlow<List<String>>(K_REMOVED_NOTICES, emptyList()).collect { pending ->
                pending.filter { it !in emitted }.forEach { emit(MirrorRemoved(displayName = it)) }
                emitted = pending.toSet()
            }
        }

    override suspend fun markRemovedNoticeShown(notice: MirrorRemoved) {
        removedNoticesMutex.withLock {
            val pending = ksafe.safeGet<List<String>>(K_REMOVED_NOTICES, emptyList())
            ksafe.safePut(K_REMOVED_NOTICES, pending - notice.displayName)
        }
    }

    private suspend fun saveRemovedNotice(displayName: String) {
        removedNoticesMutex.withLock {
            val pending = ksafe.safeGet<List<String>>(K_REMOVED_NOTICES, emptyList())
            if (displayName !in pending) ksafe.safePut(K_REMOVED_NOTICES, pending + displayName)
        }
    }

    @Suppress("ReturnCount", "LongParameterList")
    private fun resolvePreference(
        routingMode: String,
        autoPoolRaw: String,
        preferredId: String,
        onlyThisMirror: Boolean,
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
                resolvePinnedPreference(preferredId, onlyThisMirror, customTemplate)
            }

            MODE_AUTO_POOL -> {
                val parsed = decodePoolIds(autoPoolRaw)
                val ids =
                    if (parsed.isEmpty()) {
                        RouteSelector.defaultAutoPoolIds(catalog, customTemplate, previousMirrorId = preferredId)
                    } else {
                        parsed
                    }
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
    ): MirrorPreference {
        val migratedId = validLegacyMirrorId(preferredId, customTemplate) ?: return MirrorPreference.DirectOnly
        return MirrorPreference.PinnedSingle(id = migratedId, onlyThisMirror = false)
    }

    private fun validLegacyMirrorId(
        preferredId: String,
        customTemplate: String,
    ): String? =
        when {
            preferredId.isBlank() || preferredId == MirrorConfig.DIRECT_ID -> {
                null
            }

            preferredId in DEPRECATED_MIRROR_IDS -> {
                null
            }

            preferredId == MirrorConfig.CUSTOM_ID -> {
                if (TrafficKind.RELEASE_ASSET in MirrorRewriter.supportedTrafficKinds(customTemplate)) {
                    MirrorConfig.CUSTOM_ID
                } else {
                    null
                }
            }

            else -> {
                preferredId
            }
        }

    private fun resolvePreferredFirstId(
        routingMode: String,
        autoPoolRaw: String,
        preferredId: String,
        storedPreferredFirst: String,
        customTemplate: String,
    ): String? =
        when {
            routingMode.isBlank() -> {
                validLegacyMirrorId(preferredId, customTemplate)
            }

            routingMode != MODE_AUTO_POOL -> {
                null
            }

            else -> {
                val candidate = storedPreferredFirst.trim().takeIf { it.isNotEmpty() && it != MirrorConfig.DIRECT_ID }
                val poolIds = decodePoolIds(autoPoolRaw)
                candidate?.takeIf { it !in DEPRECATED_MIRROR_IDS && (poolIds.isEmpty() || it in poolIds) }
            }
        }

    private suspend fun persistLegacyMigrationIfNeeded() {
        val routingMode = ksafe.safeGet(K_ROUTING_MODE, "")
        if (routingMode.isNotBlank()) return
        val preferredId = ksafe.safeGet(K_PREFERRED, MirrorConfig.DIRECT_ID)
        val customTemplate = ksafe.safeGet(K_CUSTOM_TEMPLATE, "")
        val migratedId = validLegacyMirrorId(preferredId, customTemplate) ?: return
        ksafe.safePut(K_ROUTING_MODE, MODE_PINNED_SINGLE)
        ksafe.safePut(K_PREFERRED, migratedId)
        ksafe.safePut(K_PINNED_ONLY_THIS_MIRROR, false)
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun refreshCatalogIfStaleInBackground() {
        val cachedAt =
            try {
                ksafe.safeGet(K_CACHED_AT, 0L)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                0L
            }
        val nowMs = epochNowMs()
        if (cachedAt > 0L && nowMs - cachedAt >= CATALOG_STALE_MS) {
            try {
                val _ = refreshCatalog(userInitiated = false)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Background catalog refresh is best-effort.
            }
        }
    }

    private fun resolvePinnedPreference(
        preferredId: String,
        onlyThisMirror: Boolean,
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
                MirrorPreference.PinnedSingle(id = id, onlyThisMirror = onlyThisMirror)
            }
        }
    }

    private suspend fun reconcileAfterCustomTemplateChange(
        catalog: List<MirrorConfig>,
        newTemplate: String,
        createdNew: Boolean = false,
    ) {
        val pref = observePreference().first()
        val supportsReleaseAsset = TrafficKind.RELEASE_ASSET in MirrorRewriter.supportedTrafficKinds(newTemplate)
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
                } else if (createdNew && supportsReleaseAsset && MirrorConfig.CUSTOM_ID !in pref.enabledIds) {
                    setPreference(MirrorPreference.AutoPool(pref.enabledIds + MirrorConfig.CUSTOM_ID))
                }
            }

            MirrorPreference.DirectOnly -> {
                if (createdNew && supportsReleaseAsset) {
                    setPreference(MirrorPreference.PinnedSingle(id = MirrorConfig.CUSTOM_ID, onlyThisMirror = false))
                }
            }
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
        if (preferredId in DEPRECATED_MIRROR_IDS && ksafe.safeGet(K_ROUTING_MODE, "") == MODE_AUTO_POOL) {
            ksafe.safePut(K_PREFERRED, MirrorConfig.DIRECT_ID)
        } else if (preferredId in DEPRECATED_MIRROR_IDS) {
            val displayName =
                cachedEntries?.firstOrNull { it.id == preferredId }?.name
                    ?: DEPRECATED_MIRROR_NAMES[preferredId]
                    ?: preferredId
            setPreference(MirrorPreference.DirectOnly)
            saveRemovedNotice(displayName)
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

    private suspend fun resetDeadCustomMirrorIfNeeded() {
        val host = MirrorRewriter.extractHost(ksafe.safeGet(K_CUSTOM_TEMPLATE, ""))
        if (host !in DEPRECATED_MIRROR_NAMES.values) return
        val pref = observePreference().first()
        val wasPinned = pref is MirrorPreference.PinnedSingle && pref.id == MirrorConfig.CUSTOM_ID
        val wasInPool = pref is MirrorPreference.AutoPool && MirrorConfig.CUSTOM_ID in pref.enabledIds
        if (wasPinned) setPreference(MirrorPreference.DirectOnly)
        setCustomTemplate("")
        if (wasPinned || wasInPool) saveRemovedNotice(host)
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
                    saveRemovedNotice(previousName)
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
                    saveRemovedNotice(previousName)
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
            // Ignore remote server-measured latencies; only local probes rank mirrors.
            latencyMs = null,
            lastCheckedAt = lastCheckedAt?.let { runCatching { Instant.parse(it) }.getOrNull() },
            trafficKinds = trafficKinds
                ?.mapNotNull { TrafficKind.fromWire(it) }
                ?.toSet()
                ?.ifEmpty { null }
                ?: setOf(TrafficKind.RELEASE_ASSET, TrafficKind.RAW_FILE),
        )

    private data class StoredRoutingPrefs(
        val routingMode: String,
        val autoPoolRaw: String,
        val preferredId: String,
        val onlyThisMirror: Boolean,
    )

    private companion object {
        const val MIGRATION_MARKER = "__migrated_mirror_v1__"
        const val K_ROUTING_MODE = "mirror_routing_mode"
        const val K_AUTO_POOL_IDS = "mirror_auto_pool_ids"
        const val K_PREFERRED = "mirror_preferred_id"
        const val K_PINNED_ONLY_THIS_MIRROR = "mirror_pinned_only_this_mirror"
        const val K_PREFERRED_FIRST_ID = "mirror_preferred_first_id"
        const val K_CUSTOM_TEMPLATE = "mirror_custom_template"
        const val K_CACHED_JSON = "mirror_cached_list_json"
        const val K_CACHED_AT = "mirror_cached_list_at"
        const val K_REMOVED_NOTICES = "mirror_removed_notices"
        const val MODE_DIRECT_ONLY = "direct_only"
        const val MODE_AUTO_POOL = "auto_pool"
        const val MODE_PINNED_SINGLE = "pinned_single"
        const val CATALOG_STALE_MS = 60 * 60 * 1000L
        const val FAILURE_REFRESH_COOLDOWN_MS = 10 * 60 * 1000L
        val DEPRECATED_MIRROR_IDS = setOf("ghfast_top", "moeyy_xyz", "ghps_cc", "gh_99988866_xyz")
        val DEPRECATED_MIRROR_NAMES =
            mapOf(
                "ghfast_top" to "ghfast.top",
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

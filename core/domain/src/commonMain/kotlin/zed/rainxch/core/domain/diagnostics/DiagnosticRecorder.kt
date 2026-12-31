package zed.rainxch.core.domain.diagnostics

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Instant

interface DiagnosticSink {
    suspend fun append(
        record: String,
        maxBytes: Long,
    )

    suspend fun read(): String

    suspend fun usedBytes(): Long

    suspend fun trim(maxBytes: Long)

    suspend fun clear()
}

@Suppress("TooManyFunctions", "LoopWithTooManyJumpStatements")
class DiagnosticRecorder(
    private val sink: DiagnosticSink,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val now: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) : DiagnosticReporter,
    DiagnosticManagement {
    private val processSessionId = Random.nextLong().toHexString()
    private val queues: Map<DiagnosticSeverity, Channel<QueueItem>> =
        DiagnosticSeverity.entries.associateWith { Channel(capacity = QUEUE_CAPACITY) }
    private val wakeSignal: Channel<Unit> = Channel(capacity = Channel.CONFLATED)
    private val capacity = MutableStateFlow(DiagnosticCapacity.DEFAULT)
    private val dropped = MutableStateFlow(emptyMap<DiagnosticSeverity, Long>())
    private val failures = MutableStateFlow(emptyMap<DiagnosticSeverity, Long>())
    private val _status = MutableStateFlow(statusSnapshot(DiagnosticCapacity.DEFAULT, 0L))
    private var generation = 0L
    private var recordOrder = now() * ORDER_PER_MILLISECOND
    private var writeTick = 0

    override val status: StateFlow<DiagnosticStatus> = _status.asStateFlow()

    init {
        scope.launch {
            var nextLevel = 0
            while (isActive) {
                while (isActive) {
                    val handledLevel = drainNextAvailable(nextLevel) ?: break
                    nextLevel = (handledLevel + 1) % LEVELS.size
                }
                if (isActive) {
                    wakeSignal.receive()
                }
            }
        }
    }

    override fun report(event: DiagnosticEvent) {
        val queued = QueuedEvent(event = event, reportedAt = Clock.System.now().toString(), generation = generation)
        if (queues.getValue(event.severity).trySend(queued).isSuccess) {
            val _ = wakeSignal.trySend(Unit)
        } else {
            dropped.update { counts -> counts + (event.severity to ((counts[event.severity] ?: 0L) + 1L)) }
        }
    }

    override suspend fun flush() {
        val barriers =
            DiagnosticSeverity.entries.map { level ->
                val done = CompletableDeferred<Unit>()
                val _ = wakeSignal.trySend(Unit)
                queues.getValue(level).send(FlushBarrier(generation = generation, done = done))
                val _ = wakeSignal.trySend(Unit)
                done
            }
        barriers.forEach { it.await() }
    }

    override suspend fun query(
        filter: DiagnosticFilter,
        cursor: String?,
        limit: Int,
    ): DiagnosticPage {
        if (filter.levels.isEmpty()) return DiagnosticPage(emptyList(), null, false)
        refreshStatus()
        val lastSeenOrder = cursor?.toLongOrNull() ?: Long.MAX_VALUE
        val records = readNewestFirst(filter).dropWhile { it.recordOrder >= lastSeenOrder }
        val page = records.take(limit.coerceIn(1, DiagnosticManagement.MAX_PAGE_SIZE))
        val hasMore = page.size < records.size
        return DiagnosticPage(
            records = page,
            nextCursor = if (hasMore) page.last().recordOrder.toString() else null,
            hasMore = hasMore,
        )
    }

    override suspend fun setRetentionCapacity(capacity: DiagnosticCapacity): Boolean {
        this.capacity.value = capacity
        sink.trim(capacity.bytes)
        refreshStatus()
        return true
    }

    override suspend fun clearHistory(): Boolean {
        generation += 1
        queues.values.forEach { queue ->
            while (true) {
                val item = queue.tryReceive().getOrNull() ?: break
                if (item is FlushBarrier) {
                    item.done.complete(Unit)
                }
            }
        }
        val _ = wakeSignal.trySend(Unit)
        sink.clear()
        refreshStatus()
        return true
    }

    private suspend fun drainNextAvailable(startIndex: Int): Int? {
        for (offset in LEVELS.indices) {
            val levelIndex = (startIndex + offset) % LEVELS.size
            val level = LEVELS[levelIndex]
            val item = queues.getValue(level).tryReceive().getOrNull() ?: continue
            when (item) {
                is FlushBarrier -> {
                    item.done.complete(Unit)
                }

                is QueuedEvent -> {
                    if (item.generation == generation) {
                        write(level, item)
                    }
                }
            }
            return levelIndex
        }
        return null
    }

    override suspend fun prepareExport(
        scope: DiagnosticExportScope,
        filter: DiagnosticFilter,
    ): DiagnosticExport {
        refreshStatus()
        val levels =
            if (scope == DiagnosticExportScope.ALL_RETAINED) {
                DiagnosticSeverity.entries.toSet()
            } else {
                filter.levels
            }
        val effectiveFilter = filter.copy(levels = levels)
        val records = readNewestFirst(effectiveFilter)
        return withContext(Dispatchers.Default) {
            DiagnosticExport(
                content = records.joinToString("\n") { it.line },
                scope = scope,
                levelCounts = records.groupingBy { it.level }.eachCount(),
                capacity = capacity.value,
            )
        }
    }

    fun observeCapacity(): StateFlow<DiagnosticCapacity> = capacity.asStateFlow()

    private suspend fun write(
        level: DiagnosticSeverity,
        queued: QueuedEvent,
    ) {
        val order = recordOrder++
        val record = render(level, queued, order)
        try {
            sink.append(record, capacity.value.bytes)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failures.update { counts -> counts + (level to ((counts[level] ?: 0L) + 1L)) }
        }
        writeTick += 1
        if (writeTick % STATUS_REFRESH_EVERY == 0) refreshStatus()
    }

    // The history can hold many megabytes of JSON, and the viewer asks for it from the main thread.
    private suspend fun readNewestFirst(filter: DiagnosticFilter): List<DiagnosticRecord> =
        withContext(Dispatchers.Default) {
            sink
                .read()
                .lineSequence()
                .mapNotNull { line -> line.toRecord(filter) }
                .sortedByDescending { it.recordOrder }
                .toList()
        }

    private suspend fun refreshStatus() {
        val used = sink.usedBytes()
        _status.value = statusSnapshot(capacity.value, used)
    }

    private fun statusSnapshot(
        capacity: DiagnosticCapacity,
        used: Long,
    ): DiagnosticStatus =
        DiagnosticStatus(
            capacity = capacity,
            usedBytes = used,
            levels =
                DiagnosticSeverity.entries.associateWith { level ->
                    DiagnosticLevelStatus(
                        droppedEvents = dropped.value[level] ?: 0L,
                        writeFailures = failures.value[level] ?: 0L,
                    )
                },
            historyGeneration = generation,
        )

    private fun render(
        level: DiagnosticSeverity,
        queued: QueuedEvent,
        order: Long,
    ): String {
        val event = queued.event
        val wire =
            WireDiagnosticRecord(
                schemaVersion = SCHEMA_VERSION,
                eventName = event.eventName,
                severity = level.name,
                component = event.component.wireName,
                outcome = event.outcome,
                reasonCode = event.reasonCode,
                operationId = event.operationId,
                parentOperationId = event.parentOperationId,
                stage = event.stage,
                attemptId = event.attemptId,
                processSessionId = processSessionId,
                sequence = order,
                recordOrder = order,
                timestamp = queued.reportedAt,
                data = event.data,
            )
        return DiagnosticLogRedactor.redact(DIAGNOSTIC_JSON.encodeToString(WireDiagnosticRecord.serializer(), wire))
    }

    private sealed interface QueueItem {
        val generation: Long
    }

    private data class QueuedEvent(
        val event: DiagnosticEvent,
        val reportedAt: String,
        override val generation: Long,
    ) : QueueItem

    private data class FlushBarrier(
        override val generation: Long,
        val done: CompletableDeferred<Unit>,
    ) : QueueItem

    private companion object {
        const val SCHEMA_VERSION = 1
        const val QUEUE_CAPACITY = 64
        const val STATUS_REFRESH_EVERY = 16
        const val ORDER_PER_MILLISECOND = 1_000L
        val LEVELS = listOf(DiagnosticSeverity.ERROR, DiagnosticSeverity.WARN, DiagnosticSeverity.INFO, DiagnosticSeverity.DEBUG)
    }
}

private const val WIRE_ORDER_PER_MS = 1_000L

@OptIn(ExperimentalSerializationApi::class)
private val DIAGNOSTIC_JSON =
    Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

@Serializable
private data class WireDiagnosticRecord(
    val schemaVersion: Int,
    @SerialName("event")
    val eventName: String,
    val severity: String,
    val component: String,
    val outcome: String,
    val reasonCode: String? = null,
    val operationId: String? = null,
    val parentOperationId: String? = null,
    val stage: String? = null,
    val attemptId: String? = null,
    val processSessionId: String = "",
    val sequence: Long = 0L,
    val recordOrder: Long,
    val timestamp: String? = null,
    @SerialName("data")
    val data: Map<String, String> = emptyMap(),
)

private fun String.toRecord(filter: DiagnosticFilter): DiagnosticRecord? {
    val wire =
        runCatching { DIAGNOSTIC_JSON.decodeFromString(WireDiagnosticRecord.serializer(), this) }.getOrNull()
    val level = wire?.let { w -> DiagnosticSeverity.entries.firstOrNull { it.name == w.severity } }
    return if (wire != null && level != null && matchesFilter(wire, level, filter)) {
        DiagnosticRecord(
            level = level,
            recordOrder = wire.recordOrder,
            line = this,
            timestamp = wire.timestamp,
            eventName = wire.eventName,
            operationId = wire.operationId,
        )
    } else {
        null
    }
}

private fun matchesFilter(
    wire: WireDiagnosticRecord,
    level: DiagnosticSeverity,
    filter: DiagnosticFilter,
): Boolean =
    level in filter.levels &&
        (filter.component == null || filter.component == wire.component) &&
        (filter.eventName == null || filter.eventName == wire.eventName) &&
        (filter.operationId == null || filter.operationId == wire.operationId) &&
        matchesTimeWindow(wire, filter)

private fun matchesTimeWindow(
    wire: WireDiagnosticRecord,
    filter: DiagnosticFilter,
): Boolean {
    if (filter.sinceEpochMs == null && filter.untilEpochMs == null) return true
    val recordEpochMs =
        wire.timestamp?.let { ts -> runCatching { Instant.parse(ts).toEpochMilliseconds() }.getOrNull() }
            ?: (wire.recordOrder / WIRE_ORDER_PER_MS)
    val afterSince = filter.sinceEpochMs == null || recordEpochMs >= filter.sinceEpochMs
    val beforeUntil = filter.untilEpochMs == null || recordEpochMs <= filter.untilEpochMs
    return afterSince && beforeUntil
}

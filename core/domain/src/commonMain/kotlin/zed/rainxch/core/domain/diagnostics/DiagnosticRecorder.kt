package zed.rainxch.core.domain.diagnostics

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.random.Random
import kotlin.time.Clock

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
    private val processSessionId = Random.nextLong().toULong().toString(16)
    private val queues: Map<DiagnosticSeverity, Channel<QueueItem>> =
        DiagnosticSeverity.entries.associateWith { Channel(capacity = QUEUE_CAPACITY) }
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
                var handled = false
                for (offset in LEVELS.indices) {
                    val level = LEVELS[(nextLevel + offset) % LEVELS.size]
                    val item = queues.getValue(level).tryReceive().getOrNull() ?: continue
                    when (item) {
                        is FlushBarrier -> {
                            item.done.complete(Unit)
                        }

                        is QueuedEvent -> {
                            if (item.generation != generation) continue
                            write(level, item)
                        }
                    }
                    nextLevel = (LEVELS.indexOf(level) + 1) % LEVELS.size
                    handled = true
                    break
                }
                if (!handled) delay(IDLE_DELAY_MS)
            }
        }
    }

    override fun report(event: DiagnosticEvent) {
        val queued = QueuedEvent(event = event, reportedAt = Clock.System.now().toString(), generation = generation)
        if (!queues.getValue(event.severity).trySend(queued).isSuccess) {
            dropped.update { counts -> counts + (event.severity to ((counts[event.severity] ?: 0L) + 1L)) }
        }
    }

    override suspend fun flush() {
        val barriers =
            DiagnosticSeverity.entries.map { level ->
                val done = CompletableDeferred<Unit>()
                queues.getValue(level).send(FlushBarrier(generation = generation, done = done))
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
        val records = readAll(filter).sortedByDescending { it.recordOrder }
        val offset = cursor?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val pageSize = limit.coerceIn(1, DiagnosticManagement.MAX_PAGE_SIZE)
        val page = records.drop(offset).take(pageSize)
        val next = offset + page.size
        return DiagnosticPage(
            records = page,
            nextCursor = if (next < records.size) next.toString() else null,
            hasMore = next < records.size,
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
        sink.clear()
        refreshStatus()
        return true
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
        val records = readAll(effectiveFilter).sortedByDescending { it.recordOrder }
        return DiagnosticExport(
            content = records.joinToString("\n") { it.line },
            scope = scope,
            levelCounts = records.groupingBy { it.level }.eachCount(),
            capacity = capacity.value,
        )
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

    private suspend fun readAll(filter: DiagnosticFilter): List<DiagnosticRecord> {
        val content = sink.read()
        if (content.isBlank()) return emptyList()
        return content
            .lineSequence()
            .mapNotNull { line -> line.toRecord(filter) }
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
        val fields =
            buildList {
                add("\"schemaVersion\":$SCHEMA_VERSION")
                add("\"event\":${event.eventName.jsonString()}")
                add("\"severity\":${level.name.jsonString()}")
                add("\"component\":${event.component.wireName.jsonString()}")
                add("\"outcome\":${event.outcome.jsonString()}")
                event.reasonCode?.let { add("\"reasonCode\":${it.jsonString()}") }
                event.operationId?.let { add("\"operationId\":${it.jsonString()}") }
                event.parentOperationId?.let { add("\"parentOperationId\":${it.jsonString()}") }
                event.stage?.let { add("\"stage\":${it.jsonString()}") }
                event.attemptId?.let { add("\"attemptId\":${it.jsonString()}") }
                add("\"processSessionId\":${processSessionId.jsonString()}")
                add("\"sequence\":$order")
                add("\"recordOrder\":$order")
                add("\"timestamp\":${queued.reportedAt.jsonString()}")
                add("\"data\":${event.data.toJsonObject()}")
            }
        return DiagnosticLogRedactor.redact(fields.joinToString(prefix = "{", postfix = "}", separator = ","))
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
        const val IDLE_DELAY_MS = 1L
        const val STATUS_REFRESH_EVERY = 16
        const val ORDER_PER_MILLISECOND = 1_000L
        val LEVELS = listOf(DiagnosticSeverity.ERROR, DiagnosticSeverity.WARN, DiagnosticSeverity.INFO, DiagnosticSeverity.DEBUG)
    }
}

@Suppress("ReturnCount")
private fun String.toRecord(filter: DiagnosticFilter): DiagnosticRecord? {
    val level =
        SEVERITY
            .find(this)
            ?.groupValues
            ?.get(1)
            ?.let { name -> DiagnosticSeverity.entries.firstOrNull { it.name == name } }
            ?: return null
    if (level !in filter.levels) return null
    val order =
        RECORD_ORDER
            .find(this)
            ?.groupValues
            ?.get(1)
            ?.toLongOrNull() ?: return null
    val eventName = EVENT_NAME.find(this)?.groupValues?.get(1)
    val component = COMPONENT.find(this)?.groupValues?.get(1)
    val operationId = OPERATION_ID.find(this)?.groupValues?.get(1)
    val timestamp = TIMESTAMP.find(this)?.groupValues?.get(1)
    if (filter.component != null && filter.component != component) return null
    if (filter.eventName != null && filter.eventName != eventName) return null
    if (filter.operationId != null && filter.operationId != operationId) return null
    return DiagnosticRecord(
        level = level,
        recordOrder = order,
        line = this,
        timestamp = timestamp,
        eventName = eventName,
        operationId = operationId,
    )
}

private fun Map<String, String>.toJsonObject(): String =
    entries.joinToString(prefix = "{", postfix = "}", separator = ",") { (name, value) -> "${name.jsonString()}:${value.jsonString()}" }

private const val HEX_RADIX = 16
private const val JSON_CONTROL_MAX = 0x20
private const val UNICODE_WIDTH = 4

private fun String.jsonString(): String {
    val escaped =
        buildString(length + 2) {
            append('"')
            for (character in this@jsonString) {
                when (character) {
                    '"' -> {
                        append("\\\"")
                    }

                    '\\' -> {
                        append("\\\\")
                    }

                    '\b' -> {
                        append("\\b")
                    }

                    '\u000C' -> {
                        append("\\f")
                    }

                    '\n' -> {
                        append("\\n")
                    }

                    '\r' -> {
                        append("\\r")
                    }

                    '\t' -> {
                        append("\\t")
                    }

                    else -> {
                        if (character.code < JSON_CONTROL_MAX) {
                            append("\\u")
                            append(character.code.toString(HEX_RADIX).padStart(UNICODE_WIDTH, '0'))
                        } else {
                            append(character)
                        }
                    }
                }
            }
            append('"')
        }
    return escaped
}

private val SEVERITY = Regex("\"severity\":\"(DEBUG|INFO|WARN|ERROR)\"")
private val RECORD_ORDER = Regex("\"recordOrder\":(\\d+)")
private val EVENT_NAME = Regex("\"event\":\"([^\"]+)\"")
private val COMPONENT = Regex("\"component\":\"([^\"]+)\"")
private val OPERATION_ID = Regex("\"operationId\":\"([^\"]+)\"")
private val TIMESTAMP = Regex("\"timestamp\":\"([^\"]+)\"")

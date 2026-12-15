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
import kotlinx.coroutines.launch
import kotlin.random.Random
import kotlin.time.Clock

interface DiagnosticSink {
    suspend fun append(record: String)

    suspend fun read(): String

    suspend fun flush() {}
}

data class DiagnosticExport(
    val records: String,
    val captureLevel: DiagnosticSeverity,
    val droppedEvents: Long,
    val writeFailures: Long,
)

class DiagnosticRecorder(
    private val sink: DiagnosticSink,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val now: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) : DiagnosticReporter,
    DiagnosticCaptureController {
    private val processSessionId = Random.nextLong().toULong().toString(16)
    private val queue = Channel<QueueItem>(capacity = QUEUE_CAPACITY)
    private val capture = MutableStateFlow(Capture(level = DiagnosticSeverity.WARN, expiresAtEpochMs = Long.MAX_VALUE))
    private val _level = MutableStateFlow(DiagnosticSeverity.WARN)
    private val droppedEvents = MutableStateFlow(0L)
    private val writeFailures = MutableStateFlow(0L)
    private var sequence = 0L

    override val level: StateFlow<DiagnosticSeverity> = _level.asStateFlow()

    init {
        scope.launch {
            for (item in queue) {
                when (item) {
                    is QueueItem.Event -> {
                        val record = render(item)
                        try {
                            sink.append(record)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            writeFailures.update { it + 1 }
                        }
                    }

                    is QueueItem.Flush -> {
                        try {
                            sink.flush()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            writeFailures.update { it + 1 }
                        }
                        item.done.complete(Unit)
                    }
                }
            }
        }
    }

    override fun report(event: DiagnosticEvent) {
        if (!event.alwaysRecord && event.severity.rank < activeLevel().rank) return
        val queued = QueueItem.Event(event = event, reportedAt = Clock.System.now().toString())
        if (!queue.trySend(queued).isSuccess) {
            droppedEvents.update { it + 1 }
        }
    }

    override fun setTemporaryLevel(
        level: DiagnosticSeverity,
        durationMs: Long,
    ) {
        require(durationMs > 0) { "durationMs must be positive" }
        val expiresAt = now() + durationMs
        capture.value = Capture(level = level, expiresAtEpochMs = expiresAt)
        _level.value = level
    }

    override suspend fun flush() {
        val done = CompletableDeferred<Unit>()
        queue.send(QueueItem.Flush(done))
        done.await()
    }

    suspend fun buildExport(): DiagnosticExport {
        flush()
        return DiagnosticExport(
            records = sink.read(),
            captureLevel = activeLevel(),
            droppedEvents = droppedEvents.value,
            writeFailures = writeFailures.value,
        )
    }

    fun expireTemporaryLevel() {
        capture.value = Capture(level = DiagnosticSeverity.WARN, expiresAtEpochMs = Long.MAX_VALUE)
        _level.value = DiagnosticSeverity.WARN
    }

    private fun activeLevel(): DiagnosticSeverity {
        val current = capture.value
        return if (current.expiresAtEpochMs != Long.MAX_VALUE && now() >= current.expiresAtEpochMs) {
            expireTemporaryLevel()
            DiagnosticSeverity.WARN
        } else {
            current.level
        }
    }

    private fun render(queued: QueueItem.Event): String {
        val event = queued.event
        val fields =
            buildList {
                add("\"schemaVersion\":$SCHEMA_VERSION")
                add("\"event\":${event.eventName.jsonString()}")
                add("\"severity\":${event.severity.name.jsonString()}")
                add("\"component\":${event.component.wireName.jsonString()}")
                add("\"outcome\":${event.outcome.jsonString()}")
                event.reasonCode?.let { add("\"reasonCode\":${it.jsonString()}") }
                event.operationId?.let { add("\"operationId\":${it.jsonString()}") }
                event.parentOperationId?.let { add("\"parentOperationId\":${it.jsonString()}") }
                event.stage?.let { add("\"stage\":${it.jsonString()}") }
                event.attemptId?.let { add("\"attemptId\":${it.jsonString()}") }
                add("\"processSessionId\":${processSessionId.jsonString()}")
                add("\"sequence\":$sequence")
                add("\"timestamp\":${queued.reportedAt.jsonString()}")
                add("\"data\":${event.data.toJsonObject()}")
            }
        sequence += 1
        return DiagnosticLogRedactor.redact(fields.joinToString(prefix = "{", postfix = "}", separator = ","))
    }

    private data class Capture(
        val level: DiagnosticSeverity,
        val expiresAtEpochMs: Long,
    )

    private sealed interface QueueItem {
        data class Event(
            val event: DiagnosticEvent,
            val reportedAt: String,
        ) : QueueItem

        data class Flush(
            val done: CompletableDeferred<Unit>,
        ) : QueueItem
    }

    private companion object {
        const val SCHEMA_VERSION = 1
        const val QUEUE_CAPACITY = 256
    }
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

# Diagnostic event and four-level recording contract

This document describes the diagnostics implementation in the V1.2 app. Diagnostic events are reported through `DiagnosticReporter`, retained in one severity-aware bounded history by `DiagnosticRecorder`, and read through `DiagnosticManagement` by the Tweaks diagnostics screen.

## Ownership and reporting

The application owns one independent logging module. DB, Main, UI, scheduling, and other features are event producers, not log managers. Their only integration is the reporting interface; they do not depend on storage, settings, export, or logging UI. The logging module owns buffering, redaction, recording, retention, querying, and export. It must work before Room, the scheduler, and the network are ready. Android and Desktop supply platform storage adapters without creating separate recording policies.

```text
Module that observes a fact
  -> report(typedEvent) through the shared DiagnosticReporter
  -> per-severity bounded queue
  -> redact and write one JSONL record to log.txt
  -> in-app diagnostics screen queries one retained history
  -> user exports or shares the redacted records, on Android with the app log and the latest crash report; nothing is uploaded automatically
```

- Record at the semantic boundary that can confirm the fact: decision, transaction completion, state publication, or lifecycle transition. Each layer reports its own fact, not another copy of the same failure.
- The application composition root supplies `DiagnosticReporter`. Modules do not choose a file, format an unstructured message, send telemetry, or surface a UI alert through `report`.
- Aggregate ordinary high-frequency events. Do not report every recomposition, scroll frame, byte, poll, or database access. For live work, expose its current wait reason and elapsed time in a diagnostic snapshot rather than polling into the log.
- `report(event)` is non-blocking: a full queue counts a dropped event for that severity instead of waiting. `flush()` waits until every event already accepted by the recorder has reached its sink and is used by workers and tests that must drain the queue before returning.

## Four-level recording policy

| Severity, low to high | Meaning | Examples |
|---|---|---|
| `DEBUG` | Implementation detail for targeted investigation | Candidate ordering, an individual cache lookup |
| `INFO` | Expected lifecycle transitions and normal outcomes | Update decision, DB commit, UI publication, normal retry or cancellation |
| `WARN` | Actionable anomaly or degraded behavior; the operation may still continue or recover | Upstream throttling, FGS unavailable with best-effort download, unexpected quota refusal |
| `ERROR` | An operation failed or an invariant was violated and needs investigation | Unrecoverable DB failure, terminal download failure, invalid state transition |

- **All four severities are recorded in every build.** There is no default `WARN` threshold, no temporary `INFO`/`DEBUG` capture window, and no caller-side promotion to force a record into release logs.
- Each severity has its own bounded queue (`Channel`, capacity 64) and its own dropped/write-failure counters. A burst of `DEBUG`/`INFO` events cannot block the `WARN`/`ERROR` queue. The single worker drains the four queues in rotation.
- The queue budgets are independent; the disk budget is shared. `DiagnosticCapacity` defaults to **4 MiB** and can be configured in whole MiB with a minimum of 4 MiB. `setRetentionCapacity` updates the live budget before it is persisted by the Tweaks setting.
- When the shared file is over budget, `DiagnosticLogRing.trimBySeverity` evicts the **lowest severity first** (`DEBUG` → `INFO` → `WARN` → `ERROR`), oldest first within one severity, until the file is back at the 75% target. Higher-severity evidence is protected from lower-severity noise even when every severity shares one file.
- `visibleLevels` is a **viewer filter only**. It never controls what is recorded. Its default is `WARN + ERROR`, so the default screen is quiet while `DEBUG` and `INFO` are still retained for later inspection.
- Overflow is distinct from intentional filtering. `DiagnosticManagement.status` reports `usedBytes`, per-level `droppedEvents` and `writeFailures`, the live capacity, and the history generation.
- Redaction and resource budgets apply to every level. A write failure is counted and never recursively reported into the same sink.

## Event schema and correlation

| Field | Contract |
|---|---|
| `schemaVersion`, `event` | Versioned envelope and stable event name. Do not silently change an existing field's meaning. |
| `severity` | `DEBUG`, `INFO`, `WARN`, or `ERROR`, assigned by the event definition. |
| `component`, `outcome`, `reasonCode` | Owning module, typed outcome, and stable reason code. Raw exception text is not a reason code. |
| `operationId` | Created at the initiating boundary and propagated across layers. A shared execution has one execution ID; joined callers reference it. |
| `parentOperationId`, `stage`, `attemptId` | Use when applicable for causally related operations, execution stages, and individual attempts or network hops. |
| `processSessionId`, `sequence`, `recordOrder`, `timestamp` | Sequence and record order are assigned by the recorder within a process session. Use monotonic time for durations, never subtraction across processes. |
| `data` | Per-event allowlisted typed fields, such as flags, counts, evidence categories, and controlled error codes. |

A durable workflow may use an existing opaque ID, such as `downloadId`, to correlate restart and recovery. If the cause or source operation is unknown, say so; time proximity is not correlation. Do not add diagnostic fields to business DTOs or the Room schema simply to carry an ID. Reject or sanitize fields before buffering or persisting them. Do not record credentials, cookies, account identifiers, full URLs, local paths, request or response bodies, SQL or bind values, full business objects, or unsanitized exception text. Viewing and export use the same redacted records. The app log and crash reports in the Android share bundle are free text: they are redacted for credentials only and can hold repository names and searches, so the user confirms a warning before every share.

`DiagnosticEvent.alwaysRecord` remains as a source-compatible event property but no longer affects retention: all events are recorded at their declared severity.

## Retention, query and export

- Android writes the shared file under `filesDir/diagnostics/v2/log.txt`; Desktop writes it under the app-data directory at `diagnostics/v2/log.txt`. The sink appends one record at a time, enforces the live capacity, and never creates a second history. Separate from this history, Android appends the plain app log to `filesDir/diagnostics/app.log` (2 MB, trimmed to 1 MB) and `CrashLogs` keeps the last crash reports in `filesDir/crashes`.
- `DiagnosticManagement.query(filter, cursor, limit)` pages newest-first. The cursor is the `recordOrder` of the last record on the page, so records that arrive in between do not shift the next page. Filters support severity set, component, event name, and exact operation ID; time-range fields are reserved in the filter model. The UI uses the same history and shows at most 50 records per page.
- `DiagnosticManagement.prepareExport(scope, filter)` supports `CURRENT_RESULTS` (the current view filter) and `ALL_RETAINED` (every retained level). Export content includes the retained JSONL records; the app adds capacity, level counts, dropped-event and write-failure totals plus app/platform details in the share bundle, which `DiagnosticSessionController` builds for export-all. On Android it also holds the app log and the latest crash report. Exports are explicit user actions and are never uploaded automatically.
- `clearHistory()` clears the shared file plus legacy lane/unified files (`debug/info/warn/error.jsonl`, `events.jsonl`) and starts a new history generation. The clear action on the screen also removes the Android app log and crash reports (`DiagnosticSessionController.clearSessionLogs()`). Existing legacy files are never read or merged into the new viewer or export.
- `DiagnosticsViewModel` backs the Tweaks diagnostics screen: capacity input, show-level chips, recent-record paging, clear confirmation, and export-current/export-all behind the share warning. Its state is driven by `DiagnosticManagement.status` and the persisted `TweaksRepository` settings (`getDiagnosticVisibleLevels` / `getDiagnosticCapacityMiB`).
- Android restores the persisted capacity into `DiagnosticManagement` during app startup. The recorder's default capacity is 4 MiB before that read completes.

## Instrumentation in the update stack

The source PR numbers identify the original scope; verify exact call sites against the corresponding PR before changing them.

| Source | When to report | Required facts |
|---|---|---|
| DB #1287 | `db.writeOutcome` after the transaction returns; `db.migrationOutcome` if the touched scope includes migration | Committed, no write/CAS miss, rolled back, or failed. Include the operation category, affected-row count when available, and relevant typed state transition. Never report a statement inside a transaction as a committed write. |
| Main #1288 | `update.decision` at the check or install-settlement decision; `update.applyOutcome` when applying that decision finishes | Update available, no update, or insufficient evidence; evidence category and comparison result; applied, not applied, superseded, or failed. A successful decision is not evidence of a successful write. |
| UI #1295 | `ui.updateIndicator` on observable state publication or transition, not during each composition | Visible, hidden, or unknown; reference the source operation or state revision when available. Publication is not proof of a rendered frame. |

## Verification

- Verify that `DEBUG`, `INFO`, `WARN`, and `ERROR` are all persisted, that changing `visibleLevels` only changes query results, and that the default UI shows `WARN`/`ERROR` while the full history remains available.
- Verify per-severity queue isolation and drop accounting, `flush()` draining every queue, the 4 MiB minimum/default capacity, severity-first eviction at 75%, write-failure accounting, and single-file storage.
- Verify query filters (severity/component/event name/operation ID), cursor paging, clear history/generation behavior, export scopes, and redaction on the path to disk and export.
- Verify the sink deletes legacy lane files on clear and never reads legacy history. Verify Android startup restores the persisted capacity.
- With a full history, trace an update through the update decision, DB commit, and UI publication using correlation IDs rather than timestamp proximity. Assert that no layer claims an outcome it did not observe. Ship required events alongside each behavior change.
- Compare startup, scrolling, and active download load with and without diagnostic instrumentation.

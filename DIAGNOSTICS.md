# Diagnostic event contract

This is the repository contract for diagnostic instrumentation, reporting, local recording, and export on Android and Desktop. The shared reporter and the existing DB, Main, and UI instrumentation described here are requirements for follow-up work, not a claim that they already ship.

## Ownership and reporting

The application owns one independent logging module. DB, Main, UI, scheduling, and other features are event producers, not log managers. Their only integration is the reporting interface; they do not depend on storage, settings, export, or logging UI. The logging module owns filtering, redaction, buffering, recording, retention, querying, and export. It must work before Room, the scheduler, and the network are ready. Android and Desktop can supply platform storage adapters without creating separate recording policies.

The in-app log viewer and settings are clients of this module: they query the same redacted history and change the total retention capacity through its management interface. Four severity filters only change what the viewer shows; they do not change what gets recorded. The viewer does not read legacy files directly, receive raw events, or maintain a second history.

```text
Module that observes a fact
  -> report(typedEvent) through the shared DiagnosticReporter
  -> validate and redact; offer to the severity's bounded queue without blocking
  -> one background writer appends to one capacity-bounded JSONL file
  -> user views or explicitly exports diagnostics; no automatic upload
```

- Record at the semantic boundary that can confirm the fact: decision, transaction completion, state publication, or lifecycle transition. Each layer reports its own fact, not another copy of the same failure. Pure decision functions return the outcome and evidence category; their callers report it.
- The application composition root supplies the reporter. Reuse an existing output adapter if it meets this contract. Modules do not choose a file, format an unstructured message, send telemetry, or surface a UI alert through `report`. Use a bounded startup buffer before the writer is ready; reporting must not depend on Room, network, or scheduler readiness.
- Aggregate ordinary high-frequency events. Do not report every recomposition, scroll frame, byte, poll, or database access. For live work, expose its current wait reason and elapsed time in a diagnostic snapshot rather than polling into the log.

## Severity and recording policy

| Severity, low to high | Meaning | Examples |
|---|---|---|
| `DEBUG` | Implementation detail for targeted investigation | Candidate ordering, an individual cache lookup |
| `INFO` | Expected lifecycle transitions and normal outcomes | Update decision, DB commit, UI publication, normal retry or cancellation |
| `WARN` | Actionable anomaly or degraded behavior; the operation may still continue or recover | Upstream throttling, FGS unavailable with best-effort download, unexpected quota refusal |
| `ERROR` | An operation failed or an invariant was violated and needs investigation | Unrecoverable DB failure, terminal download failure, invalid state transition |

- The event catalog defines each event's severity, or a severity mapping by outcome when the same event has several outcomes. Callers do not bypass it or promote routine events just to get them into a release log.
- All four severities are accepted for recording. Each severity has its own bounded queue, but all four share one retention budget and one append-only `log.txt`; eviction removes lower-severity records before higher-severity records. The viewer defaults to showing `WARN` and `ERROR`; its four visibility toggles never change recording.
- The shared retention capacity is a hard byte bound, default 4 MiB, minimum 4 MiB. The viewer can enter any higher integer MiB value; there are no fixed tiers. When the file exceeds the bound, eviction removes the oldest record of the lowest severity first, then moves upward; within one severity it removes the oldest record. Time-based cleanup is off by default.
- Filter before buffering and writing; display filtering is not a recording filter and is not an overload drop. Redaction and per-queue resource budgets apply at every level.
- A warning or error must be useful without a preceding `INFO` trace: include the operation ID, stage, reason and relevant bounded, redacted state known at the time. Hidden levels remain recorded and available to an explicit full export.

## Event schema and correlation

| Field | Contract |
|---|---|
| `schemaVersion`, `event` | Versioned envelope and stable event name. Do not silently change an existing field's meaning. |
| `severity` | `DEBUG`, `INFO`, `WARN`, or `ERROR`, assigned by the event definition and used by the recording policy. |
| `component`, `outcome`, `reasonCode` | Owning module, typed outcome, and stable reason code. Raw exception text is not a reason code. |
| `operationId` | Created at the initiating boundary and propagated across layers. A shared execution has one execution ID; joined callers reference it. |
| `parentOperationId`, `stage`, `attemptId` | Use when applicable for causally related operations, execution stages, and individual attempts or network hops. |
| `processSessionId`, `sequence`, `timestamp`, `durationMs` | Sequence is assigned by the recorder within a process session. Use monotonic time for durations, never subtraction across processes. |
| `recordOrder` | Persisted append order assigned by the single writer. It orders query results in the shared `log.txt` across restarts; it does not replace `sequence` and does not imply business causality. |
| `data` | Per-event allowlisted typed fields, such as flags, counts, evidence categories, and controlled error codes. |

A durable workflow may use an existing opaque ID, such as `downloadId`, to correlate restart and recovery. If the cause or source operation is unknown, say so; time proximity is not correlation. Do not add diagnostic fields to business DTOs or the Room schema simply to carry an ID. Reject or sanitize fields before buffering or persisting them. Do not record credentials, cookies, account identifiers, full URLs, local paths, request or response bodies, SQL or bind values, full business objects, or unsanitized exception text. Viewing and export use the same redacted records.

## Replacement of built-in logging

Inventory existing producers, writers, viewers, and exports before changing behavior. Migrate producers through the shared reporter; a temporary compatibility adapter may translate legacy events only if it preserves the same filtering and redaction path. For each migrated producer, disable its legacy persistent writer when switching it over. Do not merge unverified legacy history into the new viewer or export. At completion, the app owns one diagnostic history and one recording policy, and superseded writers/settings/viewers are removed. Platform debug output is not a second user-facing history.

Verify a migrated event is recorded at most once and is available to both viewer and explicit export. Updating a display filter must not alter recording; a hidden level remains available to the all-retained export.

## Local recording and export

- Use app-private storage separate from browsing cache and downloads. Keep one append-only `log.txt` for all four levels and one shared byte budget; each level still has its own bounded queue. The total is a hard byte bound, default and minimum 4 MiB; time-based cleanup is off by default. Write asynchronously in batches. The writer, each queue, and the startup buffer all have finite budgets owned by the diagnostic implementation, not by individual callers.
- Under pressure, evict the lowest severity first and only then move upward; within one severity, evict the oldest record. Count rejections, write failures, damage, eviction, and normal rotation separately by level. A write failure must not recursively report into the same sink.
- Logging must not block the UI or download path, extend a database transaction, or change a business outcome. A process stop can lose events that were not yet flushed. Rotation, losses, or a missing terminal event are limits on the evidence, not proof that nothing happened.
- Show redacted records and allow filtering by severity, component, event name, time, and exact operation ID. The four visibility toggles only hide records; hidden levels remain recorded. Export either the current filtered result or all retained records including hidden levels, with build/schema versions, capacity range, coverage, and known losses. Do not upload by default.
- Clearing history removes the shared `log.txt` and any legacy level files. It is not restricted by the viewer's display or operation filters. A clear does not write a diagnostic event; queued records from the prior generation must not reappear.

## Instrumentation in the update stack

The source PR numbers identify the original scope, not the delivery status of diagnostic follow-ups. Confirm the exact call sites against the corresponding PR before implementation.

| Source | When to report | Required facts |
|---|---|---|
| DB #1287 | `db.writeOutcome` after the transaction returns; `db.migrationOutcome` if the touched scope includes migration | Committed, no write/CAS miss, rolled back, or failed. Include the operation category, affected-row count when available, and relevant typed state transition. Never report a statement inside a transaction as a committed write. |
| Main #1288 | `update.decision` at the check or install-settlement decision; `update.applyOutcome` when applying that decision finishes | Update available, no update, or insufficient evidence; evidence category and comparison result; applied, not applied, superseded, or failed. A successful decision is not evidence of a successful write. |
| UI #1295 | `ui.updateIndicator` on observable state publication or transition, not during each composition | Visible, hidden, or unknown; reference the source operation or state revision when available. Publication is not proof of a rendered frame. If a reopened page reads an existing snapshot with no traceable operation, mark the source as `persistedSnapshot` and report the original operation as unknown. |

## Verification

- Verify that all four severities are recorded, the viewer defaults to showing `WARN` and `ERROR`, and hidden `INFO` remains available to an explicit all-retained export. Check that the shared `log.txt` stays under one total budget, that display filtering, severity-ordered eviction, and buffer loss are distinct.
- With a release build and hidden `INFO` recording, trace installation of an unchanged rolling-tag build through Main's no-update decision, the DB commit clearing the flag, and the UI publishing the hidden indicator. Use correlation IDs or explicit snapshot provenance, not timestamp proximity.
- Also exercise changed digest, rollback or CAS miss, stale results arriving late, and reopening from an untraceable snapshot. Assert that no layer claims an outcome it did not observe. Use an in-memory reporter for event, correlation, and commit-order tests.
- Independently verify actual release recording, rotation, overload loss accounting, write failure, restart, redaction, and explicit export. Compare startup, scrolling, and active download under the same load with and without diagnostic instrumentation. Ship required events alongside each behavior change rather than deferring them to a cleanup PR.

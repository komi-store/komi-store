# Scheduling: named operations, mechanical gates and network admission

The scheduler is a seam, not a queue every caller must use. Named operations own the work they
describe; `NetworkGateway` owns network admission. This page is the working contract for code that
touches either. The extended multi-phase design notes live in `komi-state/scheduling-*.md`.

Status: `SCHED-GK-PR1` (v2) is wired to Library Check all / Refresh (`AppsViewModel`),
`InstalledAppsRepositoryImpl`, `PackageEventReceiver` and `UpdateCheckWorker`. `SCHED-G PR2`
(smart mirror sticky routing, desktop network-interface/proxy fingerprinting and global narrow-pipe
byte-rate throttling), `SCHED-B0`/`SCHED-B` downloads, `SCHED-SCENE` viewport diff deregistration
and `SCHED-M`/`SCHED-C` browsing migrations are not delivered yet; do not treat this page as
evidence that `SCHED-G` is complete.

## When a named operation is required

- **Pain point / tension**: Duplicate per-app checks, background workers and Library refreshes
  previously raced on the same package key or created ad-hoc `chunked` batches and view-local
  mutexes, burning anonymous GitHub quota and cancelling shared work when a screen closed.
- **Design intent & trade-off direction (invariant)**: Use a named operation whenever work can be
  shared across callers, consumes a shared network budget, or must outlive one caller's screen.
  Do not build a generic lambda queue or replace platform owners (Coil, Room single writer,
  WorkManager wakeups, system install serializer).
- **Concrete mechanical design**:
  - `UpdateTasks.checkWindow(packageName, demand, userInitiated)` owns key
    `update-window:{packageName}` with same-key `JoinExisting`.
  - `UpdateTasks.checkAll(demand, userInitiated)` fans out over enabled tracked apps, interleaves
    by `sourceHost`, joins per-package keys and returns `UpdateSummary`.
  - `cancelWindow(packageName)`, `cancelAll()` and `resetSoftState()` are public idempotent commands.
  - `checkForUpdatesWithReleases` and `recordRefreshedRelease` stay unmanaged on purpose.

## Three narrow mechanical gates

- **Pain point / tension**: Passing raw HTTP status codes, ad-hoc booleans or free-form strings
  between adapters, the gateway and UI caused silent retries on terminal 404s, blind fallback loops
  and hidden failures flattened into empty lists.
- **Design intent & trade-off direction (invariant)**: Keep cross-layer communication finite and
  compiler-checked (`when`-exhaustive) so the gateway never guesses business semantics from raw HTTP
  codes and the UI never guesses failure categories from `Throwable.message`.
- **Concrete mechanical design**:
  1. **Narrow Gate 1 (Adapter -> ChannelGate, `AdapterSignal`)**: `Ok`, `SoftGlitch`, `HardFail`,
     `RateLimited`, `TargetTerminal`, `ZombieChanged`.
     - 404 three-way classification: signed-in Backend 404 -> `SoftGlitch("hopMissFallbackable")`
       and switch to GitHub; anonymous Backend 404 or authoritative GitHub/Forgejo 404 ->
       `TargetTerminal(TargetNotFound)` (zero channel penalty, no fallback to GitHub); fake 200
       HTML hijack on `api.github.com` -> `HardFail`.
  2. **Narrow Gate 2 (`NetworkGateway` -> Coordinator, strict priority 1 to 5)**:
     `Grant(lease)` / `FailFast(code)` > `SwitchHop(code, retryAfterMs?)` >
     `DeferUntil(monotonicAtMs)` > `WaitSignal(bucketId)`.
  3. **Narrow Gate 3 (Callers <-> `TaskHandle`)**:
     - Inputs: `TaskDemand` (`ForegroundNeeded(2)` > `NormalProgress(1)` > `SpareCapacityOnly(0)`)
       and `userInitiated: Boolean` (single-shot ice-break right for explicit user taps only).
     - Outputs: `TaskStage` (`Queued(waitReason)`, `Running(completedCount, totalCount)`,
       `Stopping`, `Terminal`) and the fixed 8-code `FailureCode` enum (`AuthRequired`,
       `CooldownActive`, `TargetNotFound`, `AssetExpired`, `NetworkUnreachable`, `ResourceStuck`,
       `InsufficientStorage`, `Unexpected`).

## Pools, auth freeze fence, dual-source cooldown and clocks

- **Pain point / tension**: Sharing one global cap lets stuck metadata requests lock users out of
  OAuth sign-in; reading only `RateLimitRepository` left backend 429s invisible to the gateway; wall
  clocks drift or jump across desktop suspend; anonymous direct GitHub hits exhaust the 60/hr IP
  budget quickly.
- **Design intent & trade-off direction (invariant)**: Physically isolate `AuthControl` from
  business `DataPool`; freeze only new non-bulk GitHub API traffic during login; aggregate existing
  cooldown owners through one read-only view (never create a second persistent cooldown ledger);
  isolate cooldowns and request windows by credential generation; always base internal timers on a
  sleep-aware monotonic clock and clamp upstream 429 durations.
- **Concrete mechanical design & initial thresholds**:
  - `ControlPool` (`NetworkTrafficClass.AuthControl`): independent cap (`controlPoolMaxConcurrent = 2`),
    never blocked by `DataPool` saturation, business zombies or `AuthFreezeLease`.
  - `DataPool` (`Metadata`, `BulkTransfer`): 5 buckets (`global = 6`, `host = 3`,
    `credentialGroup = 4`, `trafficClass = 4`, `source = 4`), all-or-nothing reservation with 100%
    rollback (`rolledBack = true`) if the credential-group request window (`60 / 60s`) is full.
  - `AuthFreezeLease(GitHubApi)`: pauses new non-`AuthControl`, non-`BulkTransfer` admissions to
    `api.github.com` with `WaitSignal("fence:authFreeze")`; default timeout `60s` auto-releases
    after reporting `WARN` `AuthFreezeTimeoutReleased`.
  - Anonymous direct `api.github.com` (`github-core:anon`): allows `NetworkSource.UpdateCheck` only;
    all other sources return `FailFast(AuthRequired)`.
  - `CredentialGenerationTracker`: emits `github-core:anon` / `github-core:auth#<gen>` and
    `forgejo:<host>:anon` / `forgejo:<host>:auth#<gen>` without storing or logging raw tokens in
    events.
  - `EgressCooldownSource` (`DefaultEgressCooldownSource`): read-only aggregate over
    `RateLimitRepository` and `BackendRateLimitTracker`, bound to credential generation and
    projected onto `MonotonicClock`.
  - `RateLimitDurationResolver`: pure Kotlin RFC-1123 HTTP `Date` parser with strict priority
    `Retry-After` > `X-RateLimit-Reset - Date` > `X-RateLimit-Reset - localWallClock`, always
    clamped into `[60s, 65m]` (GitHub) or `[60s, 15m]` (Backend/other). Any clamp reports `WARN`
    `RateLimitClamped`. Short remaining cooldown (`<= 10s`) on the last hop maps to `DeferUntil`;
    longer cooldown maps to `FailFast(CooldownActive)`.
  - `MonotonicClock`: Android uses `SystemClock.elapsedRealtime()`; Desktop (`DesktopMonotonicClock`)
    compensates positive wall-clock jumps where `wallDelta - nanoDelta > 5_000ms` (sleep/wake),
    increments `networkGeneration` and reports `WARN` `SleepWakeCompensation` while keeping backward
    wall-clock jumps strictly monotonic.
  - Whole-document config swap (`updateConfig`): validates all bounds atomically under mutex;
    invalid configs are rejected as a whole, retain the previous config and report `WARN`
    `ConfigRejected`.

## Zero-weighted three-state channel gate and connectivity exoneration

- **Pain point / tension**: Weighted scoring tables with hysteresis constants are brittle across
  unstable networks, while conflating transient misses with hard failures wrongly bans healthy
  backends and local offline drops falsely poison every channel.
- **Design intent & trade-off direction (invariant)**: Maintain an independent, pure in-memory
  three-state gate per host (never persisted across process restarts, never cross-contaminating
  other hosts). Separate single-channel failure from local offline status via a single-flight
  connectivity judge that can exonerate innocent channels.
- **Concrete mechanical design & initial thresholds**:
  - Cold start / new process instance always starts in `Cautious(target = 1, prefetch disabled)`.
  - `SoftGlitch` moves `Normal -> Cautious` and never increments `hardFailures`; `TargetTerminal`
    applies zero penalty. Translating the descriptions in a list (`BatchScan`, `NormalProgress`)
    reports every error as `SoftGlitch`, so it can't suspend the service for a README that the
    user wants translated.
  - `HardFail` trips to the ban pool (`Suspended`) at `3` consecutive failures (or immediately on
    the first failure during post-probe confirmation).
  - Ban pool cooldown tiers by `probeFailures`: `0 -> 15s`, `1 -> 60s`, `>= 2 -> 180s`, with a
    `20m` max expiry back to `Cautious`. Deterministic selection order:
    `(probeFailures asc, lastTriedAtMs asc, host asc)`.
  - Piggyback probing: zero idle background timers; on real traffic `Ok`/retry on another host, at
    most one global single-flight async probe (`2.5s` timeout) runs for the top eligible banned
    host. Probe success enters `Cautious` without clearing `probeFailures`; `2` consecutive real
    business `Ok`s upgrade to `Normal` and reset `probeFailures = 0`.
  - Connectivity judge: `3` connectivity `HardFail`s within `10s` trigger a single-flight check
    (`30s` cooldown). `Offline` exonerates non-429 channels in that window and suspends the master
    gate (`FailFast(NetworkUnreachable)`) until network generation changes or a user-initiated
    ice-break. `Online` keeps channel counts intact.

## Single-entry pump, unidirectional routes, checkAll rules and self-healing fuses

- **Pain point / tension**: Fixed 250ms retry polling, static `chunked(4)` batches,
  `CoroutineStart.LAZY` cancellation races, uncancelled stop supervisors, premature cooldown
  timestamps and silent stuck leases caused head-of-line stalls and masked scheduler bugs.
- **Design intent & trade-off direction (invariant)**: Drive retries from gateway signals and
  monotonic alarms through one sequential `pump`; advance `hopIndex` strictly forward; release
  network permits before local hash/DB work; preserve `BackgroundRequest()` on non-foreground runs;
  report at least `WARN` (or `ERROR` for leaks) on every self-healing fallback before recovering.
- **Concrete mechanical design & initial thresholds**:
  - `UpdateTasksImpl` owns a single-entry sequential `pump` ordered by
    `ForegroundNeeded > NormalProgress > SpareCapacityOnly`, skipping blocked or deferred candidates
    so other channels keep moving. Deferred wakes use `DeferUntil + jitter(0..50ms)`.
  - Unidirectional route plan: `GatewayWindowFetcher.fetchHop` runs one admitted hop, releases the
    network `Lease` in `finally` before reporting Narrow Gate 1 signals or returning to local
    `UpdateGateway` hashing / `UpdateStore` commits. `hopIndex` strictly increases.
  - `BackgroundRequest` propagation: `InstalledAppsRepositoryImpl.checkForUpdatesResult` inspects
    `currentCoroutineContext()[BackgroundRequest]` (selecting `NormalProgress` vs
    `ForegroundNeeded`); `PackageEventReceiver` launches backstop checks with `BackgroundRequest()`;
    `UpdateTasksImpl` wraps non-`ForegroundNeeded` executions in `withContext(BackgroundRequest())`.
  - `checkAll` 4 rules:
    1. Never stack a 2nd round; subsequent callers Join and escalate demand.
    2. Manual anti-double-click cooldown (`4s`) and automatic failure backoff (`3m`) start strictly
       after `Terminal`; UI `lastCheckedTimestamp` never advances on an all-failed run.
    3. Cancelling `checkAll` immediately calls `detachWait()` on active child handles and settles
       `Cancelled` without waiting for shared single-package operations.
    4. Mid-flight Joins re-query `enabledPackages()` and enqueue only the newly added delta,
       interleaved across `sourceHost` into the bounded active window (`inFlightCap = 6`).
  - `UpdateCheckWorker` awaits `UpdateTasks.checkAll(TaskDemand.NormalProgress, userInitiated = false)`
    and returns `Result.retry()` only when zero packages succeeded and all failures were
    `FailureCode.NetworkUnreachable` (within `runAttemptCount < 3`).
  - Stop supervision: queued cancels run `0` times; running cancels cancel the attempt job and
    cancel the stop supervisor immediately upon exit. If stop confirmation exceeds
    `stopConfirmTimeoutMs` (`5s`), report `WARN` `StopTimedOut` and stay `TaskStage.Stopping`.
    A pending same-key replacement waits without holding a slot (bounded by
    `pendingReplacementTimeoutMs`, `8s`), then reports `WARN` `ZombieResourceStuck` and fails with
    `FailureCode.ResourceStuck`.
  - Lease ownership and recovery: callers hold leases through lexical-scope `withLease`; the
    gateway's own scope runs a `5s` zombie monitor for leases still held after the callback, and
    Coil cross-scope streaming leases request the same gateway-scope monitor
    (`scheduleLeaseZombieMonitor`) instead of running a caller-side timer. Request-Job completion
    reclaims a leaked lease once and reports `ERROR` `LeaseLeakRecovered`.
  - `CheckAllRunner` zero-slot park: when no source can admit and no package is active, park
    waiting for gateway availability or a refresh join without holding a coroutine or queue slot;
    wake on availability signals or network-generation change, then enqueue only the refresh delta.
    A run the user started gives up after `3s` and fails the blocked apps, so a refresh without a
    connection ends. While every pending app waits for a sign-in, only the end of the sign-in wakes it.
  - Three self-healing fuses (all report `SchedulingFallbackEvent` at `WARN` or `ERROR` first):
    1. `Lease` bound to caller `Job.invokeOnCompletion` -> `ERROR` `LeaseLeakRecovered`.
    2. `checkAll` zero-progress watchdog (`45s`) -> `WARN` `ZeroProgressWatchdog`.
    3. User `userInitiated = true` single-shot ice-break and `resetSoftState()` -> `WARN`
       `SoftStateReset`.

## Diagnostics

`network.admission`, `update.taskOutcome`, `update.taskStop` and `scheduling.fallback` are defined
in `core/domain/.../scheduling/`. All carry `parentOperationId` for `checkAll -> window ->
network.admission` correlation, use `DiagnosticComponent.UPDATE`, and never include URLs, tokens or
response bodies. `SchedulingFallbackEvent` enforces `severity >= WARN` so release builds always
retain fallback evidence under the default `WARN` recording threshold.

## Not migrated yet

- `checkForUpdatesWithReleases`, `recordRefreshedRelease` (intentionally unmanaged),
  `AutoUpdateWorker`, `resolveTrackedRelease`, `previewMatchingAssets`, download execution
  (`SCHED-B0`/`SCHED-B`), browsing/search/starred metadata (`SCHED-M`), browsing cache (`SCHED-C`),
  and viewport diff deregistration (`SCHED-SCENE`).
- `SCHED-G PR2` items remain undelivered: multi-mirror `smart` sticky routing with 15 to 20 minute
  lazy re-evaluation, desktop network-interface/proxy fingerprinting and global narrow-pipe
  byte-rate concurrency throttling.

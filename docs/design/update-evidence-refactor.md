# Update evidence and local DB refactor

Status: design anchor. The schema, compatibility planner and database startup gate exist in
`core/data`; update, UI and JS work is still design only.

Reference baseline: `test/translation-db25` at `9b883ca53`, local database version **25**.

DB25 is a **behaviour reference and local test-device data source**, not the merge ancestry of the
final refactor. The final review branch is cut from `main` (DB 21), ports the behaviour and tests
listed below, and ships one final schema. The intermediate DB22-25 stack is not submitted as a
separate review series.

Submission rule: only the final refactor is committed for review. A reviewer must never be asked to
approve DB22, DB23, DB24, DB25 and then the refactor that replaces them.

## Why this document exists

The update path and `installed_apps` schema moved a long way from DB 21 to DB 25:

- pending-install proof and expiry;
- install provenance (`boundAt`);
- external-install detection;
- revision compare-and-set for concurrent checks;
- per-app in-release asset rebuild detection;
- same-tag, same-release and filename-based rebuild rules.

`main` is still DB 21 and does not contain most of these rules. Rebuilding the refactor on main, or
resolving the DB25 stack with "take ours", loses the reasoning and makes later merge conflicts
unjudgeable. This document is the source of truth for what must survive a merge.

## Schema history

| Version | Column | Default / migration | Why it exists |
|---|---|---|---|
| 21 | `installedReleasePublishedAt` | `TEXT DEFAULT NULL` | The installed build's own release time, needed when the stored release leaves the window. |
| 21 | `pendingInstallReleasePublishedAt` | `TEXT DEFAULT NULL` | Preserve the parked release time until the park is settled. |
| 22 | `pendingInstallStartedAt` | `INTEGER DEFAULT NULL` | The 24h expiry starts only when the APK is handed to the installer. A deferred park must not expire. |
| 22 | `pendingInstallVersionCode` | `INTEGER DEFAULT NULL` | Prove a same-version park landed from its version code, without re-downloading. |
| 23 | `boundAt` | `INTEGER DEFAULT NULL` | When the store last asserted the installed identity. A later system install proves a foreign install invalidated that binding. NULL = legacy row, keep its binding. |
| 24 | `updateStateRevision` | `INTEGER NOT NULL DEFAULT 0` | Unreleased test-build line only: a first, in-row attempt at fencing update writes. DB26 moves the revision into `update_fences`. |
| 25 | `detectAssetRebuildsInRelease` | `INTEGER NOT NULL DEFAULT 1` | Per-app switch. Off keeps tag + publish-time only; no digest, asset-id, or filename rebuild signals. Existing rows stay on the previous behaviour. |
| 26 | `update_fences` table | `packageName TEXT PRIMARY KEY, revision INTEGER NOT NULL` | The write fence. It lives in its own table so a full-row save cannot carry a stale revision, and only the store advances it. |

The exact SQL and comments are in `core/data/src/commonMain/kotlin/zed/rainxch/core/data/local/db/migrations/`.
New migrations must keep DB25's migration chain intact. A new schema change starts at **25 -> 26**;
do not create a parallel 21 -> 22.

## Current update pipeline

Files:

- `core/data/.../repository/InstalledAppsRepositoryImpl.kt`
- `core/data/.../repository/InstalledReleaseBinding.kt`
- `core/data/.../repository/ParkedInstallSettler.kt`
- `core/data/.../local/db/dao/InstalledAppDao.kt`
- `core/data/.../local/db/dao/InstalledAppUpdateQueries.kt`
- `core/domain/.../utils/UpdateVerdict.kt`
- `core/domain/.../utils/VersionMath.kt`
- `core/domain/.../model/installation/InstalledAppUpdates.kt`

Order of operations for a normal check:

1. Load the row and settle a parked install if the platform has completed it.
2. Fetch a release window from the backend, Forgejo host, or GitHub.
3. Resolve the tracked release and primary asset by filter/variant/stem.
4. Resolve the installed binding:
   - stored asset identity first;
   - fetched window for a deleted/rotated release;
   - one local digest confirmation only when a legacy row has an asset id and the timestamp moved.
5. Self-attest a same-tag unbound build when the tag is timestamp-tracked or unknown.
6. Build `UpdateVerdict.InstalledRelease/StoredRelease/MatchedRelease/BoundRelease` and call `decide`.
7. Persist with the revision CAS. A lost race re-reads the row and returns its truth.
8. Clear a stale skipped tag, adopt a matched tag when the row proves the build, update the latest
   snapshot, and record the variant-staleness flag.

Two special paths must not be lost:

- **Forced selection (`recordRefreshedRelease`)**: Details names the release and asset, but cannot
  read the installed APK. `canReadInstalledFile = false` means an unbound same-tag release is
  unprovable and must not report an update.
- **External install**: `boundAt` is the provenance boundary. NULL keeps a legacy binding; a later
  `lastUpdateTime` invalidates it, and the identity is dropped rather than trusted.

## Invariants to preserve

1. Missing evidence is not a mismatch. `null` digest/id/time means "unknown", never `0` or `""`.
2. Equal bytes outrank every tag, timestamp, or filename heuristic.
3. A digest comparison outranks release/asset ids; ids outrank size.
4. `detectAssetRebuildsInRelease = false` suppresses digest-only, asset-id-only, and filename
   rebuild signals, but not a genuine tag change or publish-time advance.
5. A skipped tag is only superseded by a timestamp/build advance for timestamp-tracked tags, or by a
   genuinely newer version for ordinary tags.
6. Stable releases can legitimately publish before a pre-release the device installed. Do not turn
   that into an update.
7. `update_fences.revision` is a write fence, not an update signal.
8. `boundAt = NULL` is legacy, not "never installed".
9. `pendingInstallStartedAt = NULL` means the park is waiting for the user, not an expired install.
10. Legacy rows must remain readable without backfilling facts we cannot know.

## Scope decision: internal only, UI frozen

This refactor is an in-place rebuild of the update domain, persistence, and repository layers. It is
allowed to change a wider internal surface than the verdict alone, including the entity/DAO/mapper,
install-write boundary, download orchestration hand-off, and tests.

The UI layer is a hard boundary for this work:

- `InstalledApp` stays the UI/read projection with its existing field names;
- no Compose screen, ViewModel, UI state, action, string, or stability baseline changes;
- no field renames that force UI mapper churn;
- UI only changes later, in a separate change, after the internal model is stable and reviewed.

The public read projection is intentional, not a second update model. The update path gets its own
`UpdateRecord`; the existing `toDomain()` projection continues to feed UI unchanged.

## Modification map

This is the complete production surface for the update-only refactor. UI and download behavior are
kept behind a compatibility projection in Phase A.

| Layer | Files | Planned change | Must not change |
|---|---|---|---|
| Domain values | new `core/domain/model/release/` types (`ReleaseTag`, `ReleaseTimestamp`, `ContentDigest`, `ArtifactIdentity`, `ObservedRelease`, `InstalledRelease`, `UpdateEvidence`, `UpdateDecision`) | Add typed, grouped evidence | No network DTOs in domain |
| Verdict | `core/domain/utils/UpdateVerdict.kt` | Single `UpdateEvidence` input; typed result with reason/Unknown | Existing decision branches and their order |
| Version rules | `core/domain/utils/VersionMath.kt` | Read-only first; add precision helper only if needed | Normalization and comparison semantics |
| Install lifecycle | `core/domain/model/installation/InstalledAppUpdates.kt` | Route through grouped update record; preserve pending/provenance rules | Pending expiry, `boundAt`, same-version settlement |
| Resolvers | `core/domain/utils/TrackedReleaseResolver.kt`, `AssetOwnership.kt`, `ExternalInstallVerdict.kt`, `SyncInstalledAppsUseCase.kt` | Accept grouped evidence at the boundary | Release/asset selection and foreign-install rules |
| Room entity | `core/data/local/db/entities/InstalledAppEntity.kt` | Keep flat columns; add one optional `evidenceExtrasJson` in DB26 | Column names, defaults, null semantics |
| DAO/writes | `InstalledAppDao.kt`, `InstalledAppUpdateQueries.kt` | Group read/write helpers; preserve revision CAS and atomic identity writes | Revision fence, single-statement identity write |
| Migrations | `AppDatabase.kt`, `MIGRATION_21_26`, `MIGRATION_25_26`, `MIGRATIONS`, schema JSON | One final version and direct paths | DB25 migration semantics |
| Mappers | `core/data/mappers/InstalledAppsMappers.kt` | Add `toUpdateRecord` / `applyUpdateRecord`; keep UI `toDomain` projection | UI-visible fields |
| Update repository | `InstalledAppsRepositoryImpl.kt`, `InstalledAppUpdateWrites.kt`, `InstalledReleaseBinding.kt`, `ParkedInstallSettler.kt`, `ParkedBytesMatch.kt`, `InstalledBindingAdoption.kt`, `TrackedReleaseResolution.kt` | Build `UpdateEvidence`, call one verdict, write one result | Window fallback, digest confirmation, provenance |
| Gateway | new `UpdateGateway`, `UpdateStore`, `SourceAdapter` contracts | One check entry; sources return `ObservedRelease` only | No source-specific branch may bypass the verdict or DAO |
| Download/install writes | `DefaultDownloadOrchestrator.kt`, `InstallationManagerImpl.kt`, `SaveInstalledAppParams.kt`, `UpdateInstalledAppParams.kt` | Map installed/pending snapshots at the boundary | Download/install flow and retries |
| UI projection | `InstalledApp`, `feature/apps` mappers/UI, `feature/details` mappers/UI | **Frozen**: no changes in this branch. `InstalledApp` remains the read model with existing names | Every UI file, string, state, and stability baseline |
| Backend/forge | `GithubRelease`, `GithubAsset`, `ReleaseNetwork`, `Backend*`, `Forgejo*` mappers | Map API payloads to `ObservedRelease` | API client behavior |
| Tests | 72 `UpdateVerdict` cases on main; 87 on the DB25 reference | Keep main green, then port the 15 DB25-specific cases with their behaviour; add evidence-gap and DB probes | All existing expectations |

`InstalledApp` has 118 referencing files. Replacing it wholesale is out of scope for this entire
refactor, not just Phase A. The update path gets an internal `UpdateRecord` projection; `InstalledApp`
remains the UI/persistence read model. This is a deliberate anti-corruption boundary, not a second
source of truth:

```text
InstalledAppEntity (flat DB)
        |  mapper
        +--> InstalledApp     (UI projection, unchanged fields)
        +--> UpdateRecord     (update engine only)
```

A later UI-specific refactor can decide whether to expose `UpdateRecord` to screens. It is not part
of this branch, and it must not be used as a reason to rename internal fields while the update
engine is being rebuilt.

## Future field extension protocol

Fields will keep arriving. Do not add a DB migration per field, and do not let JS-specific fields
leak into the verdict. Use three tiers.

### Tier 1: core evidence

Fields that can change the update decision are typed and belong in `ObservedRelease` /
`InstalledRelease`:

- version/tag;
- release timestamp and precision;
- channel/prerelease;
- binary digest, size, artifact name;
- release/asset identity keys;
- installed version code/name.

If a field changes the verdict, it is **critical** and must have an explicit type, a default, and a
test. It cannot live only in arbitrary JSON.

### Tier 2: persisted extensions

Fields that are useful for provenance, diagnostics, or future source capabilities but do not change
the current verdict go into one versioned column:

```text
update_evidence_extras TEXT DEFAULT NULL
```

Shape:

```json
{
  "schemaVersion": 1,
  "source": { "kind": "forgejo", "host": "git.example.com" },
  "extensions": {
    "sha512": "…",
    "sourceRevision": "…",
    "releaseKey": "…"
  },
  "rawUnknown": { "futureField": "preserved" }
}
```

Rules:

- one column for all extensions, not one column per field;
- unknown JSON fields are preserved when rewriting, so a newer app's data is not silently dropped;
- size is capped (suggest 16 KiB) and secrets are never stored;
- parsing failures degrade to `null`, not a failed update check;
- new fields are added to the Kotlin `UpdateExtras` version and the JS schema first, then serialized;
- no SQL query or DAO predicate may depend on an extension field.

### Tier 3: UI-only

Display-only values (source URL, notes, provider label) stay in the projection or extras and never
enter the verdict.

### Promotion path

```text
ReleaseRecord (JS author)
  -> ObservedRelease field (typed)
  -> UpdateExtras JSON (no DB migration)
  -> core column + DB migration (only if SQL/index/UI needs it)
  -> UpdateVerdict input (only if it changes the decision)
```

Adding a field later therefore has one obvious entry point, one serialization point, and one
promotion decision. It does not require touching 118 UI files or inventing a new DB version.

## UI is an adapter, not logic

The update verdict, evidence validation, DB compatibility, and recovery decision are logic/data
concerns. UI must only:

1. map a logic-layer outcome to a UI state;
2. choose the string/icon/dialog;
3. emit a one-off host event.

It must not parse `user_version`, compare versions, inspect digests, validate evidence, or decide
whether an import/discard is allowed.

The contracts needed by the adapter are:

```kotlin
data class UpdateCheckResult(
    val availability: UpdateAvailability,
    val reason: UpdateReason,
    val missing: List<EvidenceGap>,
)

sealed interface DatabaseRecoveryOutcome {
    data class Imported(val fromVersion: Int, val droppedTables: List<String>)
    data class Recreated(val reason: String, val backupAvailable: Boolean)
}
```

The UI-facing projection should be additive and defaulted:

```kotlin
data class InstalledAppUi(
    // existing fields unchanged
    val updateStatus: UpdateStatusUi = UpdateStatusUi.FromLegacyFlag,
)

data class AppHostState(
    val databaseRecovery: DatabaseRecoveryOutcome? = null,
)
```

`AppsViewModel`/`MainViewModel` map these to state; Compose only renders them. If the first pass does
not render a badge yet, persisting the outcome still prevents a later rebuild. The only truly urgent
UI surface is the one-time database recovery notice; it can be a single host dialog, not a screen
refactor.

No UI file should import `UpdateVerdict`, `ReleaseEvidence`, `ContentDigest`, `VersionMath`, or the
compatibility planner. Those stay behind the repository/data boundary.

## UI impact map

The UI is frozen for model-shape changes, not for new user-visible semantics. If the update engine can
now produce a state the current UI cannot express, persisting that state is not optional; otherwise a
later UI change has to reconstruct history or rebuild the check path.

### Must be handled with the internal refactor

1. **Database recovery notice.** DB26 can import, partially import, or recreate a database. The user
   must get one startup notice/diagnostic. This is a global host concern, not a Library redesign.
   Files: `GithubStoreApp` / `MainViewModel` / `MainActivity` host + one Komi dialog/snackbar.
   Without it, the compatibility module can discard data silently.

2. **Unknown check status persistence.** The gateway can return `Unknown(missing)`. The current UI
   only has `isUpdateAvailable: Boolean`; it cannot distinguish "checked and up to date" from
   "not enough evidence". Persist the status/diagnostic in DB26 even if the first UI only shows a
   small badge. Do not write `Unknown` as `false`.

### Additive UI work, can follow

- "Check did not complete" badge in Library/Details;
- update reason text;
- digest/source metadata in diagnostics;
- JS source install/preview/management screen.

These are additive because they consume already-persisted state. They do not require renaming
`InstalledApp`, changing the update gateway, or reworking the DB.

### Should not be forced into this refactor

- renaming `InstalledApp` fields;
- changing `InstalledAppUi` shape for internal cleanliness;
- moving update progress state;
- redesigning the Library or Details header;
- adding JS source management before the source adapter contract exists.

### UI files and why

| File | Impact |
|---|---|
| `InstalledApp` / `InstalledAppUi` / `InstalledAppMapper` | No field changes now; later add defaulted status metadata |
| `feature/apps/.../LibraryAppRow.kt`, `UpdatesBanner.kt` | Later optional status badge; no model rebuild |
| `DetailsState` / `RawDetailsStateMapper` / `SmartInstallButton` | No change while persisted bool stays; later Unknown presentation |
| `GithubStoreApp` / `MainViewModel` / `MainActivity` | Required host for one-time DB recovery notice |
| `feature/tweaks/...` | Not part of update model; JS source UI is a separate feature |

Rule: internal refactor must leave a stable read projection and persist new states. UI adoption can be
incremental; data loss, silent resets, and collapsing `Unknown` to `false` are not deferrable.

### One execution pipeline, separate decision

Inspection, planning, backup and conversion are phases of one pipeline, not independent features:

```text
inspect -> plan -> backup -> (Room migration | target+copy+replace | recreate) -> open
```

The pipeline has one entry, `DatabaseConversion.convert(path)`, and returns a typed
`DatabaseConversionResult`. `DatabaseBootstrap` only owns the startup scope, the result log and the
Room open.

- `CompatibilityPlanner` stays a pure decision unit over `SchemaInventory` and `TableContract`.
- `SqliteSchemaInspector` reads `user_version`, tables, columns and integrity over a `SqlConnection`.
- `DatabaseImport` is the internal target creation, copy and replace step. It is not a second public
  database module and must not be exposed as an import feature.
- `TableCopyPlanner` and `SqliteTableCopier` are the reusable table copy primitive.
- `DatabaseFileOperations.copyBackup` writes the backup set under an injected backup root.

Keep separate:

- the pure `CompatibilityPlanner` decision;
- the platform `SqlConnection` adapter;
- the table copy SQL builder.

Normal known upgrades still use Room ALTER migrations because they are cheaper and preserve schema
constraints; the table copier is for unknown/higher schemas and backup restoration. That does not
justify two different copy implementations or two public coordinators.

The JVM and Android bridges now share all SQL and column-intersection logic in `commonMain`; platform
code only opens read-only or read-write connections.

## Reusable database primitives

Old-version import is permanent behaviour, so it should be built from reusable primitives rather than
as a one-off higher-version patch.

Reusable:

- `DatabaseFileInspector` / `SqliteSchemaInspector`: reads `user_version`, tables, columns, integrity;
- `CompatibilityPlanner`: takes an inventory plus a `TableContract`, no DB26 hard-coding in its logic;
- `TableCopyPlanner`: copies the intersection of source/target columns and skips missing tables;
- `SqliteTableCopier`: executes the plan over an attached source database;
- `DatabaseConversion`: backup and Open/Import/Recreate policy;
- `DatabaseImport`: target creation, copy, replace;
- `DatabaseFileOperations`: backup set / delete / replace.

Policy-specific, keep out of the generic primitives:

- the DB26 table contract and required baseline columns;
- which tables are mandatory vs optional;
- column defaults and semantic conversions;
- the decision to drop a table or recreate the database;
- update/verdict meaning.

This means the same table importer can serve:

```text
older DB -> current DB
backup restore -> current DB
future schema salvage
test fixture import
```

It must not serve:

```text
JS source extraction
update verdict
UI state
```

The low-level importer should be named/treated as a table copier, not as "the DB26 migration". DB26
is one caller. Keep its tests schema-driven and parameterized so a future baseline does not require
rewriting the copy engine.

SQL text is built from quoted identifiers and column intersections; platform executors only run it.
`DatabaseSql` owns that text and the JVM and Android `SqlConnection` adapters only translate
`query`/`execute` to their driver.

## Database backup location and permissions

A public Downloads folder is an export target, not the recovery source. Android scoped storage and
desktop sandboxing make it an unreliable place to keep the only copy.

### Required safety backup

Before import or recreate, copy the database **set** to an app-specific backup directory:

```text
Android:
  context.getExternalFilesDir("backups")/github_store-<timestamp>/
  github_store.db
  github_store.db-wal
  github_store.db-shm

Desktop:
  DesktopAppDataPaths.appDataDir()/backups/github_store-<timestamp>/
  github_store.db
  github_store.db-wal
  github_store.db-shm
```

The directory is generated by the app, needs no storage permission, and is writable before the
database opens. It is deleted on uninstall, so it protects against a bad conversion, not against
uninstall.

Copy all three files together. Renaming only `github_store.db` can lose uncheckpointed WAL data.

The backup root is injected by the platform: `getExternalFilesDir("backups")` on Android and
`appDataDir()/backups` on Desktop. `DatabaseFileOperations.copyBackup(path, backupRoot)` writes
`<root>/github_store-<timestamp>/` with the three files.

### Optional user-visible export

If the user wants a copy in Downloads:

- Android 29+: MediaStore Downloads, no broad storage permission;
- Android 26-28: app-specific copy first, then optional legacy permission/SAF export;
- Desktop: `~/Downloads/Komi-Store Backups/` when it exists and is writable, otherwise app data.

Export failure is non-fatal. The app keeps the private backup and reports the export failure; it must
never delete the source because Downloads was unavailable.

### Rules

1. Back up before import, recreate, and any destructive downgrade.
2. Never delete the source unless the backup set exists and is non-empty.
3. Keep unique timestamped backup directories; prune to a small retention count later.
4. Do not request broad storage permission for the mandatory backup.
5. Do not treat a Downloads copy as the only recovery path.

### Does same-version insertion already exist?

No. The current product has no in-app database import, merge, or restore UI. The existing paths are:

| Path | Kind | Operation |
|---|---|---|
| App upgrade | schema conversion | old DB -> current DB, replace |
| DB25 test device | schema conversion | 25 -> 26, replace/add |
| Android Auto Backup restore | OS-level whole-file restore | replace, not merge |
| External app/APK import | unrelated | installs apps, not database rows |

`android:allowBackup="true"` makes the OS restore the whole database file. It does not merge rows.
`ExternalImportRepository` imports installed external apps; it is not a database import feature.

So:

- conversion/restore must exist now;
- same-version merge is a new feature, not a current blocker;
- do not attach merge semantics to the in-place DB refactor.

The in-place refactor is needed because installed users already have DB21/25 and the update evidence
model needs DB26 plus canonical evidence. It is not needed because a merge feature exists.

Decision: keep the startup path as `REPLACE_FRESH`. Any future `MERGE_INTO_LIVE` is a separate feature
with its own PR, conflict policy and user confirmation.

## Conversion and insertion are different destination semantics

The two paths see almost the same input files, but their destination is not the same:

```text
conversion:
  source = live database
  target = fresh current-schema database
  result = replace source

insertion/import:
  source = another database file
  target = existing live database
  result = merge rows into target
```

The same inspector, contract, planner, table copier and backup primitives should be shared. The
destination policy must not be shared implicitly.

### Three cases that look identical but are not

| Case | Source vs target | Correct operation |
|---|---|---|
| Upgrade | older -> current, target empty | Room migration, or copy into fresh target |
| Additive/newer salvage | newer -> current, target empty | copy shared columns into fresh target, replace |
| Same-version insertion | same -> same, target already has rows | row-level merge, not replace |

Same-version insertion is not "a migration with zero changes". It raises questions that conversion
does not:

- what happens when `packageName` already exists;
- whether source wins, target wins, or only missing fields are filled;
- how favorites/history/seen rows deduplicate;
- whether an import may overwrite update state;
- whether the operation is atomic and what is rolled back on failure.

Therefore "same version" is the hardest import case, not the easiest one.

### Restore vs merge

If the same-version file is a **backup restore**, the answer is simple: replace the live database
after backing it up. That reuses the conversion path and needs no row policy.

If the same-version file is **merged into a live database**, it is a separate feature with a
per-table policy. It must not reuse conversion's "fresh target" assumption.

### Proposed shape

```kotlin
enum class DestinationMode {
    REPLACE_FRESH,
    MERGE_INTO_LIVE,
}

interface TableCopyEngine {
    fun copy(sourcePath, targetPath, tables, mode)
}
```

- `REPLACE_FRESH`: conversion and restore;
- `MERGE_INTO_LIVE`: explicit import, with a per-table conflict policy.

Do not add `MERGE_INTO_LIVE` until the conflict policy is written down and tested. A silent upsert
of `installed_apps` can overwrite the user's current update state.

### Decisions before DB wiring

1. Is the same-version case restore (replace) or merge (insert)?
2. If merge, which tables are mergeable and which are replace-only?
3. Does source or target win on a primary-key collision?
4. Is the operation all-or-nothing, and is the target backed up first?
5. Who owns the user-visible result: conversion notice or import flow?

Until these are answered, keep the startup conversion path (fresh target + replace) separate from
any future data-insertion path.

## Database conversion runs off the main thread

Compatibility inspection, backup, import, and target creation are disk and SQLite work. They must not
run on the UI thread.

```text
startup
  -> withContext(Dispatchers.IO)
  -> inspect / plan / backup / import / create target
  -> database ready
  -> repositories observe it
```

`runBlocking` around Room target creation is only acceptable inside an already-background startup
path. If startup becomes asynchronous, expose a database-ready signal and keep repositories waiting
on it; do not move the logic into UI code.

The update gateway itself stays common and suspend-friendly; it never performs database-file
recovery.

### Startup wiring

The gate is one common `DatabaseBootstrap`. It receives a `DatabaseConversion` built from the current
`DatabaseSchema` (version and table contract), a `DatabaseFileInspector`, `DatabaseFileOperations`,
the backup root and the internal `DatabaseImport` step. Platform `initDatabase` supplies the database
path, the read-only and read-write `SqlConnection` factories, the current-schema target factory, the
Room builder and the backup root.

```text
Koin single<AppDatabase>
  -> platform initDatabase(path, connections, files, backup root, target factory, Room builder)
  -> DatabaseBootstrap.openBlocking() / open()
  -> CoroutineScope(SupervisorJob() + Dispatchers.IO)     dedicated startup scope
       -> migrate legacy tmp files, inspect, plan, back up, import or recreate
       -> DatabaseConversionResult
       -> openDatabase(path)                               Room construction
  -> AppDatabase returned only after the deferred completes
```

The deferred starts lazily on the first `open()`/`openBlocking()` call; constructing the bootstrap
performs no IO. `open()` is the suspend readiness gate for callers that can wait; `openBlocking()` is
the synchronous Koin provider and delegates to it. A process resolves the Koin singleton once, so one
process performs one conversion and one open. Current and Fresh files return `NoConversion` without a
copy or a backup; only Older, Import and Recreate write a backup set. After a successful conversion
Room migrates or creates the current schema, so the next launch takes the `Current` path.

Blocking here is a deliberate size trade-off. Koin resolves `AppDatabase` synchronously from DAO,
repository and ViewModel construction, so an asynchronous provider would ripple through every
consumer. `openBlocking()` starts the conversion on a scope that is not the main thread and waits for
the deferred result; no inspection, backup, import or target creation runs on the UI thread. Android
has no separate warm-up: the first database-backed startup task (self-registration, external scan)
resolves the singleton from the application `appScope`. Desktop awaits the singleton inside
`runBlocking(Dispatchers.IO)` before the window is created, because the first Compose frame builds
DB-backed view models; the wait happens before any frame exists and the work runs on the IO
dispatcher.

Residual risk: a caller that resolves `AppDatabase` before the warm-up completes waits for the
conversion. The wait performs no IO, but a later UI PR should gate the first composition on the
database-ready deferred if conversion time ever becomes noticeable.

A failed backup leaves the live file untouched and `openBlocking()` throws
`DatabaseConversionBlockedException` with the source version and the plan. This is a fatal startup
result on purpose: Room cannot open the old file without either migrating it or destroying a newer
one, and both are forbidden without a successful backup. A later UI PR can catch the typed exception
and show a recovery notice; this wiring never starts silently on a fresh database in that case. A
failed import is different: the pre-import backup already exists, so the unreadable newer file is
deleted and Room creates a fresh current-schema database while the backup is kept.

## Platform entry map

The update entry is shared; the database bootstrap is not.

```text
common code
  UpdateGateway / UpdateStore / UpdateVerdict / evidence
        |
        +-- Android bootstrap: initDatabase(context)
        |     db path: Context.getDatabasePath("github_store.db")
        |     connections: SqliteSchemaInspector(openAndroidReadOnlyConnection),
        |                  SqliteTableCopier(openAndroidReadWriteConnection)
        |
        +-- JVM bootstrap: initDatabase()
              db path: DesktopAppDataPaths.appDataDir()/github_store.db
              connections: SqliteSchemaInspector(openJvmConnection),
                           SqliteTableCopier(openJvmConnection)
```

Windows and Linux use the **same JVM bootstrap**. Only the directory differs:

- Windows: `%APPDATA%\Komi-Store\github_store.db`
- Linux: `$XDG_DATA_HOME/Komi-Store/github_store.db` or `~/.local/share/Komi-Store/github_store.db`

macOS uses the same JVM bootstrap with `~/Library/Application Support/Komi-Store`.

Therefore:

- `UpdateGateway.check(...)` is one common entry on all platforms;
- Windows/Linux do not need separate update logic;
- the conversion entry must be common too, with only connections, file operations and the backup
  root injected per platform;
- Android and JVM must not each reimplement the Open/Import/Recreate policy.

Rule: platform code resolves a file path and supplies connection and file adapters; it does not
decide whether to import or discard. That decision stays in the common `DatabaseConversion`.

A future JS PR may need per-platform native libraries (`.dll` / `.so`), but that is a JS-runtime
concern and must not leak into the update gateway.

## Package and test ownership

The current tree is scattered by historical layer, not by update concern:

- `UpdateVerdict` and `VersionMath` live under `core/domain/utils`;
- install/pending lifecycle lives in `core/domain/model/installation/InstalledAppUpdates.kt`;
- update-only helpers live in `core/data/repository/*`;
- verdict tests and data tests live in unrelated package trees.

The refactor should consolidate **packages**, not create a new Gradle module yet:

```text
core/domain/update/                 UpdateVerdict, Evidence, UpdateDecision,
                                    UpdateGateway/UpdateStore contracts
core/domain/model/installation/     InstalledApp read model and install/pending lifecycle
core/domain/utils/VersionMath.kt    shared version utility, used by details/apps too
core/data/update/                   gateway/store implementation, binding, writes,
                                    settler, resolution helpers
core/data/local/db/                 entity, DAO, schema, migrations
core/data/mappers/                  DTO <-> evidence and entity <-> read model
```

`VersionMath` stays where it is in this refactor: details and apps UI already depend on it, and the
UI is frozen. It is a shared version utility, not update-only. A new `core:update` Gradle module is
not justified until the update packages are stable; extracting now would force cross-module moves of
`InstalledApp`, `GithubRelease`, and UI-used version helpers.

### Test ownership

Tests follow the production boundary, but behaviour tests are the contract and are not rewritten to
fit a new class layout.

| Test | New home | Rule |
|---|---|---|
| `UpdateVerdictTest` | `core/domain/src/commonTest/.../update/` | Preserve all main cases; port the 15 DB25 cases before final |
| `VersionMathTest` | `core/domain/src/commonTest/.../utils/` | Stays with the shared utility |
| `InstalledAppUpdatesTest`, binding/pending tests | installation test package | Stay with install lifecycle |
| window/binding/revision tests | `core/data/src/jvmTest/.../update/` | Adapt call sites; keep expected outcomes |
| `AppDatabaseMigrationTest` | local/db test package | Stays with schema |
| new gateway/store/evidence/compatibility tests | `update`/`local/db` test packages | Add per boundary, one purpose each |

Rule: move a test with the code it protects. Do not delete a golden test until the replacement path
has an equivalent case, and do not change an expected outcome merely because a class moved.

## Target model

The flat row stays the persistence shape for now. The domain gets semantic groups and the verdict
gets one input.

```kotlin
data class ReleaseTag(
    val raw: String,
    val normalized: String = VersionMath.normalizeVersion(raw),
    val scheme: VersionMath.Scheme = VersionMath.detectScheme(raw),
)

data class ReleaseTimestamp(
    val instant: Instant?,
    val precision: Precision,   // Second | Day
    val source: Source,         // Published | Updated | Created
)

data class ContentDigest(
    val algorithm: Algorithm,   // Sha256
    val hex: String,
)

data class ArtifactIdentity(
    val key: String?,           // opaque platform key, may be non-numeric
    val digest: ContentDigest?,
    val sizeBytes: Long?,
    val name: String?,
)

data class ObservedRelease(
    val tag: ReleaseTag?,
    val published: ReleaseTimestamp?,
    val channel: ReleaseChannel,
    val artifact: ArtifactIdentity?,
    val platformIds: PlatformIds,
)

data class InstalledRelease(
    val tag: ReleaseTag?,
    val versionName: String?,
    val versionCode: Long,
    val artifact: ArtifactIdentity?,
    val published: ReleaseTimestamp?,
)

data class UpdateEvidence(
    val installed: InstalledRelease,
    val previousLatest: ObservedRelease?,
    val candidate: ObservedRelease,
    val skippedTag: ReleaseTag?,
    val binding: InstalledBinding?,
)

data class UpdateDecision(
    val availability: UpdateAvailability,
    val reason: UpdateReason,
    val adoptMatchedTag: Boolean,
    val skippedReleaseResolved: Boolean,
    val missing: List<EvidenceGap>,
)
```

`UpdateAvailability` is `UpToDate`, `UpdateAvailable`, or `Unknown(missing)`. `Unknown` keeps the
previous persisted flag and must never be written as "no update".

`VersionMath` stays pure and unchanged in the first pass. `UpdateVerdict.decide(evidence)` is the
single entry point; the old parameter bags become private construction details or disappear.

## Forward compatibility margin

Room cannot open a database whose `user_version` is newer than `AppDatabase.VERSION`: the builder
rejects it, and `fallbackToDestructiveMigrationOnDowngrade` destroys it before any read. Therefore
"try reading a newer DB" must happen **before** Room opens the file, using the raw SQLite driver.

Policy:

1. Read `PRAGMA user_version` from the file before constructing Room.
2. If it is **less than or equal** to the supported version, use the normal Room path and migrations.
3. If it is **greater**, do not open Room and do not immediately delete:
   - checkpoint WAL, copy the file to a backup;
   - run `PRAGMA integrity_check`;
   - inspect `sqlite_master` and `PRAGMA table_info` for the tables/columns the current schema
     requires;
   - if every required table/column exists, treat the extra columns/tables as forward additions;
   - import shared columns into a fresh current-version database, using the current schema for the
     destination and defaulting only columns that have real defaults;
   - open Room against the imported database and verify a sample read from every user-data table;
   - only if the data is readable and the required tables are intact, keep the imported database.
4. If the probe fails (missing required table/column, corruption, invalid row, import failure),
   preserve the higher-version file as a `.bak`, create a fresh current-version database, and report
   the discard in diagnostics.

This is a **one-time salvage/import**, not operating on the higher schema in place. It gives forward
compatibility for additive future schemas, which is the realistic margin. It cannot safely support a
future schema that removes, renames, or changes the type of a required column; that is a hard
fallback, not a silent read.

The import must copy user data tables, not caches:

- `installed_apps`
- `favorite_repos`
- `update_history`
- `starred_repos`
- `external_links`
- `signing_fingerprints`
- `hidden_repos`
- `seen_repos`
- optional: `search_history`

`cache_entries` can be discarded. Copy only the intersection of columns; missing destination
columns must have their schema default, never a fabricated value. A required column with no default
makes the import incompatible.

Never set `user_version` down and open the newer file in place. Never edit `room_master_table`; that
only hides an incompatible schema.

### Phase A: zero schema change

- Keep DB version **25** and all columns.
- Keep `InstalledAppEntity` flat.
- Add mapper functions: entity -> grouped domain -> entity.
- Add `UpdateEvidence` / `UpdateDecision` and adapt the repository.
- Keep persisted `isUpdateAvailable`; derive the tri-state at check time.
- Old rows keep `NULL` columns and the same meaning.
- This phase proves the model refactor without a migration.

### Phase B: final schema

The final review branch contains the final schema directly. It is not preceded by a separately
reviewed DB22-25 stack:

- set the final version to **DB 26** unless another migration owner is agreed;
- `21 -> 26` for the public baseline and `25 -> 26` for local/test devices;
- add `22/23/24 -> 26` only if those builds reached testers;
- add nullable columns only, e.g. `latestReleaseKey`, `latestAssetKey`, `latestPublishedAtPrecision`;
- do not rename or drop legacy columns;
- dual-write old and new columns during the transition;
- read new columns first, fall back to legacy;
- leave unknown values NULL (no backfill of precision/keys that cannot be derived);
- exported Room schema and `MIGRATIONS` updated together;
- migration tests cover 21 -> 26, 22 -> 26, 23 -> 26, 24 -> 26, and 25 -> 26.

Downgrade is still destructive (the existing builder behaviour). Never treat a downgrade as a
migration path; back up the DB before testing a new schema on a device.

The forward-probe import is separate from the normal Room downgrade fallback. It must be implemented
before Room is built, with a test that creates a higher `user_version` plus an additive column and
proves the data survives, and a second test with a missing required column that proves the backup is
kept and the app falls back to a fresh DB.

## Single update gateway

There must be exactly one update entry point. Sources may differ, but the gateway only accepts the
canonical evidence produced after extraction.

```kotlin
interface UpdateGateway {
    suspend fun check(request: UpdateRequest): UpdateResult
}

data class UpdateRequest(
    val packageName: String,
    val source: SourceIdentity,
    val releases: List<ObservedRelease>,
    val canReadInstalledFile: Boolean = true,
)

data class UpdateResult(
    val availability: UpdateAvailability,
    val reason: UpdateReason,
    val selected: ObservedRelease?,
    val persisted: Boolean,
    val missing: List<EvidenceGap>,
)
```

`SourceIdentity` is stable metadata (kind, host, key), not a raw response or URL.

### What the gateway owns

```text
UpdateRequest
  -> load UpdateSnapshot (row + fence revision, one transaction)
  -> [older-window guard: a window behind the stored release changes nothing]
  -> select tracked release and asset (shared resolver)
  -> build UpdateEvidence
  -> UpdateVerdict.decide
  -> UpdateStore.commit (one fence CAS + row write transaction)
  -> [lost CAS: re-read the snapshot and decide again, or report the stored outcome]
  -> UpdateResult
```

`UpdateStore` is the only code allowed to write update state. `UpdateVerdict` stays pure.
Sources never write `isUpdateAvailable`, never choose whether a release is an update, and never
touch `InstalledAppDao`.

### Sources are adapters only

```kotlin
interface SourceAdapter {
    suspend fun fetch(request: SourceFetchRequest): List<ObservedRelease>
}
```

Adapters:

- GitHub API;
- backend feed/release API;
- Forgejo/Gitea;
- future JS source.

They all return the same `ObservedRelease` list. A JS script does not return `hasUpdate`; it returns
a release record or records, which the adapter maps to `ObservedRelease`.

### Retry and conflict

The gateway owns the retry policy for a revision conflict:

1. load the row and its revision;
2. decide;
3. commit with `expectedRevision`;
4. if rejected, re-read once and decide again;
5. return the row's truth if the second commit also loses.

The existing `recordRefreshedRelease` retry behavior moves here, so library checks and Details
refreshes cannot diverge.

### Compatibility gate is separate

The single gateway is per update check. The DB compatibility layer is a startup gate, not a second
update entry point:

```text
startup
  -> DatabaseConversion.convert(path)
  -> Room available
  -> UpdateGateway.check(...) for each source observation
```

`DatabaseConversion` may decide to import or discard a DB. It never decides whether a release is an
update. `UpdateGateway` never probes `user_version`.

### Hard rules

- GitHub, backend, Forgejo and JS all call the same `UpdateGateway.check`.
- No source adapter writes the DB.
- No source adapter calls `UpdateVerdict` directly.
- No UI code reads/writes update evidence.
- The only write paths are `UpdateStore.commit` for a check result and `UpdateStore.writeUpdateState`
  for an install fact; both hold the row write and the fence advance in one transaction.
- New fields enter at `ObservedRelease`; they do not create a new check path.

## Baseline-superset compatibility

Do not make DB25 code read DB21 as a runtime intermediate. That would keep the intermediate schema
alive and require every version to be modelled separately.

The supported inputs are explicit baselines:

```text
DB21  public release baseline
DB25  local test-device baseline
DB26  only final runtime schema
```

DB26 is the superset. Old rows are read through one contract:

- common columns are copied by name;
- new columns get explicit defaults (`NULL`, `0`, `1`) from the migration or import contract;
- changed/renamed/type-changed columns need an explicit mapping or the table is quarantined;
- unknown columns/tables stay in the backup, not in the live schema.

This removes DB22/23/24 readers and avoids a per-version adapter:

```text
DB21 --migration 21->26--> DB26
DB25 --migration 25->26--> DB26
higher DB --planner--> Import/Recreate with backup
```

The schema contract is a **list of final tables and required columns**, not a list of every historical
field. It can be checked against the exported `26.json` in a test so the list cannot drift from Room.

What must still be explicit:

- a column whose meaning changed (same name, different semantics);
- a renamed table/column;
- a type change;
- a required table that does not exist.

Those are not solved by copying the intersection; they either get a mapping or fall back to
backup/recreate.

Routing DB21 through DB25 would add a dependency on a schema that is only a test baseline, keep the
DB25 migration path in production, and make the compatibility code larger. The current direct
migrations already implement the simpler model.

### Explicit low-to-high DB delta

The DB refactor is additive. There is no table rebuild, rename, or type change between DB21 and
DB26, except that the unreleased `updateStateRevision` column leaves `installed_apps` when its
values move to `update_fences`, so the direct migration is equivalent to the old
21->22->23->24->25 chain:

| Schema step | Added column | Type / default | Data conversion |
|---|---|---|---|
| 21->22 | `pendingInstallStartedAt` | INTEGER NULL | Old rows become NULL (no pending start recorded) |
| 21->22 | `pendingInstallVersionCode` | INTEGER NULL | Old rows become NULL |
| 21->23 | `boundAt` | INTEGER NULL | NULL means legacy binding, not never installed |
| 21->24 | `updateStateRevision` | INTEGER NOT NULL DEFAULT 0 | Unreleased line only; DB26 seeds `update_fences` from it when present |
| 21->25 | `detectAssetRebuildsInRelease` | INTEGER NOT NULL DEFAULT 1 | Existing rows keep rebuild detection |
| 21->26 | `update_fences` | `packageName` PK, `revision` INTEGER | DB21 starts empty; a DB25 row seeds its revision |
| 21->26 | `updateMetadataJson` | TEXT NULL | No prior metadata; first check fills it later |

No existing column is renamed or retyped. Every old column keeps its name and value, and the fence
backfill keeps the higher of the stored revision and an existing fence row. The migration is
therefore one SQL step per logical delta, not a per-version reader. The DB25 test-device path adds
the fence table and `updateMetadataJson`, because DB25 already contains the first columns.

A direct 21->26 migration is safe only while this matrix stays additive. If a later change renames a
column, changes its type, or changes the semantics of an existing column, that change needs an
explicit data conversion and cannot simply be collapsed into the baseline migration.

## Compatibility module boundaries

The compatibility work needs a dedicated boundary, but not one module that owns everything. Split it
into three contracts:

```text
core:update-evidence
  - UpdateRecord / ObservedRelease / UpdateEvidence
  - pure update contract, no Room, no JS

core:data (local/db/compat)
  - read user_version and schema manifest before Room
  - classify the file, import compatible tables, back up, recreate
  - never executes JS and never decides whether an app update exists

core:source-adapters (later)
  - API/JS -> ObservedRelease
  - validates source evidence
  - no direct Room access
```

A single `compat` module that also parses JS and evaluates updates would couple untrusted source
code to database recovery. That is the failure mode to avoid.

### What the DB compatibility layer owns

```kotlin
sealed interface DbOpenDecision {
    data object Current : DbOpenDecision
    data class Older(val fromVersion: Int) : DbOpenDecision
    data class Newer(val fromVersion: Int, val readability: Readability) : DbOpenDecision
    data class Incompatible(val reason: IncompatibilityReason) : DbOpenDecision
}
```

The layer runs **before** `Room.databaseBuilder`. It owns:

1. `PRAGMA user_version` and `PRAGMA integrity_check`;
2. table/column inventory (`sqlite_master`, `PRAGMA table_info`);
3. the mandatory/optional table policy;
4. column-intersection import into a current-schema database;
5. backup, quarantine, and diagnostics;
6. the final decision: open current-version DB, import, or recreate.

It does **not** own:

- whether a release is an update;
- version comparison;
- digest semantics;
- JS execution;
- source URL/auth policy;
- UI state.

### Compatibility levels

| Level | Shape of the higher DB | Action |
|---|---|---|
| C0 | Exact current schema | Open current DB. |
| C1 | Additive tables/columns only | Probe required columns; import the intersection; preserve unknown columns in backup. |
| C2 | Some optional tables incompatible | Import mandatory tables; drop incompatible optional tables with a recorded reason. |
| C3 | A mandatory table/column renamed, removed, or type-changed | Do not read it; back up the whole DB; create current DB. |
| C4 | Corrupt / failing integrity_check / unreadable | Back up; create current DB; record failure. |

"C2" is the only case where partial data loss is allowed without discarding the whole DB. The
mandatory list must be explicit, versioned, and tested. Cache/search/seen tables are optional;
installed apps, favorites, history and provenance are mandatory unless the user explicitly accepts
a reset.

Every dropped table or row range is recorded as `DroppedData(table, reason, rows)`.
Never drop silently, never claim compatibility when a required column is absent.

### Schema manifest

DB26 should include one small manifest table, written by the app that creates the database:

```text
app_schema_manifest
  schemaVersion INTEGER
  minReaderVersion INTEGER
  evidenceSchemaVersion INTEGER
  importPolicy TEXT
  capabilitiesJson TEXT
```

The older app reads it with raw SQLite before Room. If it is absent, fall back to column probing.
`minReaderVersion` lets a newer DB declare "this shape cannot be read by older readers"; if the
current app is below it, the compatibility layer goes straight to backup/import rather than guessing.
The manifest is advisory metadata, not a substitute for validating the actual tables.

### Future JS sources

JS must never be part of the DB compatibility layer. The only shared contract is canonical
`ObservedRelease` / `UpdateEvidence` and the `evidence_extras` schema version.

- A future JS source produces `ObservedRelease`; it may add fields to extras JSON.
- The DB layer copies extras as opaque JSON and preserves unknown fields.
- If extras cannot be parsed by the current app, evidence becomes `Unknown`; it must not delete the
  column or drop the row.
- A source adapter may decide how to read a source; it cannot open or recover the database.
- The update engine remains the only place that turns evidence into an update decision.

### Review and test contract

The compatibility layer is a pure planning problem plus one isolated adapter:

- a pure `CompatibilityPlan` function takes schema inventory + current contract and returns
  `Open / Import / Recreate`;
- tests cover C0-C4, every mandatory/optional table, a future additive column, a missing required
  column, a corrupted integrity check, and a `.db` with an absent manifest;
- a device test backs up a real DB25, swaps in a synthetic DB27, and verifies either a clean import
  or a preserved `.bak` plus a fresh DB.

This is the module that can drop entries, quarantine a changed structure, or refuse to read at all.
It must make those decisions in one place, but it must not absorb the update verdict or JS runtime.

## Refactor phases

1. **Behaviour lock** — keep the 72 `UpdateVerdict` tests on main green, then port the 15 DB25-specific cases so the target is 87, plus the repository window tests. Add
   fixtures for: missing digest, missing timestamp, invalid timestamp, unknown tag, only-string id,
   date-only timestamp, legacy `boundAt = NULL`, pending park without start time, revision race.
2. **Domain extraction** — add value objects and grouped `UpdateRecord`; map from the existing flat
   entity. No verdict logic change, no DB change.
3. **Verdict input** — collapse `Installed` / `Stored` / `Matched` / `Bound` into `UpdateEvidence`;
   add `UpdateDecision` and reasons. Existing behaviour is the acceptance test.
4. **Repository/persistence** — route reads/writes through grouped model and mapper; keep columns and
   revision CAS. Do not change `installed_apps` in this phase.
5. **Evidence gaps** — add `Unknown` propagation to update checks and UI; do not overwrite stored
   state when evidence is insufficient.
6. **JS mapping** — map `ReleaseRecord` to `ObservedRelease`; JS never returns `hasUpdate`.
7. **Final schema DB26** — ship in the final review branch, not as a separate 22-25 review stack.

## Merge protocol

- Cut the final review branch from `main` (DB 21). Do not carry the DB22-25 commits as PR ancestry.
- Keep `test/translation-db25` frozen as the behavioural reference; port its tests and invariants.
- In the final branch, ship **one final schema** (DB 26 unless the version owner changes) and one
  final migration set:
  - `21 -> 26` for the public baseline;
  - `25 -> 26` for local/test devices that already ran DB25;
  - add `22/23/24 -> 26` only if those versions were distributed to testers.
- Do not submit the intermediate migrations for separate review. They may exist only as internal
  building blocks or may be collapsed into the final migration. The reviewed contract is DB26.
- Never resolve a conflict by dropping a column, a default, a DAO predicate, or a migration test.
- Keep `AppDatabase.version`, `core/data/schemas/zed.rainxch.core.data.local.db.AppDatabase/26.json`, `MIGRATIONS`, and the entity defaults in one
  commit. A schema change without the exported JSON is incomplete.
- Put behavioural changes in separate commits from model/mapper moves so a bad behaviour can be
  reverted without reverting the refactor.

## PR split

Four review units:

```text
DB PR      database structure + conversion
Main PR    canonical evidence + verdict + gateway/store
UI PR      UI adapter
JS PR      JS/source
```

### DB PR

Scope:

- DB26 entity/domain fields, version bump, `21->26`, `25->26`;
- compatibility planner and final-schema contract;
- raw database probe / backup safety;
- compatible-table import;
- recovery outcome persistence;
- migration, compatibility and import tests.

The DB PR is independent: it does not contain `UpdateGateway`, `UpdateStore`, or the fence CAS.

### Main PR

Scope:

- canonical evidence / decision types;
- `UpdateVerdict` single evidence input;
- package move into `core/domain/update`;
- `UpdateGateway` / `UpdateStore`;
- `UpdateSnapshot` and the fence compare-and-set, including a lost-race re-decision;
- repository wiring;
- verdict/window/binding/store tests.

The main PR is **stacked on the DB PR** because the revision fence is the DB26 `update_fences`
table. Its branch contains the DB commits, so DB migration and compatibility tests run in this
line too.

### UI PR

Scope:

- map `UpdateCheckResult` to UI state;
- add defaulted `updateStatus`/diagnostic projection to `InstalledAppUi`;
- show the unknown/check-failed state where needed;
- one-time database recovery notice in the app host;
- UI tests and strings.

Stacked on the main PR. No logic or schema changes.

### JS PR

Scope:

- QuickJS host;
- authoring schema / `.d.ts` / validator;
- JS source adapter to `ObservedRelease`;
- source install/preview/management UI if needed.

Stacked on the main PR, independent of the UI PR.

### Merge order

```text
DB PR
  └── Main PR
        ├── UI PR
        └── JS PR
```

The DB PR can be reviewed and merged first on its own. The main PR's CI is the first combined proof
(DB + evidence + gateway). UI and JS fork after the main PR, never before it.

A failure in the DB PR must not be hidden inside the main PR's gateway diff. A failure in the main PR
must not force a rewrite of the DB schema.

## Commit and review history

The final review PR is a clean sequence of work snapshots. Do not ship the DB22-25 stack, the
testbuild ancestry, translation commits, or review-fix churn. Those stay on the reference branches.

The review sequence should be:

| Commit | Tree state A -> B | Review focus | Must stay green |
|---|---|---|---|
| 0 | design and invariants only | contract, DB25 reference, no code | docs only |
| 1 | canonical evidence types + entity mapper | names, null semantics, units, no behaviour change | existing tests |
| 2 | all checks through `UpdateGateway` / `UpdateStore` | one decision path, revision retry, no behaviour change | 72 current + 15 ported = 87 verdict cases; window tests |
| 3 | DB26 schema + open gate | migrations, forward probe/import, backup policy | migration/compat tests |
| 4 | PR1 ends here | internal + DB complete; UI/JS excluded | full internal gate |
| PR2 | UI adapter | outcomes -> UI state + recovery notice | UI tests |
| PR3 | JS/source | QuickJS and authoring layer | JS tests |

Do not include in the final PR:

- DB22, DB23, DB24, DB25 as separate commits;
- `fix review`, `address comments`, `amend`, `merge main` commits;
- testbuild stack merges;
- translation commits from other worktrees;
- UI changes (the UI is frozen for this refactor).

### DB conversion commit boundaries

Split the DB work by risk, not by historical DB version:

| Commit | Contents | Proving tests |
|---|---|---|
| DB schema | entity/domain fields, DB26 version, `21->26`, `25->26`, exported schema | migration + defaults |
| compatibility plan | pure planner and final-schema contract | C0-C4 planner, contract-vs-26.json |
| probe + backup safety | raw SQLite inventory, integrity check, backup/quarantine path | real file probe, corrupt file, backup exists |
| import | copy compatible tables into a current-schema database, drop/quarantine optional tables | C1 additive import, C2 optional drop, required-column fallback |
| recovery outcome | persist/report what happened (`Imported`, `Recreated`, dropped tables) | serialization + one-time event tests |
| DB25 behaviour | pending start/version code, `boundAt`, rebuild toggle semantics | the 15 DB25 verdict/window cases |

Rules:

- never split by DB22/23/24/25;
- schema and its migration tests stay together;
- probe + backup stays together because it is the data-loss boundary;
- import has its own tests and must never silently drop a required table;
- recovery outcome persistence is separate from the import mechanics;
- behaviour port is separate from schema changes, so a failed behaviour test does not mask a
  migration failure.

A reviewer can then see exactly where data is read, where it is copied, where it is discarded, and
where the UI will eventually learn about it.

### How to build the clean branch

```text
origin/main
  -> refactor/update-evidence-v2
  -> port behaviour/tests from test/translation-db25
  -> squash the work into commits 1-4
```

Use `git cherry-pick` or patch application for the reference behaviour; do not make the DB25 branch
the PR ancestry. Run `git rebase -i origin/main` to squash fixups before pushing. Never rewrite an
already-pushed migration.

### Tests travel with the commit

Every behaviour or schema commit carries the test set for that step:

- new behaviour: the new test cases are in the same commit;
- behaviour-preserving move: the moved/changed tests are in the same commit;
- database change: migration/default assertions are in the same commit;
- pure docs: no test required, and no production code.

A later all-tests run does not replace this. The commit must show what was tested at that tree, so a
reviewer can read `git show <commit>` and see production + its proving tests together. If a test was
missed, fold it back with `git commit --fixup=<commit>` before the branch is published; do not leave
a separate "add missing tests" commit.

### Tree checkpoint rule

Each commit must be a checkoutable, compilable snapshot:

```bash
git checkout <commit>
./gradlew :core:domain:jvmTest :core:data:jvmTest :androidApp:assembleDebug
```

The PR description must map each commit to the design section it implements. A reviewer should be
able to read `A..B`, then `B..C`, without reading the whole branch at once.

### What counts as a useless step

- a commit that only fixes the previous commit's typo or compile error;
- a commit that adds a temporary field/table and removes it later;
- a commit that separates UI churn from an internal refactor;
- a commit that adds a DB version which will never be released;
- a commit that only moves a line to make the next commit easier.

Squash those. Keep commits that independently establish a contract, a behaviour-preserving
migration, or a testable compatibility policy.

## Per-step verification gates

Every commit is a gate. A failed gate is fixed inside its own step; do not proceed to the next layer
and do not carry a "fix later" commit.

| Step | Gate before moving on | Evidence recorded in commit message |
|---|---|---|
| 0 docs | docs only; no production diff | docs path |
| 1 evidence types | `ReleaseEvidenceTest`, `:core:domain:jvmTest`, detekt, spotless | command + result |
| 2 gateway | 72 current + 15 ported = 87 `UpdateVerdict` tests, repository window/binding/revision tests, old-vs-new parity matrix | command + result + parity count |
| 3 DB26 | migration 21->26 and 25->26, C0-C4 compatibility plan tests, real DB25 backup/import smoke | schema versions + device result |
| 4 source adapters | fixture contract tests for every adapter field, invalid/partial evidence | fixture names + result |
| 5 JS runtime | extraction golden samples, validator rejection matrix, timeout/interrupt, no host access | JS test names + result |

### Gate commands

Minimum for every production step:

```bash
./gradlew spotlessApply
./gradlew compileKotlinJvm compileAndroidMain detekt
./gradlew :core:domain:jvmTest :core:data:jvmTest
```

Add the affected feature tests:

```bash
./gradlew :feature:apps:presentation:jvmTest :feature:details:presentation:jvmTest
./gradlew :androidApp:assembleDebug
```

DB step additionally:

```bash
./gradlew :core:data:jvmTest --tests "*AppDatabaseMigrationTest"
./gradlew :core:data:jvmTest --tests "*Compatibility*"
```

Device step, after a DB backup:

```text
install the debug build
open Library, Details, a pending install, and a custom Forgejo source
verify update state did not change
```

### Behaviour-preserving parity

Step 2 must not rely on "it looks right". Keep the current verdict matrix as golden outcomes and run
the same inputs through the new gateway. Migrate tests one layer at a time; a mismatch is a blocker,
not a reason to update the expected value. If a behaviour is intentionally changed, that needs a
separate test and an explicit note, not a silent golden update.

### Stop rule

A commit may only be created after its gate passes on that exact tree. The working tree must be
clean. The next step starts from that commit, not from a dirty overlay.

## Test plan

Existing:

- `core/domain/src/commonTest/.../UpdateVerdictTest.kt` (72 on main, 87 on the DB25 reference; the 15-case delta must be ported with its behaviour)
- `core/data/src/jvmTest/.../InstalledAppsUpdateCheckWindowTest.kt`
- `core/data/src/jvmTest/.../InstalledReleaseBindingTest.kt`
- `core/data/src/jvmTest/.../AppDatabaseMigrationTest.kt`

Add:

- evidence mapping matrix (all fields null / digest only / date only / string key only);
- legacy row fixture at DB25 with null digest, null boundAt, pending park, skipped tag, custom host;
- DB26 migration tests from every exported version;
- device test with a backed-up DB25 before switching schema;
- update worker + Details refresh + Library + external install paths, because they use different
  evidence entry points.

## JS contract

JS outputs a human-facing `ReleaseRecord` (`version`, `released`, `channel`, `file`, optional
`platformIds`). The host maps it to `ObservedRelease`; the update engine remains the only place that
decides. Do not expose `UpdateVerdict.MatchedRelease` field names to script authors.

### Division of responsibility

The script author decides **which source value goes into which canonical entry**:

```js
export function extract(payload) {
  return {
    version: payload.tag_name,
    released: {
      at: payload.published_at,
      precision: "second",
      source: "published",
    },
    channel: payload.prerelease ? "prerelease" : "stable",
    file: {
      name: payload.assets[0].name,
      url: payload.assets[0].browser_download_url,
      size: payload.assets[0].size,
      sha256: payload.assets[0].digest?.replace(/^sha256:/, ""),
    },
  };
}
```

The author does **not** decide:

- whether this record means "update available";
- which internal `UpdateVerdict` fields exist;
- whether the row is persisted;
- whether a missing field may be replaced by a default.

The host guarantees structural safety:

- output must be JSON-only;
- unknown top-level keys are rejected (extras belong under `extensions`);
- `version` is a bounded string, not an object;
- `released.at` must parse as an ISO instant and carry the declared precision;
- `channel` is the closed enum;
- `file.size` is a non-negative integer;
- `file.sha256` is exactly 64 lowercase hex characters;
- `file.url` is http(s), never `file:`, `data:`, or a local path;
- `null` means "source did not provide"; `undefined`/omitted required fields are errors;
- a rejected record is not partially written; the previous row stays intact.

The host cannot guarantee **semantic** correctness: if the author maps a release date into
`version`, the value is still a valid string. That is why every source must have a preview and a
sample extraction before it is enabled, and why provenance is stored:

```text
version        <- tag_name
released.at    <- published_at
file.sha256    <- assets[0].digest
```

The preview is the author's responsibility; the type/format gate is the host's.

### Missing rules

- no `version` and no `released`: `Unknown`;
- no `file.digest`: fall back to platform ids, then size;
- date-only timestamps carry `precision = Day`;
- commit hashes are not artifact digests;
- no invented numeric ids from string keys.

### Persistence rule

The gateway accepts a list of `ObservedRelease` and persists only the selected one. A record that
fails validation is recorded as a diagnostic (`RejectedEvidence(field, reason)`) and never reaches
`UpdateStore.commit`. There is no separate "JS write path" into Room.

## File ownership

Expected refactor area:

```text
core/domain/model/installation/
core/domain/model/release/          (new)
core/domain/utils/UpdateVerdict.kt
core/domain/utils/VersionMath.kt    (read-only first)
core/data/local/db/entities/
core/data/local/db/dao/
core/data/local/db/migrations/
core/data/repository/InstalledAppsRepositoryImpl.kt
core/data/repository/InstalledReleaseBinding.kt
core/data/repository/ParkedInstallSettler.kt
core/data/mappers/
```

Do not touch UI or the JS runtime in Phase A. The download orchestration hand-off may be adapted at
the installed/pending snapshot boundary, but its flow does not change. UI only changes when `Unknown`
needs a visible state, in a separate change.

## Open decisions

1. Whether `ObservedRelease` needs a string `releaseKey`/`assetKey` in Phase A, or only in DB26.
2. Whether `UpdateDecision.reason` is persisted now or kept diagnostic-only.
3. How `Unknown` is presented in the Library: hidden, "check failed", or "needs attention".
4. Whether timestamp precision is persisted or recomputed from the raw string.
5. Final owner of DB26 after the DB25 stack and any other migration stack are merged.

Until 1-4 are decided, keep them out of the schema and out of the JS contract.

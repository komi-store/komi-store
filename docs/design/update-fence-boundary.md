# Update fence boundary

Status: required stacked pair. Merge the DB PR and the Main PR together. Neither is independently
shippable.

## PR A: database

Owns:

- `update_fences` table: `packageName` primary key, `revision` integer.
- Remove `updateStateRevision` from `installed_apps` and from every export from 26 on.
- DB26 schema JSON, `21 -> 26` and `25 -> 26` migrations.
- Backfill: an existing `installed_apps.updateStateRevision` becomes the initial fence revision;
  a fence row that already exists keeps the higher of the two, because a revision never moves
  backwards.
- The fence DAO contract below, and the migration/contract tests that pin it.

Must not change:

- `UpdateVerdict`, `UpdateGateway`, `UpdateStore` decision logic.
- `model/update/**`, `update/**` repository code.
- installation/pending semantics.

DB25 was never released: the `25 -> 26` path only serves local test builds, which is why its
backfill carries that column at all. Public databases come from DB21 and start with an empty
fence.

## PR B: main

Owns:

- `UpdateStore` reads the row and the fence revision in one transaction and commits through the
  same transaction.
- Every update-state write advances the fence through that store; no repository method writes the
  fence on its own.

Must not change:

- `update_fences` table shape, migrations, schema JSON.
- DB compatibility/conversion code.

## Shared seam

The only shared API is the fence DAO:

```kotlin
internal interface UpdateFenceDao {
    // 0 for a package with no fence; never creates a row.
    suspend fun revisionOf(packageName: String): Long

    // One compare-and-set. Creates the fence at revision 1 when the caller expected 0, advances an
    // existing fence only while it still holds expectedRevision, and never creates a row for a
    // non-zero expectation. Returns true when this caller won.
    suspend fun advance(packageName: String, expectedRevision: Long): Boolean

    // The install intent: an install fact invalidates in-flight checks without competing for a
    // revision it never read. Creates the row when it is missing.
    suspend fun advanceForInstall(packageName: String): Boolean

    // Removes the durable identity for a package.
    suspend fun delete(packageName: String)
}
```

PR A adds it and tests it against a real SQLite file. PR B consumes it; PR B writes no SQL for the
fence, and PR A reads no update decision.

### Who advances the fence

| Write | Path | Fence |
|---|---|---|
| Update check decision (known, unverified, unmatched) | `UpdateStore.commit`, one transaction with the row write | `advance` with the revision read in the snapshot |
| Install completion (`updateAppVersion`), full-row save (`updateApp`), targeted installed-version write | `UpdateStore.writeUpdateState`, one transaction with the row write | `advanceForInstall` |
| Identity backfill while judging evidence (installed digest, installed release publish time) | evidence code | none: it only fills missing provenance and must not invalidate the check that discovered it |
| `deleteInstalledApp` | `UpdateStore.delete`, one transaction | row and fence deleted together |

The revision lives in its own table so a full-row save can never carry a stale revision value into
the row it writes. It still advances the fence through the store, because an install or a pending
resolution changes the same state an in-flight check is about to overwrite.

## Merge rules

1. PR A merges first.
2. PR B is rebased on PR A and merges immediately after.
3. If PR B is not ready, PR A does not merge alone: an unused fence table plus a removed revision
   column is an incomplete schema change.
4. If PR A changes the table or the seam, PR B must rebase before review.
5. Combined gate is authoritative: both branches must pass together, not just individually.

## Review order

```text
1. PR A: schema, backfill, CAS contract, migration and rollback tests
2. PR B: fence consumption, CAS loss semantics, DB25 parity cases
3. Combined: main PR tests on the DB PR base
```

## Why this boundary

The revision fence is not a DB implementation detail and not a main-only abstraction. The DB PR
owns the durable identity and the one-statement contract; the main PR owns when that identity
advances and what a lost race means. Splitting at the table versus the write decision keeps the
schema review small and keeps the decision review free of SQL.

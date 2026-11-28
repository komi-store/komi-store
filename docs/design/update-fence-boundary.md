# Update fence boundary

Status: required stacked pair. Merge the DB PR and the Main PR together. Neither is independently
shippable.

## PR A: database

Owns:

- `update_fences` table: `packageName` primary key, `revision`.
- Remove `updateStateRevision` from `installed_apps`.
- DB26 schema JSON, `21 -> 26` and `25 -> 26` migrations.
- Backfill: an existing `installed_apps.updateStateRevision` becomes the initial fence revision.
- `UpdateFenceDao` with one CAS operation:
  `advance(packageName, expectedRevision): Int`.
- DB migration/contract tests.

Must not change:

- `UpdateVerdict`, `UpdateGateway`, `UpdateStore` decision logic.
- `model/update/**`, `update/**` repository code.
- installation/pending semantics.

## PR B: main

Owns:

- `UpdateStore` reads and advances the fence through `UpdateFenceDao`.
- All update-state writes, including `recordUnmatchedRelease`, use the same CAS.
- Port the 15 DB25 verdict cases:
  same-tag / same-release / filename rebuild / forced selection / unreadable installed file /
  timestamp and unknown-tag rules.
- Tests for every ported case.

Must not change:

- `update_fences` table shape, migrations, schema JSON.
- DB compatibility/conversion code.

## Shared seam

The only shared API is:

```kotlin
internal interface UpdateFenceDao {
    suspend fun revisionOf(packageName: String): Long?

    suspend fun advance(packageName: String, expectedRevision: Long): Int
}
```

PR A adds it. PR B consumes it. PR A does not call the update decision path; PR B does not write SQL
for the fence.

## Merge rules

1. PR A merges first.
2. PR B is rebased on PR A and merges immediately after.
3. If PR B is not ready, PR A does not merge alone: an unused fence table plus a removed revision
   column is an incomplete schema change.
4. If PR A changes the table, PR B must rebase before review.
5. Combined gate is authoritative: both branches must pass together, not just individually.

## Review order

```text
1. PR A: schema, backfill, CAS contract, migration tests
2. PR B: fence consumption, Unknown semantics, DB25 parity cases
3. Combined: main PR tests on the DB PR base
```

## Why this boundary

The revision fence is not a DB implementation detail and not a main-only abstraction. The DB PR
owns the durable identity; the main PR owns when that identity advances. Splitting at the table
versus the write decision keeps the schema review small and prevents full-row saves from ever
touching the fence.

# Database naming and schema management

Read this before adding or renaming a Room table, column, entity property, DAO method, codec, or migration.

## Authority

This file is the database naming and schema-management contract. If code and this document disagree, either fix the code or change this document in the same PR. Do not create an undocumented exception.

The contract covers active source, migrations, exported schemas, persistence codecs, and the current design docs. It does not rewrite archives or time-stamped review reports.

## Lifecycle

- A schema may be corrected in place only before it ships publicly. Keep the DB version, regenerate the exported schema with KSP, and do not add a `vN -> vN` migration.
- Once a schema ships, it is immutable. A rename or shape change requires a new DB version and an explicit migration.
- Never hand-edit exported JSON or its identity hash. The KSP export is the generated source of truth.
- Every supported source version needs an explicit path. Do not invent a migration path or a same-version merge.
- A schema change belongs to the DB PR. Main and UI PRs consume the shape and never add schema or migration files.
- Do not add a new DB version merely to avoid discarding unreleased test data. For an unreleased schema, recreate or back up the local test database.

## Compatibility and data safety

- Android and JVM share one schema and one set of migrations. Both platforms must open the same database file shape.
- Back up the database file set before a destructive action. A damaged database is backed up and reported, never silently deleted. A database that only storage keeps from opening (locked, full, not writable) stays as it is.
- A failed migration or import must leave the previous database usable, or report a recoverable failure with the backup path.
- Preserve NULL semantics. Never backfill a new field from a semantically different old field.
- A table rebuild must copy the declared columns from `PRAGMA table_info`; do not maintain a second hand-written column list.
- A fresh database and a migrated database must expose exactly the same column set.
- Recovery states are part of the contract: preparing, ready, recoverable, and blocked must stay distinguishable.

## Schema zones

Keep fields grouped by their writer and meaning:

- App identity and display fields.
- Installed build identity: installed tag, version, code, release/asset IDs, digest, publish time, and `boundAt`.
- Stored update-check snapshot: latest fields, update flag, check setting, and `updateCheckMetadataJson`.
- Pending install park: path, target tag/code, identity, digest, and `pendingInstallStartedAt`.
- `update_fences`: the durable compare-and-set revision, separate from the business row.

A write helper names the zone it owns. For example, `clearInstall` clears install and pending identity, not the stored update snapshot. Do not use a generic `clearState` that silently crosses zones.

## Columns

- `...Json` is a persisted JSON document. Qualify the owner: `updateCheckMetadataJson`, not `updateMetadataJson`. Never use bare `metadataJson`.
- `...At` is a point in time in epoch milliseconds: `boundAt`, `pendingInstallStartedAt`.
- `...VersionCode` is an integer build code. Do not shorten it to `Code`.
- `...Id` is an internal numeric identity from the source object: `installedReleaseId`, `latestAssetId`.
- `...Key` is a source-neutral opaque identity for a source without numeric IDs. Never fake a `Long` ID for a string key.
- Booleans are positive predicates with an explicit qualifier: `updateCheckEnabled`, `detectAssetRebuildsInRelease`. Avoid negative names and double negatives.
- `revision` is a monotonic compare-and-set value, not a count. Keep `update_fences.revision`.
- Tables are plural snake_case concepts: `update_fences`. Do not add a `tbl_` prefix.
- DAO verbs match the column concept: `clearUpdateCheckMetadata` clears `updateCheckMetadataJson`.

## IDs, keys, and versions

- Numeric `...Id` values are internal source-object identities. They are not a place to hash strings.
- A source without stable numeric identities uses an opaque `...Key` at the source boundary. Do not use `String.hashCode().toLong()` or any similar fabrication.
- A version tag is not a version code. Keep tag/name and integer code in separate fields with separate names.
- A count is a count. A monotonic CAS value is `revision`. A point in time is `...At`.
- When a future schema introduces string keys, old numeric IDs stay readable during the transition and are not silently discarded.

## JSON and codec contract

- A JSON column name describes the domain and the fact that it stores JSON. Payload keys are a separate wire contract.
- A column rename never renames payload keys such as `schemaVersion`, `availability`, `reason`, or `missing`.
- Codecs preserve unknown payload fields when the schema version is still readable. A newer writer must not destroy fields it does not understand.
- Codec and helper names include the domain: `UpdateCheckMetadataCodec` for `updateCheckMetadataJson`.
- Raw persistence JSON does not enter the domain model or the UI. Expose a typed result instead.

## Kotlin surface

- The entity property and the column name are identical. Use `@ColumnInfo(name = ...)` only to preserve a shipped historical name, and explain why with a short comment.
- A codec name and its column name refer to the same concept. Do not leave a generic `Metadata` name beside a qualified column.
- Public domain types do not depend on Room or SQLite types.

## Exception registry

These are the only acknowledged historical exceptions. New exceptions require an entry here and a removal or migration plan.

| Name | Status | Reason |
|---|---|---|
| `installedAt` | keep | Shipped DB21 timestamp name; do not rename in an unrelated change. |
| `lastCheckedAt` | keep | Shipped DB21 timestamp name. |
| `lastUpdatedAt` | keep | Shipped DB21 timestamp name. |
| `latestAssetSize` | keep | Shipped DB21 field name. |
| `updateStateRevision` | removed in DB26 | Moved to `update_fences.revision`; DB25 only. |
| `updateMetadataJson` | corrected in DB26 | Replaced by `updateCheckMetadataJson` while DB26 was unreleased. |
| `clearUpdateMetadata` | corrected in DB26 | Replaced by `clearUpdateCheckMetadata`. |

## Change workflow

1. Change the DB PR first: entity, migrations, DAO, repository call sites, tests, and KSP export.
2. Rebase the Main PR onto the new DB base, then update its field and codec references. Rebase the UI PR after Main.
3. Do not add schema files, migration files, or exported JSON to the Main or UI diff.
4. Record the schema change, compatibility path, backup behavior, and test evidence in the DB PR body.
5. Search active source for the old token. The expected count is zero.
6. Run the DB gate and the combined Main/UI gate. A build-only pass is not enough; migration and schema-contract tests are required.
7. Update this contract when a rule or exception changes. Do not edit archives or old review reports.

## Definition of done

- [ ] The name states the exact concept and its owner.
- [ ] Generic nouns are qualified.
- [ ] `At`, `VersionCode`, `Id`, `Key`, boolean, and JSON conventions are applied.
- [ ] The entity property equals the column name.
- [ ] The fresh DB and every migrated source DB expose the same column set.
- [ ] Data and NULL semantics survive the migration.
- [ ] Failure paths retain the previous database or expose a recoverable backup.
- [ ] Android and JVM both compile and pass their database tests.
- [ ] The exported schema is generated by KSP and the old token is absent from active source.
- [ ] If the schema shipped, there is a new version and an explicit migration.
- [ ] The Main and UI stacks are rebased, and both gates pass.
- [ ] The contract and PR body describe the change.

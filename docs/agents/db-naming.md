# Database naming

Read this before adding or renaming a Room table, column, entity property, DAO method, codec, or migration.

## Core rule

Name the concept, not the storage container. A name must state what the field holds and which domain owns it. Bare `metadata`, `data`, `info`, and `state` are not names.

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

## Kotlin surface

- The entity property and the column name are identical. Use `@ColumnInfo(name = ...)` only to preserve a shipped historical name, and explain why with a short comment.
- Codec and helper names include the domain: `UpdateCheckMetadataCodec` for `updateCheckMetadataJson`. Do not leave a generic `Metadata` name beside a qualified column.
- Payload keys are a separate wire contract. A column rename does not rename `schemaVersion`, `availability`, `reason`, or `missing`.

## Rename rules

- Correct a schema in place only while it is unreleased. Keep the DB version, regenerate the exported schema with KSP, and do not add a `vN -> vN` migration.
- Once a schema ships, a rename requires a new DB version and an explicit migration. Never hand-edit exported JSON or its identity hash.
- Do not rename historical columns during an unrelated schema correction. The acknowledged historical exceptions are `installedAt`, `lastCheckedAt`, `lastUpdatedAt`, and `latestAssetSize`.
- Update every active reference: entity, migrations, DAO, repository, tests, exported schema, and current docs. Leave archives and time-stamped review reports untouched.
- After a rename, `git grep` the old token in active source. Expected count is zero.

## DB26 decision

DB26 is the first unreleased schema with update evidence. It corrected:

```text
updateMetadataJson   -> updateCheckMetadataJson
clearUpdateMetadata  -> clearUpdateCheckMetadata
```

This was a pre-release shape correction, not DB27. The persisted JSON keys and `UpdateCheckResult` stayed unchanged.

## Checklist

- [ ] Does the name state the exact concept and its owner?
- [ ] Are generic nouns qualified?
- [ ] Are `At`, `VersionCode`, `Id`, `Key`, and boolean conventions applied?
- [ ] Does the entity property equal the column name?
- [ ] Are migrations, DAO, repository, tests, and the KSP schema updated?
- [ ] If the schema has shipped, is there a new version and an explicit migration?
- [ ] Is the old token absent from active source?

# Session ownership

This file is the boundary between the main refactor session and the database conversion session.
It exists so a forked DB session cannot silently edit update/UI logic.

## DB session owns

- `core/data/src/commonMain/kotlin/zed/rainxch/core/data/local/db/compat/**`
- `core/data/src/androidMain/kotlin/zed/rainxch/core/data/local/db/compat/**`
- `core/data/src/jvmMain/kotlin/zed/rainxch/core/data/local/db/compat/**`
- `core/data/src/commonMain/kotlin/zed/rainxch/core/data/local/db/migrations/**`
- `core/data/src/commonMain/kotlin/zed/rainxch/core/data/local/db/AppDatabase.kt`
- `core/data/src/androidMain/kotlin/zed/rainxch/core/data/local/db/initDatabase.kt`
- `core/data/src/jvmMain/kotlin/zed/rainxch/core/data/local/db/initDatabase.kt`
- DB schema JSON and migration/compatibility tests
- DB-only startup wiring in `androidApp` / `composeApp` hosts

## DB session must not modify

- `core/domain/src/commonMain/kotlin/zed/rainxch/core/domain/update/**`
- `core/domain/src/commonMain/kotlin/zed/rainxch/core/domain/model/update/**`
- `core/domain/src/commonMain/kotlin/zed/rainxch/core/domain/model/installation/**`
- `core/domain/src/commonMain/kotlin/zed/rainxch/core/domain/use_cases/SyncInstalledAppsUseCase.kt`
- `core/data/src/commonMain/kotlin/zed/rainxch/core/data/update/**`
- `core/data/src/commonMain/kotlin/zed/rainxch/core/data/repository/InstalledAppsRepositoryImpl.kt`
- `core/data/src/commonMain/kotlin/zed/rainxch/core/data/repository/ParkedInstallSettler.kt`
- `core/data/src/androidMain/kotlin/zed/rainxch/core/data/services/PackageEventReceiver.kt`
- any Compose screen, ViewModel, UI mapper, string, or stability baseline
- any JS/source module

The DB session may read these files. It may not edit them.

## Main session owns

- update evidence, verdict, gateway, store, outcome persistence
- install/pending/provenance logic
- UI/JS review boundaries and final PR split
- the design document

The main session treats DB conversion files as read-only unless a DB-scoped change is explicitly
requested. This prevents two sessions from editing the same file with different assumptions.

## Conflict rule

If a change needs a file owned by the other session, stop and report the exact file and reason.
Do not make the edit in the wrong session.

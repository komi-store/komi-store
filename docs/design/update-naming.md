# Update naming

Status: naming contract for the update check and install lifecycle. The renames that produced this
document are mechanical: behaviour, DB schema, SQL, and the persisted metadata JSON keep their old
values.

## Public vocabulary

Three names cover the update check. Do not introduce `Outcome`, `Judgement`, or `Detailed` variants
next to them.

| Name | Kind | Role |
|---|---|---|
| `UpdateCheckResult` | persisted result | What one check found: availability, reason, missing evidence, `isUpdateAvailable`. |
| `UpdateVerdict.Decision` | pure decision | The boolean verdict from evidence: `isUpdateAvailable`, `skipBecameStale`, `codesAlreadyMatch`, `deviceRunsMatchedRelease`. |
| `UpdateVerdict.Evidence` | decision input | Everything the verdict may look at, grouped into four roles. |

`UpdateCheckResult` and `UpdateVerdict.Decision` are not interchangeable. The verdict decides; the
result is what the repository returns and the store persists. Their field names stay as they are.

### Evidence roles

| Role | Meaning |
|---|---|
| `UpdateVerdict.InstalledRelease` | The build the device runs: tag, version code/name, publish time, release and asset identity. |
| `UpdateVerdict.StoredRelease` | The release the last check stored on the row, plus whether it was flagged as an update. |
| `UpdateVerdict.MatchedRelease` | The release and asset the current window resolved. |
| `UpdateVerdict.BoundRelease` | The installed file identity the row proves, when it was bound or confirmed by digest. |

`UpdateVerdict.Evidence` also carries `skippedTag`, `selfAttestedDigest`, `canReadInstalledFile`, and
`detectAssetRebuildsInRelease`. Those keep their names.

## Install lifecycle

The lifecycle uses four verbs.

| Verb | Surface | Meaning |
|---|---|---|
| `stageInstall` | `InstalledApp.stageInstall(...)` | Park the target identity of an install that has not landed yet. |
| `stageInstall` | `InstalledAppsRepository.stageInstall(...)`, `InstalledAppDao.stageInstall(...)` | Park a downloaded file and its target identity for the system installer. |
| `settleInstallFromSystem` | `InstalledApp.settleInstallFromSystem(...)` | The system reports that the parked target is on the device. |
| `settleInstallFromEvent` | `InstalledApp.settleInstallFromEvent(...)`, `InstalledAppsRepository.settleInstallFromEvent(...)` | A broadcast proves the parked file landed, even when the version fields did not move. |
| `clearInstall` | `InstalledApp.clearInstall()` | Drop the parked target identity without claiming an install. The caller clears the parked file path separately. |
| `observeExternalInstall` | `InstalledApp.observeExternalInstall(...)` | Adopt a build the store did not install. |

Unchanged lifecycle names: `confirmInstall`, `recordInstallHandoff`, and
`withSettledInstallIdentity`.

`PendingInstallNotifier.notifyPending` and `PendingInstallNotifier.clearPending` are notification
APIs, not install lifecycle, and keep their names. Every `pendingInstall*` field and
`isPendingInstall` keeps its name because they are row state.

## Internal to public

The left column is historical. Those names must not appear in production code, tests, or new docs.

| Internal name | Public name |
|---|---|
| `UpdateCheckOutcome` | `UpdateCheckResult` |
| `UpdateVerdict.Result` | `UpdateVerdict.Decision` |
| `UpdateVerdict.Installed` | `UpdateVerdict.InstalledRelease` |
| `UpdateVerdict.Stored` | `UpdateVerdict.StoredRelease` |
| `UpdateVerdict.Matched` | `UpdateVerdict.MatchedRelease` |
| `UpdateVerdict.Bound` | `UpdateVerdict.BoundRelease` |
| `Judgement` (gateway container) | `CheckEvaluation` |
| `storedOutcome()` | `storedResult()` |
| `getUpdateOutcome` | `getUpdateCheckResult` |
| `checkForUpdatesDetailed` | `checkForUpdatesResult` |
| `checkForUpdatesWithReleasesDetailed` | `checkForUpdatesWithReleasesResult` |
| `InstalledApp.markPending` | `InstalledApp.stageInstall` |
| `InstalledAppDao.markAwaitingInstall`, `InstalledAppsRepository.markAwaitingInstall` | `stageInstall` |
| `resolvePendingFromSystem` | `settleInstallFromSystem` |
| `resolvePendingFromProvenEvent` | `settleInstallFromEvent` |
| `InstalledAppsRepository.settlePendingInstallFromEvent` | `settleInstallFromEvent` |
| `InstalledApp.clearPending` | `InstalledApp.clearInstall` |
| `installedAfterPark` | `isInstalledAfterPark` |
| `installedAfterBinding` | `isInstalledAfterBinding` |
| `installReachedTarget` | `isInstallTargetReached` |

`CheckEvaluation` keeps the `verdict`, `gaps`, and `outcome` fields. It is the one-attempt container
between judging evidence and committing under the fence.

## Storage names that must not reach JS

Scripts see `ReleaseRecord` from the host and return it for mapping to `ObservedRelease`. They never
see row state or storage names.

| Storage name | Where it lives | Why it stays hidden |
|---|---|---|
| `pendingInstallStartedAt` | `installed_apps` column | Internal proof and expiry state, not a source fact. |
| `updateMetadataJson` | `installed_apps` column | Persisted `UpdateCheckResult`; the codec owns it. |
| `update_fences` | table | The write fence is concurrency control, not update evidence. |
| `revision` | `update_fences.revision` column | A compare-and-set token; never an update signal. |

The rest of the `pendingInstall*` family, `isPendingInstall`, and `boundAt` are equally internal. So
are the metadata JSON keys `schemaVersion`, `availability`, `reason`, and `missing`.

Frozen wire and enum values: `UpdateReason.VERSION_ADVANCED`, `UpdateReason.SAME_VERSION_REPUBLISHED`,
`UpdateReason.UP_TO_DATE`, `UpdateReason.INSUFFICIENT_EVIDENCE`; the `UpdateAvailability` type and its
`UpToDate`, `UpdateAvailable`, `Unknown` constants; the metadata JSON keys above; and every DB table
and column name including `update_fences.revision`.

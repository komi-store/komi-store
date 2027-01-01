# Update verdict: pure DAG, physical invariants and persistence ports

Update judgement lives in a pure, deterministic domain pipeline (`zed.rainxch.core.domain.update`)
surrounded by three narrow IO ports in `core:data` (`SourceObservationIngress`, `LocalProbePort`,
`UpdateStore`), orchestrated by `UpdateGateway`. Read this contract before changing release
comparison, rolling-slot handling, `skippedReleaseTag` behavior, local APK probing, or
`installed_apps` update state writes.

## Three-tier governance: physical invariants vs evolvable forms

To prevent both architectural drift and rigid workarounds, rules in this area are divided into
three tiers:

### Class A: immutable physical and structural invariants

Konsist (`UpdateVerdictCouplingRulesTest`) and unit tests enforce these invariants unconditionally:

1. **Pure verdict kernel (`core.domain.update`)**:
   - Except for `*Port` interfaces, files in `zed.rainxch.core.domain.update` import zero IO,
     network, database, DI, Android, or coroutine frameworks, declare zero `suspend` functions, and
     never read wall-clock APIs (`System.currentTimeMillis`, `Clock.System.now`).
   - Given identical `ObservationBatch`, `UpdateEvaluationInput`, and `LocalProbeResult`, the
     verdict is 100% deterministic.
2. **Strict unidirectional DAG (`L0 -> L1 -> L2 -> L3 -> L4`)**:
   - `L0` (`ObservationModels`, `VersionCoordinate`): normalized value models and coordinate math.
   - `L1` (`IngressGate`): untrusted raw-entry filtering, digest canonicalization, and structural
     admission into `ObservationBatch`.
   - `L2` (`ScopeNarrower`): multi-app asset ownership, variant pinning, channel filtering, and
     `effectiveSortTime` computation into `NarrowedContext`.
   - `L3` (`AtomicJudges`): independent `JudgeSignal` evaluators (`Veto`, `ProveUpdate`,
     `NeedsLocalProbe`, `Abstain`).
   - `L4` (`UpdateArbiter`): ordered signal composition, local-ahead advisory detection, and final
     `ArbiterDecision` output.
   - Lower layers never reference types or objects declared in higher layers.
3. **Zero cross-dimension comparison with local OS install time**:
   - `PackageInfo.lastUpdateTime` (`systemLastUpdateTimeMs`) reflects when the user installed a
     package on the device, not when upstream built or published a release.
   - `AtomicJudges` and `LocalAheadDetector` never compare `systemLastUpdateTimeMs` against remote
     `publishedAt`, `createdAt`, or `updatedAt` timestamps. `systemLastUpdateTimeMs` is permitted
     only as a local drift fence (`observedInstalledAt`) during on-disk APK byte probing.
4. **Rolling-slot time parity (`effectiveSortTime`)**:
   - Mutable rolling slots (`CI`, `nightly`, `rolling`, `continuous`, `canary`, `dev`, `latest`,
     etc., where `VersionCoordinate.isMutableRollingSlot == true`) frequently reuse a multi-year-old
     `release.publishedAt` while replacing assets in place.
   - Every stage that reads or persists a rolling slot's baseline timestamp (`ScopeNarrower`,
     `UpdateStore.commitKnown`, `UpdateGateway` claimed-install binding, and `DetailsViewModel`
     post-install persistence) must resolve `asset.updatedAt ?: asset.createdAt ?: release.publishedAt`.
5. **Non-resurrecting `skippedReleaseTag` and unproven same-tag safety**:
   - Fixed version tags (`!isMutableRollingSlot`): while the matched tag equals `skippedReleaseTag`
     (case-insensitive after prefix stripping), `judgePolicyAndSkip` unconditionally vetoes with
     `VetoKind.SKIPPED` and `computeSkipBecameStale` stays `false`, regardless of
     `detectAssetRebuildsInRelease`. Offline `InstalledApp.snapshotStillNamesNewerBuild` also
     returns `false` when `latestVersion` matches `skippedReleaseTag`. Fixed-tag skips clear only
     when upstream advances to a strictly newer coordinate in the same version system.
   - Mutable rolling tags (`isMutableRollingSlot`): a skip is superseded only when stored
     `latestReleasePublishedAt` is non-blank, `matched.effectiveSortTimeIso` is strictly after that
     baseline, and comparable asset build identity changed (or legacy rows lack asset identity
     columns while time strictly advanced). An empty baseline backfills the snapshot without
     resurrecting the skipped update.
   - For normal (non-rolling) version tags, `detectAssetRebuildsInRelease == false` blocks both
     in-place same-release rebuilds and delete-and-recreate same-tag rebuilds (`2.1 -> 2.1`);
     unbound same-tag fixed-version or Split APK hash mismatches abstain rather than issuing a
     hard veto so missing anchors do not mask valid timeline evidence, while bound multi-APK
     releases where the bound asset still exists in `release.assets` and filename version order
     did not advance never trigger false in-place rebuild updates. A stable tag offered to its own
     nightly (`nightly-2.7.1 -> 2.7.1`) is a new version, not a rebuild
     (`VersionMath.isRebuildCandidate`), and the timeline decides.
   - For mutable rolling tags (`nightly`, `latest`, `continuous`, etc.), updates always apply
     regardless of `detectAssetRebuildsInRelease` and never carry the rebuilt reason
     (`UpdateReason.SAME_VERSION_REPUBLISHED`): single-APK rolling checks verify file size (across
     all fetched installable assets including hashless variants) and digest before publish time,
     keeping updates offered whenever bytes are proven different even if remote timestamps did not
     change. This holds only when the offered tag is rolling too: a stable tag offered to a rolling
     install always has other bytes, so the timeline decides, and only a proven build time counts:
     the installed file found in the window, else the time recorded with the install. A back-filled
     time, the rolling release's first publish date and a higher release id prove nothing. Without a
     proven time it stays silent.
6. **Single persistence owner (`UpdateStore` + `UpdateFenceDao` CAS)**:
   - `UpdateStore` is the sole persistence owner for update-verdict mutations
     (`updateVersionInfo`, `setSkippedReleaseTag`) and `UpdateFenceDao` revision advances.
   - `feature:*` and `composeApp` never import `zed.rainxch.core.data.update.*`, `InstalledAppDao`,
     or `UpdateFenceDao`. ViewModels mutate skip/filter/channel settings through
     `InstalledAppsRepository`, which delegates to transactional `UpdateStore` commands that bump
     the per-package fence revision atomically. A filter, variant or channel change keeps the stored
     latest release until a check under the new setting succeeds, so a change made without a
     connection never hides a known update. It also writes `lastCheckedAt = 0`
     (`InstalledApp.isRecheckPending`): until a check answers, the Library's Update, Details and the
     workers look the release up again instead of using the stored one.

### Class B: evolvable engineering forms

These shapes are intentionally open to clean refactoring without ceremony:

- Splitting or reorganizing helper functions and files within the same DAG rank (`L0`..`L4`) once a
  file approaches the 800-line ceiling.
- Adding strongly typed fields to `ObservationModels`, new `VetoKind` / `UpdateReason` /
  `JudgeSignal` variants, or new atomic judges in `L3` when real forge metadata requires them.
- Adding first-class transactional command methods on `UpdateStore` when new user policy settings
  are introduced.

### Class C: anti-slop triggers (revise the contract at the source, never work around it)

Stop and revise the source model cleanly instead of shipping a workaround whenever you feel tempted
to write any of the following:

- Passing caller-origin booleans (`fromDetails`, `isManualSkipRefresh`, `forceTrustTag`) into
  `core.domain.update` so the pure arbiter behaves differently per UI caller.
- Packing extra fields into `String` delimiters, `Map<String, Any?>`, or JSON blobs just to avoid
  updating `UpdateEvaluationInput` or `ObservationModels`.
- Duplicating tag/digest/timestamp heuristics in `DetailsViewModel`, `AppsViewModel`, or
  `InstalledAppUpdates` instead of routing through the domain coordinate and store ports.
- Triggering a full network `checkForUpdates` right after `setSkippedReleaseTag(pkg, tag)` just to
  clear `isUpdateAvailable` (the DAO/Store transaction clears `isUpdateAvailable = 0` and advances
  the fence directly; only `unskip` needs a fresh check).

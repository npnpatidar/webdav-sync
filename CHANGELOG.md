# Changelog

All notable changes to WebDAV Sync are documented here.
The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and versions use [Semantic Versioning](https://semver.org/).

## [Unreleased]

### v0.8 Phase 8r — XFER-07 Slice S3a: opt-in engine write-ahead transfer journal recording (merged locally at `46d03f1`; pending docs commit/push/CI; **unreleased**, version remains `0.7.0`/10; v0.8.0 pending owner)

**Status:** merged into local development branch `feature/v1-webdav-sync` at `46d03f1` (**7 commits ahead of `origin/main` `1e3fa00`**; no local `main`) on `origin/main` docs `1e3fa00`. Commits: `35602e9` (`feat: add optional engine write-ahead journal recording`, `feat/v08-xfer07-s3a`) + `d31602a` (`fix: make journal trash intents durable and fail-closed`) + `32ea1bc` (`fix: verify prepared local trash names and fail safe on provider rename`, `feat/v08-xfer07-s3a-fix`), merge `46d03f1`. Version remains `0.7.0`/10; `v0.7.0` released 2026-12-31 at `fb1a215`; `v0.8.0` release pending owner. **Status: XFER-07 Partial — Slices S1 + S2 + S3a merged** (write-ahead journal recording for uploads, replace uploads, remote deletes, local deletes and expiry deletes; disabled by default; no replay/reconciliation/S2 completion merge yet; S3b/S4/S5/S6 remain). No build/deps/version/CI/scripts changes.

#### Added
- New `sync/TransferJournalRecorder.kt`: per-rule `start` loads journal and fresh generation via `Store.currentJournalGeneration` (negative sentinel fail-closed), invalidates generation-binding/disabled/missing rules, marks stale ACTIVE runs INTERRUPTED, creates a fresh ACTIVE run and prunes with a reserved slot; `beginIntent` durably persists `IN_FLIGHT`/`REMOTE_TRASH_INTENT` before side effects fail-closed on store/schema/cap/generation/prior protected conflict; `updateStage` transitions `REMOTE_TRASH_INTENT → REMOTE_TRASHED → IN_FLIGHT`; `recordOutcome` writes `VERIFIED_DONE` before engine record merge; `recordFailure` allows only `FAILED`/`AMBIGUOUS` with allowlisted error class incl. `clearBackupRef`; `recordIntegrityMarker`; `finish` sets statuses and trims current-run `VERIFIED_DONE`/`INTEGRITY_MARKER` entries only after clean successful record merge, while paused/cancelled/error/safety-blocked/failed-commit/interrupted runs retain entries.
- `EngineDeps.journalStore: TransferJournalStore? = null` default disabled (productionDeps stays null/disabled, documented); `EngineDeps.journalHooks` test-only.
- `SyncEngine` write-ahead intents/outcomes for uploads, replace uploads (strong ETag and trash fallback), remote deletes, local deletes and expiry deletes; precomputed durable remote/local trash destinations are persisted in the intent before MOVE/rename and reused by the actual moves (encrypted refs, reservation cleanup, conflict fail-safe); local provider auto-rename/collision suffix mismatch fails safe (see Fixed). Records continue through the existing engine merge/committer/S5 path with `onRecordMerge` observation only; no S2 completion merging/recovery in S3a; trim happens only after engine merge/S5 token commit.
- Privacy allowlist: sizes/mtimes/SHA-256/printable ETag/logical paths/refs only; no URLs/credentials/secrets/bodies/approvals; redacted `toString`; journal/archive/debug exclusion. New `TransferJournalEngineTest` 69 tests (3.384 s), support `EngineTestSupport.kt`.

#### Changed / Fixed
- `d31602a` P1 fixes: outcome-write failure followed by failure handler could transition durable `IN_FLIGHT → FAILED` on a recovered store, contradicting the last-intent contract (tests masked it) → outcome-failure tracking blocks `recordFailure` overwrite, leaving durable intent; `start()` never pruned bounds so after 8 retained runs the 9th ACTIVE header was rejected `CAP_EXCEEDED` and the journal stuck/fail-closed every mutation → start pre-prune/reserved slot/post-prune/fail-closed protected cap; pre-MOVE/delete trash references were not durable for replace-upload/delete-remote/delete-local/expiry intents (null `backupRef`; crash after side effect before `REMOTE_TRASHED`/outcome unrecoverable due timestamp/random/encrypted trash names) → precomputed durable remote/local trash destinations persisted in intent before MOVE/rename and reused by actual moves.
- `d31602a` P2 fixes: finish load failure fail-open trim → fail-closed no trim/status; broad prior-run protection (different actions/`VERIFIED_DONE` overwritten) → any non-evictable same rule/path protected regardless of action incl. `VERIFIED_DONE`; invalid supplied `backupRef` sanitize/drop → reject/omitted preserves existing; replace-upload stale record localHash snapshot → current local hash snapshot; unbounded knownStages/failed-write maps → bounded and cleared; post-side-effect outcome failure skipped quota/hash bookkeeping → verified side effect spends quota/caches hash; failed record merge zero errors marked FINISHED → `INTERRUPTED` retaining entries; disabled parity; prior-run protection transaction; expanded crash matrices (sealed ACTIVE/S5 commit+trim/outcome PUT count/no-journal scope boundaries/privacy).
- `32ea1bc` P1 fix (local provider auto-rename/collision suffix mismatch): `prepareLocalTrashName` fails closed on listing errors; prepared move lock revalidates strict listing/target absent/source present; exact target verified after rename; mismatch attempts restore original path (restore success → `FAILED` backupRef cleared; restore failure → protected `AMBIGUOUS` with actual safe suffixed trash ref; records/tombstones never advanced/data preserved); copy fallback rejects provider-renamed copies; recorder `recordFailure clearBackupRef`; remote prepared move pre-move/conflict failures clear never-created backupRef, transport ambiguous keeps ref, KDoc 4 attempts exact/no retry; tests.

#### Limits
- S3a records/recovery-ready state only — no replay/reconciliation/S2 `applyJournalCompletions` merge yet (S3b).
- Downloads, conflict-copy, restore, explicit `resolveConflicts`, temp-sidecar-spool cleanup and `pendingCleanup` header are not journaled yet (S4/S5).
- Journal disabled by default (`EngineDeps.journalStore = null`, productionDeps remains null/disabled); production enablement/storage wiring owner decision; retention/TTL confirmation and recovery UX owner decisions pending.
- No recovery of INTERRUPTED/AMBIGUOUS/REMOTE_TRASHED entries yet; pre-existing pending entries can block new intents fail-closed until S3b; expiry has no `backupRef`.
- Final quick delta no P0/P1 with minor P2 notes: `recordFailure` sanitizes supplied `backupRef` before `clearBackupRef`; KDoc minor; coverage gaps for remote transport keep-ref/copy-fallback rename/recorder clearBackupRef unit; DELETE_REMOTE transport failure recorded `FAILED` not `AMBIGUOUS` though ref is preserved; no docs changes in code commits.

#### Tests / Review
- Combined live-rclone verification on merged `46d03f1` passed (`/tmp/opencode/v08-phase2j-live.log`, `EXIT:0`, BUILD SUCCESSFUL): **2091 total = 2089 passed + 2 skipped, 0 failures/errors, 102 suites**; skipped = `LiveWebDavTest` precondition (4 pass + 1 skip) + `LiveSyncCollectionTest` 1 skip (dedicated env absent); lint debug+release clean (6 pre-existing hints); debug+androidTest APKs built; main XML total 350.68 s.
- Delta vs base `1e3fa00` 2007/100 live (2005 pass + 2 skip): **+84 tests/+2 suites** = XFER-07 S3a **+69 tests/+1 suite** — new `TransferJournalEngineTest` 69 (3.384 s); DAV-07 L2 +15/+1 (new `DavLockCapabilityTest` 13 at 121.620 s, `ConfigArchiveTest` 47→48 at 51.989 s, `ServerSettingsUiHelpersTest` 15→16 at 0.182 s).
- Worktree final `v08-xfer07-s3a-fix` `32ea1bc`: 101 suites / 2076 total = 2070 passed + 6 skipped (`/tmp/opencode/v08-xfer07-s3a-fix.log`; XML 203.52 s).
- Reviews: 3 specialist reviews (data-safety/design, implementation, tests/docs) no P0; P1s/P2s fixed `d31602a`; local provider auto-rename P1 found in delta fixed `32ea1bc`; final quick delta no P0/P1 (minor P2 notes above; `REVIEW.md` §50).

### v0.8 Phase 8s — DAV-07 L2: persisted advisory lock capabilities, root capability parsing and probe fallback (merged locally at `5c17762`; pending docs commit/push/CI; **unreleased**, version remains `0.7.0`/10; v0.8.0 pending owner)

**Status:** merged into local development branch `feature/v1-webdav-sync` at `5c17762` (**7 commits ahead of `origin/main` `1e3fa00`**; no local `main`) on `origin/main` docs `1e3fa00`. Commits: `d7fece3` (`feat: persist lock capabilities and report advisory lock support`, `feat/v08-dav07-l2`) + `4fb19eb` (`fix: harden lock capability parsing and fallback handling`, `feat/v08-dav07-l2-fix`), merge `5c17762`. Version remains `0.7.0`/10; `v0.7.0` released 2026-12-31 at `fb1a215`; `v0.8.0` release pending owner. **Status: DAV-07 Research/L1+L2 capability layer** — advisory lock capability reporting/persistence/UI/probe only; no engine lock acquisition, client LOCK/UNLOCK, rule opt-in toggle, lease persistence or active lock detail; engine coordination research/deferred owner go/no-go pending. No build/deps/version/CI/scripts changes.

#### Added
- `ServerCapabilities` tri-state persisted `exclusiveWriteLockSupported`, `sharedWriteLockSupported`, `lockDiscoverySupported` (`Boolean?`, null = unknown/legacy/not probed) with derived fail-closed `lockCoordinationSupported = unlockSupported && lockDiscoverySupported == true && exclusiveWriteLockSupported == true`; existing `lockSupported`/`unlockSupported` unchanged; compatibility constructors/copy overloads.
- Custom `ServerCapabilities` serializer: persists normalized derived `lockCoordinationSupported`, ignores forged input and recomputes on decode, rejects explicit null/non-boolean values with `SerializationException`, handles legacy missing fields as null/false, and omits nullable fields on encode (`@EncodeDefault(NEVER)`).
- `PropfindParser.RootCapabilityProps` strict lock booleans + malformed flags via `DavLock` multistatus parsers (root href), loose legacy `supportedLockScopes` retained; `DavLock.supportsSharedWriteLock`.
- `WebDavClient.probeCapabilities` requests `<lockdiscovery/>`; strict 2xx valid property returns true including zero active locks; 404/absent/malformed false; null only when root props unavailable; notes state advisory-only scopes/discovery and "not used by sync engine"; no tokens/hrefs/active locks persisted; probe non-mutating/bounded/no LOCK; rclone noncompliant 404/bare tokens → coordination false.
- `ConfigArchive` validation/round-trip for strict lock fields/legacy defaults/corrupt rejection; `ServerSettingsUi` sanitized "Locking (advisory)" capability section, recommendations and sanitized share wording, dialog dynamic; quota/checksum/sync-collection lines unchanged.
- New `DavLockCapabilityTest` 13 tests (121.620 s; includes 120.18 s non-retry wait test); changed `ConfigArchiveTest` 47→48 (51.989 s), `ServerSettingsUiHelpersTest` 15→16 (0.182 s), `ServerCapabilitiesTest` 16 (0.633 s) and `WebDavClientConformanceTest` 13 (0.569 s) counts unchanged, support `EngineTestSupport.kt`.

#### Changed / Fixed
- `4fb19eb` P2 fixes: strict persisted booleans via non-null `JsonElement` sentinel fields distinguishing legacy missing vs explicit JSON null (explicit null/strings/numbers/objects/arrays rejected; nullable fields omitted on encode `@EncodeDefault(NEVER)`); unreachable/tautological coordination guard removed with document serializer guarantee + honest forged-normalization tests; recommendation ordering prioritizes derived full coordination/`anyLockingAdvertised` so forged `lockSupported=false` with true prerequisites reports full coordination rather than "does not advertise locking"; Depth-1/large malformed multistatus root-only bounded XML isolation preserving root namespace declarations so >256 siblings/>256 KiB/malformed siblings no longer degrade valid root lock flags; one-time legacy PROPFIND body fallback on HTTP 400/405/501 at each depth without `<lockdiscovery/>` preserving quota/ETag/legacy results with strict lock fields null/unknown/static note, no retry for 401/403/429/5xx/redirect/network/cancel; tests.

#### Limits
- No engine lock acquisition/client LOCK-UNLOCK/rule opt-in toggle/lease persistence/active lock detail; engine coordination research/deferred owner go/no-go pending; no shared/collection engine locks.
- No live compliant lock server verified (rclone v1.76.1 non-compliant: 404 lockdiscovery/bare tokens/201 existing LOCK); advertised-vs-verified capability is fail-safe; compatibility fallback leaves strict lock fields unknown.
- Delta verification found no P0/P1 with minor P2 notes: no dedicated oversized isolated-root probe test; fallback non-retry matrix missing explicit redirect/cancel (though code/other tests cover); `legacyFallbackCode` recorded only when legacy probe succeeds; no docs changes in code commits.

#### Tests / Review
- Combined live-rclone verification on merged `46d03f1` passed (`/tmp/opencode/v08-phase2j-live.log`, `EXIT:0`, BUILD SUCCESSFUL): **2091 total = 2089 passed + 2 skipped, 0 failures/errors, 102 suites**; main XML total 350.68 s; lint debug+release clean (6 pre-existing hints); debug+androidTest APKs built.
- Delta vs base `1e3fa00` 2007/100 live (2005 pass + 2 skip): DAV-07 L2 **+15 tests/+1 suite** = new `DavLockCapabilityTest` 13 (121.620 s), `ConfigArchiveTest` 47→48 (51.989 s), `ServerSettingsUiHelpersTest` 15→16 (0.182 s); XFER-07 S3a +69/+1 (`TransferJournalEngineTest` 69 at 3.384 s).
- Worktree final `v08-dav07-l2-fix` `4fb19eb`: 101 suites / 2022 total = 2016 passed + 6 skipped (`/tmp/opencode/v08-dav07-l2-fix.log`; XML 479.16 s).
- Reviews: 3 specialist reviews (spec/data-safety, implementation, tests/docs) no P0/P1 code; docs-accuracy P1 (live-env pass/skip delta caveat) documented; P2s fixed `4fb19eb`; delta verification no P0/P1 (minor P2 notes above; `REVIEW.md` §51).

### Historical v0.8 Phase 8q — ARCH-03 Slice B2: sequential job-stage executor and RuleRecordCommitter wiring (merged locally at `56f09c5`; pending docs commit/push/CI; **unreleased**, version remains `0.7.0`/10; v0.8.0 pending owner)

**Status:** merged into local development branch `feature/v1-webdav-sync` at `56f09c5` (**4 commits ahead of `origin/main` `0349a82`**; no local `main`) on `origin/main` docs `0349a82`. Commits: `1843999` (`refactor: drive engine phases through sequential job executor`, `feat/v08-arch03-b2`) + `8bdcf44` (`fix: harden B2 conflict, validation and progress boundaries`) + `9315799` (`fix: correct expiry stop boundary and paused conflict phase`, `feat/v08-arch03-b2-fix`), merge `56f09c5`. Version remains `0.7.0`/10; `v0.7.0` released 2026-12-31 at `fb1a215`; `v0.8.0` release pending owner. **Status: ARCH-03 Partial — Slice A + B1 + B2 merged** (sequential job-stage executor and `RuleRecordCommitter` wiring; workers hardcoded 1 upload/1 download; no settings/parallel/Models/UI changes; Slice C/D v0.9 remain). No build/deps/version/CI/scripts changes.

#### Added
- New `sync/RuleJobExecutor.kt` wrapping existing `JobScheduler` with hardcoded 1 upload / 1 download workers (`FailurePolicy.FAIL_FAST` only for escaping stage/hook/cancel errors; per-action failures are caught inside engine handlers and continue) and driving the existing sequential engine phases through canonical `AtomicJobGroup`s built per planned path via `JobStages.forKind`, preserving Planner order and duplicate paths.
- Canonical phase mappings: uploads `PREFLIGHT→UPLOAD` (`uploadFile` verify inside)→`VERIFY_UPLOAD` no-op→`COMMIT`; downloads/replace downloads `PREFLIGHT` guards + atomic `downloadFile` inside `DOWNLOAD`/`PROMOTE_LOCAL` + `COMMIT` (replace backup/promote inside atomic download); replace uploads `PREFLIGHT` verify/stop, `TRASH_REMOTE` fallback, `UPLOAD→VERIFY_UPLOAD→COMMIT` non-stoppable after trash; deletes `PREFLIGHT` baseline/root/hash safety, `VERIFY_BASELINE`, `TRASH`, `COMMIT` after verified trash; conflicts integrity/non-keep-both resolved/skip/fail/committed/deferred marking only on actual outcome, stopped-before-copy kept in unresolved/log/protected, keep-both `COPY_LOCAL→UPLOAD→COMMIT_COPY` commits copy record then safe deferred restore/`PROMOTE_LOCAL→COMMIT`; expiry fresh `PREFLIGHT` rule/provider/root, `VERIFY_BASELINE` protected/other-rule/hash, `DELETE_LOCAL` + tombstone, halt skips remaining groups without hooks. Canonical stage no-op stubs documented for C/D.
- Fail-closed PathKey construction bound to account/root/local identity; invalid remote path/root/local identity throw; distinct scopes preserved; `extraPaths` use same binding and fail closed when >15; groups pre-validated before scheduler/stages/hooks (no hooks on invalid plans).
- Stage-index-aware stop boundaries: ordinary actions stop before `PREFLIGHT` (atomic action body once started); conflicts boundaries `{0,5,7}` (COPY_LOCAL start, copy commit safe boundary, restore start) with deferred restore safe stop after `COMMIT_COPY`; expiry boundaries `{0,2}` (delete boundary) with final `shouldStop` before `fs.delete`; `COMMIT` index is not a stop point. `observeControl` side effects deferred past non-stoppable stages; pause/cancel progress phase guarded (`stopReason==null`) so CONFLICT phase cannot overwrite paused progress.
- Escaping non-cancel stage/hook failure persists completed records/removals/tombstones `NonCancellable` before rethrow without S5 listing advance; cancellation partial merge `NonCancellable`; expiry halt skips remaining groups without hooks; remote trash naming+MOVE serialized per trash-directory mutex cleared with local mutexes; per-phase action maps `ConcurrentHashMap`; thread-safe `RuleRunList`/`RuleRunSet`/`RuleRunMap` wrapper semantics and read-only snapshots; `@Volatile` `testSchedulerHooks`.
- New `Arch03B2EquivalenceTest` (30 tests, 3.918 s): explicit golden/expected logs/diagnostics/metrics/records/summary/progress for replace/delete/expiry/encrypted/remote-verify/safety/pause/sync-collection incremental/fallback/removal atomic rejection; stage-boundary injection upload/replace/delete-remote/delete-local/expiry/conflict-copy failure/restore failure; multi-path hook-failure partial persistence; pause-per-action progress; executor order/1-1 rejection/validation/scope binding/extraPaths/downloadWorkers/10k plan; guarded collections.
- Changed `RuleRecordCommitterTest` 15→19 (+4, 0.089 s): commitBatch failure/cancel/pending retention/hash-only rejection/etc.

#### Changed / Fixed
- `RuleRecordCommitter` wired into engine: `commitBatch(records, overrideCommit)` records-only forced merge callback including empty batches for prune/tombstone/baseline refresh (no hash flush); `flushHashOnly()` independent and never retries failed records; one committer per rule run with no auto-flush mid-run preserving persistence timing/write counts; non-S5 merges via `Store.updateSyncedIfRule`; S5 merges via single callback `commitSyncListingAndSyncedIfRule` preserving atomic listing+records; fresh rule/identity/account/opt-in rechecks/rejection unchanged; `HashCacheSession` checkpoints/flushes via committer hash queue under same mutex; `mergeRuleRecords` null-committer fallback retained; planning-time `deps.store.updateSynced` stale-filter prune and explicit `resolveConflicts` direct Store writes unchanged.
- `8bdcf44` review fixes: conflict handled mark only on actual resolution/skip/fail/copy commit/deferral (stopped-before-copy remains unresolved/log/protected); `runPhase` validation errors fail closed (`JobValidationException`) with no stages/S5 advance; no lossy PathKey fallback (invalid path/root/local identity throw, distinct scopes preserved, extras same binding); stage-index-aware scheduler control alignment matching base loops stop before PREFLIGHT/conflict post-copy defer/expiry pre-delete, no extra post-preflight stops/premature `observeControl` side effects; escaping failure persists completed records/removals/tombstones `NonCancellable` before rethrow no S5 advance; expiry halt skips remaining groups without hooks; RuleRunList/Set bulk mutations complete, RuleRunMap views fail-closed read-only snapshots, phase-local `ConcurrentHashMap`s, `@Volatile` test hooks; KDoc corrected; explicit golden expected values + expanded failure injection/committer/executor tests.
- `9315799` delta fixes: expiry pre-delete boundary off-by-one `{0,3}`→`{0,2}` (pause after VERIFY/before DELETE no longer masked/deleted) with final `shouldStop` before `fs.delete`; paused progress no longer overwritten by CONFLICT phase (guard `enterPhase` with `stopReason==null`); `extraPaths` >15 fail-closed instead of `.take` truncation; blank `localTreeUri` invalid; `runPhase` pre-validates before scheduler/no hooks on invalid; `RuleRunList.addAll` index validation; tests; final quick delta no P0/P1/P2.

#### Limits
- ARCH-03 Slice A+B1+B2 sequential only: workers hardcoded 1 upload/1 download, default sequential, no settings/parallel UI/Models changes, no observable sequential behavior change, no Compose/device tests.
- `RuleJobExecutor` directly constructs canonical groups (`JobGraphBuilder` rejects duplicate paths/lacks dynamic fields/conflict-copy names/encrypted folder caches/late conflicts); conflict-copy runtime path key not scheduler-lock-covered (B2 sequential only).
- Deferred C/D: parallel worker pools, settings/UI, fail-fast policy, per-call retry attribution; `ensureLocalDir`/`ensureRemoteDir` compound check-then-act and `RuleRunMap` cross-key/phase-local states need single-flight/pre-creation before >1 workers; diagnostics/progress/bandwidth/remote-client parallel hardening; canonical stage no-op stub mappings documented.
- Owner decisions pending (research `/tmp/opencode/arch03-xfer01-research.md`, 344 lines): default concurrency keep 1/1 opt-in vs 2/2 default, global vs per-rule concurrency UI, thermal/battery policy, failure policy (`CONTINUE` default recommended), Digest/dispatcher clamp, archive schema, parallel scope uploads/downloads only vs deletes, AUTH breaker, and v0.8 cut A+B vs C+D.

#### Tests / Review
- Combined live-rclone verification on merged `56f09c5` passed (`/tmp/opencode/v08-phase2i-live.log`, `EXIT:0`, BUILD SUCCESSFUL): **2007 total = 2005 passed + 2 skipped, 0 failures/errors, 100 suites**; skipped = `LiveWebDavTest` precondition (4 pass + 1 skip) + `LiveSyncCollectionTest` 1 skip (dedicated env absent); lint debug+release clean (6 pre-existing hints); debug+androidTest APKs built; main XML total 253.98 s.
- Delta vs base `0349a82` 1973/99 live (1971 pass + 2 skip): **+34 tests/+1 suite** — new `Arch03B2EquivalenceTest` 30 (3.918 s), changed `RuleRecordCommitterTest` 15→19 (+4, 0.089 s).
- Worktree final `v08-arch03-b2-fix` `9315799`: 98 suites / 1997 total = 1992 passed + 5 skipped (`/tmp/opencode/v08-arch03-b2-fix.log`); initial B2 `1843999`: 98 suites / 1978 total = 1973 passed + 5 skipped.
- Reviews: 3 specialist reviews (data-safety/design, implementation, tests/docs) no P0; P1s/P2s fixed `8bdcf44`; delta found two remaining P1s + P2s fixed `9315799`; final quick delta no P0/P1/P2 (all P2 notes addressed; `REVIEW.md` §49).

### Historical v0.8 Phase 8p — DAV-02 Slice S6: incremental sync UI, help and capability wording (merged locally at `22323f9`; pending docs commit/push/CI; **unreleased**, version remains `0.7.0`/10; v0.8.0 pending owner)

**Status:** merged into local development branch `feature/v1-webdav-sync` at `22323f9` (**3 commits ahead of `origin/main` `405ee98`**; no local `main`) on `origin/main` docs `405ee98`. Commits: `83404fe` (`feat: add incremental sync UI and capability wording`, `feat/v08-dav02-s6`) + `3375875` (`fix: refine incremental sync copy and live test skipping`, `feat/v08-dav02-s6-fix`), merge `22323f9`. Version remains `0.7.0`/10; `v0.7.0` released 2026-12-31 at `fb1a215`; `v0.8.0` release pending owner. **Status: DAV-02 Done-with-limits/Partial — S1–S6 delivered** (protocol/parser, pure snapshot/merge, persistence/atomic commit, REPORT transport, engine opt-in flow, experimental UI/help/capability wording/live skip; default opt-in off; owner decisions pending exposure/help/trust/templates/fallback notes). No build/deps/version/CI/scripts changes.

#### Added
- New pure `ui/SyncCollectionUi.kt` copy/state helpers: `TITLE` `Remote listing`, toggle `Incremental sync (sync-collection, experimental)` subtitle limited to unsupported-protocol/token/response/404 fallbacks; `HELP_TEXT` 1598 chars and `TRUST_WARNING` 548 chars covering RFC 6578 `REPORT sync-collection`/`DAV:sync-token`, advertised-only server requirement, no REPORT during Test connection, automatic full-listing fallback on unsupported protocols/responses/stale 24 h/50 reports/7 d/clock rollback (auth/rate/5xx/network fail normally), bounded paging, full-listing confirmation for removals before local propagation, REPORT never deletes remote, device-local non-exported state cleared on toggle change keeping records, experimental compatibility warning; chip `Incremental listing (sync-collection)` only enabled, inspector `Remote listing` always shows mode/off, conditions/review summaries, initial/candidate/template helpers.
- Rule form (conditions section): heading semantics `Remote listing` + `SwitchRow` (`Role.Switch`, 48 dp) default off in create/edit/wizard, state preserved across snapshot/dirty/save/rebind/reset; canonical save passes `updateSyncCollection=true` while legacy `FormPreservation.preserveRuleSchedulingFields` keeps stored value; templates preserve user choice/default off (`RuleTemplatesUi` KDoc only, no template matching change); rule card chip only enabled; inspector row always present; conditions/review summaries include effective mode.
- Capability report/share wording: `sync-collection: Advertised (not verified) — used when per-rule Incremental sync is enabled; protocol, token, response and 404 fallbacks use full listings, while hard HTTP and network errors surface normally`; not-advertised line `full folder listings are used; per-rule Incremental sync skips token and REPORT requests`; recommendation aligned; quota/lock/checksum lines unchanged; share/copy remain sanitized booleans/static only with no URLs/tokens/paths/credentials; probe/Test connection unchanged, no automatic REPORT/no capability verification.
- New `LiveSyncCollectionTest` (1 test, skipped by default): dedicated env vars `WEBDAV_TEST_SYNC_COLLECTION_URL`, `_USER`, `_PASSWORD` separate from `LiveWebDavTest`; read-only token PROPFIND + REPORT smoke; skips only env absent/token `PROPERTY_UNSUPPORTED`/REPORT `UNSUPPORTED_PROTOCOL`/HTTP 405/501, fails malformed/invalid token/parse/protocol/other fallback; no URL/username/password/token/path logs; rclone unsupported skip preserved; not compliance proof and only unchanged `SyncLevel.ONE`.
- `SyncCollectionConformanceTest` updated stale header/comments (S4 transport/S5 engine) and added small `WebDavClient` MockWebServer transport checks for exact REPORT body/Depth/Content-Type/path, initial and removed shapes, and no DELETE (2 REPORTs). New `SyncCollectionUiTest` 6; changed `ServerSettingsUiHelpersTest` 14→15, `SyncPresentationTest` 29→30.

#### Changed / Fixed
- `3375875` copy accuracy/UX P2 fixes: fallback limited to protocol/token/response/404 cases; hard auth 401/non-token 403/429/5xx/network/IO surface as normal sync errors; unknown capability attempts REPORT/token vs advertised false skips; clean fallback/removal confirmation baseline rebuild vs abnormal old state retained; capability line avoids nested parens/overclaim; not-advertised/recommendation/share wording aligned sanitized; removed dead test-only helpers (`toggleSummary`/`formDirty`/`resetValue`/`rebindValue`/`RuleToggleDraft`/`draftFor`/`rebindDraft`); stale Models/SyncListingState KDoc updated; `LiveSyncCollectionTest` skip/fail matrix tightened; `SyncPresentationTest` names/comments accurate (chip/inspector only enabled wording).
- P1 UX review fix: branch docs were absent/stale relative to target `405ee98`; resolved by merging onto main preserving S5 docs and adding this S6 docs commit.

#### Limits
- Experimental per-rule toggle default off; owner decisions pending: visible experimental toggle per rule vs advanced/feature-flag placement, final wording/trust presentation, templates own switch vs preserve choice only, fallback notes beyond logs/notifications, no live compliant server/Compose/device tests, capability advertised-not-verified/no automatic REPORT probe; default off preserves existing behavior.
- No live compliant RFC 6578 server verified (rclone lacks REPORT; dedicated env absent skips; MockWebServer/raw OkHttp/fakes remain primary); `LiveSyncCollectionTest` is a smoke test only, not compliance proof, and covers only unchanged `SyncLevel.ONE`; no Compose/device UI tests.
- Fallback limited to unsupported protocols/token/response/404 cases; hard 401/non-token 403/429/5xx/network/IO surface as normal sync errors; unknown capability attempts REPORT/token while advertised false skips; clean fallback/removal confirmation rebuilds baseline with fresh token atomically while abnormal runs retain old state/token; tokens/paths not logged/shared/archived; `origin` internally derived; conflict resolution full PROPFIND; REPORT/token cancellation predicate-only mid-socket limitation; capability explicitly false profiles full-listing + old state retained; capability advertised-not-verified/no automatic REPORT probe; no capability verification.
- Delta verification minor copy precision P2 notes: summary unqualified automatic fallback, 507-limit nuance, inspector row wording comments.

#### Tests / Review
- Combined live-rclone verification on merged `22323f9` passed (`/tmp/opencode/v08-phase2h-live.log`, `EXIT:0`, BUILD SUCCESSFUL): **1973 total = 1971 passed + 2 skipped, 0 failures/errors, 99 suites**; skipped = `LiveWebDavTest` precondition (4 pass + 1 skip) + `LiveSyncCollectionTest` 1 skip (dedicated env absent); lint debug+release clean (6 pre-existing hints); debug+androidTest APKs built; main XML total 249.38 s.
- Delta vs base `405ee98` 1963/97 live (1962 pass + 1 skip): **+10 tests/+2 suites** — new `SyncCollectionUiTest` 6 (0.002 s), new `LiveSyncCollectionTest` 1 skipped (0.006 s), `ServerSettingsUiHelpersTest` 14→15 (+1, 0.255 s), `SyncPresentationTest` 29→30 (+1, 0.036 s), `SyncCollectionConformanceTest` 9→10 (+1, 0.452 s).
- Worktree final `v08-dav02-s6-fix` `3375875`: 99 suites / 1973 total = 1967 passed + 6 skipped (`/tmp/opencode/v08-dav02-s6-fix.log`); initial S6 `83404fe` same test counts (copy/doc changes only in fix). 3 specialist reviews (UX/design/data-safety, implementation, tests/docs) no P0/P1 code; P1 UX branch docs stale resolved by merge; P2s fixed `3375875`; delta verification no P0/P1 (minor P2 notes above; `REVIEW.md` §48).

### Historical v0.8 Phase 8o — DAV-02 Slice S5: opt-in sync-collection engine flow (merged locally at `0326321`; pending docs commit/push/CI; **unreleased**, version remains `0.7.0`/10; v0.8.0 pending owner)

**Status:** merged into local development branch `feature/v1-webdav-sync` at `0326321` (**3 commits ahead of `origin/main` `629a130`**; no local `main`) on `origin/main` docs `629a130`. Commits: `969670d` (`feat: wire opt-in sync-collection engine flow`, `feat/v08-dav02-s5`) + `5bd017e` (`fix: reconcile fallback baselines and harden token transport`, `feat/v08-dav02-s5-fix`), merge `0326321`. Version remains `0.7.0`/10; `v0.7.0` released 2026-12-31 at `fb1a215`; `v0.8.0` release pending owner. **Status: DAV-02 Partial — S1–S5 delivered** (protocol/parser, pure snapshot/merge, persistence/atomic commit, REPORT transport, engine opt-in flow); **S6 UI/help/capability wording/live skip/stale conformance comment remains; default opt-in off**. No build/deps/version/CI/scripts changes.

#### Added
- `FolderRule.useSyncCollection=false` appended per-rule opt-in default OFF (excluded from `RuleIdentity`; owner UI/exposure decisions pending S6); `StateCodec` strict corrupt non-boolean fails closed to false preserving fields; `ConfigArchive` strict raw boolean validation, old archives default false, export/import includes it; forms/presets/templates preserve stored value (no visible toggle S6); `Store.saveRules`/`updateRulesAndSynced` clear only that rule's listing state on any toggle (off→on fresh baseline, true→true preserved; records/tombstones kept).
- Token-first baseline: `RemoteApi.fetchSyncToken`/`WebDavClient.fetchSyncToken` Depth-0 PROPFIND for `DAV:sync-token` only; strict `SyncCollection.parseSyncTokenPropfind` (root/namespace/self response/propstat/status/duplicate/limits/token validation; redacted `SyncTokenPropfindResult.toString`); token fetched BEFORE the authoritative recursive PROPFIND; full-listing raw entries captured including reserved/hidden/encrypted before filtering; baseline via S2 `baselineFromFullListing`/`finishFullReconcile` with fresh `SyncListingBinding.identityFor`, level/counters/timestamps; persisted via S3 atomic commit.
- Engine opt-in flow: incremental REPORT via S2 pager (`beginIncrementalPaging`/`addPage` bounded/visited tokens; `initialSync=false`, `limit=null`, `origin=null` internally derived); sync-level recursive infinite/non-recursive 1; policy staleness 24 h/50 reports/7 d token age/clock rollback/level mismatch → full reconcile; 404 REPORT falls back existing missing-root creation flow; hard 401/403/429/5xx/IO propagate; fallback/malformed/propsUnavailable/unsupported traversal/truncation-page failure/projection failure → token-first authoritative full PROPFIND; clean fallback/removal confirmation rebuilds reconciled baseline with fresh token via `finishFullReconcile`/`confirmRemovalsWithFullListing` and commits atomically with records so the next run resumes incremental; abnormal paused/cancelled/error/safety-blocked/commit-mismatch/token-unavailable retain old state/token; any REPORT 404 triggers token-first full confirmation; NO_OP unchanged; projection parity mirrors full listing reserved/hidden/encryption/decryption/collision/remoteDirs/notes/checksum/weak ETag/plaintext-ignored/root and falls back on `SafetyPathException`/IO.
- Atomic commit: `Store.commitSyncListingAndSyncedIfRule` single DataStore edit transforms records matching existing merge + new encoded listing state with fresh enabled rule/profile/identity/opt-in match; only clean non-paused/cancelled/error runs commit; safety-blocked/paused/cancelled/error/commit-mismatch/concurrent edit-delete leave old state/token + records intact; old token retained so changes replay. Conflict resolution remains full PROPFIND with no token changes.
- Privacy: tokens/paths not in logs/debug/share/archive (sanitized enum notes); ConfigArchive excludes listing state; listing state remains device-local/private.

#### Changed / Fixed
- `5bd017e` fixes P1s: cancellation during token-response body read escaped as `IOException`/`RuleRunFailure` instead of `CancellationException` (cancellation-aware token body stream + IOException→CancellationException + token PROPFIND tagged for retry/backoff/global-cooldown cancel predicate); removal-confirmation/fallback retained old snapshot/token (`persistBaseline=false`) so every remote deletion/token expiry/unsupported REPORT replayed REPORT→token PROPFIND→full PROPFIND each run until 24 h/7 d staleness (clean fallback/removal confirmation now rebuilds/confirms reconciled baseline with fresh token and commits atomically with records; old state retained only on abnormal runs).
- P2s fixed: fallback/confirmation token-fetch coupling (token fetched only when baseline can be persisted; unavailable proceeds full listing without persist; existing state transient token-only IOException/non-auth HTTP proceeds full listing with old state + sanitized note; auth 401/403 and cancellation propagate); full reconcile clock-rollback guard via `finishFullReconcile` (old timestamps/state retained + `CLOCK_ROLLBACK` note); raw baseline captures all server paths incl reserved/hidden/encrypted before filtering while projection still filters reserved (no reserved-name delta conflict/churn); token PROPFIND 403 graceful `PROPERTY_UNSUPPORTED` wording/tests vs REPORT 403 hard unless valid-sync-token; strict parser/transport/parity/cancellation/test gaps closed (parser branches/limits/transport retry/redirect/oversize/UTF-8/DTD/IO/raw snapshot parity/non-recursive level 1/cancellation token-listing/identity commit rejection/baseline size cap/projection SafetyPath fallback); tightened scenario-specific fallback notes.

#### Limits
- No visible opt-in toggle/help text/server capability wording yet (S6); owner decisions pending S6 exposure/help/capability wording.
- No live compliant RFC 6578 server verified (rclone lacks REPORT; MockWebServer/fakes/unit tests only).
- `origin` derived internally (engine passes null); conflict resolution remains full PROPFIND; REPORT/token cancellation predicate-only cannot interrupt a blocked socket mid-call (call cancel/thread interrupt abort in-flight; documented).
- Capability explicitly false profiles full-listing + old state retained; fallback/confirmation abnormal retention not individually parameterized in tests; no Compose/device tests; existing records/planner/safety/quota/checksum/resume/hash cache/verify/bandwidth/metrics/diagnostics unchanged.
- Delta verification minor P2 notes: `fetchSyncToken` KDoc 403/auth wording + missing cancellation cross-reference; token text-length branch reachability; fallback-path abnormal retention not individually parameterized.

#### Tests / Review
- Combined live-rclone verification on merged `0326321` passed (`/tmp/opencode/v08-phase2g-live.log`, `EXIT:0`, BUILD SUCCESSFUL): **1963 total = 1962 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 97 suites**; lint debug+release clean (6 pre-existing hints); debug+androidTest APKs built; main XML total 253.13 s. Delta vs base `629a130` 1927/96 live: **+36 tests/+1 suite** — new `SyncCollectionEngineTest` 33 (6.75 s), changed `SyncCollectionTest` 48→51 (+3, 0.10 s), support `EngineTestSupport.kt` changed (no count change). Worktree final `v08-dav02-s5-fix` `5bd017e`: 97 suites / 1963 total = 1958 passed + 5 skipped (`/tmp/opencode/v08-dav02-s5-fix.log`, XML 200.08 s); initial S5 `969670d`: 97/1953 = 1948 passed + 5 skipped (`SyncCollectionEngineTest` 26 + `SyncCollectionTest` 48; fix +10). 3 specialist reviews (data-safety/design, implementation, tests/docs) no P0; P1s/P2s fixed `5bd017e`; delta verifications no P0/P1 (minor P2 notes above; `REVIEW.md` §47).

### Historical combined verification for Phase 8o (merged `main` development HEAD `0326321`, 2027-01-02)

- **Main combined live-rclone verification on merged `0326321` passed** (`/tmp/opencode/v08-phase2g-live.log`, `EXIT:0`, BUILD SUCCESSFUL): **1963 total = 1962 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 97 suites**; lint debug+release clean (6 pre-existing hints), debug+androidTest APKs built; main XML total 253.13 s. Worktrees: S5 fix `5bd017e` 97 suites / 1963 total = 1958 passed + 5 skipped (`/tmp/opencode/v08-dav02-s5-fix.log`, XML 200.08 s); initial S5 `969670d` 97/1953 = 1948 passed + 5 skipped (`/tmp/opencode/v08-dav02-s5.log`).
- Delta vs base `629a130` 1927 tests/96 suites live: **+36 tests / +1 suite** = new `SyncCollectionEngineTest` 33 (6.75 s) + changed `SyncCollectionTest` 48→51 (+3, 0.10 s); support `EngineTestSupport.kt` changed (no count change). In-flight unmerged worktree: DAV-02 Slice S6 `v08-dav02-s6` from `0326321`.

### Historical v0.8 Phase 8m — ARCH-03 Slice B1: thread-safe engine support primitives and wiring (merged locally at `7e02e47`; pending docs commit/push/CI; **unreleased**, version remains `0.7.0`/10; v0.8.0 pending owner)

**Status:** merged into local development branch `feature/v1-webdav-sync` at `7e02e47`; final local HEAD `bc69a81` after Phase 8n (**7 commits ahead of `origin/main` `06ea828`**; no local `main`) on `origin/main` docs `06ea828`. Commits: `61b9c70` (`feat: add thread-safe engine support primitives`, `feat/v08-arch03-b1`) + `be482dc` (`fix: harden B1 quota budget, progress aggregation and committer`, `feat/v08-arch03-b1-fix`), merge `7e02e47`. Version remains `0.7.0`/10; `v0.7.0` released 2026-12-31 at `fb1a215`; `v0.8.0` release pending owner. **Status: ARCH-03 Partial — Slice A + B1 merged** (thread-safe engine support primitives/wiring; sequential behavior unchanged; no settings/parallel/Models/UI changes; workers stay 1/1/sequential; Slice B2 stage extraction + `RuleRecordCommitter` wiring remains; C/D v0.9). No build/deps/CI/scripts/version changes.

#### Added
- `sync/QuotaBudget.kt`: open-reservation ownership bound to the owning budget, cross-budget settlement no-op, base+open-reservation reconciliation without double credit/debit, single settlement, saturation/conservation helpers/tests; `updateRemainingBytes` no longer double-counts or over-authorizes with open reservations.
- `sync/RuleRecordCommitter.kt`: per-queue independent commit/retention/return semantics, auto-flush per-queue docs, rejection semantics, monotonic `nanoTime` clock, reentrancy documented.
- `HashCacheSession` extracted/guarded in `sync/LocalHashCache.kt`: per-path compute tokens cancelled by invalidate/retain/recordKnown/newer staged writes so stale compute never stages/persists; lock-free volatile disabled fast path; checkpoint mutex documented.
- `TransferProgress` multi-active bounded 16 APIs + legacy preserved: legacy/multi bridging to legacy/primary oldest named job without shadow duplicate, `startFile` commits active; pause retains active jobs/partial internally/hides snapshot, `markResumed` restores primary, paused speed excluded, monotonic aggregate, commit partial on cancel-done; capacity overflow rejects new distinct job (empty id documented) without eviction or reuse of active commits; no-op emission suppression.
- `TransferDiagnostics` synchronized deterministic sequence; `SyncEngine` quota/hash/stats/trash mutex wiring, synchronized conflict snapshot list O(1), per-run `localTrashMutexes` cleared in finally, worker failure capture; expanded golden `Arch03B1EquivalenceTest` with explicit expected logs/diagnostics/metrics/records/done snapshots plus conflict/quota/expiry/deletion/encrypted scenarios.

#### Changed / Fixed
- `be482dc` fixes P1s: `QuotaBudget.updateRemainingBytes` with open reservations double-counted/over-authorized and reservation handles were not bound to the owning budget; `TransferProgressTracker` multi-active pause/resume lost active partial bytes/monotonic aggregate; mixed legacy/multi progress API double-counted bytes/files with named jobs.
- P2s fixed: progress overflow silent eviction loss; `HashCacheSession` compute-vs-invalidate/retain TOCTOU; `RuleRecordCommitter` partial commit retry duplication, `flush()` success after rejection, callback-under-mutex reentrancy deadlock, wall-clock default; `shouldCheckpoint` positive-near-MaxLong `now==last`; disabled fast path lock/allocation; unbounded `localTrashMutexes`; COW conflicts O(n²); progress check-then-mutate/force emission; diagnostics sort; golden test previously compared two new-code runs; worker-thread assertions/test gaps.

#### Limits
- Slice B2 stage extraction + `RuleRecordCommitter` wiring remains; C/D v0.9. No settings/parallel/Models/UI changes; workers stay 1/1/sequential with no observable sequential behavior change. No Compose/device tests for parallel/queue UI. Owner decisions pending from `/tmp/opencode/arch03-xfer01-research.md` (344 lines): default concurrency keep 1/1 opt-in vs 2/2, global vs per-rule UI, thermal/battery policy, failure policy `CONTINUE` default, Digest/dispatcher clamp, archive schema, parallel scope uploads/downloads only vs deletes, AUTH breaker, v0.8 cut A+B vs C/D.

#### Tests / Review
- Delta vs base `06ea828` 1851/91 live: ARCH-03 B1 **+53 tests/+4 suites**: new `QuotaBudgetTest` 7 (0.567 s), `HashCacheSessionTest` 12 (0.130 s), `RuleRecordCommitterTest` 15 (0.067 s), `Arch03B1EquivalenceTest` 6 (1.913 s); changed `TransferDiagnosticsTest` 8→10 (0.033 s), `TransferProgressTest` 17→27 (0.055 s), `QuotaAndChecksumTest` 33→34 (2.120 s). Worktree final `v08-arch03-b1-fix` `be482dc`: 94 suites / 1880 total = 1875 passed + 5 skipped (`/tmp/opencode/v08-arch03-b1-fix.log`). 3 specialist reviews no P0; P1s/P2s fixed `be482dc`; delta verification no P0/P1 (minor P2 notes; `REVIEW.md` §45).

### Historical v0.8 Phase 8n — XFER-07 Slice S2: journal generation invalidation and atomic record merge (merged locally at `bc69a81`; pending docs commit/push/CI; **unreleased**, version remains `0.7.0`/10; v0.8.0 pending owner)

**Status:** merged into local development branch `feature/v1-webdav-sync` at `bc69a81` (**7 commits ahead of `origin/main` `06ea828`**; no local `main`) on `origin/main` docs `06ea828`. Commits: `f4b28ca` (`feat: add journal generation invalidation and atomic record merge`, `feat/v08-xfer07-s2`) + `d2e7b85` (`fix: preserve journal merge protection and harden generation invalidation`) + `fdcaeed` (`fix: preserve tombstone when applying integrity markers`), merge `bc69a81`. Version remains `0.7.0`/10; `v0.7.0` released 2026-12-31 at `fb1a215`; `v0.8.0` pending owner. **Status: XFER-07 Partial — Slices S1 + S2** (generation invalidation + atomic record merge/completion apply; no engine wiring/journal writes/recovery/UI/worker; S3–S6 remain). No build/deps/CI/scripts/version changes.

#### Added
- `journal_generation` main DataStore preference outside `AppState`/`ConfigState`/`ConfigArchive`; `SyncStore.currentJournalGeneration` default 0 and read-failure sentinel `CONFIG_GENERATION_UNAVAILABLE = -1` (apply rejects negative, `isCurrentGeneration` rejects negative, InMemory parity); generation redacted in `toString`.
- Atomic generation bumps on successful config import REPLACE/MERGE, rule delete/enabled/identity/scope/account change/record removal-reset, `saveSyncedFiles` removal/reset only, profile delete/account URL-username-auth/`clearRecordsForProfile`/`updateProfiles`; profile auth normalized comparison including Basic↔Digest bumps via `saveProfile`/`saveProfiles`/`updateProfiles`; orphan-rule profile addition bumps; invalid/blank URL unchanged no bump; unrelated edits no bump; `updateSynced` removals no-bump decision documented/tested.
- `TransferJournal` generation helpers + `invalidateForGeneration` (schema unchanged).
- `sync/TransferJournalMerge.kt`: `JournalRuleBinding`/`JournalCompletion`/`completionsFromEntry`/`JournalMerge.apply`/`JournalCompletionResult`/`JournalMergeStatus`.
- `Store.applyJournalCompletions`: single-edit atomic merge against fresh enabled rule/profile/binding/generation (required non-null binding + non-negative generation; `INVALID_REQUEST`/`STALE_GENERATION`), protect paths, corrupt rules/profiles/synced fill-only-if-absent backups in the same atomic edit with raw preserved and backup failure rollback; idempotent upsert/tombstone/removal/integrity/`localUri` semantics; stale/identity/disabled reject; concurrent UI edits preserved; journal store untouched; InMemory parity. `ConfigArchive` schema unchanged/KDoc only.

#### Changed / Fixed
- `d2e7b85`/`fdcaeed` fixes P1s: stale/upsert completion unconditionally cleared existing integrity marker/tombstone/newer baseline; corrupt config backup missing (rules/profiles not backed up) and corrupt synced backup overwrote existing; profile auth (Basic↔Digest) change did not bump journal generation.
- Completion safety guard: older no-op, equal upsert preserves protection/baseline, strictly newer clean transfer clears flags, tombstones preserve integrity and advance timestamps, older/equal protected removals rejected, markers preserve tombstone equal+newer, counts applied/changed accurate; Planner safety tests added. Direct `MAX_COMPLETIONS` 256/257 tests. Marker insert/update field/zero-size parity with engine: nullable marker numeric fields null preserve unknown vs explicit 0, engine marker insert parity (`UPLOAD`, remote baseline `0`/null etag-hash, explicit zero sizes), update preserves remote baseline/unknown local fields. Generation redaction, invalid/blank URL no extra bump, orphan-rule profile addition bump, InMemory parity limits, test gaps.

#### Limits
- No engine wiring/journal writes/recovery/UI/worker (S3–S6 remain: S3 engine upload/replace/delete/expiry intents; S4 downloads/conflict stages/sidecar cleanup; S5 best-effort clear/status/UI; S6 XFER-01 parallel). Single-process assumption/no cross-process lock; InMemory parity limits; S3/S4 pass binding+generation+protected paths/trim after merge; Android device tests absent; research `/tmp/opencode/xfer07-research.md` (1381 lines).

#### Tests / Review
- Combined live-rclone verification on merged `bc69a81` passed (`/tmp/opencode/v08-phase2f-live.log`, `EXIT:0`, BUILD SUCCESSFUL): **1927 total = 1926 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 96 suites**; lint debug+release clean (6 pre-existing hints); debug+androidTest APKs built; main XML total 251.27 s. XFER-07 S2 delta vs base `06ea828` 1851/91 live: **+23 tests/+1 suite** — new `TransferJournalStoreIntegrationTest` 23 (1.587 s). Worktree final `v08-xfer07-s2-fix` `fdcaeed`: 92 suites / 1874 total = 1869 passed + 5 skipped (`/tmp/opencode/v08-xfer07-s2-fix.log`). 3 specialist reviews no P0; P1s and P2s fixed `d2e7b85`/`fdcaeed`; delta verifications no P0/P1 after final marker-tombstone fix (`REVIEW.md` §46).

### Historical combined verification for Phases 8m–8n (merged `main` development HEAD `bc69a81`, 2027-01-01)

- **Main combined live-rclone verification on merged `bc69a81` passed** (`/tmp/opencode/v08-phase2f-live.log`, `EXIT:0`, BUILD SUCCESSFUL): **1927 total = 1926 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 96 suites**; lint debug+release clean (6 pre-existing hints), debug+androidTest APKs built; main XML total 251.27 s. Worktrees: ARCH-03 B1 fix `be482dc` 94 suites / 1880 total = 1875 passed + 5 skipped (`/tmp/opencode/v08-arch03-b1-fix.log`); XFER-07 S2 final `fdcaeed` 92 suites / 1874 total = 1869 passed + 5 skipped (`/tmp/opencode/v08-xfer07-s2-fix.log`).
- Delta vs base `06ea828` 1851 tests/91 suites live: **+76 tests / +5 suites** = ARCH-03 B1 +53/+4 (new `QuotaBudgetTest` 7, `HashCacheSessionTest` 12, `RuleRecordCommitterTest` 15, `Arch03B1EquivalenceTest` 6; changed `TransferDiagnosticsTest` 8→10, `TransferProgressTest` 17→27, `QuotaAndChecksumTest` 33→34) + XFER-07 S2 +23/+1 (new `TransferJournalStoreIntegrationTest` 23). Arithmetic verified against XML/worktree reports.

### Historical v0.8 Phase 8i — ARCH-03 Slice A: transfer job graph, path locks, concurrency primitives and job scheduler (merged locally at `637cf96`; pending docs commit/push/CI; **unreleased**, version remains `0.7.0`/10; v0.8.0 pending owner)

**Status:** merged into local development branch `feature/v1-webdav-sync` at `637cf96` (**14 commits ahead of `origin/main` `3e5eb7f`** after all four Phase 8i–8l merges; no local `main`) on `origin/main` docs `3e5eb7f`; docs pending commit/push/CI. Commits: `d77d9ac` (`feat: add transfer job model, path locks and job scheduler primitives`, `feat/v08-arch03-a`) + `5f7becc` (`fix: enforce job safe boundaries, dependency order and fair scheduling`, `feat/v08-arch03-a-fix`), merge `637cf96`. Version remains `0.7.0`/10; `v0.7.0` released 2026-12-31 at `fb1a215`; `v0.8.0` release pending owner. **Status: ARCH-03 Partial — Slice A primitives only** (unwired, default unused, zero behavior change; Slice B1 worktree `v08-arch03-b1` from `f920339` in progress, not merged; thread-safe engine support primitives/wiring with sequential behavior unchanged and no settings/parallel UI yet). No build/deps/CI/scripts/version changes.

#### Added
- `sync/TransferJob.kt`: job/action/stage model and job graph primitives (`StageSpec.stoppableBefore`/`commitBoundary`, `StageKind.COMMIT_COPY`, canonical per-kind stages, `GroupOutcome`/`GroupResult.committedStages`/`PARTIAL_COMMIT`, `JobPlanInput.syncMode` default TWO_WAY, conflict eligibility/integrity marker/keep-both rules, delete/expiry baseline requirement `MISSING_BASELINE_RECORD`, `conflictCopyPaths`/`extraPathKeys` helpers, defensive copies, `JobLifecycle` tracking/`lifecycleStage`).
- `sync/PathLockRegistry.kt`: deterministic path-lock keys and registry primitives, account normalization preserving URL path case.
- `sync/TransferConcurrency.kt`: shared bounded admission tokens, round-robin lane heads, per-instance worker caps shared across concurrent `run()` calls.
- `sync/JobScheduler.kt`: dependency-aware scheduling and `AtomicJobGroup` execution, stable topological order, transitive `DEPENDENCY_FAILED`/`BLOCKED`/`FAIL_FAST`, iterative DFS/toposort (10k/5k scale tests) and self-dependency single error, isolated hook failures (`ScheduleResult.hookFailures`, no outcome change), `afterGroup` once per group/implicit group handling, `SchedulerAdmissionTracker` stats fix.

#### Changed / Fixed
- `5f7becc` review fixes: composite stages are safe-boundary aware (replace-upload stop between trash/PUT; replace-download/conflict copy backup local before download/verify; conflict copy commits before restore); dependency enforcement/validation/stable topological order; bounded global queue no longer starves download lane on phase-ordered plans; hook cancellation/afterCommit errors cannot abort or fail committed groups; removed unreachable `CALLER_CANCELLED`; added per-kind stage validation used by `AtomicJobGroup`; worker caps per-run shared; defensive copies; tests added.
- P2s addressed: conflict eligibility (`syncMode`/integrity markers/keep-both), conflict-copy extra path keys, per-kind canonical stages, `JobStateMachine` integration, queue stats underflow, `afterGroup` implicit groups, recursive DFS deep chains, account binding URL path case, test gaps.

#### Limits
- Slice A primitives only: default unused/unwired, no engine integration, no settings/parallel UI, zero behavior change; Slice B1 in worktree `v08-arch03-b1` from `f920339` (not merged; thread-safe engine support primitives/wiring, sequential behavior unchanged); research `/tmp/opencode/arch03-xfer01-research.md` 344 lines; owner decisions pending on default concurrency (keep 1/1 opt-in vs 2/2), global vs per-rule UI, thermal/battery policy, failure policy (`CONTINUE` default), Digest/dispatcher clamp, archive schema, parallel scope (uploads/downloads only vs deletes), AUTH breaker, and v0.8 cut A+B vs C/D.

#### Tests / Review
- New suites +61 tests/+4 suites: `TransferJobGraphTest` 17 (0.939 s), `PathLockRegistryTest` 8 (0.196 s), `TransferConcurrencyTest` 6 (0.002 s), `JobSchedulerTest` 30 (1.874 s). 3 specialist reviews (data-safety/design, implementation, tests/docs) no P0; P1s fixed `5f7becc`; delta verification no P0/P1 (minor doc/test notes; `REVIEW.md` §41). Worktree final `v08-arch03-a-fix` `5f7becc`: 86 suites / 1732 total = 1727 passed + 5 skipped (`/tmp/opencode/v08-arch03-a-fix.log`).

### Historical v0.8 Phase 8j — XFER-07 Slice S1: crash-safe transfer journal model, strict codec and bounded store (merged locally at `5f46d49`; pending docs commit/push/CI; **unreleased**, version remains `0.7.0`/10; v0.8.0 pending owner)

**Status:** merged into local development branch `feature/v1-webdav-sync` at `5f46d49`; commits: `8636c97` (`feat: add transfer journal model, codec and bounded store`, `feat/v08-xfer07-s1`) + `26505bd` (`fix: make journal store fail-closed and align validation/privacy`) + `682b90c` (`fix: tighten journal credential and path validation`) + `4ea42f9` (`fix: tighten journal credential boundaries and SAF markers`), merge `5f46d49`. Version remains `0.7.0`/10; v0.7.0 released 2026-12-31 at `fb1a215`; v0.8.0 pending owner. **Status: XFER-07 Partial — Slice S1 pure model/store only** (no wiring; default unused; no engine/Store/UI/ConfigArchive integration yet). No build/deps/CI/scripts/version changes.

#### Added
- `sync/TransferJournal.kt`: pure journal model/codec with schema v1 strict codec (duplicate-key/depth/UTF-8/surrogate/control scanner), outcome/stage/direction/action/errorClass/heartbeat/cap consistency, full-field deterministic tie-breaks with protected-stage-first priority, unmodifiable `JournalState`, redacted `toString`/`Valid`, structural privacy validation (paths via SafetyPaths, field allowlists, URI scheme/absolute/SAF/credential/header/body/approval/nonce rejection including Base64-decoded Basic padded/unpadded bounded token/delimiters; legitimate names such as `Basic English.pdf`/`password:notes.txt`/`docs/primary:notes.txt` allowed).
- `data/TransferJournalStore.kt`: separate Preferences DataStore `noBackupFilesDir/transfer_journal.preferences_pb`, singleton, corruption file+JSON backup, fail-closed atomic updates, `clearRule`/`clearAll`; store marks `Committed`/`Rejected` only after durable edit success and post-transform failures as `Failed`; explicit `expiresAt > 0` TTL pruning excludes protected stages (`IN_FLIGHT`, `REMOTE_TRASH_INTENT`, `REMOTE_TRASHED`, `LOCAL_BACKED_UP`, `PROMOTED`, `INTEGRITY_MARKER`, `AMBIGUOUS`, `NEEDS_ATTENTION`); caps 256 entries/128 per rule/8 runs/256 KiB/field caps/default TTL 7 d (protected stages never evicted, fail-closed over cap).

#### Changed / Fixed
- `26505bd`/`682b90c`/`4ea42f9` P1/P2 fixes: Committed/Rejected only after durable edit success; protected stages excluded from TTL pruning; removed default fail-open `tryUpdate`; corruption backup copy failure preserves raw; `clearAll` removes backup; `clearRule` never backs up valid raw; structural privacy validation strengthened (unpadded Basic, SAF/Windows/absolute markers in non-path/path fields, bounded token cap before decode, precise SAF primary root); outcome/stage/conflict/tombstone/heartbeat consistency; conflict-copy tombstone; duplicate tie-break protected stage; redaction gaps closed; immutability copies; aligned retention docs/TTL handling; tests added.

#### Limits
- No engine/Store/UI/ConfigArchive wiring yet; S1 default unused; Android `Context`/`noBackupFilesDir`/backup exclusion inspected/documented but not device-tested; single-process assumption; follow-ups S2 generation/merge hooks, S3 engine intents upload/replace/delete/expiry, S4 downloads/conflict stages/sidecar cleanup, S5 worker/app-start maintenance/notifications, S6 XFER-01 parallel; research `/tmp/opencode/xfer07-research.md` 1381 lines.

#### Tests / Review
- New suites +35 tests/+2 suites: `TransferJournalTest` 22 (0.989 s), `TransferJournalStoreTest` 13 (0.771 s). 3 specialist reviews no P0; P1s fixed `26505bd` (durable-write Committed, TTL protected stages) + P2s; delta verifications `682b90c`/`4ea42f9` no P0/P1 (minor P2s closed; `REVIEW.md` §42). Worktree final `v08-xfer07-s1-fix` `4ea42f9`: 84 suites / 1706 total = 1701 passed + 5 skipped (`/tmp/opencode/v08-xfer07-s1-fix.log`).

### Historical v0.8 Phase 8k — DAV-02 Slice S3: sync listing state persistence and atomic record commits (merged locally at `f920339`; pending docs commit/push/CI; **unreleased**, version remains `0.7.0`/10; v0.8.0 pending owner)

**Status:** merged into local development branch `feature/v1-webdav-sync` at `f920339`; commits: `b43b7bd` (`feat: persist sync listing state with atomic record commits`, `feat/v08-dav02-s3`) + `0ce5d37` (`fix: harden listing state persistence identity and caps`, `feat/v08-dav02-s3-fix`), merge `f920339`. Version remains `0.7.0`/10; v0.7.0 released 2026-12-31 at `fb1a215`; v0.8.0 pending owner. **Status: DAV-02 Partial — S1–S4 delivered** (S3 store/persistence added; no engine REPORT wiring or opt-in UI; default unused/zero behavior change). No build/deps/CI/scripts/version changes.

#### Added
- `sync/SyncListingStoreCodec.kt`: canonical per-rule listing state codec with per-rule 8 MiB/total 16 MiB/1000 rules deterministic eviction, outer strict decode/corrupt drop+ok=false backup mapping; `AppState.syncListingStates: Map<String,String>` ruleId→S2 canonical JSON under DataStore key `sync_listing_states_json`.
- `Store` integration: fresh identity-verified `loadSyncListingState(s)`, `saveSyncListingState` fresh rule enabled/profile binding, atomic `commitSyncListingAndSyncedIfRule` single edit records+listing state with rollback/mismatch rejection, `clearSyncListingState`/`clearAllSyncListingStates`; clear hooks on rule identity/scope/mode/filter/tree/passphrase/explicit record reset/profile delete/account username/URL change/profile record clear/config import REPLACE/MERGE failed intact/corrupt-oversize; disable preserves but rejects late writes; rename keeps; orphans omitted/pruned; corrupt key `"sync listing states"` backup mapping; ConfigArchive excludes state and import clears atomically; ConfigArchiveUi helper updates; no tokens/paths/secrets in logs/debug/share/archive; tests added.

#### Changed / Fixed
- `0ce5d37` P2 fixes: default `SyncStore.loadSyncListingStates()` single snapshot/identity-filtered per key (fixes non-identity-verified + load/TOCTOU double load); path-case-preserving listing account binding/clear hooks (legacy `RuleOverlap.sameProfileAccount`/records unchanged documented); canonicalized outer total cap deterministic eviction ok=false; `saveSyncedFiles` old→no-records transition/removal/corrupt only; Store canonical entry cache/`encodeValidated` hot path + 1000-state performance test; KDoc aligned (disable retains bounded state/rejects late writes; toggle-off clear S5/S6); boundary/race/stale-state tests.

#### Limits
- No engine REPORT wiring/opt-in UI (S4/S5/S6 follow-ups); listing state is device-local excluded from ConfigArchive/backups/share; path-case-preserving account binding documented while legacy record overlap remains case-insensitive; disable retains bounded state and rejects late writes, toggle-off clear deferred to S5/S6; no Android/device instrumentation.

#### Tests / Review
- New suite `SyncListingPersistenceTest` 21 (8.479 s); changed `ConfigArchiveTest` 46→47 (51.327 s), `DebugBundleExportTest` 11→12 (1.120 s), `WebDavUrlAndCodecTest` 34→35 (0.032 s) = +24 tests/+1 suite. 3 specialist reviews no P0/P1; P2s fixed `0ce5d37`; delta no P0/P1 (minor notes; `REVIEW.md` §43). Worktree final `v08-dav02-s3-fix` `0ce5d37`: 84 suites / 1731 total = 1726 passed + 5 skipped (`/tmp/opencode/v08-dav02-s3-fix.log`).

### Historical v0.8 Phase 8l — DAV-02 Slice S4: REPORT sync-collection client transport (merged locally at `906074b`; pending docs commit/push/CI; **unreleased**, version remains `0.7.0`/10; v0.8.0 pending owner)

**Status:** merged into local development branch `feature/v1-webdav-sync` at `906074b` (**14 commits ahead of `origin/main` `3e5eb7f`**; no local `main`); commits: `4bcd74a` (`feat: add REPORT sync-collection client transport`, `feat/v08-dav02-s4`) + `4427fee` (`fix: stream and harden REPORT transport responses`, `feat/v08-dav02-s4-fix`), merge `906074b`. Version remains `0.7.0`/10; v0.7.0 released 2026-12-31 at `fb1a215`; v0.8.0 pending owner. **Status: DAV-02 Partial — S1–S4 delivered** (REPORT transport exists; no engine/token commit/UI wiring, no automatic REPORT in capability probe). No build/deps/CI/scripts/version changes.

#### Added
- `sync/SyncCollectionClient.kt`: `SyncCollectionFallbackReason`/`SyncCollectionReportResult`/`classifyHttpFallback`/`classifyParsedHttpFallback`; `RemoteApi.reportSyncCollection` default fail-closed `UNSUPPORTED_PROTOCOL`.
- `WebDavClient.reportSyncCollection`: REPORT request to URL with trailing slash, `Depth: 0`, `Content-Type`, exact bounded request body, no `Want-Digest`/`Expect`; path validation; origin derived same-origin default-port equivalence (explicit override caller-trusted/test-only, production must derive); REPORT in idempotent retry list (429/502/503/504/network + Retry-After/global backoff); cancellation predicate observed before retries/backoff/global-cooldown/body reads (call cancel/thread interrupt abort in-flight; mid-connect predicate limitation documented); 207 bounded ≤8 MiB/clamped parse streamed directly through cancellation-aware wrapper into `SyncCollection.parse(InputStream)` (no double buffering); fallbacks `TOKEN_EXPIRED`/`LIMIT_EXCEEDED`/`UNSUPPORTED_PROTOCOL` matching S2; hard `HttpStatusException` for 401/non-token 403/404/429/other 5xx/redirects/non-207 2xx preserving status/Retry-After without leaks; 404 hard error is the S5 missing-root contract; strict UTF-8 single-parse 403/507 error bodies; redacted Multistatus/Fallback `toString`; encoded wire-path length cap.

#### Changed / Fixed
- `4427fee` P2 fixes: redacted `toString` (no tokens/hrefs/paths); direct `response.body.byteStream()` through cancellation-aware wrapper into `SyncCollection.parse(InputStream)` no double buffering; REPORT-only cancellation predicate before retries/backoff slices/global-cooldown slices/body reads; explicit origin strict validation pre-request + encoded wire-path length cap; strict UTF-8 single-parse 403/507 bodies + `classifyParsedHttpFallback`; KDoc 404/S5 contract; expanded tests (chunked/oversize/error bodies/strict UTF-8/cancellation/redaction/default-port/encoded traversal).

#### Limits
- No engine/token commit/opt-in UI wiring; no automatic REPORT in probe; no live compliant REPORT server available (rclone lacks REPORT), so MockWebServer/fakes/unit tests remain primary harness; 404 missing-root handling, paging loop bounds/repeated-token/removal confirmation/staleness/atomic commit/safety rollback deferred to S5; S6 live skip/stale conformance comment/UI switch; explicit origin override caller-trusted/test-only; REPORT-only cancellation check has tiny non-REPORT delta.

#### Tests / Review
- New suite `SyncCollectionClientTest` 24 (4.010 s) = +24 tests/+1 suite. 3 specialist reviews no P0/P1; P2s fixed `4427fee`; delta no P0/P1 (minor notes: `Multistatus.toString` includes static errorMessage; REPORT-only retry check tiny non-REPORT delta; test coverage; `REVIEW.md` §44). Worktree final `v08-dav02-s4-fix` `4427fee`: 90 suites / 1827 total = 1822 passed + 5 skipped (`/tmp/opencode/v08-dav02-s4-fix.log`).

### Historical combined verification for Phases 8i–8l (merged `main` development HEAD `906074b`, 2027-01-01)

- **Main combined live-rclone verification on merged `906074b` passed** (`/tmp/opencode/v08-phase2e-live.log`, `EXIT:0`, BUILD SUCCESSFUL): **1851 total = 1850 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 91 suites**; lint debug+release clean (6 pre-existing hints), debug+androidTest APKs built; main XML total 246.33 s. Worktrees: ARCH-03 A fix `5f7becc` 86 suites / 1732 total = 1727 passed + 5 skipped (`/tmp/opencode/v08-arch03-a-fix.log`); XFER-07 S1 final `4ea42f9` 84 suites / 1706 total = 1701 passed + 5 skipped (`/tmp/opencode/v08-xfer07-s1-fix.log`); DAV-02 S3 fix `0ce5d37` 84 suites / 1731 total = 1726 passed + 5 skipped (`/tmp/opencode/v08-dav02-s3-fix.log`); DAV-02 S4 fix `4427fee` 90 suites / 1827 total = 1822 passed + 5 skipped (`/tmp/opencode/v08-dav02-s4-fix.log`).
- Delta vs base `3e5eb7f` 1707 tests/83 suites: **+144 tests / +8 suites** = ARCH-03 A +61/+4, XFER-07 S1 +35/+2, DAV-02 S3 +24/+1 (`SyncListingPersistenceTest` 21 + changed `ConfigArchiveTest`/`DebugBundleExportTest`/`WebDavUrlAndCodecTest` +1 each), DAV-02 S4 +24/+1. Arithmetic verified against XML/tests.

### Historical v0.8 Phase 8h — SYNC-02 remote content verification (merged locally at `13e95a1`; pending docs commit/push/CI; **unreleased**, version remains `0.7.0`/10; v0.8.0 pending owner)

**Status:** merged into local development branch `feature/v1-webdav-sync` at `13e95a1` (**4 commits ahead of `origin/main` `5606fbe`**; no local `main`) on `origin/main` docs `5606fbe`; docs pending commit/push/CI. Commits since `5606fbe`: `b1c0672` (`feat: add optional remote content verification`, `feat/v08-sync02`) + `25a9dd3` (`fix: harden remote verification progress, retries and edge cases`) + `1f3d942` (`fix: abandon progress on guarded pause and correct checksum copy`) (`feat/v08-sync02-fix`), merge `13e95a1`. Version remains `0.7.0`/10; `v0.7.0` released 2026-12-31 at `fb1a215`; `v0.8.0` release pending owner. Status: **SYNC-02 Done-with-limits/Partial** (opt-in global `AppSettings.verifyRemoteContent` default false; no per-rule override). No build/deps/CI/scripts/version changes.

#### Added
- **SYNC-02 optional remote content verification (`ui/RemoteVerifyUi.kt`, `RemoteContentVerificationTest` 34 at 4.676 s; changed `data/Models.kt`, `data/StateCodec.kt`, `sync/ConfigArchive.kt`, `sync/SyncEngine.kt`, `sync/TransferProgress.kt`, `ui/App.kt`)**: opt-in global `AppSettings.verifyRemoteContent=false` strict bool (no per-rule override; not `RuleIdentity`); corrupt/non-boolean `StateCodec` fails closed false preserving other settings; `ConfigArchive` strict bool, old archives decode false, payload schema v1 (older strict readers reject new archives documented limit). Settings UI card/help/trust warning/summary row via `FormPreservation` dirty/save/reset/rebase. Verification proof: plain rules prefer comparable listing server checksum (`RemoteEntry.checksum`/`getcontentmd5`/`checksum` DAV-09; SHA-256 verified directly, MD5/SHA-512 by fresh local read, constant-time) else bounded streaming full GET hashing wire/plaintext compare; response `Digest` arrives with GET and verifies streamed bytes, not a GET-avoidance mechanism; encrypted rules server checksum covers ciphertext → one streaming GET verifying listing/response wire `Digest`, streaming-decrypt to a plaintext SHA-256 hasher comparing plaintext to local/recorded baseline, no plaintext temp. Local proof hashes always fresh (hash cache not trusted); contradictory duplicate same-algorithm listing/response checksums fail closed mismatch, identical checksums dedupe. BASELINE match creates baseline normally; mismatch becomes unresolved protected conflict (no baseline record, both sides preserved, resolvable via existing `resolveConflicts`; intentionally no keep-both conflict copy/`CONFLICT` phase documented). Network/unsupported/unreadable/malformed fail closed errors no record. Post-resume after resumed assembly prefers server/DAV-09 checksum (no extra body GET), else bounded streaming remote GET wire SHA-256 vs assembled temp before decrypt/promotion. Ambiguous PUT recovery preserves HEAD checksum path; uploaded-digest fallback streams remote compare uploaded wire SHA-256 before accepting recovery, mismatch safe no record/error, DAV-09 integrity markers preserved. Destructive guards verify recorded `localHash` before remote delete propagation, remote replace-upload, local delete propagation, replace-download overwrite and expiry local deletion; legacy/missing `localHash` fails closed blocks destructive ops when enabled; mismatch blocks/preserves/conflict. Explicit `resolveConflicts`, trash-retention sweeps and keep-both conflict-copy uploads beyond normal ambiguous recovery intentionally bypass verification (documented KDoc/UI). Verification GET single attempt (no engine retry/backoff loop; shared client transport behavior applies), cancellation cooperative per-read, pause waits for in-flight verification GET/hash/decrypt before next safe boundary, no file-progress advance and no metrics/diagnostics byte pollution; verification retry counts not attributed to delete/replace diagnostic attempts; verification GETs reuse configured client/bandwidth limiter. Destructive pause/cancel uses `TransferProgressTracker.abandonFile()` (clears active file/restores committed bytes/no false `filesCompleted`) and `markPaused` clears stale active-file fields. `SyncEngine.runRuleInternal` split helpers (`processReplaceUploads`/`processDeletePropagation`/`processConflictCopies` etc.) behavior preserved for JVM method-size limit; `uploadFile`/`putWithRecovery` suspend; `hashLocalNodeFresh` wraps open/read/close fail-closed; replace-download reuses one fresh pre-GET hash for guard+`expectedLocalHash` (post-GET snapshot guard preserved).

#### Changed / Fixed
- **SYNC-02 review fixes (`25a9dd3`, `1f3d942`):** P2s fixed in `25a9dd3`: disabled expiry exact-string comparison parity vs enabled canonical constant-time; `hashLocalNodeFresh` open/read wrapping; single fresh replace-download hash reuse; destructive pause progress cleanup; baseline early-stop drains collected conflicts/errors/notices/failedPaths without records/expiry/sweep; accurate trust/help copy; retry/pause/bypass/baseline-mismatch docs; contradictory duplicate checksum fail-closed; verification retry accounting isolation; test gaps added. Delta P2s fixed `1f3d942`: `completeFile(0L)` caused false bytes/filesCompleted on pause/cancel and trust copy said "Digest headers" inaccurately → `TransferProgressTracker.abandonFile()` + `markPaused` clears active-file, used in destructive guard stop paths; corrected copy.

#### Limits
- Global toggle only/no per-rule override; encrypted verification always requires streaming GET/decrypt; destructive verification requires recorded `localHash` (legacy records block destructive when enabled); baseline mismatches do not create keep-both conflict copies; explicit conflict resolution/trash sweeps/conflict-copy normal uploads not verified; verification GET no engine retry loop; pause waits for current verification operation; extra network/IO cost opt-in; no Compose/device tests; response `Digest` cannot avoid GET; archive payload schema remains v1 so older strict readers reject new archives because `verifyRemoteContent` is always emitted (new readers decode old archives as false).

#### Tests / Review
- **Main combined live-rclone verification on merged `13e95a1` passed** (`/tmp/opencode/v08-phase2d-live.log`, `EXIT:0`, BUILD SUCCESSFUL): **1707 total = 1706 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 83 suites**; lint debug+release clean (6 pre-existing hints); debug+androidTest APKs built. Main XML total **222.57 s**; +36 tests/+1 suite vs base `5606fbe` 1671/82: new `RemoteContentVerificationTest` 34 at 4.676 s; changed `BandwidthTest` 33→34 (+1) at 2.077 s, `TransferProgressTest` 16→17 (+1) at 0.008 s. Worktree final `/tmp/opencode/wt/v08-sync02-fix` `1f3d942`: **1707 total = 1702 passed + 5 skipped, 83 suites** (`/tmp/opencode/v08-sync02-fix.log`).
- **Reviews:** 3 specialist reviews (data-safety/design, implementation, tests/docs) no P0/P1; P2s fixed `25a9dd3`; delta verification no P0/P1 with P2s (`completeFile(0L)` false bytes/filesCompleted on pause/cancel; trust copy "Digest headers" inaccuracy) fixed `1f3d942`; final quick delta no P0/P1 (only non-blocking notes: `markPaused` partial bytes direct-use/pre-existing, direct tracker test throttle interval; `REVIEW.md` §40).

### Historical v0.8 Phase 8f/8g — DAV-02 S2 sync listing snapshot/delta reconciliation + SYNC-01/ARCH-04 opt-in local hash cache and progressive hashing (merged locally at `1d00641`; pending docs commit/push/CI; **unreleased**, version remains `0.7.0`/10; v0.8.0 pending owner)

**Status:** merged into local development branch `feature/v1-webdav-sync` at `1d00641` (7 commits ahead of `origin/main` `09e2004`; no local `main`) on `origin/main` docs `09e2004`; docs pending commit/push/CI. Commits since `09e2004`: DAV-02 S2 `21cef20` (`feat: add sync listing snapshot and delta reconciliation module`, `feat/v08-synclisting`) + `e383389` (`fix: align sync listing validation and paging edge cases`, `feat/v08-synclisting-fix`), merge `18036ef`; SYNC-01/ARCH-04 `b567dc8` (`feat: add opt-in local hash cache and progressive hashing`, `feat/v08-hashcache`, based on `6028808`) + `69bb1f4` (`fix: optimize hash cache checkpoints and harden cache validation`) + `8217cc1` (`fix: keep store hash cache consistent with trimmed persistence`, `feat/v08-hashcache-fix`), merge `1d00641` (fix onto `18036ef`). Version remains `0.7.0`/10; v0.7.0 released 2026-12-31 at `fb1a215`; `v0.8.0` release pending owner. Statuses: **DAV-02 Partial — S1 + S2 pure modules (no engine/state/UI/client wiring; default unused/zero behavior change)**; **SYNC-01 Done-with-limits/Partial**; **ARCH-04 Done-with-limits/Partial**. No build/deps/CI/scripts/version changes.

#### Added
- **DAV-02 S2 sync listing state/delta reconciliation (`sync/SyncListingState.kt`, `SyncListingStateTest` 37, 0.817 s; pure module, default unused/zero behavior change)**: models `SyncListingState`, `SyncListingEntry` (raw remote-relative path, collection flag, size `-1` unknown, parsed/raw modified, ETag, checksum+malformed), `SyncListingIdentity` (ruleId/profileId/SHA-256 account-binding/origin/local-tree hashes/normalized remote root/identity fingerprint), `SyncListingChecksum`, `SyncListingLimits`. Deterministic canonical JSON v1 `SyncListingCodec.encode/decode/decodeOrNull` with sorted entries/defaults/nulls, unknown future fields tolerated, strict duplicate-key/depth/UTF-8/surrogate scanner, caps 8 MiB/100k entries/files/4096 path-href/2048 token/32 depth (directories ≤32 segments, files ≤33); corrupt/missing/oversize/invalid structured failure never throws untrusted. `baselineFromFullListing`/`beginFullReconcile`/`finishFullReconcile`/`confirmRemovalsWithFullListing`: root self collection ignored, dirs/files validated, token required validated, counters reset, identity+clock rollback checked. `applyIncremental(state, response, requestPath, nowMs, origin, initialSync, limits, expectedIdentity, syncLevel, expectedRequestToken)` + context overload only applies `ok && complete`; fallback/error/truncated/missing-invalid token/propsUnavailable/initial REPORT fail closed; equal-token replay NO_OP unchanged vs TOKEN_NOT_ADVANCED; rejects path/traversal/control/duplicate/hierarchy/ancestor-file/dir→file-with-descendants; file↔dir transitions safe; clock rollback fails closed. Removal confirmation: any 404 returns REMOVAL_CONFIRMATION_REQUIRED (`commitAllowed=false`/requiresFullReconcile/requiresRemovalConfirmation/pending markers; no snapshot mutation/descendant expansion; only full-listing confirmation drops absent entries; no remote/local delete synthesis). Paging `beginIncrementalPaging`/`SyncListingPager.addPage`/`applyIncrementalPages`: accumulates truncated pages, finalizes token/state only on complete page, failed/incomplete discards partial merge, visited-token bounded cycle detection `PAGING_NO_PROGRESS`, equal-token complete page NO_OP/TOKEN_NOT_ADVANCED, rejects duplicate/no-progress/base-token-loop/cross-page contradictions/caps. `SyncListingPolicy`: 24 h/50 reports/7 d token age inclusive/injectable `nowMs`/clock rollback full reconcile/`evaluateIncremental`/`shouldUseIncremental`/`needsFullReconcile`/`httpFallbackReason` (403 valid-sync-token, 507 number-of-matches-within-limits, 400/405/409/415/422/501 only; 401/non-token-403/429/other-5xx normal errors)/`responseFallbackReason`/`needsRemovalConfirmation`. `clearIfIdentityChanged`; `toRemoteListingView()` raw files/identity remotePaths/remoteDirs including `""` root/malformedChecksumFiles files-only count; `commitAllowed/complete` only APPLIED/NO_OP; never persists/plans. Performance 10k entries ~0.34 s.
- **SYNC-01/ARCH-04 opt-in local hash cache + progressive/background hashing (`sync/LocalHashCache.kt`, `ui/HashCacheUi.kt`, `LocalHashCacheTest` 22 at 3.763 s, `HashCacheIntegrationTest` 27 at 11.71 s, `TransferProgressTest` 15→16 at 0.012 s; changed `data/Models.kt`, `data/StateCodec.kt`, `data/Store.kt`, `sync/ConfigArchive.kt`, `sync/SyncEngine.kt`, `sync/TransferProgress.kt`, `ui/App.kt`, `ui/ConfigArchiveUi.kt`, `ui/SyncPresentation.kt`, `ui/TransferUi.kt`, `worker/NotificationContent.kt`)**: pure `LocalHashCache.kt` entries keyed `(ruleId, relativePath)` + SHA-256 v2 length-prefixed `scope` binding rule identity/profile account (canonical base URL+username)/local tree or MediaStore source/remote path/mode/filters/encryption settings; reuse only exact scope/path/algorithm `sha256-v1`/size/mtime; unknown/odd metadata (`size<0`, `mtime<=0`) never cached/reused; path validation via `SafetyPaths.isSafeRelativePath`; deterministic bounded normalization dedupe/per-rule cap 20,000/total cap 50,000/UTF-8 byte cap 8 MiB (oldest-first eviction deterministic tie-breaks; single-pass newest-first byte-budget encode). Adaptive progressive checkpoint cadence 200→doubling→4,000 staged entries or 2 s monotonic (overflow-safe) inline in sync coroutine (no new background worker/thread); all staged writes flushed on success/early stop/exception/cancellation via `runRule` finally `NonCancellable`; interrupted BASELINE/migration resumes without rehashing completed cached files. `AppSettings.localHashCacheEnabled` default off strict bool corrupt→false, `AppState.localHashCache`, `LocalHashCacheEntry`; `StateCodec.decodeLocalHashCache/encodeLocalHashCache` missing→empty ok, corrupt/oversize/semantic-invalid→empty ok=false backup preserved, strict duplicate-key/depth/UTF-8 cap; `EncodedLocalHashCache` exact persisted suffix; `Store` key `local_hash_cache_json` atomic scope/rule/enabled/setting-validated `updateLocalHashCache`/`removeLocalHashCachePaths`/`saveLocalHashCache`/`clearLocalHashCache` (only update validates fresh rule/profile/scope/settings; others atomic+corrupt backup) with single-entry decoded cache keyed by raw equality seeded from persisted entries (memory matches disk/cold restart; external edits invalidate; corrupt backup/preserve), rejects late writes if rule deleted/disabled/scope changed/settings disabled mid-run; legacy v1-scope entries valid but never reused and purged for rule on write/upgrade. Engine cache use only for non-destructive local hashing: verifyContents pre-hash/MediaStore dedupe/legacy hash migration/BASELINE snapshots/conflict local hash/upload+download+conflict-copy seeding; post-download verification/restore verification/destructive replace/delete/expiry guards read fresh; cooperative pause/cancel per file in migration/prehash/baseline with try/finally progress cleanup; invalidation/pruning on local edits/renames/deletions/delete propagation/expiry/downloads/replacements/conflict resolution local trash KEEP_REMOTE/rule disable-delete-identity change/profile account-removal/config import; cache write failures swallowed never fail sync. Progress `SyncProgressSnapshot.hashing/hashFilesCompleted/hashFilesTotal` + `TransferProgressTracker.startHashing/updateHashing/finishHashing` throttled reusing `SCANNING` phase; `SyncPresentation.hashingProgressLabel` clamp; `TransferUi`/`ActiveTransferCard`/`NotificationContent` wire hashing label/count/bar gated `phase==SCANNING` + clamped + `hideNotificationContent` privacy. `HashCacheUi` help text covers verifyContents/migration/BASELINE/upload+download seeding/MediaStore dedupe/conflict reuse/trust warning; Settings card toggle/status/entry count/Clear hash cache (clears cache only); FormPreservation/settings draft/dirty/save/reset; `ConfigArchive` includes strict bool setting/excludes cache/import clears cache atomically (`Store.applyConfigImport` + pure `ConfigArchiveUi` helper); debug/diagnostics bundle unchanged/no secrets.

#### Changed / Fixed
- **DAV-02 S2 review fixes (`e383389`):** malformedChecksumFiles file-only parity; `responseFallbackReason` completeness (MISSING_TOKEN/INVALID_TOKEN/PROPS_UNAVAILABLE/LIMIT_EXCEEDED); `finishFullReconcile`/`confirmRemovalsWithFullListing` clock rollback rejection (CLOCK_ROLLBACK)/negative timestamp; pager visited-token bounded cycle detection + complete equal-token no-op alignment (NO_OP unchanged vs TOKEN_NOT_ADVANCED differing, truncated still fails); depth parity dirs ≤32 segments/files ≤33; pre-1970 negative epoch accepted matching `PropfindParser`; unpaired surrogate JSON validation; trust-boundary docs/tests; expanded tests (`SyncListingStateTest` 26→37). Delta verification no P0/P1 (P2 notes: `responseFallbackReason` KDoc overclaims vs maxFiles/malformed entry validation; 100k exact acceptance boundary test missing).
- **SYNC-01/ARCH-04 review fixes (`69bb1f4`, `8217cc1`):** two P1s fixed: (1) quadratic/repeated full-cache rewrite checkpointing at the 50k cap (every 200 hashes re-encoded/rewrote whole cache; Store `stateFlow` re-decoded; binary-search full encodes over cap) → adaptive checkpoint cadence 200→doubling→4,000 entries + 2 s time-based; single-pass newest-first UTF-8 byte-measured encoder (no binary-search full encodes); normalized fast path; Store single-entry decoded-cache keyed by raw equality; (2) legacy hash migration ignored pause/cancel and never cleared hashing progress → migration/prehash/baseline cooperative stop/per-file `ensureActive`/finally + `finishHashing` immediate emit. P2s fixed: hashing progress label now wired in `TransferUi`/`ActiveTransferCard`/`NotificationContent` with phase gating/clamping/privacy; help text omissions; test gaps; Store rejects wrong-scope/mid-run disabled entries and filters scope; `recordKnown` seed checkpoints; UTF-8 byte cap; length-prefixed scope v2; `SafetyPaths` path validation; overflow-safe checkpoint math; strict duplicate-key/depth JSON scanner; engine method extraction (behavior-preserving) for JVM method-size limit; +19 tests. Delta P1 fixed in `8217cc1`: Store decoded-cache seeded with pre-trim list when encoding drops oldest entries to fit 8 MiB cap (memory/UI could show unpersisted entries until restart/bypass eviction) → `EncodedLocalHashCache` returns exact persisted newest suffix; Store seeds from persisted entries; Store-level 3-rule/60k→50k/8 MiB cold-restart test; plus P2s (v1 scope purge for rule on write/upgrade, hashing UI phase==SCANNING gating, done clamp). Final delta verification no P0/P1/P2.
- **Compatibility/state:** `AppSettings.localHashCacheEnabled` default off (legacy missing=false, corrupt non-boolean/whole-settings corrupt fail-safe) round-trips through StateCodec/ConfigArchive; cache JSON is a new separate Store key `local_hash_cache_json` excluded from ConfigArchive/debug/diagnostics/share and cleared on config import; archive payload schema remains v1 but `localHashCacheEnabled` is now always emitted, so older strict readers reject new archives (documented limit; new readers decode old archives); existing records/rules/profiles/archives remain readable. DAV-02 S2 adds a new pure file without changing existing sync behavior or state/config/archive formats.

#### Limits
- **DAV-02 S2:** pure module only; no engine/state/UI/client wiring, default unused/zero behavior change. S3 store excluded from ConfigArchive/backups/share, clear on rule delete/profile account change/identity change/import/toggle-off, atomic state+token+records commit only after record merge/safety with identity recheck, pending removals result markers only not persisted (old state/token remains so removals replay); S5 token-first full PROPFIND baseline (capture token before authoritative complete listing), pass account binding/identity/expected guards (optional guards must be passed by adapter; `expectedRequestToken` compared to stored state token not sent token), href/requestPath cross-checks owned by S1/caller, apply filters/reserved-name/encryption mapping when constructing engine `RemoteListing`, notes from malformed checksum count, use policy/pager/HTTP classification without masking auth errors/full confirmation/safety before commit/never derive remote deletes from REPORT; opaque tokens cannot be ordered only equal replay detectable bounded by 24 h/50/7 d full reconciliation/clock rollback; schema v1 no legacy v0 (missing/corrupt/unknown version → full PROPFIND); unknown JSON fields tolerated; `responseFallbackReason` does not simulate maxFiles/malformed-entry path checks (callers must check merge result); no Android/device tests; performance 10k entries ~0.34 s.
- **SYNC-01/ARCH-04:** opt-in default OFF (`localHashCacheEnabled=false`; owner decision pending on default/UI wording); entries retained while disabled until cleared/evicted/import/rule/profile changes; same-size+same-mtime stale-hash risk inherent heuristic (strict `verifyContents` users keep off/clear; destructive replace/delete/expiry/post-download/restore guards read fresh); fixed caps/checkpoint cadence; hashing progress reuses `SCANNING` phase; no per-rule toggle; cache excluded from config/debug/diagnostics bundles/no archive; archive payload schema remains v1 so older strict readers reject new archives because `localHashCacheEnabled` is always emitted (new readers decode old archives); scope-validated update only; no cross-run background worker beyond inline checkpoints; no Compose/device instrumentation tests.

#### Tests / Review
- **Main combined live-rclone verification on merged `1d00641` passed** (`/tmp/opencode/v08-phase2c-live.log`, `EXIT:0`, BUILD SUCCESSFUL): **1671 total = 1670 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 82 suites**; lint debug+release clean (6 pre-existing hints); debug+androidTest APKs built. Main XML total **215.31 s**; new/changed durations `SyncListingStateTest` 0.817 s, `LocalHashCacheTest` 3.763 s, `HashCacheIntegrationTest` 11.71 s, `TransferProgressTest` 0.012 s. Worktrees: DAV-02 S2 final `e383389` **1621 total = 1616 passed + 5 skipped, 80 suites** (`/tmp/opencode/v08-synclisting-fix.log`); SYNC-01/ARCH-04 final `8217cc1` **1634 total = 1629 passed + 5 skipped, 81 suites** (`/tmp/opencode/v08-hashcache-fix.log`). +87 tests/+3 suites vs Phase 8e base `09e2004` 1584/79: DAV-02 S2 +37/+1 (`SyncListingStateTest` 37); SYNC-01/ARCH-04 +50/+2 (`LocalHashCacheTest` 22, `HashCacheIntegrationTest` 27) + `TransferProgressTest` 15→16 (+1); support `EngineTestSupport.kt` (no count change).
- **Reviews:** DAV-02 S2 3 specialist reviews (spec/data-safety, implementation, tests/docs) no P0/P1 (pure module; caller contracts for S3/S5); P2s fixed `e383389`; delta verification no P0/P1 (P2 notes above; `REVIEW.md` §38). SYNC-01/ARCH-04 3 specialist reviews (data safety/design, implementation, tests/docs) no P0; two P1s (quadratic/repeated full-cache rewrite checkpointing; legacy hash migration ignored pause/cancel/progress cleanup) + P2s fixed `69bb1f4`; delta one P1 (Store decoded-cache pre-trim seeding) fixed `8217cc1`; final delta verification no P0/P1/P2 (P2 notes archive schema v1 forward-compat, owner default/wording decision, no Compose/device tests; `REVIEW.md` §39).

### Historical v0.8 Phase 8d/8e — SYNC-03 authenticated/digest-protected resume sidecars + QA-03 DAV protocol conformance tests (merged locally at `6028808`; pending docs commit/push/CI; **unreleased**, version remains `0.7.0`/10; v0.8.0 pending owner)

**Status:** merged into local development branch `feature/v1-webdav-sync` at `6028808` (7 commits ahead of `origin/main` `983898e`; no local `main`) on top of Phase 8c docs `983898e`; docs pending commit/push/CI. Commits since `983898e`: QA-03 `f7701c3` (`test: add DAV protocol conformance tests`, `feat/v08-qa03`) + `bd23f94` (`test: clarify DAV conformance test comments and examples`), merge `b31ef1f`; SYNC-03 `33b83ae` (`feat: authenticate and digest resume sidecars`, `feat/v08-sync03`) + `e4fae1c` (`fix: bind resume sidecars to profile and close verification gaps`, `feat/v08-sync03-fix`) + `3f6843a` (`fix: maintain receive digest for all resumed downloads`), merge `6028808`. Version remains `0.7.0`/10; v0.7.0 released 2026-12-31 at `fb1a215`; `v0.8.0` release pending owner. Statuses: **SYNC-03 Done-with-limits/Partial**; **QA-03 Partial/Done-with-limits** (tests-only). No build/deps/CI/scripts/version changes.

#### Added
- **SYNC-03 authenticated resume sidecars (`sync/ResumeSidecar.kt`, `sync/ResumeAuth.kt`, `sync/SyncEngine.kt`; new `ResumeSidecarTest` 11, changed `CrossRunResumeTest` 30→51, `EngineTestSupport.kt`)**: new pure deterministic bounded ASCII sidecar format v2 magic `WDS-RESUME-SIDECAR` version 2 with ordered fields: expected wire size (≤8 GiB), exact received wire-byte count, base64url ETag (≤512 bytes), encrypted flag, full SHA-256 of the received partial wire prefix, 128-bit profile-bound resume binding, HMAC-SHA256 tag; `MAX_BYTES=2048`. Strict decode rejects legacy v1/unknown versions/truncation/control/non-ASCII/duplicate/reordered/unknown fields/malformed encodings/invalid bounds/missing/wrong-length keys/bad tags and never throws on untrusted input. `DigestAccumulator` streaming SHA-256 with bounded buffer (64 KiB default capped 256 KiB), overflow/`maxBytes`, snapshot/incremental; constant-time `MessageDigest.isEqual`. `ResumeKeyProvider` injected via `EngineDeps.resumeKeyProvider` with default fail-closed `ResumeAuth.FAIL_CLOSED`; production `AndroidResumeKeyProvider` generates a 32-byte per-install SecureRandom secret wrapped with existing `KeystoreCrypto` AES-GCM using dedicated AAD `resume-sidecar-key:v1`, stored in app-private SharedPreferences `webdav_sync_resume_auth`/`resume_hmac_key_v1`, process-wide lock/cache/commit-result/read-back checks, corrupt/unreadable regeneration, returns null on Keystore/prefs failure. No plaintext names/password/base URL/account in sidecar; backups excluded (`allowBackup=false`, data extraction rules). 128-bit binding hashes profile/account/origin/local tree/rule/path identity (ruleId/profileId/canonical base URL/username/auth scheme/local tree URI/relative+remote path length-prefixed SHA-256, no plaintext; filename key unchanged; rule rename stable). Engine cross-run pair validation before any Range append/splice: key present, names/stat, bounded sidecar read, decode/HMAC, metadata match expected size/strong ETag/encrypted flag/128-bit binding, received>0 ≤ expected, temp size exact, positive mtimes ≤7-day age, streaming SHA-256 prefix digest constant-time. Invalid/tampered/forged/legacy/unauthenticated pairs discard temp+sidecar and full-redownload from byte 0; existing target/record untouched. Sidecar is checkpointed after each response append and refreshed on cancellation/retryable exhaustion only when new bytes were appended (progress-gated, no zero-progress retention drift); torn stale sidecar fails closed; cancellation during verification removes candidate temp+sidecar. Every download temp maintains a streaming wire digest (cross-run, unknown-size, key-unavailable fallback); `writeRaw` fails closed if digest missing; final temp re-verification runs whenever `resumeUsed`, fails closed if digest absent/mismatch, discards temp+sidecar/no promote/old local+record untouched. Encrypted rules digest ciphertext wire bytes; decryption/checksum ordering and DAV-09 checksum verification unchanged. Lazy `wa` open on first new byte (zero-byte ranged retries don't bump mtime); `resumeUsed` cleared on full-200 reset; sidecar I/O bounded/private; 7-day expiry sweep preserved; single full streaming prefix digest (no per-chunk digest list); in-place sidecar rewrite (`wt`) torn writes detected via HMAC/structure.
- **QA-03 DAV protocol conformance tests (`SyncCollectionConformanceTest` 9, `DavLockConformanceTest` 5, `WebDavClientConformanceTest` 13; tests-only)**: MockWebServer/real-client conformance for RFC 6578 sync-collection request bodies/parser (§3.8–§3.13 examples adapted for requested `resourcetype`; literal §3.8/§3.9 examples omit requested `resourcetype` → `MISSING_RESOURCETYPE` fail-closed; §5.1 `If`), RFC 4918 L1 lock builders/parsers/examples/error/multistatus/hostile inputs + rclone numeric token rejection, conditional `If`/ETag/COPY/MOVE/207/status sanitization/encoding, quota root Depth-0 non-mutating PROPFIND, Want-Digest/Digest checksum GET/PUT/HEAD/Range/PROPFIND + malformed inputs, capability probe OPTIONS/PROPFIND fallback. No production bugs found.

#### Changed / Fixed
- **SYNC-03 review fixes (`e4fae1c`, `3f6843a`):** profile-bound 128-bit resume binding (ruleId/profileId/canonical base URL/username/auth scheme/local tree URI/relative+remote path length-prefixed SHA-256, no plaintext; filename key unchanged, rule rename stable); streaming final temp digest re-verification before checksum/decrypt/promote when resumed; progress-gated sidecar refresh; process-wide-locked/cached key provider with commit check and pure helpers; cancellation-during-verification cleanup; `resumeUsed` reset on full-200 reset. Delta P1 fix `3f6843a`: final digest guard was skipped when `resumeUsed && resumeDigest==null` (ranged retry with `crossRunEligible=false`/key fail-closed) — digest is now maintained for every temp download, `writeRaw` always updates/fails closed, final re-verification runs whenever resumed and fails closed if absent; lazy `wa` open avoids zero-byte-retry mtime drift; full-engine auth/local-tree invalidation + password-absent sidecar tests added.
- **QA-03 review fixes (`bd23f94`):** RFC 5323 §5.17 internal cap 100000 wording, duplicate-href test, §3.8 literal comment + `MISSING_RESOURCETYPE` strictness note, distinct §9.10.8 example, parser-level no-DELETE-synthesis limitation documented.
- **Compatibility:** legacy v1 sidecars are strictly rejected and their temp+sidecar pairs discarded for a full redownload from byte 0; no other state/config/archive format changes; no production behavior change from QA-03 tests.

#### Limits
- **SYNC-03:** local attacker with app-private access + app Keystore/process access can forge (best-effort tamper-evidence, no device-backed HMAC); non-atomic in-place sidecar rewrite (torn writes detected not prevented); resume disabled fail-safe full redownload if key provider absent/Keystore failure; no sidecar/key support in ConfigArchive/backups; no Android/device instrumentation for the provider (pure JVM helpers + engine fail-closed tested); `AndroidResumeKeyProvider` process-wide lock is process-local not cross-process; cache not invalidated after runtime wipe/corruption until process restart (fail-safe next start); zero-byte `wa` mtime edge; sidecar codec accepts weak ETag (engine enforces strong).
- **QA-03:** partial PUT/chunk container not implemented/not covered; REPORT transport/token store/paging/engine fallback not implemented (raw OkHttp + direct parser tests only); L1 lock unwired (no WebDavClient LOCK/UNLOCK workflow); existing suites remain primary for exhaustive caps/fuzz/engine flows; suites overlap existing coverage moderately but add RFC literal/exact-wire/hostile cases. Strict fail-closed RFC example decisions: literal RFC 6578 §3.8/§3.9 examples omit requested `resourcetype` → `MISSING_RESOURCETYPE`; literal RFC 4918 §10.4.9 weak ETag with spaces rejected by strict RFC 9110 `etagc`; literal RFC 4918 §9.8.8/§9.9.6 empty `lock-token-submitted` rejected per §16 `(href+)`; sync-token `#` rejected; rclone numeric tokens rejected; `Second-0` rejected stricter than ABNF.

#### Tests / Review
- **Main combined live-rclone verification on `6028808` passed** (`/tmp/opencode/v08-phase2b-live.log`, `EXIT:0`): **1584 total = 1583 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 79 suites**; lint debug+release clean (6 pre-existing hints); debug+androidTest APKs built. Worktrees: SYNC-03 final `3f6843a` **1557 total = 1552 passed + 5 skipped, 76 suites** (`/tmp/opencode/v08-sync03-fix.log`); QA-03 `bd23f94` **1552 total = 1547 passed + 5 skipped, 78 suites** (`/tmp/opencode/v08-qa03.log`). +59 tests/+4 suites vs Phase 8c base `983898e` 1525/75: SYNC-03 +32/+1 (new `ResumeSidecarTest` 11 at 0.137 s, `CrossRunResumeTest` 30→51 at 46.441 s, support `EngineTestSupport.kt`); QA-03 +27/+3 (new `SyncCollectionConformanceTest` 9 at 0.329 s, `DavLockConformanceTest` 5 at 0.159 s, `WebDavClientConformanceTest` 13 at 0.760 s). Main XML total 200.36 s.
- **Reviews:** SYNC-03 3 specialist reviews (security/safety, implementation, tests/docs) all no P0/P1; P2s binding omitted profile/server/local tree identity, final temp digest not rechecked, 7-day retention extended by zero-progress refreshes, `AndroidResumeKeyProvider` commit result ignored/multi-instance race/per-file Keystore overhead, cancellation during verification orphan temp, `resumeUsed` not cleared on full-200 reset, codec allows weak ETags, missing/weak tests, production key is wrapped random 32-byte secret not device-backed HMAC — all fixed `e4fae1c`; delta verification found one remaining P1 (final digest guard skipped when `resumeUsed && resumeDigest==null`) fixed `3f6843a`; second delta no P0/P1 (P2 notes: sidecar no-base-URL assertion checks hostname only; streaming SHA-256 now runs on every fresh download bounded/micro overhead; zero-byte mtime test slightly indirect; `REVIEW.md` §36). QA-03 1 read-only review no P0/P1; P2 comment/citation issues fixed `bd23f94`; review noted strict fail-closed RFC literal decisions above (`REVIEW.md` §37).

### Historical v0.8 Phase 8c — DAV-02 S1 sync-collection primitives, DAV-07 L1 lock primitives, XFER-09 transfer diagnostics and ARCH-08 local metrics/history (merged locally at `122dec4`; pending docs commit/push/CI; **unreleased**, version remains `0.7.0`/10; v0.8.0 pending owner)

**Status:** merged into local development branch `feature/v1-webdav-sync` at `122dec4` (12 commits / 3 merges ahead of `origin/main` `f100017`; no local `main`) on top of Phase 8b docs `f100017`; docs pending commit/push/CI. Commits since `f100017`: DAV-02 `d48e2ca` (`feat: add RFC 6578 sync-collection protocol parser`, `feat/v08-dav02-s1`) + `0d83a02` (`fix: harden sync-collection parser contracts and validation`, `feat/v08-dav02-s1-fix`), merge `9095908`; DAV-07 `25f54bc` (`feat: add RFC 4918 lock protocol primitives`, `feat/v08-dav07-l1`) + `c6302be` (`fix: harden lock protocol primitives and percent-escape validation`, `feat/v08-dav07-l1-fix`) + `9a3d701` (`fix: reject malformed percent escapes in lock hrefs and strict status lines`), merge `910d62c`; metrics/diagnostics `25cde1e` (`feat: add transfer diagnostics and local sync metrics history`, `feat/v08-metrics`) + `42c7118` (`fix: harden observability bounds, partial-run metrics and redaction`, `feat/v08-metrics-fix`) + `4294241` (`fix: keep synced record remote size invariant for encrypted downloads`) + `43b59f2` (`test: strengthen deferred eviction and encrypted baseline tests`), merge `122dec4`. Version remains `0.7.0`/10; `v0.8.0` release pending owner. Statuses: **DAV-02 Partial — S1 protocol primitives only** (default unused, zero behavior change); **DAV-07 Research — L1 pure primitives delivered** (not wired, no behavior/capability/UI/storage change); **XFER-09 Done-with-limits/Partial**; **ARCH-08 Done-with-limits/Partial**. Research `/tmp/opencode/dav02-dav07-research.md` completed (RFC 6578/4918 citations, live rclone findings, designs, risk register); owner decisions pending on DAV-02 opt-in/fallback/removal confirmation/staleness/token persistence and DAV-07 go-no-go/noncompliant policy/UI visibility/templates, with technical recommendations recorded and none claimed decided.

#### Added
- **DAV-02 S1 sync-collection protocol primitives (Partial; `sync/SyncCollection.kt`, `SyncCollectionTest` 48)**: pure RFC 6578 `REPORT` request builder `buildReportBody(syncToken, syncLevel, limit)` (§6.1 element order, DAV namespace, escaped opaque token, empty initial token, `1|infinite`, optional `nresults` 1..100000, existing PROPFIND property set `resourcetype, getcontentlength, getlastmodified, getetag, getcontentmd5, checksum`); constants `REPORT_METHOD`, `REPORT_DEPTH 0`, `CONTENT_TYPE` and caps matching parser/client; `SyncLevel` + `syncLevelFor(recursive)`; strict bounded namespace-aware `parse(xml, requestPath, expectedOrigin?, limits?, initialSync=false)` + InputStream overload → `SyncCollectionResponse`; changed `SyncCollectionEntry` (href/relativePath, size -1 unknown, raw+parsed lastModified, isCollection/isDirectory, etag, checksum, malformed/`propsUnavailable` semantics; all-404 propstat yields changed entry with `propsUnavailable=true`); report-only `SyncCollectionRemoved` top-level 404 with no propstat (no remote delete synthesis/descendant expansion); child 403 `supported-report`/`sync-traversal-supported` fallback; request-URI 507 truncation flags `truncated`/`complete`/`nextSyncToken`; duplicate/contradictory hierarchy rejection `CONTRADICTORY_HREF`; `initialSync` removal rejection `INITIAL_SYNC_REMOVED_ENTRY` + wrong-namespace fail-closed; same-origin absolute href + strict decoded href descendant validation; XML hardening/caps; token helpers `validateSyncToken`/`isValidSyncToken`/`syncTokensEqual` (constant-time approximate; validates both); status-gated error-body helpers `parseErrorBody`/`isTokenExpiredResponse`/`isLimitExceededResponse`/`classifyHttpError`; padded token/href rejected; negative size becomes -1; `ctag` removed (non-standard). Intentional fail-closed strictness: multi-href responses, query/fragment hrefs, token `#`, padded token/href, non-declaration PIs rejected. Limits: no `WebDavClient`/`RemoteApi` REPORT transport/retry idempotence/MockWebServer matrix (S4), no token/snapshot store/merge/reconciliation (S2/S3), no engine opt-in/fallback/safety wiring (S5), callers must pass origin + apply `SafetyPaths`/rule-root, removed collections reported only, no sync-token logging/redaction integration, parser cannot prove server completeness on initial reports (S2/S5 contract + periodic full reconciliation); owner decisions pending.
- **DAV-07 L1 lock protocol primitives (Research; `sync/DavLock.kt`, `DavLockTest` 19, `DavConditionalTest` +1)**: pure RFC 4918 LOCK create/refresh + UNLOCK request builders with strict XML escaping; explicit required `Depth` enum validation (infinity explicit-only warning; future engine must enforce Depth 0 file-only and never lock unmapped/root — unmapped LOCK creates an empty resource); validated Timeout bounds (`Second-N` 1..2^32-1, case-insensitive ABNF; `Second-0` rejected documented stricter fail-safe); body-less refresh with `If: (<token>)`; strict `Lock-Token` Coded-URL parsing/formatting; lock-token validator parity with `DavConditional` absolute-URI + RFC 3986 percent-escape validation (both modules updated: malformed `%` escapes rejected); bounded namespace-aware parsers for `lockdiscovery`/`supportedlock`/`DAV:error` (String/InputStream; strict XML well-formedness, DTD/entity rejection, caps, linear text accumulation); bounded PROPFIND multistatus extraction `parseLockDiscoveryFromMultistatus`/`parseSupportedLockFromMultistatus`; strict error content models/`hrefsByCondition`/status mapping `expectedConditionsForHttpStatus` (non-standard `no-such-lock` ignored/documented); models `LockScope`/`LockDepth`/`LockType`/`LockTimeout`/`ActiveLock`/`LockDiscovery`/`SupportedLockInfo`, fail-closed capability helpers, timeout expiry/refresh-margin helpers; redacted `toString` for tokens. Not wired: no behavior/capability/UI/storage change. Limits/follow-ups: L2 capability/state persistence (`ServerCapabilities` scopes/lockDiscoverySupported, opt-in rule flag/lease codec/archive) deferred; L3+ client/engine locking deferred/research (recommendation: research/defer engine locking; live rclone v1.76.1 LOCK non-compliant bare numeric tokens/404 lockdiscovery/201 existing LOCK strict rejection; locks advisory RFC 4918 §7.2; keep strict `DavConditional`; file Depth 0 exclusive only if ever wired; keep `If-Match`; narrow 405/501/415 fallback only; abort on 423/412/409/auth/noncompliant/lost; UNLOCK finally; no auto-retry LOCK); multistatus matching exact validated href equality no normalization/trailing-slash equivalence.
- **XFER-09 transfer diagnostics + ARCH-08 local sync metrics/history (`sync/TransferDiagnostics.kt`, `sync/SyncMetrics.kt`, `data/Models.kt`, `data/StateCodec.kt`, `data/Store.kt`, `sync/DiagnosticsBundle.kt`, `sync/LogRedaction.kt`, `sync/SyncEngine.kt`, `sync/WebDavClient.kt`, `ui/App.kt`, `ui/SecurityUi.kt`, `ui/SyncPresentation.kt`, `worker/SyncWorker.kt`; `TransferDiagnosticsTest` 8, `SyncMetricsTest` 30, `StoreObservabilityTest` 3)**: stable transfer error classes/status mapping (401/403/404/408/409/412/413/423/424/429/507/5xx/network/TLS/checksum/protocol/cancel/IO), safe labels, deterministic entry/summary formatting, bounded collector; per-transfer local-only entries with logical relative path + structured fields (no raw exception prose/URLs/credentials/server bodies), caps 50/run + 100 global, `diagnosticsOmitted` counts per-run + global evictions (except batches without any history metric, documented limitation), logs remain capped 200; engine injectable monotonic clock; retry count via `RemoteApi.requestRetryCount` default 0 + WebDavClient interceptor/417/Digest-auth replay/range retries (OkHttp-internal transparent retries uncounted, documented); ambiguous PUT recovery separate flag; separate plaintext vs wire bytes (encrypted unknown `-1`, plain unknown plaintext); checksum verified/resume used/HTTP status/error class/quota/safety/paused/cancelled; failed-attempt bytes excluded; new safe messages 408/412/500/502/504; run-history models/aggregation/retention 50 runs, overflow-safe totals, IEC bytes + duration formatting, per-rule summaries/history rows, bounded normalization (path 512/ruleId 128/enum 64/control strip/surrogate-safe truncation); `AppState.transferDiagnostics`/`runMetrics` persisted via StateCodec+Store keys `transfer_diagnostics_json`/`run_metrics_json` (legacy defaults/corrupt fail-closed/normalization/caps/atomic `recordSyncObservability` with corrupt backup); partial run counters via `RuleRunStats`/`RuleRunFailure` (cancel/exception preserve actual counts, records/stop behavior preserved); `DownloadedFile.wireBytes` separate from non-negative `SyncedFileRecord.remoteSize` (ConfigArchive/Planner invariant preserved); Home summary + recent 3 runs; Logs summary + recent 5 runs + recent 5 diagnostics (card inside LazyColumn) via redacted display paths + SyncPresentation helpers; `UNKNOWN` labels for corrupt enum fields; DEFERRED coalescing same rule/reason moved to newest/end; ConfigArchive excludes observability like logs; no telemetry/network/permissions. Limits: failed bytes excluded, expiry sweeps/user conflict resolution not individual diagnostics, cancellation before/outside rule may lack history entry, repeated deferrals with changed reason/real run append, batch without history drops global eviction count, no archive retention/import, no Compose/device tests.

#### Changed / Fixed
- **DAV-02 S1 review fixes (`0d83a02`):** contradictory ancestor/descendant and removed-collection+changed-member/descendant hierarchy rejection (`CONTRADICTORY_HREF`; changed file + descendant allowed per RFC 6578 §3.5.1/3.5.2); `initialSync` context (`INITIAL_SYNC_REMOVED_ENTRY`, `WRONG_NAMESPACE` fail-closed; token-only OK, non-DAV response ignored); cleared fallback/truncation/error fields and `ok && complete` gating docs; status-gated error-body flags; all-404 propstat → changed entry `propsUnavailable=true`; XML robustness (surrogate/padded/mixed CDATA whitespace); padded token/href rejected; negative size -1; stronger tests. P2s fixed: error-body raw flags status-gated, stricter-than-RFC shape handling documented, test gaps closed.
- **DAV-07 L1 review fixes (`c6302be`, `9a3d701`):** quadratic XML text accumulation fixed with linear StringBuilder; stream cap over-read fixed; `parseTimeout` trim/controls; malformed percent escapes rejected with RFC 3986 validation parity in `DavLock` + `DavConditional`; XML well-formedness strictness; all-lockentry cap (not only returned entries); bounded `parseLockDiscoveryFromMultistatus`/`parseSupportedLockFromMultistatus`; strict error models/href association/status mapping; case-insensitive ABNF Depth/Timeout; redacted `toString`; final fix rejected malformed percent escapes in lockroot/`DAV:error` hrefs and strict propstat status line parsing; docs/tests.
- **XFER-09/ARCH-08 review fixes (`42c7118`, `4294241`, `43b59f2`):** bounded persisted/displayed strings (path 512/ruleId 128/enum 64, control stripping, surrogate-safe truncation; server hrefs/paths never persisted raw); normalization at StateCodec/Store/merge/bundle/UI; chunked diagnostic redaction; partial run counters preserved via `RuleRunStats`/`RuleRunFailure` on cancel/mid-run exception; empty-state debug bundle shape unchanged via SecurityUi null summary + zero-summary omission; `UNKNOWN` labels for corrupt enum-like values; global-cap diagnostic evictions counted in `diagnosticsOmitted`; single quota-blocked conflict diagnostic; encrypted unknown-size wire bytes `-1`; Digest replay/417 retry counting; Logs card moved into LazyColumn; DEFERRED coalescing. Second fix kept `SyncedFileRecord.remoteSize` non-negative invariant for encrypted downloads (separate `DownloadedFile.wireBytes`, `effectiveRecordRemoteSize` fallback, diagnostics wire `-1` encrypted unknown only) so ConfigArchive validation and Planner direct-size comparisons stay correct; final tests strengthened deferred eviction and encrypted baseline assertions.
- **State/config compatibility:** new `AppState.transferDiagnostics`/`runMetrics` decode to empty for legacy/missing state (ok=true), corrupt JSON fails closed with backup, decoded values normalized/capped; existing records/rules/profiles/logs/archive formats remain readable; `ConfigArchive` excludes observability collections like logs and is unaffected by import. New `DavConditional` token validation rejects malformed `%` escapes (test addition only); DAV-02/DAV-07 modules add new files without changing existing sync behavior.

#### Limits
- **DAV-02 (Partial S1):** no REPORT transport/retry/MockWebServer matrix (S4), no token/snapshot store/merge/reconciliation (S2/S3), no engine opt-in/fallback/safety wiring (S5), removed collections reported only, callers must pass origin + apply SafetyPaths/rule-root, no sync-token logging/redaction integration, fail-closed strict shapes (multi-href, query/fragment hrefs, token `#`, padded values, non-declaration PIs), parser cannot prove initial-report completeness; `ctag` removed; owner decisions pending.
- **DAV-07 (Research L1):** pure primitives only, not wired/no capability/UI/storage change; L2 and L3+ deferred/research; rclone live LOCK non-compliant strict rejection; locks advisory only (RFC 4918 §7.2); if engine ever wired, file Depth-0 exclusive only, keep `If-Match`, abort on 423/412/409/auth/noncompliance/lost lock, UNLOCK finally, no auto-retry LOCK; exact href matching only; owner decisions pending.
- **XFER-09/ARCH-08:** failed-attempt bytes excluded; expiry sweeps/user conflict resolution not individual diagnostics; cancellation before/outside rule may lack history entry; repeated deferrals with changed reason/real run append; batch without history drops global eviction count; OkHttp internal transparent retries uncounted; no archive retention/import; logs remain capped 200; no Compose/device tests.

#### Tests / Review
- Main combined live-rclone verification on `122dec4` passed (`/tmp/opencode/v08-phase2-live.log`, `EXIT:0`): **1525 total = 1524 passed + 1 rclone skip, 0 failures/errors, 75 suites** (lint debug+release clean, 6 pre-existing hints; debug+androidTest APKs built). Worktree snapshots: DAV-02 S1 fix `0d83a02` **1450 total = 1445 passed + 5 skipped, 71 suites**; DAV-07 L1 fix `9a3d701` **1422 total = 1417 passed + 5 skipped, 71 suites**; metrics fix final `43b59f2` **1457 total = 1452 passed + 5 skipped, 73 suites**. +123 tests/+5 suites vs `f100017` 1402/70: new `SyncCollectionTest` 48 (0.149 s), `DavLockTest` 19 (0.687 s), `TransferDiagnosticsTest` 8 (0.003 s), `SyncMetricsTest` 30 (1.216 s), `StoreObservabilityTest` 3 (0.424 s); changed `ConfigArchiveTest` 44→46 (53.041 s), `DavConditionalTest` 5→6 (0.042 s), `DebugBundleExportTest` 10→11 (1.444 s), `DiagnosticsBundleTest` 22→25 (2.879 s), `LogRedactionTest` 58→60 (7.533 s), `SecurityUiTest` 13→14 (0.059 s), `WebDavTransportAndStatusTest` 22→25 (1.512 s), `WebDavUrlAndCodecTest` 32→34 (0.038 s); support `EngineTestSupport.kt`. Main XML total 189.325 s.
- Reviews: 3 specialist reviews each group found no P0; DAV-02 P1s fixed `0d83a02`, delta verification no P0/P1 (P2 test gaps non-DAV responsedescription/stream initial-sync removal, expanded-name duplicate attrs via different prefixes, bounded hierarchy prefix allocation; `REVIEW.md` §33); DAV-07 P1 quadratic XML accumulation + P2s fixed `c6302be`, delta P1 href percent escapes/status line fixed `9a3d701`, quick delta no P0/P1 (P2 `%Z` test gap; `REVIEW.md` §34); XFER-09/ARCH-08 P1s fixed `42c7118`, delta two P1s remoteSize invariant fixed `4294241`, second delta no P0/P1 production with P2 test weaknesses fixed `43b59f2` (`REVIEW.md` §35).

### Historical v0.8 Phase 8b — per-profile and per-rule bandwidth limits (XFER-04; merged locally at `8ab3752`; pending docs commit/push/CI; **unreleased**, version remains `0.7.0`/10; v0.8.0 pending owner)

**Status:** merged into local development branch `feature/v1-webdav-sync` at `8ab3752` (3 ahead of `origin/main` `7781f62`; no local `main`) on top of the Phase 1 docs/PR; docs pending commit/push/CI. Commits since `7781f62`: `5f65bbe` (`feat: add per-profile and per-rule bandwidth limits`, `feat/v08-bandwidth`), `3fad070` (`fix: wire bandwidth pause/cancel and harden limiter edges`, `feat/v08-bandwidth-fix`), merge `8ab3752`. Version remains `0.7.0`/10; `v0.8.0` release pending owner. XFER-04 status: **Done-with-limits/Partial**.

#### Added
- **XFER-04 bandwidth limits (`sync/Bandwidth.kt`, `ui/BandwidthUi.kt`, `data/Models.kt`, `data/StateCodec.kt`, `sync/ConfigArchive.kt`, `sync/WebDavClient.kt`, `sync/WebDavClientConfig.kt`, `sync/SyncEngine.kt`, `worker/SyncWorker.kt`, `ui/SyncViewModel.kt`, `ui/App.kt`)**: units **KiB/s (1024 B/s)**, `0` = unlimited, valid range **0..1_000_000**. `AppSettings` gains 4 global fields (`uploadLimitKiBps`, `downloadLimitKiBps`, `meteredUploadLimitKiBps`, `meteredDownloadLimitKiBps`, default 0); `FolderRule` gains 4 nullable overrides (`null` = inherit global, explicit `0` = unlimited). `StateCodec` normalizes invalid/negative/wrong-type globals to 0 and clamps above max, normalizes invalid rule overrides to null/inherit while preserving explicit 0, and retains existing corrupt-settings fail-closed behavior; `ConfigArchive` strictly rejects out-of-range globals/rule overrides (null/0/max valid); `RuleIdentity.sameIdentity` excludes all bandwidth fields so edits never clear records; FormPreservation/templates preserve values. Pure `Bandwidth.kt` provides `BandwidthLimits`/`Bandwidth.resolve` effective global vs per-rule resolution + `meteredNetwork` (unmetered/Wi-Fi vs metered/mobile, conservative unknown/missing/disconnected → metered), validation/formatting/summaries, and injectable `BandwidthRuntime`. Token-bucket `BandwidthLimiter` uses burst `min(rate, 64 KiB)`, thread-safe aggregate reservation, injectable monotonic clock/sleep, ≤1 MiB chunking, ≤50 ms interrupt-aware sleep slices, unlimited no-op fast path, synchronized no-double debt refund on aborted wait/throw/release, and overflow-safe math; one upload + one download limiter per WebDavClient/rule run is shared across streams/transfers, and predicates are re-checked each slice. `ThrottledInputStream`/`ThrottledOutputStream` (+ Okio sources/sinks) pace read/write/skip, delegate and re-pace mark/reset, validate off/len/overflow bounds before sleeping, treat `len == 0` as no-op, and propagate close/flush/errors. Only PUT request bodies and GET/Range response bodies are throttled (wire bytes including encrypted ciphertext); control requests/headers/probes/stat/quota/picker connection-test/MKCOL/DELETE/COPY/MOVE/PROPFIND are never throttled; composes with progress/checksum/DigestSet/quota/safety. Settings adds a “Bandwidth limits” card with 4 validated KiB/s fields (0 unlimited) and help explaining body-only transfers, shared per-run limits, and that schedules/conditions gate runs (no separate bandwidth schedule/window); FolderForm adds a per-rule override toggle/fields (blank = inherit, 0 = unlimited, global defaults shown, validation, preview), with effective summaries/review/conditions card chip/inspector and pure `BandwidthUi.kt` helpers/tests.

#### Changed / Fixed
- **Pause/cancel and runtime wiring (P1 review fix in `3fad070`)**: engine wires `TransferControl` pause/cancel to cooperative **release** and coroutine-job cancellation to hard-cancel+release; **uploads never abort mid-PUT** (pause/cancel releases pacing so the current PUT finishes intact at link speed and the engine stops at the next safe file boundary; no partial remote overwrite); **downloads** release pacing and finish quickly with clean temp/resume state, and worker cancellation hard-aborts waits with existing temp/resume cleanup. In-flight files still transfer remaining bytes at full link speed on pause/cancel (bounded by the network, not the cap); limiter checks every ≤50 ms slice. Production `RemoteFactory`→factory→`WebDavClientConfig`→`WebDavClient` passes the real runtime (not defaults), and `resolveConflicts` metered limits are wired from UI via `SyncViewModel.currentNetworkMetered`/pure `networkMeteredFromState`. Metered detection uses the worker's live active-network snapshot with conservative metered fallback, manual sync writes a `KEY_METERED_NETWORK` input hint fallback, and pure `resolveMeteredNetwork` implements precedence; the network profile is sampled once per run (mid-run Wi-Fi→mobile handoff keeps sampled limits until the next run, documented). Corrupt persisted bandwidth values fail open to unlimited/inherit (documented). Review P2s fixed: limiter debt refund, skip pacing, write bounds, real-time concurrency test flake, conflict-resolution metered wiring, sampled-once profile, corrupt fail-open docs, and test gaps (worker hint precedence, VM helper, factory→client integration, injected cancel predicate, encrypted/quota/checksum composition, 206 shared limiter, control bypasses stat/probe/quota/MOVE/COPY).
- **State/config compatibility:** new bandwidth fields default to 0/unlimited (global) and null/inherit (rule) for legacy state/archives and round-trip through StateCodec/ConfigArchive; rule override explicit 0 remains distinct from null/inherit; existing record/rule/profile formats remain readable.

#### Limits
- No cross-rule concurrency (rules remain sequential; fresh limiters per rule run); pause/cancel upload finish-at-link-speed residual; network profile sampled once per run (mid-run network handoff applies next run); corrupt persisted values fail open to unlimited/inherit; no separate bandwidth schedule/window (existing schedules/conditions gate runs); no Compose/device instrumentation tests.
- One P2 doc-only note from delta verification: `sync/Bandwidth.kt:45` KDoc still calls the `cancelled` predicate “test-only” although production download hard-cancel now uses it (`WebDavClient.kt:227`), contradicted by `Bandwidth.kt:188-190,228-232`.

#### Tests / Review
- Main combined live-rclone verification on `8ab3752` passed (`/tmp/opencode/v08-bandwidth-live.log`, `EXIT:0`): **1402 total = 1401 passed + 1 rclone skip, 0 failures/errors, 70 suites**; worktree `/tmp/opencode/wt/v08-bandwidth-fix` XML: **1402 total = 1397 passed + 5 skipped, 0 failures/errors, 70 suites**; lint debug+release clean (6 pre-existing hints), debug+androidTest APKs built. +55 tests/+2 suites vs Phase 1 `7781f62` 1347/68: new `BandwidthTest` 33 (1.731 s), `BandwidthUiTest` 5 (0.015 s); changed `ConfigArchiveTest` 43→44, `RulesAndWorkerTest` 44→46 (+2; Phase 1 doc listed 45 but base test/XML count is 44), `WebDavClientTest` 74→86, `WebDavUrlAndCodecTest` 30→32. Main XML total ~187.7 s; worktree ~136.5 s.
- Reviews: 3 specialist reviews (safety, implementation, tests/docs) found no P0; P1 production pause/cancel did not interrupt bandwidth waits + P2s fixed `3fad070`; delta verification complete: **no P0/P1**, all P1/P2 closed (only the P2 doc-only KDoc note above; `REVIEW.md` §32).

### v0.8 Phase 1 — quota preflight, checksum verification, server presets, performance harness and fuzz tests (merged locally at `c88a7b9`; pending docs commit/push/CI; **unreleased**, version remains `0.7.0`/10; v0.8.0 pending owner)

**Status:** merged into local development branch `feature/v1-webdav-sync` at `c88a7b9` (4 ahead of `origin/main` `7017f67`; no local `main`) on top of post-release docs; docs dirty pending commit/push/CI. Commits: `73097dc` (`test: add performance harness and fuzz property tests`, `feat/v08-perf-fuzz`), `1515a11` (`feat: add quota preflight, checksum verification and server presets`, `feat/v08-dav`), `56aae78` (`fix: persist checksum mismatch protection and harden quota/preset behavior`, `feat/v08-dav-fix`), merge `c88a7b9` (DAV merged onto `73097dc`). Version remains `0.7.0`/10; `v0.8.0` release pending owner.

#### Added
- **DAV-08 quota display and upload preflight (Done-with-limits/Partial; `sync/Quota.kt`, `sync/WebDavClient.kt`, `sync/SyncEngine.kt`, `ui/ServerSettingsUi.kt`, `ui/App.kt`, `worker/NotificationContent.kt`, `worker/SyncWorker.kt`)**: `QuotaResult`/`QuotaPreflight` model, IEC formatting, used-percent, validation/overflow guards; `uploadWireBytes` matches WDS3/WDS4 padded encrypted wire sizes for uploads, replaces and conflict copies; late-conflict lazy quota budget/fail-open note. `WebDavClient.fetchQuota` performs a non-mutating Depth-0 root quota-only PROPFIND and returns a structured result for unsupported/malformed/HTTP/network failures, propagates cancellation, maps interrupted I/O and reports redirect diagnosis. Engine preflights once per rule when uploads/replace/conflict-copy uploads are planned and persisted `quotaSupported != false`; blocks all planned uploads/replace/conflict-copy uploads before MKCOL/transfer when remaining < planned wire bytes, records/protects paths, lets downloads/deletes continue, counts actual `quotaBlockedUploads`, emits the exact blocked message; unknown/unsupported/fetch-error/unknown-size fail open with note while known lower-bound overflow blocks; remaining budget decremented by actual `remoteSize`. Worker treats quota-only failures as immediate FAILURE vs mixed bounded retry; adds quota-specific notification remediation hint and privacy-safe worker log hint. UI adds quota lines with IEC/% on cards/form/report/share labeled `reported at last connection test`. Limits: no Depth-1 quota fallback, no cross-rule cache, no periodic refresh (stale race), 206 Digest ignored, no rollback of a corrupt remote object.
- **DAV-09 server checksum verification (Done-with-limits/Partial; `sync/Checksum.kt`, `sync/PropfindParser.kt`, `sync/WebDavClient.kt`, `sync/SyncEngine.kt`, `sync/Planner.kt`, `data/Models.kt`, `data/StateCodec.kt`, `sync/ConfigArchive.kt`)**: strict `getcontentmd5` hex/base64 MD5 and RFC 3230 `Digest` header parsing (comma lists, base64/hex, aliases, unknown/malformed/oversize caps), generic `checksum` `alg=digest` (digest XML alias parsed but not requested), strongest algorithm selection SHA-512 > SHA-256 > MD5, constant-time compare, streaming helpers and cached/reset `DigestSet` for request replays. Sends `Want-Digest: sha-256,md5` on GET/PUT/HEAD; PropfindParser requests `getcontentmd5` + `checksum`, parses `getcontentmd5`/`checksum`/`digest`, ignores malformed values with note; `RemoteEntry` gains optional checksum. Client adds checksum-aware GET/PUT/HEAD/Range/Full/Partial/Head/GetResponse/PutResult hooks preserving legacy APIs and `RemoteApi` defaults. Engine verifies downloads from listing + Full GET response `Digest` over raw wire bytes before decrypt/promote (ciphertext for encrypted); mismatch discards temp, protects record, leaves old local untouched and creates no record. Checksum mismatch persists a `SyncedFileRecord.integrityMismatch=true` marker (StateCodec/ConfigArchive legacy default false) so the next run never silently BASELINEs or accepts the corrupt remote: Planner treats marked both/remote-only paths as conflict, local-only re-uploads when allowed, never deletes local; engine never conflict-copies/restores corrupt remote for marked paths; explicit KEEP_LOCAL/KEEP_REMOTE resolution exits safely; a verified transfer replaces the marker with a clean record. Upload verifies PUT response checksum over actual wire bytes including encrypted/spooled/replayed digest-auth/417; ambiguous recovery HEAD checksum verified when present; mismatch fails safe with no record. 206 partial response `Digest` is documented as ignored (range-only) while listing checksum still applies. Limits: no vendor Nextcloud/OC props, capability fields stay unknown, legacy APIs unchanged, corrupt remote not auto-deleted, streaming verification cancellation limit, marker resolution requires explicit conflict resolution/transfer.
- **DAV-13 server presets and fallbacks (Partial/Done-with-limits; `sync/ServerPresets.kt`, `data/Models.kt`, `data/StateCodec.kt`, `sync/ConfigArchive.kt`, `sync/SyncEngine.kt`, `ui/ServerSettingsUi.kt`, `ui/App.kt`)**: explicit presets `STANDARD`, `LEGACY_WEAK_ETAG`, `HTTP1_CONSERVATIVE`, `LEGACY_COMPAT`, `NO_DEPTH0_STAT` apply only their documented fields preserving other fields; exact changes/risk/resulting active limits/retained-risk notes; detect exact/custom mismatch; recommendation filtering skips active/no-op/healthy/unknown and is never auto-applied. New `ServerProfile` fields `allowWeakServerEtags=false` and `disableDepth0Stat=false` with StateCodec/ConfigArchive strict/legacy defaults; corrupt non-boolean fails profile decode. Engine effective weak compat = rule OR profile; `disableDepth0Stat` skips post-upload stat baseline and fails closed pre-mutation stat replace/delete/conflict unless weak compat is on; same-size remote edit risk window before next listing documented/tested. UI adds preset selector with scrollable confirmation dialog showing exact changes/resulting active limits/risk, applies recommended preset only if the report suggests it plus confirmation targeting the next applicable preset, shows active preset/limits on form/cards/report hints. Limits: no silent fallback, no rule rewriting, no Compose instrumentation tests.
- **ARCH-07 performance harness (Done-with-limits/Partial; `PerformanceHarnessTest` 9, `scripts/perf-harness.sh`)**: 9 deterministic benchmarks (10k/100k planner, encrypted conflict-heavy, 50k filters, 10k-entry XML, 16 MiB streaming hash, 10k Unicode URLs/paths, 5k URL normalization, 10k StateCodec) with generous ~6 s thresholds and `PERF` markers. Executable `scripts/perf-harness.sh` supports `--quick`, `--report`, `--root`, `--ambient-env`/`--no-project-env`, `--help`, extracts per-test timings/markers into a report and emits no secrets. Full worktree report: suite_time 2.525 s; test XML on main: 3.081 s; markers 55–769 ms against 10–15 s ceilings. Limits: formatter-sensitive XML parsing, non-atomic report write, no self-tests for some flags, no PBKDF2 benchmark/fuzz, reference oracle shares filter methods.
- **QA-04 fuzz/property tests (Done-with-limits/Partial; `FuzzPropertyTest` 7)**: deterministic seeded tests covering file filter never-throw/fail-closed, Planner invariants across modes/encrypted/tombstones/filters, hostile XML depth/node caps, URL/path roundtrip/no-double-encoding, StateCodec corrupt JSON fallback, pre-KDF ConfigArchive malformed headers, and LogRedaction random-secret leak check; main XML 1.876 s. Limits: wall-clock fuzz assertion, reference oracle shares filter methods, no sidecar/chunk-manifest/conflict-policy-matrix/version-rotation/KeyStore crypto fuzz yet.

#### Changed / Fixed
- **DAV review fixes (`56aae78`)**: upload checksum mismatch now persists the integrity-mismatch marker so next run cannot silently BASELINE-accept corrupt remote bytes; encrypted/padded quota planned wire-byte undercount fixed (upload/replace/conflict copies use exact WDS3/WDS4 padded sizes); associated P2s fixed (quota/preset hardening). New/changed suites: `QuotaAndChecksumTest` 33, `ServerPresetsTest` 11; changed `ConfigArchiveTest` 42→43 (integrity marker roundtrip), `PropfindParserTest` 19→20 (checksum properties), `ServerSettingsUiHelpersTest` 13→14 (quota/preset UI helpers), `WebDavClientTest` 72→74 (checksum request/response), `WebDavUrlAndCodecTest` 27→30 (profile preset fields/legacy/corrupt, record marker).
- **State/config compatibility:** `SyncedFileRecord.integrityMismatch` defaults false for legacy records and round-trips through StateCodec/ConfigArchive; `ServerProfile.allowWeakServerEtags`/`disableDepth0Stat` default false for legacy profiles and corrupt non-boolean fails profile decode; existing record/profile formats remain readable.

#### Limits
- **DAV-08:** no Depth-1 quota fallback, no cross-rule cache, no periodic refresh (stale race documented), 206 Digest ignored, no rollback of a corrupt remote object; quota display tied to last connection test.
- **DAV-09:** no vendor Nextcloud/ownCloud checksum properties, capability fields stay unknown, legacy APIs unchanged, corrupt remote not auto-deleted, streaming verify cancellation limit, integrity marker requires explicit conflict resolution/transfer; 206 partial response Digest ignored (range-only).
- **DAV-13:** no silent fallback, no rule rewriting, no Compose instrumentation tests; same-size remote edit risk window before next listing remains when stat disabled (documented/tested).
- **ARCH-07/QA-04:** formatter-sensitive XML parsing, non-atomic report write, no self-tests for some perf-harness flags, no PBKDF2 benchmark/fuzz, wall-clock fuzz assertion, reference oracle shares filter methods, remaining fuzz surfaces (sidecar/chunk manifests, conflict matrix, version rotation, KeyStore crypto) not covered.

#### Tests / Review
- Main combined live-rclone verification on `c88a7b9` passed (`/tmp/opencode/v08-phase1-live.log`, `EXIT:0`): **1347 total = 1346 passed + 1 rclone skip, 0 failures/errors, 68 suites**; lint clean (6 hints); debug+androidTest APKs built. Worktree equivalents: `/tmp/opencode/wt/v08-perf-fuzz` 1295 total (1290 passed + 5 skipped, 66 suites), `/tmp/opencode/wt/v08-dav-fix` 1331 total (1326 passed + 5 skipped, 66 suites). +68 tests/+4 suites vs v0.7.0 baseline 1279/64: new `PerformanceHarnessTest` 9, `FuzzPropertyTest` 7, `QuotaAndChecksumTest` 33, `ServerPresetsTest` 11; changed `ConfigArchiveTest` 42→43, `PropfindParserTest` 19→20, `ServerSettingsUiHelpersTest` 13→14, `WebDavClientTest` 72→74, `WebDavUrlAndCodecTest` 27→30.
- Reviews: perf/fuzz 1 review no P0/P1 (P2 notes: non-atomic report, formatter-sensitive XML parsing, no script self-tests for some flags, wall-clock fuzz assertion, reference oracle shares filter methods); DAV-08/09/13 3 specialist reviews no P0, P1s (upload checksum mismatch lost next-run BASELINE silent acceptance; encrypted/padded quota undercount) + P2s fixed `56aae78`; delta verification complete no P0/P1 (P2 note double late-quota skip note; `REVIEW.md` §§30–31).

### Fixed (historical v0.7.0 post-release hotfix, superseded by unreleased v0.8 Phase 1 above)
- **QA-07 release-check parser hotfix (`81ccd57`, post-release):** `scripts/release-check.sh` now parses both legacy `Signer #N certificate ...` (v1) and `Vx.y Signer: certificate ...` (v2/v3) `apksigner verify --print-certs` output, deduplicates repeated signer DN/SHA-256 entries from mixed v1/v3 output, requires every signer CN to match `--expected-cn`/`RELEASE_CHECK_EXPECTED_CN`, and ignores SHA-1/MD5 digest lines. The real v0.7.0 release APK V3-only signer output now passes the APK signature check (`scripts/release-check.sh` 1422 lines; `scripts/release-check-test.sh` 220 assertions passed). Hotfix CI run `52927249026` on `81ccd57` succeeded (build + live-webdav). Worktree clean-git failure during local verification was only because the tested tree was dirty; tag `v0.7.0` remains at `fb1a215` (post-release hotfix/docs are not in the tag).

## [0.7.0] - 2026-12-31

### Summary
- **Everyday power & server compatibility.** v0.7.0 completes the v0.7 phases 1–8: capability probe/health and certificate management hardening, advanced filters/templates/rule health, schedules/conditions/reliability, app lock/log redaction/debug bundle export, encrypted configuration archive and transfer dashboard/notifications, automation runtime/deep links/plugin wiring, safety brakes/root protection/DAV conditionals, release checklist automation and MediaStore camera backup, and certificate expiry warnings with capability report Copy/Share UI.
- **Released 2026-12-31 at `fb1a215` (annotated tag `v0.7.0`; GitHub Release published/verified).** Version `0.7.0` (`versionCode 10`). GitHub Release workflow `52925532793` succeeded; published non-draft/non-prerelease assets `webdav-sync-v0.7.0.apk` (2,565,681 B) + `SHA256SUMS`, downloaded checksum verified `ca9bdd1c62fcf0c7b77d8141cafcca11ac6ae933bd2e9d4183b5ccbb736f39bd  webdav-sync-v0.7.0.apk`, V3 signer DN `CN=WebDAV Sync, OU=Release, O=npnpatidar, L=India, ST=India, C=IN`, cert SHA-256 `b56f9df1b3e937f40c8194752ef3f06732666c7a6bb9a43b85595a5ad3aa948d`. Main CI on release commit `fb1a215` green (`52923520195` build + live-webdav success). Post-release QA-07 parser hotfix `81ccd57` on `origin/main` CI green (`52927249026`); tag `v0.7.0` remains at `fb1a215`. Prior `v0.6.0` released 2026-12-29 at `f4ce09a`.
- **Tests:** **1279 tests across 64 suites** — live-rclone verification passed on `b6c80b1` (`/tmp/opencode/v07-phase8-live.log`, `EXIT:0`): **1278 passed + 1 rclone skip**, 0 failures/errors; non-live worktree (`v07-polish`): **1274 passed + 5 `LiveWebDavTest` skipped**, 0 failures/errors. `lintDebug` + `lintRelease` clean (6 pre-existing hints); debug + androidTest APKs build clean.
- **Reviews:** all v0.7 phase reviews complete with no open P0/P1; documented P2 limitations and bounds remain in `REVIEW.md` §§14–29. Release verification complete: signed APK downloaded, `SHA256SUMS` verified, `apksigner verify --print-certs` V3 signer DN/cert SHA-256 confirmed; artifacts copied to `~/Download/webdav-sync-v0.7.0.apk` + `.SHA256SUMS` and `~/Download/webdav-sync-v0.7.0/`. Local signed release build on `fb1a215` passed full unit/lint/debug/androidTest/assembleRelease (1279 tests, 0 failures); local APK SHA-256 differs from the published CI-built asset due non-reproducible builds (published asset is authoritative, cert SHA matches).

### v0.7 Phase 8 polish — released in v0.7.0 (certificate expiry warnings + capability report copy/share UI; merged at `b6c80b1` on Phase 7 docs `255d73f` via `20d9ed6` feature `feat/v07-polish`; release commit `fb1a215`, tag `v0.7.0`; **worktree polish `/tmp/opencode/wt/v07-polish` XML: 1279 total = 1274 passed + 5 `LiveWebDavTest` skipped, 0 failures/errors, 64 suites**; **main combined live-rclone verification on `b6c80b1` passed (`/tmp/opencode/v07-phase8-live.log`, `EXIT:0`)** (1279 total = 1278 passed + 1 rclone skip, 0 failures/errors, 64 suites); +7 tests/+1 suite vs Phase 7 1272/63: new `CertExpiryUiTest` 6, `ServerSettingsUiHelpersTest` 12→13; lint debug+release clean (6 pre-existing hints); debug+androidTest APKs built; 2 specialist reviews complete with no P0/P1; version `0.7.0`/10)

#### Added
- **Certificate expiry warnings (SEC-05 done-with-limits, `ui/CertExpiryUi.kt` + `ui/App.kt`/`ui/ServerSettingsUi.kt`)**: pure X.509 expiry helpers parse PEM/DER bytes/bare Base64/PKCS#12 client chains through existing TLS helpers/fixtures with an injected clock, configurable 30-day default threshold, statuses OK/EXPIRING_SOON(days)/EXPIRED/UNPARSEABLE/UNKNOWN, leaf selection for chains, earliest expiry for custom CA bundles, ceil-day/boundary/overflow guards; malformed/blank input never throws; warning strings carry only safe labels and local dates. Server settings TLS section shows informational warnings (not save-blocking) for custom CA bundles and client cert chains after off-main decrypt/validation; server cards show an async off-main custom CA warning (no client cert there). Rotation remains manual via existing import/replace/remove; pinned SHA-256 fingerprint only reports UNKNOWN (no warning). Limits: no push notification/automated rotation, no Compose instrumentation tests, EXPIRING_SOON warning uses error red styling (P2), stale CA warning lingers briefly when the same profile's CA changes (P2), `CertExpiryUi` direct huge-input size cap is applied after trim/isBlank (P2; App paths bounded).
- **Capability report copy/share UI (UX-06 done-with-limits; DAV-01 Partial updated, `ui/App.kt`/`ui/ServerSettingsUi.kt`)**: `CapabilityReportDialog` adds Copy/Share buttons using the sanitized `capabilityReportClipboardText`/`capabilityReportShareText` builders (allowlisted structured output, no URLs/credentials/server free text, Unicode/surrogate/caps); buttons are hidden when no report exists; copy uses clipboard manager, share opens ACTION_SEND chooser with `runCatching` and `FLAG_ACTIVITY_NEW_TASK` only when no Activity; share failure falls back to copying with inline accessible `liveRegion` feedback/error color; FlowRow layout and label/content-description helpers (`capabilityReportActionUi`, feedback strings). Limits: no Compose instrumentation tests; share-failure clipboard fallback is marked as error color (P2). Copy/share UI limitation removed from DAV-01 (deep probe/partial PUT/digest/sync-collection advertised-only/no REPORT trial remain).

#### Changed / Fixed
- **No production behavior outside UI polish**: certificate warnings are informational only and never block saving or change sync/TLS validation; report copy/share is owner-initiated and never auto-shares. `ServerSettingsUiHelpersTest` extended 12→13 for report action labels/hidden-without-report/safe static feedback; new `CertExpiryUiTest` 6 covers thresholds/boundaries/day ceilings/clock injection, PEM/DER/Base64 fixtures, malformed/blank inputs, earliest CA/leaf selection, warning messages, pinned UNKNOWN.

#### Limits
- Pinned server certificate stores only SHA-256 fingerprint → expiry UNKNOWN no warning and cannot be evaluated; custom CA/client cert warnings are UI-only with manual rotation (no push/automated rotation); EXPIRING_SOON uses error red styling; stale CA warning can linger briefly on same-profile CA change (no session cache; cards reparse in LazyColumn on dispose/re-enter); direct huge `CertExpiryUi` input size cap applied after trim/isBlank (App paths bounded); share-failure clipboard fallback marked error color; no Compose/instrumented UI tests. Details `REVIEW.md` §29.

#### Review
- Phase 8 polish: 2 specialist reviews found no P0/P1 (P2 notes as above; `REVIEW.md` §29). Included in **v0.7.0 released 2026-12-31 at `fb1a215`** (version `0.7.0`/10; tag `v0.7.0`; GitHub Release published/verified).

### v0.7 Phase 7 — historical (superseded as current by Phase 8 above; QA-07 release checklist automation + AUTO-09 MediaStore camera backup source/template + fixes; merged locally at `81f8535` on Phase 6 docs `e83ac33` via QA `1ce6c86` feature + `ab57250` review fixes + merge `c359c13`, Media `1036c8b` feature + `0205de4` review fixes + merge `ba0445c`, fast-forward `81f8535`; branch `feature/v1-webdav-sync`, 7 ahead of `origin/main` `e83ac33`; docs dirty pending commit/push/CI; **worktree fix2 `/tmp/opencode/wt/v07-media-fix2` XML: 1272 total = 1267 passed + 5 `LiveWebDavTest` skipped, 0 failures/errors, 63 suites**; **main combined live-rclone verification on `81f8535` passed** (`/tmp/opencode/v07-phase7-live2.log`, `EXIT:0`): **1272 total = 1271 passed + 1 rclone skip, 0 failures/errors, 63 suites**; +38 tests/+1 suite vs Phase 6 1234/62; QA self-tests 172 assertions passed; lint debug+release clean (6 pre-existing hints); debug+androidTest APKs built; QA + Media reviews/deltas complete with no P0/P1; version remains `0.6.0`/9; `v0.7.0` release pending owner)

#### Added
- **QA-07 release checklist automation (`scripts/release-check.sh`, `scripts/release-check-test.sh`, `.github/workflows/release-check.yml`)**:
  executable bash checklist with `--help`, `--tag`, `--apk`, `--root`,
  `--report`, `--expected-cn`, `--skip-build`, `--skip-gradle`,
  `--skip-live`, `--skip-apk`, `--skip-docs-version`, `--allow-unreleased`,
  `--ambient-env`/`--no-project-env` (`RELEASE_CHECK_AMBIENT_ENV=1`). Checks
  clean git tracked/untracked (non-git fixture warns), comment/quote-aware
  `versionName`/`versionCode` parser, `--tag` equals `v<versionName>` and
  current HEAD `v*` tag agreement, non-empty CHANGELOG version section, docs
  freshness in README/PLAN/HANDOFF/TESTING (with overrides), Gradle ambient
  preference/validation or `apk-build/env.sh` sourcing with rollback,
  `:app:testDebugUnitTest :app:lintDebug :app:lintRelease :app:assembleDebug
  :app:assembleDebugAndroidTest` (adds `:app:assembleRelease` only when
  release signing is non-blank configured and no `--apk`), test XML
  totals/failures/errors/skipped, optional rclone live matrix readiness
  (`curl --fail` 200/207, timeouts, diagnostics, free port, TERM→KILL
  cleanup/auth), APK discovery/`--apk`, latest build-tools `apksigner`
  portable numeric selection, certificate CN `WebDAV Sync` (env override)
  + cert SHA-256 + APK SHA-256, sibling `SHA256SUMS`/`.SHA256SUMS`
  filename+hash binding, atomic report, secrets never printed, and never
  commits/pushes/tags/signs/publishes (manual owner release gate). Manual
  `workflow_dispatch` workflow runs with `--ambient-env --skip-live
  --skip-apk` and uploads the report. 172 self-test assertions using stub
  binaries. Limits: self-tests do not run real GitHub Actions/Gradle;
  checksum filename alias `app-release.apk` accepted for renamed APK;
  rollback covers only five `env.sh` vars + PATH; readiness diagnostics lack
  rclone log; parser has no nested block comments/triple quotes; ambient
  requires `JAVA_HOME`/java and `ANDROID_HOME` with build-tools `aapt2` (a
  set `WEBDAV_AAPT2_OVERRIDE` must point to an existing path); workflow skips
  live/APK signing.
- **AUTO-09 MediaStore camera backup source/template (`sync/MediaStoreFs.kt`,
  `data/Models.kt`, `data/StateCodec.kt`, `sync/LocalFs.kt`,
  `sync/SyncEngine.kt`, `ui/App.kt`, `ui/RuleTemplatesUi.kt`)**:
  `MediaStoreSource { IMAGES, VIDEOS, IMAGES_AND_VIDEOS }` with sentinel
  tree URIs `mediastore://images`/`videos`/`images-videos`;
  `FolderRule.mediaStoreSource?` and `mediaStoreDedupeByHash=true`; StateCodec
  normalizes corrupt/legacy values and fails closed on invalid sentinels;
  ConfigArchive rejects invalid source/sentinel; `RuleIdentity` includes
  source (source change clears records) but not dedupe; `RuleOverlap` handles
  shared media overlays. Pure `MediaStoreLayout` maps API 29
  `RELATIVE_PATH`/legacy `DATA` (rejecting empty segments), filters by
  MIME/source, sanitizes Unicode/unsafe segments, deterministically
  disambiguates dir/file collisions, names duplicate display names
  `name (id).ext`, enforces per-collection cap+1 overflow clear error
  (50k per collection, no silent truncation/starvation), invalidates cached
  listing on mutations, and checks permission before cache.
  `AndroidLocalFs` composite routes `mediastore://` and
  `content://media/...` to MediaStore else SAF. Manifest/permissions:
  `READ_MEDIA_IMAGES`, `READ_MEDIA_VIDEO`, `READ_MEDIA_VISUAL_USER_SELECTED`
  and `READ_EXTERNAL_STORAGE` maxSdk 32 (no write/manage storage); runtime
  permission request includes `VISUAL_USER_SELECTED` with status refresh/
  deny guidance/app-settings button. Android 14 partial "selected photos
  or videos" access is unsupported for sync and fails closed with a clear
  IOException + UI full-access/settings guidance; rules remain savable
  without permission and sync fails clearly. Media writes/renames/deletes
  map `RecoverableSecurityException`/ownership failures to distinct clear
  messages (consent flow not implemented, fails safely; delete never throws
  from API). API<29 writes/downloads fail with distinct Android 10+/
  upload-only/SAF guidance and no `WRITE_EXTERNAL_STORAGE`. Writes/downloads
  derive exact MIME from target extension (PNG `image/png`, MP4 `video/mp4`,
  unknown rejected — no JPEG coercion), target correct Images/Videos
  collection, set/clear `IS_PENDING` with cleanup, validate allowed
  top-level dirs (DCIM/Pictures/Movies/Download), fail closed on virtual root
  creation, and reject rename collision/MIME/`RELATIVE_PATH`/cross-collection
  issues. Expiry uses per-item guards (`single()`/delete failures log error,
  protect record, continue and count failures so completed records merge);
  MediaStore expiry is conservatively skipped while any other enabled rule
  exists (SAF↔MediaStore overlap is not auto-detected). `camera_backup`
  template (upload-only photos+videos, temp exclusions, dedupe on, clears
  deleteAfterDays/propagateDeletions/propagateEdits/verifyContents/conflict
  copies), destructive MediaStore warnings + API<29 warning, SAF templates
  clear source, source selector UI/cards/inspector labels/dedupe switch.

#### Changed / Fixed
- **MediaStore content-hash dedupe:** runs after filters and before planning,
  keeps the lexicographically smallest relative path, logs count and example,
  leaves unreadable files unique via a null sentinel (avoids same-run
  rehash/re-read), reuses persisted `localHash` for existing unchanged records
  on path + strict size+mtime match, and persists computed hashes. Skipped
  duplicate paths remain in local presence maps while all planned actions,
  expiry and conflicts are suppressed; their records stay inert/protected
  (not tombstoned/pruned/migrated/baseline-refreshed), safe for `TWO_WAY` +
  `propagateDeletions`, `UPLOAD_ONLY` and toggling dedupe. Local-within-run
  only — no cross-run or remote hash dedupe, no extra read cost when off,
  first run/changed files pay read cost; per-rule disable.
- **Media review fixes (`0205de4`, `81f8535`):** fail-safe imports, collection/
  MIME correctness, expiry guards, unreadable dedupe single read, plus all
  review P1/P2 findings.
- **Limits:** no device/instrumented MediaStore tests (JVM layout/permission/
  fake FS; instrumented APK compiled), Android 14 partial access unsupported,
  `RecoverableSecurityException` consent flow absent, API<29 writes
  unsupported, allowed top-level dirs limited, 50k per-collection cap,
  cross-rule SAF/MediaStore overlap not detected, MediaStore expiry skipped
  with any other rule, skipped duplicates are unrecorded and may be rehashed
  later if no record exists, legacy `DATA` deprecation.

#### Review
- QA-07: 3 specialist reviews found P1 host-specific `env.sh` breaking GH
  workflow + P2s, fixed `ab57250`; delta complete no P0/P1 (P2 notes
  checksum alias/rollback coverage/readiness log/parser limits/ambient
  strictness; `REVIEW.md` §27).
- MediaStore: 3 specialist reviews found no P0; P1s (dedupe skipped locals/
  records, Android 14 partial access, RecoverableSecurityException/expiry
  uncaught, MIME/collection corruption/API 26–28 writes, template claim
  mismatch, dedupe perf) + P2s fixed `0205de4`; delta complete no P0/P1 (P2
  notes expiry single edge/unreadable dedupe re-read fixed `81f8535`;
  instrumentation coverage gap; `REVIEW.md` §28).

### v0.7 Phase 6 — historical (superseded as current by Phase 7 above; AUTO-04/SEC-08 automation runtime wiring: permission-protected AutomationReceiver, deep links, Locale/Tasker/MacroDroid plugin runtime, audit persistence; merged locally at `2aaee30` on Phase 5 docs `3649eca` via `569734e` feature + `c077603` review fixes + `74e8499` fix2, merge `2aaee30`; branch `feature/v1-webdav-sync`, 4 ahead of `origin/main` `3649eca`; docs dirty pending commit/push/CI; **main live-rclone verification on `2aaee30` passed** (`/tmp/opencode/v07-phase6-live.log`, `EXIT:0`): **1234 total = 1233 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 62 suites**; fix2 worktree equivalent `/tmp/opencode/wt/v07-automation-runtime-fix2`: **1234 total = 1229 passed + 5 live skipped, 62 suites**; +26 tests/+1 suite vs Phase 5 baseline 1208/61; lint debug+release clean (6 pre-existing hints); debug+androidTest APKs built; automation review final delta complete with no P0/P1; version remains `0.6.0`/9; `v0.7.0` release pending owner)

#### Added
- **AUTO-04 automation runtime wiring (Done-with-limits)**:
  new `automation/AutomationRuntime.kt`, `AutomationReceiver.kt`,
  `AutomationPluginFireReceiver.kt`, `AutomationPluginActivity.kt`,
  `AutomationReceiverSupport.kt`, `AutomationPluginApprovals.kt`,
  `AutomationAuditRateLimiter.kt`, `AutomationPluginSupport.kt`,
  `AutomationPluginGateViewModel.kt` and `ui/AutomationUi.kt`; manifest
  consumes the Phase 4b contract.
  - **Broadcast receiver / SEC-08**: manifest custom signature permission
    `com.webdavsync.permission.TRIGGER_AUTOMATION`
    (`protectionLevel="signature"`); exported `AutomationReceiver` guarded by
    that permission exposes only sync rule/all/pause/cancel actions (`OPEN_*`
    are not broadcast actions). `AutomationCallerResolver` uses system
    `sentFromUid` on API 34+; on pre-34 the sender package is unresolved and
    only manifest signature-permission evidence authorizes
    (`permission-verified` audit package, else `unknown`), never
    Binder/`Process.myUid` fallback; spoofed `isSameApp` is denied. Untrusted
    callers are rejected before any Bundle/extra conversion with a generic
    result and no side effects. Strict request parsing (existing
    action/ruleId/extras/boolean caps) plus strict worker input validation
    (blank rule filter = all enabled rules, strict bypass boolean, rejects
    invalid/disabled/missing rules). Non-bypass automation enforces
    `RuleConditions` including schedule/network/battery; explicit bypass skips
    condition gates only, never enabled state or SYNC-11/15 safety brakes.
    Pause/cancel request cooperative active-transfer control at the next safe
    boundary. Every attempt is audited as
    ALLOWED/DENIED/TRIGGERED/NO_OP/NOT_FOUND/FAILED through
    `AutomationAudit`/`auditLogEntry` (always `ruleId=null`, so rule
    health/schedule ignore it) appended via `Store.appendAutomationAudit` in
    the shared bounded 200-log list with corrupt-log backup and safe failure;
    entries show in Logs. Async result is delivered/finished exactly once
    through a `goAsync` PendingResult wrapper (never receiver-level
    `setResult` after `goAsync`).
  - **Automation queue**: every accepted trigger gets its own independent
    unique WorkManager item named `webdav-sync-automation-<uuid>` with KEEP
    policy, `automation-sync` tag, 15s linear backoff and immediate
    relaxed constraints; enqueue awaits `Operation.await()` off-main bounded
    at 5s and audits TRIGGERED only after accepted enqueue (failure/timeouts
    audit FAILED, with the documented timeout-but-may-still-run caveat).
    There is no app-level queue cap and `pruneWork` is opportunistic; busy
    automation runs RETRY indefinitely until success/OS/user cancellation
    instead of `MAX_DEFERRALS` skip, while real sync errors remain bounded
    and independent; source precedence
    RETRY > AUTOMATION > MANUAL > PERIODIC; TransferUi labels `Automation`.
  - **Deep links**: `MainActivity` is `singleTop` with exported VIEW/
    BROWSABLE intent filter for `webdavsync://settings|logs|transfer|rule/
    <id>|rule/<id>/sync`; pending events and sync confirmation are saveable
    saved-state (restored sequence id, restored intents are never re-parsed/
    replayed) and processed only inside unlocked app content behind the lock
    gate. Sync links never auto-run: confirmation dialog shows bypass warning
    with distinct confirm button; confirm enqueues worker and audits; cancel
    audits NO_OP; missing rule audits NOT_FOUND; invalid links show a safe
    message. Dirty folder forms prompt discard before opening a rule link
    (`formDirtyInitialized` guards the rotation race). Process death/task
    clear loses pending confirmation. Navigation, invalid links and plugin
    editor interactions are not audited.
  - **Plugin runtime**: Locale/Tasker/MacroDroid editor Activity
    `EDIT_SETTING`/`REQUEST_QUERY` (query fast-path returns an immediate
    bounded blurb/description without opening UI), rule picker, bypass
    requiring fresh explicit confirmation (incoming bypass reset), validated
    flat `EXTRA_BUNDLE`/blurb/description. App-lock device-credential gate
    uses an Activity-scoped ViewModel (rotation keeps unlocked, process death
    re-requires auth; loading/insecure/cancel fail closed; no rule names
    before unlock); accessible selectable/toggleable semantics.
    `AutomationPluginFireReceiver` (`FIRE_SETTING`, exported) requires opt-in
    `AppSettings.automationPluginsEnabled=false` (default; corrupt persisted
    values fail closed to false) AND an approved canonical SHA-256 bundle
    hash stored by the editor in bounded SharedPreferences (max 50, dedupe/
    prune). Strict codec/extras, size-before-`keySet` and Parcel-bound caps;
    unapproved/malformed/disabled requests are denied and audited with a
    process-wide 60s denial-audit cooldown (injectable clock). While opt-in
    is enabled any installed app can replay an approved configured bundle
    (including bypass if the user confirmed it). Approvals are cleared when
    opt-in is turned off and on successful config import; import forces
    `automationPluginsEnabled=false` and emits a security warning (production
    merge path warns; direct helper has warning channel; core ConfigArchive
    APIs remain unsanitized outside the UI wrapper). `OPEN_RULE` background
    Activity launch is best-effort and audited requested/failed.
  - **Settings UI / help**: Settings Automation card toggle, enabled status,
    warnings, security help, dirty/FormPreservation/save handling; UX-11 help
    covers audit scope, pre-34 identity limitation, plugin approval/hash/
    replay/bypass limitation, deep-link saved-state caveat and import reset/
    approval clear.
- **SEC-08 Done-with-limits** and **UX-05 Partial updated**: the
  permission-protected receiver, caller policy and persistent sanitized
  audit entries in Logs complete the SEC-08 runtime wiring; UX-05 gains
  automation audit visibility. UX-11 remains Partial with the new automation
  guidance strings.

#### Changed / fixed
- **Review fixes `c077603`**: fixed P0 async receivers using receiver-level
  `setResult` after `goAsync` (crash) by routing delivery/finish through the
  PendingResult wrapper exactly once; closed plugin crafted-bundle/bypass
  gaps, API<34 identity fail-open (permission-verified evidence only, never
  own-uid fallback), automation queue KEEP drops, plugin denial log spam
  rate-limit, deep-link/plugin-editor lifecycle issues and ConfigArchive
  opt-in import reset/clear.
- **Fix2 `74e8499`**: removed the automation dependency chain so an earlier
  request failure/cancellation cannot drop later queued requests (independent
  unique work per request) and closed remaining deep-link/plugin lifecycle
  gaps; review P2s.
- **Files**: new main files `automation/AutomationRuntime.kt`,
  `AutomationReceiver.kt`, `AutomationPluginFireReceiver.kt`,
  `AutomationPluginActivity.kt`, `AutomationReceiverSupport.kt`,
  `AutomationPluginApprovals.kt`, `AutomationAuditRateLimiter.kt`,
  `AutomationPluginSupport.kt`, `AutomationPluginGateViewModel.kt`,
  `ui/AutomationUi.kt`; changed `AndroidManifest.xml`, `MainActivity.kt`,
  `automation/AutomationPlugin.kt`, `automation/AutomationSecurity.kt`,
  `data/Models.kt`, `data/StateCodec.kt`, `data/Store.kt`,
  `sync/TransferControl.kt`, `ui/App.kt`, `ui/ConfigArchiveUi.kt`,
  `ui/SyncViewModel.kt`, `ui/TransferUi.kt`, `worker/SyncScheduler.kt`,
  `worker/SyncWorker.kt`.

#### Limits (Phase 6)
- **AUTO-04/SEC-08 broadcast**: signature permission limits callers to
  same-signer/privileged/granted apps; on Android <14 the sender package is
  unresolved (manifest signature permission is the control; audit shows
  `permission-verified`/`unknown`); audit entries are unattributed
  (`ruleId=null`, target id only in message); no app-level automation queue
  cap (WorkManager/system storage bounded); unique UUID names and
  opportunistic `pruneWork`; 5s enqueue timeout can audit FAILED even if
  WorkManager later runs the request; OPEN_RULE background Activity launch is
  best-effort and subject to Android background-launch restrictions.
- **Plugin model**: Locale/Tasker hosts have no caller authentication; opt-in
  is explicitly weaker (any installed app can replay an approved configured
  bundle, including bypass if user confirmed, while enabled). Denial audit
  cooldown is process-local with injectable clock. Approval clearing on
  disable/import is best-effort outside the atomic import transaction
  (SharedPreferences apply); import warning is emitted by the production
  merge path/`applyImportedConfigWithWarnings`, while core `ConfigArchive`
  APIs remain unsanitized outside the UI wrapper. Editor bypass confirmation
  is per session/fresh.
- **Deep links/UI**: pending confirmation/event is Android saved-state only;
  process death or task clear loses it and the link must be reopened.
  Navigation/invalid links/plugin editor interactions are not audited. UI
  logic is pure-helper tested only (no Compose/Android instrumentation tests).
- **Testing gap**: Android receiver/WorkManager/receiver lifecycle wiring is
  covered by pure JVM contract/helper tests and manifest checks, not
  instrumented device tests.

#### Tests / reviews (Phase 6)
- Main live-rclone verification on `2aaee30` passed
  (`/tmp/opencode/v07-phase6-live.log`, `EXIT:0`): **1234 total = 1233 passed
  + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 62 suites**; fix2
  worktree equivalent `/tmp/opencode/wt/v07-automation-runtime-fix2`: **1234
  total = 1229 passed + 5 live skipped, 62 suites**. +26 tests/+1 suite vs
  Phase 5 baseline 1208/61: new `AutomationRuntimeTest` 25; changed
  `ConfigArchiveUiTest` 21→22 (+1, import forces automation plugins
  disabled); `RulesAndWorkerTest` remains 44 with added automation busy/
  failure assertions; `AutomationContractTest` 18 and
  `AutomationLinksAndPluginTest` 14 unchanged. `lintDebug` + `lintRelease`
  clean (6 pre-existing hints); debug + androidTest APKs built.
- Reviews: 3 specialist reviews of the automation runtime found **P0**
  (async receivers calling receiver-level `setResult` after `goAsync` →
  crash) and P1s (plugin crafted bundle/bypass, API<34 identity fail-open,
  queue KEEP drops, plugin log spam, deep-link/editor issues, ConfigArchive
  opt-in import), fixed in `c077603`; delta found P1 chain drop on failure +
  P2s fixed in `74e8499`; final delta verification complete: **no P0/P1**.
  P2 notes: 5s enqueue timeout-but-runs audit caveat, import warning
  direct/merge nuance, best-effort approval clear outside transaction/shared
  prefs apply, no app queue cap/UUID names, pure-helper-only Android wiring
  tests (`REVIEW.md` §26).

### v0.7 Phase 5 — historical (superseded as current by Phase 7 above; SYNC-11/15 mass-delete safety brakes + rule-root/never-synced protection; DAV-01 deep probe/report share helpers; DAV-10 remaining conditionals/COPY/429 backoff; merged locally at `436c9e4` on Phase 4b docs `92c9d3a` via safety `5c3110f` feature + `5f53991` review fixes and DAV `a1126aa` feature + `36eea0f` review fixes, merge `436c9e4` (DAV onto `5f53991`; safety fast-forwarded first); branch `feature/v1-webdav-sync`, 5 ahead of `origin/main` `92c9d3a`; docs dirty pending commit/push/CI; **main live-rclone verification on `436c9e4` passed** (`/tmp/opencode/v07-phase5-live.log`, `EXIT:0`): **1208 total = 1207 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 61 suites**; non-live worktree equivalents safety fix `1174 total = 1169 passed + 5 live skipped, 59 suites`, DAV fix `1158 total = 1153 passed + 5 live skipped, 58 suites`; +84 tests/+5 suites vs Phase 4b baseline 1124/56; lint debug+release clean (6 pre-existing hints); debug+androidTest APKs built; safety and DAV review deltas complete with no P0/P1; version remains `0.6.0`/9; `v0.7.0` release pending owner)

#### Added
- **SYNC-11 mass-delete / mass-change safety brakes (Done-with-limits)**:
  new `sync/Safety.kt` and `ui/SafetyUi.kt`. Counted destructive
  operations are local deletes/trash, remote deletes/trash, local/remote
  replace operations, keep-both conflict replacements and precomputed expiry
  deletions; the trash-retention sweep is excluded. Denominator is
  `max(localVisible, remoteVisible, tracked, 1)`. Defaults are
  `massDeleteMaxPercent=25`, `massDeleteMaxCount=50`,
  `massDeleteMinCountForPercent=5` on `AppSettings` (StateCodec-normalized);
  count blocks `> maxCount`; percent blocks when
  `count >= minCountForPercent && percent > maxPercent`. Per-rule nullable
  overrides fall back to the normalized global value on null/invalid.
  Empty-side guard blocks when one side is 0 while the other side or tracked
  records are non-empty (including both sides 0 + tracked records). Bypass
  only via per-rule `allowMassDeletes=true` or a one-shot
  `SafetyApproval(ruleId, fingerprint SHA-256, expiresAtEpochMs, nonce)`
  (5-minute TTL, parse bounds on TTL/size) that can waive count/percent/
  empty-side checks only, never path/root protection; invalid/expired/
  mismatched/replayed approvals block (`APPROVAL_REPLAY`). Replay registry is
  bounded at 128 entries with evict-oldest and is process-local. Evaluation
  runs after plan + expiry candidates are computed and before any destructive
  mutation, remote root create, temp cleanup, record pruning, expiry or
  trash sweep; temp cleanup and MKCOL are deferred until after safety
  allows. A blocked rule returns early with no file/remote/record/baseline
  changes (earlier rules may already have run); the run stops after the first
  blocked rule and aggregates `safetyBlockedCount`. `WorkerDecision` treats
  safety-blocked as SUCCESS only when `errors==0`, mixed errors follow normal
  retry/failure rules. Blocked log/UI/notification wording is precise and
  notification privacy-aware; manual confirmation dialog shows counts/
  percent/reason/fingerprint/rule and reruns one-shot approval with a fresh
  nonce; scheduled worker requires manual confirmation or per-rule
  `allowMassDeletes`. Explainable blocked state/health "why didn't it run"
  adds a safety branch ahead of ERROR. Help UI includes a scope note.
- **SYNC-15 rule-root & never-synced protection (Done-with-limits)**:
  `SafetyPaths` rejects blank/root/`.`/`..`/leading-trailing-duplicate
  separators/backslash/NUL/control characters; remote targets must stay
  strictly below the rule root; local SAF resolved descendants may never be
  the tree root; opaque SAF providers fall back to authority + distinct
  document id only; legal names (leading/trailing spaces/dots, Unicode,
  colon, percent, internal spaces) are preserved. Unsafe local/remote listing
  names become non-confirmable path safety blocks (no retry/confirm advice).
  Planner deletion propagation requires a non-tombstone baseline (untracked/
  tombstone paths protected); engine defensively refuses deletes without a
  baseline; delete record pruning is deferred until safety allows; expiry
  uses exact resolved child + root check; download replace backup passes
  root protection; null display names resolve doc-id basename or fail closed;
  `resolveConflicts` applies path/root guards; no cascade rule-root deletion
  and tree root retained; 404/proxy empty-listing guard and root creation
  happen after safety. StateCodec normalizes global safety fields; corrupt
  per-rule safety override evaluation fails safe.
- **DAV-10 remaining conditionals, COPY and global 429 backoff
  (Partial/Done-with-limits; exposed protocol hooks, engine integration
  remains future)**: new `sync/DavConditional.kt` and
  `sync/RetryBackoff.kt`. `If` header builder/validator supports RFC 4918
  tagged/untagged lists, case-insensitive `Not`, lock tokens as Coded-URL
  with any absolute URI scheme, entity tags per RFC etagc including brackets
  (empty entity tag `""` rejected intentionally strict), resource tags as
  path-absolute or absolute-URI rejecting `#` fragments, whitespace between
  tagged lists, injection/overlength guards and Lock-Token formatting.
  `HttpDates.formatGmt`/`requireFormatGmt` in `RetryAfter.kt` produce/require
  strict IMF-fixdate GMT with seconds truncated and out-of-range values
  rejected. `WebDavClient` adds `putReplaceConditional`,
  `deleteRemoteConditional` 4-arg, `moveRemoteConditional`,
  `copyRemote`/`copy` supporting `If`/`If-Match`/`If-Unmodified-Since`
  (`If-Match` takes precedence; all headers validated before network;
  `If-Unmodified-Since` omitted when `If-Match` is present). COPY
  `Destination` is built from base + encoded path preserving the base path
  and removing `..`/empty segments; `Overwrite` defaults to `F` (data-safe)
  with optional `T`; COPY is never auto-retried; 201/204 return true,
  412/409 false, 207 strict multistatus all-2xx or failure with capped
  detail (10 failures/4096 chars) and mapped 423/424/507/others; `RemoteApi`
  default methods keep backward compatibility. Global `RetryAfterTracker`
  is per-client with a monotonic deadline (wall clock only for HTTP-date
  delta, rollback-safe), honors seconds/HTTP-date with cap default 60s
  (`WebDavClientConfig.globalBackoffMaxSeconds` default 60, 0 disables;
  `fromProfile` inherits the default, no profile field yet), falls back to
  1s on missing/malformed, is extend-only, slices waits in 50ms
  cancellation-aware steps checking OkHttp call cancel/thread interrupt/
  concurrent extension, and is applied outermost to global + retry + probe/
  control waits (prompt cancellation); existing 2s per-request retry cap is
  preserved.
- **DAV-01 deep probe/report share helpers (Partial updated)**:
  OPTIONS methods/headers now include COPY/MOVE/LOCK/UNLOCK and PROPFIND root
  parses `supportedlock`, quota, sync-collection and notes. New
  `ServerCapabilities` fields `unlockSupported`, `partialPutSupported`
  (null = unknown, no unsafe trial), `digestChecksumSupported` (null =
  unknown, no unsafe trial) and computed `copyMoveSupported` with
  defaults/legacy JSON compatibility; `supportedlock` parsing accepts only
  200 propstat write scopes, malformed/negative quota becomes null; Depth-0/
  Depth-1 fallback and headers-only-on-success/405 behavior are preserved;
  recommendations are extended. Pure share/copy helpers `buildShareText`,
  `capabilityReportClipboardText`, `capabilityReportShareText` (and summary)
  emit strict allowlisted structured output: raw Server/MS-Author-Via reduced
  to presence flags, notes/errors become counts, non-standard methods/reports
  dropped, STRICT redaction applied, Unicode bidi/format characters stripped
  (BMP; supplementary Cf tag controls limitation), surrogate-safe truncation/
  caps, aliases share the same pipeline, no credentials/URLs/usernames.

#### Changed / fixed
- **Review fixes safety (`5f53991`)**: aligned expiry-brake snapshots and
  `applyExpiry` clock/snapshot divergence; hardened safety approvals (parse
  bounds, replay registry, mismatch/expiry handling).
- **Review fixes DAV (`36eea0f`)**: made global 429 backoff cancellable with
  monotonic deadlines/extensions instead of blocking wall-clock waits;
  removed URL/username leakage from share text and fixed Unicode/surrogate
  truncation; hardened conditional/COPY validation.
- **Files**: new main files `sync/Safety.kt`, `ui/SafetyUi.kt`,
  `sync/DavConditional.kt`, `sync/RetryBackoff.kt`; changed
  `data/Models.kt`, `data/StateCodec.kt`, `sync/ConfigArchive.kt`,
  `sync/LocalFs.kt`, `sync/PropfindParser.kt`, `sync/RetryAfter.kt`,
  `sync/ServerCapabilities.kt`, `sync/SyncEngine.kt`,
  `sync/WebDavClient.kt`, `sync/WebDavClientConfig.kt`, `ui/App.kt`,
  `ui/ServerSettingsUi.kt`, `ui/SyncPresentation.kt`,
  `ui/SyncViewModel.kt`, `worker/NotificationContent.kt`,
  `worker/SyncWorker.kt`.

#### Limits (Phase 5)
- **SYNC-11**: trash-retention sweep and explicit per-path
  `resolveConflicts` are not counted (resolution is path/root guarded and
  user-confirmed per path); multi-rule runs surface only the first blocked
  plan and stop; no mass-rename brake yet (rename tracking future); no
  dry-run preview before the dialog (run then confirm); dialog lists files
  from only the first blocked rule; approval replay registry is process-local
  (bounded 128 evict-oldest); tiny/legal deletes are unaffected; no
  mass-rename brake.
- **SYNC-15**: opaque SAF providers cannot verify path hierarchy; engine
  temp cleanup is deferred while blocked (documented); corrupt per-rule
  overrides fail safe.
- **DAV-10**: `If`/lock helpers and conditional mutations/COPY/
  `If-Unmodified-Since` are exposed APIs/hooks, not auto-wired into
  `SyncEngine`; no lock coordination (DAV-07), rename/mirror use of COPY, or
  engine COPY usage yet; cooldown state is per-client/process memory with no
  persistence or public reset API; `sync-collection` is advertised-only;
  tests were adapted, not weakened.
- **DAV-01**: share/copy builders are pure helpers only and are not wired
  into `CapabilityReportDialog`/`App.kt` (App.kt unowned); report dialog
  still lacks copy/share UI; partial PUT/digest remain unknown (no unsafe
  trial); sync-collection advertised-only; no REPORT trial. Supplementary
  Unicode Cf tag controls are not stripped by the share control stripper;
  empty entity-tag strictness is intentional/documented; share/copy builders
  remain unwired in the App dialog.

#### Tests / reviews (Phase 5)
- Main live-rclone verification on `436c9e4` passed
  (`/tmp/opencode/v07-phase5-live.log`, `EXIT:0`): **1208 total = 1207 passed
  + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 61 suites**; +84
  tests/+5 suites vs Phase 4b baseline 1124/56. New suites: `SafetyTest` 19,
  `EngineSafetyTest` 20, `SafetyUiTest` 9, `DavConditionalTest` 5,
  `RetryBackoffTest` 7 (+60). Changed: `WebDavTransportAndStatusTest`
  11→22 (+11), `ServerCapabilitiesTest` 10→16 (+6),
  `ServerSettingsUiHelpersTest` 9→12 (+3), `PropfindParserTest` 18→19 (+1),
  `WebDavUrlAndCodecTest` 22→23 (+1), `RulesAndWorkerTest` 42→44 (+2);
  `ConfigArchiveTest` 41 and `SyncEngineTest` 87 unchanged in live XML.
  Worktree non-live equivalents: safety fix `/tmp/opencode/wt/v07-safety-fix`
  `1174 total = 1169 passed + 5 skipped, 59 suites`; DAV fix
  `/tmp/opencode/wt/v07-dav-fix` `1158 total = 1153 passed + 5 skipped, 58
  suites`. `lintDebug` + `lintRelease` clean (6 pre-existing hints); debug +
  androidTest APKs built.
- Reviews: safety 3 specialist reviews found no P0; P1 expiry brake/
  `applyExpiry` clock+snapshot divergence fixed `5f53991`; delta verification
  complete: no P0/P1 (P2: approval replay registry bounded 128 evict-oldest
  process-local; parse/evaluate expiry boundary asymmetry; `REVIEW.md` §24).
  DAV 3 specialist reviews found no P0; P1 global 429 blocking/uncancellable +
  wall-clock/extension, share-text URL/username leakage and Unicode/surrogate
  truncation fixed `36eea0f`; delta verification complete: no P0/P1 (P2:
  supplementary Unicode Cf tag controls not stripped by share control
  stripper; empty entity-tag strictness documented/intentional; share/copy
  builders not wired in App dialog; `REVIEW.md` §25). Merge integrity
  verified.

### v0.7 Phase 4b — historical (superseded as current by Phase 7 above; transfer dashboard/notification privacy/config backup UI + AUTO-04/SEC-08 automation contract core; merged locally at `198d28e` on Phase 4 backend docs `ffc8d1e` via merges `eecc281` (`507eb3c` UI feature + `82b4aaa` review fixes) and `198d28e` (`507570e` automation contract core + `cf9f062` review fixes); branch `feature/v1-webdav-sync`, 6 ahead of `origin/main` `ffc8d1e`; docs dirty pending commit/push/CI; **main live-rclone verification on `198d28e` passed** (`/tmp/opencode/v07-phase4b-live.log`, `EXIT:0`): **1124 total = 1123 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 56 suites**; non-live worktree equivalents UI fix `1092 total = 1087 passed + 5 live skipped, 54 suites`, automation fix `1086 total = 1081 passed + 5 live skipped, 54 suites`; +70 tests/+4 suites vs Phase 4 backend baseline 1054/52; lint debug+release clean (6 pre-existing hints); debug+androidTest APKs built; UI and automation reviews final deltas complete with no P0/P1; version remains `0.6.0`/9; `v0.7.0` release pending owner)

#### Added
- **Transfer dashboard, active-transfer hub and notification privacy UI
  (XFER-02/XFER-03/AUTO-07/SEC-04 final UI)**:
  `sync/TransferProgress.kt` adds process-local `ActiveTransferSnapshot`
  (`progress`, `source`, `paused`, `cancelled`, `startedAtMs`, `control`) and
  `ActiveTransfer` StateFlow hub with owner-scoped `publishOwned`/
  `publishRetainedPaused`/`clearIfControl`/`releaseIfOwner`/`clear`; manual,
  scheduled and retry workers publish via `SyncWorker`, manual publishing via
  `SyncViewModel`; initial SCANNING snapshot, terminal phases clear, paused runs
  retained with `control=null`; owners cannot overwrite a newer run.
  `SyncViewModel` adds `pauseActiveTransfer`/`resumeActiveTransfer`/
  `cancelActiveTransfer`/`clearPausedTransfer`. Home dashboard/card via
  `ui/TransferUi.kt` shows phase/rule/queue/current path/files/bytes/percent/
  speed/ETA/errors, expandable details, Pause/Resume/Cancel actions, "Resume
  starts a new sync run" on retained pauses, FlowRow/48dp/live-region/large
  font; uses the SEC-04 redaction context cache (retains a ready context
  during log/synced rebuilds, drops on profile/rule/level changes) and hides
  the active card while the context is unavailable for non-NONE redaction
  levels; no raw paths/rule names when redacted. Settings "Hide notification
  content" switch is wired, persists via dirty/save/reset/FormPreservation;
  backend hides rule names/paths/error text while keeping counts/status;
  default false; corrupt field/whole-settings fallback fail-closed true with
  `ok=false` while missing/legacy defaults false. Paused-card in-app Cancel
  uses the safe router to cancel pending retry work and dismiss the paused
  notification.
- **SEC-02 configuration backup export/import UI (Done-with-limits)**:
  Settings → Configuration backup with export passphrase+confirm masked
  fields (NFC-normalized, min 8/max 1024 raw+normalized lengths), optional
  "Include saved secrets" default off (decrypts existing `ProfileSecrets` and
  `rule:<id>:passphrase`, skips unreadable saved secrets with secret-free
  warnings, handles missing secrets), off-main PBKDF2 310k/encryption with
  cancellation checks before/after each stage (PBKDF2 itself is non-abortable
  mid-call), SAF `CreateDocument("application/json")` filename, IO write,
  passphrases cleared/references released, generation tokens preventing stale
  jobs/cancel/errors from clobbering a new operation, Activity-scoped
  `ConfigArchiveViewModel` pending export/import state surviving rotation/lock
  gate (not process-death durable), secret-free summaries/errors with no
  secrets in logs/snackbars. Import: SAF `OpenDocument("application/json")`
  bounded 16 MiB stream read, passphrase, default MERGE + Stop on conflict
  (FAIL), choose Replace/Merge and FAIL/SKIP_EXISTING/REPLACE_EXISTING, explicit
  confirmations for Replace and Merge+ReplaceExisting; archive engine split
  into `openArchive`/`mergeArchive` preserving `importArchive`;
  `Store.applyConfigImport` reads fresh state inside a single atomic DataStore
  edit (single transaction for settings/profiles/rules/synced records, config
  keys only; preserves logs/`lastSeenLogId`/`corruptKeys`/`storeReset`; fresh
  in-transaction state so concurrent record updates are not overwritten;
  corrupt backup behavior preserved). Pre-encrypted secrets flow re-encrypts
  ONLY fields present in `ImportedSecrets` updating target ids; untouched/
  skipped retained ciphertexts preserved; added/replaced/failed present fields
  cleared to blank/null with secret-free warnings, never plaintext;
  REPLACE/SKIP/REPLACE_EXISTING/account-mismatch engine semantics preserved.
  APPLYING phase is non-cancellable and hides Stop/Cancel showing Saving;
  cancel honored before apply; summaries/errors generation-gated; active-sync
  guard checked in UI/VM/store (process-local ActiveTransfer/Control + busy;
  aborts safely before writes; final guard is process-local, not cross-process
  — documented caveat); scheduler rescheduled after success; Settings form
  external-change reconcile rebases drafts/baseline with notice so imported
  settings cannot be overwritten by stale save; import read/apply errors
  visible/saveable.
- **AUTO-04/SEC-08 automation contract core (Partial; pure contract only,
  not wired)**: new `automation/AutomationContract.kt`,
  `AutomationDeepLink.kt`, `AutomationPlugin.kt`, `AutomationSecurity.kt`.
  Permission constant `com.webdavsync.permission.TRIGGER_AUTOMATION`
  (protectionLevel deferred); wire actions
  `com.webdavsync.automation.action.SYNC_RULE`/`SYNC_ALL`/`PAUSE_SYNC`/
  `CANCEL_SYNC`/`OPEN_RULE`/`OPEN_SETTINGS`, extras `RULE_ID`/
  `BYPASS_CONDITIONS` with strict exact booleans `true`/`false`/`1`/`0`,
  strict allowlists/caps (action/ruleId/key 128, value 256, 8 extras), ruleId
  charset `[A-Za-z0-9][A-Za-z0-9._~-]{0,127}` (non-ASCII/other stored ids not
  externally addressable); bypass default false respects `RuleConditions`;
  bypass skips condition gates only, never safety; disabled rules never run;
  pause/cancel cooperative active-transfer only. Deep links
  `webdavsync://settings|logs|transfer|rule/<id>|rule/<id>/sync?action=sync&bypassConditions=false`
  strict ASCII/2048/percent/traversal/encoded slash/backslash/null/duplicates/
  unknown rejection, no destructive routes; optional query safe default false;
  `DeepLink.requiresUserConfirmation`/`DeepLinkAccessPolicy` treat explicit
  bypass as request, not authorization (integration must confirm). Plugin
  Locale/Tasker/MacroDroid constants version 1, flat string map/JSON with
  strict duplicate keys/allowlist/caps, `PluginRequest` subset (no
  OPEN_SETTINGS), bounded notices (blurb 160/description 320), setting/action
  only not condition plugin. `CallerIdentity` same-app/permission/privileged-
  system policy with generic denial; integration must derive caller identity
  from Binder/PackageManager, never extras. Audit `AuditRecord`/
  `auditLogEntry` always `ruleId=null` so rule health/schedule ignore audit
  entries (target id only in sanitized message), sanitized/bounded toString,
  `sanitizeAuditDetail` redacts STRICT first with optional context then strips
  Unicode bidi/format/control/lone surrogates, collapses whitespace, safe-
  boundary truncates ≤256 (input cap 2048, log message 512), `LogOutcome`
  mapping SUCCESS/ERROR, shares 200-log cap; conservative sanitizer cannot
  detect arbitrary plain words so integration uses generated descriptions.
- **Review fixes (`82b4aaa`, `cf9f062`)**: preserved secrets and made config
  import atomic/fresh-state/race-safe (merge import secret wipe, job
  generations, APPLYING cancellation/state, Settings external rebase); kept
  automation audit entries out of rule health/schedule and hardened deep
  links/plugin/auth parsing.

#### Limits (Phase 4b)
- Transfer/notification UI: `ActiveTransfer` hub is process-local with no
  process-death recovery (paused card lost, paused notification remains);
  pause/cancel cooperative at file boundaries only; rules sequential; no
  per-file pause/mid-transfer abort; per-rule result notifications remain
  app-level aggregate; Android receiver/worker/WorkManager integration
  pure-JVM tested only; no Compose/device tests; UX-01 dashboard is
  active-transfer only (not a full historical queue/expandable retry errors
  view).
- SEC-02 backup UI: no backup scheduling or separate encryption settings; no
  interactive warning reconciliation; archive v1 only/no migration; excludes
  physical trash folders/sidecars/logs; Kotlin String passphrase/payload
  zeroization limitation; no process-death durability for pending SAF/import
  state; active-sync guard final check is process-local; PBKDF2 mid-call
  non-abortable; store transaction M3 caveat documented in review notes.
- AUTO-04/SEC-08 contract: no Manifest permission/receiver/plugin activity/
  intent filters, deep-link UI handler, audit persistence or runtime wiring;
  confirmation enforcement, permission protectionLevel and privileged-system
  allowlist binding remain integration work.

#### Tests / reviews (Phase 4b)
- Main live-rclone verification on `198d28e` passed
  (`/tmp/opencode/v07-phase4b-live.log`, `EXIT:0`): **1124 total = 1123 passed
  + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 56 suites**; +70
  tests/+4 suites vs Phase 4 backend baseline 1054/52. New suites:
  `TransferUiTest` 14, `ConfigArchiveUiTest` 21, `AutomationContractTest` 18,
  `AutomationLinksAndPluginTest` 14 (+67); changed: `ConfigArchiveTest`
  40→41 (+1), `RulesAndWorkerTest` 40→42 (+2). Worktree non-live equivalents:
  UI fix worktree `1092 total = 1087 passed + 5 skipped, 54 suites`;
  automation fix worktree `1086 total = 1081 passed + 5 skipped, 54 suites`.
  `lintDebug` + `lintRelease` clean (6 pre-existing hints); debug + androidTest
  APKs built.
- Reviews: UI 3 specialist reviews found P0 merge-import secret wipe + P1 job
  generation/stale-snapshot non-atomic import/APPLYING cancel/Settings stale
  rebase (plus P2s), fixed in `82b4aaa`; delta verification complete: no
  P0/P1 (P2: process-local active-sync guard caveat, no Compose/device tests;
  `REVIEW.md` §22). Automation 3 specialist reviews found P1 audit entries
  hijacking rule health/schedule (plus P2s), fixed in `cf9f062`; delta
  verification complete: no P0/P1/P2 on contract; 1086/54 verified; merge
  integrity verified (`REVIEW.md` §23).

### v0.7 Phase 4 — historical (superseded as current by Phase 7 above (Phase 5/4b historical); encrypted configuration archive export/import engine + transfer progress/control backend and rich sync notifications/AUTO-07/SEC-04 notification content privacy; merged locally at `5b1729a` via merges `07cb62f` (`df1d3b9` SEC-02 engine + `7293670` review fix) and `73cca8f` (`6200201` transfer backend + `af1a6c8` review fix) plus fast-forward `5b1729a` (transfer fix2: cancel running retry worker cooperatively) on Phase 3c docs `f74e841`; docs dirty pending commit/push/CI; `origin/main` still `f74e841`; branch `feature/v1-webdav-sync`, 7 ahead; **worktree XML `/tmp/opencode/wt/v07-transfer-fix2/app/build/test-results/testDebugUnitTest`: 1054 total = 1049 passed + 5 `LiveWebDavTest` skipped, 0 failures/errors, 52 suites**; **main live-rclone verification on `5b1729a` passed** (`/tmp/opencode/v07-phase4-live2.log`, `EXIT:0`): **1054 total = 1053 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 52 suites**; lint debug+release clean (6 pre-existing hints); debug+androidTest APKs built; config archive delta verification complete no P0/P1; final P1 cancel-running-retry fixed `5b1729a` and its focused delta verified no P0/P1/P2; version remains `0.6.0`/9; `v0.7.0` release pending owner)

#### Added
- **Encrypted configuration archive engine (SEC-02 Partial/Done-with-limits, `df1d3b9` + `7293670`)**:
  pure JVM `sync/ConfigArchive.kt` with no UI/SAF integration yet.
  `ConfigState(profiles, rules, settings, syncedFiles)` + `AppState.toConfigState`;
  `ConfigSecrets` optional plaintext export secrets; separate
  `ImportedSecrets`; `ConfigArchive.export(state, passphrase,
  includeSecrets=false, secrets=..., createdAtEpochMs, appVersion)` and
  `importArchive(archive, passphrase, existing?, ImportOptions(REPLACE|MERGE,
  FAIL|SKIP_EXISTING|REPLACE_EXISTING))`; `ImportResult(state, secrets,
  metadata, mode, skippedRuleIds?, warnings...)`; `ConfigArchiveException`
  secret-free cause null. Format `webdav-sync-config` formatVersion 1
  payloadSchemaVersion 1; KDF PBKDF2WithHmacSHA256 export 310,000 iterations,
  import bounds 210,000..310,000, random 16-byte salt; AES-256-GCM random
  12-byte nonce 128-bit tag; length-prefixed AAD binds
  format/version/schema/KDF alg/salt/iters/cipher/nonce/timestamp/appVersion;
  strict JSON/base64/UTF-8 with duplicate JSON keys rejected in envelope and
  authenticated payload including nested/escaped-equivalent keys (bounded
  linear scanner depth 256); caps archive 16 MiB/payload 8 MiB/passphrase max
  1024/appVersion 64 ASCII printable/profiles 200/rules 1000/records 50k/list
  1024/schedule windows 256/field caps IDs names URLs paths secrets P12;
  wrong passphrase/tamper share generic `DECRYPT_FAILED`, header errors are
  specific/secret-free; redacting `toString` on secrets/payload; payload
  buffers zeroed in finally/early size checks/best-effort key cleanup with
  immutable-String zeroization limitation documented.
- **Config archive semantics (SEC-02)**:
  passphrase policy non-blank min 8 chars max 1024 (raw and NFC-normalized
  lengths capped), NFC-normalized on export/import so NFC/NFD interoperate;
  no weak-pass archives (unreleased). Device-bound Keystore ciphertexts
  stripped by default on export (`encryptedPassword`, `encryptedClientP12`,
  `encryptedClientCertPassword`, `encryptedProxyPassword`,
  `encryptedPassphrase`) and imported payload rejects non-empty Keystore-bound
  fields; `includeSecrets=true` embeds plaintext secrets only inside encrypted
  payload; imported secrets returned separately for UI Keystore re-encryption
  contexts `profile:<id>:password`, `profile:<id>:client-p12`,
  `profile:<id>:client-cert-password`, `profile:<id>:proxy-password`,
  `rule:<id>:passphrase`. Import validation parity with runtime
  `FileFilter.validate` (regex ≤256+compile, glob limits/blanks, size/date
  bounds), `ScheduleEvaluator.validate` (window start<end, cron
  syntax/semantic, weekday/window, interval/skip bounds) and
  `RuleOverlap.conflictsWith` on enabled rules archive/REPLACE/MERGE/
  cross-overlap (disabled and disjoint-extension same-root allowed), plus
  IDs/refs/duplicates/dangling validation. REPLACE exact archive state (empty
  archive default settings/empty); MERGE keeps existing settings with conflict
  policies FAIL default/SKIP_EXISTING/REPLACE_EXISTING; SKIP_EXISTING profile
  account mismatch (base URL/username via `RuleOverlap.sameProfileAccount`)
  skips imported rules/records/secrets with `skippedRuleIds` + id-free
  warnings, same-account attach; REPLACE_EXISTING rule with omitted imported
  records clears existing records for that rule id (forces rescan), replaced
  profile changed account clears old rule records, skipped retain existing
  records/secrets, imported secrets only added/replaced; pure no partial
  mutation. Includes profiles/rules/settings/synced records incl tombstones/
  sync metadata; excludes physical SAF/remote trash folders, resume sidecars,
  logs, corruption markers/`lastSeenLogId`/`storeReset`. Limits: engine only —
  no UI/SAF export/import, KDF progress, secret re-encryption wiring, schema
  migration (v1 only), trash/sidecar/log archive, per-field selective export
  beyond secrets, passphrase String memory limitation, strict validation of
  legacy/corrupt settings (`logRedactionLevel` enum strict vs StateCodec
  normalization), P2 notes in `REVIEW.md` §20.
- **Transfer progress/control backend (XFER-02/XFER-03/ARCH-03
  Partial/Done-with-limits foundation, `6200201` + `af1a6c8` + `5b1729a`)**:
  `sync/TransferProgress.kt` with `SyncPhase`
  IDLE/SCANNING/UPLOADING/DOWNLOADING/CONFLICT/DELETING/DONE/PAUSED/CANCELLED,
  `SyncProgressSnapshot` (rule/queue index/name/path/files/bytes totals/
  current file/avg speed/ETA/errors/completion/updated) and
  `TransferProgressTracker` (injected clock ≤1/s throttle + immediate terminal,
  paused time excluded from speed, unknown/zero totals no misleading ETA/no
  divide, monotonic clamping across replay/encrypted, actual completed/bytes
  in report with `markDone` preserving actuals not planned totals, overflow
  saturation, `forNotification(hideContent)` strips ruleId/name/path,
  `markStoppedBetweenRules` next-rule snapshot, listener exceptions swallowed).
  `sync/TransferControl.kt` `TransferState`/`TransferSource`/`TransferControl`
  (thread-safe atomic transitions: cancel terminal/idempotent wins, resume
  after cancel ignored, early pause/cancel preserved through `beginRun`,
  listeners/waiters outside lock, owner-checked cleanup) and process-local
  `ActiveTransferControl` registry with source tracking. Engine optional
  tracker/control preserving signatures; plan totals from plan actions;
  per-file start/bytes/complete/fail; blocker checks around
  scanning/listing/hashing/planning/action loops/between conflict-copy
  upload→canonical download/inside expiry and local/remote trash sweep before
  destructive deletes; pause/cancel only safe file boundaries (in-flight file
  finishes; no mid-PUT/GET abort), completed records persist `NonCancellable`,
  stopped runs defer expiry/sweep preserve records/baselines/protect planned
  paths, stopped rule logs SUCCESS boundary messages/app-level between rules,
  `RunSummary.paused/cancelled`, `WorkerDecision` paused/cancelled SUCCESS,
  conflict double-fail fixed, deletion phase DELETING, callback safety.
  `WebDavClient` `putWithProgress`/`putReplaceWithProgress`/
  `openGetRangeWithProgress` default no-op overloads streaming without
  buffering, replay monotonic, encrypted ciphertext mapped onto plaintext
  total; existing behavior preserved. Limits: no in-app transfer dashboard/
  queue UI UX-01, no per-file pause or mid-transfer abort, pause/control state
  process-local with no process-death recovery, Resume starts a fresh immediate
  worker, rules sequential, no crash journal/worker pool (ARCH-03/XFER-07), no
  Compose/device tests.
- **Rich notifications + notification content privacy backend (AUTO-07
  Partial/Done-with-limits backend/worker, SEC-04 Partial, `6200201` +
  `af1a6c8` + `5b1729a`)**:
  `worker/NotificationContent.kt`/`NotificationHelper.kt`/
  `SyncNotificationActionReceiver.kt` (exported=false manifest receiver,
  explicit immutable PendingIntents, action allowlist no extras safe when
  process absent); channels `background_sync` low progress + `sync_status`
  default; foreground indeterminate→determinate progress with bytes/files/
  speed/ETA/current file/rule unless hidden; actions Pause/Cancel running,
  Resume/Cancel paused, Pause/Resume/Cancel/Review/Retry routing; completion
  summary counts/errors/generic remediation; conflict Review opens
  MainActivity; Retry/Resume enqueues one-time unique `webdav-sync-retry`
  KEEP with manual `KEY_MANUAL=true` + `KEY_RETRY=true` and CONNECTED/
  storage-not-low/no-charging constraints bypassing schedule/conditions so
  resumed/error/manual-only rules sync; Cancel active retry worker requests
  cooperative cancel only (no WorkManager cancel abort), Cancel active
  periodic/manual or no active also cancels pending retry work; paused/result
  notification IDs and stale IDs; cancel flicker prevention; existing per-rule
  notify flags preserved. Per-rule result notifications remain app-level
  aggregate documented limitation (`RunSummary` aggregate; per-rule group/id
  helpers implemented/tested unused); pause state process-local no
  process-death recovery; Resume fresh immediate worker; rules sequential;
  Android receiver/helper/WorkManager integration pure-tested only (no Compose/
  device tests); UI dashboard/queue UX-01 and notification privacy UI toggle
  pending. `AppSettings.hideNotificationContent=false` new field; StateCodec
  legacy/roundtrip; corrupt non-boolean fails closed true preserving other
  fields; corrupt whole settings JSON fallback
  `AppSettings(hideNotificationContent=true)` with ok=false while
  missing/legacy settings default false; `NotificationContentBuilder`/
  `TransferProgressTracker.forNotification(hideContent)` hides rule names/
  paths/error text while keeping counts/status when true.
- **Files/tests:** new main files `sync/ConfigArchive.kt`,
  `sync/TransferProgress.kt`, `sync/TransferControl.kt`,
  `worker/NotificationContent.kt`, `worker/NotificationHelper.kt`,
  `worker/SyncNotificationActionReceiver.kt`; changed `AndroidManifest.xml`,
  `data/Models.kt`, `data/StateCodec.kt`, `sync/SyncEngine.kt`,
  `sync/WebDavClient.kt`, `worker/SyncScheduler.kt`, `worker/SyncWorker.kt`;
  new tests `ConfigArchiveTest` 40, `TransferProgressTest` 15,
  `TransferControlTest` 8; changed `RulesAndWorkerTest` 24→40 (+16),
  `SyncEngineTest` 69→87 (+18), `TrashTest` 38→40 (+2),
  `WebDavClientTest` 65→72 (+7), `WebDavUrlAndCodecTest` 21→22 (+1).

#### Tests / reviews (Phase 4)
- Worktree `/tmp/opencode/wt/v07-transfer-fix2` XML
  `app/build/test-results/testDebugUnitTest`: **1054 total = 1049 passed + 5
  `LiveWebDavTest` skipped, 0 failures/errors, 52 suites**; +107 tests/+3
  suites vs Phase 3c 947/49 (+63 new-suite +44 changed-suite; deltas config
  +40/+1 suite, transfer backend +32/+2 suites, transfer fixes +30, transfer
  fix2 +5). `lintDebug` + `lintRelease` clean (6 pre-existing hints); debug +
  androidTest APKs built. **Main live-rclone verification on `5b1729a` passed** (`/tmp/opencode/v07-phase4-live2.log`, `EXIT:0`): **1054 total = 1053 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 52 suites**.
- Reviews: config archive 3 specialist reviews found no P0; P1s fixed in
  `7293670` (`feat/v07-config-archive-fix`); focused delta verification
  complete: no P0/P1 (P2 notes: raw+normalized passphrase length cap wording, minor account-mismatch isolation test gap, internal test-seam validation-failure zeroing note, char-vs-byte payload precheck note; remaining P2/limits in `REVIEW.md` §20). Transfer backend 3 specialist reviews found no P0; P1s fixed in
  `af1a6c8` (`feat/v07-transfer-fix`); delta reviews complete; final P1
  cancel-running-retry fixed `5b1729a` and its focused delta verified no
  P0/P1/P2 (P2/limits notes in `REVIEW.md` §21).

### v0.7 Phase 3c — historical (superseded as current by Phase 7 above (Phase 5/4b/4 historical); security UI/integration: app-lock gate + settings, log privacy controls/display redaction, debug bundle export; merged locally at `d629a1c` on Phase 3 docs `e23e95e`; docs dirty pending commit/push/CI; `origin/main` still `e23e95e`; **worktree XML `/tmp/opencode/wt/v07-security-ui-fix2/app/build/test-results/testDebugUnitTest`: 947 total = 942 passed + 5 `LiveWebDavTest` skipped, 0 failures/errors, 49 suites**; **main live-rclone verification on `d629a1c` passed** (`/tmp/opencode/v07-security-ui-live.log`, `EXIT:0`): **947 total = 946 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 49 suites**; lint debug+release clean (6 pre-existing hints); debug+androidTest APKs built; final closure verification of `d629a1c` complete: no P0/P1 (P2 notes: `SyncViewModel.consumeMessage` has no direct unit test though UI wiring/clear helper tested; generic path heuristic is bounded/conservative with deliberate over-redaction limits; prepared over-bound conflict chunks are privacy-covering but cost scales; no Compose/instrumented tests); version remains `0.6.0`/9; `v0.7.0` release pending owner; commits `f8af5d3` feature, `0836f9c` review fixes, `d260a6f` fix2, `d629a1c` fix3)

#### Added
- **App lock (SEC-01 Done-with-limits, `f8af5d3` + fixes `0836f9c`/`d260a6f`/`d629a1c`)**:
  persisted `AppSettings` fields `appLockEnabled=false`,
  `appLockTimeoutSeconds=60` (allowed 0/15/30/60/120/300; persisted
  non-allowed/negative/overflow/non-numeric normalized to 60 on decode;
  programmatic invalid still fails closed), `appLockOnScreenOff=false`
  (corrupt flags fail closed enabled=true, screen-off false). Pure
  `AppLockPolicy` plus `ui/SecurityUi.kt` `AppLockController` (no Android
  imports) with monotonic `SystemClock.elapsedRealtime` wiring. Root Compose
  gate covers every screen/dialog/snackbar and composes no content when
  locked; launch locked, resume timeout boundary, timeout 0 immediate,
  repeated background preserves first timestamp, screen-off receiver locks
  when configured, clock rollback fails closed, invalid enabled config fails
  closed even after auth, device becoming insecure fails closed and never
  auto-unlocks, enabling while unlocked locks immediately on save, disabling
  clears state/attempts. Unlock uses system device credential
  `KeyguardManager.createConfirmDeviceCredentialIntent(null, "Unlock WebDAV
  Sync")` (PIN/pattern/password/biometric per system); cancel/failure stays
  locked; missing activity/keyguard/insecure handled safely; insecure/invalid
  guidance + shortcut `ACTION_SECURITY_SETTINGS` fallback `ACTION_SETTINGS`;
  no auto-unlock/bypass. Settings “App lock” section (enable
  disabled/blocked if device not secure with guidance/security-settings
  shortcut, timeout selector Immediate/15s/30s/1m/2m/5m, lock on screen off,
  description device screen lock used, validation blocks save). `FLAG_SECURE`
  already baseline. Limits: device credential only, no in-app PIN, no
  androidx.biometric prompt library, no lockout/audit/per-profile audit, no
  notification/widget gating, no Compose/device instrumentation tests
  (Intent/Keyguard/SAF wiring compile/inspection only); invalid-config
  recovery via clearing app data/reinstall/system settings (persisted invalid
  timeout normalized so only programmatic/in-memory invalid remains).
- **Log privacy controls and display redaction (SEC-04 Done-with-limits;
  display+export wired, notifications still out; `f8af5d3` + fixes)**:
  persisted `logRedactionLevel` String default `NONE` (always removes
  secrets); unknown/corrupt persisted non-string/unknown normalized to
  `PATHS`, missing/blank `NONE`; UI levels None (secrets only)/Paths/Strict
  with accurate descriptions/limits note. State-derived
  `RedactionUiContext` includes rule/profile names, rule `localLabel`/
  `localTreeUri`/decoded/display components/`remotePath`, profile base-URL
  path, synced record relative paths/URIs, log conflict paths,
  usernames/hosts/SSIDs/encrypted blobs (no decryption). Display redaction
  applied to Logs list/filter/attention/detail/conflict review, Home
  recent/folder rows, Folders inspector overview/activity, `SyncViewModel`
  completion snackbar; search filters redacted display text; conflict
  resolution uses raw paths internally; encrypted blobs treated as known
  secrets without decrypting. `PreparedRedactor`/`RedactionUiContext` cached
  matchers, snapshot built/warmed off-main (`Dispatchers.Default`),
  SYNCHRONIZED lazy, batched log redaction with loading states, off-main
  stale-context drops. Generic PATHS/STRICT heuristic (bounded linear):
  absolute/relative/Windows/UNC paths, spaced/parenthesized path chains and
  URL/file-URI tails, angle/quote/apostrophe/inner-quote-delimited paths,
  `@`/`=` inside path/filename tokens, `content://`/`file://` URIs,
  standalone filenames with common extensions (not TLD-like
  com/net/org/local), unicode. Limits: anchored path/URL tails up to 4
  continuation tokens/2048 URL chars, generic path 512 chars, standalone
  filename max 2 continuations/3 words with case guards, input 256 KiB/output
  64 KiB, unkeyed 12-hex placeholders/offline dictionary caveat, conservative
  over-redaction of path-like prose, PATHS does not guarantee rule/profile
  names visible (may hide segments/descriptors), arbitrary extensionless
  folder/display names only hidden when known from state, helper Prepared
  over-bound conflict chunks privacy-covering but cost scales (UI context
  includes all state log conflicts so one pass normally), notifications
  content counts-only/no log text already, no sync metrics/notification
  content hiding option yet.
- **Sanitized debug bundle export (UX-05 Partial updated, `f8af5d3` + fixes)**:
  Settings “Privacy & diagnostics” export via SAF
  `CreateDocument("application/json")` with `DiagnosticsBundle.fileName(now)`;
  pure `SecurityUi.buildDebugBundleInput` from saved state/logs + injected app
  version/device info/counts/safe settings summary keys (no secrets/certs/
  SSIDs/URLs/passphrases) + knownSecrets (profiles usernames/hosts/SSIDs/
  encrypted blobs) + rule/profile names + file paths (records relative
  paths/URIs/local folder metadata/conflicts); redaction level for export
  forced >=PATHS; `DiagnosticsBundle.build` on `Dispatchers.IO` (deterministic
  JSON, 128 KiB UTF-8 byte cap, 200 newest logs, bounded conflicts,
  truncation indicators). Activity-scoped `DebugBundleExportViewModel`/
  `DebugBundleExportState` outside lock gate survives rotation/lock-gate
  disposal/unlock (in-memory bounded 128 KiB payload, not process-death
  durable), pure transitions prepare overwrite/concurrent validation/write
  success/error/cancel/message clear, one-shot `consumeMessage` wired, SAF
  write on viewModelScope+IO app context, cleanup pending on
  success/cancel/error, no bundle content logged; export uses saved settings
  not unsaved drafts; limits: no import/archive/retention UI (existing Store
  200-log cap), no process-death pending export durability, no
  Compose/instrumented tests; debug bundle status message now one-shot
  consumed (no stale replay).

#### Tests / reviews (Phase 3c)
- Worktree `/tmp/opencode/wt/v07-security-ui-fix2` XML
  `app/build/test-results/testDebugUnitTest`: **947 total = 942 passed + 5
  `LiveWebDavTest` skipped, 0 failures/errors, 49 suites**; +55 tests/+3
  suites vs Phase 3 892/46 (+39 new-suite +16 changed-suite): new
  `AppLockUiTest` 16, `SecurityUiTest` 13, `DebugBundleExportTest` 10;
  changed `LogRedactionTest` 48→58, `DiagnosticsBundleTest` 20→22,
  `SyncPresentationTest` 27→29, `WebDavUrlAndCodecTest` 19→21. Intermediate
  counts: feature `f8af5d3` 924/49, fixes `0836f9c` 934, fix2 `d260a6f` 943,
  fix3 `d629a1c` 947. lint debug+release clean (6 pre-existing hints);
  debug+androidTest APKs built. **Main live-rclone verification on `d629a1c` passed** (`/tmp/opencode/v07-security-ui-live.log`, `EXIT:0`): **947 total = 946 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 49 suites**.
- Reviews: 3 specialist reviews of `f8af5d3` (no P0; P1s PATHS path
  leaks/generic path misses + invalid persisted timeout lockout/unrecoverable
  recovery, plus P2s); fixes in `0836f9c`/`d260a6f`/`d629a1c`; multiple
  focused delta re-reviews; **final closure verification of `d629a1c`
  complete: no P0/P1** (P2 notes: `SyncViewModel.consumeMessage` has no direct
  unit test though UI wiring/clear helper tested; generic path heuristic
  bounded/conservative over-redaction limits; prepared over-bound conflict
  chunks cost scales; no Compose/instrumented tests).
- Limits/status after Phase 3c: SEC-01 Done-with-limits, SEC-04
  Done-with-limits (notifications still out), UX-05 Partial (no
  import/archive/retention UI, no process-death pending export durability).
  Remaining v0.7: AUTO-04/SEC-08 automation intents/deep links/permissioned
  audit, AUTO-07 rich notifications, SEC-02 config export, remaining
  XFER/DAV/QA/SYNC items and Phase 1/2/3 limits listed in `PLAN.md`. Version
  remains `0.6.0`/9; `v0.7.0` release pending owner.

### v0.7 Phase 3 — historical (flexible schedules, expanded conditions, background reliability, security/privacy core helpers, schedule/conditions UI; merged locally at `4f91d4c` on Phase 2 docs commit `3b8c3c8`, docs `e23e95e`; superseded as current by Phase 7 above (Phase 4b, Phase 4 and Phase 3c historical); live-rclone verification on main passed **892 total = 891 passed + 1 rclone skip, 0 failures/errors, 46 suites**; non-live equivalent 887 passed + 5 `LiveWebDavTest` skipped; lint debug+release clean; debug+androidTest APKs built; UI fix2/merge `4f91d4c` final delta verification complete: no P0/P1 (P2 notes: CronExpression LRU eviction/concurrency not unit-tested (cache hit/trim tested); off-main UI coroutine cancellation not exercised by Compose/UI tests (safe by inspection); save status checks pending-cron before non-cron errors (field-level non-cron errors still immediate); version remains `0.6.0`/9; `v0.7.0` release pending owner)

#### Added
- **Flexible schedules and expanded device conditions (AUTO-02/AUTO-03, `62a568d` + fixes `309fa46`/`82bbf53`)**:
  `ScheduleSpec`/`TimeWindow` on `FolderRule` and `AppSettings`;
  interval 15..10080 minutes; ISO weekdays 1..7 (empty = all); same-day
  half-open local `HH:mm` windows (list only; no visual picker/drag-drop/
  overlap/diff preview); 5-field numeric cron lists/ranges/steps with DOW
  0/7 Sunday and Vixie star-flag DOM+DOW semantics (`*`/`*/step` star flag
  AND; both explicit OR); weekday/cron contradiction validation via exact
  bounded 400-year Gregorian feasibility table; `nextRun` bounded 146097 days
  covering Feb-29+weekday/century gaps; cron+interval combined; skip-if-recent
  1..10080; priority -10..10 with effective clamp. Due/never-run/catch-up
  semantics: catch up once within the current local day's qualifying cron
  occurrences, no duplicate same-minute; DST spring-forward gaps skipped and
  window starts at transition; fall-back fires once at earlier offset; legacy
  `scheduleHours`/per-folder precedence preserved when spec is null; global
  legacy gating enforced (`scheduleHours <= 0` MANUAL_ONLY even offline;
  interval NOT_DUE from last non-DEFERRED non-future run); invalid specs are
  flagged Needs review/validation blocks save and produce no DEFERRED logs or
  retry; manual runs reset cadence (no trigger field); WorkManager periodic
  min 15 best-effort, cron minute precision best-effort, no exact alarms.
  Expanded conditions: `NetworkSnapshot` ethernet/vpn/metered/usb/
  networkSpeedKbps/powerSave/thermalStatus; rule+settings `allowEthernet`,
  `allowUsb`, `allowVpn`, `pauseInPowerSave`, `pauseOnThermalStress`,
  `minNetworkSpeedKbps`; `WIFI_ONLY` requires `unmetered && !metered` plus
  allowed transport; `ANY_NETWORK` allows metered while honoring allow flags;
  conflicting snapshot conservative; VPN over allowed Wi-Fi SSID may fail
  closed if `wifiName` is unavailable (on-device untested); thermal threshold
  MODERATE(2) API 29+, USB transport API 31+, speed nominal downstream link
  kbps unknown/0 never defers; transient deferral statuses
  NETWORK/VPN/POWER_SAVE/THERMAL/SPEED/BATTERY; routine states NOT_DUE/
  MANUAL_ONLY/SCHEDULE_WINDOW/SCHEDULE_WEEKDAY/SKIP_RECENT/INVALID_SCHEDULE
  are non-deferral success (no retry/DEFERRED log churn); documented
  `describeStatus` precedence (schedule eligibility/invalid/window/weekday/
  skip/not-due before network/VPN/transports/SSID/roaming/speed/battery/
  power-save/thermal; manual-only before network disconnect).
- **Background reliability and diagnostics (AUTO-08, `62a568d` + fixes)**:
  `ScheduleRescheduleReceiver` (`RECEIVE_BOOT_COMPLETED`; handles
  `BOOT_COMPLETED`, `MY_PACKAGE_REPLACED`, `TIME_SET`, `TIMEZONE_CHANGED`;
  exported protected broadcasts; rethrows CancellationException; finally
  `finish()`); reschedules periodic work and enqueues one-time unique
  catch-up `webdav-sync-catch-up` (`ExistingWorkPolicy.KEEP`, same
  constraints, 30-min linear backoff); `schedule()` cancels stale catch-up;
  corrupt settings/rules/store-reset skips update/catch-up without cancelling
  existing work, valid manual-only cancels; rule toggle/delete reschedule
  off-main and rule save reschedules; battery-optimization status card
  (API guard, `ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS`, no new
  permission) + Doze guidance; schedule-only “Why didn't it run?” hides
  healthy eligible/not-due and shows blocked/invalid/deferred reasons with
  manual-only wording clear/refers to Sync now and schedule-only/device-
  condition labels. Limits: no exact alarms/watchdog; onboarding limited to
  the battery card; corrupt servers/logs still reschedule; startup self-heal
  has corruptKeys caveat; manual runs reset cadence.
- **Pure security/privacy core helpers (SEC-01/SEC-04/UX-05, `f0cef84` + fixes `78fc32b`/`45d5a00` and fast-forward `c5ee7c5`/`e36f3c1`/`0b30ff8`/`c437c1d`; not wired yet)**:
  - `AppLockPolicy`: `LockMethod` NONE/BIOMETRIC/PIN/BIOMETRIC_OR_PIN,
    timeouts 0/15/30/60/120/300 s, `lockOnScreenOff`, launch locked, resume
    timeout boundary, repeated background cannot extend timer, screen-off,
    saturating failed attempts, invalid enabled settings (NONE/timeout not in
    set) fail closed across transitions, clock rollback (`now <
    backgroundedAt`) fail closed (recommend monotonic Android integration),
    disabled clears state. `FLAG_SECURE` is already set globally in baseline
    `MainActivity`. Limits: no BiometricPrompt/PIN UI, no settings persistence
    or lock-gate wiring, no intent/widget gating, no lockout/audit,
    notification hiding not wired.
  - `LogRedaction`: levels NONE/PATHS/STRICT; strict redaction at all levels
    for PEM/URL userinfo/secret query keys (including `;`, brackets,
    percent-encoded up to 3 passes)/sensitive headers incl. folded
    continuations/assignments (JSON/XML/quoted/angle/prefixed/underscore
    keys)/known secrets/high-entropy heuristic; PATHS hashes supplied file
    paths/basenames/segments/URL paths/conflicts; STRICT hashes whole URLs/
    hosts/IPv4/domains/emails/rule/profile names/sensitive values/rule ids;
    12-hex unkeyed SHA-256 pseudonyms stable correlation with offline-
    dictionary risk documented; `MAX_INPUT_CHARS` 256 KiB safe token-boundary
    drop/`MAX_OUTPUT_CHARS` 64 KiB; 1-char path segments skipped; IPv6 not
    auto-detected STRICT; Base64 `/` heuristic excludes; XML linear scanner
    handles CDATA/nested same-name/attributes redacted/self-closing preserves
    following text/unclosed or malformed closing consumes to end; JSON
    composite object/array values redacted balanced/unclosed fail closed; URL
    authority heuristics fail-closed; `name:digits` without delimiter
    ambiguity remains host:port documented; nested URL query recursion depth
    3 + fallback strips malformed userinfo; fragment always redacted idempotent
    trailing punctuation; KDoc matches.
  - `DiagnosticsBundle`: deterministic JSON `formatVersion`, injected
    metadata/counts/safe settings map/logs/notes, 128 KiB UTF-8 byte cap
    (`maxBundleBytes`, binary drop oldest valid JSON, legacy
    `MAX_BUNDLE_CHARS` deprecated alias), 200 newest logs, `MAX_CONTEXTS` 20/
    log & 200 total conflicts with `fieldsTruncated`, settings secret-key
    conservative substring filter (false positives `keyboard*`/`monkey*`/
    `hashtag*`/`author*` documented; `wifiOnly` allowed, `wifiName` rejected),
    duplicate trimmed settings keys deterministic smallest value wins,
    negative `generatedAtEpochMs` coerced 0, safe filename; non-circular
    structural-secret scanner tests without knownSecrets. Limits: no debug
    export/share UI, log retention/archive, notification hiding or sync
    metrics yet.
- **Schedule/conditions UI and diagnostics (UX-05/UX-07/UX-11, `8036048` + fixes `b1b1b9a`/`b7dc9e4`)**:
  schedule editor with off-main cached cron validation/description (bounded
  LRU parse cache, Cron pending save guard); off-main next-3 preview (60 s
  bucket, actual cron occurrences, calendar-only single next instant); legacy
  chips disabled while advanced spec active with note; Settings canonical
  dirty reset; worker tick draft preview; priority Text+steppers; condition
  fields/validation/summaries; schedule+conditions/battery/Doze help hints;
  schedule-only why-didn't-run explanations with clear manual-only vs
  schedule-only labels. Limits: no visual schedule picker/drag-drop, no
  visual cron/window picker, no overlap/diff preview, preview approximate/
  Doze, no full guided onboarding/remediation.
- **Tests (Phase 3, main XML `app/build/test-results/testDebugUnitTest` at `4f91d4c`)**:
  **892 total = 891 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors,
  46 suites**; non-live equivalent **887 passed + 5 `LiveWebDavTest` skipped**.
  +183 tests/+9 suites vs Phase 2 709/37 (+157 new-suite tests, +26
  changed-suite tests): new `CronExpressionTest` 8, `ScheduleEvaluatorTest` 26,
  `ExpandedConditionsTest` 9, `LogRedactionTest` 48, `DiagnosticsBundleTest`
  20, `AppLockPolicyTest` 15, `ScheduleFormUiTest` 20, `ConditionFormUiTest` 5,
  `DiagnosticsUiTest` 6; changed `RulesAndWorkerTest` 12→24,
  `SyncEngineTest` 68→69, `WebDavUrlAndCodecTest` 17→19,
  `SyncPresentationTest` 16→27, `RuleConditionsTest` 7→7 (content updated).
  **Live-rclone verification on main passed** (`/tmp/opencode/
  v07-phase3-ui-live.log`, `EXIT:0`): **892 total = 891 passed + 1 rclone
  skip, 0 failures/errors, 46 suites**; lint debug+release clean; debug+
  androidTest APKs built.

#### Changed / fixed (Phase 3)
- **Schedules/reliability backend (`62a568d`, `309fa46`, `82bbf53`)**:
  `Models.kt` schedule/condition fields; new `CronExpression.kt` (5-field
  parser, star-flag DOM/DOW, 400-year feasibility table, bounded LRU parse
  cache) and `ScheduleEvaluator.kt` (validate/describe/nextRun/evaluate/isDue,
  DST handling, 146097-day bound, priority clamp); `RuleConditions.kt` expanded
  `NetworkSnapshot`/`Status`/`isDeferralStatus`/`describeStatus`/effective
  fields; `SyncScheduler.kt` worker tick rules (calendar restrictions 15-min
  min tick, interval-only interval, legacy hours Long clamp 15..525600, mixed
  global/per-folder min, invalid specs unscheduled), catch-up work, stale
  catch-up cancellation; `SyncWorker.kt` expanded condition checks, priority
  ordering, non-deferral routine states, schedule-only diagnostics;
  `ScheduleRescheduleReceiver.kt` + manifest permission/receiver;
  `SyncEngine.kt` manual runs reset cadence; `SyncPresentation.kt` schedule
  errors/summary/why-didn't-run/worker tick; `SyncViewModel.kt` notification
  permission helper update.
- **Security/privacy fixes (`f0cef84`, `78fc32b`, `45d5a00`, `c5ee7c5`,
  `e36f3c1`, `0b30ff8`, `c437c1d`)**: linearized redaction scanners and closed
  URL/XML/JSON/query/header/fragment gaps; XML nested same-name/attribute/
  malformed fail-closed behavior; JSON composite values; URL authority
  fail-closed and idempotent malformed userinfo; deep fragment handling;
  structural-secret scanning without known secrets; bundle byte cap/
  deterministic settings keys/conflict caps/negative timestamp; app-lock
  fail-closed validation/rollback/disabled transitions/saturation.
- **Schedule/conditions UI fixes (`b1b1b9a`, `b7dc9e4`)**: reconciled hidden
  per-folder fields and baseline dirty resets, aligned cron catch-up previews
  with evaluator semantics, polished editor state/previews/diagnostics and
  legacy vs advanced controls.
- **Reviews/fixes:** Phase 3a schedules 3 reviewers + 2 delta rounds + fix
  rounds; security 3 reviewers + adversarial delta rounds fix2–fix6 + closure
  delta no P0/P1 on contract cases; UI 3 reviewers + 2 delta/fix rounds;
  remaining P2 notes documented in `REVIEW.md` §§16–18. **Final delta
  verification of UI fix2/merge `4f91d4c` complete: no P0/P1** (P2 notes: CronExpression LRU eviction/concurrency not unit-tested (cache hit/trim tested); off-main UI coroutine cancellation not exercised by Compose/UI tests (safe by inspection); save status checks pending-cron before non-cron errors (field-level non-cron errors still immediate).

#### Limits of this Phase 3
- Schedules: preview is approximate/WorkManager-Doze delayed; no visual cron/
  window picker or drag-drop; same-day windows only (overnight ranges split);
  no exact alarms; cron minute precision best-effort; no trigger field;
  manual runs reset cadence; invalid schedules are not scheduled and produce
  no DEFERRED logs/retry.
- Conditions: no per-network profiles; network speed is nominal downstream
  link kbps and unknown/0 never defers; VPN over allowed Wi-Fi SSID may fail
  closed when wifiName unavailable (on-device untested); USB API 31+ and
  thermal API 29+; conflicts conservative.
- Reliability: no exact alarms or watchdog; onboarding is limited to the
  battery-optimization card + Doze guidance; corrupt servers/logs still
  reschedule; startup self-heal has corruptKeys caveat; manual runs reset
  cadence.
- Security/privacy core is pure helpers only and NOT wired: no
  BiometricPrompt/PIN UI, persistence/lock gate, intent/widget gating,
  lockout/audit, notification hiding; no debug bundle export/share UI, log
  retention/archive/notification hiding/sync metrics. `FLAG_SECURE` already
  exists globally in baseline `MainActivity`. Pseudonyms are 12-hex unkeyed
  SHA-256 (offline-dictionary risk documented); 1-char path segments skipped;
  IPv6 not auto-detected STRICT; Base64 `/` heuristic excludes; `name:digits`
  host:port ambiguity documented; settings key filter is conservative
  substring-based with documented false positives (`keyboard*`, `monkey*`,
  `hashtag*`, `author*`).
- UI tests are pure-helper JVM tests only (no Compose/instrumented UI tests;
  `androidTest` compile-only); on-device conditions/VPN/SSID/thermal/USB/
  battery optimization and Android lock-gate wiring are not device-verified.
- RULE-02 (`.wdsignore`), AUTO-04/AUTO-07/AUTO-09, SEC-02/SEC-08 and remaining
  Phase 1/2 limits remain pending as listed in `PLAN.md`.
- Final-delta UI P2 notes (verification complete, no P0/P1): `CronExpression`
  LRU eviction/concurrency not unit-tested (cache hit/trim tested); off-main
  UI coroutine cancellation not exercised by Compose/UI tests (safe by
  inspection); save status checks pending-cron before non-cron errors
  (field-level non-cron errors still immediate).

### v0.7 Phase 2 — historical (advanced filters + UI/templates/rule health; merged locally as `53c2e5b` + `e505a24` + `d772c00` + `5a27d4d` + `64d5a2e` on Phase 1 docs commit `677c09f`, docs `3b8c3c8`; superseded as current by Phase 3c/Phase 3 above; live-rclone verification on main passed 709 total = 708 passed + 1 rclone skip, 0 failures/errors, 37 suites; focused final delta verification complete: no P0/P1 with P2 notes; version remained `0.6.0`/9; `v0.7.0` release pending owner)

#### Added
- **Advanced filters (RULE-01/RULE-04, `53c2e5b` + fixes `d772c00`/`64d5a2e`)**:
  eight new `FolderRule` fields: `includePatterns`, `excludePatterns`,
  `includeRegex`, `excludeRegex`, `minFileSizeBytes`, `maxFileSizeBytes`,
  `modifiedAfterEpochMs`, `modifiedBeforeEpochMs`; pure `FileFilter` engine.
  Glob semantics: `*`/`?` within one segment, `**` crosses `/` with DOTALL
  and consecutive-star run collapse (`a***b` behaves as `a**b`), `**/` matches
  zero or more directories, pattern without `/` matches basename at any depth,
  leading `/` stripped, other whitespace significant, case-sensitive; regex
  uses Java whole-path `matches()` with DOTALL. Limits: pattern/regex length
  256, 100 glob patterns per list; validation rejects blank/oversized/
  invalid regex/negative or inverted bounds. Deterministic per-match
  character-access budget (`MAX_MATCH_STEPS = 100_000`) fails closed
  (include budget-exceeded does not match; exclude budget-exceeded is treated
  as excluded) — not a hard timeout and no absolute ReDoS guarantee. Bounds
  inclusive; unknown size (`< 0`) or mtime (`<= 0`) fails an active bound;
  metadata filters apply to file paths only (not directories). AND across
  categories, OR across includes, excludes always win. `Planner` enforces
  symmetrically before all plan categories.
- **Symmetric planner/engine filter semantics (`53c2e5b`/`d772c00`/`64d5a2e`)**:
  unencrypted rules require every present side to pass its own metadata
  bounds (local plaintext / remote plaintext); encrypted rules let local
  plaintext govern when a local copy exists (remote ciphertext size/server
  mtime ignored; local-failing path hidden on both sides), while a remote-only
  path skips metadata bounds until downloaded and local thereafter. Filtered
  records are fully inert: no hash migration/pre-hash, no baseline refresh, no
  expiry or deletion of filtered files, no delete propagation. Filtered paths
  are never mutated or deleted. Conflict copies are created/uploaded only when
  the current path + local metadata filters pass; otherwise the conflict stays
  unresolved with a note. `resolveConflicts` validates the current filter,
  uses fresh local metadata for `KEEP_LOCAL` and safety checks for
  `KEEP_REMOTE`, and leaves filtered paths untouched with a failure log.
  Invalid filters are pre-validated before any network or record mutation.
  `RuleIdentity` includes all advanced fields: glob lists compare as
  normalized sorted/deduped order-insensitive sets (leading `/` stripped,
  whitespace significant, blank-only patterns preserved verbatim); regexes
  and whitespace compare verbatim; changing any filter clears records.
  `EngineRules.recordBelongsToRule` checks path filters (metadata-filtered
  records stay inert; if they become visible again a conflict is detected).
  `RuleOverlap` stays conservative for advanced filters (extension overlap is
  still required; no false-negative relaxation, possible false positives).
- **Filter editor/tester UI (RULE-01/RULE-04/UX-07, `e505a24` + `5a27d4d`/`64d5a2e`)**:
  collapsible **Advanced filters** section in `FolderForm` (new/edit/wizard):
  include/exclude pattern fields one per line (whitespace preserved, blank
  lines dropped, CRLF safe), optional include/exclude regex, min/max size with
  Bytes/KiB/MiB/GiB (binary 1024) and decimal/whole-byte validation, modified
  after/before validated `yyyy-MM-dd` text fields (no date picker; year
  range, explicit-zone helpers, endpoint local start/end-of-day, minimum 1970
  epoch >= 0; unchanged text preserves stored non-aligned epochs losslessly).
  Filter tester/preview with sample path/size/date shows **INCLUDED** or
  **EXCLUDED** plus reason using shared `FileFilter` semantics, with an
  encrypted-metadata note/warning when metadata bounds are active (tester
  models single-side local metadata). Inline validation blocks wizard
  Continue/Save; errors auto-expand the advanced section and show an error
  count header; summaries/chips/cards/inspector reflect advanced filters;
  dirty/discard/snapshot preservation; large-font FlowRow/scroll.
- **Built-in rule templates (RULE-03, `e505a24` + fixes)**:
  `RuleTemplatesUi` with five built-in templates — **All files (two-way)**,
  **Photos backup** (upload-only photos/videos, temp exclusions), **Documents
  two-way**, **Offline mirror** (download-only all files), **Large media
  backup** (upload-only photos/videos/RAW, temp exclusions). Legacy wizard
  preset labels/CSV kept byte-compatible. Wizard/edit picker confirms on an
  edited draft and warns on overwrite in edit mode; active selection tracks
  template-managed fields and clears on manual edits; templates never touch
  encryption, schedule, notifications, paths/server or other non-managed
  fields. Custom saved templates are NOT persisted.
- **Rule health helpers/UI (RULE-06, `e505a24` + `5a27d4d`/`64d5a2e`)**:
  pure `SyncPresentation` health helpers/UI in folder cards, Home and
  inspector: latest outcome/status (`Clean`, `Conflict`, `Deferred`, `Error`,
  `No runs`, disabled/syncing/no-run states), latest-log ordering shared by
  Home/Logs/Inspector (newest timestamp, later-index tie-break), conflict
  count, tracked active files and plaintext bytes (known local size including
  real 0; encrypted unknown local contributes 0 not ciphertext; metadata-
  filtered inert records skipped when rules supplied; legacy/incomplete
  snapshots approximated). Approximate next-run wording: global rules show
  `Background schedule (approx.) · about every X h` using the effective
  worker interval `min(global, per-folder)` matching `SyncScheduler`;
  per-folder rules derive from latest actual run vs `scheduleHours`
  (disabled/manual/no-log eligible/due/overdue). WorkManager/Doze may delay
  runs, so wording is heuristic. Worker emits per-rule `DEFERRED` logs plus an
  app-level summary via pure `WorkerGate`/`WorkerDeferrals`; mixed runs log
  only actual rule runs. `RuleConditions.latestRunByRule` ignores `DEFERRED`
  for scheduling so deferred rules retry with backoff (not `NOT_DUE`), while
  the latest DEFERRED log shows **Deferred** in health. No storage/quota
  summary or quick actions.
- **Help guidance snippets (UX-07/UX-11, Phase 2)**: filter syntax/examples,
  encrypted metadata note, weak-ETag/capability pointer, conflict-copy filter
  note, and trash manual-restore note. Schedule picker/visual cron preview and
  full guided onboarding/remediation are not complete.
- **Tests (Phase 2 final worktree `/tmp/opencode/wt/v07-filters-final`,
  `64d5a2e`)**: **709 total = 704 non-live passed + 5 `LiveWebDavTest`
  skipped, 0 failures, 37 suites**; +78 tests/+3 suites vs Phase 1 631/34 —
  new `FileFilterTest` 19, `FilterFormUiTest` 18, `RuleTemplatesUiTest` 8;
  changed `PlannerTest` 23→30, `RuleConditionsTest` 6→7, `RuleOverlapTest`
  6→7, `RulesAndWorkerTest` 8→12, `SyncEngineTest` 56→68,
  `SyncPresentationTest` 9→16, `WebDavUrlAndCodecTest` 16→17; lint
  debug+release clean; debug+androidTest APKs built. **Live-rclone
  verification on main (`64d5a2e`) passed** (`/tmp/opencode/
  v07-filters-final-live.log`, `EXIT:0`): **709 total = 708 passed + 1
  rclone skip, 0 failures/errors, 37 suites**; **focused final delta
  verification of `64d5a2e` complete: no P0/P1** (P2 notes below).

#### Changed / fixed (Phase 2)
- **Backend (`53c2e5b`, `d772c00`, `64d5a2e`)**: `FileFilter.kt` added;
  `Models.kt` 8 fields; `Planner.kt` symmetric path/metadata enforcement and
  inert excluded records; `SyncEngine.kt` pre-validation, filtered conflict
  copies, `resolveConflicts` fresh local metadata + filter validation,
  record pruning/migration/expiry/baseline guards; `LocalFs.kt`
  `EngineRules.recordBelongsToRule` path checks; `RuleOverlap.kt`
  `RuleIdentity` all fields + conservative overlap; `WebDavClient.kt`
  buffer-limit label corrected to MiB.
- **UI/worker (`e505a24`, `5a27d4d`, `64d5a2e`)**: new `ui/FilterFormUi.kt`,
  `ui/RuleTemplatesUi.kt`; `ui/SyncPresentation.kt` health/latest-log/next-run/
  tracked totals; `ui/App.kt` advanced filter editor/tester/templates/health/
  help/summaries/chips/dirty preservation/FlowRow large font; `worker/
  SyncWorker.kt` `WorkerGate`/`WorkerDeferrals` per-rule DEFERRED logs;
  `RuleConditions.kt` `latestRunByRule` ignores DEFERRED for scheduling.
- **Review/fixes**: Phase 2a backend 3 reviews + Phase 2b UI 3 reviews (no P0;
  P1s fixed in `d772c00`, `5a27d4d`, `64d5a2e`); two delta reviews
  (backend/UI) found P1s fixed in `64d5a2e` (`resolveConflicts` fresh local
  metadata, deferred-log scheduling). Focused final delta verification of
  `64d5a2e` **complete: no P0/P1**; P2 notes = DEFERRED log volume on
  persistent deferrals (up to `MAX_DEFERRALS` retries per period; 30-min
  backoff, deliberate trade-off; could rotate 200-entry log cap),
  pre-existing manual/global scheduling edge now reflected in UI wording
  (KDoc at `SyncPresentation.kt:304-305` slightly broader than global branch
  — known note), and no other issues. `origin/main` still `677c09f` until
  push/CI; docs dirty pending supervisor commit.

#### Limits of this Phase 2
- Filters apply to file paths only, not directory pruning; overlap checks stay
  conservative for advanced filters (may flag rules that advanced filters
  could make disjoint, never relax extension safety).
- Regex/glob matching uses a deterministic character-access budget, not a
  hard timeout; no absolute ReDoS guarantee.
- UI tests are pure-helper JVM tests only (no Compose/instrumented UI tests;
  `androidTest` compile only). Filter tester models single-side local metadata
  rather than two-sided unencrypted remote behavior. Android `Store`
  persistence of `WorkerDeferrals` notices is not directly JVM-tested.
- Rule health next-run wording is heuristic/approximate (WorkManager/Doze may
  delay); no storage/quota summary, quick actions or history chart.
- Built-in templates only: custom saved templates are not persisted.
  Templates do not set encryption, schedule, notifications, paths or server.
- Modified-date fields are validated text inputs, not date pickers.
- Schedule visual picker/cron preview, full overlap/diff preview and full
  guided onboarding/remediation remain incomplete (UX-07/UX-11 Partial).
- `.wdsignore` (RULE-02) and rich notifications (AUTO-07) remain Planned.
- Final-delta P2 notes: persistent deferrals can emit up to `MAX_DEFERRALS`
  retries per period (30-min backoff, deliberate trade-off; could rotate the
  200-entry log cap); pre-existing manual/global scheduling edge now reflected
  in UI wording (KDoc at `SyncPresentation.kt:304-305` is slightly broader
  than the global branch — known note). No other final-delta issues.

### v0.7 Phase 1 — historical (unreleased; merged locally as `5f4442a` + `68dbb61` + `95416d5` on plan `2ea53d1`, docs `677c09f`; superseded by Phase 7 current above (and historical Phase 5/4b/4/3c); Phase 1 live-rclone verification passed at that time, 631 total = 630 passed + 1 skipped, 34 suites; delta verification complete: no P0/P1, P2 notes in `REVIEW.md` §14)

#### Added
- **v0.7 Phase 1a — server capability probe and persisted report (DAV-01, `5f4442a`)**:
  `WebDavClient.probeCapabilities` + `ServerCapabilities` (DAV classes, OPTIONS
  `Allow` methods, `Server`/`MS-Author-Via`, root PROPFIND Depth-0 with Depth-1
  fallback, ETag presence/strength, `supported-report-set`/`sync-collection`
  advertisement, LOCK/COPY/MOVE/MKCOL/DELETE/PUT flags, quota availability/used,
  self-entry reports, notes/errors, conservative defaults, never throws on
  HTTP/network/malformed responses). Capability report tied to the resolved
  client-config fingerprint and persisted per profile only on a committed save;
  stale reports cleared when the fingerprint no longer matches.
- **v0.7 Phase 1a — transport controls (DAV-06, `5f4442a`)**: per-profile
  connect/read/write timeouts (1..600 s; defaults 15/120/120), total request
  attempts via `maxRequestAttempts` (1..10; default 2 = previous two-attempt
  behavior; 1 = no retry), legacy unreleased `retryCount` JSON migrated, HTTP/2
  toggle (off forces HTTP/1.1), `Expect: 100-continue` on PUT with one retry
  without `Expect` on 417, HTTPS-only validation before client/TLS/proxy/key
  construction, preserved injected OkHttp timeout configuration, and forced
  no-redirect behavior.
- **v0.7 Phase 1a — per-profile proxy (DAV-05, `5f4442a`)**: HTTP/SOCKS proxy
  wired to every WebDAV call, connection test, capability probe and picker;
  HTTP Basic proxy authentication answered on 407 via OkHttp's
  `proxyAuthenticator` (never in origin `Authorization`); proxy password stored
  encrypted in Android Keystore; clearing proxy username clears proxy password;
  validation of type/host/port/username; proxy config applies via one shared
  `WebDavClientConfig`.
- **v0.7 Phase 1a/1b — TLS/auth expansion and certificate management (DAV-03,
  SEC-05, `5f4442a`/`68dbb61`)**: custom CA PEM import (validated, added to
  system trust; pinned leaf still takes precedence), PKCS#12 client certificate
  imported off the main thread (debounced) with password encrypted in Keystore,
  certificate metadata/removal confirmations and UI, expired/future pinned leaf
  certificates rejected, pinned fingerprint validated as 64 hex chars, hostname
  verification always on, unreadable-secret guidance. Trust-server-certificate
  TOFU fetch now supports proxy/mTLS/transport (temporarily disables trust and
  hostname checks only to show the fingerprint; sends no server credentials).
- **v0.7 Phase 1a/1b — server health/capability UI (UX-06, `68dbb61`)**:
  structured capability report with sections, quota, notes/errors and
  actionable recommendations (e.g. weak/missing ETag or missing Depth-0 stat);
  capability report copy/share is not implemented yet.
- **v0.7 Phase 1a — protocol/status hardening (DAV-10, DAV-12, `5f4442a`)**:
  HTTP-date `Retry-After` parsing (strict IMF-fixdate GMT/UTC plus documented
  ISO-Z forms), strict 207 Multi-Status parsing for MOVE/DELETE/PUT/
  `putReplace`/`deleteRemoteConditional` with per-resource failures and capped
  detail (10 failures / 4096 chars), strict HTTP status parsing for listings
  and root capability properties, clearer 413/423/424/507/417/429 messages,
  upload ambiguity treats 207/507/all 4xx except 408 as explicit failure,
  locale-independent percent encoding and exact-once path/Unicode/whitespace/
  traversal encoding tests.

#### Changed / fixed
- **Shared server wiring (Phase 1a+1b, `5f4442a`/`68dbb61`/`95416d5`)**:
  `WebDavClientConfig.fromProfile` / `WebDavClient.fromProfile` are used by the
  sync engine, connection test, capability probe and remote folder picker;
  saving the server form preserves all fields; TLS/certificate parsing runs off
  the main thread; FlowRow large-font layout fixes; `ProfileSecrets.kt`,
  `ProxyConfig.kt`, `WebDavClientConfig.kt`, `ServerSettingsUi.kt`,
  `ServerCapabilities.kt`, `RetryAfter.kt` added. Review fixes in `95416d5`
  cover review round findings (TLS/proxy/capability reports/transport
  settings). Test-only TLS fixtures were added under
  `app/src/test/resources/tls/` (RSA-2048/SHA-256 CA/server/client incl.
  expired/future server fixtures; passwords `serverpass`/`clientpass`; valid to
  2036; not packaged).
- **Historical Phase 1 status (at docs commit `677c09f`):** commits `5f4442a`,
  `68dbb61`, `95416d5` were merged on local main on top of plan commit
  `2ea53d1`; `origin/main` was still `2ea53d1` before Phase 1 docs push, then
  `677c09f`; Phase 1a 3 reviewers + Phase 1b 3 reviewers complete with fixes
  in `95416d5`; **delta verification complete: no P0/P1** (only P2 notes:
  legacy message fallback missing 507 code; direct-`<prop>` responses without
  status line tolerated; capability report dropped on edit-and-revert;
  cert-chain ordering edge; P12 base64 fingerprint/encode main-thread work).
  Full live-rclone verification on Phase 1 main **passed** at that time:
  BUILD SUCCESSFUL — 631 total = 630 passed + 1 skipped, 0 failures, 34 suites
  (`/tmp/opencode/v07-merge-live.log`, `EXIT:0`). Phase 2 above is now merged
  locally on `677c09f`; `origin/main` is still `677c09f` pending Phase 2 push;
  version remains `0.6.0`/9 until owner-approved v0.7.0 release.

#### Limits of this Phase 1
- Capability probe does not deep-probe csync/checksum/partial-PUT; capability
  copy/share absent; sync-collection is advertised-only.
- Custom CA is added to system trust; pinned leaf overrides CA; hostname
  verification always on; TLS version hints not implemented; PKCS#12 Keystore
  material is device-bound (re-import after restore/device change); no
  automated certificate expiry warning/rotation.
- Proxy is per-profile only (no global proxy/PAC); SOCKS credentials are stored
  but unsupported by OkHttp; only HTTP Basic proxy auth is supported.
- No keep-alive tuning; if a server silently ignores `Expect: 100-continue`,
  OkHttp may wait up to the read timeout; automatic retry sleep is capped at
  2 s.
- Remaining DAV-10 scope: `If` header/lock tokens, COPY 207,
  `If-Unmodified-Since`, global 429 backoff. DAV-13: capability-aware
  recommendations only (no automatic fallback/presets).
- Tests at Phase 1 worktree: **631 total = 626 non-live passed + 5
  `LiveWebDavTest` skipped, 0 failures, 34 suites** (new `ServerCapabilitiesTest`
  10, `WebDavTransportAndStatusTest` 11, `TlsProxyTest` 15, `Phase1bFixesTest`
  17, `ServerSettingsUiHelpersTest` 9; `PropfindParserTest` 15→18,
  `WebDavPathsTest` 4→9, `WebDavUrlAndCodecTest` 12→16); lint debug+release
  clean; androidTest APK compiled. Full live-rclone verification on main
  passed: **BUILD SUCCESSFUL — 631 total = 630 passed + 1 skipped, 0 failures,
  34 suites** (without live env 626 non-live passed + 5 skipped).

## [0.6.0] - 2026-12-29

### Added
- **Opt-in content verification (`verifyContents`)**: new per-rule
  `FolderRule.verifyContents` flag (default `false`, detection-only, NOT a
  `RuleIdentity` field; `StateCodec` legacy rules default false and
  round-trip true). UI switch **Verify file contents** is disabled with helper
  "Requires Propagate edits" unless **Propagate edits** is on, resets when
  propagation is turned off, and is saved as `verifyContents && propagateEdits`;
  the folder chip/summary/inspector show verification only when effective.
  When both flags are on, the engine streams SHA-256 of extension-visible local
  files each sync and `Planner` treats a hash mismatch (only when both record
  and local hashes are non-null) as `localChanged`: two-way/upload-only replace
  the upload, download-only becomes a conflict, both-sides changed becomes a
  conflict; legacy null-hash/unreadable metadata fallback still applies, and
  unreadable hash read falls back to metadata. Hash guards for expiry,
  deletion propagation and keep-both remain independent of `verifyContents`.
  Cost: reads/hashes visible local files every sync (battery/IO). Limitation:
  does not fix legacy migration laundering of a pre-existing same-size+mtime
  edit on first run; requires Propagate edits. Expiry/deletion/keep-both guards
  remain independently hash-guarded when verifyContents is on; legacy
  null-hash/unreadable files fall back to metadata.
- **BASELINE records for newly seen matching files**: engine now creates a
  `direction = "BASELINE"` `SyncedFileRecord` for both-present, previously
  unrecorded, visible, in-sync paths (no planned action and not a
  conflict/protected path) using the precomputed verify hash or a one-time
  SHA-256 (skips unreadable files). This closes the ambiguous-PUT recovery
  one-shot (next run baselines instead of a silent no-op) and the pre-existing
  "created on both sides at the same path/size was never baselined" gap.
  Baseline records trigger normal hash/ETag/expiry protections thereafter;
  `syncedAt = now` starts/resets the delete-after-sync expiry timer for
  previously unrecorded matching files. One-time hashing cost applies even
  with `verifyContents` off. Accepted baseline semantics: a baseline snapshots
  local/remote metadata plus the local hash without proving remote bytes equal
  local bytes — a same-size create-both or post-ambiguous-recovery pair with
  differing bytes can be recorded as synced (a later local deletion with
  deletion propagation could then move the remote copy to trash).
- **Batch A — replace-existing copy-promote fallback (`454036b`)**: replacing
  an existing local file (replace-download or keep-both canonical restore) no
  longer requires provider rename support. The old file is backed up into
  local trash via rename or a verified copy fallback (source size must be
  known; SHA-256 of source/copy is verified before deleting the original;
  unknown size still fails closed). The verified temp is promoted by rename or
  a verified copy into `baseName` (name/size/hash checks). On failure only the
  created target is deleted, and the backup is restored by rename or verified
  copy-back (inside `NonCancellable` when cancellation interrupts); if restore
  also fails, the old copy stays safely in local trash with its name in the
  message. Non-atomic crash window documented: killing the process mid-copy
  can leave a partial target plus backup in trash (next sync handles it or
  recover manually). Local-trash copy fallback now hash-verifies source/copy
  before deleting the original.
- **Batch A — cross-run download resume (`454036b`)**: resumable downloads
  persist a stable hidden pair `.wds-part-<key>` + `.wds-resume-<key>` in the
  target folder, keyed by the first 32 hex chars (128-bit) of
  SHA-256(`ruleId\nrelativePath\nremotePath`). Eligible only with a strong
  quoted ETag and known listing size ≥ 0; weak/missing ETags or unknown size
  keep within-run Range resume only (no sidecar). The strict v1 sidecar (≤1024
  bytes, exactly required keys `v=1`, `size=`, `etag=` base64url strong ETag,
  `enc=0|1`) contains no plaintext names/content; local metadata is locally
  visible. Pairs survive retryable network/read exhaustion and
  `CancellationException` when >0 wire bytes were written; deleted on success,
  412, final 416, malformed/4xx, size/cap mismatch, decrypt/hash failure,
  target race/promote/snapshot failure, invalid sidecar, or non-resumable
  paths. Corrupt/invalid/version/enc/size/ETag mismatch/zero mtime/stale >7
  days discards the pair and starts fresh. Complete adopted temp
  (`size == expected`) promotes directly on the next run without GET (no 416
  re-download); encrypted downloads resume ciphertext then decrypt;
  replace-existing downloads participate with the snapshot/hash guard. Stable
  temp/sidecar creation requests octet-stream extensionless-safe names and
  falls back to a random non-resumable temp if the provider renames/rejects.
  7-day pair expiry (either temp or sidecar mtime ≤ 0 treated stale) and
  1-hour orphan sweep; `.wds-part-*`/`.wds-resume-*` are reserved locally and
  remotely (ignored even with includeHidden; old orphan/expired files swept
  locally). Privacy note: unencrypted partial plaintext may persist locally up
  to 7 days after cancellation/network failure. No upload resume or generic
  chunking (uploads remain plain PUTs).
- **Batch B — weak/missing ETag compatibility mode (merged locally as
  `c0eba36` on `454036b`, default off)**: new per-rule
  `FolderRule.allowWeakServerEtags` (default `false`, NOT a `RuleIdentity`
  field; legacy JSON defaults false; round-trips true). UI switch **Allow
  weak/missing ETag servers** with warning subtitle, folder summary, chip
  **Weak ETag compatibility**, and inspector row. Default fail-closed behavior
  is unchanged: `verifyRemoteUnchangedBeforeMutation` classifies
  Confirmed/Changed/Unconfirmable; definite size/mtime mismatches are evaluated
  first and always return Changed (even with compat on; weak/matching/
  malformed/missing ETags never mask a definite change); Changed always aborts
  replace-upload no-strong-ETag fallback, delete-remote MOVE, and
  `resolveConflicts` KEEP_LOCAL (no MOVE/PUT/trash; remote/record preserved).
  Unconfirmable (null stat/stat exception/unknown size/missing mtime/missing or
  malformed stat ETag/malformed expected ETag) fails closed with reason +
  capability hint ("enable 'Allow weak/missing ETag servers' …"). With the
  flag on, unconfirmable checks proceed through the existing trash-backed
  paths (remote MOVE/create; old copies in trash subject to retention default
  30 / 0 forever) and log a compatibility note with reason. Replace downloads
  and keep-both canonical restore: strong listing ETag is always passed as
  expectedEtag/strong-validated with `If-Match`/`If-Range` in both modes;
  default weak listing ETag is passed and weak-validated per RFC 9110; missing
  listing ETag stays null; malformed listing ETag fails closed before GET in
  default mode; with compat on weak/missing/malformed/unusable listing ETags
  pass `expectedEtag = null` with a compatibility note (local snapshot/hash
  guard, verified temp, local trash backup still active). Plain new downloads
  always pass expectedEtag null; cross-run resume remains strong-ETag only even
  with compat on.
- **Batch B — diagnostics**: once-per-listing note when files exist,
  propagation is enabled, compat is off, and any listing ETag is
  weak/missing/unusable ("server returns weak/missing/unusable ETags;
  replace/delete propagation … may stop safely until 'Allow weak/missing ETag
  servers' is enabled"); `resolveConflicts` surfaces listing diagnostic notes
  and compat notes in failure IOException and logs success compat notes as a
  success log entry. Residual compat risks: stat exceptions/timeouts or missing
  metadata proceed only when opted in; trash retention limits recovery of
  replaced/deleted copies; stat→MOVE/PUT remains non-atomic; malformed listing
  ETag is treated as no ETag only in compat mode; old copies still go to
  trash.

### Changed
- **Weak-ETag/content-hash robustness and cancellation**: pre-hash loop checks
  cancellation per visible local file; `ContentHash.sha256` takes an optional
  per-chunk callback (cancellation propagates mid-file); unreadable legacy
  records are not re-opened during one-time migration (precomputed hashes are
  reused, including null); `ContentHashTest` adds the per-chunk callback test.
- **Batch B replace-download expected ETag and compat logging**: strong listing
  ETags stay strong-validated and conditional in both modes; default weak
  listing ETags are passed/weak-validated; compat mode skips unusable listing
  ETag expectation with a note; compatibility notes include the action, path,
  and reason (`weak-server compatibility used for <action> on <path> (<reason>)`
  with `remote unchanged could not be confirmed: <reason>` for pre-mutation
  checks); once-per-listing diagnostic when propagation is on and compat off;
  `resolveConflicts` surfaces notes in failure/success logs.
- **Batch A remote/local reserved names and copy-fallback verification**:
  `.wds-resume-*` added to reserved local and remote names alongside
  `.wds-part-*` (ignored even with includeHidden); local-trash copy fallback
  hashes source and copy before deleting the original; stable temp/sidecar
  names use octet-stream extensionless-safe MIME and fall back to random
  non-resumable temps if providers rename/reject them.

### Fixed
- **Batch A/B review fixes**: local children listing errors are no longer
  swallowed into an empty listing (fail run without deleteRemotes/trash);
  remote `.wds-resume-*` names are filtered as reserved; stable temp/sidecar
  MIME is extensionless-safe; local backup copy fallback verifies hashes;
  sidecar parser is strict (all four keys required, no duplicates/unknowns,
  bounded ≤1024 bytes, strict size/base64url/enc validation); complete adopted
  temp promotes without GET; resume key is 128-bit path-isolated; weak-compat
  definite size/mtime mismatches take precedence over ETags in both modes;
  unconfirmable checks distinguish stat exception/null/unknown size/missing
  mtime/missing or malformed tags with capability hint; `resolveConflicts`
  diagnostic/compat notes surfaced; weak mode does not enable cross-run resume
  for weak ETags.
- **Fail-closed download hash and ambiguous PUT recovery**: download temp hash
  failure now aborts before backup/promote (`cannot verify content hash of
  downloaded <name>`), cleans temp, preserves the old local file/baseline and
  creates no record. Ambiguous PUT recovery is accepted only when the captured
  uploaded-byte digest exists (digest from spool/encryption/request-body after
  a full copy); missing digest throws `cannot confirm uploaded content hash
  after recovery: <name>` and the next run creates a `BASELINE` record; there
  is no post-PUT live re-read. Residual caveat: the spooled digest is computed
  before the PUT, so recovery can still accept a pre-existing same-size object
  if the request was never sent (digest present); the recovery flow is
  documented.
- **Trash basename privacy under any encrypted rule**: remote `.wds-trash/`
  entries now hide plaintext basenames for every encrypted rule —
  `<stamp>-<token>` when `encryptFilenames` is on (existing token path,
  random-hex fallback if oversized), `<stamp>-<randomHex(8)>` (16 hex chars)
  for content-only or folder-name-only encryption; plaintext rules keep
  `<stamp>-<basename>`. Collision suffixes and retention stamp parsing are
  unchanged. Local `.wds-trash-<UTC>-<name>` siblings remain plaintext on
  device (documented local-only).

### Documentation / tests
- Version is **`0.6.0`** (versionCode 9); **v0.6.0 released 2026-12-29 at
  `f4ce09a`** (tag `v0.6.0`; release-prep tree `15ae7f8`). Prior `v0.5.1` was
  released 2026-12-28 at `727cb39`; PR #1 (setup-gradle SHA bump) merged as
  `f3502ad` with CI green; PR #3 (Gradle wrapper + 10 deps) deferred.
  `feat/verify-contents` was merged locally as **`8b8c050`** and documented
  at `481b425`; Batch A is merged locally as **`454036b`** and Batch B +
  consolidated fixes as **`c0eba36`**; those changes and docs are on main at
  **`15ae7f8`** (pushed, CI green `52446140010`).
- Tests: **557 total** across **29 suites** — **live-rclone verification
  passed at `c0eba36`** (`:app:testDebugUnitTest :app:lintDebug :app:lintRelease
  :app:assembleDebug :app:assembleDebugAndroidTest --rerun-tasks` + rclone
  env): **556 passed + 1 skipped, 0 failures** (4/5 `LiveWebDavTest` pass, 1
  rclone precondition skip); **without live env: 552 non-live passed + 5
  `LiveWebDavTest` skipped, 0 failures/errors**; `lintDebug` + `lintRelease`
  clean (6 pre-existing hints). **Delta verification complete: no P0/P1**
  (only P2 test-coverage notes: no direct cancel inside `moveLocalToTrash`
  copy-drain test, `resolveConflicts` success-log listing diagnostic note not
  directly tested, pre-existing blank-ETag mtime-unknown size-only fallback;
  code correct by inspection). Deltas: **+89 vs v0.5.1 468**; +57 vs `481b425`
  500: new `CrossRunResumeTest` 30, `ReplaceFallbackTest` 9, `WeakCompatTest`
  17, `WebDavUrlAndCodecTest` 11→12; `ContentHashTest` 3 and
  `VerifyContentsTest` 30 unchanged. Batch A 3 reviews + Batch B 3 reviews
  done; consolidated fixes applied. Historical merged `feat/verify-contents`
  verification at `8b8c050` was **500 total = 499 passed + 1 skipped** with live
  rclone (4/5 live pass; 1 rclone precondition skip; 26 suites; without live
  env 495 passed + 5 skipped), delta verification complete no P0/P1, P2 notes
  documented (BASELINE snapshot/diff-bytes semantics and expiry-timer reset,
  verifyContents Propagate-edits dependency/visible-only/legacy fallback/
  laundering, local trash plaintext on device).

## [0.5.1] - 2026-12-28

### Changed
- **Propagate edits: ETag mismatch is a remote-side change (commit
  `b82a138`)**: with **Propagate edits** on, a baseline ETag mismatch (both ETags present) is
  folded into `remoteChanged` alongside size/mtime changes instead of
  immediately forcing a conflict. In two-way and download-only rules, a
  remote-only edit auto-downloads (`REPL↓`) when local is provably unchanged
  (known local size ≥ 0, both local mtimes > 0, same size and mtime):
  conditional GET with strong ETag, strict response ETag validation, verified
  temp, old local moved to `.wds-trash-*`, record baseline updated. Weak or
  missing ETags still auto-download remote size/mtime edits via a fresh GET
  without `If-Match`/`If-Range` (mid-download remote changes rely on response
  ETag/size validation and local snapshot protection, not `If-Match`). Both
  sides changed still conflict (keep-both conflict copies unchanged);
  upload-only remote-only edits still conflict; download-only local-only
  edits and upload-only local-only uploads keep their existing behaviour;
  unknown/0 local size or mtime or local change stays a conservative conflict.
  deletion propagation still unchanged: a changed remote ETag still blocks
  `deleteRemotes`/remote delete propagation. Remaining limitations:
  local-only same-size/same-mtime edits with remote unchanged are still
  invisible to the planner (destructive paths are hash-guarded, but the local
  edit is not proactively uploaded until metadata/remote change/transfer);
  migration can launder a pre-existing same-size+mtime edit into the baseline;
  ambiguous PUT recovery where HEAD confirms size without `writeTo` recording
  sets `localHash = null`; download-temp hash failure degrades to null;
  blank-ETag stat fallback is size-only when listing mtime is unknown;
  weak/missing ETag stat re-probe residual race; empty quoted ETags are
  rejected strictly; replace downloads against weak server ETags require a
  compatible GET response ETag; expiry hash keep-skip may repeat until
  resolved.
- **Weak/missing ETag response validation for replace downloads**: replace
  downloads (`replaceDownloads` and keep-both canonical restore) pass the
  listing ETag as `expectedEtag` to GET; the client (commit `82b255e`) requires
  a compatible response ETag on 200/206 — strong exact comparison for strong
  tags, RFC 9110 §8.8.3.2 weak comparison for weak tags. Missing/mismatch/
  malformed expected tags fail safely with an error; plain new downloads pass
  null and do not require a GET response ETag. Malformed listing ETags on
  replace downloads fail closed (error, local/baseline preserved), and servers
  that list a weak ETag but omit/alter it on GET fail replace downloads safely.
  Added 3 `WebDavClientTest` weak-ETag response tests (62→65).
- **Content-hash local baselines (`localHash`) and hash-guarded safety**
  (commit `af0315e`): `SyncedFileRecord.localHash`
  stores SHA-256 hex of local plaintext content
  captured at sync — uploads (hash of bytes actually uploaded, computed during
  spool/encryption/request-body streaming), replace uploads, conflict-copy
  uploads, downloads (verified plaintext temp), replace downloads, and keep-both
  canonical downloads. One-time migration hashes legacy non-tombstone records
  only when recorded size+mtime strictly match current local (never overwrites
  a non-null hash; migrated hashes are used in the same run); legacy null-hash
  records keep metadata fallback until migrated/transferred. Replace-download
  pre-check compares current local hash against record/migrated hash; mismatch
  or unreadable local becomes a late conflict (both files preserved, no
  overwrite/trash, baseline retained; keep-both applies when enabled; repeats
  on later runs without keep-both). Legacy null-hash first replace is allowed
  by metadata and passes the runtime hash as expected snapshot. `downloadFile`
  replace guard confirms content by hash match even when provider metadata is
  unknown (so keep-both canonical restore succeeds on unknown metadata when
  the hash matches); hash mismatch/unreadable aborts; without a hash the strict
  metadata guard (unknown metadata aborts) remains. Delete-local propagation
  with a baseline hash keeps the local file on hash mismatch/unreadable, removes
  the stale record, and logs a skip; next sync two-way/upload-only uploads local
  to restore remote while download-only leaves local untouched without remote
  mutation. Delete-after-sync expiry is hash-guarded using
  `effectiveBaselineHash = record.localHash ?: migratedLocalHashes[relativePath]`:
  legacy null-hash expired records edited in the same run after start-of-run
  migration are kept (file+record, no tombstone/deletion, content-changed
  log); unchanged legacy records still expire/delete; edited/unreadable local
  file and record are kept (skip logged, may repeat on later runs); legacy
  null hash with no migrated hash keeps metadata-only expiry.
- **Pre-mutation Depth-0 `stat` re-probe**: when no strong ETag is available,
  replace-upload fallback (trash old + create-only PUT), delete-remote MOVE, and
  `resolveConflicts` KEEP_LOCAL MOVE re-probe remote via Depth-0 PROPFIND.
  Fail closed (no MOVE/PUT/trash) on null stat, malformed expected ETag,
  expected ETag missing/incompatible from stat, unknown/mismatched size, or
  known expected mtime missing/mismatched from stat. Strong-ETag paths continue
  using `If-Match`. A residual non-atomic race between stat and MOVE/PUT remains
  (trash preserves the old copy), and servers without working Depth-0 stat fail
  weak/no-ETag remote mutation/resolution paths safely.
- **Cancellation safety**: `CancellationException` is rethrown rather than
  swallowed as an I/O error in content-hash and pre-mutation stat probe paths,
  and completed rule records are persisted before the expiry sweep so partial
  progress survives cancellation.
- **Documentation / UI status**: README, HANDOFF, PLAN, REQUIREMENTS, REVIEW
  and TESTING were refreshed for the edit-propagation/hash policy, release
  status and PR state (commits `1e4be0a`, `880aa32`); UI behaviour is
  unchanged beyond the documented sync policy (no new UI features in 0.5.1).
- Test suite expanded to 468 tests (463 non-live + 5 opt-in live tests skipped
  without live env; +32 vs the 436-test prior main docs baseline, +29 vs commit
  `82b255e`, +49 vs v0.5.0):
  new `HashHardeningTest` (25) and `ContentHashTest` (2), expanded
  `WebDavClientTest` (65, +3 from `82b255e`), `FinalReviewFixesTest` (43),
  `WebDavUrlAndCodecTest` (10); `PlannerTest` 23, `TrashTest` 38,
  `EncryptedFoldersAndPaddingTest` 29; merged-tree live-rclone verification
  at `af0315e` passed: BUILD SUCCESSFUL, 468 total = 467 passed + 1 skipped
  (4/5 `LiveWebDavTest` pass; 1 rclone precondition skip), 0 failures;
  `lintDebug` + `lintRelease` clean; without live env 463 passed + 5 skipped.

### Fixed
- **Baseline integrity on failed/conflicted paths (P0)**: uploads/downloads/
  replace failures, `deleteRemotes`/`deleteLocals` failures, conflict paths,
  and unresolved conflict-copy failures are protected; `mergeRuleRecords`
  only refreshes remote ETag/mtime baselines for non-protected existing
  records while fresh successful transfer records still store new baselines.
  A failed auto-download retries next run, a both-changed conflict stays a
  conflict instead of turning into an overwrite on later runs, and a failed
  download after local deletion retries instead of becoming a remote deletion.
- **Mid-sync local-edit guard (P1)**: before a replace download
  (`replaceDownloads` or keep-both canonical restore) backs up/promotes, it
  requires known local snapshot metadata (size ≥ 0 and mtime > 0) unless a
  confident local hash matches, and re-checks the local target against the
  planned snapshot (size and mtime; hash match confirms content even when
  provider metadata is unknown). If metadata is unknown/unconfirmable without a
  hash it aborts before backup with "cannot confirm local file unchanged during
  download, kept existing"; if the target disappeared/changed or hash
  mismatches/unreadable it aborts with an error. Either way it keeps the
  existing local file, creates no backup/trash, cleans temp, and leaves the
  record baseline unchanged (protected). Initial regressions:
  `keepBothCanonicalRestoreAbortsWhenLocalSnapshotMetadataUnknown` (later
  superseded by hash confirmation tests), `sameSizeMtimeOnlyLocalEditDuringReplaceDownloadAbortsSafely`.

## [0.5.0] - 2026-12-26

### Added
- **Trash & retention before destructive deletes**: conflict resolution,
  deletion propagation, no-ETag replace uploads, and replacements of existing
  downloads move the old copy into a hidden trash first instead of deleting
  outright — remote `<ruleRoot>/.wds-trash/<UTC stamp>-<name>` via WebDAV
  `MOVE` (`Overwrite: F`, optional `If-Match`; only 201/204 succeed), local
  `.wds-trash-<UTC stamp>-<name>` siblings (verified copy fallback when the
  provider cannot rename). A failed trash move aborts the operation and
  leaves the original untouched. Per-rule `trashRetentionDays` (default 30,
  0 = keep forever) sweeps expired trash during sync: bounded per run,
  failure-tolerant, ages remote entries by the UTC stamp in their name (not
  file mtime), never sweeps remote trash for download-only rules, and never
  leaks basenames in encrypted-rule trash. Trash and reserved engine names
  (`.wds-trash*`, `.wds-part-*`, `.wds-old-*`; later Batch A adds
  `.wds-resume-*`) are never synced, even with
  hidden files enabled.
- **Range-resume downloads within a run**: retries interrupted downloads with
  `Range`, `If-Range` and `If-Match`, accepting only strong (quoted) ETags as
  resume validators; weak/missing ETags restart safely from zero. Handles
  `206` with strict `Content-Range`/ETag validation (rejecting wildcard or
  mismatched totals), restarts on `200` or provider append failure, handles
  `416`, bounds attempts (`MAX_DOWNLOAD_ATTEMPTS = 4`) and transfer size per
  attempt, honours retryable HTTP statuses and clamped `Retry-After`, and
  decrypts encrypted downloads via a ciphertext temp + plaintext temp,
  cleaning every temp on failure, cancellation and provider auto-rename.
  Resume is within a single run only (no cross-run partial files) —
  historical v0.5.0 behavior; Batch A in `[Unreleased]` adds cross-run download
  resume for strong ETag + known size.
- **Opt-in padded encrypted format (WDS4)** via `padEncryptedSizes`:
  encrypted uploads with a known size use WDS4 (PBKDF2 600k, chunked
  AES-256-GCM) with deterministic 4 KiB size buckets and an encrypted,
  authenticated plaintext length prefix; the cleartext header carries no
  length or plaintext. Unknown local size falls back to WDS3; `MAX_PLAIN_SIZE`
  is 8 GiB − 8 MiB so padded ciphertext stays under the 8 GiB download cap.
  Legacy WDS3/WDS2 files remain decryptable and accepted without conflicts
  when padded mode is on.
- **Opt-in encrypted folder names** via `encryptFolderNames`: remote
  subfolder names below the plaintext rule root become `wdsd1-` tokens using
  a domain-separated key (`webdav-sync-dirname-v1`, 600,000 PBKDF2
  iterations) distinct from file-name tokens (`wds1-`, legacy 120k KDF);
  legacy plaintext folders remain readable and are reused for new uploads in
  that folder, while new folders get tokens. Oversized tokens (>240 chars)
  fail safely before any network mutation; wrong/undecryptable tokens fail
  loudly with no plaintext fallback; token folders move to raw trash paths.
  Both new flags are rule identity fields, serialized with legacy defaults
  off, and shown on folder cards/wizard/review.
- **ETag baselines and conditional WebDAV operations** (`DAV:getetag`):
  conditional replace (`PUT If-Match`; 412 stops without overwriting),
  conditional delete propagation (`DELETE If-Match`), conditional download
  replace (`GET If-Match`, local copy backed up and promoted safely; 412
  leaves it untouched), and changed-ETag detection before propagation
  propagate/delete actions (changed remote becomes a conflict instead of
  being overwritten or deleted).
- **Opt-in Keep-both conflict copies**: on a two-sided conflict the phone
  version is saved as a synced `<name>.conflict-phone-<UTC timestamp>.<ext>`
  copy and the server version is restored at the original name (conditional
  GET where an ETag exists); explicit conflict resolution now moves the
  discarded side to trash first.
- Instrumented `androidTest` suite (`KeystoreCryptoInstrumentedTest`,
  `StoreInstrumentedTest`, `MainActivitySmokeTest`) compiles in CI via
  `:app:assembleDebugAndroidTest`; dependency verification metadata now
  covers the `androidTest` artifacts (aapt2, BOMs) for fresh CI caches.
- Test suite expanded to 419 tests (414 non-live + 5 opt-in live tests
  skipped without live env): new `FinalReviewFixesTest` (28),
  `DownloadCapTest` (4), `TrashTest` (38), `DownloadResumeTest` (40),
  `EncryptedFoldersAndPaddingTest` (29), expanded `WebDavClientTest` (62),
  `FileCryptoTest` (30), `EncryptedNamesTest` (9), `PlannerTest` (20) and
  `SyncEngineTest` (56).

### Fixed
- WDS4 header no longer exposes the exact plaintext length (crypto review
  P0); length is inside the authenticated encrypted payload and padding is
  validated.
- Trash retention now ages remote entries by their UTC stamp rather than
  server-preserved mtime (a just-trashed old file is not swept immediately),
  and the per-rule trash/flag fields are wired through models, codec, UI and
  rule identity.
- Range resume hardening: wildcard `Content-Range` totals on unknown-size
  listings and weak/missing ETags on replace paths are rejected/restarted
  instead of splicing partial data; failed/cancelled downloads clean both
  ciphertext and plaintext temps, including provider-renamed temps.
- MOVE treats only 201/204 as success and is never retried; 412/409 fail
  safely.
- **Final review round fixes**:
  - Post-upload/remote baselines: `RemoteStat` + Depth-0 PROPFIND `stat`
    capture ETag/last-modified after upload, replace-upload and conflict-copy
    upload, so a later same-size remote edit conflicts instead of being
    overwritten or trashed; if `stat` is unavailable the baseline stays
    unknown until the next listing merge.
  - Direction-aware one-way deletion propagation: upload-only moves a deleted
    local file's remote copy to trash and re-uploads a deleted remote file;
    download-only moves a deleted remote file's local copy to trash and never
    mutates remote or MKCOLs `.wds-trash`; two-way unchanged.
  - Weak/non-strong ETags are filtered to null before every conditional
    `PUT`/`GET`/`MOVE`/`DELETE` (replace-upload falls back to trash+create,
    replace-download fresh GET, delete-propagation MOVE without `If-Match`,
    conflict resolution same); `If-Match` rejects wildcard `*`,
    whitespace/control and malformed values client-side; conditional
    206/200 GET responses must carry a matching strong ETag.
  - Shared trash retention uses the maximum `trashRetentionDays` across
    enabled sibling rules sharing the same local tree or same profile
    account + normalized remote root, and any `0` (keep forever) disables
    sweeping there; only engine-stamped trash entries are swept (no mtime
    fallback; arbitrary files in `.wds-trash*` untouched); exact local
    `.wds-trash` excluded even with hidden files enabled.
  - Keep-both conflict copies restricted to two-way rules (switch hidden and
    saved false on one-way); conflict review labels encrypted server sizes as
    encrypted on-wire sizes; accurate UI copy for encryption/trash/padding
    fallbacks (including that disabling file-name hiding exposes `wds1-*`
    literal names and resets records, and non-`.enc` remote files are
    ignored/reported, not conflicts).
  - Cancellation checks in every transfer/delete/conflict loop; completed
    records and removals persisted under `NonCancellable` before rethrow,
    with the final merge before trash sweeps.
  - Providers reporting temp size `-1` are supported by trusting counted
    bounded bytes (encrypted GCM/length still verified); stream leaks fixed
    in trash/download copy fallbacks and conflict-copy creation (partial
    copies deleted, inputs closed).
  - `resolveConflicts` takes the run mutex non-blocking (fails fast when
    busy), KEEP_REMOTE works without a profile/password, KEEP_LOCAL returns
    clear unreadable-secret errors, and rule identity is rechecked before
    record removal.
  - Folder-token validation limited to directories needed by visible planned
    uploads/replacements/two-way conflict copies (reusing legacy plaintext
    dirs); a too-long planned upload fails before MKCOL/PUT; padding-skipped
    note logged per unpadded fallback upload.
  - `ensureCollection` preserves segment whitespace (MKCOL for folder names
    with leading/trailing spaces); `DownloadCapTest` covers the exact 8 GiB
    boundary, 8 GiB+1 pre-GET rejection and unknown-size 512 MiB 206 totals.
  - Instrumented `androidTest` safety: Keystore tests never delete a
    pre-existing production alias; Store tests skip on devices with existing
    app data and restore captured state.
  - Replace-existing downloads still require provider rename support
    (copy-promote fallback intentionally not implemented; clear error leaves
    the previous file intact) — historical v0.5.0 behavior, superseded by
    Batch A copy-promote fallback in `[Unreleased]`.
- Test determinism fixes (fixed clocks/stamps for trash and conflict-copy
  names, temp-file assertions) to remove flakiness.

### Still not implemented
- Cross-run resume for uploads or downloads (Range resume is within one run
  only), resumable uploads, generic WebDAV chunking, Nextcloud OAuth or
  provider chunked-upload APIs (guidance only).
- Automatic newer-wins conflict policy (explicit review, keep-both copies and
  trash-backed resolution only).
- On-device execution of the instrumented suite (compiled only; needs device
  or KVM emulator), plus device Keystore/SAF/WorkManager/TLS-pinning checks.

## [0.4.0] - 2026-12-26

### Added
- **Opt-in edit propagation** per folder (`propagateEdits`): records capture
  local size/mtime and remote size/mtime baselines; a one-sided edit replaces
  the unchanged other side (delete-then-transfer, keeping create-only PUT),
  while two-sided edits stay conflicts.
- **Opt-in deletion/rename propagation** per folder (`propagateDeletions`):
  when one side deletes a file, the other side's unchanged copy is deleted;
  an edited copy wins over a deletion. Renames appear as delete + new file.
- Folder cards and wizard/review show Edit propagation / Deletion propagation
  chips and switches; 220 tests (3 new end-to-end propagation tests).

## [0.3.1] - 2026-12-26

### Added
- Explicit conflict resolution in the Logs conflict review dialog: choose
  "Keep local copies" (deletes remote copies, next sync uploads local) or
  "Keep remote copies" (deletes local copies, next sync downloads remote),
  with a destructive confirmation; only listed conflict paths are affected.
- Support for this resolution flow in the WebDAV client and engine with
  unit tests (217 tests total).

## [0.3.0] - 2026-12-26

### Added
- **Per-folder sync conditions** (Folder form → Sync conditions): each folder
  can use app-wide settings or override its own schedule (manual/1/4/6/12/24 h),
  network mode (Wi-Fi/unmetered or any network), allowed Wi-Fi names,
  roaming permission, charging-only, minimum battery % and notification
  preferences (success / changes / error). Scheduled sync evaluates these per
  rule; manual Sync now still bypasses them. Folder cards label Local Folder,
  Remote Folder and Sync Conditions, including per-folder chips.
- **Guided Add-folder wizard** (Folders → Direction → Sync conditions →
  Review) with file-type presets, summary review, Back/Continue validation
  and large-font-safe footer; editing keeps the full form.
- **Hidden files option** per rule ("Include hidden files").
- **Encrypted file names option** per rule ("Hide file names on server"):
  base names become reversible AES-256-GCM tokens (`wds1-…​.enc`) using a key
  derived from the passphrase; legacy `<name>.enc` files remain readable.
- **Conflict review dialog** in Logs: lists each conflicted path with local
  and remote sizes and guidance; no automatic overwrite.
- **Digest authentication** (RFC 7617/7616 MD5/SHA-256, qop=auth) with a
  Basic/Digest selector on the server form.
- **Pinned self-signed certificates**: after a certificate test failure,
  the user can inspect and pin the server's SHA-256 leaf fingerprint
  (trust-on-first-use); "Forget pinned certificate" clears it.
- **Transient request retries** for idempotent WebDAV calls and safe upload
  recovery (HEAD probe) when a PUT response is lost ambiguously.
- **Appearance setting** (System / Light / Dark) in Settings; storage &
  sync-records summary; Home/Folders labels; reduced-motion support;
  background WorkManager runs reflected in the UI busy state; searchable
  server choice when >4 servers; folder-card long-press opens actions;
  Compose previews; extracted design tokens/theme (`ui/theme/Theme.kt`,
  `ui/Motion.kt`); Gradle version catalog (`gradle/libs.versions.toml`).
- Remote-folder picker improvements from earlier in the cycle: generic WebDAV
  folder browsing with breadcrumbs, search, retry/parent recovery, inline
  new folder (MKCOL) and confirm current/root.

### Changed
- All new protocol/features stay generic WebDAV; Nextcloud-specific
  protocols (OAuth, chunked upload endpoints) are **not** implemented.
  Nextcloud help text remains as guidance only.
- Test suite expanded to 215 tests (210 pure-JVM + 5 opt-in live).

### Still not implemented
- Edit propagation (missing-files sync only; same-size edits undetected;
  no rename/delete propagation).
- Resumable Range downloads / resumable partial uploads (plain PUT with
  retries + response-loss recovery only); approximate plaintext size still
  inferable from encrypted file size; folder names stay visible.
- Automatic overwrite resolution for conflicts (explicit review + guidance
  only); OAuth; on-device instrumented tests (no emulator/KVM on host).

## [0.2.0] - 2026-12-26

Hardening release addressing all P0 findings and most P1 findings from the
consolidated 7-agent review in `REVIEW.md`, plus reliability and UI
improvements inspired by modern Compose design patterns. Remaining deferred
items are listed in `REVIEW.md` §7.

### Security
- WebDAV Basic auth now UTF-8 encoded; server URL validated and normalised.
- WebDAV responses capped at 8 MiB; PROPFIND parser rewritten as a linear
  tokenizer with depth/node limits, no entity expansion, and status-aware
  `propstat` handling; listing requires the folder's own self entry.
- MKCOL existence checks use PROPFIND before accepting 405/403 and retry
  without a trailing slash; HEAD returns explicit outcomes instead of
  silently skipping verification; forced `Content-Encoding` on GET is
  rejected.
- File encryption format upgraded to WDS3 (AES-256-GCM, PBKDF2-SHA256
  600k iterations, random per-file base nonce, authenticated header);
  legacy WDS2 files remain decryptable. Passphrase policy (min 12 chars,
  3+ distinct characters) added.
- Keystore blobs are versioned and bound to a context via AES-GCM AAD;
  legacy blobs still decrypt; unreadable secrets produce clear messages.
- Release builds are signed with a private release key from CI secrets
  (never the committed debug key); ProGuard/R8 rules tightened; backups
  disabled for secrets; `FLAG_SECURE` set on the activity.

### Data safety
- DataStore state rewritten with atomic updates, schema-safe JSON codec,
  corrupt-value backup and graceful recovery instead of crashes.
- Sync engine reloads fresh state per rule, merges records atomically,
  never resurrects records for rules edited/deleted/disabled mid-run,
  and re-checks expiry safety before each local delete.
- Auto-delete after N days now requires a clean run, an unchanged remote
  copy, a matching file at the recorded URI, no other enabled rule using
  the same document, and a known mtime; deleted files leave tombstones to
  prevent re-download loops and re-download when the remote changes.
- Downloads write to a unique hidden temp file, verify size, never
  clobber a target that appeared mid-transfer, and fall back from rename
  safely; provider auto-renamed folders abort instead of misplacing files.
- Uploads guarded with `If-None-Match: *` (412 protects another device's
  copy); unknown local sizes are spooled; remote files with duplicate
  logical names fail loudly; stale temp files (>1 h) swept.
- Encrypted rules ignore non-`.enc` remote files and report the count.

### Background sync
- Foreground worker declares `dataSync` FGS type (Android 14+), checks
  battery before `setForeground`, catches FGS restriction errors, maps
  outcomes via testable `WorkerDecision`, uses `POST_NOTIFICATIONS` flow,
  and requests storage-not-low in constraints.
- Manual "Sync now" runs through a unique foreground WorkManager job owned
  by `SyncViewModel`, so progress and bookkeeping survive rotation,
  backgrounding and process death; manual runs bypass schedule/battery/
  network gates.

### UI
- Folder cards show health badges and last-run summaries; Home has a
  status dashboard headline, "Needs attention" summary and cleaner setup
  checklist; Folders have a read-only inspector sheet
  (Overview / Activity / Rules) with Sync now, Edit and Delete.
- Logs screen has search, counted outcome filter chips, an attention strip,
  day grouping, "Show older runs" pagination, outcome-aware icons and
  animated expansion; log entries carry `ruleId` and `outcome`.
- Servers/Folders/Settings: dirty-state discard guards, snapshot saves,
  duplicate-account and read-only folder warnings, passphrase-change
  confirmation, inline test failures, behaviour-preserving atomic toggles
  and deletes, battery-optimisation shortcut, accessibility semantics.
- Adaptive launcher icon, theme/splash resources (with contrasting splash
  icon background), list item animations, scrollable empty states and
  large-font-safe action bars.
- Settings: dirty tracking with discard confirmation (Cancel, tab switch
  and system Back) and an "Apply sync settings?" summary dialog.
- Accessibility: heading semantics, item-specific action labels, button
  labels on overview rows, live-region sync status, non-duplicated switch
  semantics.

### Quality
- Test suite expanded to 198 unit tests (37 WebDAV client tests,
  41 sync-engine end-to-end tests, crypto, Keystore framing, parser,
  overlap, worker, presentation and corruption tests) plus opt-in live
  WebDAV tests; the live tests run in CI against a throwaway rclone WebDAV
  server.
- CI: SHA-pinned actions, wrapper validation and Gradle caching, unit
  tests + lint + debug APK + R8 release smoke build, report artifacts,
  SHA-256 checksums and a tag-driven signed release workflow.
- Second review pass fixes: Keystore legacy IV fallback (0x01 byte) with
  JVM framing tests; corrupt preferences-file backup + acknowledged reset
  warning; single-unescape PROPFIND hrefs; bounded streaming downloads
  (known size / 512 MiB unknown-size cap); migration of legacy URL-embedded
  credentials and client rejection of userinfo URLs; cached-directory fix
  for sibling nested downloads; changed-during-upload guard for
  encrypted/spooled uploads; passphrase change included in engine rule
  identity; atomic conditional record merge and cancellation bookkeeping;
  opaque SAF document identity; profile URL/username change clears that
  profile's records; battery deferrals logged (`DEFERRED`) and startup
  notification permission prompt; Logs attention strip, day grouping and
  "Show older runs" pagination.
- Round 3 review fixes: absolute 8 GiB download cap, profile-account
  identity checked atomically on record merge and expiry, cancellation
  persistence includes completed transfers alongside expiry tombstones,
  unchanged passphrase retype preserves records, safer legacy profile
  migration, explicit reset-warning dismissal.
- Build: version 0.2.0 (versionCode 3), Gradle wrapper checksum,
  `lint { abortOnError, warningsAsErrors }`, `lintRelease` in CI, added
  `.editorconfig`, Dependabot and this changelog.

## [0.1.1] - 2026-12-25

### Added
- Nextcloud Base URL guidance and detailed connection-test diagnostics
  (auth failures, redirects, HTML login pages, HTTP status codes).
- Tolerates 403/redirect replies to MKCOL and probes existence with
  Depth 1.

### Fixed
- Fixed connection failures on Nextcloud installations where MKCOL on an
  existing collection returns 403 instead of 405.

## [0.1.0] - 2026-12-25

### Added
- Initial release: selective WebDAV folder sync for Nextcloud with
  multiple accounts, upload/download/two-way rules, extension filters,
  optional `.enc` encryption, delete-after-days cleanup, scheduled
  background sync (manual/1/4/6/12 h), network and battery gates,
  activity log, and adaptive phone/tablet UI.

[0.7.0]: https://github.com/npnpatidar/webdav-sync/releases/tag/v0.7.0
[0.6.0]: https://github.com/npnpatidar/webdav-sync/releases/tag/v0.6.0
[0.5.1]: https://github.com/npnpatidar/webdav-sync/releases/tag/v0.5.1
[0.5.0]: https://github.com/npnpatidar/webdav-sync/releases/tag/v0.5.0
[0.4.0]: https://github.com/npnpatidar/webdav-sync/releases/tag/v0.4.0
[0.3.1]: https://github.com/npnpatidar/webdav-sync/releases/tag/v0.3.1
[0.3.0]: https://github.com/npnpatidar/webdav-sync/releases/tag/v0.3.0
[0.2.0]: https://github.com/npnpatidar/webdav-sync/releases/tag/v0.2.0
[0.1.1]: https://github.com/npnpatidar/webdav-sync/releases/tag/v0.1.1
[0.1.0]: https://github.com/npnpatidar/webdav-sync/releases/tag/v0.1.0

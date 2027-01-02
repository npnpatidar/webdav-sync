# WebDAV Sync for Android

Selectively sync folders on a phone ↔ a private/self-hosted WebDAV server
(built for Nextcloud). Each folder rule has its own direction, file-type
filter, remote directory, expiry and encryption settings — the same local
folder can feed several rules, e.g. `*.jpg → /photos` and `*.pdf → /docs`.

**Current development:** **v0.8 Phases 8s + 8r merged locally at `46d03f1`** (branch `feature/v1-webdav-sync`, **7 commits ahead of `origin/main` `1e3fa00`**; no local `main`; docs pending commit/push/CI; **unreleased**, version remains `0.7.0`/10; `v0.8.0` release pending owner). Commits: Phase 8s DAV-07 L2 `d7fece3` feat + `4fb19eb` fix (merge `5c17762`); Phase 8r XFER-07 S3a `35602e9` feat + `d31602a`/`32ea1bc` fixes (merge `46d03f1`). **Combined live-rclone verification on merged `46d03f1` passed** (`/tmp/opencode/v08-phase2j-live.log`, `EXIT:0`, BUILD SUCCESSFUL): **2091 total = 2089 passed + 2 skipped, 0 failures/errors, 102 suites** (skipped = `LiveWebDavTest` precondition 4 pass +1 skip + `LiveSyncCollectionTest` 1 skip dedicated env absent); lint debug+release clean (6 hints), debug+androidTest APKs built; main XML total 350.68 s; delta vs base `1e3fa00` 2007/100 live (2005 pass +2 skip): **+84 tests/+2 suites** = DAV-07 L2 +15/+1 (new `DavLockCapabilityTest` 13 at 121.620 s, `ConfigArchiveTest` 47→48 at 51.989 s, `ServerSettingsUiHelpersTest` 15→16 at 0.182 s), XFER-07 S3a +69/+1 (new `TransferJournalEngineTest` 69 at 3.384 s). Worktrees: final L2 fix `4fb19eb` 101/2022 = 2016 passed + 6 skipped (`/tmp/opencode/v08-dav07-l2-fix.log`); final S3a `32ea1bc` 101/2076 = 2070 passed + 6 skipped (`/tmp/opencode/v08-xfer07-s3a-fix.log`). Reviews: DAV-07 L2 3 specialist reviews (spec/data-safety, implementation, tests/docs) no P0/P1 code, docs-accuracy P1 documented, P2s fixed `4fb19eb` (strict persisted booleans via non-null JsonElement sentinel distinguishing legacy missing vs explicit null, non-boolean rejection, nullable fields omitted on encode, coordination guard/serializer guarantee + forged normalization tests, recommendation ordering full coordination/anyLockingAdvertised, root-only bounded XML isolation preserving root namespace declarations for large/malformed Depth-1 siblings, one-time legacy PROPFIND body fallback on HTTP 400/405/501 without `<lockdiscovery/>` preserving quota/ETag/legacy results/strict lock fields unknown/static note, no retry auth/rate/5xx/redirect/network/cancel); delta no P0/P1 (minor P2 notes oversized isolated-root probe test/non-retry redirect+cancel explicit matrix/legacyFallbackCode only when probe ok). XFER-07 S3a 3 specialist reviews (data-safety/design, implementation, tests/docs) no P0; P1s fixed `d31602a` (outcome-write failure transitioning durable IN_FLIGHT→FAILED; start not pruning bounds so 9th ACTIVE header CAP_EXCEEDED stuck journal; trash refs not durable pre-MOVE/delete) plus local provider auto-rename collision suffix mismatch P1 fixed `32ea1bc`; P2s fixed `d31602a` (finish load failure trim; prior-run protection broadened incl VERIFIED_DONE; invalid backupRef; replace-upload localHash snapshot; bounded maps; post-side-effect outcome failure quota/hash bookkeeping; failed merge zero-error INTERRUPTED; disabled parity; tests/crash matrix) and `32ea1bc` (listing/under-lock revalidation/exact rename verify/failed restore original/ambiguous actual safe suffixed ref/copy fallback rename rejection/recorder clearBackupRef/remote pre-move ref clearing/ambiguous keep ref/KDoc/tests); final quick delta no P0/P1 (minor P2 notes sanitize supplied backupRef before clear, KDoc minor, remote transport keep-ref/copy-fallback rename/recorder clearBackupRef coverage gaps, DELETE_REMOTE transport failure FAILED not AMBIGUOUS but ref preserved). **Status: DAV-07 Research/L1+L2 capability layer** (advisory lock capability reporting/persistence/UI/probe fallback only; no engine lock acquisition/client LOCK-UNLOCK/rule opt-in toggle/lease persistence/active lock detail; engine coordination research/deferred owner go/no-go pending) and **XFER-07 Partial — Slices S1 + S2 + S3a** (opt-in default-disabled engine write-ahead journal recording for uploads/replace uploads/remote deletes/local deletes/expiry deletes; no replay/reconciliation/S2 completion merge yet; S3b/S4/S5/S6 remain). Key delivered semantics: `ServerCapabilities` tri-state `exclusiveWriteLockSupported`/`sharedWriteLockSupported`/`lockDiscoverySupported` Boolean? null unknown, derived fail-closed `lockCoordinationSupported = unlockSupported && lockDiscoverySupported == true && exclusiveWriteLockSupported == true`, custom serializer normalized/ignores forged/non-boolean rejection/legacy missing; existing lockSupported/unlockSupported unchanged; `PropfindParser` strict lock booleans via DavLock parsers; `DavLock.supportsSharedWriteLock`; probe requests `<lockdiscovery/>` strict 2xx valid incl zero active locks true, 404/absent/malformed false, null only root props unavailable, notes advisory-only/not used by sync engine, no tokens/hrefs persisted, non-mutating/bounded/no LOCK, rclone noncompliant 404/bare tokens → coordination false; ConfigArchive validation; UI sanitized “Locking (advisory)” section/recommendations/share, dialog dynamic; quota/checksum/sync-collection lines unchanged. XFER-07: `EngineDeps.journalStore: TransferJournalStore? = null` default disabled/productionDeps null, `EngineDeps.journalHooks` test-only; new `sync/TransferJournalRecorder.kt` per-rule start/gen negative fail-closed/invalidation/stale ACTIVE INTERRUPTED/ACTIVE run/prune reserved slot; beginIntent durable IN_FLIGHT/REMOTE_TRASH_INTENT fail-closed; stage transitions; VERIFIED_DONE before record merge; FAILED/AMBIGUOUS allowlisted error class incl clearBackupRef; integrity marker; finish trim only after clean successful record merge; paused/cancelled/error/safety-blocked/failed-commit/interrupted retain entries; journaled uploads/replace uploads/remote deletes/local deletes/expiry deletes with precomputed durable trash refs and local provider auto-rename fail-safe; records existing engine merge/committer/S5 path via onRecordMerge observation only; privacy allowlist/no URLs/credentials/secrets/bodies/approvals/redacted toString/archive+debug exclusion; tests 69. Limits: DAV-07 no engine locks/shared or collection locks/no live compliant lock server/advertised-vs-verified fail-safe/fallback leaves strict fields unknown; XFER-07 records/recovery-ready state only—no replay/reconciliation/S2 applyJournalCompletions merge yet (S3b), downloads/conflict-copy/restore/explicit resolveConflicts/temp-sidecar-spool cleanup/pendingCleanup header not journaled (S4/S5), journal disabled default/production wiring owner decision, no recovery of INTERRUPTED/AMBIGUOUS/REMOTE_TRASHED yet, pre-existing pending entries can block intents fail-closed until S3b, expiry N/A backupRef; owner decisions pending XFER-07 production enablement/storage/retention/TTL/recovery UX and DAV-07 engine go/no-go/noncompliant policy/UI visibility/templates. Next: commit/push docs/CI on `46d03f1`; next launch XFER-07 S3b recovery or ARCH-03 C parallel opt-in foundations; remaining XFER-07 S3b–S6, ARCH-03 C/D, XFER-08 COPY/MOVE engine, XFER-05a/b, ARCH-01/02/05/06, DAV-07 engine go/no-go, QA-01/02, UX-01/12/13, DAV-10 wiring, etc. Research docs `/tmp/opencode/arch03-xfer01-research.md` (344 lines), `/tmp/opencode/xfer07-research.md` (1381 lines), `/tmp/opencode/dav02-dav07-research.md` (557 lines); owner decisions pending on ARCH-03 defaults/UI/thermal/failure/Digest/archive/parallel scope/AUTH breaker/cut, DAV-02 S6 exposure/help/trust/templates/fallback notes, XFER-07 production enablement/storage/retention/recovery UX, and DAV-07 engine go/no-go/noncompliant policy/UI visibility/templates. **Historical Phase 8q:** ARCH-03 B2 merged locally at `56f09c5` (4 commits ahead of `origin/main` `0349a82`; 2007/100 live = 2005 pass +2 skip; 3 specialist reviews no P0, P1s/P2s fixed `8bdcf44`, delta P1s/P2s fixed `9315799`, final delta no P0/P1/P2; `REVIEW.md` §49). **Historical Phase 8p:** DAV-02 S6 merged locally at `22323f9` (3 commits ahead of `origin/main` `405ee98`; 1973/99 live = 1971 pass +2 skip; 3 specialist reviews no P0/P1 code, P2 copy fixes `3375875`, delta no P0/P1; `REVIEW.md` §48). **Historical Phase 8o:** DAV-02 Slice S5 engine opt-in flow merged locally at `0326321` (3 commits ahead of `origin/main` `629a130`; 1963/97 live; `REVIEW.md` §47). **Historical Phase 8m/8n:** v0.8 Phases 8m/8n merged locally at `bc69a81` (7 commits ahead of `origin/main` `06ea828`; **1927 tests/96 suites**, main live passed `1926+1 skip`; ARCH-03 Slice B1 Partial A+B1, XFER-07 Slice S2 Partial S1+S2; `REVIEW.md` §§45–46). **Historical Phase 8h:** v0.8 Phase 8h SYNC-02 remote content verification merged locally at `13e95a1` (4 commits ahead of `origin/main` `5606fbe`; **1707 tests/83 suites**, main live passed `1706+1 skip`; SYNC-02 Done-with-limits/Partial; `REVIEW.md` §40). **Historical Phase 8f/8g:** **v0.8 Phase 8f/8g (DAV-02 S2 sync listing snapshot/delta reconciliation + SYNC-01/ARCH-04 opt-in local hash cache and progressive hashing) merged locally at `1d00641`** (branch `feature/v1-webdav-sync`, 7 commits ahead of `origin/main` `09e2004`; docs pending commit/push/CI; **unreleased**, version remains `0.7.0`/10; `v0.8.0` release pending owner). **Live-rclone verification on merged `1d00641` passed** (`/tmp/opencode/v08-phase2c-live.log`, `EXIT:0`, BUILD SUCCESSFUL): **1671 total = 1670 passed + 1 rclone skip, 0 failures/errors, 82 suites**; lint debug+release clean (6 hints), debug+androidTest APKs built; +87 tests/+3 suites vs Phase 8e base `09e2004` 1584/79 (DAV-02 S2 +37/+1: new `SyncListingStateTest` 37 at 0.817 s; SYNC-01/ARCH-04 +50/+2: new `LocalHashCacheTest` 22 at 3.763 s, `HashCacheIntegrationTest` 27 at 11.71 s, changed `TransferProgressTest` 15→16 (+1) at 0.012 s; support `EngineTestSupport.kt`). Worktrees: DAV-02 S2 final `e383389` 80 suites/1621 total (1616+5), SYNC-01/ARCH-04 final `8217cc1` 81 suites/1634 total (1629+5). Reviews: DAV-02 S2 3 specialist reviews no P0/P1, P2s fixed `e383389`, delta no P0/P1 (P2 KDoc overclaim + 100k boundary test gap); SYNC-01/ARCH-04 3 specialist reviews no P0, two P1s + P2s fixed `69bb1f4`, delta P1 decoded-cache pre-trim seeding fixed `8217cc1`, final delta no P0/P1/P2 (`REVIEW.md` §§38–39). DAV-02 is Partial S1+S2 pure (default unused, no engine/state/UI/client wiring); SYNC-01/ARCH-04 is Done-with-limits/Partial with `localHashCacheEnabled` default off. **Historical Phase 8d/8e:** **v0.8 Phase 8d/8e (SYNC-03 authenticated/digest-protected resume sidecars + QA-03 DAV protocol conformance tests) merged locally at `6028808`** (branch `feature/v1-webdav-sync`, 7 commits ahead of `origin/main` `983898e`; docs pending commit/push/CI; **unreleased**, version remains `0.7.0`/10; `v0.8.0` release pending owner). **Live-rclone verification on `6028808` passed** (`/tmp/opencode/v08-phase2b-live.log`, `EXIT:0`): **1584 total = 1583 passed + 1 rclone skip, 0 failures/errors, 79 suites**; lint debug+release clean (6 hints), debug+androidTest APKs built; +59 tests/+4 suites vs Phase 8c base `983898e` 1525/75 (SYNC-03 +32/+1: new `ResumeSidecarTest` 11, `CrossRunResumeTest` 30→51; QA-03 +27/+3: new `SyncCollectionConformanceTest` 9, `DavLockConformanceTest` 5, `WebDavClientConformanceTest` 13; support `EngineTestSupport.kt`). Worktrees: SYNC-03 final `3f6843a` 1557/76 (1552+5), QA-03 `bd23f94` 1552/78 (1547+5). Reviews: SYNC-03 3 specialist reviews no P0/P1, P2s fixed `e4fae1c`, delta P1 fixed `3f6843a`, second delta no P0/P1; QA-03 1 read-only review no P0/P1, P2 comments fixed `bd23f94` (`REVIEW.md` §§36–37). SYNC-03 is Done-with-limits/Partial; QA-03 is Partial/Done-with-limits (tests-only). **Historical Phase 8c:** **v0.8 Phase 8c (DAV-02 S1 sync-collection primitives, DAV-07 L1 lock primitives, XFER-09 diagnostics + ARCH-08 local metrics/history) merged locally at `122dec4`** (branch
`feature/v1-webdav-sync`, 12 commits / 3 merges ahead of `origin/main` `f100017`; docs pending
commit/push/CI; **unreleased**, version remains `0.7.0`/10; `v0.8.0` release
pending owner). **Live-rclone verification on `122dec4` passed**
(`/tmp/opencode/v08-phase2-live.log`, `EXIT:0`): **1525 total = 1524 passed +
1 rclone skip, 0 failures/errors, 75 suites**; lint debug+release clean (6
hints), debug+androidTest APKs built; +123 tests/+5 suites vs Phase 8b base
`f100017` 1402/70 (new `SyncCollectionTest` 48, `DavLockTest` 19,
`TransferDiagnosticsTest` 8, `SyncMetricsTest` 30, `StoreObservabilityTest` 3;
changed `ConfigArchiveTest` 44→46, `DavConditionalTest` 5→6,
`DebugBundleExportTest` 10→11, `DiagnosticsBundleTest` 22→25,
`LogRedactionTest` 58→60, `SecurityUiTest` 13→14,
`WebDavTransportAndStatusTest` 22→25, `WebDavUrlAndCodecTest` 32→34).
Worktrees: DAV-02 S1 fix `0d83a02` 1450/71 (1445+5), DAV-07 L1 fix `9a3d701`
1422/71 (1417+5), metrics fix `43b59f2` 1457/73 (1452+5). Reviews: 3
specialist reviews each group no P0, P1s fixed, deltas no P0/P1
(`REVIEW.md` §§33–35). DAV-02 is Partial S1 protocol primitives only (default
unused, zero behavior change); DAV-07 is Research/L1 pure primitives only
(not wired); XFER-09/ARCH-08 local transfer diagnostics + bounded sync
metrics/history are Done-with-limits/Partial. Research
`/tmp/opencode/dav02-dav07-research.md` completed; owner decisions pending
(DAV-02 opt-in/fallback/removal confirmation/staleness/token persistence,
DAV-07 go-no-go/noncompliant policy/UI visibility/templates) with technical
recommendations recorded, none claimed decided. Historical Phase 8b at
`8ab3752`/docs `f100017` (1402/70; `REVIEW.md` §32); Phase 1 historical at
`c88a7b9`/`7781f62` (1347/68; `REVIEW.md` §§30–31).

**Current release: 0.7.0 (versionCode 10)** — **v0.7.0 released
2026-12-31 at `fb1a215`** (annotated tag `v0.7.0`; GitHub Release
published/verified non-draft/non-prerelease). Assets: `webdav-sync-v0.7.0.apk`
(2,565,681 B) + `SHA256SUMS`; published APK SHA-256
`ca9bdd1c62fcf0c7b77d8141cafcca11ac6ae933bd2e9d4183b5ccbb736f39bd`, V3 signer
DN `CN=WebDAV Sync, OU=Release, O=npnpatidar, L=India, ST=India, C=IN`, cert
SHA-256 `b56f9df1b3e937f40c8194752ef3f06732666c7a6bb9a43b85595a5ad3aa948d`;
release workflow `52925532793` success; main CI on `fb1a215` green
(`52923520195` build + live-webdav). Pre-v0.8 mainline HEAD was `81ccd57`
(post-release QA-07 release-check V3 parser hotfix, CI green `52927249026`),
then post-release docs `7017f67` on `origin/main`; tag `v0.7.0` remains at
`fb1a215`.
Prior `v0.6.0` was **released**
2026-12-29 at `f4ce09a` (tag `v0.6.0`; changelog `[0.6.0] - 2026-12-29`).
`v0.5.1` was released 2026-12-28 at `727cb39` (tag `v0.5.1`; PR #1
setup-gradle SHA bump merged as `f3502ad` with CI green; PR #3 Gradle wrapper
+ 10 deps deferred).

**v0.8 Phases 8m/8n — ARCH-03 Slice B1 thread-safe engine support primitives/wiring and XFER-07 Slice S2 journal generation invalidation + atomic record merge merged locally at `bc69a81` (unreleased; pending docs commit/push/CI; version remains `0.7.0`/10, v0.8.0 pending owner)**
on branch `feature/v1-webdav-sync` (7 commits ahead of `origin/main` `06ea828`; no local `main`).
Commits: ARCH-03 B1 `61b9c70` feat + `be482dc` fix (merge `7e02e47`); XFER-07 S2 `f4b28ca` feat + `d2e7b85`/`fdcaeed` fixes (merge `bc69a81`). **Combined live-rclone verification on merged `bc69a81` passed** (`/tmp/opencode/v08-phase2f-live.log`, `EXIT:0`, BUILD SUCCESSFUL): **1927 total = 1926 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 96 suites**; lint debug+release clean (6 pre-existing hints), debug+androidTest APKs built; main XML total 251.27 s. Worktrees: ARCH-03 B1 fix `be482dc` 94/1880 (1875+5, `/tmp/opencode/v08-arch03-b1-fix.log`), XFER-07 S2 final `fdcaeed` 92/1874 (1869+5, `/tmp/opencode/v08-xfer07-s2-fix.log`). +76 tests/+5 suites vs base `06ea828` 1851/91 live: ARCH-03 B1 +53/+4 (`QuotaBudgetTest` 7 at 0.567 s, `HashCacheSessionTest` 12 at 0.130 s, `RuleRecordCommitterTest` 15 at 0.067 s, `Arch03B1EquivalenceTest` 6 at 1.913 s; changed `TransferDiagnosticsTest` 8→10 at 0.033 s, `TransferProgressTest` 17→27 at 0.055 s, `QuotaAndChecksumTest` 33→34 at 2.120 s); XFER-07 S2 +23/+1 (`TransferJournalStoreIntegrationTest` 23 at 1.587 s).
Phases 8m/8n deliver: **ARCH-03 Slice B1** shared engine support primitives/wiring — new `sync/QuotaBudget.kt` reservation ownership/cross-budget no-op + base+open-reservation reconciliation without double credit/debit/single settlement/saturation/conservation, new `sync/RuleRecordCommitter.kt` per-queue independent commit/retention/return semantics/rejection/monotonic `nanoTime` clock/reentrancy+auto-flush docs, `HashCacheSession` extracted/guarded in `LocalHashCache.kt` per-path compute tokens cancelled by invalidate/retain/recordKnown/newer staged writes/stale compute never stages or persists/lock-free volatile disabled fast path, synchronized deterministic `TransferDiagnostics`, multi-active bounded 16 `TransferProgress` APIs preserving legacy bridging/primary oldest named job/no shadow duplicate/startFile commits active/pause retains active jobs+partial internally/hides snapshot/markResumed restores primary/paused speed excluded/monotonic/commit partial on cancel-done/capacity overflow rejects new distinct job without eviction or active reuse/no-op emission suppression, `SyncEngine` quota/hash/stats/trash mutex wiring + O(1) conflict snapshot list + per-run `localTrashMutexes` cleared finally + worker failure capture, expanded golden equivalence scenarios; workers stay 1/1/sequential, sequential behavior unchanged; limits B2 stage extraction + RuleRecordCommitter wiring remains/C/D v0.9/no settings/parallel/Models/UI changes/owner decisions pending. **XFER-07 Slice S2** `journal_generation` main DataStore preference outside AppState/ConfigState/ConfigArchive with atomic bumps on relevant config edits (import REPLACE/MERGE, rule delete/enabled/identity/scope/account/record removal-reset, `saveSyncedFiles` removal/reset only, profile delete/account URL-username-auth/clearRecordsForProfile/updateProfiles, normalized Basic↔Digest auth, orphan-rule profile addition; invalid/blank URL unchanged no bump/unrelated edits no bump), `SyncStore.currentJournalGeneration` default 0 + read-failure sentinel `CONFIG_GENERATION_UNAVAILABLE=-1`, `TransferJournal` generation helpers + `invalidateForGeneration` schema unchanged, new `sync/TransferJournalMerge.kt` (`JournalRuleBinding`/`JournalCompletion`/`completionsFromEntry`/`JournalMerge.apply`), atomic single-edit `Store.applyJournalCompletions` fresh enabled rule/profile/binding/generation required non-null/non-negative (`INVALID_REQUEST`/`STALE_GENERATION`), protect paths, corrupt rules/profiles/synced fill-only-if-absent backups in same edit/raw preserved/backup failure rollback, idempotent upsert/tombstone/removal/integrity/`localUri` safety, stale/identity/disabled reject, concurrent UI edits preserved, journal store untouched, completion safety guards (older no-op, equal upsert preserves protection/baseline, newer clean transfer clears flags, tombstones preserve integrity/advance timestamps, protected removals rejected, markers preserve tombstone equal+newer, nullable marker fields null vs explicit 0, engine marker insert parity), `ConfigArchive` schema unchanged/KDoc only, InMemory parity; limits no engine wiring/journal writes/recovery/UI/worker, S3–S6 remain, single-process/no cross-process lock, InMemory parity limits, Android device tests absent. Reviews: 3 specialist reviews per group no P0; P1s/P2s fixed (`be482dc`; `d2e7b85`/`fdcaeed`); deltas no P0/P1 (`REVIEW.md` §§45–46). Research `/tmp/opencode/arch03-xfer01-research.md` 344 lines, `/tmp/opencode/xfer07-research.md` 1381 lines, `/tmp/opencode/dav02-dav07-research.md` 557 lines; owner decisions pending.

**Historical v0.8 Phases 8i/8j/8k/8l — ARCH-03 Slice A primitives, XFER-07 Slice S1 journal model/store, DAV-02 Slice S3 listing state persistence and DAV-02 Slice S4 REPORT transport merged locally at `906074b` (unreleased; pending docs commit/push/CI; version remains `0.7.0`/10, v0.8.0 pending owner)**
on branch `feature/v1-webdav-sync` (14 commits ahead of `origin/main` `3e5eb7f`; no local `main`).
Commits: ARCH-03 A `d77d9ac` feat + `5f7becc` fix (merge `637cf96`); XFER-07 S1 `8636c97` feat + `26505bd`/`682b90c`/`4ea42f9` fixes (merge `5f46d49`); DAV-02 S3 `b43b7bd` feat + `0ce5d37` fix (merge `f920339`); DAV-02 S4 `4bcd74a` feat + `4427fee` fix (merge `906074b`). **Combined live-rclone verification on merged `906074b` passed** (`/tmp/opencode/v08-phase2e-live.log`, `EXIT:0`, BUILD SUCCESSFUL): **1851 total = 1850 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 91 suites**; lint debug+release clean (6 pre-existing hints), debug+androidTest APKs built; main XML total 246.33 s. Worktrees: ARCH-03 A fix `5f7becc` 86/1732 (1727+5, `/tmp/opencode/v08-arch03-a-fix.log`), XFER-07 S1 fix `4ea42f9` 84/1706 (1701+5, `/tmp/opencode/v08-xfer07-s1-fix.log`), DAV-02 S3 fix `0ce5d37` 84/1731 (1726+5, `/tmp/opencode/v08-dav02-s3-fix.log`), DAV-02 S4 fix `4427fee` 90/1827 (1822+5, `/tmp/opencode/v08-dav02-s4-fix.log`). +144 tests/+8 suites vs base `3e5eb7f` 1707/83: ARCH-03 A +61/+4 (`TransferJobGraphTest` 17 at 0.939 s, `PathLockRegistryTest` 8 at 0.196 s, `TransferConcurrencyTest` 6 at 0.002 s, `JobSchedulerTest` 30 at 1.874 s); XFER-07 S1 +35/+2 (`TransferJournalTest` 22 at 0.989 s, `TransferJournalStoreTest` 13 at 0.771 s); DAV-02 S3 +24/+1 (`SyncListingPersistenceTest` 21 at 8.479 s; changed `ConfigArchiveTest` 46→47 at 51.327 s, `DebugBundleExportTest` 11→12 at 1.120 s, `WebDavUrlAndCodecTest` 34→35 at 0.032 s); DAV-02 S4 +24/+1 (`SyncCollectionClientTest` 24 at 4.010 s).
Phases 8i–8l deliver: **ARCH-03 Slice A** partial primitives (job graph/safe commit boundaries/`COMMIT_COPY`/`PARTIAL_COMMIT`, path locks preserving URL path case, bounded fair admission/concurrency helpers, dependency-aware scheduler with isolated hooks/iterative scale; default unused/unwired/zero behavior change; Slice B1 worktree `v08-arch03-b1` in progress not merged; owner decisions pending concurrency default/UI/thermal/failure/Digest/archive/parallel scope/AUTH breaker/cut); **XFER-07 S1** partial journal model schema v1 strict codec + structural privacy validation + separate Preferences DataStore store with durable Committed/Rejected and protected-stage TTL/caps (no engine/Store/UI/ConfigArchive wiring; single-process assumption; Android backup exclusion inspected not device-tested; S2–S6 remaining); **DAV-02 S3** partial listing state persistence (canonical per-rule/total caps, Store identity-verified load/fresh-bound save/atomic record+listing commit/rollback/clear hooks, ConfigArchive exclusion/import clear, no engine wiring; S5–S6 remaining); **DAV-02 S4** partial REPORT transport (request shape/Depth 0/origin derivation/idempotent retry/cancellation/streamed bounded 207 parse ≤8 MiB/no double buffering/fallback classification/hard HTTP statuses/strict UTF-8 error bodies/redacted toString/wire-path cap; REPORT transport exists but engine/token commit/opt-in UI absent and probe does not issue REPORT; no live compliant REPORT server/rclone lacks REPORT; 404 S5 missing-root contract). Reviews: 3 specialist reviews per group no P0; ARCH-03 P1s fixed `5f7becc`; XFER-07 P1s fixed `26505bd`, deltas `682b90c`/`4ea42f9`; DAV-02 S3 P2s fixed `0ce5d37`; DAV-02 S4 P2s fixed `4427fee`; all deltas no P0/P1 (`REVIEW.md` §§41–44). Research `/tmp/opencode/arch03-xfer01-research.md` 344 lines, `/tmp/opencode/xfer07-research.md` 1381 lines, `/tmp/opencode/dav02-dav07-research.md` 557 lines; owner decisions pending.

**Historical v0.8 Phase 8f/8g — DAV-02 S2 sync listing snapshot/delta reconciliation + SYNC-01/ARCH-04 opt-in local hash cache and progressive hashing merged locally at `1d00641` (unreleased; pending docs commit/push/CI; version remains `0.7.0`/10, v0.8.0 pending owner)**
on branch `feature/v1-webdav-sync` (7 commits ahead of `origin/main` `09e2004`; no local `main`).
Commits since `09e2004`: DAV-02 S2 `21cef20` feat + `e383389` fix (merge `18036ef`); SYNC-01/ARCH-04 `b567dc8` feat + `69bb1f4` fix + `8217cc1` fix (merge `1d00641`, branch `feat/v08-hashcache` from `6028808`). **Main combined live-rclone verification on merged `1d00641` passed** (`/tmp/opencode/v08-phase2c-live.log`, `EXIT:0`, BUILD SUCCESSFUL): **1671 total = 1670 passed + 1 rclone skip, 0 failures/errors, 82 suites**; lint debug+release clean (6 hints), debug+androidTest APKs built; worktrees DAV-02 S2 final `e383389` 80/1621 (1616+5), SYNC-01/ARCH-04 final `8217cc1` 81/1634 (1629+5). +87 tests/+3 suites vs Phase 8e base `09e2004` 1584/79: DAV-02 S2 +37/+1 (`SyncListingStateTest` 37), SYNC-01/ARCH-04 +50/+2 (`LocalHashCacheTest` 22, `HashCacheIntegrationTest` 27) plus `TransferProgressTest` 15→16 (+1); support `EngineTestSupport.kt`. Reviews: DAV-02 S2 3 specialist reviews no P0/P1, P2s fixed `e383389`, delta no P0/P1 (P2 notes `responseFallbackReason` KDoc overclaims vs maxFiles/malformed-entry validation; 100k exact acceptance boundary test missing); SYNC-01/ARCH-04 3 specialist reviews no P0, two P1s (quadratic/repeated full-cache rewrite checkpointing; legacy hash migration ignored pause/cancel/progress cleanup) + P2s fixed `69bb1f4`, delta P1 Store decoded-cache seeded pre-trim fixed `8217cc1`, final delta no P0/P1/P2 (P2 notes archive schema v1 forward-compat, owner default/wording decision, no Compose/device tests; `REVIEW.md` §§38–39).
Phase 8f/8g delivers: **DAV-02 S2** pure deterministic canonical JSON v1 listing state/entry/identity/checksum/limits codec, full-listing baseline/reconcile/removal-confirmation, incremental apply with fail-closed fallback/token/replay/path/hierarchy/clock rules, opaque-token paging with bounded cycle detection, 24 h/50 reports/7 d token policy and 403/507 fallback classification, remote listing view, never persists/plans (Partial S1+S2; no engine/state/UI/client wiring; default unused; S3–S6 remaining); and **SYNC-01/ARCH-04** opt-in local hash cache keyed `(ruleId, relativePath)` with v2 scoped identity binding exact metadata reuse, bounded 20k/rule 50k total/8 MiB UTF-8 caps and oldest-first eviction, adaptive inline checkpoints, cancellation/pause-safe migration/BASELINE hashing, fresh destructive/post-download/restore guards, invalidation/pruning, Store atomic scope-validated updates + decoded cache seeded from persisted entries, ConfigArchive strict setting/excludes cache/import clears atomically, debug bundle unchanged, hashing progress in `TransferProgress`/TransferUi/notification/UI, settings help/toggle/entry count/Clear hash cache. Limits include default OFF owner decision, heuristic stale-hash risk, fixed caps/cadence, SCANNING phase reuse, no per-rule toggle, cache excluded from archive/debug/diagnostics/share, archive payload schema v1 older strict readers reject new archives because the new setting is always emitted, no Compose/device tests; DAV-02 S2 no wiring/no Android tests, S3 store atomic commit/exclusion/clear rules, S5 token-first baseline/guards/mapping/no remote delete synthesis, opaque tokens only equal replay detectable, schema v1 no legacy v0, responseFallbackReason does not simulate maxFiles/malformed-entry checks.

**Historical v0.8 Phase 8d/8e — SYNC-03 authenticated/digest-protected resume sidecars + QA-03 DAV protocol conformance tests merged locally at `6028808` (unreleased; pending docs commit/push/CI; version remains `0.7.0`/10, v0.8.0 pending owner)**
on branch `feature/v1-webdav-sync` (7 commits ahead of `origin/main` `983898e`; no local `main`).
Commits since `983898e`: QA-03 `f7701c3` feat + `bd23f94` test comment/citation cleanup (merge `b31ef1f`); SYNC-03 `33b83ae` feat + `e4fae1c` fix + `3f6843a` final digest fix (merge `6028808`). **Main combined live-rclone verification on `6028808` passed** (`/tmp/opencode/v08-phase2b-live.log`, `EXIT:0`): **1584 total = 1583 passed + 1 rclone skip, 0 failures/errors, 79 suites**; lint debug+release clean (6 hints), debug+androidTest APKs built; worktrees SYNC-03 final `3f6843a` 1557/76 (1552+5), QA-03 `bd23f94` 1552/78 (1547+5). +59 tests/+4 suites vs Phase 8c base `983898e` 1525/75: new `ResumeSidecarTest` 11, `SyncCollectionConformanceTest` 9, `DavLockConformanceTest` 5, `WebDavClientConformanceTest` 13; changed `CrossRunResumeTest` 30→51 (+21), support `EngineTestSupport.kt`. Reviews: SYNC-03 3 specialist reviews no P0/P1, P2s fixed `e4fae1c`, delta P1 final digest guard fixed `3f6843a`, second delta no P0/P1 (P2 notes sidecar no-base-URL hostname-only assertion, streaming SHA-256 on every fresh download bounded overhead, indirect zero-byte mtime test); QA-03 1 read-only review no P0/P1, P2 comments/citations fixed `bd23f94` (`REVIEW.md` §§36–37).
**Phase 8d/8e delivers (historical):** SYNC-03 authenticated v2 resume sidecars with full SHA-256 received wire prefix digest, 128-bit profile-bound resume binding, HMAC-SHA256 tag, bounded strict codec ≤2048 bytes rejecting legacy v1/tamper/truncation/reorder/duplicates/unknown, default fail-closed key provider + production `AndroidResumeKeyProvider` wrapped 32-byte per-install key via existing Keystore AES-GCM dedicated AAD, validation before Range append/splice, final temp re-verification whenever resumed, progress-gated refresh/7-day expiry, cancellation-during-verification cleanup, legacy/unauthenticated pairs discarded for full redownload, encrypted ciphertext digest, checksum/decrypt order unchanged; and QA-03 tests-only DAV conformance suites for RFC 6578 sync-collection/parser (§3.8–§3.13/§5.1 If), RFC 4918 L1 locks/examples/error/multistatus/hostile + rclone token rejection, conditional If/ETag/COPY/MOVE/207/status sanitization/encoding, quota Depth-0, checksum Want-Digest/Digest GET/PUT/HEAD/Range/PROPFIND malformed, capability probe fallback with no production bugs. Limits: SYNC-03 best-effort tamper-evidence (not device-backed HMAC), non-atomic sidecar rewrite torn-detected, resume fail-safe disable on key failure, no ConfigArchive/backup support, no Android provider instrumentation, process-local lock not cross-process, cache invalidation on process restart only, zero-byte `wa` mtime edge, weak ETag codec accepted/engine strong; QA-03 partial PUT/chunk container not implemented/covered, REPORT transport/token store/paging/engine fallback not implemented, L1 lock unwired, moderate overlap, strict fail-closed RFC literal example decisions.

**Historical v0.8 Phase 8c "Protocol depth & performance" — DAV-02 S1 sync-collection primitives, DAV-07 L1 lock primitives, XFER-09 transfer diagnostics + ARCH-08 local metrics/history merged locally at `122dec4` (unreleased; pending docs commit/push/CI; version remains `0.7.0`/10, v0.8.0 pending owner)**
on branch `feature/v1-webdav-sync` (12 commits / 3 merges ahead of `origin/main` `f100017`; no local `main`).
Commits since `f100017`: DAV-02 `d48e2ca` feat + `0d83a02` fix (merge `9095908`); DAV-07 `25f54bc` feat + `c6302be` fix + `9a3d701` fix (merge `910d62c`); metrics/diagnostics `25cde1e` feat + `42c7118` fix + `4294241` fix + `43b59f2` tests (merge `122dec4`). **Main combined live-rclone verification on `122dec4` passed** (`/tmp/opencode/v08-phase2-live.log`, `EXIT:0`): **1525 total = 1524 passed + 1 rclone skip, 0 failures/errors, 75 suites**; lint debug+release clean (6 hints), debug+androidTest APKs built; worktrees DAV-02 S1 fix `0d83a02` 1450/71 (1445+5), DAV-07 L1 fix `9a3d701` 1422/71 (1417+5), metrics fix final `43b59f2` 1457/73 (1452+5). +123 tests/+5 suites vs Phase 8b base `f100017` 1402/70: new `SyncCollectionTest` 48, `DavLockTest` 19, `TransferDiagnosticsTest` 8, `SyncMetricsTest` 30, `StoreObservabilityTest` 3; changed `ConfigArchiveTest` 44→46, `DavConditionalTest` 5→6, `DebugBundleExportTest` 10→11, `DiagnosticsBundleTest` 22→25, `LogRedactionTest` 58→60, `SecurityUiTest` 13→14, `WebDavTransportAndStatusTest` 22→25, `WebDavUrlAndCodecTest` 32→34. Reviews: 3 specialist reviews each group no P0; DAV-02 P1s fixed `0d83a02` delta no P0/P1 (P2 test gaps); DAV-07 P1 quadratic XML accumulation + P2s fixed `c6302be`, delta P1 href percent escapes/status line fixed `9a3d701`, quick delta no P0/P1 (P2 `%Z` test gap); XFER-09/ARCH-08 P1s fixed `42c7118`, delta two P1s remoteSize invariant fixed `4294241`, second delta no P0/P1 production, P2 test weaknesses fixed `43b59f2` (`REVIEW.md` §§33–35).
Phase 8c delivers DAV-02 S1 pure RFC 6578 request builder/strict bounded parser/changed+removed/403 traversal/507 truncation/hierarchy+initialSync validation/token+error helpers (Partial S1, default unused, `ctag` removed); DAV-07 L1 pure RFC 4918 lock create/refresh/UNLOCK builders, strict Depth/Timeout/Coded-URL/percent-escape token validation parity, bounded lockdiscovery/supportedlock/DAV:error + multistatus parsers, strict error/status mapping, redacted toString (Research/L1 primitives, not wired); XFER-09 structured local-only bounded transfer diagnostics + safe error mapping + retry/bytes/ambiguous tracking + redacted optional debug-bundle sections; ARCH-08 bounded local run history/metrics (50 runs), Home/Logs summaries via redacted paths, atomic persistence with corrupt backup, partial run counters, non-negative record remoteSize invariant, ConfigArchive exclusion, no telemetry. Limits: DAV-02 no REPORT transport/token store/engine wiring, parser cannot prove initial completeness, owner decisions pending; DAV-07 no L2/engine locking, rclone non-compliant, owner decisions pending; XFER-09/ARCH-08 failed bytes excluded, expiry sweeps/user conflict resolution not individual diagnostics, cancellation pre-rule may lack history, OkHttp internal retries uncounted, batch without history drops global eviction count, no archive retention/import, no Compose/device tests.

**Historical v0.8 Phase 8b — XFER-04 bandwidth limits merged locally at `8ab3752` (superseded by Phase 8c above; pending docs commit/push/CI; version remains `0.7.0`/10, v0.8.0 pending owner)**
on branch `feature/v1-webdav-sync` (3 ahead of `origin/main` `7781f62`; no local `main`).
Commits since `7781f62`: `5f65bbe` feature (`feat/v08-bandwidth`), `3fad070`
review fixes (`feat/v08-bandwidth-fix`), merge `8ab3752`. **Main combined
live-rclone verification on `8ab3752` passed** (`/tmp/opencode/v08-bandwidth-live.log`, `EXIT:0`): **1402
total = 1401 passed + 1 rclone skip, 0 failures/errors, 70 suites**; lint
debug+release clean (6 hints), debug+androidTest APKs built; worktree
`/tmp/opencode/wt/v08-bandwidth-fix` 1402/70 (1397 passed + 5 skipped); +55
tests/+2 suites vs Phase 1 1347/68: new `BandwidthTest` 33 (1.731 s),
`BandwidthUiTest` 5 (0.015 s); changed `ConfigArchiveTest` 43→44,
`RulesAndWorkerTest` 44→46, `WebDavClientTest` 74→86, `WebDavUrlAndCodecTest`
30→32. 3 specialist reviews (safety, implementation, tests/docs) no P0;
P1 production pause/cancel did not interrupt bandwidth waits + P2s fixed
`3fad070`; delta complete no P0/P1 all P1/P2 closed (P2 doc-only KDoc
`test-only` `cancelled` predicate note `sync/Bandwidth.kt:45` vs production
download hard-cancel `WebDavClient.kt:227`; `REVIEW.md` §32).
Phase 8b delivers per-profile/per-rule KiB/s upload+download limits (0
unlimited, 0..1_000_000, global + metered profiles, nullable rule overrides),
token-bucket pacing only PUT/GET-Range wire bytes, control bypass, cooperative
pause/cancel release + hard-cancel wiring (uploads never abort mid-PUT),
production runtime wiring, Settings/FolderForm/summaries UI; limits no
cross-rule concurrency/fresh limiters per run/upload finish-at-link-speed
residual/sampled-once network profile/corrupt fail-open/no separate bandwidth
schedule window/no Compose tests.

**Historical v0.8 Phase 1 — merged locally at `c88a7b9` (superseded by Phase 8b above; pending docs commit/push/CI; version remains `0.7.0`/10, v0.8.0 pending owner)**
on branch `feature/v1-webdav-sync` (4 ahead of `origin/main` `7017f67`; no local `main`).
Commits: `73097dc` ARCH-07/QA-04 tests/scripts (`feat/v08-perf-fuzz`), `1515a11`
DAV-08/09/13 feature (`feat/v08-dav`), `56aae78` DAV review fixes
(`feat/v08-dav-fix`), merge `c88a7b9`. **Main combined live-rclone verification
on `c88a7b9` passed** (`/tmp/opencode/v08-phase1-live.log`, `EXIT:0`): **1347
total = 1346 passed + 1 rclone skip, 0 failures/errors, 68 suites**; lint clean
(6 hints), debug+androidTest APKs built. +68 tests/+4 suites vs v0.7.0 baseline
1279/64: new `PerformanceHarnessTest` 9, `FuzzPropertyTest` 7,
`QuotaAndChecksumTest` 33, `ServerPresetsTest` 11; changed
`ConfigArchiveTest` 42→43, `PropfindParserTest` 19→20,
`ServerSettingsUiHelpersTest` 13→14, `WebDavClientTest` 72→74,
`WebDavUrlAndCodecTest` 27→30. Worktree equivalents: `/tmp/opencode/wt/v08-perf-fuzz`
1295/66 (1290 passed + 5 skipped), `/tmp/opencode/wt/v08-dav-fix` 1331/66
(1326 passed + 5 skipped). Reviews complete no P0/P1 (`REVIEW.md` §§30–31).
Phase 1 delivers:
- **Quota preflight (DAV-08 done-with-limits/partial)**: non-mutating Depth-0
  root quota-only PROPFIND via `WebDavClient.fetchQuota` with structured
  unsupported/malformed/HTTP/network results, cancellation and redirect
  diagnostics; `Quota.kt` formatting/IEC/used%/validation/overflow and
  `uploadWireBytes` matching WDS3/WDS4 padded encrypted sizes; engine
  preflights once per rule when uploads/replace/conflict copies are planned,
  blocks all planned uploads before MKCOL/transfer when remaining < planned
  wire bytes (downloads/deletes continue), protects records/paths, counts
  actual `quotaBlockedUploads`, decrements budget by actual remote size, fails
  open with note for unknown/unsupported/fetch error/unknown size (known
  lower-bound overflow blocks), late-conflict lazy budget/fail-open note;
  worker quota-only immediate FAILURE vs mixed bounded retry + privacy-safe
  remediation hint; UI quota IEC/% lines/cards/form/report/share labeled
  `reported at last connection test`. Limits: no Depth-1 fallback, no
  cross-rule cache, no periodic refresh (stale race), 206 Digest ignored, no
  corrupt-remote rollback.
- **Checksum verification (DAV-09 done-with-limits/partial)**: strict
  `getcontentmd5` + RFC 3230 `Digest` parsing/selection (SHA-512 > SHA-256 >
  MD5, constant-time compare, cached/reset `DigestSet` for replays);
  `Want-Digest: sha-256,md5` on GET/PUT/HEAD; PROPFIND checksum properties;
  client checksum-aware hooks preserving legacy APIs; engine verifies
  downloads from listing + Full GET response Digest over raw wire bytes before
  decrypt/promote (ciphertext for encrypted), mismatch discards temp/protects
  record/old local untouched/no record; persists
  `SyncedFileRecord.integrityMismatch=true` marker so next run never silently
  BASELINE-accepts corrupt remote (Planner conflicts both/remote-only,
  local-only re-upload when allowed/no local deletion; no conflict-copy/restore
  of corrupt remote; explicit KEEP_LOCAL/KEEP_REMOTE resolution; verified
  transfer clears marker); upload verifies PUT response over actual wire bytes
  incl encrypted/spooled/replayed digest-auth/417, ambiguous recovery HEAD
  checksum when present, mismatch fails safe/no record; 206 Digest ignored
  (range-only) while listing checksum still applies. Limits: no vendor
  Nextcloud/OC props, capability fields still unknown, legacy APIs unchanged,
  corrupt remote not auto-deleted, streaming verify cancellation limit, marker
  needs explicit resolution/transfer.
- **Server presets and fallbacks (DAV-13 partial/done-with-limits)**: presets
  `STANDARD`/`LEGACY_WEAK_ETAG`/`HTTP1_CONSERVATIVE`/`LEGACY_COMPAT`/
  `NO_DEPTH0_STAT` apply only explicit fields, exact changes/risk/resulting
  active limits/retained-risk notes, exact/custom mismatch detection, filtered
  recommendations never auto-applied; profile `allowWeakServerEtags=false` and
  `disableDepth0Stat=false` (StateCodec/ConfigArchive legacy defaults, corrupt
  non-boolean fails profile decode); engine effective weak = rule OR profile,
  `disableDepth0Stat` skips post-upload stat and fails closed pre-mutation
  stat replace/delete/conflict unless weak compat on; same-size remote edit
  risk window documented/tested; UI preset selector scrollable confirmation
  dialog showing exact changes/active limits/risk, apply recommended only when
  report suggests + confirming next applicable preset, active preset/limits on
  form/cards/report hints. Limits: no silent fallback, no rule rewriting, no
  Compose instrumentation tests.
- **Performance harness + fuzz tests (ARCH-07 / QA-04 done-with-limits/partial)**:
  `PerformanceHarnessTest` 9 deterministic benchmarks (10k/100k planner,
  encrypted conflict-heavy, 50k filters, 10k-entry XML, 16 MiB streaming hash,
  10k Unicode URLs/paths, 5k URL normalization, 10k StateCodec) with generous
  ~6 s thresholds/`PERF` markers (~3.1 s suite in main XML; report 2.525 s);
  executable `scripts/perf-harness.sh` (`--quick`, `--report`, `--root`,
  `--ambient-env`/`--no-project-env`, `--help`) extracts timings/report without
  secrets; `FuzzPropertyTest` 7 deterministic seeded tests (filter, Planner
  invariants, hostile XML caps, URL/path roundtrip/no-double-encoding,
  StateCodec corrupt JSON, pre-KDF ConfigArchive headers, LogRedaction secret
  leak, ~1.9 s). Limits: formatter-sensitive XML parsing, non-atomic report,
  no self-tests for some script flags, no PBKDF2 benchmark/fuzz, wall-clock
  fuzz assertion, reference oracle shares filter methods, remaining fuzz
  surfaces not covered.

**Historical v0.7 "Everyday power & server compatibility" — Phase 8 polish (certificate expiry warnings + capability report copy/share UI) was released in v0.7.0 (`fb1a215`, tag `v0.7.0`)**
at **`b6c80b1`** (feature `20d9ed6` `feat/v07-polish`, merge `b6c80b1` onto
Phase 7 docs `255d73f`).
**Worktree polish `/tmp/opencode/wt/v07-polish` XML: 1279 total = 1274 passed
+ 5 `LiveWebDavTest` skipped, 0 failures/errors, 64 suites**; **main combined
live-rclone verification on `b6c80b1` passed (`/tmp/opencode/v07-phase8-live.log`, `EXIT:0`)** (1279 total = 1278 passed + 1 rclone skip, 0 failures/errors, 64 suites). +7 tests/+1 suite vs Phase 7 1272/63: new
`CertExpiryUiTest` 6; changed `ServerSettingsUiHelpersTest` 12→13 (+1).
Lint debug+release clean (6 pre-existing hints); debug + androidTest APKs
built. Reviews: 2 specialist reviews complete with **no P0/P1** (`REVIEW.md`
§29). Phase 8 delivers:
- **Certificate expiry warnings (SEC-05 done-with-limits)**: pure
  `ui/CertExpiryUi.kt` parses X.509 expiry from PEM/DER/Base64/PKCS#12 via
  existing TLS helpers/fixtures with injected clock, configurable 30-day
  default threshold, statuses OK/EXPIRING_SOON(days)/EXPIRED/UNPARSEABLE/
  UNKNOWN, leaf selection for chains, earliest expiry for CA bundles,
  ceil-day/boundary/overflow guards; malformed/blank never throws; pinned
  SHA-256 fingerprint only → UNKNOWN (no warning). Server settings TLS section
  shows informational (non-blocking) warnings for custom CA bundles and
  client cert chains after off-main decrypt/validation; server cards show an
  async off-main custom CA warning (no client cert there); rotation remains
  manual via existing import/replace/remove. Limits: no push/automated
  rotation, EXPIRING_SOON uses error red styling P2, stale CA warning lingers
  briefly on same-profile CA change P2, direct huge-input size cap after
  trim/isBlank P2 (App paths bounded), no Compose instrumentation tests.
- **Capability report Copy/Share UI (UX-06 done-with-limits; DAV-01 Partial
  updated)**: `CapabilityReportDialog` Copy/Share buttons use sanitized
  `capabilityReportClipboardText`/`capabilityReportShareText` builders
  (allowlisted structured data, no URLs/credentials/server free text,
  Unicode/surrogate/caps), hidden when no report exists; clipboard and
  `ACTION_SEND` chooser with `runCatching` and `FLAG_ACTIVITY_NEW_TASK` only
  when no Activity; share-failure clipboard fallback + inline accessible
  `liveRegion` feedback/error color; FlowRow labels/descriptions. Limits: no
  Compose instrumentation tests, share-failure clipboard fallback marked
  error color P2; DAV-01 copy/share UI limitation removed (deep probe/partial
  PUT/digest remain; sync-collection advertised-only in the capability probe,
  DAV-02 S1–S6 delivered later including Phase 8p experimental toggle/help/
  capability wording; the probe still does not issue REPORT and capability is
  advertised-not-verified/no automatic REPORT probe).

**Historical Phase 7** (merged locally at `81f8535` on Phase 6 docs
`e83ac33`; 1272 total = 1267 passed + 5 skipped, 63 suites; main live-rclone
passed 1271 + 1 rclone skip, 63 suites) delivered:
- **AUTO-09 MediaStore camera backup (Done-with-limits)**: read-only camera
  roll source (`mediastore://images|videos|images-videos`) with
  **Camera backup (photos & videos)** upload-only template, read permissions
  (`READ_MEDIA_IMAGES`/`READ_MEDIA_VIDEO`/`READ_MEDIA_VISUAL_USER_SELECTED`
  + maxSdk32 `READ_EXTERNAL_STORAGE`, no write/manage storage), Android 14
  partial access fail-closed, exact MIME/collection/`IS_PENDING`/top-level
  dir validation, fail-safe `RecoverableSecurityException`/API<29 guidance,
  expiry per-item guards and skipped while other rules exist, and
  local-within-run hash dedupe (lexicographically smallest, unreadable unique,
  persisted hash reuse, skipped duplicate records inert/protected, per-rule
  toggle). Limits: no device/instrumented MediaStore tests, partial access
  unsupported, consent flow absent, API<29 writes unsupported, limited
  top-level dirs/50k cap/cross-rule overlap undetected/skipped duplicate
  rehash caveat.
- **QA-07 release checklist automation (Done-with-limits/Partial)**:
  read-only `scripts/release-check.sh` (version/tag, changelog, docs
  freshness, clean git, Gradle tests/lint/APKs, test XML, optional live
  rclone matrix, APK CN/SHA-256/`SHA256SUMS`, atomic report, never
  commit/push/tag/sign/publish), `scripts/release-check-test.sh` (172
  assertions at Phase 7; **220 assertions after the post-release V3 parser
  hotfix `81ccd57`**) and manual `Release Check` workflow uploading the report.
  The post-release hotfix accepts both legacy `Signer #N` and `Vx.y Signer:`
  `apksigner` output, dedupes mixed output, checks all signer CNs, ignores
  SHA-1/MD5 and supports `--expected-cn`/`RELEASE_CHECK_EXPECTED_CN`; real
  v0.7.0 APK parsing passes. Limits: stub self-tests, checksum filename alias,
  rollback five env vars + PATH, readiness diagnostics without rclone log,
  parser limits, ambient strictness, workflow skips live/APK signing
  (`REVIEW.md` §27).

**Historical Phase 6** delivered:
- **AUTO-04 automation runtime wiring (Done-with-limits)** and
  **SEC-08 Done-with-limits**: manifest signature permission
  `com.webdavsync.permission.TRIGGER_AUTOMATION` on an exported
  `AutomationReceiver` that only accepts sync rule/all/pause/cancel actions.
  Caller identity uses `sentFromUid` on Android 14+; pre-14 the sender
  package is unresolved and only manifest signature-permission evidence
  authorizes (`permission-verified`/`unknown` audit package), never
  Binder/`Process.myUid` fallback; spoofed same-app claims are denied.
  Untrusted callers are rejected before extras conversion with a generic
  result and no side effects. Strict request parsing plus worker input
  validation (blank rule filter = all enabled rules, strict bypass boolean,
  rejects missing/disabled rules); non-bypass automation enforces
  `RuleConditions` incl schedule/network/battery, explicit bypass skips
  condition gates only and never enabled state or SYNC-11/15 safety brakes.
  Pause/cancel are cooperative. Every attempt is audited
  ALLOWED/DENIED/TRIGGERED/NO_OP/NOT_FOUND/FAILED with `ruleId=null` via
  `Store.appendAutomationAudit` (shared 200-log cap, corrupt backup, safe
  failure, visible in Logs, ignored by rule health/schedule). Each accepted
  trigger gets an independent unique WorkManager item
  `webdav-sync-automation-<uuid>` (KEEP, `automation-sync` tag, 15s linear
  backoff); enqueue awaits `Operation.await()` off-main bounded 5s and audits
  TRIGGERED only after acceptance (failure FAILED; timeout-but-may-run
  caveat); no app-level queue cap, opportunistic `pruneWork`; busy automation
  runs RETRY indefinitely until success/OS/user cancel while real errors stay
  bounded/independent; source precedence RETRY > AUTOMATION > MANUAL >
  PERIODIC; transfer labels show Automation.
- **Deep links**: `MainActivity` `singleTop` + VIEW/BROWSABLE
  `webdavsync://settings|logs|transfer|rule/<id>|rule/<id>/sync`. Events and
  sync confirmations are saveable saved-state (restored sequence id,
  restored intents never replayed) and are processed only inside unlocked
  content behind the app lock. Sync links never auto-run: a confirmation
  dialog shows a bypass warning with distinct confirm; confirm enqueues and
  audits, cancel audits NO_OP, missing rule audits NOT_FOUND, invalid link
  shows a safe message. Dirty folder forms prompt discard before opening a
  rule (with rotation-race guard). Pending confirmation is saved-state only
  (process death/task clear loses it). Navigation, invalid links and plugin
  editor interactions are not audited.
- **Locale/Tasker/MacroDroid plugin runtime**: editor Activity handles
  `EDIT_SETTING`/`REQUEST_QUERY` (query fast-path returns immediate bounded
  blurb/description without UI), rule picker, fresh bypass confirmation
  (incoming bypass reset), validated flat `EXTRA_BUNDLE`/blurb/description,
  device-credential app-lock gate via Activity-scoped ViewModel (rotation
  keeps unlocked, process death re-authenticates, loading/insecure/cancel fail
  closed, no rule names before unlock) and accessibility semantics.
  `AutomationPluginFireReceiver` (`FIRE_SETTING`, exported) requires opt-in
  `automationPluginsEnabled=false` default (corrupt fails closed false) AND
  an approved canonical SHA-256 bundle hash stored by the editor in bounded
  SharedPreferences (max 50, dedupe/prune). Strict codec/extras/size-before-
  keySet/Parcel caps; unapproved/malformed/disabled denials are audited with
  a process-wide 60s cooldown (injectable clock). While enabled any installed
  app can replay an approved configured bundle (including confirmed bypass).
  Approvals clear when disabling opt-in and on import success; import forces
  plugins off with a warning. `OPEN_RULE` background launch is best-effort
  and audited. Settings adds an Automation card with toggle, status,
  warnings/help, dirty/FormPreservation/save.
- **Phase 6 reviews:** 3 specialist reviews found **P0** async receivers
  calling receiver-level `setResult` after `goAsync` (crash) plus P1s
  (plugin crafted bundle/bypass, API<34 identity fail-open, queue KEEP drops,
  plugin log spam, deep-link/editor issues, ConfigArchive opt-in import),
  fixed `c077603`; delta found P1 chain drop on failure + P2s fixed
  `74e8499`; final delta verification complete: **no P0/P1** (P2 notes: 5s
  enqueue timeout-but-runs audit caveat, import warning direct/merge nuance,
  best-effort approval clear outside transaction/shared prefs apply, no app
  queue cap/UUID names, pure-helper-only Android wiring tests;
  `REVIEW.md` §26). Limits: pre-Android14 sender package unresolved
  (manifest signature permission control); plugin opt-in weaker replay/
  bypass model; process-local rate limiter; deep-link saved-state only; no
  app queue cap; OPEN_RULE launch restrictions; no Android/Compose/
  WorkManager instrumentation tests.

**Historical Phase 5** was merged at `436c9e4` (docs `92c9d3a`; 1208
tests/61 suites; `REVIEW.md` §§24–25): SYNC-11/15 safety brakes, rule-root
protection, DAV-01 deep probe/share helpers and DAV-10 conditionals/COPY/429
backoff.
**Historical Phase 4b** was merged at `198d28e` (docs `ffc8d1e`; 1124 tests/56 suites; `REVIEW.md` §§22–23). **Historical Phase 4 backends** were merged at `5b1729a` (docs `ffc8d1e`;
1054 tests/52 suites; `REVIEW.md` §§20–21): SEC-02 encrypted configuration
archive export/import engine; XFER-02/03/ARCH-03 transfer progress/control
backend; AUTO-07 rich notifications/actions and SEC-04 notification content
privacy backend. **Historical Phase 3c (security UI/integration)** was merged
at `d629a1c` (docs `f74e841`; 947 tests/49 suites; `REVIEW.md` §19):
app-lock gate/settings, log privacy controls/display redaction, debug bundle
export. **Historical Phase 3** (`4f91d4c`, docs `e23e95e`; 892/46;
`REVIEW.md` §§16–18): flexible schedules, expanded conditions, background
reliability, pure security/privacy helpers, schedule/conditions UI.
Historical Phase 2 (`64d5a2e`; 709/37; §15) and Phase 1 (`95416d5`; 631/34;
§14). See [CHANGELOG.md](CHANGELOG.md) `[0.7.0] - 2026-12-31` for v0.7
phases 1–8 (Phase 8 historical/released in v0.7.0; Phases 7/6/5/4b/4/3c/3/2/1
historical), `[0.6.0] - 2026-12-29` for released v0.6.0, and `[0.5.1] -
2026-12-28` for prior history.

## Features

- **Sequential job-stage executor and record committer wiring (v0.8 Phase 8q, ARCH-03 Slice B2, partial A+B1+B2; workers hardcoded 1/1; no settings/parallel/UI/Models changes; no observable sequential behavior change)**: new `sync/RuleJobExecutor.kt` wraps existing `JobScheduler` with hardcoded 1 upload/1 download workers (`FailurePolicy.FAIL_FAST` only escaping stage/hook/cancel errors; per-action failures caught inside engine handlers continue) and drives the sequential engine phases through canonical `AtomicJobGroup`s built per planned path via `JobStages.forKind` preserving Planner order/duplicate paths; fail-closed PathKey account/root/local binding and extraPaths same binding/>15 rejection; pre-validates groups before scheduler/stages/hooks; stage-index-aware stop boundaries (ordinary pre-PREFLIGHT; conflicts `{0,5,7}` with deferred restore safe stop after COMMIT_COPY; expiry `{0,2}` with final shouldStop before `fs.delete`; COMMIT not stoppable); phases uploads `PREFLIGHT→UPLOAD→VERIFY_UPLOAD no-op→COMMIT`, downloads/replace `PREFLIGHT` guards + atomic `downloadFile` inside `DOWNLOAD`/`PROMOTE_LOCAL` + `COMMIT`, replace uploads `PREFLIGHT` verify/stop/`TRASH_REMOTE`/`UPLOAD→VERIFY_UPLOAD→COMMIT` non-stoppable after trash, deletes `PREFLIGHT` baseline/root/hash/`VERIFY_BASELINE`/`TRASH`/`COMMIT`, conflicts actual-outcome resolved/skip/fail/committed/deferred marking only (stopped-before-copy unresolved/log/protected), keep-both `COPY_LOCAL→UPLOAD→COMMIT_COPY` then deferred restore/`PROMOTE_LOCAL→COMMIT`, expiry fresh `PREFLIGHT`/`VERIFY_BASELINE`/`DELETE_LOCAL`+tombstone/halt skips remaining without hooks; escaping non-cancel stage/hook failures persist completed records/removals/tombstones `NonCancellable` before rethrow no S5 listing advance; cancellation partial merge `NonCancellable`; per-trash-dir remote MOVE serialization; per-phase ConcurrentHashMaps; thread-safe RuleRunList/Set/Map wrappers/read-only snapshots/`@Volatile` test hooks; canonical stage stubs documented. `RuleRecordCommitter` wired: `commitBatch(records, overrideCommit)` records-only forced merge callback including empty batches for prune/tombstone/baseline refresh (no hash flush); `flushHashOnly()` independent never retries failed records; one committer per rule run no auto-flush same persistence timing/write counts; non-S5 `Store.updateSyncedIfRule`, S5 single atomic `commitSyncListingAndSyncedIfRule`; rechecks/rejection unchanged; `HashCacheSession` via committer hash queue same mutex; null-committer fallback retained; planning-time `deps.store.updateSynced` stale-filter prune and explicit `resolveConflicts` direct Store writes unchanged; tests new `Arch03B2EquivalenceTest` 30, changed `RuleRecordCommitterTest` 15→19.
- **Incremental sync UI/help/capability wording (v0.8 Phase 8p, DAV-02 Slice S6; historical; experimental default off; owner decisions pending)**: new pure `ui/SyncCollectionUi.kt` (heading/toggle `Incremental sync (sync-collection, experimental)`, help 1598 chars, trust warning 548 chars, summary/review/inspector/chip/conditions helpers, initial/candidate/template values); FolderForm conditions-section toggle preserved across snapshot/dirty/save/rebind/reset, canonical save `updateSyncCollection=true`, legacy `preserveRuleSchedulingFields` keeps stored value; templates preserve choice/default off (`RuleTemplatesUi` comment only); rule-card chip only enabled, inspector row always present; capability report advertised line advertised-not-verified with aligned not-advertised/recommendation wording (quota/lock/checksum unchanged), share/copy sanitized static booleans only, probe/Test connection unchanged/no automatic REPORT/no capability verification; `LiveSyncCollectionTest` read-only smoke skipped by default with dedicated env vars `WEBDAV_TEST_SYNC_COLLECTION_URL`/`_USER`/`_PASSWORD` (skips only env absent/explicit unsupported, fails malformed/invalid token/parse/protocol/other fallback, no secrets logged, rclone skip preserved); `SyncCollectionConformanceTest` 10 updated stale comments + REPORT body/Depth/Content-Type/path/initial+removed/no DELETE MockWebServer checks; removed dead test-only helpers/stale KDoc. Limits: experimental per-rule toggle default off; fallback only unsupported protocols/token/response/404 cases, hard 401/non-token 403/429/5xx/network/I/O surface normally; unknown capability attempts REPORT/token while advertised false skips; clean fallback/removal confirmation rebuilds baseline with fresh token atomically while abnormal runs retain old state/token; tokens/paths not logged/shared/archived; no live compliant RFC 6578 server verified (rclone lacks REPORT; dedicated env absent skips; MockWebServer/raw OkHttp/fakes only); no Compose/device UI tests; capability advertised-not-verified/no automatic REPORT probe; owner decisions pending exposure/help/trust/templates/fallback notes; default off preserves behavior; delta P2 copy notes summary unqualified automatic fallback, 507-limit nuance, inspector row wording comments.
- **Historical opt-in sync-collection engine flow (v0.8 Phase 8o, DAV-02 Slice S5, partial S1–S5; default opt-in off; no visible toggle/help/capability wording then — S6 delivered in Phase 8p above)**: `FolderRule.useSyncCollection=false` appended per-rule default OFF (excluded from `RuleIdentity`; strict StateCodec corrupt false preserving fields; ConfigArchive strict raw boolean/old archives false/export-import includes; forms/presets/templates preserve stored value; Store `saveRules`/`updateRulesAndSynced` clear only that rule's listing state on any toggle while keeping records/tombstones). Token-first baseline: `RemoteApi.fetchSyncToken`/`WebDavClient.fetchSyncToken` Depth-0 PROPFIND for `DAV:sync-token` only with strict `SyncCollection.parseSyncTokenPropfind`/redacted `toString`, token fetched BEFORE authoritative recursive PROPFIND; full-listing raw entries (including reserved/hidden/encrypted) captured before filtering; baseline via S2 `baselineFromFullListing`/`finishFullReconcile` with fresh `SyncListingBinding.identityFor`/level/counters/timestamps and S3 atomic commit; unavailable/malformed/missing token falls back to full listing without persisting new state + sanitized note; initial auth 401/403 propagate; transient token-only IOException/non-auth HTTP on fallback proceeds with old state + note; REPORT 403 hard unless valid-sync-token; token PROPFIND 403 graceful `PROPERTY_UNSUPPORTED`; cancellation-aware token body read maps cancel/thread interrupt/predicate IOException→CancellationException (call cancel/thread interrupt abort in-flight; predicate-only cannot interrupt blocked socket mid-call). Incremental REPORT: skipped with note when capability explicitly false; unknown/true via S2 pager bounded/visited tokens (`initialSync=false`, `limit=null`, `origin=null` internally derived); recursive infinite/non-recursive 1; staleness 24 h/50 reports/7 d token age/clock rollback/level mismatch → full reconcile; 404 REPORT falls back missing-root creation flow; hard 401/403/429/5xx/IO propagate; fallback/malformed/propsUnavailable/unsupported traversal/truncation-page failure/projection failure → token-first authoritative full PROPFIND; clean fallback/removal confirmation rebuilds reconciled baseline with fresh token via `finishFullReconcile`/`confirmRemovalsWithFullListing` and commits atomically with records so next run resumes incremental; abnormal paused/cancelled/error/safety-blocked/commit-mismatch/token-unavailable retain old state/token; any REPORT 404 triggers token-first full confirmation; no remote delete synthesis/pending removals never persisted; NO_OP unchanged; projection parity mirrors full listing with `SafetyPathException`/IO fallback. Atomic commit `Store.commitSyncListingAndSyncedIfRule` single DataStore edit records transform + encoded listing state with fresh enabled rule/profile/identity/opt-in match only on clean runs; abnormal/commit-mismatch/concurrent edit-delete leave old state/token + records intact; conflict resolution remains full PROPFIND; privacy tokens/paths absent from logs/debug/share/archive and ConfigArchive excludes listing state. Limits: no visible opt-in toggle/help text/server capability wording yet (S6); no live compliant RFC 6578 server verified (rclone lacks REPORT; MockWebServer/fakes only); no Compose/device tests.
- **Historical thread-safe engine support primitives/wiring (v0.8 Phase 8m, ARCH-03 Slice B1, partial; superseded for Slice B2 by Phase 8q above; sequential behavior unchanged, no settings/parallel/Models/UI changes)**: new `sync/QuotaBudget.kt` binds open reservations to their owning budget, treats cross-budget settlement as a no-op, reconciles base + open reservations without double credit/debit, settles once, saturates safely and preserves conservation; `updateRemainingBytes` no longer double-counts/over-authorizes with open reservations. New `sync/RuleRecordCommitter.kt` gives per-queue independent commit/retention/return semantics, auto-flush per-queue docs, rejection handling, monotonic `nanoTime` clock and documented reentrancy, avoiding partial-commit retry duplication/flush-after-rejection/callback-under-mutex deadlock. `HashCacheSession` extracted/guarded in `sync/LocalHashCache.kt` cancels per-path compute tokens on invalidate/retain/recordKnown/newer staged writes so stale compute never stages or persists, with a lock-free volatile disabled fast path. `TransferDiagnostics` sequence is synchronized/deterministic. `TransferProgress` adds bounded multi-active APIs (16 max) while preserving legacy bridging: primary oldest named job without shadow duplicate, `startFile` commits active, pause retains active jobs/partial internally and hides snapshot, `markResumed` restores primary, paused speed excluded, monotonic aggregate, partial commit on cancel-done, capacity overflow rejects new distinct job (empty id documented) without evicting/reusing active commits, no-op emission suppression. `SyncEngine` wires quota/hash/stats/trash mutexes, uses a synchronized conflict snapshot list (O(1)), clears per-run `localTrashMutexes` in finally, captures worker failures, and adds explicit golden equivalence tests (logs/diagnostics/metrics/records/done snapshots; conflict/quota/expiry/deletion/encrypted scenarios). Workers remain 1/1/sequential with no observable sequential behavior change. Limits: B2 stage extraction + `RuleRecordCommitter` wiring remains; C/D v0.9; no settings/parallel/Models/UI changes; owner decisions pending concurrency default/UI/thermal/failure/Digest/archive/parallel scope/AUTH breaker/cut.
- **Journal generation invalidation and atomic record merge (v0.8 Phase 8n, XFER-07 Slice S2, partial; no engine wiring/journal writes/recovery/UI/worker)**: `journal_generation` main DataStore preference (outside `AppState`/`ConfigState`/`ConfigArchive`) increments atomically on successful config import REPLACE/MERGE, rule delete/enabled/identity/scope/account change/record removal-reset, `saveSyncedFiles` removal/reset only, profile delete/account URL-username-auth/`clearRecordsForProfile`/`updateProfiles`, normalized profile auth changes Basic↔Digest, and orphan-rule profile additions; invalid/blank URL changes and unrelated edits do not bump; `SyncStore.currentJournalGeneration` defaults 0 and returns sentinel `CONFIG_GENERATION_UNAVAILABLE=-1` on read failure; `TransferJournal` exposes generation helpers + `invalidateForGeneration` (schema unchanged). New `sync/TransferJournalMerge.kt` defines `JournalRuleBinding`/`JournalCompletion`/`completionsFromEntry`/`JournalMerge.apply`/`JournalCompletionResult`/`JournalMergeStatus`. `Store.applyJournalCompletions` atomically merges in one edit against fresh enabled rule/profile/binding/generation (required non-null binding + non-negative generation; `INVALID_REQUEST`/`STALE_GENERATION`), protects paths, writes corrupt rules/profiles/synced fill-only-if-absent backups in the same atomic edit (raw preserved, backup failure rolls back), applies idempotent upsert/tombstone/removal/integrity/`localUri` semantics, rejects stale/identity-changed/disabled states, preserves concurrent UI edits and leaves the journal store untouched. Completion safety guards: older completion no-op, equal upsert preserves protection/baseline, strictly newer clean transfer clears flags, tombstones preserve integrity and advance timestamps, older/equal protected removals rejected, markers preserve tombstone equal+newer, nullable marker numeric fields preserve unknown vs explicit 0, engine marker insert parity (`UPLOAD`, remote baseline `0`/null etag-hash, explicit zero sizes), update preserves remote baseline/unknown local fields. `ConfigArchive` schema unchanged (KDoc only); InMemory parity. Limits: S3–S6 remaining (engine intents, downloads/conflict stages/sidecar cleanup, maintenance/UI, parallel); single-process/no cross-process lock; InMemory parity limits; S3/S4 pass binding+generation+protected paths/trim after merge; no Android device tests.
- **Transfer job/queue/scheduler primitives (v0.8 Phase 8i, ARCH-03 Slice A, partial; default unused/unwired/zero behavior change)**: `sync/TransferJob.kt` models jobs/actions/stages with `StageSpec.stoppableBefore`/`commitBoundary`, canonical per-kind stages, `StageKind.COMMIT_COPY`, safe composite boundaries (replace-upload atomic trash→upload→verify→commit; replace-download verify temp then backup/promote; conflict-copy commit before restore), `GroupOutcome`/`GroupResult.committedStages`/`PARTIAL_COMMIT`, `JobPlanInput.syncMode` default TWO_WAY eligibility/integrity marker/keep-both, delete/expiry baseline `MISSING_BASELINE_RECORD`, `conflictCopyPaths`/`extraPathKeys`, per-kind stage validation used by `AtomicJobGroup`, `JobLifecycle` tracking, defensive copies. `sync/PathLockRegistry.kt` deterministic path locks and scheme/host/default-port account normalization preserving URL path case. `sync/TransferConcurrency.kt` shared bounded admission tokens, round-robin lane heads/dependency-aware fairness (no download starvation/deadlock), per-instance worker caps shared across concurrent `run()` calls. `sync/JobScheduler.kt` dependency validation/enforcement stable topological order/transitive `DEPENDENCY_FAILED`/`BLOCKED`/`FAIL_FAST`, iterative DFS/toposort (10k/5k scale, single self-dep error), isolated hook failures (`ScheduleResult.hookFailures`, no outcome change), `afterGroup` once/implicit groups, `SchedulerAdmissionTracker` stats fix. Limits: primitives only; Slice B1 thread-safe engine support primitives/wiring merged as Phase 8m above (sequential behavior unchanged); Slice B2 stage extraction + RuleRecordCommitter wiring and C/D remain; no settings/parallel/Models/UI changes; owner decisions pending (default concurrency keep 1/1 opt-in vs 2/2, global vs per-rule UI, thermal/battery policy, failure policy CONTINUE default, Digest/dispatcher clamp, archive schema, parallel scope uploads/downloads only vs deletes, AUTH breaker, v0.8 cut A+B vs C/D).
- **Crash-safe transfer journal model/store (v0.8 Phase 8j, XFER-07 Slice S1, partial; no wiring)**: new `sync/TransferJournal.kt` pure model/codec (schema v1 strict duplicate-key/depth/UTF-8/surrogate/control scanner, outcome/stage/direction/action/errorClass/heartbeat/cap consistency, deterministic full-field tie-breaks with protected-stage-first, unmodifiable `JournalState`, redacted `toString`/`Valid`, structural privacy validation paths via SafetyPaths/field allowlists/URI/SAF/credential/header/body/approval/nonce rejection including Base64-decoded Basic padded/unpadded bounded token/delimiters while allowing legitimate names). New `data/TransferJournalStore.kt` separate Preferences DataStore `noBackupFilesDir/transfer_journal.preferences_pb` singleton, corruption file+JSON backup, fail-closed atomic updates, `clearRule`/`clearAll`; `Committed`/`Rejected` marked only after durable edit success (post-transform failure `Failed`); protected stages (`IN_FLIGHT`, `REMOTE_TRASH_INTENT`, `REMOTE_TRASHED`, `LOCAL_BACKED_UP`, `PROMOTED`, `INTEGRITY_MARKER`, `AMBIGUOUS`, `NEEDS_ATTENTION`) excluded from TTL pruning; caps 256 entries/128 per rule/8 runs/256 KiB/field caps/default TTL 7 d (protected stages never evicted, fail-closed over cap); corruption backup copy failure preserves raw, `clearAll` removes backup, `clearRule` never backs up valid raw; no default fail-open `tryUpdate`. Limits: Slice S2 generation invalidation + atomic record merge merged as Phase 8n above; no engine/Store/UI/ConfigArchive wiring/journal writes/recovery/worker yet; single-process assumption/no cross-process lock; Android `Context`/`noBackupFilesDir`/backup exclusion inspected/documented not device-tested; follow-ups S3 engine upload/replace/delete/expiry intents, S4 downloads/conflict stages/sidecar cleanup, S5 best-effort clear/status/UI maintenance/notifications, S6 XFER-01 parallel; research `/tmp/opencode/xfer07-research.md` 1381 lines.
- **DAV-02 S3 sync listing state persistence (v0.8 Phase 8k, historical slice; S1–S6 delivered in Phases 8o/8p above, engine flow wired default off, experimental UI/help/capability wording delivered)**: new `sync/SyncListingStoreCodec.kt`; `AppState.syncListingStates: Map<String,String>` ruleId→S2 canonical JSON under DataStore key `sync_listing_states_json`; per-rule 8 MiB/total 16 MiB/1000 rules deterministic eviction; outer strict decode/corrupt drop+ok=false backup; Store fresh identity-verified `loadSyncListingState(s)`, fresh rule enabled/profile binding `saveSyncListingState`, atomic `commitSyncListingAndSyncedIfRule` single DataStore edit records+listing state with rollback/mismatch rejection, `clearSyncListingState`/`clearAllSyncListingStates`; clear hooks rule identity/scope/mode/filter/tree/passphrase/explicit record reset/profile delete/account username/URL change/profile record clear/config import REPLACE/MERGE failed intact/corrupt-oversize; disable preserves but rejects late writes; rename keeps; orphans omitted/pruned; corrupt key `"sync listing states"` backup mapping; ConfigArchive excludes state and import clears atomically (`ConfigArchiveUi` helper); no tokens/paths/secrets in logs/debug/share/archive. Limits: device-local state excluded from ConfigArchive/backups/share; path-case-preserving listing account binding documented while legacy `RuleOverlap.sameProfileAccount`/records unchanged; disable retains bounded state/rejects late writes, toggle-off clear S5/S6; no Android/device tests.
- **DAV-02 S4 REPORT sync-collection transport (v0.8 Phase 8l, historical slice; S1–S6 delivered in Phases 8o/8p above; probe does not issue REPORT, experimental toggle/help/capability wording delivered in S6)**: new `sync/SyncCollectionClient.kt` (`SyncCollectionFallbackReason`/`SyncCollectionReportResult`/`classifyHttpFallback`/`classifyParsedHttpFallback`); `RemoteApi.reportSyncCollection` default fail-closed `UNSUPPORTED_PROTOCOL`; `WebDavClient.reportSyncCollection` REPORT URL+trailing slash/Depth 0/Content-Type/exact body/no Want-Digest/Expect, path validation, origin derived same-origin default-port equivalence (explicit override caller-trusted/test-only; production must derive), REPORT in idempotent retry list (429/502/503/504/network + Retry-After/global backoff), REPORT-only cancellation predicate before retries/backoff slices/global-cooldown slices/body reads (call cancel/thread interrupt aborts in-flight; mid-connect limitation documented), 207 bounded ≤8 MiB/clamped parse streamed directly through cancellation-aware wrapper into `SyncCollection.parse(InputStream)` no double buffering, fallbacks TOKEN_EXPIRED/LIMIT_EXCEEDED/UNSUPPORTED_PROTOCOL matching S2, hard `HttpStatusException` for 401/non-token 403/404/429/other 5xx/redirects/non-207 2xx preserving status/Retry-After without leaks, strict UTF-8 single-parse 403/507 error bodies, redacted `Multistatus`/Fallback `toString`, encoded wire-path length cap. Limits: no engine/token commit/opt-in UI/probe automatic REPORT; no live compliant REPORT server (rclone lacks REPORT → MockWebServer/fakes/unit tests primary); 404 hard error is S5 missing-root contract; paging loop bounds/repeated-token/removal confirmation/staleness/atomic commit/safety rollback S5; S6 live skip/stale conformance/UI switch; explicit origin override caller-trusted/test-only; REPORT-only cancellation tiny non-REPORT delta.
- **Remote content verification (v0.8 Phase 8h, SYNC-02, done-with-limits/partial; opt-in global `verifyRemoteContent` default off)**: optional proof that remote bytes match local plaintext/ciphertext at BASELINE, after resumed assembly, after ambiguous PUT recovery and before destructive operations. `AppSettings.verifyRemoteContent=false` is a global strict boolean (no per-rule override, not `RuleIdentity`); corrupt/non-boolean persisted value fails closed false preserving other settings; Settings shows a card with help text, trust warning and summary row using FormPreservation dirty/save/reset/rebase (`ui/RemoteVerifyUi.kt`). Plain rules prefer a comparable listing server checksum (`RemoteEntry.checksum`/`getcontentmd5`/`checksum`, DAV-09; SHA-256 compared directly, MD5/SHA-512 by fresh local read, constant-time) and otherwise perform a bounded streaming full GET hashing wire/plaintext bytes; a response `Digest` arrives with GET and verifies streamed bytes rather than avoiding GET. Encrypted rules have a ciphertext server checksum, so verification does one streaming GET verifying listing/response wire `Digest`, streaming-decrypts to a plaintext SHA-256 hasher and compares local/recorded plaintext baseline with no plaintext temp. Local proof hashes are always read fresh (hash cache is not trusted); contradictory duplicate same-algorithm listing/response checksums fail closed mismatch, identical checksums dedupe. BASELINE match creates the baseline normally; mismatch becomes an unresolved protected conflict (no baseline record, both sides preserved, resolvable via existing conflict resolution; intentionally no keep-both conflict copy). Network/unsupported/unreadable/malformed verification fails closed with no record. Post-resume prefers server/DAV-09 checksum (no extra body GET), otherwise streams remote wire SHA-256 against assembled temp before decrypt/promotion; ambiguous PUT recovery preserves HEAD checksum path and its uploaded-digest fallback streams remote to compare uploaded wire SHA-256 before accepting recovery. Destructive guards verify recorded `localHash` before remote delete propagation, replace-upload, local delete propagation, replace-download overwrite and expiry local deletion; missing/legacy `localHash` fails closed blocks destructive operations when enabled; mismatch blocks/preserves/conflicts. Explicit conflict resolution, trash-retention sweeps and keep-both conflict-copy uploads beyond normal ambiguous recovery intentionally bypass verification. Verification GET is a single attempt (no engine retry/backoff loop), cancellation is cooperative per read, pause waits for the in-flight verification GET/hash/decrypt before the next safe boundary, and verification adds no file-progress advance or metrics/diagnostics byte pollution; verification GETs reuse configured client/bandwidth limiter. Destructive pause/cancel abandons progress cleanly via `TransferProgressTracker.abandonFile()` (clears active file/restores committed bytes/no false filesCompleted). Limits: global toggle only/no per-rule override; encrypted verification always needs streaming GET/decrypt; destructive verification requires recorded `localHash` (legacy records block destructive when enabled); baseline mismatches have no keep-both conflict copy; explicit conflict resolution/trash sweeps/conflict-copy normal uploads are not verified; verification GET has no engine retry loop; pause waits for current verification operation; extra network/IO cost is opt-in; no Compose/device tests; response `Digest` cannot avoid GET; archive schema v1 older strict readers reject new archives because the setting is always emitted (new readers decode old archives as false).
- **Opt-in local hash cache & progressive hashing (v0.8 Phase 8g, SYNC-01/ARCH-04, done-with-limits/partial; `localHashCacheEnabled` default off)**: pure `sync/LocalHashCache.kt` caches SHA-256 hashes keyed `(ruleId, relativePath)` with a v2 length-prefixed `scope` binding rule identity, profile account (canonical base URL+username), local tree or MediaStore source, remote path, mode, filters and encryption settings. Reuse requires exact scope/path/algorithm `sha256-v1`/size/mtime; unknown/odd metadata (`size<0`, `mtime<=0`) are never cached or reused; paths validate via `SafetyPaths.isSafeRelativePath`. Deterministic bounded normalization/dedupe: per-rule cap 20,000, total cap 50,000, UTF-8 byte cap 8 MiB (oldest-first eviction with deterministic tie-breaks; single-pass newest-first byte-budget encode). Hashes are staged with adaptive inline checkpoints (200→doubling→4,000 entries or 2 s monotonic; overflow-safe) inside the sync coroutine (no new background worker/thread), flushed on success/early stop/exception/cancellation via `runRule` finally `NonCancellable`; interrupted BASELINE/migration resumes without rehashing completed cached files. `AppSettings.localHashCacheEnabled=false` (strict bool, corrupt→false), `AppState.localHashCache`, `StateCodec` strict decode/encode (missing empty ok; corrupt/oversize/semantic-invalid empty ok=false with backup preserved), Store key `local_hash_cache_json` with atomic scope/rule/enabled/setting-validated updates/removals/saves/clears and a single-entry decoded cache seeded from the exact persisted entries (memory matches disk/cold restart; external edits invalidate; rejects late writes after rule delete/disable/scope change/settings disable); legacy v1-scope entries valid but never reused and purged per rule. Engine uses the cache only for non-destructive local hashing (verifyContents pre-hash, MediaStore dedupe, legacy hash migration, BASELINE snapshots, conflict local hash, upload/download/conflict-copy seeding); post-download/restore verification and destructive replace/delete/expiry guards read fresh. Invalidation/pruning covers edits, renames, deletions, delete propagation, expiry, downloads, replacements, conflict resolution local trash KEEP_REMOTE, rule disable/delete/identity change, profile account removal and config import; cache write failures are swallowed and never fail sync. Progress exposes hashing/hashFilesCompleted/hashFilesTotal via `TransferProgressTracker.startHashing/updateHashing/finishHashing` (throttled, reusing `SCANNING` phase), wired into TransferUi/ActiveTransferCard/notifications with phase gating/clamping and `hideNotificationContent` privacy; `SyncPresentation.hashingProgressLabel` clamps. Settings card toggle/status/entry count/Clear hash cache (clears cache only) with help text covering verifyContents/migration/BASELINE/upload+download seeding/MediaStore dedupe/conflict reuse/trust warning; FormPreservation/settings draft/dirty/save/reset; ConfigArchive includes the strict bool setting, excludes the cache and clears cache atomically on import (`Store.applyConfigImport` + pure `ConfigArchiveUi` helper); debug/diagnostics bundle unchanged/no secrets. Limits: opt-in default OFF (owner may change default/UI wording); entries retained while disabled until cleared/evicted/import/rule/profile changes; same-size+same-mtime stale-hash risk is inherent heuristic behaviour (strict verifyContents users keep off/clear; destructive/post-download/restore guards fresh); fixed caps/checkpoint cadence; hashing progress reuses `SCANNING` phase; no per-rule toggle; cache excluded from config/debug/diagnostics bundles/no archive; archive payload schema remains v1 so older strict readers reject new archives because `localHashCacheEnabled` is always emitted (new readers decode old archives); scope-validated update only; no cross-run background worker beyond inline checkpoints; no Compose/device instrumentation.
- **Historical DAV-02 S2 sync listing snapshot/delta reconciliation (v0.8 Phase 8f, Partial S1+S2 pure module; superseded by Phases 8k/8l above for S3/S4)**: new `sync/SyncListingState.kt` models `SyncListingState`, `SyncListingEntry` (raw remote-relative path, collection flag, size `-1` unknown, parsed/raw modified, ETag, checksum+malformed), `SyncListingIdentity` (ruleId/profileId/SHA-256 account-binding/origin/local-tree hashes/normalized remote root/identity fingerprint), `SyncListingChecksum`, `SyncListingLimits`; deterministic canonical JSON v1 `SyncListingCodec.encode/decode/decodeOrNull` with sorted/defaulted entries, unknown future fields tolerated, strict duplicate-key/depth/UTF-8/surrogate scanner, caps 8 MiB/100k entries/files/4096 path-href/2048 token/32 depth (dirs ≤32 segments, files ≤33), corrupt/missing/oversize/invalid structured failure never throws untrusted; `baselineFromFullListing`/`beginFullReconcile`/`finishFullReconcile`/`confirmRemovalsWithFullListing` (root self ignored, dirs/files validated, token required/validated, counters reset, identity+clock rollback checked); `applyIncremental` + context overload only applies `ok && complete`, fallback/error/truncated/missing-invalid token/propsUnavailable/initial REPORT fail closed, equal-token replay NO_OP unchanged vs TOKEN_NOT_ADVANCED, rejects path/traversal/control/duplicate/hierarchy/ancestor-file/dir→file-with-descendants, safe file↔dir transitions, clock rollback fails closed; any 404 returns `REMOVAL_CONFIRMATION_REQUIRED` (`commitAllowed=false`, no snapshot mutation/descendant expansion, only full-listing confirmation drops absent entries, no remote/local delete synthesis); paging `beginIncrementalPaging`/`SyncListingPager.addPage`/`applyIncrementalPages` accumulates truncated pages, finalizes token/state only on complete page, discards partial merge on failure/incomplete, visited-token bounded cycle detection `PAGING_NO_PROGRESS`, equal-token complete page NO_OP/TOKEN_NOT_ADVANCED, rejects duplicate/no-progress/base-token-loop/cross-page contradictions/caps; `SyncListingPolicy` 24 h/50 reports/7 d token age inclusive with injectable `nowMs`, clock rollback full reconcile, `evaluateIncremental`/`shouldUseIncremental`/`needsFullReconcile`/`httpFallbackReason` (403 valid-sync-token, 507 limit, 400/405/409/415/422/501 only; 401/non-token-403/429/other-5xx normal errors)/`responseFallbackReason`/`needsRemovalConfirmation`; `clearIfIdentityChanged`; `toRemoteListingView()` raw files/identity remotePaths/remoteDirs incl `""` root/malformedChecksumFiles files-only count; `commitAllowed/complete` only APPLIED/NO_OP; never persists/plans; performance 10k entries ~0.34 s. Limits/follow-ups: S3 store excluded from ConfigArchive/backups/share, clear on rule delete/profile account change/identity change/import/toggle-off, atomic state+token+records commit only after record merge/safety with identity recheck, pending removals result markers only not persisted (old state/token remains so removals replay); S5 token-first full PROPFIND baseline (capture token before authoritative complete listing), pass account binding/identity/expected guards (optional guards must be passed by adapter; `expectedRequestToken` compared to stored state token not sent token), href/requestPath cross-checks owned by S1/caller, apply filters/reserved-name/encryption mapping when constructing engine RemoteListing, notes from malformed checksum count, use policy/pager/HTTP classification without masking auth errors/full confirmation/safety before commit/never derive remote deletes from REPORT; opaque tokens cannot be ordered only equal replay detectable bounded by 24 h/50/7 d full reconciliation/clock rollback; schema v1 no legacy v0 (missing/corrupt/unknown version → full PROPFIND); unknown JSON fields tolerated; `responseFallbackReason` does not simulate maxFiles/malformed-entry path checks (callers must check merge result); no Android/device tests; P2 notes KDoc overclaim + 100k exact acceptance boundary test missing.
- **Authenticated resume sidecars (v0.8 Phase 8d, SYNC-03, done-with-limits/partial)**: cross-run download resume sidecars are now a deterministic bounded ASCII v2 format (`WDS-RESUME-SIDECAR`, ≤2048 bytes) containing expected wire size (≤8 GiB), exact received wire-byte count, base64url strong ETag (≤512 bytes), encryption flag, full SHA-256 of the received partial wire prefix, a 128-bit profile-bound resume binding (rule/profile/canonical base URL/username/auth scheme/local tree URI/relative+remote path; no plaintext names/credentials/paths), and an HMAC-SHA256 tag. Decode is strict (rejects legacy v1/unknown versions/truncation/control/non-ASCII/duplicate/reordered/unknown/malformed/bounds/key/tag issues, never throws) with constant-time comparison and a bounded streaming `DigestAccumulator` (64 KiB default, capped 256 KiB). The key provider is injectable and defaults to fail-closed; production `AndroidResumeKeyProvider` generates a 32-byte per-install SecureRandom secret wrapped with existing `KeystoreCrypto` AES-GCM under dedicated AAD `resume-sidecar-key:v1` in app-private prefs (process-wide locked/cached, commit-result/read-back checked, corrupt/unreadable regeneration, null on failure disables resume fail-safe); backups remain excluded. Before any Range append/splice the engine validates key presence, naming/stat, bounded read, codec/HMAC, metadata match, 128-bit binding, received/temp bounds, positive mtimes ≤7 days, and streaming prefix digest; invalid/tampered/forged/legacy/unauthenticated pairs discard temp+sidecar and full-redownload from byte 0 without touching existing target/record. Sidecars checkpoint after each response append and refresh on cancellation/retryable exhaustion only when new bytes arrived (no zero-progress retention drift); every download temp maintains a streaming wire digest, final temp digest re-verification runs whenever resumed, encrypted rules digest ciphertext wire bytes, checksum/decrypt ordering is unchanged, lazy `wa` open avoids zero-byte mtime drift, `resumeUsed` resets on full-200. Limits: local attacker with app-private access + app Keystore/process access can forge (best-effort tamper-evidence, no device-backed HMAC); non-atomic in-place sidecar rewrite (torn writes detected, not prevented); resume disabled fail-safe if key provider absent/Keystore failure; no sidecar/key support in ConfigArchive/backups; no Android/device instrumentation for the provider (pure JVM helpers + engine fail-closed tested); process-wide lock is process-local; cache not invalidated after runtime wipe/corruption until process restart; zero-byte `wa` mtime edge; sidecar codec accepts weak ETag while engine enforces strong.
- **DAV protocol conformance tests (v0.8 Phase 8e, QA-03, partial/done-with-limits, tests-only)**: new `SyncCollectionConformanceTest` (9), `DavLockConformanceTest` (5), `WebDavClientConformanceTest` (13) exercise MockWebServer/real-client RFC 6578 sync-collection bodies/parser (§3.8–§3.13 examples adapted for requested `resourcetype`; literal §3.8/§3.9 examples omit requested `resourcetype` → fail-closed `MISSING_RESOURCETYPE`; §5.1 `If`), RFC 4918 L1 lock builders/parsers/examples/error/multistatus/hostile inputs + rclone numeric token rejection, conditional `If`/ETag/COPY/MOVE/207/status sanitization/encoding, quota root Depth-0 non-mutating PROPFIND, Want-Digest/Digest checksum GET/PUT/HEAD/Range/PROPFIND + malformed inputs, and capability probe OPTIONS/PROPFIND fallback. No production bugs found. Limits: partial PUT/chunk container not implemented/not covered; REPORT transport/token store/paging/engine fallback not implemented (raw OkHttp + direct parser tests only); L1 lock unwired; existing suites remain primary for exhaustive caps/fuzz/engine flows; moderate overlap with existing coverage; strict fail-closed literal RFC decisions (weak ETag with spaces rejected per RFC 9110 `etagc`; empty `lock-token-submitted` rejected per §16 `(href+)`; sync-token `#` rejected; rclone numeric tokens rejected; `Second-0` rejected stricter than ABNF).
- **Local sync metrics/history & transfer diagnostics (v0.8 Phase 8c, ARCH-08/XFER-09, done-with-limits/partial)**: local-only bounded `SyncRunMetric` history (50 runs; outcomes, durations, files/bytes plaintext vs wire bytes, retries, conflicts, errors, quota/safety, deferred reason) and `TransferDiagnosticEntry` per-transfer diagnostics (50/run, 100 global, stable error classes/status mapping, safe labels, retries/ambiguous recovery/checksum/resume, logical relative paths only, no raw exception prose/URLs/credentials/server bodies). Home shows a metrics summary and recent 3 runs; Logs shows a summary, recent 5 runs and recent 5 diagnostics in the scrollable list using redacted display text (`UNKNOWN` labels for corrupt persisted values; repeated identical DEFERRED rows coalesced). Stored via StateCodec/Store with corrupt backup and normalization caps (path 512/ruleId 128/enum 64, control stripping, surrogate-safe truncation); partial run counters survive cancellation/mid-run exceptions; `DownloadedFile.wireBytes` stays separate from non-negative record `remoteSize`; ConfigArchive excludes observability like logs; debug bundle optionally includes redacted diagnostics/history/summary under the staged 128 KiB cap while empty/legacy bundles keep their exact shape; no telemetry/network/permissions. Limits: failed-attempt bytes excluded, expiry sweeps/user conflict resolution not individual diagnostics, cancellation before/outside rule may lack a history entry, OkHttp internal transparent retries uncounted, batch without history drops global eviction count, repeated deferrals with changed reason/real run append, no archive retention/import, logs remain capped 200, no Compose/device tests.
- **RFC 6578 sync-collection protocol primitives (v0.8 Phase 8c, DAV-02 Partial S1)**: new `sync/SyncCollection.kt` pure `REPORT sync-collection` request builder (element order, DAV namespace, escaped opaque token, empty initial token, `1|infinite`, optional `nresults` 1..100000, existing listing property set) and strict bounded namespace-aware parser for changed entries, top-level 404 removed members (report-only, no remote delete synthesis), 403 child traversal fallback errors, request-URI 507 truncation, duplicate/contradictory hierarchy rejection, `initialSync` removal rejection, same-origin absolute href/descendant validation, token validation/equality and status-gated HTTP error helpers; `ctag` removed (non-standard). **Default unused with zero behavior change**; limits: no `WebDavClient`/`RemoteApi` REPORT transport/retry/MockWebServer matrix (S4), no token/snapshot store/merge/reconciliation (S2/S3), no engine opt-in/fallback/safety wiring (S5), removed collections reported only, no sync-token logging/redaction, fail-closed strict response shapes, parser cannot prove initial-report completeness; owner decisions pending.
- **RFC 4918 WebDAV lock protocol primitives (v0.8 Phase 8c, DAV-07 Research L1)**: new `sync/DavLock.kt` pure LOCK create/refresh + UNLOCK request builders, strict XML escaping, explicit required Depth validation (infinity explicit-only; future engine must never lock unmapped/root and only use file Depth 0 exclusive), validated Timeout bounds, body-less refresh, strict `Lock-Token` Coded-URL and token percent-escape validation parity with `DavConditional`, bounded `lockdiscovery`/`supportedlock`/`DAV:error` + PROPFIND multistatus parsers, strict error/status mapping and redacted `toString`. **Not wired; no behavior/capability/UI/storage change**; limits: L2 capability/state persistence and L3+ client/engine lock coordination deferred/research, live rclone LOCK non-compliant strict rejection, locks advisory only (RFC 4918 §7.2), engine recommendations keep `If-Match`, abort on 423/412/409/auth/noncompliance/lost lock, UNLOCK finally, no auto-retry LOCK; owner decisions pending.
- **Per-profile and per-rule bandwidth limits (v0.8 Phase 8b, XFER-04, done-with-limits/partial)**: optional upload/download caps in KiB/s (1024 B/s; `0` = unlimited, valid `0..1_000_000`) for global and metered (mobile) profiles in Settings, with nullable per-rule overrides (blank = inherit global, explicit `0` = unlimited) in FolderForm plus effective summaries/review/conditions chip/inspector. Pure `Bandwidth.resolve` resolves global vs rule and unmetered vs metered network (unknown/missing/disconnected conservatively treated as metered; profile sampled once per run, so mid-run Wi-Fi→mobile handoff keeps sampled limits until next run). A token-bucket limiter paces only PUT request bodies and GET/Range response bodies on wire bytes (including encrypted ciphertext) with aggregate per-client/per-rule upload+download limiters shared across streams/transfers; control requests/headers/probes/stat/quota/picker test/MKCOL/DELETE/COPY/MOVE/PROPFIND are never throttled; composes with progress/checksum/quota/safety. Pause/cancel cooperatively releases pacing (uploads never abort mid-PUT: the current PUT finishes intact at link speed and the engine stops at the next safe file boundary; downloads finish quickly with clean temp/resume state), and worker cancellation hard-aborts waits with existing cleanup. Limits: no cross-rule concurrency (rules sequential, fresh limiters per rule run), in-flight file finishes remaining bytes at link speed on pause/cancel, sampled-once network profile, corrupt persisted values fail open to unlimited/inherit, no separate bandwidth schedule/window (existing schedules/conditions gate runs), no Compose/device tests.
- **Quota preflight and storage display (v0.8 Phase 1, DAV-08, done-with-limits/partial)**: tests/queries server quota via a read-only Depth-0 root PROPFIND and shows IEC/% quota lines on server cards/form/capability report/share (`reported at last connection test`). Sync preflights once per rule before planned uploads/replace/conflict-copy uploads when quota is supported, blocks uploads before MKCOL/transfer if remaining space is below planned wire bytes (using exact WDS3/WDS4 padded encrypted sizes), while downloads/deletes still run. Unknown/unsupported/fetch error/unknown size fail open with a note; known lower-bound overflow blocks. Limits: no Depth-1 fallback, no cross-rule cache, no periodic refresh, 206 Digest ignored, no corrupt-remote rollback.
- **Server checksum verification (v0.8 Phase 1, DAV-09, done-with-limits/partial)**: requests and parses `getcontentmd5`, RFC 3230 `Digest`, and generic `checksum` properties; sends `Want-Digest: sha-256,md5` on GET/PUT/HEAD. Verifies download listing + GET response Digest over raw wire bytes before decrypt/promote (ciphertext for encrypted) and upload PUT response checksum over actual wire bytes (incl. encrypted/spooled/replayed digest-auth/417 and HEAD recovery). A mismatch fails safe, cleans temp/protects records, and persists an `integrityMismatch` marker so the next run never silently accepts/baselines corrupt remote data; explicit KEEP_LOCAL/KEEP_REMOTE resolution or a verified transfer clears it. Limits: no vendor Nextcloud/OC properties, capability fields stay unknown, legacy APIs unchanged, corrupt remote not auto-deleted, 206 partial response Digest ignored (range-only), streaming verify cancellation limit.
- **Server compatibility presets & fallbacks (v0.8 Phase 1, DAV-13, partial/done-with-limits)**: presets `STANDARD`, `LEGACY_WEAK_ETAG`, `HTTP1_CONSERVATIVE`, `LEGACY_COMPAT`, `NO_DEPTH0_STAT` apply only explicit profile fields, show exact changes/risk/active limits/retained risks, detect custom/mismatched profiles, and are never auto-applied. Profile `allowWeakServerEtags` and `disableDepth0Stat` default false with strict state/config decoding; engine effective weak compat is rule OR profile, and stat-disabled paths fail closed unless weak compat is on (same-size remote edit risk window before next listing documented/tested). Limits: no silent fallback, no rule rewriting, no Compose instrumentation tests.
- **Performance harness & fuzz/property tests (v0.8 Phase 1, ARCH-07/QA-04, done-with-limits/partial)**: 9 deterministic JVM benchmarks with generous ~6 s thresholds/`PERF` markers and executable `scripts/perf-harness.sh` (`--quick`, `--report`, `--root`, `--ambient-env`, `--help`); 7 seeded fuzz/property tests for filters, Planner invariants, hostile XML caps, URL/path roundtrip, StateCodec corrupt JSON, pre-KDF ConfigArchive headers, and log redaction. Limits: formatter-sensitive XML parsing, non-atomic report, no self-tests for some script flags, no PBKDF2 benchmark/fuzz, wall-clock fuzz assertion, shared filter reference oracle, remaining fuzz surfaces.
- **Certificate expiry warnings & capability report copy/share (v0.7.0 released, Phase 8)**: Server settings TLS section shows informational expiry warnings for custom CA bundles and client certificate chains (parsed off-main from PEM/DER/Base64/PKCS#12 via existing TLS helpers with injected clock, 30-day default threshold, statuses OK/EXPIRING_SOON/EXPIRED/UNPARSEABLE/UNKNOWN, leaf selection for chains, earliest expiry for CA bundles, malformed/blank never throws; pinned SHA-256 fingerprint only is UNKNOWN/no warning); server cards also show an async off-main custom CA expiry warning. Warnings never block saving and rotation stays manual via existing import/replace/remove; informational only (no push/automated rotation). The capability report dialog has **Copy** and **Share** actions using the sanitized allowlisted report builders (no URLs/credentials/server free text, Unicode/surrogate/caps), hidden when no report exists, with clipboard/`ACTION_SEND` chooser `runCatching`, share-failure clipboard fallback, accessible `liveRegion` feedback and FlowRow layout. Limits: EXPIRING_SOON red error styling, stale CA warning brief linger on same-profile CA change, direct huge-input `CertExpiryUi` cap after trim/isBlank, share-failure fallback error color, no Compose instrumentation tests.
- **Multiple WebDAV accounts** — add as many server profiles as you need
  (home NAS, office Nextcloud, …). Every folder rule chooses its own
  account, and one sync run covers enabled rules across *all* accounts.
- **Per-folder conditions and flexible schedules (v0.7 Phase 3)**: each
  folder can use the app-wide schedule/conditions or override them. Legacy
  1/4/6/12/24 h or manual selection is preserved; advanced `ScheduleSpec`
  adds interval 15..10080 min, ISO weekdays (1..7, empty=all), multiple
  same-day half-open local HH:mm windows, 5-field numeric cron (lists/ranges/
  steps, DOW 0/7 Sunday, Vixie star-flag DOM+DOW), exact 400-year weekday/cron
  contradiction checks, combined cron+interval, skip-if-recent 1..10080,
  priority -10..10, DST spring/fall handling, catch-up once without
  duplicate same-minute runs, and validation/next-3 preview (off-main cached
  cron parse/description, 60 s preview bucket; no visual picker/drag-drop/
  overlap-diff preview, same-day windows only, preview approximate/Doze, no
  exact alarms). Conditions add Ethernet/USB/VPN allow flags, power-save and
  thermal (API 29+ MODERATE) pause, minimum nominal downstream speed
  (unknown/0 never defers), `WIFI_ONLY` unmetered+transport vs `ANY_NETWORK`
  metered allowed honoring flags, SSID allow-list, roaming, charging and
  battery %, with transient-only deferral statuses and documented
  `describeStatus` precedence. Manual Sync now bypasses them. Folder cards
  clearly label **Local Folder**, **Remote Folder** and **Sync Conditions**.
- **Background reliability & schedule diagnostics (v0.7 Phase 3 partial)**:
  `ScheduleRescheduleReceiver` reschedules periodic work after boot, package
  update, time or timezone change and enqueues a unique one-time catch-up
  (KEEP, same constraints, 30-min linear backoff); stale catch-up is
  cancelled by `schedule()`, corrupt state skips safely without cancelling
  existing work, and valid manual-only cancels. Rule toggle/delete/save
  reschedule. A battery-optimization status card (API-guarded, existing
  system settings intent, no new permission) and Doze guidance explain
  best-effort background limits; schedule-only “Why didn't it run?” explains
  blocked/invalid/deferred states while hiding healthy eligible/not-due
  states. Limits: no exact alarms/watchdog, onboarding is limited to the
  battery card.
- **App lock (v0.7 Phase 3c, done-with-limits)**: enable in Settings
  “App lock” with timeout Immediate/15s/30s/1m/2m/5m and optional lock on
  screen off. Uses Android's system device-credential prompt (PIN, pattern,
  password or biometric per device; no in-app PIN stored). A root gate keeps
  every screen/dialog/snackbar uncomposed while locked, locks on launch,
  resume after timeout, configured screen-off, clock rollback, invalid
  enabled config and loss of device screen lock (never auto-unlocks).
  Enabling while unlocked locks immediately after saving; disabling clears
  state/attempts. Cancel/failure stays locked. Insecure devices/invalid
  config show guidance plus a security-settings shortcut and cannot bypass.
  `FLAG_SECURE` is already enabled globally. Limits: device credential only
  (no in-app PIN), no androidx.biometric prompt library, no lockout/audit,
  no notification/widget gating, no Compose/device instrumentation tests.
- **Log privacy controls & redacted display (v0.7 Phase 3c,
  done-with-limits; Phase 4/4b add notification content privacy)**: Settings
  “Privacy & diagnostics” chooses redaction level None (secrets only), Paths or
  Strict; secrets are always removed. Redaction covers Logs list/filter/
  attention/detail/conflict review, Home recent/folder rows, Folders inspector
  overview/activity and the completion snackbar; log search matches redacted
  display text while conflict resolution still uses raw paths internally.
  State-derived dictionaries include rule/profile names, folder labels/URIs/
  remote paths, synced paths, conflict paths, usernames, hosts, SSIDs and
  encrypted Keystore blobs (never decrypted), with cached/prepared matchers
  built off-main. PATHS/STRICT add a bounded generic heuristic for absolute/
  relative/Windows/UNC paths, spaced/delimited path spans, URL/file-URI tails,
  `@`/`=` path tokens, `content://`/`file://` URIs, common-extension filenames
  and Unicode. Phase 4/4b add the **Hide notification content** switch in
  Settings (wired, persists/dirty/reset/FormPreservation): default off; when
  on, notifications hide rule names/paths/error text while keeping counts/
  status; corrupt field/whole-settings fallback fails closed to hidden with
  `ok=false` while missing/legacy defaults off. Limits: anchored path/URL
  tails up to 4 continuation tokens/2048 URL chars, generic path 512 chars,
  standalone filename max 2 continuations/3 words with case guards; input
  256 KiB/output 64 KiB; pseudonyms are 12-hex unkeyed SHA-256
  (offline-dictionary risk); conservative over-redaction of path-like prose;
  PATHS may hide rule/profile names/segments and extensionless arbitrary names
  only when known from state; sync metrics/structured transfer events are not
  implemented.
- **Sanitized debug bundle export (v0.7 Phase 3c, UX-05 partial)**: Settings
  “Privacy & diagnostics” exports a deterministic JSON debug bundle through
  Android's create-document picker (`.json` safe filename). Includes app/
  device metadata, counts, safe settings summary (no secrets/certs/SSIDs/
  URLs/passphrases), newest 200 logs, bounded conflicts and truncation
  indicators, 128 KiB UTF-8 byte cap, export redaction forced to at least
  Paths. Export state survives rotation/lock-gate disposal/unlock in an
  Activity-scoped ViewModel holding only a bounded in-memory payload; write
  runs on IO, pending payload is cleaned up on success/cancel/error, status
  message is one-shot, and no bundle content is logged. Limits: no
  import/archive/retention UI (existing 200-log store cap), not
  process-death durable, no Compose/instrumented tests.
- **Transfer dashboard & notification privacy UI (v0.7 Phase 4b, final UI)**:
  Home shows an active-transfer card while manual, scheduled or retry sync is
  active (and a retained paused card after a safe-boundary pause), with phase/
  source/rule/queue/current path/files/bytes/percent/speed/ETA/errors,
  expandable details, Pause/Resume/Cancel actions (48dp/FlowRow/live region/
  large font). The card uses the same redaction context as logs (drops
  immediately on profile/rule/level changes, retains a ready context during
  log/synced rebuilds, hides while context is unavailable for non-NONE).
  Paused cards explain that Resume starts a new sync run; Cancel on a retained
  paused card cancels pending retry work and dismisses the paused notification.
  Limits: active-transfer only (no full historical queue/done/retry-error
  screen), process-local hub/pause state (no process-death recovery; paused
  notification remains), cooperative file-boundary controls, sequential rules,
  no per-file pause, pure-JVM/helper tests only.
- **Configuration backup UI (v0.7 Phase 4b, SEC-02 done-with-limits)**:
  Settings → Configuration backup exports a passphrase-encrypted JSON archive
  (masked passphrase+confirm, NFC bounds 8..1024) or imports one from SAF
  (bounded 16 MiB read). Default import is Merge + Stop on conflict; Replace
  and Merge+ReplaceExisting require explicit confirmation. Optional “Include
  saved secrets” is off by default and decrypts readable saved secrets into
  the encrypted archive (unreadable/missing secrets skipped with secret-free
  warnings). PBKDF2 310k/encryption/write/read run off-main with cancellation
  checks; passphrases are cleared and state is generation-gated so stale jobs
  cannot clobber newer operations. Import applies settings/servers/rules/
  synced records in ONE atomic DataStore transaction against fresh state,
  preserving logs/local-only state and re-encrypting only present imported
  secrets (failed encryption leaves blank + warning, never plaintext).
  APPLYING is non-cancellable; the active-sync guard is process-local. Limits:
  no backup scheduling/separate encryption settings, no interactive warning
  reconciliation, archive v1 only/no migration, excludes physical trash/
  sidecars/logs, Kotlin String zeroization limitation, pending SAF/import state
  is not process-death durable, PBKDF2 mid-call non-abortable, Store
  transaction M3 caveat; details `REVIEW.md` §22.
- **External automation (v0.7 Phase 6, AUTO-04/SEC-08 done-with-limits;
  Phase 4b pure contract foundation)**: signature-permission-protected
  `AutomationReceiver` for sync rule/all/pause/cancel (OPEN_* not exposed),
  caller identity API 34+ `sentFromUid`/pre-34 manifest permission evidence
  only (`permission-verified`/`unknown`, never own-uid fallback), strict
  request/worker validation, `RuleConditions` enforced unless explicit bypass
  (never disabled rules/safety), cooperative pause/cancel, independent
  per-request unique WorkManager automation jobs (no app queue cap, indefinite
  busy retry), deep links `webdavsync://settings|logs|transfer|rule/<id>|rule/
  <id>/sync` handled only unlocked with saved-state confirmations (never
  auto-run) and dirty-form discard prompt, Locale/Tasker/MacroDroid editor/
  query Activity with device-credential gate and bounded canonical bundle-hash
  approvals, default-off plugin fire opt-in (any installed app can replay an
  approved configured bundle while enabled), sanitized rule-less audit entries
  in Logs, Settings Automation card/help warnings. Limits: pre-Android14
  sender package unresolved, plugin opt-in replay/bypass model, process-local
  denial audit cooldown, pending confirmation saved-state only, approval clear
  outside atomic import transaction/import warning nuance, no instrumentation
  tests (`REVIEW.md` §26).
- **MediaStore camera backup (v0.7 Phase 7, AUTO-09 done-with-limits)**:
  a rule can use a read-only device MediaStore source — camera photos, videos
  or both (`mediastore://images`, `mediastore://videos`,
  `mediastore://images-videos`) instead of a SAF folder. The
  **Camera backup (photos & videos)** template creates an upload-only,
  recursive rule with photo/video extensions, temp exclusions (`*.tmp`,
  `*.part`), hash dedupe on, and delete-after-sync/edit/deletion/verify/
  conflict-copy propagation cleared; SAF templates switch back to a SAF source
  and UI cards/selector/inspector show the source clearly. Permissions are
  read-only: `READ_MEDIA_IMAGES`/`READ_MEDIA_VIDEO` (Android 13+) plus
  `READ_MEDIA_VISUAL_USER_SELECTED`, and `READ_EXTERNAL_STORAGE` only up to
  API 32 — no write/manage-storage permission. Full library access is
  required: Android 14 partial "selected photos/videos" access is unsupported
  for sync and fails closed with clear guidance (the runtime permission
  request still includes `VISUAL_USER_SELECTED`, with status refresh, deny
  guidance and an app-settings button). Rules can be saved without permission;
  sync then fails clearly. Local-within-run SHA-256 dedupe (after filters,
  before planning) keeps the lexicographically smallest path, logs count/example,
  leaves unreadable files unique, reuses persisted record hashes when path +
  strict size/mtime match, suppresses duplicate actions/expiry/conflicts and
  keeps skipped records inert/protected; per-rule switch to disable. Writes,
  renames and deletes target the correct Images/Videos collection with exact
  MIME from the target extension (PNG/MP4; unknown rejected, no JPEG coercion),
  `IS_PENDING` set/clear/cleanup, allowed top-level dirs
  (DCIM/Pictures/Movies/Download) validation, and clear fail-safe errors for
  `RecoverableSecurityException`/ownership failures (consent flow not
  implemented) or API<29 writes/downloads (upload-only/SAF guidance, no
  `WRITE_EXTERNAL_STORAGE`). MediaStore expiry is skipped while any other
  enabled rule exists (cross-rule SAF↔MediaStore overlap not auto-detected),
  and per-item expiry failures protect the record, continue, and count without
  losing completed records. Limits: no device/instrumented MediaStore tests
  (pure JVM layout/permission/fake-FS tests; instrumented APK compiled),
  partial access unsupported, no `RecoverableSecurityException` consent flow,
  API<29 writes unsupported, limited allowed top-level dirs, 50k per-collection
  cap (clear overflow error, no silent truncation), no cross-rule SAF↔MediaStore
  overlap detection, MediaStore expiry skipped with any other rule, skipped
  duplicates are unrecorded and may be rehashed later if no record exists, and
  legacy `DATA` is deprecated. Details `REVIEW.md` §28.
- **Release checklist automation (v0.7 Phase 7, QA-07 done-with-limits)**:
  `scripts/release-check.sh` runs a read-only pre-release checklist — clean
  git, comment/quote-aware version/tag matching, non-empty CHANGELOG section
  for the version, README/PLAN/HANDOFF/TESTING freshness, Gradle unit tests,
  lint debug/release, debug/androidTest builds (plus release build only when
  release signing is configured and no `--apk`), test XML totals, optional
  live rclone matrix, APK signature CN `WebDAV Sync` + cert/APK SHA-256 +
  `SHA256SUMS` filename/hash binding, atomic report — and never commits,
  pushes, tags, signs or publishes (manual owner release gate). It prefers a
  valid ambient toolchain, supports `--ambient-env`/`--no-project-env`,
  validates/sources `apk-build/env.sh` with rollback on failure, and prints no
  secrets. `scripts/release-check-test.sh` covers it with **220** stub-binary
  assertions (post-release hotfix `81ccd57`: parses both legacy
  `Signer #N` and `Vx.y Signer:` `apksigner` output, dedupes mixed v1/v3
  output, checks every signer CN, ignores SHA-1/MD5, `RELEASE_CHECK_EXPECTED_CN`
  support; real v0.7.0 APK parsing passes); the manual `Release Check` GitHub
  workflow runs the checklist
  (skipping live/APK signing) and uploads the report. Limits: self-tests use
  stub binaries (no real Actions/Gradle run), checksum alias
  `app-release.apk` accepted for renamed APKs, rollback covers only five
  `env.sh` vars + PATH, readiness diagnostics omit rclone logs, parser handles
  no nested block comments/triple quotes, and ambient mode requires
  `JAVA_HOME`/java + `ANDROID_HOME` with build-tools `aapt2` (any set
  `WEBDAV_AAPT2_OVERRIDE` must be valid). Details `REVIEW.md` §27.
- **Phase 4 backend foundations (historical at `5b1729a`; exposed by Phase 4b
  UI where listed above)**: encrypted configuration archive engine (SEC-02
  v1 format, PBKDF2 310k/AES-256-GCM/AAD, strict parser/caps, NFC passphrase,
  secret stripping/optional include, runtime-parity validation/merge policies);
  transfer progress/control backend (throttled snapshots, safe-boundary
  pause/resume/cancel, streaming progress overloads, persisted completed
  records); rich worker notifications/actions (progress bytes/files/speed/
  ETA/current file/rule, Pause/Cancel/Resume/Review/Retry, completion summary/
  remediation, conflict Review, manual retry enqueue, cooperative retry
  cancel) and notification content privacy backend. Historical limits: no
  full transfer queue UI, no per-rule result notification grouping, Android
  notification/receiver/WorkManager wiring pure-tested only.
- **Guided add wizard**: pick the folder, direction and conditions step by
  step with review and file-type presets.
- **Per-folder direction**: upload only, download only, or two-way
  (uploads missing local files, downloads missing remote files; by default
  files on both sides are never overwritten).
- **Remote folder picker**: browse the selected WebDAV account's folders in
  a dialog (breadcrumbs, search, retry/parent recovery), create a new
  folder inline (MKCOL), or type the path manually. The same picker pattern
  is used for choosing where a rule syncs on the server.
- **Authentication / TLS / proxy / transport (v0.7 Phase 1)**: Basic or Digest
  (RFC 7616/2617), optional SHA-256 leaf-certificate pinning (TOFU with
  fingerprint confirmation; pin is validated as 64 hex chars and expired/future
  pinned certs are rejected), custom CA PEM import (added to system trust; pin
  takes precedence; hostname verification always on), PKCS#12 client
  certificate stored encrypted in Android Keystore with metadata/remove UI and
  confirmation (device-bound; re-import after restore), and per-profile
  HTTP/SOCKS proxy with HTTP Basic 407 proxy auth (SOCKS credentials stored but
  unsupported by OkHttp; per-profile only, no global proxy/PAC). Per-profile
  transport settings: connect/read/write timeouts (1..600 s, default
  15/120/120), max total request attempts (1..10, default 2; 1 = no retry),
  HTTP/2 toggle, `Expect: 100-continue` on PUT with one 417 retry without
  `Expect`, and HTTPS-only enforcement. Transient WebDAV request failures are
  retried (sleep capped at 2 s) and ambiguous upload responses are verified
  with HEAD; `MOVE` is never retried. Limits: no keep-alive tuning, TLS version
  hints absent, ignored `Expect` may wait up to the read timeout; certificate
  expiry warnings are informational UI only for custom CA/client cert (pinned
  fingerprint UNKNOWN; manual rotation, no push/automated rotation).
- **Mass-delete safety brakes (v0.7 Phase 5, SYNC-11 done-with-limits)**:
  per-rule/global limits (`massDeleteMaxPercent=25`,
  `massDeleteMaxCount=50`, `massDeleteMinCountForPercent=5`, nullable
  per-rule overrides with normalized global fallback) plus empty-side guard
  over counted destructive ops (local/remote deletes/trash/replaces,
  keep-both replacements, precomputed expiry deletions; trash sweep excluded;
  denominator max(localVisible, remoteVisible, tracked, 1)). Count blocks
  `> maxCount`; percent blocks `>= floor && percent > maxPercent`. Bypass via
  per-rule `allowMassDeletes=true` or one-shot SHA-256-fingerprint
  `SafetyApproval` (5min TTL, nonce, bounded process-local replay registry
  128) covering count/percent/empty-side only, never path/root. Blocked runs
  are evaluated after plan+expiry candidates and before any destructive
  mutation/root MKCOL/temp cleanup/record pruning/expiry/trash sweep; blocked
  rule returns early with no changes, run stops after first blocked rule and
  aggregates `safetyBlockedCount`; manual confirmation dialog (counts/percent/
  reason/fingerprint/rule, fresh nonce), scheduled runs require manual
  confirmation or allowMassDeletes; safety-blocked logs/UI/notifications are
  precise/privacy-aware and Explainable health/why-didn't-run safety branch
  precedes ERROR. Limits: trash-retention sweep and explicit per-path
  resolveConflicts excluded; multi-rule first blocked plan only; no
  mass-rename brake or dry-run preview; process-local replay registry; tiny/
  legal deletes unaffected.
- **Rule-root & never-synced protection (v0.7 Phase 5, SYNC-15
  done-with-limits)**: `SafetyPaths` rejects blank/root/dot/dot-dot/
  separator/backslash/NUL/control targets; remote strictly below rule root;
  local SAF resolved descendants never tree root; opaque SAF authority +
  distinct document-id fallback; legal names preserved (spaces/dots/Unicode/
  colon/percent); unsafe listing names become non-confirmable path safety
  blocks. Planner requires non-tombstone baseline for delete propagation
  (untracked/tombstones protected); engine refuses deletes without baseline;
  delete record pruning deferred until safety allows; expiry exact resolved
  child+root check; download replace backup root check; null display names
  fail closed; resolveConflicts path/root guards; no cascade rule-root
  deletion; 404/proxy empty-listing guard and root creation after safety.
  Limits: opaque SAF provider hierarchy unverifiable; engine temp cleanup
  deferred on block documented; corrupt per-rule override fallback safe.
- **Server capability probe and health screen (v0.7 Phase 1 + Phase 5,
  partial)**: uses OPTIONS + root PROPFIND to report DAV classes, methods
  (incl. COPY/MOVE/LOCK/UNLOCK), Depth-0/1 support, ETag presence/strength,
  `sync-collection`/LOCK/COPY/MOVE/MKCOL flags, `supportedlock`, quota,
  server header, notes/errors, and actionable recommendations (e.g. enable
  weak/missing ETag compatibility). New `ServerCapabilities` fields
  `unlockSupported`, `partialPutSupported`/`digestChecksumSupported`
  (null=unknown, no unsafe trial), computed `copyMoveSupported`; supportedlock
  parsing only 200 propstat/write scopes, malformed/negative quota null;
  headers only on success/405; Depth-0/1 fallback preserved. The report is
  tied to the server config fingerprint and persisted per profile only on a
  committed save; shown in the server settings/health UI. Pure strict
  allowlisted share/copy helpers produce redacted text (raw Server/
  MS-Author-Via reduced to presence flags, counts only, STRICT redaction,
  Unicode bidi/format stripping BMP, surrogate-safe caps, no credentials/URLs/
  usernames) and (Phase 8) wired into `CapabilityReportDialog` Copy/Share
  buttons (buttons hidden without a report; clipboard/`ACTION_SEND` chooser
  with `runCatching` and `FLAG_ACTIVITY_NEW_TASK` only when no Activity;
  share-failure clipboard fallback with inline accessible `liveRegion`
  feedback/error color; FlowRow labels/no-leak tests). Limits: partial
  PUT/digest unknown (no unsafe trial); no Compose instrumentation tests;
  share-failure clipboard fallback error-color P2; `sync-collection` is
  advertised-only: DAV-02 S1 parser/builder, S2 state module, S3 listing
  state store and S4 REPORT client transport are delivered, but REPORT
  transport is not wired into probe/engine/UI, there is no opt-in switch,
  and the probe does not issue REPORT. DAV-07 L1 lock primitives + Phase 8s
  L2 advisory lock capability layer are delivered: tri-state persisted
  exclusive/shared write lock and lockdiscovery booleans from strict root
  PROPFIND parsing, derived fail-closed `lockCoordinationSupported`
  (UNLOCK + exclusive write lock + lockdiscovery, with root-only bounded XML
  isolation and one-time legacy PROPFIND body fallback on HTTP 400/405/501),
  sanitized “Locking (advisory)” report/share section and recommendations,
  and probe `<lockdiscovery/>` without LOCK/tokens; locking is advisory and
  not used by the sync engine (engine coordination research/deferred).
- **Protocol/status hardening (v0.7 Phase 1 + Phase 5)**: strict 207
  Multi-Status parsing for MOVE/DELETE/PUT/putReplace/deleteRemoteConditional/
  COPY with per-resource failure detail capped at 10 failures/4096 chars;
  HTTP-date `Retry-After` (strict GMT/UTC/ISO-Z + strict IMF-fixdate GMT
  formatter) with global per-client cancellable 429 backoff (monotonic
  deadline, seconds/HTTP-date cap 60s configurable `globalBackoffMaxSeconds`,
  0 disables, fallback 1s, extend-only, 50ms cancel-aware slices checking
  OkHttp call cancel/interrupt/extension, outermost global+retry+probe/control
  waits, 2s per-request retry cap preserved); strict status parsing; clear
  413/423/424/507/417/429 messages; upload ambiguity treats 207/507/all 4xx
  except 408 as explicit failure; locale-independent percent encoding with
  exact-once path/Unicode/whitespace/traversal tests. `If` header builder/
  validator (RFC 4918 tagged/untagged lists, case-insensitive Not, lock
  tokens any absolute URI scheme, entity tags RFC etagc incl brackets with
  empty `""` intentionally strict, resource tags path-absolute/absolute-URI
  rejecting `#`, whitespace between tagged lists, injection/overlength
  guards, Lock-Token formatting); client conditional overloads
  `putReplaceConditional`, `deleteRemoteConditional` 4-arg,
  `moveRemoteConditional`, `copyRemote`/`copy` supporting If/If-Match/
  If-Unmodified-Since (`If-Match` precedence, validated before network,
  `If-Unmodified-Since` omitted when `If-Match` present); COPY Destination
  base+encoded path preserving base path/removing `..`/empty segments,
  Overwrite default F (data-safe) optional T, never auto-retried, 201/204
  true/412/409 false/207 strict all-2xx or failure capped/mapped. Limits:
  these are exposed APIs/hooks, not auto-wired into `SyncEngine`/lock support
  (DAV-07)/rename/mirror; COPY not used by engine yet; cooldown state
  per-client/process memory only (no persistence/public reset API);
  `sync-collection` advertised-only: DAV-02 S1 parser/builder (Phase 8c),
  S2 state module (Phase 8f), S3 listing state persistence (Phase 8k) and S4
  REPORT client transport (Phase 8l) are delivered, but REPORT is not wired
  into probe/engine/UI and there is no opt-in switch; the capability probe
  does not issue REPORT. DAV-07 L1 lock primitives delivered but not wired.
- **Incremental sync (v0.8 Phase 8p DAV-02 S6, experimental, default off)**:
  per-rule **Remote listing** section with a visible heading and
  `Incremental sync (sync-collection, experimental)` switch (default off,
  `Role.Switch` 48 dp). When enabled it uses RFC 6578 `REPORT sync-collection`
  + `DAV:sync-token` after an initial full listing; the server must advertise
  `DAV:sync-collection` in `supported-report-set`, and the capability report
  shows advertised support only — **not verified** — while Test connection
  never sends REPORT. If the saved capability report says not advertised,
  token/REPORT requests are skipped and full listings are used; if capability
  is unknown, token/REPORT are attempted. Copy/help (1598 chars) and trust
  warning (548 chars) explain compatibility varies, no REPORT during Test
  connection, automatic full-listing fallback on unsupported
  protocols/token/response/404 cases (hard 401, non-token 403, 429, 5xx,
  network/I/O surface as normal sync errors), bounded paging, staleness
  24 h/50 reports/7 d/clock rollback, full-listing confirmation for removals
  before local propagation, REPORT never deletes remote, and that sync
  tokens/snapshots stay device-local, are never exported in config archives,
  and are cleared whenever the toggle changes (synced records/baselines kept).
  Rule cards show an `Incremental listing (sync-collection)` chip only when
  enabled; the inspector always shows a `Remote listing` row (mode/off);
  conditions and review summaries state the effective mode; templates
  preserve the user's choice (no template matching change); legacy save paths
  keep the stored value while the canonical form save persists the toggle.
  Capability report/share lines use `sync-collection: Advertised (not
  verified) — used when per-rule Incremental sync is enabled; protocol,
  token, response and 404 fallbacks use full listings, while hard HTTP and
  network errors surface normally` (or aligned not-advertised wording);
  share/copy stays sanitized static booleans only with no URLs/tokens/paths/
  credentials. Limits: experimental toggle visible per rule (owner decisions
  pending on advanced/feature-flag exposure, final wording/trust, templates
  own switch, fallback notes beyond logs/notifications); no live compliant
  RFC 6578 server verified (rclone lacks REPORT; dedicated env absent skips;
  MockWebServer/raw OkHttp/fakes primary); no Compose/device UI tests; hard
  errors never masquerade as fallback; default off preserves old behavior;
  capability is advertised-not-verified and no automatic REPORT probe.
- **File-type filter** per rule (include/exclude extensions), plus
  recursive on/off. Overlapping rules on one folder are rejected at save
  time unless their filters are disjoint; duplicate accounts for the same
  server URL + username are treated as one account for overlap checks.
- **Advanced filters (v0.7 Phase 2, RULE-01/RULE-04)**: per-rule
  include/exclude glob patterns (one per line; `*`/`?` within a segment,
  `**` crosses `/` with DOTALL and star-run collapse, `**/` zero or more
  directories, slashless patterns match basename at any depth; leading `/`
  stripped, whitespace significant, case-sensitive), include/exclude Java
  regex (whole-path `matches()`, DOTALL), min/max file size and modified
  after/before bounds. Length limit 256 and 100 patterns per list;
  validation rejects blank/oversized/invalid regex/inverted bounds;
  deterministic per-match character-access budget fails closed on
  pathological patterns (not a hard timeout). Bounds are inclusive, unknown
  size/mtime fails an active bound, filters apply to file paths only (not
  directories). Categories AND, includes OR, excludes win. Unencrypted rules
  require both present sides to pass their own metadata; encrypted rules use
  local plaintext metadata when a local copy exists (remote ciphertext size
  and server mtime are ignored; remote-only skips bounds until
  downloaded/local). Filtered records are inert (no hash migration, baseline
  refresh, expiry or deletion); conflict copies and conflict resolution honor
  current filters and fresh local metadata. Collapsible **Advanced filters**
  editor in new/edit/wizard with filter tester/preview (sample path/size/date
  → INCLUDED/EXCLUDED + reason, shared `FileFilter` semantics, encrypted
  metadata note, single-side local model), summaries/chips/cards/inspector
  and inline validation that blocks wizard Continue/Save. Limits: file paths
  only not directories; overlap checks remain conservative; ReDoS budget is
  deterministic char-access not timeout; date inputs are validated
  `yyyy-MM-dd` text fields (no date picker).
- **Rule templates (v0.7 Phase 2, RULE-03)**: built-in templates **All files
  (two-way)**, **Photos backup** (upload-only photos/videos, temp
  exclusions), **Documents two-way**, **Offline mirror** (download-only all
  files) and **Large media backup** (upload-only photos/videos/RAW, temp
  exclusions). Legacy wizard preset labels/CSV preserved; picker in wizard
  and edit form confirms on edited drafts and warns before overwriting an
  edited rule; selection clears when managed fields are manually edited;
  templates never touch encryption, schedule, notifications, paths or
  server. Custom saved templates are not persisted.
- **Rule health (v0.7 Phase 2, RULE-06 partial)**: folder cards, Home and
  inspector show latest outcome/status, conflict count, tracked active files
  and plaintext bytes (local size including real 0; encrypted unknown local
  counts 0 not ciphertext; metadata-filtered inert records skipped when rules
  supplied; legacy/incomplete snapshots approximated), and approximate
  next-run wording (global rules use `Background schedule (approx.) · about
  every X h` from the effective worker interval min(global, per-folder);
  per-folder derives from latest actual run vs `scheduleHours` including
  disabled/manual/no-log eligible/due/overdue; WorkManager/Doze may delay).
  Per-rule `DEFERRED` logs with app-level summary; deferred rules retry with
  backoff (DEFERRED ignored for scheduling) while health/inspector shows
  Deferred. No storage/quota summary or quick actions.
- **Delete local after sync**: 0 = never, or N days counted from each
  file's successful, verified sync. Deletion happens only after a clean
  run with the remote copy confirmed unchanged; edited files are never
  deleted, and expired downloads are not pulled straight back
  (tombstones) unless the remote changes.
- **Background auto-sync** (WorkManager, foreground worker): manual only,
  every 1 / 4 / 6 / 12 / 24 hours. Global gates: unmetered-network-only or
  any network, charging-only, minimum battery %. **Sync now** always runs
  immediately, bypassing schedule/battery/network gates, and keeps running
  through rotation or app switching as a unique foreground WorkManager job.
- **Optional client-side encryption** per rule: chunked AES-256-GCM
  (64 KiB chunks, PBKDF2-HMAC-SHA256 600k iterations, random base nonce,
  authenticated header), files uploaded as `<name>.enc`. Unpadded files use
  WDS3 (600k); legacy WDS2 (120k) and WDS3 files remain readable. Opt-in
  **Pad encrypted sizes** uses the WDS4 format (4 KiB buckets, exact
  plaintext length encrypted and authenticated, no cleartext length in the
  header, max plaintext 8 GiB − 8 MiB) to hide the exact file size *when
  possible*: unknown or very large local files upload unpadded (WDS3) and
  log a padding-skipped note. Opt-in **Hide file names** uses `wds1-` tokens
  (subfolders stay visible unless folder-name hiding is on); **Hide folder
  names** uses `wdsd1-` tokens with a separate key domain
  (`webdav-sync-dirname-v1`, 600k) for subfolders below the plaintext rule
  root. Legacy plaintext folders remain readable and are reused for uploads;
  remote files without `.enc` are ignored and reported, not shown as size
  conflicts. All devices need the updated app and same passphrase. Turning
  off padding makes existing padded files show up as conflicts; turning off
  folder-name hiding exposes token folders under their encrypted names;
  turning off file-name hiding exposes `wds1-*` token files as literal names
  and resets sync records. Folder/file tokens longer than 240 characters fail
  with an error and never fall back to plaintext. Server passwords and
  passphrases are stored with an Android-Keystore AES-GCM key bound to their
  purpose (AAD context).
- **Opt-in edit and deletion/rename propagation**: one-sided edits replace
  the unchanged other side using ETag-conditional `PUT`/`GET` (`If-Match`;
  a transport 412 stops without overwriting). With **Propagate edits** on,
  a remote ETag mismatch (when both baseline and current ETag are present)
  counts as a remote-side edit even if size/mtime look unchanged. In
  two-way and download-only rules, a remote-only edit (ETag mismatch or
  size/mtime change) auto-downloads when local is provably unchanged
  (known local size ≥ 0, both local mtimes > 0, same size and mtime):
  conditional GET with strong ETag, strict response ETag validation,
  verified temp, old local moved to `.wds-trash-*`, record baseline updated.
  Failed or conflicted paths (uploads/downloads/replace failures, deletion
  failures, conflict paths, unresolved conflict-copy failures) keep their
  previous remote ETag/mtime baseline, so a failed auto-download retries next
  run and a both-changed conflict stays a conflict instead of becoming an
  overwrite. Each non-tombstone sync record also stores a SHA-256
  `localHash` of local plaintext (uploads hash the bytes actually uploaded
  during spool/encryption/streaming; downloads hash the verified plaintext
  temp; one-time legacy migration hashes records only when recorded size+mtime
  strictly match and never overwrites a non-null hash; legacy null-hash
  records keep metadata fallback). Replace-download pre-checks compare current
  local hash against record/migrated hash: mismatch or unreadable local becomes
  a late conflict (both files preserved, no overwrite/trash, baseline retained;
  keep-both applies when enabled, otherwise repeats on later runs); legacy
  null-hash first replace is allowed by metadata and passes the runtime hash as
  expected snapshot. Before replacing an existing local file (auto
  replace-download or keep-both canonical restore), the engine requires known
  local snapshot metadata (size ≥ 0, mtime > 0) or a matching confident local
  hash, and re-checks the local target against the planned snapshot; hash match
  confirms content even when provider metadata is unknown (so keep-both
  canonical restore succeeds on unknown metadata when the hash matches), while
  hash mismatch/unreadable aborts. Without a hash, unknown/unconfirmable
  metadata aborts before backup ("cannot confirm local file unchanged during
  download, kept existing"); a disappeared/changed target also aborts with an
  error — keeping the existing file, creating no backup/trash, cleaning temp,
  and leaving the baseline unchanged. Before replacing an existing local file
  the old copy is moved to local trash with a verified copy fallback (source
  size must be known; source/copy hashes verified before deleting the original),
  and the verified temp is promoted by rename or a verified copy into the
  target name (name/size/hash checks). On promote failure only the created
  target is deleted; the backup is restored by rename or verified copy-back
  (NonCancellable during cancellation), otherwise it remains safely in local
  trash with its name in the error message. Batch A (`454036b`) adds this
  replace-existing copy-promote fallback; crash-window caveat: killing the
  process mid-copy can leave a partial target plus the backup in trash (next
  sync handles/recover manually). Unknown-size backup still fails closed.
  Weak/missing ETags use a fresh GET without
  `If-Match`/`If-Range`; replace downloads (including keep-both canonical
  restore) pass the listing ETag as `expectedEtag` to GET, and the client
  requires a compatible 200/206 response ETag (strong exact comparison, weak
  RFC 9110 §8.8.3.2 weak comparison; missing/mismatch/malformed fails safely;
  plain new downloads always pass null and do not require a response ETag).
  Malformed listing ETags on replace downloads fail closed by default. When no
  strong ETag is available, replace-upload fallback (trash old + create-only
  PUT), delete-remote MOVE, and explicit Keep-local conflict resolution MOVE
  re-probe remote via Depth-0 `stat` and fail closed by default (no
  MOVE/PUT/trash) on null stat/stat exception, malformed expected ETag or
  malformed/missing stat ETag, unknown size, or missing/mismatched mtime;
  definite size/mtime mismatches are evaluated first and always abort (even
  with compatibility mode on, where a weak/matching ETag never masks a known
  change). Opt-in **Allow weak/missing ETag servers**
  (`allowWeakServerEtags`, default false, not a `RuleIdentity` field) lets
  unconfirmable pre-mutation checks (null stat/stat exception/unknown
  size/missing mtime/missing or malformed ETag) proceed through the existing
  trash-backed paths with a compatibility log note, and passes
  `expectedEtag = null` for weak/missing/malformed/unusable listing ETags on
  replace downloads (local snapshot/hash guard, verified temp, and local trash
  backup stay active). Strong listing ETags always use `If-Match`/`If-Range`
  and strict validation in both modes. Default mode fails closed with a
  capability hint ("enable 'Allow weak/missing ETag servers' …"); a
  once-per-listing diagnostic warns when weak/missing/unusable ETags exist
  with propagation enabled and compat off. Residual compat risks: stat
  exceptions/timeouts or missing metadata proceed only when opted in; trash
  retention limits recovery of replaced/deleted copies; stat→MOVE/PUT remains
  non-atomic; malformed listing ETag is treated as no ETag only in compat
  mode. Both sides changed, unknown/0 local size or mtime (without hash
  confirmation), or upload-only remote-only edits stay conflicts; download-only
  local-only edits stay conflicts (upload-only local-only edits replace the
  upload).
  Uploaded/replaced files capture a
  best-effort post-upload ETag/mtime baseline (Depth-0 PROPFIND `stat`); if
  the server does not provide `stat` metadata the baseline stays unknown
  until the next listing merge. One-way deletion propagation respects rule
  direction:
  upload-only moves a deleted local file's remote copy to trash (a deleted
  remote file is re-uploaded from local), download-only moves a deleted
  remote file's local copy to trash (a deleted local file never mutates the
  server and does not MKCOL `.wds-trash`), two-way propagates both ways;
  deletion propagation still refuses to delete remote copies when the
  remote ETag changed. If a baseline hash is present and current local hash
  differs/unreadable, delete-local propagation keeps the local file, removes
  the stale record, and logs a skip (next sync two-way/upload-only uploads
  local to restore remote; download-only leaves local untouched without remote
  mutation). Delete-after-sync expiry is hash-guarded when effective baseline
  hash is present (`record.localHash ?: migratedLocalHashes[relativePath]`):
  legacy null-hash expired records edited in the same run after start-of-run
  migration are kept (file and record, no tombstone/deletion, content-changed
  log); unchanged legacy records still expire/delete; edited/unreadable local
  files and records are kept (skip logged, may repeat on later runs); legacy
  null-hash with no migrated hash keeps metadata-only expiry. Opt-in **Keep both sides on
  conflicts** (two-way
  rules only) saves the phone version as a synced conflict copy and
  restores the server version at the original name. Conflicts are listed in
  Logs with explicit Keep local / Keep remote resolution (moves the
  discarded side to trash after confirmation); for encrypted rules the
  review dialog labels server sizes as encrypted on-wire sizes. There is no
  automatic newer-wins policy.
- **Opt-in content verification (`verifyContents`)**: switch **Verify file
  contents** has helper "Requires Propagate edits" and is disabled unless
  **Propagate edits** is on; turning propagation off resets/resaves it as
  `verifyContents && propagateEdits`, and the folder chip/summary/inspector
  show verification only when effective. Detection-only (not a `RuleIdentity`
  field, so toggling does not clear records). When on, the engine hashes
  extension-visible local files each sync (battery/IO cost) and the planner
  treats a differing local hash (only when both record and current hashes are
  non-null) as a local-side edit: two-way/upload-only replace the upload,
  download-only becomes a conflict, both-sides changed becomes a conflict;
  legacy null-hash or unreadable files fall back to metadata comparison.
  Does not fix legacy migration laundering on first run and requires
  Propagate edits. Expiry/delete/keep-both guards remain independently
  hash-guarded; legacy null-hash/unreadable files fall back to metadata.
  Newly seen matching files on both sides are recorded once
  as `direction = "BASELINE"` records (one-time SHA-256 even when verification
  is off; unreadable files skipped), so later hash/ETag/expiry guards apply;
  `syncedAt = now` starts/resets the delete-after-sync expiry timer for those
  files. Accepted baseline semantics: it snapshots metadata plus the local hash
  without proving remote bytes equal local bytes, so a same-size create-both
  or post-ambiguous-recovery pair with differing bytes can be recorded as
  synced (later local deletion with deletion propagation could move the remote
  copy to trash). Download temp
  hash failure aborts fail-closed before backup/promote (temp cleaned, old
  local/baseline preserved, no record); ambiguous PUT recovery requires the
  captured uploaded-byte digest (missing digest fails closed and the next run
  baselines instead; no post-PUT live re-read).
- **Trash & retention before destructive deletes**: files removed by
  conflict resolution, deletion propagation, a replace without a usable
  ETag, replacing an existing download, or a remote edit propagated to the
  phone are moved to a hidden trash first — remote `<ruleRoot>/.wds-trash/`
  (WebDAV `MOVE` with `Overwrite: F` and optional `If-Match`) and local
  `.wds-trash-<UTC>-<name>` siblings. Remote trash basenames are hidden for
  **any encrypted rule**: `<stamp>-<token>` when **Hide file names** is on,
  `<stamp>-<randomHex(8)>` for content-only or folder-name-only encryption;
  plaintext rules keep `<stamp>-<basename>`. Local `.wds-trash-*` siblings
  stay plaintext on the device (local-only). If a trash move fails, nothing is
  deleted and the run logs an error. With a usable ETag, a propagated server
  edit replaces the remote file in place via conditional `PUT If-Match` and
  does not use trash. **Trash retention** (default 30 days, 0 = keep
  forever) sweeps older engine-stamped entries during sync: only entries
  carrying a valid UTC stamp are swept (no mtime fallback; arbitrary files
  in `.wds-trash*` are untouched), bounded and failure-tolerant, and remote
  trash is never swept by download-only rules. Rules sharing the same local
  tree or same profile account + normalized remote root share retention
  using the maximum days among enabled siblings; any `0` (keep forever)
  disables sweeping at that location. Delete-after-sync expiry still deletes
  the local copy directly after its safety checks (not trashed). Trash and
  reserved `.wds-*` names (`.wds-trash*`, `.wds-part-*`, `.wds-resume-*`,
  `.wds-old-*`, including exact local `.wds-trash`) are never synced locally or
  remotely, even with hidden files enabled; invalid/expired/orphan resume
  pairs are swept locally (7-day pair expiry, 1-hour orphan sweep).
- **Weak/missing ETag compatibility mode (opt-in)**: per-rule
  `allowWeakServerEtags` (default `false`, not a `RuleIdentity` field; legacy
  JSON default false) is exposed as UI switch **Allow weak/missing ETag
  servers** with warning subtitle, summary, folder chip **Weak ETag
  compatibility**, and inspector row. Default behavior remains fail-closed.
  Definite size/mtime mismatches always abort (never masked by ETags, even in
  compat mode). With compat on, unconfirmable pre-mutation checks proceed
  through the existing trash-backed paths (old copies still go to trash,
  subject to retention default 30 / 0 forever) and log a compatibility note
  with reason; replace downloads with weak/missing/malformed/unusable listing
  ETags pass `expectedEtag = null` (local snapshot/hash guard, verified temp,
  and local trash backup stay active) while strong listing ETags keep
  `If-Match`/`If-Range` and strict validation. Cross-run resume remains
  strong-ETag only even with compat on.
- **Resumable downloads (cross-run, authenticated v2 sidecar)**: within-run
  retries use `Range`/`If-Range`/`If-Match` with a strong ETag only (weak or
  missing ETags restart from zero), validate `206` `Content-Range`, require
  the response ETag to match sent validators, restart safely on `200`/`416` or
  provider append failure, and bound attempts (4) and size per attempt. A
  conditional `200` must prove `If-Match` with a matching ETag. Cross-run
  resume is eligible only with a strong quoted ETag plus known listing size
  ≥ 0; weak or missing ETags and unknown sizes keep within-run resume only (no
  sidecar). Stable hidden files `.wds-part-<key>` and `.wds-resume-<key>` live
  in the target folder, where `<key>` is the first 32 hex chars (128-bit) of
  SHA-256(`ruleId\nrelativePath\nremotePath`). Since v0.8 Phase 8d (SYNC-03)
  the sidecar is a deterministic bounded ASCII **v2** format
  (`WDS-RESUME-SIDECAR`, ≤2048 bytes) with ordered expected wire size (≤8 GiB),
  exact received wire-byte count, base64url strong ETag (≤512 bytes),
  encrypted flag, full SHA-256 of the received partial wire prefix, a 128-bit
  profile-bound resume binding (rule/profile/canonical base URL/username/auth
  scheme/local tree URI/relative+remote path length-prefixed SHA-256, no
  plaintext), and an HMAC-SHA256 tag. Decode is strict and never throws;
  legacy v1 sidecars, unknown versions, truncation, control/non-ASCII,
  duplicates/reordering/unknown fields, malformed encodings, invalid bounds,
  missing/wrong-length keys, and bad tags are rejected. The pair survives
  retryable network/read exhaustion and cancellation when >0 wire bytes were
  written (progress-gated refresh; no zero-progress retention drift), and is
  deleted on success, 412, final 416, malformed/4xx, size/cap mismatch,
  decrypt/hash failure, target race/promote/snapshot failure, invalid sidecar,
  or non-resumable paths; invalid/tampered/forged/legacy/unauthenticated pairs
  discard temp+sidecar and full-redownload from byte 0 with existing
  target/record untouched. A complete adopted temp (`size == expected`) is
  promoted directly on the next run without GET (no 416 re-download);
  encrypted downloads resume ciphertext then decrypt; replace-existing
  downloads participate with the snapshot/hash guard. Before any Range
  append/splice the engine validates key presence, naming/stat, bounded read,
  codec/HMAC, metadata match, 128-bit binding, received/temp bounds, positive
  mtimes ≤7 days, and streaming prefix digest; every download temp maintains a
  streaming wire digest and final temp re-verification runs whenever resumed
  (fails closed if absent/mismatch, discards temp+sidecar/no promote).
  1-hour orphan sweeps remove leftover temps/sidecars; 7-day pair expiry. Key
  provider defaults fail-closed; production `AndroidResumeKeyProvider` wraps a
  32-byte per-install SecureRandom secret via existing `KeystoreCrypto` AES-GCM
  (dedicated AAD `resume-sidecar-key:v1`, app-private prefs, process-wide
  locked/cached, commit/read-back checked). Stable temp/sidecar creation uses
  octet-stream extensionless-safe names and falls back to a random
  non-resumable temp if the provider renames/rejects. Privacy note:
  unencrypted partial plaintext may persist locally up to 7 days after
  cancellation or network failure. There is no upload resume or generic
  chunking (uploads remain plain PUTs).
- **Safe by default**: a file present on both sides is never overwritten
  (size conflicts are logged as "Needs attention"), uploads use
  `If-None-Match: *` (honoured by Nextcloud), destructive operations are
  opt-in or confirmed and normally go through trash, downloads write to a
  hidden temp file, verify size (and decrypt only complete ciphertext), and
  never clobber a target that appeared mid-transfer; completed records are
  persisted before cancellation rethrow and before retention sweeps; manual
  and scheduled runs never overlap (conflict resolution fails fast while a
  sync is busy). Corrupt stored data is backed up and recovered instead of
  crashing.
- **Server compatibility**: HTTPS or plain HTTP (LAN warning), Basic or
  Digest auth, redirects refused with diagnostics, gzip-safe HEAD,
  status-aware PROPFIND parsing with size/node limits, MKCOL tolerance
  for 403-on-existing and trailing-slash quirks, non-multistatus responses
  (e.g. a login page returned with 200) treated as errors rather than an
  empty folder.
- **Crash-safe transfer journal (v0.8 Phase 8r XFER-07 Slice S3a, opt-in, default off)**: new `sync/TransferJournalRecorder.kt` records durable
  write-ahead intents/outcomes for uploads, replace uploads, remote deletes,
  local deletes and expiry deletes when `EngineDeps.journalStore` is supplied
  (production wiring remains disabled/null by default). It precomputes durable
  remote/local trash references before MOVE/rename, verifies prepared local
  trash names under lock/exact rename, fails safe on provider rename/collision
  (restore original or protected AMBIGUOUS with actual safe suffix), keeps
  recovery-ready entries on pause/cancel/error/safety-block/commit failure,
  trims current-run verified entries only after a clean record merge/S5 token
  commit, and excludes secrets/URLs/bodies from the journal and archive/debug
  bundles. Limits: records/recovery-ready state only — no replay/reconciliation/
  S2 completion merge yet (S3b), downloads/conflict-copy/restore/resolveConflicts/
  sidecar-spool cleanup not journaled yet (S4/S5), journal disabled by default,
  pre-existing pending entries can block new intents fail-closed, and no recovery
  of INTERRUPTED/AMBIGUOUS/REMOTE_TRASHED yet.
- **Advisory lock capabilities (v0.8 Phase 8s DAV-07 L2, research/no engine use)**:
  capability report includes sanitized “Locking (advisory)” lines for exclusive
  write lock, shared write lock, lock discovery and derived lock coordination
  (requires UNLOCK + exclusive write lock + lockdiscovery); tri-state booleans
  persist in `ServerCapabilities` with fail-closed normalization and strict
  validation in `ConfigArchive`; probe requests `<lockdiscovery/>` (strict 2xx
  valid incl. zero active locks, 404/absent/malformed false, null only root props
  unavailable), never stores tokens/hrefs/active locks, and never issues LOCK.
  Limits: advisory capability only — no engine lock acquisition/client
  LOCK/UNLOCK/rule opt-in/lease persistence/shared or collection locks; no live
  compliant lock server verified; compatibility fallback leaves strict lock
  fields unknown; engine go/no-go pending.
- **Hidden files** can be included per rule; encrypted rules can optionally
  **hide file names** (`wds1-` tokens) and **folder names** (`wdsd1-` tokens)
  on the server while legacy plaintext folders and `<name>.enc` files remain
  readable.
- **Activity log** with search, counted outcome filters (All / Issues /
  Failed / Conflicts / Success), outcome-aware icons, expandable cards,
  and per-folder attribution (each entry records its rule and outcome).
- **Per-folder health** — every folder card shows a badge (Not synced yet
  / Syncing / Last run clean / Needs review / Disabled), its last-run time,
  and (v0.7 Phase 2) latest outcome, conflict count, tracked files/plaintext
  bytes and approximate next-run expectation. Home has a status headline, a
  "Needs attention" summary and a setup checklist; latest-log ordering is
  shared across Home, Logs and Inspector (timestamp + later-index tie-break).
- **Folder inspector** — tap a folder card to open a read-only sheet with
  Overview (local ↔ remote mapping, direction, last run), Activity (last
  10 runs for that folder) and Rules tabs, plus Sync now, Edit rule and
  Delete actions. Editing stays behind the explicit Edit action.
- **Modern adaptive UI** (Material 3, teal "Tidal" theme with light/dark,
  adaptive launcher icon, edge-to-edge): bottom navigation bar on phones,
  a navigation rail on mid-size screens, and a permanent **sidebar** on
  tablets/wide screens with account summary; dashboard cards, status
  chips, animated list items, scrollable empty states, FABs, detail forms
  with sticky Save/Cancel bars that stack at large font sizes, discard
  confirmations for unsaved forms, test-before-save for servers, and a
  battery-optimisation shortcut for reliable background sync.

## Nextcloud setup (important)

Nextcloud's WebDAV Base URL must include your username:

```
https://your-host/remote.php/dav/files/<nextcloud-username>
```

or the legacy alias `https://your-host/remote.php/webdav/`.
The **Remote directory** is then a folder *inside* your account, e.g.
`Photos` or `Remote_xyz` — use **Browse server folders** in the rule form
to pick it (or create a new folder there), or type it manually. The app
creates missing folders with MKCOL. If the Base URL is missing
`files/<username>`, Nextcloud answers `MKCOL /files/xyz/` with **403**
(it reads `xyz` as a username) — "Test connection" explains this inline.
Accounts with 2FA need a Nextcloud **app password**, not the login password.

## Known limitations (by design)

- **ARCH-03 Slice A+B1+B2 (v0.8 Phases 8i/8m/8q)**: Partial — sequential job-stage executor and `RuleRecordCommitter` wiring are merged; workers stay 1/1/sequential and sequential behavior is unchanged; no settings/parallel/Models/UI changes; Slice C/D v0.9 remain. `RuleJobExecutor` directly constructs canonical groups (`JobGraphBuilder` rejects duplicate paths/lacks dynamic fields/conflict-copy names/encrypted folder caches/late conflicts); conflict-copy runtime path key not scheduler-lock-covered (B2 sequential only); parallel worker pools/settings/UI/fail-fast policy/per-call retry attribution deferred C/D; `ensureLocalDir`/`ensureRemoteDir` compound check-then-act and `RuleRunMap` cross-key/phase-local states need single-flight/pre-creation before >1 workers; diagnostics/progress/bandwidth/remote-client parallel hardening C/D; canonical stage no-op stub mappings documented; job/lock/scheduler/support state is in-memory primitives only; opt-in XFER-07 S3a write-ahead journal recording exists but is disabled by default (S3b–S6 follow-ups); owner decisions pending default concurrency keep 1/1 opt-in vs 2/2, global vs per-rule UI, thermal/battery policy, failure policy CONTINUE default, Digest/dispatcher clamp, archive schema, parallel scope uploads/downloads only vs deletes, AUTH breaker, v0.8 cut A+B vs C+D; no Android/Compose/device tests; research `/tmp/opencode/arch03-xfer01-research.md` 344 lines (`REVIEW.md` §§41, 45, 49).
- **XFER-07 Slices S1+S2+S3a journal model/store + generation invalidation/atomic record merge + opt-in engine write-ahead recording (v0.8 Phases 8j/8n/8r)**: Phase 8r S3a records durable intents/outcomes for uploads/replace uploads/remote deletes/local deletes/expiry deletes but journal is disabled by default (`EngineDeps.journalStore = null`, productionDeps remains null/disabled) and records/recovery-ready state only — no replay/reconciliation/S2 completion merge yet (S3b); downloads/conflict-copy/restore/explicit resolveConflicts/temp-sidecar-spool cleanup/pendingCleanup header not journaled yet (S4/S5); S3b–S6 remain; no recovery of INTERRUPTED/AMBIGUOUS/REMOTE_TRASHED yet; pre-existing pending entries can block new intents fail-closed until S3b; expiry N/A backupRef; owner decisions pending production enablement/storage, retention/TTL confirmation, recovery UX; single-process assumption/no cross-process lock; InMemory parity limits; Android `Context`/`noBackupFilesDir`/backup exclusion inspected/documented but not device-tested; caps 256 entries/128 per rule/8 runs/256 KiB/default TTL 7 d with protected stages fail-closed over cap; corruption backup copy failure preserves raw; no default fail-open `tryUpdate`; research `/tmp/opencode/xfer07-research.md` 1381 lines (`REVIEW.md` §§42, 46, 50).
- **DAV-02 S3/S4 historical slices (v0.8 Phases 8k/8l, partial S1–S4)**: S3 listing state is device-local, excluded from ConfigArchive/backups/share and cleared atomically on import; disable preserves bounded state and rejects late writes (S5 clears on toggle via `saveRules`/`updateRulesAndSynced`); path-case-preserving listing account binding documented while legacy `RuleOverlap.sameProfileAccount`/records remain case-insensitive; rename keeps state, orphans pruned; explicit S4 origin override is caller-trusted/test-only (production derives internally); REPORT-only cancellation predicate has tiny non-REPORT delta (call cancel/thread interrupt abort in-flight; mid-connect limitation); `Multistatus.toString` includes static errorMessage; no live compliant REPORT server (rclone lacks REPORT) so MockWebServer/fakes/unit tests remain primary.
- **Incremental sync UI/help/capability (v0.8 Phase 8p DAV-02 S6, experimental default off)**: visible per-rule experimental toggle default off; owner decisions pending visible toggle per rule vs advanced/feature-flag placement, final wording/trust presentation, templates own switch vs preserve choice only, fallback notes beyond logs/notifications, live compliant server/Compose/device tests, capability advertised-not-verified/no automatic REPORT probe; fallback limited to unsupported protocols/token/response/404 cases (hard 401, non-token 403, 429, 5xx, network/I/O surface as normal sync errors); unknown capability attempts REPORT/token while advertised false skips; clean fallback/removal confirmation rebuilds baseline with fresh token atomically while abnormal runs retain old state/token; tokens/paths not logged/shared/archived; no live compliant RFC 6578 server verified (rclone lacks REPORT; dedicated env absent skips; MockWebServer/raw OkHttp/fakes primary); `LiveSyncCollectionTest` is smoke only/not compliance proof/only unchanged `SyncLevel.ONE`; no Compose/device UI tests; capability advertised-not-verified/no automatic REPORT probe/no capability verification; quota/lock/checksum capability lines unchanged; share/copy sanitized booleans/static only no URLs/tokens/paths/credentials; default off preserves old behavior. Delta P2 copy precision notes: summary unqualified automatic fallback, 507-limit nuance, inspector row wording comments.
- **Historical DAV-02 S5 opt-in engine flow (v0.8 Phase 8o, partial S1–S5; default opt-in off)**: no visible toggle/help text/server capability wording then (S6 delivered in Phase 8p above); no live compliant RFC 6578 server verified (rclone lacks REPORT; MockWebServer/fakes only); `origin` derived internally (engine passes null); conflict resolution remains full PROPFIND; REPORT/token cancellation predicate-only cannot interrupt a blocked socket mid-call (call cancel/thread interrupt abort in-flight; documented); capability explicitly false profiles full-listing + old state retained; clean fallback/removal confirmation rebuilds reconciled baseline with fresh token and commits atomically with records, abnormal paused/cancelled/error/safety-blocked/commit-mismatch/token-unavailable retain old state/token; fallback/confirmation abnormal retention not individually parameterized in tests; no Compose/device tests; tokens/paths not in logs/debug/share/archive, ConfigArchive excludes listing state; delta P2 notes `fetchSyncToken` KDoc 403/auth wording + missing cancellation cross-reference, token text-length branch reachability.
- **Remote content verification (v0.8 Phase 8h SYNC-02)**: opt-in global toggle only (`verifyRemoteContent=false`; owner decision pending if a per-rule override/default change is wanted); no per-rule override/not `RuleIdentity`; corrupt persisted non-boolean fails closed false preserving other settings; ConfigArchive strict bool/old archives decode false/schema v1 older strict readers reject new archives because `verifyRemoteContent` is always emitted (new readers decode old archives as false); encrypted verification always requires a streaming GET and streaming decrypt to a plaintext hasher (no plaintext temp); destructive verification requires recorded `localHash` (legacy/missing records fail closed block destructive ops when enabled); BASELINE mismatch becomes an unresolved protected conflict with no baseline record and no keep-both conflict copy/CONFLICT phase (resolvable via existing `resolveConflicts`); explicit conflict resolution, trash-retention sweeps and keep-both conflict-copy normal uploads intentionally bypass verification; verification GET has a single attempt with no engine retry/backoff loop (shared client transport behavior applies), cancellation is cooperative per read, pause waits for the in-flight verification GET/hash/decrypt before the next safe boundary; extra network/IO cost opt-in; response `Digest` arrives with GET and cannot avoid GET; no Compose/device tests. Final quick-delta P2 notes: `markPaused` partial-bytes direct-use/pre-existing, direct `TransferProgressTracker` test throttle interval.
- **Local hash cache & progressive hashing (v0.8 Phase 8g SYNC-01/ARCH-04)**: opt-in default OFF (`localHashCacheEnabled=false`; owner decision pending on default/UI wording); entries retained while disabled until cleared/evicted/import/rule/profile changes; same-size+same-mtime stale-hash risk is inherent heuristic behaviour (strict `verifyContents` users should keep it off/clear; destructive replace/delete/expiry/post-download/restore guards read fresh); fixed caps (20k/rule, 50k total, 8 MiB UTF-8) and checkpoint cadence; hashing progress reuses the `SCANNING` phase; no per-rule toggle; cache excluded from ConfigArchive/backups/debug/diagnostics/share; archive payload schema remains v1 so older strict readers reject new archives because `localHashCacheEnabled` is always emitted (new readers decode old archives); Store validates scope only on update (other cache operations are atomic with corrupt backup); no cross-run background worker beyond inline checkpoints; no Compose/device instrumentation tests.
- **Historical DAV-02 S2 sync listing state (v0.8 Phase 8f Partial S1+S2; superseded for S3/S4 by Phases 8k/8l limitations above)**: pure module only — default unused, zero behavior change, no engine/state/UI/client wiring; S3 store excluded from ConfigArchive/backups/share and must clear on rule delete/profile account change/identity change/import/toggle-off, atomic state+token+records commit only after record merge/safety with identity recheck, pending removals result markers only not persisted (old state/token remains so removals replay); S5 must do token-first full PROPFIND baseline (capture token before authoritative complete listing), pass account binding/identity/expected guards (optional guards must be passed by adapter; `expectedRequestToken` compared to stored state token not sent token), href/requestPath cross-checks remain S1/caller-owned, apply filters/reserved-name/encryption mapping when constructing engine `RemoteListing`, notes from malformed checksum count, use policy/pager/HTTP classification without masking auth errors/full confirmation/safety before commit/never derive remote deletes from REPORT; opaque tokens cannot be ordered so only equal replay is detectable, bounded by 24 h/50 reports/7 d/clock rollback full reconciliation; schema v1 no legacy v0 (missing/corrupt/unknown version → full PROPFIND); unknown JSON fields tolerated; `responseFallbackReason` does not simulate maxFiles/malformed-entry path checks (callers must check merge result); no Android/device tests; P2 notes `responseFallbackReason` KDoc overclaims vs maxFiles/malformed-entry validation and 100k exact acceptance boundary test missing.
- **Resume sidecars (v0.8 Phase 8d SYNC-03)**: best-effort tamper-evidence only (a local attacker with app-private access plus app Keystore/process access can forge sidecars; no device-backed HMAC); sidecar rewrite is in-place/non-atomic so torn writes are detected via HMAC/structure but not prevented; resume is disabled fail-safe (full redownload) if the key provider is absent or Keystore/prefs fail; no sidecar/key support in ConfigArchive/backups; pure JVM helpers + engine fail-closed tests only (no Android/device instrumentation for `AndroidResumeKeyProvider`); its process-wide lock is process-local not cross-process; cached key is not invalidated after runtime wipe/corruption until process restart (next start fails safe); lazy `wa` open zero-byte mtime edge; sidecar codec accepts weak ETags while the engine enforces strong-ETag resume eligibility; unencrypted partial plaintext may persist locally up to 7 days after cancellation/network failure.
- **DAV protocol conformance tests (v0.8 Phase 8e QA-03)**: partial PUT/chunk container not implemented/not covered; REPORT transport/token store/paging/engine fallback not implemented (raw OkHttp + direct parser tests only); L1 lock unwired (no WebDavClient LOCK/UNLOCK workflow); existing suites remain primary for exhaustive caps/fuzz/engine flows; moderate overlap with existing coverage; intentional strict fail-closed RFC literal decisions (RFC 6578 §3.8/§3.9 literal examples omit requested `resourcetype` → `MISSING_RESOURCETYPE`; RFC 4918 §10.4.9 weak ETag with spaces rejected by RFC 9110 `etagc`; §9.8.8/§9.9.6 empty `lock-token-submitted` rejected per §16 `(href+)`; sync-token `#` rejected; rclone numeric tokens rejected; `Second-0` rejected stricter than ABNF).
- **Local observability (v0.8 Phase 8c)**: transfer diagnostics are local-only and bounded (50/run, 100 global; logs stay capped 200); failed-attempt bytes are excluded; expiry sweeps and user conflict resolution are not individual diagnostics; cancellation before/outside a rule may lack a history entry; repeated deferrals with changed reason or a real run append rows (identical same-rule/reason deferrals coalesce); a batch with diagnostics but no history metric drops global-cap eviction counts; OkHttp-internal transparent retries are not counted; encrypted unknown-size wire bytes are `-1` (plain unknown uses plaintext); no archive retention/import of metrics/diagnostics; debug bundle includes redacted observability only when present and stays within the staged 128 KiB cap; corrupt persisted enum-like values render as `UNKNOWN`; no Compose/device tests. Debug-bundle legacy/empty output shape is unchanged.
- **DAV-02 sync-collection (v0.8 Phase 8c Partial S1)**: pure protocol builder/parser only — default unused, zero behavior change, no `WebDavClient`/`RemoteApi` REPORT transport/retry/MockWebServer matrix (S4), no token/snapshot store/merge/reconciliation (S2/S3), no engine opt-in/fallback/safety wiring (S5), removed collections are reported only (no remote delete synthesis/descendant expansion), callers must pass origin + apply SafetyPaths/rule-root, no sync-token logging/redaction integration, parser cannot prove server completeness on initial reports, `ctag` removed (non-standard), intentionally strict fail-closed shapes (multi-href responses, query/fragment hrefs, token `#`, padded token/href, non-declaration PIs). Owner decisions pending on opt-in exposure/fallback/removal confirmation/staleness/token persistence.
- **DAV-07 locking (v0.8 Phases 8c L1 + 8s L2, Research — advisory capability layer only)**: RFC 4918 LOCK/UNLOCK primitives plus persisted tri-state lock capability reporting/probe fallback/UI share are delivered, but locking is advisory only (RFC 4918 §7.2) and **not used by the sync engine** — no engine lock acquisition, client LOCK/UNLOCK, rule opt-in toggle, lease persistence, active lock details, or shared/collection locks; engine coordination remains research/deferred owner go/no-go; no live compliant lock server verified (rclone v1.76.1 LOCK is non-compliant: bare numeric tokens, 404 lockdiscovery, 201 on existing LOCK, strictly rejected); advertised-vs-verified capability is fail-safe; compatibility fallback leaves strict lock fields unknown; if engine locking is ever approved, file Depth-0 exclusive only, never lock unmapped/root/collection, keep ETag `If-Match`, abort on 423/412/409/auth/noncompliance/lost lock, UNLOCK in finally, no auto-retry LOCK; multistatus matching is exact validated href equality. Owner decisions pending on engine go/no-go/noncompliant policy/UI visibility/templates (`REVIEW.md` §§34, 51).
- **Bandwidth limits (v0.8 Phase 8b)**: rules remain sequential (no cross-rule concurrency; fresh limiters per rule run); pause/cancel on an in-flight upload finishes the current PUT at link speed before stopping at the next safe file boundary (no partial remote overwrite); network profile is sampled once per run so a mid-run Wi-Fi→mobile handoff keeps sampled limits until the next run; corrupt persisted bandwidth values fail open to unlimited/inherit; schedules/conditions gate runs (no separate bandwidth schedule/window); no Compose/instrumented UI tests. Delta P2 doc note: `sync/Bandwidth.kt:45` KDoc still labels the `cancelled` predicate “test-only” though production download hard-cancel uses it (`WebDavClient.kt:227`).
- **Quota/checksum/presets (v0.8 Phase 1)**: quota has no Depth-1 fallback, cross-rule cache, periodic refresh/stale-race protection, or corrupt-remote rollback; 206 partial response `Digest` is ignored (range-only; listing checksum still applies); checksum verification supports standard `getcontentmd5`/`Digest`/`checksum` properties only (no vendor Nextcloud/ownCloud props; capability fields stay unknown; legacy APIs unchanged; corrupt remote not auto-deleted; marker resolution requires explicit conflict resolution/transfer; streaming verify cancellation limit); presets never auto-apply, never rewrite rules, have no Compose instrumentation tests, and disabling Depth-0 stat retains a documented same-size remote edit window before next listing (fail-closed pre-mutation unless weak compat on).
- **Performance/fuzz harness (v0.8 Phase 1)**: perf report parsing is formatter-sensitive and report writing non-atomic; some `perf-harness.sh` flags have no self-tests; no PBKDF2 benchmark/fuzz; fuzz tests use a wall-clock assertion, share filter reference methods, and do not yet cover sidecar/chunk manifests, conflict policy matrix, version rotation, or KeyStore crypto.
- **ETag propagation safety**: edit/delete propagation uses `If-Match`
  ETags (and changed-ETag detection against the recorded baseline); a
  transport 412 always stops without overwriting. With **Propagate edits**
  on, a baseline ETag mismatch is treated as a remote-side edit: two-way and
  download-only rules auto-download it when local is provably unchanged
  (known size ≥ 0, both local mtimes > 0, same size + mtime; old local to
  trash, baseline updated), while both-changed, upload-only remote-only,
  download-only local-only, and unknown/0 local metadata stay conservative
  conflicts. Deletion propagation always refuses to delete remote copies
  when the remote ETag changed. Failed/conflicted paths keep their prior
  ETag/mtime baseline (only non-protected existing records are refreshed), so
  retries and persistent conflicts behave conservatively across runs.
  Replace downloads (including keep-both canonical restores) confirm the local
  snapshot by matching local SHA-256 hash or, without a hash, require known
  local size ≥ 0 and mtime > 0; hash mismatch/unreadable or missing metadata
  aborts safely before backup, while a hash match succeeds even when provider
  metadata is unknown. Weak/malformed ETags are never sent as `If-Match`.
  Default mode fails closed: replace-upload falls back to trash+create only
  after a confirmed Depth-0 stat re-probe; replace-download does a fresh GET
  without `If-Match`/`If-Range` but requires a compatible 200/206 response
  ETag against the listing ETag (malformed listing ETag fails closed); MOVE
  without `If-Match` re-probes stat. Definite size/mtime mismatches always
  abort (never masked by a weak/matching/malformed/missing ETag). Opt-in
  **Allow weak/missing ETag servers** (`allowWeakServerEtags`, default false,
  not identity) allows unconfirmable pre-mutation checks (stat exception/null,
  unknown size, missing mtime, missing/malformed ETag) to proceed through the
  existing trash-backed paths with a logged compatibility note, and lets
  replace downloads with weak/missing/malformed/unusable listing ETags pass
  `expectedEtag = null` with the local snapshot/hash guard, verified temp and
  local trash backup still active; strong ETags keep `If-Match`/`If-Range`
  and strict validation. Residual compat risks: stat exceptions/timeouts or
  missing metadata proceed only when opted in; trash retention limits recovery
  of replaced/deleted copies; stat→MOVE/PUT remains non-atomic; malformed
  listing ETag is treated as no ETag only in compat mode; old copies still go
  to trash. A once-per-listing diagnostic warns and `resolveConflicts`
  surfaces listing/compat notes (failure IOException and success log entry).
  Uploads capture a best-effort post-upload
  baseline via Depth-0 PROPFIND `stat`; if `stat` is unavailable the baseline
  stays unknown until the next listing merge, so a same-size edit can go
  undetected until then. By default (Verify file contents off), local-only
  same-size/same-mtime edits with remote unchanged are still invisible to the
  planner, but destructive paths (replace download, delete-local propagation,
  expiry, keep-both restore) are hash-guarded; the local edit is not
  proactively uploaded until metadata or remote changes or a transfer occurs.
  With opt-in **Verify file contents** + **Propagate edits**, extension-visible
  local files are hashed each sync (extra battery/IO) and hash mismatches become
  local-side changes (two-way/upload-only replace upload, download-only/both
  changed conflict); legacy migration still hashes a pre-existing same-size+mtime
  edit as baseline on first run (laundering), and verifyContents does not fix
  that. Download-temp hash failure aborts fail-closed before backup/promote
  (temp cleaned, old local/baseline preserved, no record); ambiguous PUT
  recovery requires the captured uploaded-byte digest, otherwise fails closed
  (`cannot confirm uploaded content hash after recovery`) and the next run
  creates a `BASELINE` record; no post-PUT live re-read. Residual caveat:
  spooled digest is computed before the PUT, so recovery can still accept a
  pre-existing same-size object if the request was never sent (digest present).
  Other limitations: matching both-present files not yet tracked get a one-time
  `BASELINE` record (hash cost even when verifyContents is off; `syncedAt = now`
  starts/resets their delete-after-sync timer); a baseline snapshots metadata
  plus the local hash without proving remote bytes equal local bytes — a
  same-size create-both or post-ambiguous-recovery pair with differing bytes
  can be recorded as synced (later local deletion with deletion propagation
  could move the remote copy to trash), an accepted baseline consequence;
  blank-ETag stat fallback is size-only when listing
  mtime is unknown; weak/missing ETag stat re-probe has a residual non-atomic
  race; empty quoted ETags are rejected strictly; servers that list a weak ETag
  but omit/alter it on GET fail replace downloads safely (response ETag
  required); expiry hash keep-skip may repeat until resolved; narrow
  backup→promote TOCTOU remains after the pre-backup check. Older records or
  servers without ETag/last-modified have no metadata baseline; legacy
  null-hash records keep metadata fallback until migrated/transferred.
- By default sync is missing-files only. Opt-in **Propagate edits** applies
  one-sided edits when the other side is unchanged since the last sync:
  remote-only edits auto-download in two-way/download-only rules (local
  unchanged, old local to trash), local-only edits replace the upload except
  in download-only rules, and two-sided edits stay conflicts. Opt-in
  **Propagate deletions & renames** moves unchanged copies on the other side
  to trash (direction-aware for one-way rules: upload-only never
  deletes/replaces local files, download-only never mutates remote or
  creates `.wds-trash`), while edits win over deletions and a changed remote
  ETag still blocks remote deletion. Conflicts are listed in Logs with
  local/remote sizes for manual review (Keep local / Keep remote, or opt-in
  keep-both copies for two-way rules only); there is no automatic newer-wins
  policy.
- Coarse/same-size/same-mtime local edits may go undetected when no ETag
  baseline is known (or a local edit keeps the same known size+mtime); with
  default settings the old local copy is preserved in `.wds-trash-*` when
  replaced and hash-guarded destructive paths keep it, but the edit is not
  proactively uploaded until metadata/remote change/transfer. Enabling
  **Verify file contents** with **Propagate edits** detects such edits for
  extension-visible local files at extra hashing battery/IO cost; legacy
  migration laundering still applies on first run. Renames are treated as
  delete + new file, so an old remote copy is moved to trash and orphaned if
  the new name cannot be uploaded.
- Local folders are chosen with the Android folder picker (SAF) — there is
  no typing `/sdcard/...` paths. Read-only picks can still be used for
  download-only rules; uploads need write access.
- Encrypted rules: file names and folder names are visible unless **Hide
  file names** / **Hide folder names** are enabled; without **Pad encrypted
  sizes**, plaintext lengths are still inferable from the `.enc` size. Size
  padding only hides the exact size when it succeeds: unknown or oversized
  files upload unpadded (WDS3) and log a padding-skipped note. Non-`.enc`
  remote files in an encrypted rule's directory are ignored and reported,
  not shown as conflicts. Encrypted folder/file size and name flags require
  an updated app on all devices; legacy WDS3/WDS2 files and plaintext
  folders remain readable. Legacy plaintext folders are reused for new files
  in that folder (the mixed tree is documented behaviour). Folder-token
  validation covers only directories needed by visible planned
  uploads/replacements/two-way conflict copies (unrelated/excluded folders
  do not fail the run); a too-long planned upload fails before MKCOL/PUT.
  Wrong/unreadable tokens and tokens longer than 240 characters fail with an
  error and never fall back to plaintext. The rule's remote root folder
  stays plaintext; turning off file-name hiding exposes `wds1-*` token files
  as literal names and resets sync records.
- Large encrypted uploads spool to the app cache directory before sending.
- Downloads are bounded against misbehaving servers: files larger than
  8 GiB are rejected (exactly 8 GiB is the boundary), known remote sizes are
  capped at the listed size, and files whose size the server omits
  (`getcontentlength` missing) are capped at 512 MiB (Nextcloud reports
  sizes; ranged 206 totals also enforce the cap). Range resume uses strong
  ETags only (up to 4 attempts within a run), validates 206/conditional-200
  response ETags strictly, and restarts from zero when the server returns
  200/ignores Range or the provider cannot append. Cross-run resume is
  limited to strong quoted ETags plus known listing size ≥ 0 and since v0.8
  Phase 8d (SYNC-03) stores a strict authenticated visible v2 sidecar
  (expected wire size, exact received bytes, base64url strong ETag, encryption
  flag, full SHA-256 received wire prefix digest, 128-bit profile-bound
  binding, HMAC-SHA256 tag, ≤2048 bytes; no plaintext names/content) beside a
  stable `.wds-part-<key>` temp; weak/missing ETags or unknown size get
  within-run resume only. Legacy v1/unauthenticated pairs are rejected and
  full-redownloaded. Unencrypted partial plaintext may persist locally up to
  7 days after cancellation/network failure (privacy note); pairs are
  discarded on invalid/mismatched metadata, tamper/forged/legacy sidecar,
  412/final 416/4xx, size/cap/decrypt/hash/target failures, or after 7 days,
  and 1-hour orphan sweeps clean residue. Replacing
  an existing local file (edit propagation/conflict restore) moves the old
  file to local trash (verified copy fallback requires known source size and
  hash-verifies source/copy) and promotes the verified temp by rename or
  verified copy (name/size/hash checks). Promote failure deletes only the
  created target and restores the backup (rename or verified copy-back;
  NonCancellable during cancellation), otherwise the old file stays safely in
  local trash with its name in the error message; unknown-size backup still
  fails closed. Non-atomic crash window: killing the process mid-copy can
  leave a partial target plus the backup in trash (next sync handles/recover
  manually).
- Uploads are plain `PUT`s (no Nextcloud chunked-upload API, no resumable
  uploads / generic WebDAV chunking); a failed large upload restarts from
  zero on the next run. Ambiguous PUT responses get one safe HEAD-based
  recovery attempt; recovery requires the captured uploaded-byte digest
  (missing digest fails closed and the next run creates a `BASELINE` record).
  Spooled digests are computed before the PUT, so recovery can still accept a
  pre-existing same-size object if the request was never sent (digest present).
- Trash retention sweeps are best-effort and bounded per run (remote sweep
  capped per run, local sweep caps visits/entries/depth); failures never
  fail sync but may leave old trash entries for a later run. Retention is
  shared per trash location using the maximum days of enabled sibling rules
  (any 0 = keep forever disables sweeping there), and only engine-stamped
  entries are swept (no mtime fallback; arbitrary files in `.wds-trash*` are
  left untouched). Delete-after-sync expiry still deletes the local copy
  directly (after its safety checks); it is intentionally not trashed.
  Remote trash basenames are hidden under any encrypted rule (token when
  file-name hiding is on, random hex for content-only/folder-name-only
  encryption) so the shared remote trash does not leak plaintext names; local
  `.wds-trash-<UTC>-<name>` siblings remain plaintext on the device.
- **A file that is in conflict, or whose remote copy is missing/unconfirmed,
  is never expired/deleted; the log explains why.**
- Manual "Sync now" and periodic runs are best-effort background work:
  exempt the app from battery optimisation for reliable scheduled runs.
- Hidden files are skipped by default; enable "Include hidden files" per
  rule.
- No Nextcloud-specific protocols are implemented (no OAuth login flow, no
  chunked-upload API endpoints); Nextcloud guidance is shown only as help
  text.
- Encrypted folder names require the updated app and a matching passphrase
  on every device; disabling folder-name hiding exposes existing token
  folders under their encrypted names. Turning off size padding later makes
  existing WDS4 files show up as conflicts.
- **TLS/proxy/transport limits (v0.7 Phase 1)**: custom CA is added to system
  trust (a pinned leaf overrides the CA); hostname verification is always on;
  TLS version hints are not implemented; PKCS#12 client-certificate Keystore
  entries are device-bound and must be re-imported after backup/restore or
  device change; certificate expiry warnings are informational UI only for
  custom CA/client cert (pinned SHA-256 fingerprint only is UNKNOWN/no warning;
  rotation remains manual via import/replace/remove; no push/automated
  rotation).
  Proxy is per-profile only (no global proxy or PAC); SOCKS username/password
  fields are stored but OkHttp does not support SOCKS authentication; proxy
  authentication is HTTP Basic on 407 only. Clearing the proxy username clears
  the proxy password. There is no keep-alive tuning. If a server silently
  ignores `Expect: 100-continue`, OkHttp may wait up to the read timeout for a
  `100 Continue`; a `417` is retried once without `Expect`. Automatic retries
  use at most a 2 s sleep even for longer `Retry-After` values.
- **Capability-probe limits (v0.7 Phase 1 + Phase 5)**: the probe does not
  deep-test csync, checksum properties or partial PUT (unknown fields remain
  null, no unsafe trial); `sync-collection` support is only what the server
  advertises; the probe does not issue REPORT and capability is advertised-not-
  verified (no capability verification). DAV-02 S1–S6 protocol/store/REPORT
  transport/engine opt-in flow/experimental UI/help/capability wording (default
  off) are delivered; the probe does not issue REPORT; `sync-collection`
  advertised/not-advertised report lines and recommendations align with the
  per-rule opt-in, while share/copy stays sanitized static booleans only;
  DAV-07 L1 lock primitives + Phase 8s L2 advisory lock capability layer are
  delivered (tri-state lock booleans/derived fail-closed coordination, sanitized
  “Locking (advisory)” report/share/UI section, probe `<lockdiscovery/>` without
  LOCK/tokens and legacy body fallback), but locking is advisory only and not
  used by the sync engine; engine coordination go/no-go remains pending and no
  live compliant lock server is verified.
  Pure share/copy helpers are strict allowlisted/
  redacted (no credentials/URLs/usernames, STRICT redaction, Unicode bidi/
  format stripping BMP); Phase 8 wires them into Copy/Share buttons in
  `CapabilityReportDialog`; no
  Compose instrumentation tests; share-failure clipboard fallback error-color
  P2; supplementary Unicode Cf tag controls are not stripped by the share
  control stripper; empty entity-tag strictness is documented/intentional. Capability-aware behavior
  is limited to recommendations (no automatic fallbacks/presets). The
  Trust-server-certificate fetch temporarily disables trust and hostname
  checks only to display the fingerprint and sends no server credentials.
- **Schedule/condition/reliability limits (v0.7 Phase 3)**: schedule preview
  and periodic ticks are approximate (WorkManager/Doze may delay; min 15 min
  periodic interval; cron minute precision best-effort); no exact alarms or
  watchdog; no visual cron/window picker, drag-drop, overlap/diff preview;
  same-day time windows only (split overnight ranges); no trigger field and
  manual runs reset cadence; invalid schedules are not scheduled, block save
  in validation and produce no DEFERRED logs/retry; routine states
  (NOT_DUE/MANUAL_ONLY/SCHEDULE_WINDOW/SCHEDULE_WEEKDAY/SKIP_RECENT/
  INVALID_SCHEDULE) are non-deferral success. Conditions: no per-network
  profiles; minimum speed uses nominal downstream link kbps and unknown/0
  never defers; USB transport API 31+, thermal API 29+ (MODERATE threshold);
  VPN over an allowed Wi-Fi SSID may fail closed if `wifiName` is
  unavailable (on-device untested); conflicting snapshot fields are
  conservative; corrupt servers/logs still reschedule; startup self-heal has
  corruptKeys caveat; onboarding is limited to the battery-optimization card
  and Doze guidance.
- **Security/privacy limits (v0.7 Phase 3c + Phase 4/4b)**: app lock uses only
  the device screen credential (no in-app PIN, no androidx.biometric prompt
  library); no lockout policy/per-profile audit, no notification/widget gating,
  and Intent/Keyguard/screen-off/SAF wiring is compile/inspection-only (no
  Compose/device instrumentation tests). Persisted invalid timeout/flags are
  normalized safely on decode; invalid programmatic/in-memory config fails
  closed with guidance and recovery via clearing app data/reinstalling/system
  settings. Log redaction applies to logs shown in the app and exported debug
  bundles; notifications hide rule names/paths/error text when “Hide
  notification content” is enabled in Settings (counts/status remain; setting
  wired in Phase 4b, default off, corrupt fail-closed). Redaction pseudonyms
  are 12-hex unkeyed SHA-256 (stable correlation with offline-dictionary risk
  documented); anchored path/URL tails cover up to 4 continuation tokens/2048
  URL chars, generic path span 512 chars, standalone filename max 2
  continuations/3 words with case guards; input 256 KiB/output 64 KiB;
  conservative over-redaction of path-like prose and partial hiding of long
  standalone spaced names are deliberate trade-offs; PATHS does not guarantee
  rule/profile names stay visible (segments/descriptors may be hidden) and
  arbitrary extensionless folder/display names are only hidden when known
  from state; occupied over-bound conflict chunks in prepared redaction are
  privacy-covering but cost scales (UI context includes all state log
  conflicts, normally one pass); sync metrics/structured transfer events are
  not implemented. Debug bundle export has no import/archive/retention UI
  (existing Store 200-log cap), pending export state is in-memory only (not
  process-death durable), and `SyncViewModel.consumeMessage` has no direct
  unit test (UI wiring/clear helper tested).
- **Phase 8 limits**: certificate expiry warnings are informational only for custom CA bundles/client cert chains parsed in UI (pinned SHA-256 fingerprint only → UNKNOWN no warning, no push notification/automated rotation; rotation remains manual import/replace/remove); EXPIRING_SOON uses error red styling; stale CA warning may linger briefly when the same profile's CA changes because server cards reparse in LazyColumn on dispose/re-entry without a session cache; `CertExpiryUi` direct huge-input size cap is applied after trim/isBlank (App paths bounded); capability report share failure copies to clipboard but is marked with error color; no Compose/device instrumentation tests for warnings, clipboard, share chooser, liveRegion feedback or Activity-context flag handling. P2 notes `REVIEW.md` §29.
- **Phase 7 limits (historical)**: MediaStore camera backup — no device/instrumented
  MediaStore tests (pure JVM layout/permission/fake-FS only; instrumented APK
  compiled), Android 14 partial media selection unsupported for sync,
  `RecoverableSecurityException`/ownership consent flow not implemented (fails
  safely with clear message), API<29 writes/downloads unsupported (upload-only/
  SAF guidance, no `WRITE_EXTERNAL_STORAGE`), allowed top-level dirs limited
  to DCIM/Pictures/Movies/Download, 50k per-collection cap with clear overflow
  error, cross-rule SAF↔MediaStore overlap not auto-detected, MediaStore
  expiry conservatively skipped while any other enabled rule exists, hash
  dedupe local-within-run only (no cross-run or remote hash dedupe; skipped
  duplicates are unrecorded and may be rehashed later if no record), legacy
  `DATA` deprecated. Release checklist — self-tests use stub binaries (no real
  GitHub Actions/Gradle), checksum filename alias `app-release.apk` accepted
  for renamed APK, rollback covers only five `env.sh` vars + PATH, readiness
  diagnostics have no rclone log, parser has no nested block comments/triple
  quotes, ambient requires `JAVA_HOME`/java + `ANDROID_HOME` build-tools
  `aapt2` (and any set `WEBDAV_AAPT2_OVERRIDE` must exist), workflow skips
  live/APK signing. P2 notes `REVIEW.md` §§27–28.
- **Phase 6 limits**: AUTO-04/SEC-08 — signature permission only protects
  same-signer/privileged/granted apps; pre-Android14 sender package unresolved
  (manifest signature permission is the control; audit shows
  `permission-verified`/`unknown`); broadcast audit entries are unattributed
  (`ruleId=null`, target only in message); no app-level queue cap (bounded by
  WorkManager/system storage); 5s enqueue timeout can audit FAILED while the
  request may still run; `OPEN_RULE` background Activity launch best-effort.
  Plugin runtime — opt-in default off; any installed app can replay an
  approved configured bundle (including confirmed bypass) while enabled;
  denial audit cooldown is process-local/injectable clock; approvals clear on
  disable/import best-effort outside the atomic import transaction (shared
  prefs apply); import warning is on the production merge path/direct helper
  while core `ConfigArchive` APIs remain unsanitized outside the UI wrapper.
  Deep links — pending confirmation/event is saved-state only; process death/
  task clear loses it; navigation/invalid links/plugin editor interactions
  are not audited. UI/receiver/WorkManager wiring is pure-JVM/helper tested
  only (no Compose/Android instrumentation); P2 notes `REVIEW.md` §26. Main
  live-rclone verification on `2aaee30` passed
  (`/tmp/opencode/v07-phase6-live.log`, `EXIT:0`): 1234 total = 1233 passed +
  1 rclone skip, 62 suites.
- **Phase 5 limits**: safety brakes — trash-retention sweep and explicit
  per-path resolveConflicts are excluded; multi-rule runs stop at first
  blocked rule and show only its files/reason; no mass-rename brake or
  dry-run preview; approval replay registry process-local bounded 128
  evict-oldest; tiny/legal deletes unaffected. Rule-root protection — opaque
  SAF provider cannot verify path hierarchy; engine temp cleanup deferred on
  block; corrupt per-rule overrides fail safe. DAV conditionals/COPY/429 —
  exposed APIs/hooks not auto-wired into `SyncEngine`/locks (DAV-07)/rename/
  mirror; COPY unused by engine; cooldown per-client/process memory no
  persistence/reset API; sync-collection advertised-only; tests adapted not
  weakened. DAV-01 — share/copy helpers wired into report dialog in Phase 8 (Phase 5
  pure-helper limitation removed); partial PUT/digest unknown; no REPORT
  trial; supplementary Unicode Cf tag controls not stripped by share stripper. P2 notes `REVIEW.md` §§24–25.
  Main live-rclone verification on `436c9e4` passed
  (`/tmp/opencode/v07-phase5-live.log`, `EXIT:0`): 1208 total = 1207 passed
  + 1 rclone skip, 61 suites.
- **Historical Phase 4b limits**: transfer/notification/dashboard UI — `ActiveTransfer`
  hub/pause state process-local with no process-death recovery (paused card is
  lost on process death; paused notification remains), pause/cancel
  cooperative at file boundaries only (in-flight file finishes; no
  mid-PUT/GET abort), rules sequential, no per-file pause/individual-transfer
  control, per-rule result notifications app-level aggregate (per-rule
  grouping helpers implemented/tested but unused), Android receiver/worker/
  WorkManager integration pure-tested only (no Compose/device tests), UX-01
  dashboard is active-transfer only (not full historical queue/done/retry
  errors). SEC-02 backup UI — no backup scheduling/separate encryption
  settings, no interactive warning reconciliation, archive v1 only/no
  migration, excludes physical trash folders/sidecars/logs, Kotlin String
  passphrase/payload zeroization limitation, pending SAF/import state not
  process-death durable, final active-sync guard process-local/not
  cross-process, PBKDF2 mid-call non-abortable, Store single-transaction M3
  caveat. Automation contract — pure contract only, no manifest permission/
  protectionLevel decision/receiver/plugin activity/intent filters/deep-link UI
  handler/audit persistence/runtime wiring/confirmation enforcement/
  privileged allowlist binding. P2 notes `REVIEW.md` §§22–23. **Historical
  Phase 4 backend limits** (`5b1729a`): config archive was engine-only before
  Phase 4b UI; no per-rule result grouping; no full transfer queue UI;
  cancel active retry cooperative only; P2 notes `REVIEW.md` §20/§21. Main
  live-rclone verification on `198d28e` passed
  (`/tmp/opencode/v07-phase4b-live.log`, `EXIT:0`): 1124 total = 1123 passed +
  1 rclone skip, 56 suites.
- **Historical Phase 3 helper/P2 limits (v0.7 Phase 3)**: schedule/condition/
  reliability limits from Phase 3 remain (preview/ticks approximate/Doze, no
  visual schedule/window picker or drag-drop/overlap-diff preview, same-day
  windows only, no exact alarms/watchdog, speed nominal, VPN+SSID/thermal/
  USB/battery-optimization on-device untested); pure-helper UI tests only.
  Final-delta Phase 3 UI P2 notes (historical; verification complete, no
  P0/P1): `CronExpression` LRU eviction/concurrency not unit-tested (cache
  hit/trim tested); off-main UI coroutine cancellation not exercised by
  Compose/UI tests (safe by inspection); save status checks pending-cron
  before non-cron errors (field-level non-cron errors still immediate).
- **Advanced-filter limits (v0.7 Phase 2, historical)**: filters match file paths only and
  do not prune directories; overlap checks stay conservative for advanced
  filters (no false-negative relaxation, may still flag rules that advanced
  filters could make disjoint); regex/glob matching uses a deterministic
  character-access budget, not a hard timeout, so there is no absolute ReDoS
  guarantee; modified-date fields are validated text inputs, not date pickers;
  the filter tester models a single-side local path/size/date, not two-sided
  symmetric unencrypted remote metadata.
- **Template/health limits (v0.7 Phase 2)**: only built-in templates are
  available (custom saved templates are not persisted); templates never touch
  encryption, schedule, notifications, paths or server. Rule-health next-run
  wording is heuristic/approximate because WorkManager/Doze may delay runs;
  tracked totals are approximated for legacy/incomplete records; there is no
  storage/quota summary or quick-action toolbar. UI helper tests are pure JVM
  (no Compose/instrumented UI tests; `androidTest` compile-only), and Android
  `Store` persistence of `WorkerDeferrals` notices is not directly JVM-tested.
  `.wdsignore` (RULE-02) remains unimplemented; rich notifications (AUTO-07) have backend/worker plus Phase 4b active-transfer dashboard and notification privacy toggle (full historical queue/retry UI still pending).
  Final-delta P2 notes: persistent deferrals can emit up to `MAX_DEFERRALS`
  retries per period (30-min backoff, deliberate trade-off; could rotate the
  200-entry log cap); pre-existing manual/global scheduling edge is now
  reflected in UI wording (KDoc at `SyncPresentation.kt:304-305` is slightly
  broader than the global branch — known note).
- Instrumented `androidTest` tests compile in CI but are not executed on the
  build host/CI (no device/KVM); see TESTING.md for the on-device follow-up
  list.

## Install

Pre-built APKs are attached to [GitHub Releases](https://github.com/npnpatidar/webdav-sync/releases):

- **Release APK** (`webdav-sync-vX.Y.Z.apk`): signed with a private release
  key, R8-minified, for normal installs. Verify with the attached
  `SHA256SUMS` (`sha256sum -c SHA256SUMS`).
- **Debug APK** (CI artifact `webdav-sync-debug`): signed with the public
  debug key, for development only. Do not install it over a release build
  (different signer) and never put real credentials in debug builds.

The committed `apk-build/debug.keystore` is intentionally public and is
never used for release builds.

## Build

See [BUILDING.md](BUILDING.md). Quick version on a normal x86-64 host:

```sh
export ANDROID_HOME=/path/to/android-sdk   # platforms android-37.0, build-tools 37.0.0
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug \
  :app:assembleDebugAndroidTest
# APK: app/build/outputs/apk/debug/app-debug.apk

# ARCH-07 deterministic performance harness (full or --quick; optional report)
scripts/perf-harness.sh --quick
scripts/perf-harness.sh --report /tmp/perf-report.txt
```

Release checklist (read-only; manual owner gate for commit/tag/push/sign/
publish):

```sh
# On a prepared host (ambient JAVA_HOME/ANDROID_HOME or validated apk-build/env.sh)
scripts/release-check.sh --tag v0.7.0 --apk app/build/outputs/apk/release/app-release.apk \
  --report release-check-report.txt

# Static checks only (skip Gradle/live/APK; relax version checks for dev)
scripts/release-check.sh --skip-gradle --skip-apk --skip-live --allow-unreleased \
  --report release-check-report.txt
scripts/release-check.sh --help

# Self-tests for the checklist scripts (stub binaries, 220 assertions)
scripts/release-check-test.sh
```

`--skip-build` reuses existing unit test XML; `--skip-live` skips rclone;
`--ambient-env`/`--no-project-env` forbid sourcing `apk-build/env.sh`;
`--skip-docs-version` overrides docs freshness; `--allow-unreleased` relaxes
version/tag/changelog/docs checks to warnings. The manual GitHub **Release
Check** workflow (`workflow_dispatch`) runs with `--ambient-env --skip-live
--skip-apk` and uploads the report artifact.

## Docs

- [REQUIREMENTS.md](REQUIREMENTS.md) — refined requirements
- [PLAN.md](PLAN.md) — architecture, review decisions, plan
- [TESTING.md](TESTING.md) — test matrix, live server suite, data-loss cases
- [BUILDING.md](BUILDING.md) — this machine's exact build path and signing
- [REVIEW.md](REVIEW.md) — consolidated reviews + resolution status
- [CHANGELOG.md](CHANGELOG.md) — release history
- [HANDOFF.md](HANDOFF.md) — detailed session handoff/onboarding

## Testing status

**2091 tests on v0.8 Phases 8s+8r current development (merged locally at `46d03f1`; unreleased, version still `0.7.0`/10; 102 suites)** —
**Combined live-rclone verification on merged `46d03f1` passed
(`/tmp/opencode/v08-phase2j-live.log`, `EXIT:0`, BUILD SUCCESSFUL): 2091 total = 2089 passed + 2
skipped, 0 failures/errors, 102 suites** (skipped = `LiveWebDavTest` precondition 4 pass +1 skip +
`LiveSyncCollectionTest` 1 skip dedicated env absent); lint debug+release clean (6
pre-existing hints); debug + androidTest APKs built; main XML total 350.68 s.
Worktrees: final L2 fix `4fb19eb` **101 suites/2022 total = 2016 passed + 6 skipped**
(`/tmp/opencode/v08-dav07-l2-fix.log`); final S3a `32ea1bc` **101 suites/2076 total = 2070 passed + 6 skipped**
(`/tmp/opencode/v08-xfer07-s3a-fix.log`). +84 tests/+2 suites vs base `1e3fa00` 2007/100 live
(2005 pass +2 skip): DAV-07 L2 +15/+1 — new `DavLockCapabilityTest` 13 (121.620 s),
`ConfigArchiveTest` 47→48 (51.989 s), `ServerSettingsUiHelpersTest` 15→16 (0.182 s);
XFER-07 S3a +69/+1 — new `TransferJournalEngineTest` 69 (3.384 s). Commits: DAV-07 L2
`d7fece3` feat + `4fb19eb` fix (merge `5c17762`); XFER-07 S3a `35602e9` feat +
`d31602a`/`32ea1bc` fixes (merge `46d03f1`); branch `feature/v1-webdav-sync` 7 commits
ahead of `origin/main` `1e3fa00`; docs pending commit/push/CI. Reviews: DAV-07 L2 3
specialist (spec/data-safety, implementation, tests/docs) no P0/P1 code; docs-accuracy
P1 documented; P2s fixed `4fb19eb`; delta no P0/P1 (minor P2 notes oversized isolated-root
probe test/non-retry redirect+cancel explicit matrix/legacyFallbackCode only when probe ok;
`REVIEW.md` §51). XFER-07 S3a 3 specialist (data-safety/design, implementation, tests/docs)
no P0; P1s/P2s fixed `d31602a`; local provider auto-rename P1 fixed `32ea1bc`; final quick
delta no P0/P1 (minor P2 notes sanitize backupRef before clear/K-Doc/coverage gaps/
DELETE_REMOTE transport failure FAILED not AMBIGUOUS but ref preserved; `REVIEW.md` §50).
Phase 8r/8s gaps: DAV-07 advisory lock capability only, no engine lock acquisition/client
LOCK-UNLOCK/rule opt-in/lease persistence/shared or collection locks/live compliant server,
advertised-vs-verified fail-safe, fallback leaves strict fields unknown, engine go/no-go
pending; XFER-07 S3a records/recovery-ready state only, no replay/reconciliation/S2
applyJournalCompletions merge yet (S3b), downloads/conflict-copy/restore/resolveConflicts/
temp-sidecar-spool cleanup/pendingCleanup not journaled (S4/S5), journal disabled default/
production wiring null, no recovery of INTERRUPTED/AMBIGUOUS/REMOTE_TRASHED yet,
pre-existing pending entries can block intents fail-closed until S3b, expiry N/A backupRef,
owner decisions pending production enablement/storage/retention/TTL/recovery UX and DAV-07
engine go/no-go/noncompliant policy/UI visibility/templates. Research docs
`/tmp/opencode/arch03-xfer01-research.md` (344 lines),
`/tmp/opencode/xfer07-research.md` (1381 lines),
`/tmp/opencode/dav02-dav07-research.md` (557 lines).

**Historical v0.8 Phase 8p: 1973 tests (merged locally at `22323f9`; unreleased, version still `0.7.0`/10; 99 suites)** —
**Combined live-rclone verification on merged `22323f9` passed
(`/tmp/opencode/v08-phase2h-live.log`, `EXIT:0`, BUILD SUCCESSFUL): 1973 total = 1971 passed + 2
skipped, 0 failures/errors, 99 suites** (skipped = `LiveWebDavTest` precondition 4 pass +1 skip +
`LiveSyncCollectionTest` 1 skip dedicated env absent); lint debug+release clean (6
pre-existing hints); debug + androidTest APKs built; main XML total 249.38 s.
Worktrees: final S6 fix `3375875` **99 suites/1973 total = 1967 passed + 6 skipped**
(`/tmp/opencode/v08-dav02-s6-fix.log`); initial S6 `83404fe` same test counts
(copy/doc changes only in fix).
+10 tests/+2 suites vs base `405ee98` 1963/97 live (1962 pass +1 skip): new
`SyncCollectionUiTest` 6 (0.002 s), new `LiveSyncCollectionTest` 1 skipped (0.006 s),
changed `ServerSettingsUiHelpersTest` 14→15 (+1, 0.255 s), `SyncPresentationTest`
29→30 (+1, 0.036 s), `SyncCollectionConformanceTest` 9→10 (+1, 0.452 s). Commits:
DAV-02 S6 `83404fe` feat + `3375875` fix, merge `22323f9`; branch
`feature/v1-webdav-sync` 3 commits ahead of `origin/main` `405ee98`; docs pending
commit/push/CI. Reviews: 3 specialist (UX/design/data-safety, implementation,
tests/docs) no P0/P1 code; P1 UX branch docs stale vs target `405ee98` resolved
by merge; P2 copy fixes `3375875`; deltas no P0/P1 (minor copy precision P2 notes;
`REVIEW.md` §48). Phase 8p gaps: experimental per-rule toggle default off
(`FolderRule.useSyncCollection=false`), owner decisions pending exposure/help/
trust/templates/fallback notes, fallback limited to unsupported protocols/token/
response/404 cases (hard 401/non-token 403/429/5xx/network/I/O surface as normal
sync errors), unknown capability attempts REPORT/token while advertised false
skips, no live compliant RFC 6578 server verified (rclone lacks REPORT; dedicated
env absent skips; MockWebServer/raw OkHttp/fakes only), `LiveSyncCollectionTest`
smoke only/not compliance proof/only unchanged `SyncLevel.ONE`, no Compose/device
UI tests, baseline rebuild vs abnormal old state retained, tokens/paths not in
logs/debug/share/archive, capability advertised-not-verified/no automatic REPORT
probe/no capability verification, default off preserves behavior, delta P2 copy
notes summary unqualified automatic fallback/507-limit nuance/inspector row wording.
Then-in-flight worktree ARCH-03 Slice B2 `v08-arch03-b2-fix` from `1843999`
(subsequently merged as Phase 8q `56f09c5`). Research docs
`/tmp/opencode/arch03-xfer01-research.md` (344 lines),
`/tmp/opencode/xfer07-research.md` (1381 lines),
`/tmp/opencode/dav02-dav07-research.md` (557 lines).

**Historical v0.8 Phase 8o: 1963 tests (merged locally at `0326321`; unreleased, version still `0.7.0`/10; 97 suites)** —
**Combined live-rclone verification on merged `0326321` passed
(`/tmp/opencode/v08-phase2g-live.log`, `EXIT:0`, BUILD SUCCESSFUL): 1963 total = 1962 passed + 1
rclone skip, 0 failures/errors, 97 suites**; lint debug+release clean (6
pre-existing hints); debug + androidTest APKs built; main XML total 253.13 s.
Worktrees: S5 fix `5bd017e` **97 suites/1963 total = 1958 passed + 5 skipped**
(`/tmp/opencode/v08-dav02-s5-fix.log`, XML 200.08 s); initial S5 `969670d`
**97/1953 (1948+5)** (`/tmp/opencode/v08-dav02-s5.log`).
+36 tests/+1 suite vs base `629a130` 1927/96 live: new `SyncCollectionEngineTest`
33 at 6.75 s; changed `SyncCollectionTest` 48→51 (+3) at 0.10 s; support
`EngineTestSupport.kt` changed (no count change). Commits: DAV-02 S5 `969670d`
feat + `5bd017e` fix, merge `0326321`; branch `feature/v1-webdav-sync` 3 commits
ahead of `origin/main` `629a130`; docs pending commit/push/CI. Reviews: 3 specialist
reviews no P0; P1s/P2s fixed `5bd017e`; deltas no P0/P1 (`REVIEW.md` §47).
Phase 8o gaps: no visible opt-in toggle/help text/server capability wording then
(S6 delivered in Phase 8p above), default opt-in off (`FolderRule.useSyncCollection=false`), no live compliant
RFC 6578 server verified (rclone lacks REPORT; MockWebServer/fakes only), origin
internally derived, conflict resolution full PROPFIND, REPORT/token cancellation
predicate-only mid-socket limitation, explicitly-false capability profiles
full-listing + old state retained, clean fallback/removal confirmation rebuilds
baseline with fresh token atomically with records, abnormal runs retain old
state/token, no remote delete synthesis/pending removals never persisted, tokens/paths
not in logs/debug/share/archive, fallback/confirmation abnormal retention not
individually parameterized in tests, no Compose/device tests. Then-in-flight
worktree DAV-02 Slice S6 `v08-dav02-s6` from `0326321` (subsequently merged as Phase 8p `22323f9`).

**Historical v0.8 Phases 8m/8n: 1927 tests on v0.8 Phases 8m/8n development (merged locally at `bc69a81`; unreleased, version still `0.7.0`/10; 96 suites)** —
**Combined live-rclone verification on merged `bc69a81` passed
(`/tmp/opencode/v08-phase2f-live.log`, `EXIT:0`, BUILD SUCCESSFUL): 1927 total = 1926 passed + 1
rclone skip, 0 failures/errors, 96 suites**; lint debug+release clean (6
pre-existing hints); debug + androidTest APKs built; main XML total 251.27 s.
Worktrees: ARCH-03 B1 fix `be482dc` **94 suites/1880 total = 1875 passed + 5 skipped**
(`/tmp/opencode/v08-arch03-b1-fix.log`); XFER-07 S2 final `fdcaeed`
**92/1874 (1869+5)** (`/tmp/opencode/v08-xfer07-s2-fix.log`).
+76 tests/+5 suites vs base `06ea828` 1851/91 live: ARCH-03 B1 +53/+4
(new `QuotaBudgetTest` 7 at 0.567 s, `HashCacheSessionTest` 12 at 0.130 s,
`RuleRecordCommitterTest` 15 at 0.067 s, `Arch03B1EquivalenceTest` 6 at 1.913 s;
changed `TransferDiagnosticsTest` 8→10 at 0.033 s, `TransferProgressTest`
17→27 at 0.055 s, `QuotaAndChecksumTest` 33→34 at 2.120 s); XFER-07 S2 +23/+1
(new `TransferJournalStoreIntegrationTest` 23 at 1.587 s). Commits: ARCH-03 B1
`61b9c70`/`be482dc` merge `7e02e47`; XFER-07 S2 `f4b28ca`/`d2e7b85`/`fdcaeed`
merge `bc69a81`; branch `feature/v1-webdav-sync` 7 commits ahead of
`origin/main` `06ea828`; docs pending commit/push/CI. Reviews: 3 specialist
reviews per group no P0; P1s/P2s fixed; deltas no P0/P1 (`REVIEW.md`
§§45–46). Phase 8m/8n gaps: ARCH-03 Slice A+B1 thread-safe support/wiring
only, Slice B2 stage extraction + RuleRecordCommitter wiring subsequently delivered in Phase 8q above, C/D v0.9,
workers stay 1/1/sequential/no settings/parallel/Models/UI changes, owner
decisions pending concurrency default 1/1 opt-in vs 2/2, global vs per-rule UI,
thermal/battery, failure policy CONTINUE, Digest/dispatcher clamp, archive
schema, parallel scope uploads/downloads vs deletes, AUTH breaker, cut A+B vs
C+D; XFER-07 S1+S2 no engine wiring/journal writes/recovery/UI/worker, S3–S6
remaining, single-process/no cross-process lock, InMemory parity limits, S3/S4
pass binding+generation+protected paths/trim after merge, Android device tests
absent. Then-in-flight unmerged worktree DAV-02 Slice S5 `v08-dav02-s5` from
`bc69a81` (engine sync-collection opt-in wiring; S6 UI after; subsequently merged
as Phase 8o `0326321` and in-flight worktree DAV-02 Slice S6 `v08-dav02-s6`). Research docs
`/tmp/opencode/arch03-xfer01-research.md` (344 lines),
`/tmp/opencode/xfer07-research.md` (1381 lines),
`/tmp/opencode/dav02-dav07-research.md` (557 lines).

**Historical v0.8 Phases 8i–8l: 1851 tests on v0.8 Phases 8i–8l development (merged locally at `906074b`; unreleased, version still `0.7.0`/10; 91 suites)** —
**Combined live-rclone verification on merged `906074b` passed
(`/tmp/opencode/v08-phase2e-live.log`, `EXIT:0`, BUILD SUCCESSFUL): 1851 total = 1850 passed + 1
rclone skip, 0 failures/errors, 91 suites**; lint debug+release clean (6
pre-existing hints); debug + androidTest APKs built; main XML total 246.33 s.
Worktrees: ARCH-03 A fix `5f7becc` **86 suites/1732 total = 1727 passed + 5 skipped**
(`/tmp/opencode/v08-arch03-a-fix.log`); XFER-07 S1 fix `4ea42f9`
**84/1706 (1701+5)** (`/tmp/opencode/v08-xfer07-s1-fix.log`); DAV-02 S3 fix
`0ce5d37` **84/1731 (1726+5)** (`/tmp/opencode/v08-dav02-s3-fix.log`); DAV-02 S4
fix `4427fee` **90/1827 (1822+5)** (`/tmp/opencode/v08-dav02-s4-fix.log`).
+144 tests/+8 suites vs Phase 8h base `3e5eb7f` 1707/83: ARCH-03 A +61/+4
(new `TransferJobGraphTest` 17 at 0.939 s, `PathLockRegistryTest` 8 at 0.196 s,
`TransferConcurrencyTest` 6 at 0.002 s, `JobSchedulerTest` 30 at 1.874 s);
XFER-07 S1 +35/+2 (new `TransferJournalTest` 22 at 0.989 s,
`TransferJournalStoreTest` 13 at 0.771 s); DAV-02 S3 +24/+1 (new
`SyncListingPersistenceTest` 21 at 8.479 s; changed `ConfigArchiveTest`
46→47 at 51.327 s, `DebugBundleExportTest` 11→12 at 1.120 s,
`WebDavUrlAndCodecTest` 34→35 at 0.032 s); DAV-02 S4 +24/+1 (new
`SyncCollectionClientTest` 24 at 4.010 s). Commits: ARCH-03 A
`d77d9ac`/`5f7becc` merge `637cf96`; XFER-07 S1 `8636c97`/`26505bd`/`682b90c`/
`4ea42f9` merge `5f46d49`; DAV-02 S3 `b43b7bd`/`0ce5d37` merge `f920339`;
DAV-02 S4 `4bcd74a`/`4427fee` merge `906074b`; branch `feature/v1-webdav-sync`
14 commits ahead of `origin/main` `3e5eb7f`; docs pending commit/push/CI.
Reviews: 3 specialist reviews per group no P0; P1s/P2s fixed; deltas no P0/P1
(`REVIEW.md` §§41–44). Phase 8i–8l gaps: ARCH-03 A primitives only/default
unused/unwired/zero behavior change; Slice B1 worktree `v08-arch03-b1` in
progress not merged (thread-safe engine support/wiring sequential unchanged,
no settings/parallel); owner decisions pending concurrency default 1/1 opt-in
vs 2/2, global vs per-rule UI, thermal/battery, failure policy CONTINUE,
Digest/dispatcher clamp, archive schema, parallel scope uploads/downloads vs
deletes, AUTH breaker, cut A+B vs C+D. XFER-07 S1 no engine/Store/UI/
ConfigArchive wiring, single-process, Android noBackup/backup exclusion
inspected not device-tested, protected-stage fail-closed-over-cap; S2–S6
remaining. DAV-02 S3 no engine REPORT wiring/opt-in UI, state device-local
excluded from ConfigArchive/backups/share, disable preserves/rejects late
writes, toggle-off clear S5/S6, path-case account binding documented, no
device tests. DAV-02 S4 REPORT transport exists but engine/token commit/UI/
opt-in absent and probe does not issue REPORT; no live compliant REPORT server
(rclone lacks REPORT); 404 S5 missing-root contract; paging bounds/repeated
token/removal confirmation/staleness/atomic commit/safety rollback S5; S6
live skip/stale conformance/UI switch; explicit origin override caller-trusted/
test-only; REPORT-only cancellation tiny non-REPORT delta; `Multistatus.toString`
static errorMessage. In-progress unmerged worktree ARCH-03 Slice B1
`v08-arch03-b1` from `f920339`. Research docs
`/tmp/opencode/arch03-xfer01-research.md` (344 lines),
`/tmp/opencode/xfer07-research.md` (1381 lines),
`/tmp/opencode/dav02-dav07-research.md` (557 lines).

**Historical Phase 8h: 1707 tests on v0.8 Phase 8h development (merged locally at `13e95a1`; unreleased, version still `0.7.0`/10; 83 suites)** —
**Main combined live-rclone verification on merged `13e95a1` passed
(`/tmp/opencode/v08-phase2d-live.log`, `EXIT:0`, BUILD SUCCESSFUL): 1707 total = 1706 passed + 1
rclone skip, 0 failures/errors, 83 suites**; lint debug+release clean (6
pre-existing hints); debug + androidTest APKs built. Worktree final
`/tmp/opencode/wt/v08-sync02-fix` `1f3d942` **1707 total = 1702 passed + 5 skipped, 83 suites**
(`/tmp/opencode/v08-sync02-fix.log`). +36 tests/+1 suite vs Phase 8f/8g base
`5606fbe` 1671/82: new `RemoteContentVerificationTest` 34 at 4.676 s;
changed `BandwidthTest` 33→34 (+1) at 2.077 s, `TransferProgressTest`
16→17 (+1) at 0.008 s. Main XML total 222.57 s. Commits since `5606fbe`:
`b1c0672` feat (`feat/v08-sync02`) + `25a9dd3` fix1 + `1f3d942` fix2
(`feat/v08-sync02-fix`), merge `13e95a1`; branch `feature/v1-webdav-sync` 4 commits
ahead of `origin/main` `5606fbe`; docs pending commit/push/CI. Reviews:
3 specialist reviews (data-safety/design, implementation, tests/docs) no P0/P1,
P2s fixed `25a9dd3`; delta no P0/P1 with P2s `completeFile(0L)` false
bytes/filesCompleted on pause/cancel and trust copy "Digest headers" inaccuracy
fixed `1f3d942` (`TransferProgressTracker.abandonFile()` + markPaused clears
active-file, used in destructive guard stops; corrected copy); final quick
delta no P0/P1 (P2 notes `markPaused` partial bytes direct-use/pre-existing,
direct tracker test throttle interval; `REVIEW.md` §40). Phase 8h gaps:
SYNC-02 global toggle only/no per-rule override/not `RuleIdentity`; encrypted
always streaming GET/decrypt; destructive requires recorded `localHash` (legacy
records block destructive when enabled); baseline mismatches no keep-both
conflict copies; explicit resolution/trash sweeps/conflict-copy normal uploads
unverified; verification GET single attempt/no engine retry loop; pause waits
for current verification operation; extra network/IO opt-in; response `Digest`
cannot avoid GET; no Compose/device tests; ConfigArchive schema v1 older strict
readers reject new archives because `verifyRemoteContent` always emitted (new
readers decode old as false). Reviews `REVIEW.md` §40.

**Historical Phase 8f/8g: 1671 tests on v0.8 Phase 8f/8g development (merged locally at `1d00641`; unreleased, version still `0.7.0`/10; 82 suites)** —
**Main combined live-rclone verification on merged `1d00641` passed
(`/tmp/opencode/v08-phase2c-live.log`, `EXIT:0`, BUILD SUCCESSFUL): 1671 total = 1670 passed + 1
rclone skip, 0 failures/errors, 82 suites**; lint debug+release clean (6
pre-existing hints); debug + androidTest APKs built. Worktrees: DAV-02 S2 final
`e383389` **1621 total = 1616 passed + 5 skipped, 80 suites**; SYNC-01/ARCH-04
final `8217cc1` **1634 total = 1629 passed + 5 skipped, 81 suites**. +87
tests/+3 suites vs Phase 8e base `09e2004` 1584/79: DAV-02 S2 +37/+1 (new
`SyncListingStateTest` 37 at 0.817 s); SYNC-01/ARCH-04 +50/+2 (new
`LocalHashCacheTest` 22 at 3.763 s, `HashCacheIntegrationTest` 27 at 11.71 s,
changed `TransferProgressTest` 15→16 (+1) at 0.012 s, support
`EngineTestSupport.kt`). Main XML total 215.31 s. Commits since `09e2004`:
DAV-02 S2 `21cef20` feat + `e383389` fix (merge `18036ef`); SYNC-01/ARCH-04
`b567dc8` feat + `69bb1f4` fix + `8217cc1` fix (merge `1d00641`, branch
`feat/v08-hashcache` from `6028808`); branch `feature/v1-webdav-sync` 7 commits
ahead of `origin/main` `09e2004`; docs pending commit/push/CI. Reviews:
DAV-02 S2 3 specialist reviews no P0/P1, P2s fixed `e383389`, delta no
P0/P1 (P2 notes `responseFallbackReason` KDoc overclaims vs maxFiles/malformed
entry validation; 100k exact acceptance boundary test missing; `REVIEW.md`
§38); SYNC-01/ARCH-04 3 specialist reviews no P0, two P1s (quadratic/repeated
full-cache rewrite checkpointing; legacy hash migration ignored pause/cancel
and never cleared hashing progress) + P2s fixed `69bb1f4`, delta P1 Store
decoded-cache seeded with pre-trim list fixed `8217cc1`, final delta
verification no P0/P1/P2 (P2 notes archive payload schema v1 forward-compat,
owner default/wording decision, no Compose/device tests; `REVIEW.md` §39).
Phase 8f/8g gaps: DAV-02 S2 pure module only/ default unused no engine/state/
UI/client wiring; S3 store excluded from ConfigArchive/backups/share and clear
rules, atomic state+token+records commit with identity recheck, pending
removals markers not persisted; S5 token-first baseline/guards/href-path
cross-check/mapping/HTTP classification/never derive remote deletes from
REPORT; opaque tokens only equal replay bounded by 24 h/50/7 d/clock rollback;
schema v1 no legacy v0; responseFallbackReason does not simulate
maxFiles/malformed-entry checks; no Android/device tests. SYNC-01/ARCH-04
opt-in default OFF; entries retained while disabled until cleared/evicted/
import/rule/profile changes; same-size+same-mtime stale-hash heuristic risk
(strict verifyContents users keep off/clear; destructive/post-download/restore
guards fresh); fixed caps/checkpoint cadence; hashing progress reuses SCANNING
phase; no per-rule toggle; cache excluded from config/debug/diagnostics
bundles/no archive; archive payload schema remains v1 so older strict readers
reject new archives because `localHashCacheEnabled` is always emitted (new
readers decode old archives); scope-validated update only; no cross-run
background worker beyond inline checkpoints; no Compose/device instrumentation.

**Historical Phase 8d/8e: 1584 tests (merged locally at `6028808`; unreleased, version still `0.7.0`/10; 79 suites)** —
**Main combined live-rclone verification on `6028808` passed
(`/tmp/opencode/v08-phase2b-live.log`, `EXIT:0`): 1584 total = 1583 passed + 1
rclone skip, 0 failures/errors, 79 suites**; lint debug+release clean (6
pre-existing hints); debug + androidTest APKs built. Worktrees: SYNC-03 final
`3f6843a` **1557 total = 1552 passed + 5 skipped, 76 suites**; QA-03 `bd23f94`
**1552 total = 1547 passed + 5 skipped, 78 suites**. +59 tests/+4 suites vs
Phase 8c base `983898e` 1525/75: SYNC-03 +32/+1 (new `ResumeSidecarTest` 11
at 0.137 s, `CrossRunResumeTest` 30→51 at 46.441 s, support
`EngineTestSupport.kt`); QA-03 +27/+3 (new `SyncCollectionConformanceTest` 9
at 0.329 s, `DavLockConformanceTest` 5 at 0.159 s,
`WebDavClientConformanceTest` 13 at 0.760 s). Main XML total 200.36 s.
Commits since `983898e`: QA-03 `f7701c3` feat + `bd23f94` test comment/citation
cleanup (merge `b31ef1f`); SYNC-03 `33b83ae` feat + `e4fae1c` fix + `3f6843a`
final digest fix (merge `6028808`); branch `feature/v1-webdav-sync` 7 commits
ahead of `origin/main`; docs pending commit/push/CI. Reviews: SYNC-03 3
specialist reviews no P0/P1, P2s fixed `e4fae1c`, delta P1 final digest guard
fixed `3f6843a`, second delta no P0/P1 (P2 notes; `REVIEW.md` §36); QA-03 1
read-only review no P0/P1, P2 comments/citations fixed `bd23f94`
(`REVIEW.md` §37). Phase 8d/8e gaps: SYNC-03 best-effort tamper-evidence (no
device-backed HMAC), non-atomic sidecar rewrite torn-detected, fail-safe
resume disable on key failure, no ConfigArchive/backup support, no Android
provider instrumentation, process-local lock, cache invalidation on process
restart only, zero-byte `wa` mtime edge, weak ETag codec accepted/engine
strong; QA-03 partial PUT/chunk container not implemented/covered, REPORT
transport/token store/paging/engine fallback not implemented, L1 lock
unwired, moderate overlap, strict fail-closed RFC literal decisions.

**Historical Phase 8c: 1525 tests (merged locally at `122dec4`; unreleased, version still `0.7.0`/10; 75 suites)** —
**Main combined live-rclone verification on `122dec4` passed
(`/tmp/opencode/v08-phase2-live.log`, `EXIT:0`): 1525 total = 1524 passed + 1
rclone skip, 0 failures/errors, 75 suites**; lint debug+release clean (6
pre-existing hints); debug + androidTest APKs built. Worktrees: DAV-02 S1 fix
`0d83a02` **1450 total = 1445 passed + 5 skipped, 71 suites**; DAV-07 L1 fix
`9a3d701` **1422 total = 1417 passed + 5 skipped, 71 suites**; metrics fix
final `43b59f2` **1457 total = 1452 passed + 5 skipped, 73 suites**. +123
tests/+5 suites vs Phase 8b base `f100017` 1402/70: new `SyncCollectionTest`
48 (0.149 s), `DavLockTest` 19 (0.687 s), `TransferDiagnosticsTest` 8
(0.003 s), `SyncMetricsTest` 30 (1.216 s), `StoreObservabilityTest` 3
(0.424 s); changed `ConfigArchiveTest` 44→46 (53.041 s), `DavConditionalTest`
5→6 (0.042 s), `DebugBundleExportTest` 10→11 (1.444 s),
`DiagnosticsBundleTest` 22→25 (2.879 s), `LogRedactionTest` 58→60 (7.533 s),
`SecurityUiTest` 13→14 (0.059 s), `WebDavTransportAndStatusTest` 22→25
(1.512 s), `WebDavUrlAndCodecTest` 32→34 (0.038 s); main XML total 189.325 s.
Commits since `f100017`: DAV-02 `d48e2ca` feat + `0d83a02` fix (merge
`9095908`); DAV-07 `25f54bc` feat + `c6302be` fix + `9a3d701` fix (merge
`910d62c`); metrics/diagnostics `25cde1e` feat + `42c7118` fix + `4294241`
fix + `43b59f2` tests (merge `122dec4`); branch `feature/v1-webdav-sync` 12
commits / 3 merges ahead of `origin/main`; docs pending commit/push/CI.
Reviews: 3 specialist reviews each group no P0; DAV-02 P1s fixed `0d83a02`,
delta no P0/P1 (P2 test gaps; `REVIEW.md` §33); DAV-07 P1 quadratic XML
accumulation + P2s fixed `c6302be`, delta P1 href percent escapes/status line
fixed `9a3d701`, quick delta no P0/P1 (P2 `%Z` test gap; `REVIEW.md` §34);
XFER-09/ARCH-08 P1s fixed `42c7118`, delta two P1s remoteSize invariant fixed
`4294241`, second delta no P0/P1 production, P2 test weaknesses fixed
`43b59f2` (`REVIEW.md` §35). Phase 8c gaps: DAV-02 no REPORT transport/token
store/engine wiring/initial completeness proof/owner decisions pending; DAV-07
no L2/engine locking/live rclone non-compliant/owner decisions pending;
XFER-09/ARCH-08 failed bytes excluded, expiry sweeps/user conflict resolution
not individual diagnostics, cancellation pre-rule may lack history, OkHttp
internal retries uncounted, batch without history drops global eviction
count, no archive retention/import, no Compose/device tests.

**Historical v0.8 Phase 8b: 1402 tests (merged locally at `8ab3752`; 70 suites)** —
**Main combined live-rclone verification on `8ab3752` passed
(`/tmp/opencode/v08-bandwidth-live.log`, `EXIT:0`): 1402 total = 1401 passed + 1
rclone skip, 0 failures/errors, 70 suites**; lint debug+release clean (6
pre-existing hints); debug + androidTest APKs built. Worktree
`/tmp/opencode/wt/v08-bandwidth-fix` **1402 total = 1397 passed + 5
`LiveWebDavTest` skipped, 70 suites**. +55 tests/+2 suites vs Phase 1
`7781f62` 1347/68: new `BandwidthTest` 33 (1.731 s), `BandwidthUiTest` 5
(0.015 s); changed `ConfigArchiveTest` 43→44, `RulesAndWorkerTest` 44→46
(+2; Phase 1 docs listed 45, base is 44), `WebDavClientTest` 74→86,
`WebDavUrlAndCodecTest` 30→32; main XML total ~187.7 s. Commits since
`7781f62`: `5f65bbe` (feature), `3fad070` (fixes), merge `8ab3752`; branch
`feature/v1-webdav-sync` 3 ahead of `origin/main`; docs pending
commit/push/CI. Reviews: 3 specialist reviews (safety, implementation,
tests/docs) no P0; P1 production pause/cancel did not interrupt bandwidth
waits + P2s fixed `3fad070`; delta verification complete **no P0/P1**, all
P1/P2 closed; one P2 doc-only note (`sync/Bandwidth.kt:45` KDoc “test-only”
`cancelled` predicate vs production download hard-cancel
`WebDavClient.kt:227`; `REVIEW.md` §32). Phase 8b gaps: no cross-rule
concurrency/fresh limiters per rule run, pause/cancel upload finish at link
speed residual, sampled-once network profile, corrupt values fail open, no
separate bandwidth schedule/window, no Compose/device tests.

**Historical v0.8 Phase 1: 1347 tests (Phase 1 code at `c88a7b9`; 68 suites)** —
**Main combined live-rclone verification on `c88a7b9` passed
(`/tmp/opencode/v08-phase1-live.log`, `EXIT:0`): 1347 total = 1346 passed + 1
rclone skip, 0 failures/errors, 68 suites**; lint clean (6 hints); debug +
androidTest APKs built. Worktree equivalents: `/tmp/opencode/wt/v08-perf-fuzz`
**1295 total = 1290 passed + 5 `LiveWebDavTest` skipped, 66 suites**;
`/tmp/opencode/wt/v08-dav-fix` **1331 total = 1326 passed + 5 skipped, 66
suites**. +68 tests/+4 suites vs v0.7.0 baseline 1279/64: new
`PerformanceHarnessTest` 9 (~3.1 s main XML), `FuzzPropertyTest` 7 (~1.9 s),
`QuotaAndChecksumTest` 33, `ServerPresetsTest` 11; changed `ConfigArchiveTest`
42→43, `PropfindParserTest` 19→20, `ServerSettingsUiHelpersTest` 13→14,
`WebDavClientTest` 72→74, `WebDavUrlAndCodecTest` 27→30. Commits: `73097dc`
(perf/fuzz), `1515a11` (DAV), `56aae78` (review fixes), merge `c88a7b9` on
post-release docs `7017f67`; branch `feature/v1-webdav-sync` 4 ahead of
`origin/main`; docs pending commit/push/CI. Reviews: perf/fuzz 1 review no
P0/P1; DAV 3 specialist reviews no P0, P1s (upload checksum mismatch lost
next-run BASELINE silent acceptance; encrypted/padded quota undercount) + P2s
fixed `56aae78`; delta no P0/P1 (P2 note double late-quota skip note;
`REVIEW.md` §§30–31). P2/test gaps: quota no Depth-1 fallback/cache/periodic
refresh/stale race, 206 Digest ignored, no corrupt-remote rollback; checksum
no vendor props/capability unknown/legacy APIs/corrupt remote not auto-deleted/
marker explicit resolution/streaming cancellation limit; presets no silent
fallback/rule rewrite/Compose tests; perf report non-atomic/formatter-sensitive
XML parsing/no script self-tests for some flags/no PBKDF2 benchmark/fuzz;
fuzz wall-clock assertion/shared filter oracle/remaining fuzz surfaces.

**Historical v0.7.0 release: 1279 tests (Phase 8 code at `b6c80b1`; released at `fb1a215`; 64 suites)** —
`/tmp/opencode/wt/v07-polish` XML: **1279 total = 1274 passed + 5 opt-in
`LiveWebDavTest` skipped, 0 failures/errors, 64 suites**. **Main combined
live-rclone verification on `b6c80b1` passed (`/tmp/opencode/v07-phase8-live.log`, `EXIT:0`)** (1279 total = 1278 passed + 1 rclone skip, 0 failures/errors, 64 suites). +7 tests/+1 suite vs Phase 7 baseline
1272/63: new `CertExpiryUiTest` 6; changed `ServerSettingsUiHelpersTest`
12→13 (+1). `lintDebug` + `lintRelease` clean (6 pre-existing hints); debug +
androidTest APKs built. Phase 8 commits: feature `20d9ed6`, merge `b6c80b1`
onto Phase 7 docs `255d73f`. **v0.7.0 released 2026-12-31 at `fb1a215`** (tag
`v0.7.0`; release workflow `52925532793` success; published APK + `SHA256SUMS`
verified; artifacts copied to `~/Download/webdav-sync-v0.7.0.apk` +
`.SHA256SUMS` and `~/Download/webdav-sync-v0.7.0/`; main CI `52923520195`
green). Local signed release build on `fb1a215` passed full unit/lint/debug/
androidTest/assembleRelease (1279 tests, 0 failures; local APK SHA differs
from published CI asset due non-reproducible build, cert SHA matches).
Pre-v0.8 mainline HEAD `81ccd57` (post-release QA-07 release-check V3 parser
hotfix, CI green `52927249026`), then post-release docs `7017f67` on
`origin/main`; tag `v0.7.0` remains at `fb1a215`. Version remains
**`0.7.0`/10** during unreleased v0.8 Phase 1 development at `c88a7b9`; prior
`v0.6.0` released 2026-12-29 at `f4ce09a`. Reviews: 2 specialist reviews found no P0/P1 (P2
notes: EXPIRING_SOON warning uses error red styling; stale CA warning lingers
briefly when same profile CA changes; `CertExpiryUi` huge-input size cap
after trim/isBlank; share-failure clipboard fallback marked error color; no
Compose instrumentation tests; pinned fingerprint expiry UNKNOWN; `REVIEW.md`
§29). P2/test gaps: warnings and copy/share UI are pure-helper/JVM tested only
(no Compose/device tests for clipboard, share chooser, Activity context flag,
liveRegion feedback or warning styling); pinned cert expiry cannot be
evaluated (fingerprint only); no push/automated rotation.
Historical Phase 7 (`81f8535`, docs `e83ac33`): **1272 total = 1267 passed +
5 skipped, 63 suites** worktree; main live passed 1272 total = 1271 passed +
1 rclone skip, 63 suites; +38 tests/+1 suite vs Phase 6 1234/62; QA release-
check self-tests **172 assertions passed at Phase 7** (220 after post-release
hotfix `81ccd57`); QA + Media review deltas no
P0/P1 (`REVIEW.md` §§27–28); MediaStore and release-checklist limits remain.
Historical Phase 6 (`2aaee30`, docs `e83ac33`): **1234 total = 1233 passed +
1 rclone skip, 62 suites** (worktree fix2 1229 passed + 5 skipped, 62 suites;
main live-rclone passed; automation runtime P0/P1 fixed `c077603`/`74e8499`,
delta no P0/P1; `REVIEW.md` §26).
Historical Phase 5 (`436c9e4`, docs `92c9d3a`): **1208 total = 1207 passed +
1 rclone skip, 61 suites** (worktree safety fix 1174/59, DAV fix 1158/58);
review deltas no P0/P1; `REVIEW.md` §§24–25.
Historical Phase 4b (`198d28e`, docs `ffc8d1e`): **1124 total = 1123 passed
+ 1 rclone skip, 56 suites** (worktree UI fix 1092/54, automation fix
1086/54); review deltas no P0/P1; `REVIEW.md` §§22–23.
Historical Phase 4 backends (`5b1729a`, docs `ffc8d1e`): **1054 total = 1049
passed + 5 live skipped, 52 suites** in worktree XML; main live-rclone passed
1053 passed + 1 rclone skip, 52 suites; `REVIEW.md` §§20–21.
Historical Phase 3c (`d629a1c`, docs `f74e841`): **947 total = 942 passed +
5 live skipped, 49 suites** in worktree XML; main live-rclone passed 946
passed + 1 rclone skip, 49 suites; +55 tests/+3 suites vs Phase 3 892/46;
final closure verification no P0/P1, P2 notes `REVIEW.md` §19.
Historical Phase 3 (`4f91d4c`): **892 total = 891 passed + 1 rclone skip,
46 suites** (live passed; non-live 887 passed + 5 skipped; final UI delta
verification no P0/P1, P2 notes `REVIEW.md` §§16–18). Historical Phase 2
(`64d5a2e` on Phase 1 docs `677c09f`): **709 total = 704
non-live passed + 5 skipped, 0 failures, 37 suites**; live rclone **708
passed + 1 rclone skip, 37 suites**; focused final delta verification
complete no P0/P1 (P2 notes in `REVIEW.md` §15).
Historical Phase 1 (`95416d5` on `2ea53d1`, docs `677c09f`): **631 total =
626 non-live passed + 5 skipped, 0 failures, 34 suites** (new
`ServerCapabilitiesTest` 10, `WebDavTransportAndStatusTest` 11,
`TlsProxyTest` 15, `Phase1bFixesTest` 17, `ServerSettingsUiHelpersTest` 9;
`PropfindParserTest` 15→18, `WebDavPathsTest` 4→9,
`WebDavUrlAndCodecTest` 12→16); Phase 1a 3 + Phase 1b 3 reviewers complete,
fixes in `95416d5`, delta verification complete no P0/P1 (P2 notes in
`REVIEW.md` §14); live-rclone verification on Phase 1 main passed at that
time: 631 total = 630 passed + 1 skipped, 34 suites
(`/tmp/opencode/v07-merge-live.log`, `EXIT:0`); lint clean; androidTest APK
compiled. Historical v0.6.0 release: `v0.6.0` released 2026-12-29 at
`f4ce09a` (tag `v0.6.0`; release-prep docs `15ae7f8`); 557 tests across 29
suites, live rclone passed 556 passed + 1 skipped, no live env 552 passed + 5
skipped, lint clean. Historical `8b8c050` (`feat/verify-contents`): 500 tests
= 499 passed + 1 skipped with live rclone, 26 suites. Historical v0.5.1 at
`af0315e`: 468 tests = 467 passed + 1 skipped with live rclone, 25 suites;
`v0.5.0` at `a9e9a61`: 419 tests = 418 passed + 1 skipped with live rclone.
Coverage includes pure-JVM logic, MockWebServer WebDAV client tests (74),
config archive engine/UI (43+22), v0.8 quota/checksum/preset tests
(`QuotaAndChecksumTest` 33, `ServerPresetsTest` 11), performance harness
(`PerformanceHarnessTest` 9) and fuzz/property tests (`FuzzPropertyTest` 7),
transfer progress/control/UI (15+8+14),
automation contract/link/plugin/runtime (18+14+25), Phase 5 safety/engine/UI (21+33+9),
DAV conditionals/backoff (5+7), notification/worker helpers,
capability probe/UI helpers, TLS/CA/client-cert/proxy tests,
transport/status hardening, parser/codec/presentation helpers, schedule/
cron/condition evaluator+UI helpers, redaction/diagnostics bundle/app-lock
policy + security UI/export tests, advanced filter engine/UI/template/health
helpers (`FileFilterTest` 19, `FilterFormUiTest` 18, `RuleTemplatesUiTest` 12,
`SyncPresentationTest` 29, `RulesAndWorkerTest` 44,
`RuleConditionsTest` 7, `RuleOverlapTest` 7, `CronExpressionTest` 8,
`ScheduleEvaluatorTest` 26, `ExpandedConditionsTest` 9, `LogRedactionTest`
58, `DiagnosticsBundleTest` 22, `AppLockPolicyTest` 15, `AppLockUiTest` 16,
`SecurityUiTest` 13, `DebugBundleExportTest` 10,
`ScheduleFormUiTest` 20, `ConditionFormUiTest` 5, `DiagnosticsUiTest` 6,
MediaStore layout/permissions/fake FS (`MediaStoreLayoutTest` 14)),
release-check shell script self-tests (220 assertions after `81ccd57`),
Keystore blob framing, trash/retention (40), Range resume (40), download caps
(4), encrypted folders/padding (29), final review fixes (43), planner (30),
hash hardening (25), content hash (3), verify contents (30), cross-run resume
(30), replace fallback (9), weak ETag compatibility (17), URL/codec (30),
paths (9), and end-to-end `SyncEngine` tests (87) against in-memory
SAF/WebDAV fakes. Lint debug + release (`abortOnError`,
`warningsAsErrors`), R8 release builds and `:app:assembleDebugAndroidTest`
compile run in CI. The 3 instrumented `androidTest` classes are compiled only
(no device/KVM on host/CI); see TESTING.md for the on-device follow-up list
and signed-release verification.

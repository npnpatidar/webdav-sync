# Testing — WebDAV Sync

Owner priority: **data must not be lost.** Tests therefore concentrate on
the pure decision logic (planner, expiry/tombstone, overlap, filter,
crypto, parser), the real HTTP client against a fake server, end-to-end
engine behaviour against in-memory SAF/WebDAV fakes, and a live round-trip
against a real WebDAV server.

## How to run

```sh
. apk-build/env.sh
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug \
  :app:assembleDebugAndroidTest $WEBDAV_AAPT2_OVERRIDE --no-daemon
```

Pure-JVM + MockWebServer tests run everywhere (this ARM64 host included).
`:app:assembleDebugAndroidTest` compiles the instrumented suite but does
not run it (no device/KVM here or in CI).

Signed release build + certificate check:

```sh
. apk-build/env.sh
export WEBDAV_RELEASE_STORE_FILE="$HOME/.config/webdav-sync/release.keystore"
export WEBDAV_RELEASE_STORE_PASSWORD="$(cat "$HOME/.config/webdav-sync/release.password")"
export WEBDAV_RELEASE_KEY_PASSWORD="$WEBDAV_RELEASE_STORE_PASSWORD"
export WEBDAV_RELEASE_KEY_ALIAS=webdav-sync
./gradlew :app:assembleRelease :app:lintRelease $WEBDAV_AAPT2_OVERRIDE --no-daemon
bash "$ANDROID_HOME/build-tools/37.0.0/apksigner" verify --print-certs \
  app/build/outputs/apk/release/app-release.apk | grep -E "Signer|DN:|SHA-256"
```

The release certificate must show DN `CN=WebDAV Sync` (verified locally:
V3 signer `CN=WebDAV Sync, OU=Release, O=npnpatidar, L=India, ST=India,
C=IN`, SHA-256
`b56f9df1b3e937f40c8194752ef3f06732666c7a6bb9a43b85595a5ad3aa948d`), never
`CN=Android Debug`. Private key details are not recorded in docs.

### Live WebDAV server suite

`LiveWebDavTest` is skipped unless **all three** env vars are set:
`WEBDAV_TEST_URL`, `WEBDAV_TEST_USER`, `WEBDAV_TEST_PASSWORD`. A throwaway
rclone server (rclone `serve webdav`) is used locally and in CI:

```sh
mkdir -p /tmp/opencode/webdav-test-root
rclone serve webdav /tmp/opencode/webdav-test-root \
  --addr 127.0.0.1:18080 --user testuser --pass testpass &

WEBDAV_TEST_URL=http://127.0.0.1:18080 \
WEBDAV_TEST_USER=testuser WEBDAV_TEST_PASSWORD=testpass \
./gradlew :app:testDebugUnitTest $WEBDAV_AAPT2_OVERRIDE --no-daemon
```

The suite writes only under a unique `wds-live-test-<timestamp>/` folder
and deletes tracked paths deepest-first afterwards, including the top
folder. rclone ignores `If-None-Match` on PUT, so
`putRefusesToOverwriteAnExistingRemoteFileWhenServerEnforcesPreconditions`
is skipped on rclone and passes on servers that enforce preconditions
(e.g. Nextcloud); header/412 handling itself is covered by
`WebDavClientTest`.

## Current suite: 1851 tests (1850 live-passed + 1 rclone skip; 91 suites) — v0.8 Phases 8i/8j/8k/8l (unreleased, merged locally at `906074b`)

**Current development: v0.8 Phases 8i/8j/8k/8l merged locally at `906074b`** (branch `feature/v1-webdav-sync`, **14 commits ahead of `origin/main` `3e5eb7f`**; no local `main`; docs pending commit/push/CI; **unreleased**, version remains `0.7.0`/10; v0.7.0 released 2026-12-31 at `fb1a215`; `v0.8.0` pending owner). Commits: ARCH-03 Slice A `d77d9ac` feat + `5f7becc` fix (merge `637cf96`); XFER-07 Slice S1 `8636c97` feat + `26505bd`/`682b90c`/`4ea42f9` fixes (merge `5f46d49`); DAV-02 Slice S3 `b43b7bd` feat + `0ce5d37` fix (merge `f920339`); DAV-02 Slice S4 `4bcd74a` feat + `4427fee` fix (merge `906074b`). **Combined live-rclone verification on merged `906074b` passed** (`/tmp/opencode/v08-phase2e-live.log`, `EXIT:0`, BUILD SUCCESSFUL): **1851 total = 1850 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 91 suites**; lint debug+release clean (6 pre-existing hints), debug+androidTest APKs built. Main XML total **246.33 s**. Worktree equivalents: ARCH-03 A fix `5f7becc` **86 suites / 1732 total = 1727 passed + 5 skipped** (`/tmp/opencode/v08-arch03-a-fix.log`); XFER-07 S1 fix `4ea42f9` **84/1706 = 1701 passed + 5 skipped** (`/tmp/opencode/v08-xfer07-s1-fix.log`); DAV-02 S3 fix `0ce5d37` **84/1731 = 1726 passed + 5 skipped** (`/tmp/opencode/v08-dav02-s3-fix.log`); DAV-02 S4 fix `4427fee` **90/1827 = 1822 passed + 5 skipped** (`/tmp/opencode/v08-dav02-s4-fix.log`). +144 tests/+8 suites vs base `3e5eb7f` 1707/83: **ARCH-03 Slice A +61 tests/+4 suites** — new `TransferJobGraphTest` 17 (0.939 s), `PathLockRegistryTest` 8 (0.196 s), `TransferConcurrencyTest` 6 (0.002 s), `JobSchedulerTest` 30 (1.874 s); **XFER-07 Slice S1 +35/+2** — new `TransferJournalTest` 22 (0.989 s), `TransferJournalStoreTest` 13 (0.771 s); **DAV-02 Slice S3 +24/+1** — new `SyncListingPersistenceTest` 21 (8.479 s), changed `ConfigArchiveTest` 46→47 (+1, 51.327 s), `DebugBundleExportTest` 11→12 (+1, 1.120 s), `WebDavUrlAndCodecTest` 34→35 (+1, 0.032 s); **DAV-02 Slice S4 +24/+1** — new `SyncCollectionClientTest` 24 (4.010 s). Support `EngineTestSupport.kt` changed (no count change).

**Reviews/delta:** 3 specialist reviews per group, all no P0. ARCH-03: P1s composite safe boundaries, conflict-copy intermediate commit, dependency enforcement, bounded queue download starvation, hook cancellation/afterCommit errors, plus P2s fixed `5f7becc`; delta no P0/P1 (minor doc/test notes; `REVIEW.md` §41). XFER-07: P1s `tryUpdate` returned Committed after DataStore write failure + TTL pruning dropped protected/recovery-critical stages fixed `26505bd`; P2s structural privacy validation/direction/conflict/heartbeat/cap consistency/no default `tryUpdate`/corruption backup/clearRule/clearAll/expiresAt/tie-breaks/redaction/immutability/docs/tests fixed `26505bd`; deltas `682b90c` (credential/path boundaries) and `4ea42f9` (unpadded Basic/SAF markers across fields/conflict-copy tombstone/protected dedupe priority/docs) no P0/P1 (minor P2s closed; `REVIEW.md` §42). DAV-02 S3: P2s default non-identity-verified+double-load TOCTOU, lowercased path account binding, outer cap not rechecked after canonicalization, zero-record listing state dropped, worst-case write amplification fixed `0ce5d37`; delta no P0/P1 (minor notes; `REVIEW.md` §43). DAV-02 S4: P2s result `toString` token/href/path leaks, 207 double buffering, cancellation not observed mid-flight/retry/cooldown, origin override unvalidated pre-request, lenient UTF-8/double-parse 403/507, KDoc/test gaps fixed `4427fee`; delta no P0/P1 (minor notes: `Multistatus.toString` static errorMessage, REPORT-only retry check tiny non-REPORT delta, test coverage; `REVIEW.md` §44).

**Phase 8i–8l gaps/limits:** ARCH-03 Slice A primitives only — default unused/unwired/zero behavior change, no engine integration/settings/parallel UI; Slice B1 worktree `v08-arch03-b1` from `f920339` in progress (thread-safe engine support primitives/wiring, sequential behavior unchanged, no settings/parallel; not merged); owner decisions pending default concurrency keep 1/1 opt-in vs 2/2, global vs per-rule UI, thermal/battery policy, failure policy CONTINUE default, Digest/dispatcher clamp, archive schema, parallel scope uploads/downloads only vs deletes, AUTH breaker, v0.8 cut A+B vs C+D; research `/tmp/opencode/arch03-xfer01-research.md` 344 lines. XFER-07 Slice S1 — no engine/Store/UI/ConfigArchive wiring yet, single-process assumption, Android `Context`/`noBackupFilesDir`/backup exclusion inspected/documented not device-tested, caps 256 entries/128 per rule/8 runs/256 KiB/default TTL 7 d with protected stages never evicted fail-closed over cap; follow-ups S2 generation/merge hooks, S3 engine upload/replace/delete/expiry intents, S4 downloads/conflict stages/sidecar cleanup, S5 worker/app-start maintenance/notifications, S6 XFER-01 parallel; research `/tmp/opencode/xfer07-research.md` 1381 lines. DAV-02 S3 — no engine REPORT wiring/opt-in UI; state device-local excluded from ConfigArchive/backups/share; disable preserves bounded state/rejects late writes (toggle-off clear S5/S6); path-case-preserving listing account binding while legacy `RuleOverlap.sameProfileAccount`/records remain case-insensitive; rename keeps/orphans pruned; no Android/device tests. DAV-02 S4 — REPORT transport exists but no engine/token commit/UI/opt-in and capability probe does not issue REPORT; no live compliant REPORT server (rclone lacks REPORT → MockWebServer/fakes/unit tests primary); 404 hard error is S5 missing-root contract; paging loop bounds/repeated-token/removal confirmation/staleness/atomic commit/safety rollback S5; S6 live skip/stale conformance comment/UI switch; explicit origin override caller-trusted/test-only (production must derive); REPORT-only cancellation predicate tiny non-REPORT delta (call cancel/thread interrupt abort in-flight; mid-connect limitation documented); `Multistatus.toString` static errorMessage.

## Historical v0.8 Phase 8h suite: 1707 tests (1706 live-passed + 1 rclone skip; 83 suites) — Phase 8h (merged locally at `13e95a1`; superseded by Phases 8i–8l above)

**Historical Phase 8h snapshot: v0.8 Phase 8h SYNC-02 remote content verification merged locally at `13e95a1`** (branch `feature/v1-webdav-sync`, **4 commits ahead of `origin/main` `5606fbe`**; no local `main`; docs pending commit/push/CI; **unreleased**, version remains `0.7.0`/10; v0.7.0 released 2026-12-31 at `fb1a215`; `v0.8.0` pending owner). Commits since `5606fbe`: `b1c0672` feat (`feat/v08-sync02`) + `25a9dd3` fix1 + `1f3d942` fix2 (`feat/v08-sync02-fix`), merge `13e95a1`. **Main combined live-rclone verification on merged `13e95a1` passed** (`/tmp/opencode/v08-phase2d-live.log`, `EXIT:0`, BUILD SUCCESSFUL): **1707 total = 1706 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 83 suites**; lint debug+release clean (6 pre-existing hints), debug+androidTest APKs built. Worktree equivalent: final `v08-sync02-fix` `1f3d942` **1707 total = 1702 passed + 5 skipped, 83 suites** (`/tmp/opencode/v08-sync02-fix.log`). +36 tests/+1 suite vs Phase 8f/8g base `5606fbe` 1671/82: **new** `RemoteContentVerificationTest` 34 (4.676 s); **changed** `BandwidthTest` 33→34 (+1, 2.077 s), `TransferProgressTest` 16→17 (+1, 0.008 s); support `EngineTestSupport.kt` unchanged count. Main XML total **222.57 s**.

**Reviews/delta (Phase 8h):** 3 specialist reviews (data-safety/design, implementation, tests/docs) no P0/P1; P2s fixed `25a9dd3`; delta verification no P0/P1 with P2s `completeFile(0L)` false bytes/filesCompleted on pause/cancel and trust copy "Digest headers" inaccuracy fixed `1f3d942` (`TransferProgressTracker.abandonFile()` + `markPaused` clears active-file, used in destructive guard stop paths; corrected copy); final quick delta no P0/P1 (non-blocking notes `markPaused` partial bytes direct-use/pre-existing, direct tracker test throttle interval; `REVIEW.md` §40).

**Phase 8h gaps/limits:** SYNC-02 opt-in global `AppSettings.verifyRemoteContent` default false, strict bool, no per-rule override, not `RuleIdentity`; corrupt/non-boolean StateCodec fails closed false preserving other settings; ConfigArchive strict bool/old archives decode false/schema v1 (older strict readers reject new archives because `verifyRemoteContent` always emitted; new readers decode old archives as false); encrypted verification always requires one streaming GET + streaming decrypt to plaintext hasher (no plaintext temp); response `Digest` arrives with GET and cannot avoid GET; destructive verification requires recorded `localHash` (legacy/missing records fail closed block destructive ops when enabled); baseline mismatches become unresolved protected conflicts/no baseline record/no keep-both conflict copy (resolvable via existing `resolveConflicts`); explicit conflict resolution, trash-retention sweeps and keep-both conflict-copy normal uploads intentionally bypass verification; verification GET single attempt with no engine retry/backoff loop (shared client transport behavior applies), cancellation cooperative per read, pause waits for in-flight verification GET/hash/decrypt before next safe boundary; extra network/IO cost opt-in; no Compose/device tests. No positive remote-verification device/live matrix beyond JVM/MockWebServer/fake engine tests; response `Digest` not GET-avoidance; verification GET retry counts isolated from delete/replace diagnostics.

## Historical v0.8 Phase 8f/8g suite: 1671 tests (1670 live-passed + 1 rclone skip; 82 suites) — Phase 8f/8g (merged locally at `1d00641`; superseded by Phase 8h above)

**Historical Phase 8f/8g snapshot: v0.8 Phase 8f/8g (DAV-02 S2 sync listing snapshot/delta reconciliation + SYNC-01/ARCH-04 opt-in local hash cache and progressive hashing) merged locally at `1d00641`** (branch `feature/v1-webdav-sync`, 7 commits ahead of `origin/main` `09e2004`; no local `main`; docs pending commit/push/CI; **unreleased**, version remains `0.7.0`/10; v0.7.0 released 2026-12-31 at `fb1a215`; `v0.8.0` pending owner). Commits since `09e2004`: DAV-02 S2 `21cef20` (`feat/v08-synclisting`) + `e383389` (`feat/v08-synclisting-fix`), merge `18036ef`; SYNC-01/ARCH-04 `b567dc8` (`feat/v08-hashcache`, based on `6028808`) + `69bb1f4` fix + `8217cc1` fix (`feat/v08-hashcache-fix`), merge `1d00641`. **Main combined live-rclone verification on merged `1d00641` passed** (`/tmp/opencode/v08-phase2c-live.log`, `EXIT:0`, BUILD SUCCESSFUL): **1671 total = 1670 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 82 suites**; lint debug+release clean (6 pre-existing hints), debug+androidTest APKs built. Worktree equivalents: DAV-02 S2 final `e383389` **1621 total = 1616 passed + 5 skipped, 80 suites** (`/tmp/opencode/v08-synclisting-fix.log`); SYNC-01/ARCH-04 final `8217cc1` **1634 total = 1629 passed + 5 skipped, 81 suites** (`/tmp/opencode/v08-hashcache-fix.log`). +87 tests/+3 suites vs Phase 8e base `09e2004` 1584/79: **DAV-02 S2 +37 tests/+1 suite** — new `SyncListingStateTest` 37 (0.817 s); **SYNC-01/ARCH-04 +50 tests/+2 suites** — new `LocalHashCacheTest` 22 (3.763 s), new `HashCacheIntegrationTest` 27 (11.71 s), changed `TransferProgressTest` 15→16 (+1, 0.012 s); support `EngineTestSupport.kt` (no count change). Main XML total **215.31 s**.

**Reviews/delta:** DAV-02 S2 3 specialist reviews (spec/data-safety, implementation, tests/docs) no P0/P1 (pure module; caller contracts for S3/S5 documented); P2s fixed `e383389`: malformedChecksumFiles file-only parity; responseFallbackReason completeness (MISSING_TOKEN/INVALID_TOKEN/PROPS_UNAVAILABLE/LIMIT_EXCEEDED); finishFullReconcile/confirmRemovalsWithFullListing clock rollback rejection (CLOCK_ROLLBACK)/negative timestamp; pager visited-token bounded cycle detection + complete equal-token no-op alignment (NO_OP unchanged vs TOKEN_NOT_ADVANCED differing, truncated still fails); depth parity dirs ≤32 segments/files ≤33; pre-1970 negative epoch accepted matching PropfindParser; unpaired surrogate JSON validation; trust-boundary docs/tests; expanded tests 26→37. Delta verification no P0/P1 (P2 notes: `responseFallbackReason` KDoc overclaims vs maxFiles/malformed entry validation; 100k exact acceptance boundary test missing; `REVIEW.md` §38). SYNC-01/ARCH-04 3 specialist reviews (data safety/design, implementation, tests/docs) no P0; two P1s: (1) quadratic/repeated full-cache rewrite checkpointing at 50k cap (every 200 hashes re-encoded/rewrote whole cache; Store stateFlow re-decoded; binary-search full encodes over cap), (2) legacy hash migration ignored pause/cancel and never cleared hashing progress (no per-file stop/ensureActive/finally); P2s: hashing progress label unused in TransferUi/notifications; archive schema version 1 forward-compat (new setting always emitted; older strict readers reject new archives — documented limit); Store scope-mismatch/mid-run disable; transfer-seeded hashes not checkpointed; 8 MiB char vs UTF-8 bytes; scope delimiter/path validation/overflow/JSON strictness; help text omissions; test gaps. Fixed `69bb1f4`: adaptive checkpoint cadence 200→doubling→4,000 entries + 2 s time-based; single-pass newest-first UTF-8 byte-measured encoder (no binary-search full encodes); normalized fast path; Store single-entry decoded-cache keyed by raw equality; migration/prehash/baseline cooperative stop + finishHashing finally/immediate emit; TransferUi/ActiveTransferCard/NotificationContent hashing progress with phase gating/clamping/privacy; Store rejects wrong-scope/mid-run disabled entries and filters scope; recordKnown seed checkpoints; UTF-8 byte cap; length-prefixed scope v2; SafetyPaths path validation; overflow-safe checkpoint math; strict duplicate-key/depth JSON scanner; updated help text; engine method extraction (behavior-preserving) for JVM method-size limit; +19 tests. Delta found one P1: Store decoded-cache seeded with pre-trim list when encoding drops oldest entries to fit 8 MiB cap → memory/UI could show unpersisted entries until restart/bypass eviction; fixed `8217cc1`: `EncodedLocalHashCache` returns exact persisted newest suffix; Store seeds from persisted entries; Store-level 3-rule/60k→50k/8 MiB cold-restart test; plus P2s (v1 scope purge for rule on write/upgrade, hashing UI phase==SCANNING gating, done clamp). Final delta verification no P0/P1/P2 (`REVIEW.md` §39).

**Phase 8f/8g gaps/limits:** DAV-02 S2 — pure module only, default unused/zero behavior change, no engine/state/UI/client wiring; S3 store excluded from ConfigArchive/backups/share, clear on rule delete/profile account change/identity change/import/toggle-off, atomic state+token+records commit only after record merge/safety with identity recheck, pending removals result markers only not persisted (old state/token remains so removals replay); S5 token-first full PROPFIND baseline (capture token before authoritative complete listing), pass account binding/identity/expected guards (optional guards must be passed by adapter; expectedRequestToken compared to stored state token not sent token), href/requestPath cross-checks owned by S1/caller, apply filters/reserved-name/encryption mapping when constructing engine RemoteListing, notes from malformed checksum count, use policy/pager/HTTP classification without masking auth errors/full confirmation/safety before commit/never derive remote deletes from REPORT; opaque tokens cannot be ordered only equal replay detectable bounded by 24 h/50/7 d full reconciliation/clock rollback; schema v1 no legacy v0 (missing/corrupt/unknown version → full PROPFIND); unknown JSON fields tolerated; responseFallbackReason does not simulate maxFiles/malformed-entry path checks (callers must check merge result); no Android/device tests; performance 10k entries ~0.34 s; P2 notes KDoc overclaim + 100k exact acceptance boundary test missing. SYNC-01/ARCH-04 — opt-in default OFF (`localHashCacheEnabled=false`; owner decision pending on default/UI wording); entries retained while disabled until cleared/evicted/import/rule/profile changes; same-size+same-mtime stale-hash risk inherent heuristic (strict verifyContents users keep off/clear; destructive/post-download/restore guards fresh); fixed caps (20k/rule, 50k total, 8 MiB UTF-8)/checkpoint cadence; hashing progress reuses SCANNING phase; no per-rule toggle; cache excluded from config/debug/diagnostics bundles/no archive; archive payload schema remains v1 so older strict readers reject new archives because `localHashCacheEnabled` is always emitted (new readers decode old archives); scope-validated update only; no cross-run background worker beyond inline checkpoints; no Compose/device instrumentation. No positive live DAV-02 server available (rclone lacks REPORT), so MockWebServer/fakes/unit tests remain primary harness; hashing tests are JVM/fake-FS/Store-level, not Android/device instrumentation.

## Historical v0.8 Phase 8d/8e suite: 1584 tests (1583 live-passed + 1 rclone skip; 79 suites) — Phase 8d/8e (merged locally at `6028808`; superseded by Phase 8f/8g above)

**Historical Phase 8d/8e snapshot: v0.8 Phase 8d/8e (SYNC-03 authenticated/digest-protected resume sidecars + QA-03 DAV protocol conformance tests) merged locally at `6028808`** (branch `feature/v1-webdav-sync`, 7 commits ahead of `origin/main` `983898e`; no local `main`; docs pending commit/push/CI; **unreleased**, version remains `0.7.0`/10; v0.7.0 released 2026-12-31 at `fb1a215`; `v0.8.0` pending owner). Commits since `983898e`: QA-03 `f7701c3` (`feat/v08-qa03`) + `bd23f94` test comment/citation cleanup, merge `b31ef1f`; SYNC-03 `33b83ae` (`feat/v08-sync03`) + `e4fae1c` (`feat/v08-sync03-fix`) + `3f6843a` final digest fix, merge `6028808`. **Main combined live-rclone verification on `6028808` passed** (`/tmp/opencode/v08-phase2b-live.log`, `EXIT:0`): **1584 total = 1583 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 79 suites**; lint debug+release clean (6 pre-existing hints), debug+androidTest APKs built. Worktree equivalents: SYNC-03 final `3f6843a` **1557 total = 1552 passed + 5 skipped, 76 suites** (`/tmp/opencode/v08-sync03-fix.log`); QA-03 `bd23f94` **1552 total = 1547 passed + 5 skipped, 78 suites** (`/tmp/opencode/v08-qa03.log`). +59 tests/+4 suites vs Phase 8c base `983898e` 1525/75: **SYNC-03 +32 tests/+1 suite** — new `ResumeSidecarTest` 11 (0.137 s), changed `CrossRunResumeTest` 30→51 (+21, 46.441 s), support `EngineTestSupport.kt` (no count change); **QA-03 +27 tests/+3 suites** — new `SyncCollectionConformanceTest` 9 (0.329 s), `DavLockConformanceTest` 5 (0.159 s), `WebDavClientConformanceTest` 13 (0.760 s) (XML sum 1.248 s). Main XML total **200.36 s**.

**Reviews/delta:** SYNC-03 3 specialist reviews (security/safety, implementation, tests/docs) all no P0/P1; P2s (binding omitted profile/server/local tree identity; final temp digest not rechecked; 7-day retention extended by zero-progress refreshes; `AndroidResumeKeyProvider` commit result ignored/multi-instance race/per-file Keystore overhead; cancellation during verification orphan temp; `resumeUsed` not cleared on full-200 reset; codec allows weak ETags; missing/weak tests; production key is wrapped random 32-byte secret not device-backed HMAC) fixed `e4fae1c`; delta found one remaining P1 (final digest guard skipped when `resumeUsed && resumeDigest==null` on ranged retry with `crossRunEligible=false`/key fail-closed) fixed `3f6843a` (digest maintained for every temp, `writeRaw` always updates/fails closed, final re-verification whenever resumed fails closed if absent, lazy `wa` open avoids zero-byte-retry mtime drift, full-engine auth/local-tree invalidation + password-absent sidecar tests); second delta no P0/P1 (P2 notes sidecar no-base-URL assertion checks hostname only; streaming SHA-256 now runs on every fresh download bounded/micro overhead; zero-byte mtime test slightly indirect; `REVIEW.md` §36). QA-03 1 read-only review no P0/P1; P2 comment/citation issues fixed `bd23f94` (RFC 5323 §5.17 internal cap 100000 wording, duplicate-href test, §3.8 literal comment + `MISSING_RESOURCETYPE` strictness note, distinct §9.10.8 example, parser-level no-DELETE-synthesis limitation); review noted strict fail-closed RFC example decisions (`REVIEW.md` §37).

**Phase 8d/8e gaps/limits:** SYNC-03 — best-effort tamper-evidence only (local attacker with app-private access + app Keystore/process access can forge; no device-backed HMAC), non-atomic in-place sidecar rewrite (torn writes detected via HMAC/structure not prevented), resume disabled fail-safe full redownload if key provider absent/Keystore failure, no sidecar/key support in ConfigArchive/backups, no Android/device instrumentation for `AndroidResumeKeyProvider` (pure JVM helpers + engine fail-closed tested), process-wide lock is process-local not cross-process, cache not invalidated after runtime wipe/corruption until process restart (fail-safe next start), zero-byte `wa` mtime edge, codec accepts weak ETags while engine enforces strong, unencrypted partial plaintext may persist locally up to 7 days. QA-03 — tests-only; partial PUT/chunk container not implemented/not covered; REPORT transport/token store/paging/engine fallback not implemented (raw OkHttp + direct parser tests only); L1 lock unwired (no WebDavClient LOCK/UNLOCK workflow); existing suites remain primary for exhaustive caps/fuzz/engine flows; suites overlap existing coverage moderately but add RFC literal/exact-wire/hostile cases; strict fail-closed RFC literal decisions (literal RFC 6578 §3.8/§3.9 examples omit requested `resourcetype` → `MISSING_RESOURCETYPE`; literal RFC 4918 §10.4.9 weak ETag with spaces rejected by strict RFC 9110 `etagc`; literal RFC 4918 §9.8.8/§9.9.6 empty `lock-token-submitted` rejected per §16 `(href+)`; sync-token `#` rejected; rclone numeric tokens rejected; `Second-0` rejected stricter than ABNF). No positive live DAV-02/DAV-07 server available (rclone lacks REPORT; live lock non-compliant), so MockWebServer/fakes remain the primary conformance harness.

## Historical v0.8 Phase 8c suite: 1525 tests (1524 live-passed + 1 rclone skip; 75 suites) — Phase 8c (merged locally at `122dec4`; superseded by Phase 8d/8e above)

**Historical Phase 8c snapshot: v0.8 Phase 8c (DAV-02 S1 sync-collection primitives, DAV-07 L1 lock primitives, XFER-09 transfer diagnostics + ARCH-08 local metrics/history) merged locally at `122dec4`** (branch `feature/v1-webdav-sync`, 12 commits / 3 merges ahead of `origin/main` `f100017`; docs pending commit/push/CI; **unreleased**, version remains `0.7.0`/10; `v0.8.0` pending owner). Commits since `f100017`: DAV-02 `d48e2ca` (`feat/v08-dav02-s1`) + `0d83a02` (`feat/v08-dav02-s1-fix`), merge `9095908`; DAV-07 `25f54bc` (`feat/v08-dav07-l1`) + `c6302be` (`feat/v08-dav07-l1-fix`) + `9a3d701` final fix, merge `910d62c`; XFER-09/ARCH-08 `25cde1e` (`feat/v08-metrics`) + `42c7118` (`feat/v08-metrics-fix`) + `4294241` + `43b59f2`, merge `122dec4`. **Main combined live-rclone verification on `122dec4` passed** (`/tmp/opencode/v08-phase2-live.log`, `EXIT:0`): **1525 total = 1524 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 75 suites**; lint debug+release clean (6 pre-existing hints), debug+androidTest APKs built. Worktree equivalents: DAV-02 S1 fix `0d83a02` **1450 total = 1445 passed + 5 skipped, 71 suites** (`/tmp/opencode/v08-dav02-s1-fix.log`); DAV-07 L1 fix `9a3d701` **1422 total = 1417 passed + 5 skipped, 71 suites** (`/tmp/opencode/v08-dav07-l1-fix.log`); metrics fix final `43b59f2` **1457 total = 1452 passed + 5 skipped, 73 suites** (`/tmp/opencode/v08-metrics-fix.log`). +123 tests/+5 suites vs Phase 8b base `f100017` 1402/70: **new suites** `SyncCollectionTest` 48 (0.149 s), `DavLockTest` 19 (0.687 s), `TransferDiagnosticsTest` 8 (0.003 s), `SyncMetricsTest` 30 (1.216 s), `StoreObservabilityTest` 3 (0.424 s) = +108 tests; **changed suites** `ConfigArchiveTest` 44→46 (53.041 s), `DavConditionalTest` 5→6 (0.042 s), `DebugBundleExportTest` 10→11 (1.444 s), `DiagnosticsBundleTest` 22→25 (2.879 s), `LogRedactionTest` 58→60 (7.533 s), `SecurityUiTest` 13→14 (0.059 s), `WebDavTransportAndStatusTest` 22→25 (1.512 s), `WebDavUrlAndCodecTest` 32→34 (0.038 s) = +15 tests; support `EngineTestSupport.kt` (no count change). Main XML total **189.325 s**.

**Reviews/delta:** 3 specialist reviews each group found no P0. DAV-02 P1s fixed `0d83a02` (contradictory ancestor/descendant and removed+changed hierarchy validation; `initialSync` context/`INITIAL_SYNC_REMOVED_ENTRY`/`WRONG_NAMESPACE` fail-closed; fallback/truncation/error fields cleared + `ok && complete` gating docs; status-gated flags; all-404 propstat → changed `propsUnavailable=true`; XML robustness; padded token/href rejected; negative size -1); delta verification no P0/P1 (P2 test gaps non-DAV responsedescription/stream initial-sync removal, expanded-name duplicate attrs via different prefixes, bounded hierarchy prefix allocation; `REVIEW.md` §33). DAV-07 P1 quadratic XML text accumulation + P2s (stream cap over-read, parseTimeout trim/controls, malformed percent escapes via RFC 3986 parity in DavLock+DavConditional, XML well-formedness leniency, all-lockentry cap, multistatus extraction, strict error models/href association/status mapping, case-insensitive ABNF, redacted toString, test gaps) fixed `c6302be`; delta P1 href percent escapes for lockroot/DAV:error + P2 propstat status line leniency fixed `9a3d701`; quick delta no P0/P1 (P2 `%Z` test gap; `REVIEW.md` §34). XFER-09/ARCH-08 P1s (unbounded persisted/displayed strings, cancellation/mid-run exception lost partial run counters, empty-state debug bundle shape changed) + P2s (unknown enum labels, global eviction accounting, duplicate quota-blocked diagnostic, encrypted unknown-size wire bytes, retry counter Digest/417, Logs card LazyColumn, DEFERRED coalescing, tests) fixed `42c7118`; delta found two P1s from `SyncedFileRecord.remoteSize=-1` (ConfigArchive reject export/import; Planner unknown-vs-unknown unchanged/churn) fixed `4294241` (`DownloadedFile.wireBytes`, `effectiveRecordRemoteSize` non-negative fallback, diagnostics wire -1 encrypted unknown only); second delta no P0/P1 production with two P2 test weaknesses fixed `43b59f2` (`REVIEW.md` §35).

**Phase 8c gaps/limits:** DAV-02 S1 protocol primitives only — default unused, zero behavior change, no `WebDavClient`/`RemoteApi` REPORT transport/retry/MockWebServer matrix (S4), no token/snapshot store/merge/reconciliation (S2/S3), no engine opt-in/fallback/safety wiring (S5), removed collections reported only, callers must pass origin + apply SafetyPaths/rule-root, no sync-token logging/redaction integration, intentional fail-closed strict shapes (multi-href, query/fragment hrefs, token `#`, padded values, non-declaration PIs), parser cannot prove initial-report completeness; `ctag` removed; owner decisions pending opt-in/fallback/removal confirmation/staleness/token persistence. DAV-07 L1 pure primitives only — not wired/no capability/UI/storage change; L2/L3+ deferred/research; live rclone v1.76.1 LOCK non-compliant strict rejection; locks advisory only (RFC 4918 §7.2); exact href matching only; owner decisions pending go-no-go/noncompliant policy/UI visibility/templates. XFER-09/ARCH-08 — failed-attempt bytes excluded, expiry sweeps/user conflict resolution not individual diagnostics, cancellation before/outside rule may lack history entry, repeated deferrals with changed reason/real run append (identical same-rule/reason coalesced), batch without history drops global eviction count, OkHttp internal transparent retries uncounted, no archive retention/import, logs remain capped 200, no Compose/device tests; no positive live DAV-02/DAV-07 server available (rclone lacks REPORT; live lock non-compliant), MockWebServer/fakes remain primary conformance harness. Research `/tmp/opencode/dav02-dav07-research.md` (557 lines) completed; no owner decisions claimed.

## Historical v0.8 Phase 8b suite: 1402 tests (1401 live-passed + 1 rclone skip; 70 suites) — XFER-04 bandwidth limits (merged locally at `8ab3752`; superseded by Phase 8c above)

**Historical Phase 8b snapshot: v0.8 Phase 8b (XFER-04 bandwidth limits) merged locally at `8ab3752`** (branch `feature/v1-webdav-sync`, 3 ahead of `origin/main` `7781f62`; Phase 1 docs/PR baseline `7781f62`; docs pending commit/push/CI; **unreleased**, version remains `0.7.0`/10; `v0.8.0` pending owner). Commits since `7781f62`: `5f65bbe` feature (`feat/v08-bandwidth`), `3fad070` review fixes (`feat/v08-bandwidth-fix`), merge `8ab3752`. **Main combined live-rclone verification on `8ab3752` passed** (`/tmp/opencode/v08-bandwidth-live.log`, `EXIT:0`): **1402 total = 1401 passed + 1 rclone skip, 0 failures/errors, 70 suites**; lint debug+release clean (6 pre-existing hints); debug+androidTest APKs built. Worktree `/tmp/opencode/wt/v08-bandwidth-fix` XML: **1402 total = 1397 passed + 5 `LiveWebDavTest` skipped, 0 failures/errors, 70 suites**. +55 tests/+2 suites vs Phase 1 baseline 1347/68: **new suites** `BandwidthTest` 33 (1.731 s), `BandwidthUiTest` 5 (0.015 s); **changed suites** `ConfigArchiveTest` 43→44, `RulesAndWorkerTest` 44→46 (+2; Phase 1 docs listed 45, actual base test/XML count is 44), `WebDavClientTest` 74→86, `WebDavUrlAndCodecTest` 30→32. Main XML total ~187.7 s; worktree ~136.5 s.

**Reviews/delta:** 3 specialist reviews (safety, implementation, tests/docs) no P0; P1 production pause/cancel did not interrupt bandwidth waits + P2s (limiter debt refund, skip pacing, write bounds, real-time concurrency test flake, conflict-resolution metered wiring, sampled-once profile, corrupt fail-open docs, test gaps) fixed `3fad070`; **delta verification complete: no P0/P1, all P1/P2 closed**; one P2 doc-only note: `sync/Bandwidth.kt:45` KDoc still calls the `cancelled` predicate “test-only” although production download hard-cancel uses it (`WebDavClient.kt:227`), contradicted by `Bandwidth.kt:188-190,228-232` (`REVIEW.md` §32).

**Phase 8b gaps/limits:** no cross-rule concurrency (rules sequential, fresh limiters per rule run); pause/cancel upload finish-at-link-speed residual (current PUT finishes intact, no partial remote overwrite); sampled-once network profile (mid-run Wi-Fi→mobile handoff keeps limits until next run); corrupt persisted values fail open to unlimited/inherit documented; no separate bandwidth schedule/window (existing schedules/conditions gate runs); no Compose/device instrumentation tests. Test gaps closed in `3fad070`: worker metered hint precedence, VM helper, factory→client integration, injected cancel predicate, encrypted/quota/checksum composition, 206 shared limiter, control bypasses stat/probe/quota/MOVE/COPY.

## Historical v0.8 Phase 1 suite: 1347 tests (1346 live-passed + 1 rclone skip; 68 suites) — Phase 1 (merged locally at `c88a7b9`; superseded by Phase 8b/8c above)

**Historical Phase 1 snapshot: v0.8 Phase 1 merged locally at `c88a7b9`** (branch
`feature/v1-webdav-sync`, 4 ahead of `origin/main` `7017f67`; docs pending
commit/push/CI; **unreleased**, version remains `0.7.0`/10; `v0.8.0` pending
owner). Commits: `73097dc` ARCH-07/QA-04 tests/scripts (`feat/v08-perf-fuzz`),
`1515a11` DAV-08/09/13 feature (`feat/v08-dav`), `56aae78` DAV review fixes
(`feat/v08-dav-fix`), merge `c88a7b9`. **Main combined live-rclone
verification on `c88a7b9` passed** (`/tmp/opencode/v08-phase1-live.log`,
`EXIT:0`): **1347 total = 1346 passed + 1 rclone skip, 0 failures/errors, 68
suites**; lint clean (6 hints); debug+androidTest APKs built. Worktree
equivalents: `/tmp/opencode/wt/v08-perf-fuzz` **1295 total = 1290 passed + 5
`LiveWebDavTest` skipped, 0 failures/errors, 66 suites**; `/tmp/opencode/wt/v08-dav-fix`
**1331 total = 1326 passed + 5 skipped, 0 failures/errors, 66 suites**.
+68 tests/+4 suites vs v0.7.0 baseline 1279/64: **new suites**
`PerformanceHarnessTest` 9 (main XML 3.081 s; full perf-harness report
suite_time 2.525 s; marker elapsed 55–769 ms against 10–15 s ceilings),
`FuzzPropertyTest` 7 (1.876 s), `QuotaAndChecksumTest` 33 (1.961 s),
`ServerPresetsTest` 11 (0.033 s); **changed suites** `ConfigArchiveTest`
42→43, `PropfindParserTest` 19→20, `ServerSettingsUiHelpersTest` 13→14,
`WebDavClientTest` 72→74, `WebDavUrlAndCodecTest` 27→30; support
`EngineTestSupport.kt`. Total XML time ~170.4 s.

**Reviews:** perf/fuzz 1 review no P0/P1 (P2 notes: non-atomic report write;
formatter-sensitive XML parsing; no script self-tests for some flags;
wall-clock fuzz assertion; reference oracle shares filter methods;
`REVIEW.md` §30). DAV-08/09/13 3 specialist reviews no P0, P1s (upload checksum
mismatch lost next-run BASELINE silent acceptance; encrypted/padded quota
undercount) + P2s fixed `56aae78`; delta verification complete no P0/P1 (P2
note double late-quota skip note; `REVIEW.md` §31).

**Phase 8a gaps/limits:** quota no Depth-1 fallback/cross-rule cache/periodic
refresh/stale race, 206 partial response Digest ignored, no corrupt-remote
rollback; checksum no vendor Nextcloud/ownCloud props, capability fields stay
unknown, legacy APIs unchanged, corrupt remote not auto-deleted, streaming
verify cancellation limit, integrity marker requires explicit conflict
resolution/transfer; presets no silent fallback/rule rewriting/Compose
instrumentation tests, same-size remote edit window before next listing when
stat disabled (fail-closed pre-mutation unless weak compat on); performance
harness XML parsing formatter-sensitive, report write non-atomic, no
self-tests for some script flags, no PBKDF2 benchmark/fuzz; fuzz property tests
wall-clock assertion, shared filter reference oracle, and no
sidecar/chunk-manifest/conflict-policy-matrix/version-rotation/KeyStore crypto
fuzz yet.

**Historical release baseline: v0.7.0 released 2026-12-31 at `fb1a215` (annotated tag `v0.7.0`; version `0.7.0`/10; GitHub Release published/verified)**. Release workflow `52925532793` succeeded; assets `webdav-sync-v0.7.0.apk` (2,565,681 B) + `SHA256SUMS`; downloaded checksum verified `ca9bdd1c62fcf0c7b77d8141cafcca11ac6ae933bd2e9d4183b5ccbb736f39bd  webdav-sync-v0.7.0.apk`; `apksigner` V3 signer DN `CN=WebDAV Sync, OU=Release, O=npnpatidar, L=India, ST=India, C=IN`, cert SHA-256 `b56f9df1b3e937f40c8194752ef3f06732666c7a6bb9a43b85595a5ad3aa948d`; artifacts in `~/Download/webdav-sync-v0.7.0.apk` + `.SHA256SUMS` and `~/Download/webdav-sync-v0.7.0/`. Main CI on release commit `fb1a215` green (`52923520195` build + live-webdav). Local signed release build on `fb1a215` passed full unit/lint/debug/androidTest/assembleRelease (1279 tests, 0 failures); local APK SHA-256 `6faa11d3183e98a2c7342fe09218d3c5e25dae4197bec33a326548f80088ab24` differs from the published CI-built asset due non-reproducible build (published asset is authoritative; cert SHA matches). **Historical release metadata:** **Pre-v0.8 mainline HEAD:** `81ccd57` post-release QA-07 release-check V3 parser hotfix (`fix: parse V3 apksigner signer output in release check`), CI green `52927249026`, then post-release docs `7017f67`; tag `v0.7.0` remains at `fb1a215`. **Historical Phase 1 development snapshot at `c88a7b9`** (unreleased; version `0.7.0`/10; `v0.8.0` pending owner). Phase 8 polish code at **`b6c80b1`** (feature `20d9ed6` `feat/v07-polish`, merge `b6c80b1` onto Phase 7 docs `255d73f`; certificate expiry warnings + capability report copy/share UI; built into v0.7.0). **Worktree polish
`/tmp/opencode/wt/v07-polish` XML: 1279 total = 1274 passed + 5
`LiveWebDavTest` skipped, 0 failures/errors, 64 suites**.
**Main combined live-rclone verification on `b6c80b1` passed (`/tmp/opencode/v07-phase8-live.log`, `EXIT:0`)**
(1279 total = 1278 passed + 1 rclone skip, 0 failures/errors, 64 suites). +7 tests/+1 suite vs Phase 7
baseline 1272/63: new `CertExpiryUiTest` 6; changed
`ServerSettingsUiHelpersTest` 12→13 (+1). `lintDebug` + `lintRelease` clean
(6 pre-existing hints); debug + androidTest APKs built. Version is
**`0.7.0`/10**; prior `v0.6.0` is **released** at `f4ce09a` (tag `v0.6.0`;
2026-12-29; 557 tests across 29 suites). Prior **`v0.5.1` released 2026-12-28
at `727cb39`** (468 tests; historical). Historic Phase 7 (`81f8535`, docs `e83ac33`, 1272/63),
Phase 6 (`2aaee30`, docs `e83ac33`, 1234/62), Phase 5 (`436c9e4`,
docs `92c9d3a`, 1208/61), Phase 4b (`198d28e`, docs `ffc8d1e`, 1124/56),
Phase 4 backends (`5b1729a`, docs `ffc8d1e`, 1054/52), Phase 3c
(`f8af5d3`/`0836f9c`/`d260a6f`/`d629a1c`, docs `f74e841`, 947/49), Phase 3
(`4f91d4c`, docs `e23e95e`, 892/46), Phase 2
(`53c2e5b`/`e505a24`/`d772c00`/`5a27d4d`/`64d5a2e`, docs `3b8c3c8`, 709/37)
and Phase 1 (`5f4442a`/`68dbb61`/`95416d5`, docs `677c09f`, 631/34) are
historical. Pre-v0.8 mainline HEAD was `81ccd57` (post-release QA-07 parser
hotfix, CI green `52927249026`), then post-release docs `7017f67` on
`origin/main`; tag `v0.7.0` remains at `fb1a215`. **Historical Phase 1 was
merged locally at `c88a7b9`**, superseded by Phase 8b (`8ab3752`) and current
Phase 8c at `122dec4` (unreleased, version `0.7.0`/10; `v0.8.0` pending owner).

**Reviews:** Phase 8 polish 2 specialist reviews found **no P0/P1** (P2
notes: EXPIRING_SOON warning uses error red styling; stale CA expiry warning
lingers briefly when same profile CA changes because server cards reparse in
LazyColumn on dispose/re-enter with no session cache; `CertExpiryUi` size cap
applied after trim/isBlank for direct huge input (App paths bounded);
share-failure clipboard fallback is marked error color; no Compose
instrumentation tests; pinned cert fingerprint expiry UNKNOWN; `REVIEW.md`
§29). Historical Phase 7 reviews: QA-07 3 specialist reviews found P1 host-specific `env.sh`
breaking the GH workflow + P2s, fixed `ab57250`; delta complete **no P0/P1**
(P2 notes: checksum filename alias `app-release.apk` allowed for renamed APK,
rollback only five `env.sh` vars/PATH, readiness diagnostics lacks rclone
log, parser no nested block comments/triple quotes, ambient requires
`JAVA_HOME`/java + `ANDROID_HOME` with build-tools `aapt2` and any set
`WEBDAV_AAPT2_OVERRIDE` valid; `REVIEW.md` §27). MediaStore 3 specialist
reviews found **no P0**, P1s (dedupe skipped locals/records, Android 14
partial access, `RecoverableSecurityException`/expiry uncaught, MIME/
collection corruption/API 26–28 writes, template claim mismatch, dedupe
perf) + P2s fixed `0205de4`; delta complete **no P0/P1** (P2 notes expiry
single edge/unreadable dedupe re-read fixed `81f8535`; instrumentation
coverage gap; `REVIEW.md` §28).

**Release checklist self-tests + gaps:** `scripts/release-check-test.sh`
runs **220 assertions** against stub binaries (clean git/version/tag/changelog/
docs, env sourcing/rollback/ambient, Gradle task matrix/signing detection,
test XML parsing, live readiness/timeouts/TERM→KILL cleanup, APK CN/SHA256/
`SHA256SUMS` filename binding, portable build-tools selection, atomic
report, secrets, and post-release hotfix `81ccd57`: legacy `Signer #N` and
`Vx.y Signer:` v3 output, real v0.7.0 sample, mixed-output dedupe,
multi-signer all-CN check, SHA-1/MD5 ignored, missing/SHA-1-only/no-signer
failures, `--expected-cn`/`RELEASE_CHECK_EXPECTED_CN`). Script is 1422 lines.
Actual real v0.7.0 APK parsing now passes the APK signature check
(`81ccd57`; local worktree clean-git failure when tested was only because the
tree was dirty). Not covered: real GitHub Actions workflow execution, real
Gradle/Android SDK builds, nested block comments/triple quotes in version
parser, rollback beyond five env vars/PATH, rclone log in readiness
diagnostics (self-tests still use stub `apksigner`).

**MediaStore test gaps / limits:** no device/instrumented MediaStore tests
(pure JVM `MediaStoreLayoutTest` 14 covers layout/filtering/collision/cap/
permission helpers; fake-FS `EngineSafetyTest` covers routing/writes/fail-
safe flows; instrumented APK compiled only). Android 14 partial media
selection is unsupported for sync (fail-closed), `RecoverableSecurityException`
consent flow not implemented, API<29 writes/downloads unsupported, allowed
top-level dirs limited to DCIM/Pictures/Movies/Download, 50k per-collection
cap, cross-rule SAF↔MediaStore overlap not auto-detected (MediaStore expiry
skipped while any other enabled rule exists), dedupe is local-within-run only
(no cross-run/remote hash dedupe; skipped duplicates are unrecorded and may
be rehashed later if no record exists), legacy `DATA` deprecated.

Historical Phase 6 verification (`2aaee30`, docs `e83ac33`): **1234 total =
1233 passed + 1 rclone skip, 62 suites**; fix2 worktree 1234 = 1229 passed +
5 skipped, 62 suites; +26 tests/+1 suite vs Phase 5 1208/61 (new
`AutomationRuntimeTest` 25; changed `ConfigArchiveUiTest` 21→22;
`RulesAndWorkerTest` 44 unchanged count; `AutomationContractTest` 18/
`AutomationLinksAndPluginTest` 14/`ConfigArchiveTest` 41/SyncEngineTest 87
unchanged); automation runtime P0/P1 fixed `c077603`/`74e8499`, final delta
no P0/P1; `REVIEW.md` §26.

**Historical Phase 4b verification** (`198d28e`, docs `ffc8d1e`): **1124
total = 1123 passed + 1 rclone skip, 56 suites**; worktree UI fix 1092/54
(1087+5), automation fix 1086/54 (1081+5); UI P0 merge-import secret wipe +
P1s fixed `82b4aaa`, automation P1 audit health/schedule fixed `cf9f062`;
delta complete no P0/P1; `REVIEW.md` §§22–23.

**Historical Phase 4 backend verification** (`5b1729a`, docs `ffc8d1e`):
**1054 total = 1049 passed + 5 `LiveWebDavTest` skipped, 0 failures/errors, 52
suites** in worktree `/tmp/opencode/wt/v07-transfer-fix2`; main live-rclone
verification on `5b1729a` passed (`/tmp/opencode/v07-phase4-live2.log`,
`EXIT:0`): **1054 total = 1053 passed + 1 rclone skip, 52 suites**; +107
tests/+3 suites vs Phase 3c 947/49; `REVIEW.md` §§20–21.

**Historical Phase 3 verification** (`4f91d4c`, docs `e23e95e`): **892 tests
total across 46 suites = 891 passed + 1 rclone skip, 0 failures/errors** with
live rclone; non-live equivalent 887 passed + 5 skipped; +183 tests/+9 suites
vs Phase 2 709/37 — new `CronExpressionTest` 8, `ScheduleEvaluatorTest` 26,
`ExpandedConditionsTest` 9, `LogRedactionTest` 48, `DiagnosticsBundleTest`
20, `AppLockPolicyTest` 15, `ScheduleFormUiTest` 20, `ConditionFormUiTest` 5,
`DiagnosticsUiTest` 6; changed `RulesAndWorkerTest` 12→24,
`SyncEngineTest` 68→69, `WebDavUrlAndCodecTest` 17→19,
`SyncPresentationTest` 16→27, `RuleConditionsTest` 7→7 (content updated);
final UI delta verification complete no P0/P1 (P2 notes `REVIEW.md` §§16–18);
live passed 892/891+1.

**Historical Phase 2 verification** (`64d5a2e` on Phase 1 docs `677c09f`,
docs `3b8c3c8`): **709 tests total across 37 suites = 704 non-live passed + 5
`LiveWebDavTest` skipped, 0 failures**; live-rclone verification on main
passed **709 total = 708 passed + 1 rclone skip, 37 suites**; final delta
verification complete no P0/P1 (P2 notes in `REVIEW.md` §15).

**Historical Phase 1 verification** (`95416d5` on `2ea53d1`, docs `677c09f`;
unreleased): 3+3 reviewers complete, fixes in `95416d5`, delta verification
complete: no P0/P1 (P2 notes in `REVIEW.md` §14); **631 tests total across 34
suites = 626 non-live passed + 5 `LiveWebDavTest` skipped, 0 failures**; new
`ServerCapabilitiesTest` 10, `WebDavTransportAndStatusTest` 11,
`TlsProxyTest` 15, `Phase1bFixesTest` 17, `ServerSettingsUiHelpersTest` 9;
`PropfindParserTest` 15→18, `WebDavPathsTest` 4→9,
`WebDavUrlAndCodecTest` 12→16; lint debug+release clean; androidTest APK
compiled. Historical live-rclone verification on Phase 1 main passed at that
time: **BUILD SUCCESSFUL — 631 total = 630 passed + 1 skipped, 0 failures, 34
suites** (4/5 `LiveWebDavTest` pass, 1 rclone precondition skip;
`/tmp/opencode/v07-merge-live.log`, `EXIT:0`). Test-only TLS fixtures live
under `app/src/test/resources/tls/` (CA/server/client RSA-2048/SHA-256 incl.
expired/future fixtures; passwords `serverpass`/`clientpass`; valid to 2036;
not packaged).

**Historical released v0.6.0 verification** (`f4ce09a`; release-prep docs
`15ae7f8`, CI green `52446140010`): merged-tree live-rclone verification passed
at `c0eba36` — **BUILD SUCCESSFUL — 557 total = 556 passed + 1 skipped, 0
failures, 29 suites** (4/5 `LiveWebDavTest` pass, 1 rclone precondition skip);
without live env **557 total = 552 non-live passed + 5 `LiveWebDavTest`
skipped**, 0 failures/errors across **29 suites**; `lintDebug` + `lintRelease`
clean (6 pre-existing hints). Batch A 3 reviews + Batch B 3 reviews done,
consolidated fixes applied, delta verification complete: no P0/P1 (P2
test-coverage notes: no direct cancel inside `moveLocalToTrash` copy-drain
test, `resolveConflicts` success-log listing diagnostic note not directly
tested, pre-existing blank-ETag mtime-unknown size-only fallback; code correct
by inspection). Deltas vs v0.5.1 468: new `CrossRunResumeTest` 30,
`ReplaceFallbackTest` 9, `WeakCompatTest` 17; `WebDavUrlAndCodecTest` 11→12;
`ContentHashTest` 3 and `VerifyContentsTest` 30 unchanged from `8b8c050`.

**Historical merged `feat/verify-contents` verification** (merged locally as
`8b8c050` on `f3502ad`/`727cb39`; docs `481b425`): merged-tree live-rclone
verification passed (**500 total = 499 passed + 1 skipped**, 4/5
`LiveWebDavTest` pass, 1 rclone precondition skip, 26 suites; without live env
495 passed + 5 skipped); delta verification complete: no P0/P1; remaining P2
notes documented.

**Historical v0.5.1 live verification** (hash hardening at `af0315e` on
`82b255e`, pushed through `880aa32`, CI `Build & Test` green `52070898662`;
merged-tree `:app:testDebugUnitTest :app:lintDebug :app:lintRelease
:app:assembleDebug :app:assembleDebugAndroidTest --rerun-tasks` with
`WEBDAV_TEST_URL`/`USER`/`PASSWORD` against rclone, results in main
`app/build/test-results`): **BUILD SUCCESSFUL — 468 total = 467 passed + 1
skipped, 0 failures** (4 of 5 `LiveWebDavTest` pass; 1 precondition test skips
on rclone); `lintDebug` + `lintRelease` clean; without live env 463 passed + 5
skipped. The released v0.5.0 live rclone verification at `a9e9a61` was **419
tests total = 418 passed + 1 skipped, 0 failures/errors** (414 non-live passed,
4 of 5 `LiveWebDavTest` passed, 1 precondition skipped on rclone; without live
env 414 pass + 5 skipped). Per-suite counts below are read from the current
v0.8 Phases 8i–8l main live XML `app/build/test-results/testDebugUnitTest/TEST-*.xml`
results (`906074b`, 1851 total / 91 suites; combined live-rclone verification
passed); rows updated for Phases 8i–8l new/changed suites and otherwise reflect
the latest verified suite counts.

| Suite | Tests | Focus |
|---|---|---|
| `ServerCapabilitiesTest` | 16 | DAV-01 probe: normal WebDAV capabilities (DAV classes, methods, Depth-0/1, ETag, quota, sync-collection advertisement, reports), conservative defaults without OPTIONS headers, weak root ETag, auth failure without throwing, forbidden + Depth-0 rejection with Depth-1 fallback, 405 on OPTIONS/all PROPFIND depths, redirects reported/not followed, HTML/malformed multistatus without crash, empty multistatus, connection failure in errors; Phase 5 deep probe fields (COPY/MOVE/LOCK/UNLOCK, supportedlock 200 propstat write scopes only, malformed/negative quota null, unlockSupported/partialPutSupported/digestChecksumSupported null-unknown, computed copyMoveSupported, legacy JSON compat), extended recommendations, pure share/copy helpers strict allowlisted/STRICT redaction/presence flags/counts/non-standard dropped/bidi-format stripping BMP/surrogate-safe caps/no credentials URLs usernames, aliases same pipeline |
| `WebDavTransportAndStatusTest` | 25 | DAV-06/DAV-10, Phase 8c status mapping for 408/412/500/502/504 + `requestRetryCount` tracking retries per operation including Digest-auth replay: timeouts/protocols applied+clamped, HTTPS-only rejects plain HTTP/accepts HTTPS, Expect only on PUT when enabled, retries disabled (1 attempt) and clamped at 10 attempts, retry interceptor honours delta/HTTP-date Retry-After without long sleep, Retry-After parser seconds/HTTP dates/invalid/cap, 413/423/424/507/429 status messages with HTTP-date, MOVE 207 per-resource failures, DELETE/PUT 207 failures, risky Unicode/path encoding exactly once, root-prefix/multiple slashes/long names; Phase 5 global cancellable 429 backoff tracker monotonic deadline/seconds/HTTP-date cap 60s/0 disables/fallback 1s/extend-only/50ms cancellation slices OkHttp cancel+interrupt+concurrent extension, conditional client overloads If/If-Match/If-Unmodified-Since precedence+validation before network+omitted If-Unmodified-Since, COPY Destination base+encoded path/Overwrite default F/optional T/not retried/201-204-412-409-207 strict all-2xx or capped failure/423-424-507 mapping, RemoteApi default methods backward-compatible, strict IMF-fixdate GMT formatter |
| `TlsProxyTest` | 15 | DAV-03/DAV-05/SEC-05: custom CA PEM parsing (multiple DER + metadata), PKCS#12 metadata/clear errors, chain info + private-key validation, parser caps in core, pinned fingerprint 64-hex + time validity, TOFU fetch uses client cert/proxy and is cancellable, secret resolver contexts/unreadable secrets, custom CA trusts test server and pin takes precedence, mTLS client cert required server works with PKCS#12/fails without, HTTP proxy absolute-URI + 407 Basic challenge, direct proxy without credentials no auth header, persistent 407 stops without loop, TLS CONNECT through proxy with custom CA, SOCKS proxy + invalid proxy validation, profile client factory wires every transport/TLS/proxy/secret field |
| `Phase1bFixesTest` | 17 | Phase 1 review fixes: mixed propstat non-2xx except 404 combined reasons, missing href/status rejected + malformed status, 207 failure message sanitization/cap, capability headers merged only successful/405, strict quoted strong/weak ETag strength, non-collection/404 root props, probe never throws for malformed/relative URL, HTTP-date literal GMT/UTC/ISO-Z only, Expect 417 retried once preserving create-only, putReplace 417 fallback/persistent 417 message, all non-retryable 4xx/207 real HTTP failures never recovered, timeout/5xx/network upload remain ambiguous/recoverable, injected OkHttp timeouts/no redirect enforcement, maxRequestAttempts semantics + profile clamping, strict listing status lines, multistatus failure count/detail caps, HTTPS/embedded credentials validated before TLS/proxy/key material |
| `ServerSettingsUiHelpersTest` | 14 | UX-06/SEC-05/DAV-08/DAV-13 UI helpers: capability summary sections/quota/notes/errors, weak/missing ETag + missing Depth-0 recommendations, report lines capped/sanitized, capped stream read + cancellation, form draft validation normalizes and handles proxy/TLS errors, capability save resolution uses only matching fingerprint and clears stale, formatting helpers stable, transport parsing clamps like client/rejects invalid fields, proxy parsing matches client validation; Phase 5 deep capability sections/recommendations and share/copy helper sanitization/caps/aliases without credentials/URLs/usernames; Phase 8 capability report action UI hidden without report, safe static copy/share labels/descriptions/feedback without leaking server data; v0.8 quota presentation labels `reported at last connection test`/IEC formatting and quota/preset UI helpers |
| `CertExpiryUiTest` | 6 | Phase 8 SEC-05 cert expiry warnings: injected clock + configurable threshold boundaries/day ceiling/overflow guards, PEM/DER/Base64/PKCS#12 fixtures parse expiry, malformed/blank never throw, custom CA bundle earliest expiry + client chain leaf selection, warning messages only actionable states and safe/local-date strings, pinned SHA-256 fingerprint-only UNKNOWN with no warning |
| `PerformanceHarnessTest` | 9 | v0.8 ARCH-07 deterministic benchmarks: 10k/100k planner ~6 s ceilings, encrypted conflict-heavy, 50k filters, 10k-entry multistatus XML, 16 MiB streaming SHA-256 hash, 10k Unicode URLs/paths, 5k URL normalization, 10k StateCodec, PERF markers |
| `FuzzPropertyTest` | 7 | v0.8 QA-04 deterministic seeded fuzz/property: filter never throws/fail-closed, Planner invariants across modes/encrypted/tombstones/filters, hostile XML depth/node caps, URL/path roundtrip/no-double-encoding, StateCodec corrupt JSON, pre-KDF ConfigArchive malformed headers, LogRedaction random-secret leak |
| `QuotaAndChecksumTest` | 33 | v0.8 DAV-08/09: quota validation/formatting/IEC/used%/preflight matrix; fetchQuota root Depth-0 non-mutating/structured unsupported/malformed/HTTP/network/redirect/cancellation; uploadWireBytes WDS3/WDS4 padded ciphertext sizes; engine preflight once per rule/blocks uploads before MKCOL-transfer/downloads-deletes continue/actual blocked count/fail-open notes/unknown-size known-overflow/late-conflict budget/replace & conflict-copy ciphertext sizes; worker quota-only immediate failure vs mixed retry/dedicated wording/hint/no retry; strict getcontentmd5 + Digest parsing/aliases/oversize/strongest alg/constant-time/streaming DigestSet; Want-Digest + checksum-aware GET/PUT/HEAD responses + digest-auth replay/417; PROPFIND checksum props malformed ignore; engine download listing+GET wire-byte verify before decrypt/mismatch discard/protect; integrity marker persistent blocks BASELINE/silent replace, Planner conflict/local re-upload/no local deletion/no conflict-copy corrupt remote, explicit KEEP_LOCAL/KEEP_REMOTE resolution, verified transfer clears marker; encrypted/spooled upload response checksum + recovery HEAD; 206 partial Digest ignored |
| `BandwidthTest` | 34 | v0.8 Phase 8b XFER-04: pure limits/validation/format/resolve global+rule+metered conservative mapping, token bucket burst pace/aggregate concurrent deterministic/injectable clock/sleep/interrupt/cancel predicate/refund no-double charge/unlimited no-op/overflow chunk split, wrappers read/write/skip/mark-reset bounds validation/before-sleep/len-zero/close/error propagation, client upload/download throttling + progress/checksum/417/206 shared limiter/control request bypass/unlimited no sleep, injected cancel predicate upload release-complete whole body/download abort, encrypted ciphertext composition/quota/safety, production RemoteFactory→client runtime wiring, engine effective limits metered/unmetered, worker metered hint fallback + live snapshot precedence, StateCodec/ConfigArchive strict validation/legacy/corrupt normalization, RuleIdentity ignores bandwidth overrides; Phase 8h verification pause/cancel abandon-progress and verification retry accounting/limits coverage |
| `BandwidthUiTest` | 5 | v0.8 Phase 8b XFER-04 UI helpers: Settings 4-field validation 0/max/reject blank/non-numeric/out-of-range, per-rule blank=inherit/explicit 0=unlimited/override round-trip, FormPreservation carries settings and rule overrides, effective summaries reflect rule overrides and app defaults, field/placeholder round-trip |
| `ServerPresetsTest` | 11 | v0.8 DAV-13: preset stable IDs/explicit field-only apply preserving other fields; exact change descriptions/risk/confirmation text; recommendation filtering active/no-op/healthy/unknown/target next applicable; combined LEGACY_COMPAT+NO_DEPTH0_STAT retained risk; StateCodec new profile fields/legacy defaults/roundtrip; engine profile weak flag/platform weak OR, disableDepth0Stat skips upload stat + fails closed pre-mutation replace/delete/conflict unless weak enabled; same-size edit next-listing risk window; UI quota/preset helpers |
| `SyncCollectionConformanceTest` | 9 | v0.8 Phase 8e QA-03 RFC 6578 sync-collection conformance: MockWebServer/real-client REPORT request bodies (§6.1 element order/namespace/escaped token/nresults/listing props), §3.8–§3.13 response examples adapted for requested `resourcetype` (literal §3.8/§3.9 examples omit it → `MISSING_RESOURCETYPE` fail-closed), changed/removed/403 traversal/507 truncation/hierarchy/initialSync validation, §5.1 `If` header, hostile/malformed XML caps/no leaks/hangs, exact request counts |
| `DavLockConformanceTest` | 5 | v0.8 Phase 8e QA-03 RFC 4918 L1 lock conformance: LOCK create/refresh/UNLOCK builders/XML escaping/Depth/Timeout/Coded-URL tokens, lockdiscovery/supportedlock/DAV:error/multistatus examples + error/status mapping, hostile inputs, rclone bare numeric token rejection, `Second-0` stricter rejection |
| `WebDavClientConformanceTest` | 13 | v0.8 Phase 8e QA-03 real-client/MockWebServer conformance: conditional `If`/ETag/If-Match/If-Unmodified-Since, COPY/MOVE/207 multistatus/status sanitization/path encoding, quota root Depth-0 non-mutating PROPFIND, Want-Digest/Digest checksum GET/PUT/HEAD/Range/PROPFIND + malformed inputs, capability probe OPTIONS/PROPFIND fallback, exact request counts/no leaks/hangs |
| `WebDavPathsTest` | 9 | DAV-12: normalization trim/collapse/traversal drop, URL join segment encoding, `.enc` suffix round-trip, edge segments encoded exactly once, dot/slash traversal safe, whitespace semantics trim root/preserve segments, root prefix/Unicode/leading slashes preserved, very long names encoded without truncation |
| `PropfindParserTest` | 20 | linear tokenizer parser: namespaces/prefixes, encoded names, real HTTP-date formats GMT, self-closing lengths, propstat 404-before-200, missing status, Nextcloud fixture, truncation/garbage rejection, hostile-input linear time, 5000 entries, decoy properties, single XML unescape, multistatus outcome per-resource/status failures, root capability props self-entry reports/quota; Phase 5 supportedlock parsing 200 propstat/write scopes only and malformed/negative quota null; v0.8 listing checksum props getcontentmd5/checksum/digest parsing and malformed-ignore note |
| `WebDavUrlAndCodecTest` | 35 | URL validation/normalisation (scheme, userinfo, query/fragment), legacy URL userinfo detection/stripping, state JSON codec round-trips incl. trash/padding/folder flags, Phase 8c observability collections round-trip/legacy defaults/corrupt/bounds + oversized fields fail-closed and corrupt enums normalized, `localHash` (and legacy default null) + legacy defaults, legacy log defaults, unknown keys, corrupt fallback; `verifyContents`/`allowWeakServerEtags` legacy defaults/round-trip/not identity; TLS fingerprint/auth fields, profile transport controls + legacy defaults, TLS/proxy/capability fields + legacy defaults, legacy `retryCount`→`maxRequestAttempts` migration/encode; Phase 2 advanced filter fields round-trip + legacy defaults; Phase 3 schedule/condition/priority fields round-trip + legacy defaults; Phase 3c app-lock/redaction fields round-trip/legacy defaults/safe normalization of corrupt persisted timeout/flags/unknown redaction, form preservation keeps security/privacy fields; Phase 4 `hideNotificationContent` legacy default false/round-trip/corrupt non-boolean fails closed true preserving other fields/corrupt whole settings JSON fallback true with ok=false; baseUrl Unicode/edge encoding exactly once; Phase 5 safety global defaults/override round-trip/legacy defaults/safe normalization, allowMassDeletes/approval bounds, capability legacy JSON defaults; Phase 5 worker safety-blocked SUCCESS vs mixed errors + Explainable safety branch; Phase 7 MediaStore fields/sentinel normalization, invalid sentinel fail-closed, ConfigArchive rejects invalid source/sentinel, source in RuleIdentity not dedupe; v0.8 profile compatibility preset fields round-trip/legacy defaults, corrupt non-boolean profile preset fields fail profile decode, `SyncedFileRecord.integrityMismatch` round-trip/legacy false, form preservation keeps new fields; Phase 8b bandwidth settings/rule overrides round-trip/legacy defaults/corrupt normalization and form preservation preserving bandwidth fields; Phase 8k sync listing states map codec round-trip/legacy default/corrupt/oversize backup outer cap deterministic eviction |
| `CronExpressionTest` | 8 | Phase 3 5-field numeric cron parser: valid lists/ranges/steps/DOW 0/7 Sunday, invalid syntax/ranges/field count/names/`?`/`L`/`W`/`#`/`@` rejected with errors, Vixie star-flag DOM+DOW AND/OR semantics (incl. `*`/`*/step`), `matchesDate`/`matchesTime`/`matches`, bounded LRU parse cache, 400-year feasibility (Feb 29/weekdays/century gaps), parse error behavior |
| `KeystoreCryptoTest` | 4 | JVM framing: versioned + context AAD, legacy unversioned decrypt, legacy blob whose random IV starts with 0x01, tamper failure |
| `VerifyContentsTest` | 30 | opt-in verifyContents (planner hash mismatch in all modes, null-hash fallback, remote-change combinations, engine two-way/upload-only replace vs download-only conflict, off/requires-propagateEdits no prehash, hashes only extension-visible files, unreadable hash fallback, legacy null-hash migration then next same-size edit, migration hash reuse/unreadable not reopened, pre-hash cancellation, ambiguous PUT failure then BASELINE + detection, create-both same-size BASELINE, baseline skips excluded/conflict/error/unreadable, download temp hash failure aborts plain/encrypted/replace preserving old local/baseline/no mid-temp, ambiguous PUT recovery requires captured digest (plain/spooled encrypted/WDS4 plaintext digest/download plaintext hash), remote trash basename hidden for folder-name-only/content-only/folder+file encryption, random-hex collision suffix, encrypted-filename token/collision unchanged, plaintext rule keeps basename, retention sweeps hidden trash) |
| `ContentHashTest` | 3 | SHA-256 known vectors; per-chunk callback aborts and propagates cancellation; streaming in bounded 64 KiB chunks without closing input |
| `HashHardeningTest` | 25 | content-hash hardening: plain upload/replace/conflict-copy records store `localHash`; encrypted WDS3/WDS4 uploads/downloads store plaintext hash; legacy migration populates missing hash only on unchanged metadata and negative cases do not overwrite/hash changed records; migrated hash catches edit before replace/delete-local same run, expiry uses migrated hash to catch same-run edit and still deletes unchanged legacy, and persisted hash triggers late conflict later; legacy null-hash replace stores new hash; same-size/same-mtime local edit before replace becomes late conflict and keep-both resolves both sides; mid-replace hash guard aborts; delete-local hash mismatch keeps local/removes stale record and next run uploads (two-way) or leaves local without remote mutation (download-only); replace/keep-both downloads pass listing ETag as `expectedEtag`; upload hash reflects actually uploaded bytes when local edited during upload; expiry hash guard keeps edited/unreadable file and deletes unchanged; keep-both hash-unavailable with unknown metadata aborts fail-safe; strong ETag paths skip stat probe; replace-upload/delete-remote/KEEP_LOCAL MOVE weak/no-ETag stat re-probe confirms or aborts safely |
| `FinalReviewFixesTest` | 43 | final review regressions and post-v0.5.0 ETag-policy follow-up: post-upload ETag/mtime baseline detects same-size remote edits and auto-downloads remote-only edits when local is unchanged (old local trashed, baseline updated); upload-only remote-only ETag edit stays conflict; two-way both-sides same-size changed conflict; second-device edit downloads and updates baseline, third sync no-op; weak/missing ETag remote edit downloads via fresh GET without If-Match, but unknown local size/mtime conflicts; baseline integrity: failed replace-download keeps old baseline and retries, both-changed conflict keeps old baseline across runs, failed download after local deletion keeps baseline then retries; mid-sync local edit during replace-download/keep-both canonical restore aborts safely (keeps existing local, no trash, temp cleaned, baseline unchanged); keep-both canonical restore with unknown provider metadata uses hash confirmation to succeed, and aborts when hash changes mid-restore; same-size mtime-only local edit during replace-download aborts safely; malformed ETags fail closed (stat re-probe / replace-download); changed weak ETag same-size remote edit downloads via fresh GET; mtime-only remote change auto-downloads; stat-unavailable null baseline; conflict-copy baseline; direction-aware one-way deletion propagation (upload-only/download-only/two-way); shared trash retention max days and keep-forever; different roots/trees do not share; exact `.wds-trash` skipped with hidden files; stamp-only sweeps leave unknown entries untouched; keep-both ignored for one-way; cancellation during upload/replace-download/sweep persists completed records; temp size `-1` for plaintext and encrypted WDS3/WDS4; conflict resolution without profile/password (KEEP_REMOTE), clear unreadable secret error (KEEP_LOCAL), identity recheck, busy fail-fast; stream leak fixes (conflict copy/local trash/download copy fallback input close + partial delete); padding-skipped note only on fallback |
| `DownloadCapTest` | 4 | listed size exactly 8 GiB not rejected pre-GET; 8 GiB+1 rejected before any GET; unknown-size 206 total above 512 MiB rejected with no target/temp; unknown-size numeric total within cap downloads small file |
| `DownloadResumeTest` | 40 | within-run Range resume: mid-stream reset resumes with `Range`/`If-Range` and leaves no temps; `200`/If-Range mismatch/weak or missing ETag restarts from zero without splicing; bounded attempts + retryable HTTP/backoff/Retry-After; malformed/wildcard `Content-Range` rejected; conditional 200/206 ETag strictness; `416` restarts once then fails; per-attempt and overall caps; provider append-ignored restart; encrypted WDS3/WDS4/WDS2 resume with two temps; wrong-passphrase/cancellation/provider-renamed temp cleanup; replace-existing backup/trash; target race; conflict-copy restore; replace-path weak ETag restart; unknown temp size counted bytes; FakeRemote stat baseline check |
| `CrossRunResumeTest` | 51 | Cross-run resume (Batch A + v0.8 Phase 8d SYNC-03): strong-ETag + known listing size eligibility; retryable exhaustion/cancellation keeps `.wds-part-<key>` + authenticated v2 sidecar then next run resumes at offset; encrypted WDS4 resumes ciphertext then decrypts/hashes (ciphertext wire digest); privacy (sidecar has no names/credentials/paths/enc flag only metadata); 412/final 416/size/cap/malformed/decrypt/hash/target-race/snapshot failure deletes pair; corrupt/invalid/legacy v1/tampered/truncated/forged/reordered/duplicate/unknown/bad-tag/bad-key/bounds sidecar discarded for full redownload from byte 0 with existing target/record untouched; metadata/binding mismatch (profile/account/origin/local tree/rule/path/password-absent) invalidates; enc-flag change invalidates; weak/missing ETag/unknown size never creates sidecar; complete adopted temp promotes without GET (no 416); cancellation during promote keeps complete pair and next run skips GET; replace-existing participates with snapshot/hash guard; sidecar failure/unsupported provider/key unavailable falls back to random non-resumable temp/full download; 128-bit key isolated by rule/path/remote and 128-bit profile-bound binding; 7-day exact boundary + zero mtime on either temp/sidecar treated stale + progress-gated refresh (zero-progress doesn't extend retention) + orphan sweep; cancellation during verification removes candidate temp+sidecar; final temp digest re-verification whenever resumed incl ranged retry fallback, fails closed on missing/mismatch (no promote); `resumeUsed` cleared on full-200 reset; lazy `wa` open avoids zero-byte retry mtime drift; `.wds-part-*`/`.wds-resume-*` reserved remote and local even includeHidden; octet-stream extensionless-safe stable MIME and provider rename fallback; local children failure fails run without deleteRemotes/trash; weak compat on still resumes strong ETags |
| `ResumeSidecarTest` | 11 | v0.8 Phase 8d SYNC-03 pure sidecar/auth/digest: deterministic bounded ASCII v2 encode/decode round-trip/ordered fields/≤2048 bytes/magic+version; strict rejection of legacy v1/unknown versions/truncation/control/non-ASCII/duplicate/reordered/unknown fields/malformed encodings/invalid bounds/missing/wrong-length keys/bad tags and never throws on untrusted input; 128-bit profile-bound binding field-sensitive (rule/profile/base URL/username/auth scheme/local tree/relative+remote path, length-prefix separation), filename key unchanged/rule rename stable; `DigestAccumulator` 64 KiB default/256 KiB cap/overflow/maxBytes/snapshot/incremental/chunked SHA-256; constant-time `MessageDigest.isEqual`; pure key-provider helpers/process-wide locking/cache/commit-result/read-back/corrupt regeneration; zero-byte/weak-ETag codec cases; `ResumeAuth.FAIL_CLOSED` default |
| `ReplaceFallbackTest` | 9 | Batch A replace-existing copy-promote fallback: rename-unsupported replace backup + promote succeeds; keep-both canonical restore succeeds; promote copy failure restores old file and reports error; failed promote + restore leaves backup safely in local trash with name; unknown-size existing backup fails closed without deleting original; corrupted backup copy content keeps original; backup copy write failure keeps original; cancellation during promote restores backup via NonCancellable and next run promotes complete pair without GET; source changed during copy keeps current original |
| `WeakCompatTest` | 17 | Batch B weak/missing ETag compatibility: default fail-closed replace-upload fallback/delete-remote/KEEP_LOCAL MOVE on unconfirmable stat (null/exception/unknown size/missing mtime/missing/malformed ETag) with reason + capability hint; compat on proceeds trash-backed with compatibility note; definite size/mtime mismatch always Changed/aborts even with weak/matching/malformed/missing ETag and compat on; confirmed weak-ETag match or blank-ETag size+mtime proceeds in both modes without note; strong ETag paths keep If-Match/If-Range in both modes; replace-download/keep-both canonical restore weak/missing listing ETag default validates vs compat null+note, malformed fails closed default, strong always passed; once-per-listing diagnostic note only with files+propagation+compat off and weak/missing/unusable ETags (skips hidden/encrypted/empty/strong/compat/off); compat does not enable cross-run resume for weak ETags; resolveConflicts surfaces listing/compat notes in failure IOException and success compat note as success log; stat exception/timeout reasons; KEEP_LOCAL changed aborts in weak mode |
| `TransferControlTest` | 8 | Phase 4 XFER-02/ARCH-03 `TransferControl`/`ActiveTransferControl`: thread-safe atomic state transitions; cancel terminal/idempotent wins; resume after cancel ignored; early pause/cancel preserved through `beginRun`; listeners/waiters invoked outside lock; owner-checked cleanup; process-local active registry source tracking; paused/cancelled wait/cooperative cancel semantics including retry-worker cooperative cancel fix2 |
| `TransferProgressTest` | 17 | Phase 4 XFER-03 `TransferProgressTracker`/`SyncProgressSnapshot`: phase transitions IDLE/SCANNING/UPLOADING/DOWNLOADING/CONFLICT/DELETING/DONE/PAUSED/CANCELLED; injected clock ≤1/s throttling + immediate terminal updates; bytes/files totals+current file+avg speed+ETA/errors/completion/updated; paused time excluded from speed; unknown/zero totals no misleading ETA/no divide; monotonic clamping across replay/encrypted; actual completed/bytes in report (`markDone` preserves actuals not planned totals); overflow saturation; `forNotification(hideContent)` strips ruleId/name/path; `markStoppedBetweenRules` next-rule snapshot; listener exceptions swallowed; Phase 8g hashing progress: `startHashing`/`updateHashing`/`finishHashing` throttled, reuses `SCANNING` phase, files completed/total, clamp/done, finish cleanup/immediate emit; Phase 8h `abandonFile()` clears active file/restores committed bytes/no false filesCompleted and markPaused clears stale active-file fields |
| `LocalHashCacheTest` | 22 | v0.8 Phase 8g SYNC-01/ARCH-04 pure cache: entries keyed `(ruleId, relativePath)` + SHA-256 v2 length-prefixed scope binding rule identity/profile account (canonical base URL+username)/local tree or MediaStore source/remote path/mode/filters/encryption settings; reuse only exact scope/path/algorithm `sha256-v1`/size/mtime; unknown/odd metadata (`size<0`, `mtime<=0`) never cached/reused; `SafetyPaths.isSafeRelativePath` validation; deterministic bounded normalization dedupe/per-rule cap 20,000/total cap 50,000/UTF-8 byte cap 8 MiB + oldest-first eviction deterministic tie-breaks + single-pass newest-first byte-budget encode; adaptive progressive checkpoint cadence 200→doubling→4,000 entries or 2 s monotonic overflow-safe; `EncodedLocalHashCache` exact persisted newest suffix; legacy v1-scope valid but never reused; missing/corrupt/oversize/semantic-invalid state decode; strict duplicate-key/depth JSON scanner |
| `HashCacheIntegrationTest` | 27 | v0.8 Phase 8g SYNC-01/ARCH-04 engine/Store/UI integration: settings default off strict bool corrupt fail-safe; FormPreservation/settings draft/dirty/save/reset + Settings card toggle/status/entry count/Clear hash cache clears cache only; help text verifyContents/migration/BASELINE/upload+download seeding/MediaStore dedupe/conflict reuse/trust warning; Store `local_hash_cache_json` atomic scope/rule/enabled/setting-validated updates/removals/saves/clears, corrupt backup, scope rejection, late-write rejection after rule delete/disable/scope change/settings disabled, decoded cache raw-equality seeded from persisted entries memory/disk/cold restart/external edit invalidation, 3-rule/60k→50k/8 MiB cold-restart persisted suffix; legacy v1-scope purge; engine reuse for verifyContents pre-hash/MediaStore dedupe/legacy migration/BASELINE/conflict local hash/upload+download+conflict-copy seeding; fresh reads for post-download/restore/destructive replace/delete/expiry guards; pause/cancel per file migration/prehash/baseline progress cleanup; invalidation/pruning on edits/renames/deletions/delete propagation/expiry/downloads/replacements/conflict resolution local trash KEEP_REMOTE/rule disable-delete-identity change/profile account removal/import; cache write failure swallowed; progress hashing/hashFilesCompleted/hashFilesTotal + TransferUi/ActiveTransferCard/NotificationContent gating/clamp/privacy; ConfigArchive strict bool setting/excludes cache/import clears atomically; debug/diagnostics bundle unchanged/no secrets |
| `TrashTest` | 40 | trash naming (`.wds-trash-<UTC>-<name>`, remote `.wds-trash`), local rename + verified copy fallback, collisions, remote `MOVE` `If-Match`/`Overwrite: F` + fail-safe on false/exception, no-ETag replace and replace-download trash/restore, conflict resolution failure handling, reserved/trash entries excluded even with hidden files, local/remote retention sweeps (stamp not mtime, 0 = forever, bounded caps, failures tolerated, download-only remote untouched, encrypted rules), changed-ETag downloads remote edit when local is unchanged (old local trashed, baseline updated), changed-ETag still blocks delete propagation, ETag baseline recorded; Phase 4 stop-boundary sweep checks (no destructive trash sweep after pause/cancel; local/remote sweep blockers inside loop, preserved records/baselines/planned paths) |
| `EncryptedFoldersAndPaddingTest` | 29 | WDS4 padded cross-device round-trip, legacy WDS3/WDS2 accepted without conflict, pad-off rejects WDS4 as conflict, edit replaces WDS3 with WDS4, changed-ETag remote-only edit with local unchanged auto-downloads (old local copy trashed, baseline updated), unknown-size falls back WDS3, HEAD mismatch fails, folder-token tree round-trip, legacy plaintext folder readable/reused, planned too-long upload fails before network mutation, unrelated/excluded long local folders do not fail (download-only, extension-excluded two-way), legacy long plaintext remote folder reused for new uploads, wrong/invalid token fails loudly, duplicate logical names fail, encoded delete/replace/conflict paths, raw trash sweep, WDS4 Range resume under token paths |
| `FileCryptoTest` | 30 | WDS3 round-trips + legacy WDS2 decrypt, header/iteration checks, no plaintext, wrong passphrase/tamper/truncation/trailing, sizes, `PassphrasePolicy`; WDS4 bucket-boundary round-trips, accepted WDS3/WDS2/WDS4 sizes, cleartext header leaks no length/plaintext, tampered length/padding/non-zero padding/forged length rejected, `MAX_PLAIN_SIZE` cap, bounded-memory streaming, auto-detect legacy/tampered WDS2 |
| `EncryptedNamesTest` | 9 | file (`wds1-`) and folder (`wdsd1-`) key separation/iterations, token round-trips (ASCII/Unicode/emoji/spaces), 240-char limit, wrong key/plaintext null, tamper rejection, unsafe decrypted names rejected, non-interchangeable tokens, legacy file-name behaviour unchanged |
| `ExtensionFilterTest` | 5 | normalisation, include/exclude, dotfiles, no-extension, exclude wins |
| `PlannerTest` | 30 | upload/download/two-way, conflicts in all modes, same-folder split rules, encrypted expected-size conflicts (WDS3/WDS4/legacy WDS2), tombstone suppression + changed-remote re-download, edit/delete propagation planning, ETag mismatch as remote-side change with mode/local-change matrix (two-way/download-only remote-only auto-download, upload-only conflict, both-changed conflict, unknown local mtime or unknown local size conservative), deletion propagation still blocked by ETag mismatch, direction-aware one-way deletion propagation (upload-only only local deletion, download-only only remote deletion, two-way both), oversized padded expected-size fallback; Phase 2 symmetric advanced path/metadata filtering across every plan category, both-present sides must pass, encrypted local-plaintext-only metadata, unknown size/mtime fails bounds, metadata-excluded records/tombstones/branches invisible, no delete propagation from excluded records |
| `SyncConstraintsTest` | 7 | charging-only, min-battery deferral (charging bypass), strict size+mtime fingerprint (unknown `-1`/missing mtime → keep), expiry boundaries, `expiryDecision` for every keep/delete precondition |
| `RuleOverlapTest` | 7 | disjoint types allowed, overlaps rejected, catch-all vs specific, same remote, disabled rules, self-edit, advanced filters stay conservative (extension overlap still required; no false-negative relaxation) |
| `RuleConditionsTest` | 7 | per-folder schedule due/manual-only, network/allowed Wi-Fi/roaming, charging/battery, eligibility filtering, effective global fallback, latest-run map (newest per rule; ignores app-level/unattributed logs), per-rule DEFERRED logs do not count as actual runs for scheduling; Phase 3 content updated for expanded statuses/precedence |
| `ExpandedConditionsTest` | 9 | Phase 3 AUTO-02/AUTO-03: `NetworkSnapshot` Ethernet/USB/VPN/metered/speed/power-save/thermal combos, WIFI_ONLY unmetered+transport vs ANY_NETWORK metered+allow flags, conflicting snapshot conservative, VPN/SSID fail-closed, thermal MODERATE threshold, USB API guard behavior, unknown/0 speed never defers, transient vs routine status classification, `describeStatus` precedence/order, global vs per-folder schedule specs and mixed legacy/per-folder gating |
| `ScheduleEvaluatorTest` | 26 | Phase 3 AUTO-02 evaluator: interval/weekday/window boundaries, multiple same-day half-open windows, due/never-run/catch-up once within current day's cron occurrences/no duplicate same-minute, cron+weekdays+windows+interval combination, skip-if-recent, spring-forward gap/window transition, fall-back earlier-offset once, DST/absolute intervals, 400-year weekday/cron contradiction validation, bounded `nextRun` (Feb 29/century gaps), next-3 preview alignment, priority clamp/validation, corrupt/invalid spec handling |
| `RemoteFolderPickerTest` | 4 | breadcrumbs, parent, new-folder name validation, subdirectory filtering/search/sort/exact whitespace |
| `RulesAndWorkerTest` | 46 | `RuleIdentity` (name/enabled/expiry/conditions ignored; behaviour incl. encryption flags, padSizes, folder names, passphrase compared; Phase 2 includes all advanced filter fields with normalized sorted/deduped order-insensitive glob sets and verbatim regex/whitespace; schedule/priority/condition flags not identity), duplicate profiles count as one account, docId percent-decoding + child-grant identity + opaque authority/docId identity, record membership filters (tree/filters/recursion + advanced path filters but not metadata), other-rule document guard, MIME types, `WorkerDecision` mapping incl. busy/battery deferral; Phase 2 `WorkerGate` keeps deferred rule blocked/retry until actual run and `WorkerDeferrals` emits per-rule attributed DEFERRED logs with global summary; Phase 3 scheduler plan min interval/constraints from legacy+specs, calendar restrictions 15-min tick vs interval-only, legacy Long clamp/corrupt values, reschedule receiver actions + catch-up decision/ExistingWorkPolicy KEEP + corrupt-state skip/manual-only cancel, rule toggle/delete reschedule, mixed eligible/blocked rules/no deferral flood, metered checks consistent; Phase 4 rich notifications/worker: `hideNotificationContent` StateCodec legacy/roundtrip/corrupt fail-closed behavior, action allowlist/no-extras/implicit/immutable PendingIntent safety, Pause/Cancel/Resume/Review/Retry routing + absent-process safety, retry enqueue manual `KEY_MANUAL=true`+`KEY_RETRY=true` KEEP constraints bypass schedule/conditions, cancel active retry cooperative only vs cancel pending retry for periodic/manual/no active, paused/result notification IDs/stale IDs/flicker prevention, completion summary counts/errors/generic remediation, privacy hides names/paths/error text keeping counts/status, `NotificationContentBuilder`/helper pure tests, `WorkerDecision` paused/cancelled SUCCESS; Phase 4b active-transfer ownership/release (`releaseIfOwner` never releases another run) and paused-card cancel plan dismisses notification/safe retry guard; Phase 6 automation busy retries indefinitely (no MAX_DEFERRALS drop) at attempts 0/2/100 while real sync errors remain bounded FAILURE; Phase 8b `RuleIdentity` ignores bandwidth override edits, worker metered network hint fallback and live snapshot precedence |
| `ScheduleFormUiTest` | 20 | Phase 3 schedule editor helpers: time parsing/formatting locale-independent bounded, spec draft/build round-trip, cron trim validation vs draft text, interval/skip/priority parsing validation, window half-open bounds/formats, weekdays ISO validation + cron intersections, cron human description safe on invalid, deterministic preview with injected clock/zone/last run, calendar-only vs cron+window previews, corrupt specs safe, summaries legacy/spec/calendar/cron/priority/scope, preservation round-trip incl. delimiters, worker tick mirrors scheduler incl. overflow/legacy clamp, canonical Settings dirty reset, hidden per-folder rebase/reset, quick build defers cron validation with pending save guard, legacy controls disabled/advanced override summary preserving legacy value |
| `ConditionFormUiTest` | 5 | Phase 3 condition UI helpers: speed parsing blank/zero/positive/negative/invalid, build copies fields/blocks invalid speed, rule+settings draft round-trip, active chips/summaries only meaningful conditions, effective summary per-folder vs global |
| `DiagnosticsUiTest` | 6 | Phase 3 diagnostics UI helpers: battery guidance labels for exempt/not/unknown states, worker tick description manual/minute/hour, scheduling/reliability help limits/reasons, diagnostics structure stable, settings worker tick preview uses edited draft with saved fallback, startup notification permission helper advanced-only/legacy schedules |
| `AppLockPolicyTest` | 15 | Phase 3 SEC-01 pure policy: validation valid/invalid methods/timeouts, launch locked/enabled vs unlocked/disabled, unlock persists until background, resume timeout boundary, repeated background cannot extend window, immediate timeout, clock rollback fail-closed, invalid enabled config fail-closed all transitions, disabled failed-auth/screen-off behavior, screen-off lock/timer, failed auth locked/success unlock, disabling clears state/timer, state transitions never unintentionally unlock |
| `AppLockUiTest` | 16 | Phase 3c SEC-01 UI/lifecycle controller: timeout options/labels, settings→device-credential method without persisted in-app PIN, validation requires device screen lock + valid timeout, security-settings shortcut with fallback, lock-gate guidance never bypasses fail-closed states, cold start locked/unlocked, invalid persisted enabled settings fail closed, unlock persists until background timeout, immediate timeout locks on any resume, repeated background cannot extend window, screen-off locks or starts timeout, failed/cancelled auth stays locked/increments attempts, clock rollback fail closed, disabling clears state/timers/attempts/ignores callbacks, enabling while unlocked locks immediately + timeout changes use new value, device screen lock unavailable fails closed/never auto-unlocks |
| `LogRedactionTest` | 60 | Phase 3/3c SEC-04 redaction; Phase 8c `redactDiagnostics`/`redactDiagnostic`/`redactRuleId` at NONE/PATHS/STRICT with secrets/rules/paths/idempotence, oversized/many diagnostic paths bounded chunked and redacted, corrupt fields normalized: NONE leaves normal text, secrets always redacted all levels, PEM removal, known-secret longest-first/case-insensitive/URL-encoded/idempotent/short-blank safety, high-entropy tokens vs UUIDs, PATHS hashes paths/basenames/segments/Unicode stably/path segments/URL paths/queries, STRICT names/addresses/IPs/emails/counts, representative logs/idempotence, URL levels/malformed/scheme-relative/malformed userinfo/authority fail-closed/fragments/trailing punctuation/nested query recursion/double-encoded keys/`name:digits` ambiguity, entries copy + conflict path auto redaction, long input/output caps/boundary token drop, JSON/XML/angle/header/assignment secrets incl. folded continuations, placeholder split/collision, XML linearity/CDATA/nested same-name/attributes/malformed fail-closed, JSON composite/unclosed, long structured no overflow/backtracking, short path segments, known secrets with placeholders/overlaps, colon/angle headers, query/fragment `@` preserving host, IPv6 host/port boundary; Phase 3c generic heuristic unsynced paths/filenames/URIs/Windows/Unicode, Prepared redactor batch equivalence + linearity, spaced paths/filenames without over-redacting prose, `@`/`=` inside path/filename tokens, PATHS may hide overlapping rule/profile names, Prepared conflict fallback bounded, full spaced/delimited/anchored/URL/file-URI/quoted/angle/apostrophe path spans bounded |
| `DiagnosticsBundleTest` | 25 | Phase 3/3c SEC-04 bundle; Phase 8c optional redacted `transferDiagnostics`/`runHistory`/`metricsSummary` sections, redaction levels/secrets/path normalization, huge diagnostics/history capped under 128 KiB, empty/legacy bundle shape unchanged, empty supplied summary omitted: valid deterministic JSON sections/counts/versions, settings secret-key rejection/redaction, structural secret scanner without known secrets across logs/metadata/notes/settings/PEM/case/encoded, redaction levels differ/secrets always redacted, deterministic map order, newest logs cap + omitted count, 128 KiB byte cap/newest logs/valid JSON indicator, field/settings/conflict caps + `fieldsTruncated`, empty/invalid values, JSON escaping, safe filename, multibyte UTF-8 byte cap, negative timestamp coerced, duplicate trimmed keys deterministic, expanded secret keys/`wifiName` rejected/`wifiOnly` allowed, zero logs fallback/minimal fallback valid+safe, conflict list bounds, long JSON secrets redacted before caps, documented conservative false positives (`keyboard*`/`monkey*`/`hashtag*`/`author*`); Phase 3c generic path heuristic hides unsynced paths/names at PATHS and failed-run spaced/URL/file-URI/delimited paths |
| `FileFilterTest` | 19 | RULE-01/RULE-04 filter engine: glob `*`/`?` within segment, `**` crosses segments + DOTALL (newlines/controls/Unicode), `**/` zero+ dirs, consecutive-star collapse, slashless basename matching, leading `/` normalization, regex metacharacter escaping, case-sensitive paths, whitespace significance and blank-only invalid, glob/regex validation blank/too long/too many/invalid, inclusive size/date bounds + unknown size/mtime fails active bound + negative/inverted rejects (equal allowed), extension + advanced AND, include OR/exclude wins, Java regex whole-path matches semantics, `matches` + `fromRule` copies all fields, pathological regex/glob hits `MAX_MATCH_STEPS` and fails closed |
| `FilterFormUiTest` | 18 | RULE-01/RULE-04 UI helpers: pattern lines preserve significant whitespace/drop blanks/CRLF, optional regex blank→null + nonblank whitespace verbatim, size parsing units/decimals/blanks/negatives/inverted/overflow/binary IEC labels + lossless formatting, date parsing strict `yyyy-MM-dd` local start/end-of-day + explicit-zone independence + before-1970/out-of-range rejected, draft maps every advanced field from/to rule, lossless non-aligned stored epochs when text unchanged + regenerated changed dates, validation reports parse/regex/pattern/bounds/errors, summaries/chips, tester INCLUDED/EXCLUDED reasons match engine for whitespace/newline paths and encrypted metadata local-only semantics + unknown values |
| `RuleTemplatesUiTest` | 12 | RULE-03 templates: five Phase 2 templates (All files two-way, Photos backup upload-only + temp exclusions, Documents two-way, Offline mirror download-only, Large media backup), legacy preset labels/CSV preserved, unique ids/clear titles, apply only template-managed fields (leaves encryption/schedule/notifications/paths/server), applying to stored date bounds clears dates and keeps template active, confirmation required on edited add draft and edit mode, active selection clears on manual managed-field edits; Phase 7 camera_backup MediaStore template (upload-only photos+videos, temp exclusions, dedupe on, clears deleteAfterDays/propagateDeletions/propagateEdits/verifyContents/conflict copies), SAF templates clear source, warnings |
| `MediaStoreLayoutTest` | 14 | Phase 7 AUTO-09 pure MediaStore layout/permissions/fake-FS helpers: `MediaStoreSource` sentinels/labels/fromTreeUri normalization, API 29 `RELATIVE_PATH`/legacy `DATA` mapping rejecting empty segments, source/MIME filtering, Unicode/safe path segment sanitization, deterministic dir/file collision disambiguation, duplicate display names `name (id).ext`, per-collection 50k cap+1 overflow clear error (no silent truncation/starvation), mutation-invalidated cache + permission-before-cache, required permissions API 26/29/33/34+ incl `VISUAL_USER_SELECTED`/maxSdk32 `READ_EXTERNAL_STORAGE`, Android 14 partial fail-closed guidance, exact write MIME (PNG/MP4/unknown rejected), allowed top-level dirs, virtual root fail-closed, rename collision/MIME/RELATIVE_PATH/cross-collection validation, `IS_PENDING`/RecoverableSecurityException/API<29 messages |
| `SecurityUiTest` | 14 | Phase 3c SEC-04 display UI/helpers; Phase 8c observability display helpers bound and redact corrupt persisted diagnostics/history fields: level labels/descriptions/limits accuracy, safe parse for legacy/corrupt values, exported redaction never below Paths, state-derived dictionaries without decrypting blobs, display redaction at None/Paths/Strict, Paths keeps names when not colliding but hides unsynced failed-run paths + rule folder metadata, Strict hides URLs/hosts/names/usernames/emails, idempotence + SyncPresentation delegation, log search matches redacted display text not hidden paths, snapshot covers all inputs/matches state builder, concurrent warm-up/redaction safe |
| `DebugBundleExportTest` | 12 | Phase 3c SEC-04/UX-05 export; Phase 8c bundleExport wires state diagnostics/run metrics with redaction, debug bundle includes redacted transfer diagnostics + metrics summary, caps huge diagnostics/history under size limit, empty supplied summary absent + oversized diagnostics bounded/redacted: export never leaks secrets and respects effective level, device metadata/counts/safe settings/deterministic JSON, extra notes redacted, logs/conflicts/bundle size caps stay valid JSON, safe deterministic filenames, empty state valid/sanitized, forced Paths hides unsynced failed-run paths + rule folder metadata, pending payload validation bounds size/copies bytes, pure export state overwrite/concurrency/write success/error/cancel transitions, failed-run spaced/`@`/`=` paths redacted in exported bundle; Phase 8k listing state excluded from debug/diagnostics and corrupt listing state backup mapping |
| `SyncEngineTest` | 87 | end-to-end engine with fake SAF + fake remote + in-memory store: upload/download/two-way, records/logs with ruleId, 412 race, HEAD mismatch/Unsupported/Encoded/Failed, unknown local size spooling, whitespace names, expiry delete/tombstone/re-download, expiry safety matrix, mid-run rule edit/delete/profile change, multi-rule record merge, stale record prune, early-return errors, unreadable secrets, single-flight busy skip, encrypted cross-device round-trip, plaintext remote ignored, wrong passphrase temp cleanup, bounded download caps (known / 8 GiB / unknown 512 MiB), target race, rename-unsupported fallback, auto-renamed directory abort, stale temp sweep, listing failure, sibling nested dirs cache, encrypted edited during spooled upload rejected, upload response-loss recovery, conditional replace/delete with ETag/412, keep-both conflict copies, conflict resolution, edit/deletion propagation opt-in; Phase 2 filtered rule never touches filtered paths, filter exclusions do not trigger delete propagation, invalid filter variants fail before network/record mutation, metadata-filtered records stay inert for expiry and re-visible conflict detected, encrypted metadata filters use local plaintext size/mtime, conflict copies respect current path+metadata filters, `resolveConflicts` validates filters, skips filtered paths, and checks fresh local metadata for KEEP_LOCAL (plain + encrypted without record), stale non-matching records pruned; Phase 3 manual runs reset cadence; Phase 4 progress/control: plan totals from actions, per-file progress start/bytes/complete/fail, pause/cancel at safe file boundaries (in-flight file finishes, no mid-PUT/GET abort), blockers around scan/list/hash/plan/action loops/between rules/conflict-copy upload→canonical download/inside expiry+trash sweep before destructive deletes, completed records persisted NonCancellable, stopped runs defer expiry/sweep preserve records/baselines/protect planned paths, stopped rule SUCCESS boundary logs/app-level between rules, `RunSummary.paused/cancelled`/`WorkerDecision`, conflict double-fail fixed, deletion phase DELETING, callback safety, progress streaming replay/encrypted mapping and existing signatures preserved |
| `SyncPresentationTest` | 29 | health precedence (disabled before syncing), latest log ignores other/legacy unattributed logs, rules needing review, dashboard headline states, relative time across timezones, attention logs, day grouping (Today/Yesterday/date, newest first), log counts incl. deferred + filter/search combinations; Phase 2 health summary (latest outcome/status/conflicts/next run/tracked files), tracked totals count active records with local size incl. real 0, skip metadata-filtered inert records and avoid encrypted ciphertext (unknown local contributes 0), latest-activity helpers use timestamp + later-index tie-break consistently, worker interval matches scheduler min(global, enabled per-folder), next-run expectation covers manual/disabled/global approx/per-folder no-log/due/overdue/future, effective schedule override, formatBytes; Phase 3 schedule errors/validation summaries, schedule-only why-didn't-run hiding healthy/not-due with manual-only vs schedule-only labels and deferred/invalid reasons, inspector schedule check/status, worker tick preview/labels, global/per-folder schedule summaries/priority/legacy interactions; Phase 3c display redaction defaults to None/search uses redacted text, state context covers rule/folder metadata and unsynced paths, first non-blank summary line, day-group timezone midnights |
| `EdgeCasesTest` | 21 | absolute-URL hrefs normalised to paths, missing `getcontentlength` = unknown (-1), non-multistatus detection, no-prefix XML, XXE non-expansion, ISO dates, bad percent, planner edges (unknown sizes never conflict, encrypted tombstone re-downloads when remote size changed, tombstone stays for unknown remote size), nested local trees & nested remote paths (ancestor only blocks when recursive), tree-id decoding, crypto chunk tamper + exact chunk boundaries |
| `WebDavClientTest` (MockWebServer) | 86 | strict request-shape assertions: PROPFIND Depth 0/1 + UTF-8 Basic auth, Digest handshake/response, 401/403/404/405/409/413/423/429+Retry-After/503/507 mapped, 200 HTML/login and non-multistatus rejected, redirects refused (no follow, body not re-sent), malformed URL/userinfo rejected, list self-entry + 8 MiB cap, MKCOL cumulative paths/probe/trailing-slash retry/Nextcloud hint + segment whitespace preserved, Depth-0 `stat` parsing/nulls/encoding, PUT create-only + 412, conditional `putReplace`/`deleteRemoteConditional`/`openGetChecked` `If-Match` + 412, If-Match sanity (wildcard/malformed/control rejected, weak sent as header only when caller passes, blank omitted), `MOVE` (`Destination`, `Overwrite: F`, optional `If-Match`, 201/204 only, 412/409 false, never retried), Range GET (`Range`/`If-Range`/`If-Match`, `200`/`206`/412/416, wildcard/bytes `Content-Range` validation, strict response ETag match for 206 and conditional 200, expectedEtag 200/206 validation incl. weak RFC 9110 comparison and malformed expected rejection, weak/malformed If-Range omitted, forced-encoding rejection, status-preserving errors), HEAD outcomes, retries; Phase 4 `putWithProgress`/`putReplaceWithProgress`/`openGetRangeWithProgress` streaming progress callbacks, default no-op overloads, monotonic replay/no buffering, encrypted ciphertext mapped onto plaintext total; v0.8 Want-Digest/checksum-aware GET/HEAD/PUT/range full/partial response Digest, 206 partial Digest exposed only for that response, checksum replay after Expect 417, redirect diagnostic for quota fetch; Phase 8b upload/download throttling + progress/checksum composition, 206 shared limiter, control request bypass, injected cancel predicate, factory runtime wiring |
| `ConfigArchiveTest` | 47 | Phase 4 SEC-02 encrypted configuration archive engine; Phase 8c observability collections excluded from archive + encrypted unknown-size fallback record validates/round-trips: export/import round-trip with profiles/rules/settings/synced records incl tombstones/sync metadata; format/version/schema hardcoded + KDF PBKDF2WithHmacSHA256 310,000 export/import bounds 210,000..310,000 + random salt/nonce/AES-256-GCM tag; length-prefixed AAD binding fields tamper/wrong passphrase generic `DECRYPT_FAILED`; header errors specific secret-free; strict JSON/base64/UTF-8 + duplicate JSON keys rejected in envelope and authenticated payload incl nested/escaped-equivalent keys/bounded linear scanner depth 256; archive 16 MiB/payload 8 MiB/passphrase 1024/appVersion 64 printable/profiles 200/rules 1000/records 50k/list 1024/windows 256/field caps; passphrase min 8 raw+NFC length cap/NFC normalization export+import NFC/NFD; device-bound Keystore ciphertexts stripped by default + imported non-empty Keystore fields rejected; `includeSecrets=true` plaintext only inside payload + separate `ImportedSecrets` for Keystore contexts; redacting toString/secret-free exception; runtime-parity `FileFilter.validate`/`ScheduleEvaluator.validate`/`RuleOverlap.conflictsWith` enabled-rule/cross-overlap validation (disabled/disjoint-extension allowed) + ID/ref/dangling checks; REPLACE exact state/empty archive; MERGE keeps existing settings + FAIL/SKIP_EXISTING/REPLACE_EXISTING; SKIP_EXISTING account mismatch skip rules/records/secrets with `skippedRuleIds`/id-free warnings/same-account attach; REPLACE_EXISTING omitted records clears records (rescan)/changed account clears old rule records/skipped retain existing/imported secrets only added/replaced; pure no partial mutation; best-effort buffer zeroing; Phase 4b fresh-state openArchive-then-merge keeps concurrent record updates and existing secrets; Phase 7 rejects invalid MediaStore source/sentinel; v0.8 `integrityMismatch` marker round-trip/legacy default, profile preset fields; Phase 8b bandwidth global/rule override round-trip/legacy/corrupt normalization and ConfigArchive strict out-of-range rejection/null-0-max valid; Phase 8k sync listing state excluded from archive/import clears atomically incl REPLACE/MERGE failed intact/corrupt-oversize |
| `TransferUiTest` | 14 | Phase 4b XFER-02/03/AUTO-07 UI/hub helpers: binary byte/speed/ETA formatting, progress bar bytes-then-files/no divide, phase/source labels, card model progress/queue/errors/actions, paused Resume/Cancel + new-run flag when control gone, hidden states never show stale cards, redaction hides paths/rule names by context, ActiveTransfer hub publish/observe/clear/owner-scoped publish, settings FormPreservation includes notification privacy toggle and external-settings rebase without loops, unit promotion at rounding boundary, terminal done/cancelled never paused card, redaction context cache retains during log/synced updates and drops on profile/rule/level change |
| `ConfigArchiveUiTest` | 22 | Phase 4b SEC-02 backup UI helpers: passphrase length/NFC/confirmation validation matching raw+NFC engine bounds, safe export filename/size checks, bounded stream read rejects oversized before buffering, secret collection decrypts readable secrets with exact contexts + secret-free warnings, re-encryption exact contexts/clears old fields/failure never stores plaintext and warns per secret, applyImportedConfig preserves local-only logs/lastSeen/corrupt/storeReset, encrypted round-trip drives summary/secrets, summaries skipped/replaced/warnings/missing-secret note, mode/conflict descriptions/confirmation flags, pending export state survives rotation without relaunching picker, pending import read/apply failure/retry/cancel/APPLYING non-cancellable, defaultDisplayName percent-decodes without form `+`, merge preserves retained/skipped secrets and updates new only, import without secrets preserves retained/clears replaced, failed replaced encryption leaves blank no plaintext/old cipher, generation tokens ignore stale completions, fresh-state merge keeps concurrent records/retained secrets, fresh AppState apply preserves logs/lastSeen/corrupt/storeReset, secret collection/pre-encryption honor cancellation checks, import forces automationPluginsEnabled=false and clears old opt-in path |
| `AutomationContractTest` | 18 | Phase 4b AUTO-04/SEC-08 contract: stable distinct action/permission constants, SyncRule defaults to respect conditions + explicit bypass variants, SyncAll/other actions parse without extras, invalid/unknown actions secret-free, ruleId validation rejects blank/malformed/oversized, strict boolean extras reject non-canonical variants, unexpected extras/oversized inputs rejected secret-free, extra value boundary exclusive, direct constructors reject invalid rule ids, trusted caller policy allows only same-app/permission/privileged-system, authorized parsing rejects untrusted before validation, audit record sanitizes caller/action/target/timestamp, audit detail redacts secrets/URLs/paths and bounds, strips Unicode controls/bidi/lone surrogates, optional redaction context default does not invent it, audit log entries never treated as actual rule runs by health/schedule, AuditRecord toString sanitizes raw fields, auditLogEntry maps existing log shape/defensively sanitizes |
| `AutomationLinksAndPluginTest` | 14 | Phase 4b AUTO-04 deep links/plugin/schema: canonical deep-link build/round-trip, sync query defaults safe/accepts allowed variants, bypass is request only and requires user confirmation, length boundary exclusive, rejects malformed scheme/routes/lengths, rejects traversal/encoded slash/destructive routes, validates query syntax/boolean/percent decoding, builders reject invalid rule ids, Locale plugin standard constant strings, bundle+JSON round-trip all supported actions, direct constructors reject invalid rule ids, bundle rejects invalid keys/values/versions/secrets, JSON codec strict format/duplicates/bounds, notice blurbs deterministic secret-free/bounded |
| `AutomationRuntimeTest` | 25 | Phase 6 AUTO-04/SEC-08 runtime wiring helpers/contracts: worker input defaults/bypass false/rule filter/validation; automation planner respects RuleConditions by default and bypasses conditions only explicitly; target filtering/priority ordering; caller policy Binder/PackageManager/privileged allowlist; intent extras strictness/caps/hostile maps; untrusted denied before parsing while allowed parses; deep-link intent mapping/routing never auto-syncs; plugin extras reject non-string/unknown/oversize/accept valid; plugin security gate fails closed disabled/malformed; automationPluginsEnabled default false/corrupt fail-closed; FormPreservation includes toggle; audit log entry sanitized/bounded/ruleless/ignored by rule health; transfer source mapping automation/flags; manifest permission/exported receiver/deep-link/fire/editor declarations; receiver result finisher exactly-once; scheduler independent per-request unique WorkManager inputs; dispatch audits TRIGGERED only after accepted enqueue; plugin approvals canonical hash/bounds/prune; pre-34 caller identity uses permission-verified never own package; rate limiter 60s cooldown per key/bounded state; plugin editor gate fail-closed/fresh bypass confirmation; deep-link saveable state/pending confirmation/dirty prompt; plugin query fast-path bounded notice without UI; approvals clear policy disable/import; bounded key iteration stops at limit without materializing all keys; Phase 7 MediaStore manifest-permission assertions updated |
| `SafetyTest` | 21 | Phase 5 SYNC-11/15 pure safety: counted destructive ops and denominator max(localVisible,remoteVisible,tracked,1), defaults 25%/50/min 5, count > maxCount vs percent >= floor && percent > maxPercent boundaries, empty-side guard including both 0 + tracked, per-rule nullable override validation/normalized global fallback, `allowMassDeletes`, one-shot `SafetyApproval` fingerprint/TTL/nonce/parse bounds/invalid-expired-mismatch-replay `APPROVAL_REPLAY`, bounded 128 evict-oldest replay registry, `SafetyPaths` blank/root/dot/dot-dot/separator/backslash/NUL/control rejection, remote strictly below root, local resolved descendants never tree root, opaque SAF authority+doc-id fallback, legal names preserved, path/root helpers; Phase 7 MediaStore expiry-with-other-rule and safety validation updates |
| `EngineSafetyTest` | 33 | Phase 5 end-to-end safety: blocked rule evaluated after plan+expiry before destructive mutation/root MKCOL/temp cleanup/record pruning/expiry/trash sweep, blocked return no file/remote/record/baseline changes, earlier rules may run/run stops at first blocked rule + `safetyBlockedCount`, temp cleanup/MKCOL deferred until allowed, manual approval fresh nonce/one-shot replay, scheduled worker require manual confirm or allowMassDeletes, expiry candidate/precomputed brake incl clock+snapshot alignment (fix `5f53991`), root/path/local/remote resolution guards, non-tombstone baseline required for delete propagation/untracked+tombstone protected, engine refuses delete without baseline, deferred delete record pruning, expiry exact child+root check, download replace backup root check, null display-name fail-closed, resolveConflicts path/root guards, 404/proxy empty-listing guard/root creation after safety; Phase 7 MediaStore fake-FS end-to-end: composite routing, permissions/partial access fail-closed, writes/renames/deletes MIME/collection/IS_PENDING/top-level validation, RecoverableSecurityException/API<29 messages, expiry item guards/skipped with other rules, dedupe skipped locals/records inert/protected, record hash reuse/computed persistence, template/dedupe toggle |
| `SafetyUiTest` | 9 | Phase 5 SYNC-11 UI/presentation: blocked dialog counts/percent/reason/fingerprint/rule, manual confirmation fresh nonce/rerun plan, scheduled requires manual or allowMassDeletes, privacy-aware blocked wording/notification, Explainable health/why-didn't-run safety branch ahead of ERROR, scope help note, override/approval draft validation/form preservation |
| `SyncCollectionTest` | 48 | v0.8 Phase 8c DAV-02 S1 RFC 6578 sync-collection primitives: exact request builder order/DAV namespace/Xml escaping/empty initial/incremental level 1 + infinite/limit nresults bounds/property set, token validation absolute-URI/bounds/exact equality/null handling, strict bounded namespace-aware parser for changed entries/props/etag/lastModified/size -1 unknown/isCollection/isDirectory/checksum variants/malformed+propsUnavailable, top-level 404 removed report-only, mixed 200/404 propstats/all-404 propsUnavailable, child 403 supported-report/sync-traversal-supported fallback, request-URI 507 truncation partial token/headers, duplicate/multiple hrefs/non-text hrefs rejected, contradictory hierarchy `CONTRADICTORY_HREF` (removed+changed member/descendant; changed file+descendant allowed), `initialSync` removal rejection/`WRONG_NAMESPACE`/token-only OK, same-origin absolute hrefs/percent-decoded descendant/padded+query+fragment href rejection, DTD/entities/numeric entities/CDATA/comments/PIs/duplicate attrs/malformed XML hardening, input byte/stream/depth/node/response/text caps + default/custom limit tightening, token expiry 403 namespace variants/non-DAV HTML ignored/507 limit postcondition, deterministic seeded fuzz |
| `SyncListingStateTest` | 37 | v0.8 Phase 8f DAV-02 S2 pure sync listing state/delta reconciliation: canonical JSON v1 codec round-trip/entries sorted/defaults/nulls/unknown future fields tolerated/strict duplicate-key+depth+UTF-8+surrogate scanner/caps 8 MiB/100k entries+files/4096 path-href/2048 token/32 depth (dirs≤32 segments/files≤33)/corrupt+missing+oversize+invalid structured failure never throws untrusted; models state/entry/identity/checksum/limits; baselineFromFullListing/begin+finishFullReconcile/confirmRemovalsWithFullListing root self ignored/dirs+files validated/token required validated/counters reset/identity+clock rollback checks; applyIncremental+context only ok&&complete, fallback/error/truncated/missing-invalid token/propsUnavailable/initial REPORT fail closed, equal-token replay NO_OP vs TOKEN_NOT_ADVANCED, path/traversal/control/duplicate/hierarchy/ancestor-file/dir→file-with-descendants rejected, file↔dir transitions safe, clock rollback fails closed; 404 removal confirmation required no snapshot mutation/descendant expansion/only full listing drops absent/no delete synthesis; paging accumulates truncated pages/finalizes complete/discards partial merge/visited-token bounded cycle PAGING_NO_PROGRESS/equal-token NO_OP or TOKEN_NOT_ADVANCED/rejects duplicate+no-progress+base-token-loop+cross-page contradictions+caps; policy 24 h/50 reports/7 d token age inclusive/injectable nowMs/clock rollback full reconcile/evaluate/shouldUseIncremental/needsFullReconcile/httpFallbackReason 403 token/507 limit/400+405+409+415+422+501 only vs 401/non-token-403/429/other-5xx normal errors/responseFallbackReason/needsRemovalConfirmation; clearIfIdentityChanged; toRemoteListingView raw files/remotePaths/remoteDirs incl `""` root/malformedChecksumFiles files-only; commitAllowed/complete only APPLIED/NO_OP; performance 10k entries ~0.34 s |
| `DavLockTest` | 19 | v0.8 Phase 8c DAV-07 L1 RFC 4918 lock primitives: exact exclusive write create request, explicit Depth validation (infinity explicit-only warning/required Depth), strict Timeout bounds/ABNF case-insensitivity/`Second-0` fail-safe, body-less refresh + UNLOCK strict Coded-URL Lock-Token, typical/multiple/zero lockdiscovery parsing with prop wrapper/prefixes, invalid/ambiguous/malformed lock tokens rejected, supportedlock + fail-closed capability helpers, DAV:error conditions/hrefs fail-safe/status mapping/non-standard `no-such-lock` ignored, XML well-formedness/DTD/entity/comment/PI/declaration strictness, stream caps never over-read, linear text accumulation, redacted toString, timeout expiry/refresh margin bounds, multistatus lockdiscovery/supportedlock extraction strict href equality, seeded fuzz fail-safe/bounded |
| `TransferDiagnosticsTest` | 8 | v0.8 Phase 8c XFER-09: HTTP status→stable error class/code mapping (auth/forbidden/not found/conflict/precondition/too large/locked/failed dependency/rate limit/quota/server/timeout/network/TLS/checksum/protocol/cancel/IO), network/TLS/checksum/cancel classification, safe human labels, deterministic entry/summary formatting with known fields, bounded collector caps entries while preserving totals/omitted count, saturation/zero-cap safety, corrupt enum-like fields normalized/displayed safely |
| `SyncMetricsTest` | 30 | v0.8 Phase 8c ARCH-08/XFER-09: aggregation files/bytes/duration/outcomes/empty no-divide/overflow saturation/negative ignored, latest deferred reason newest+stable tie-break, deterministic metric builders/deferred+stop helpers, bounded normalized history+diagnostics ordering, IEC byte + duration formatting, presentation summary/diagnostics helpers, engine per-transfer upload/download/checksum/encrypted plain-vs-wire/failed/quota-blocked/conflict/delete/safety/paused/large-run caps/multi-rule/resume/ambiguous-recovery diagnostics+metrics, state legacy defaults, normalization caps/control strip/unknown enums, DEFERRED coalescing, per-run+global eviction accounting, mid-run cancellation/exception partial counts persistence, duplicate quota-blocked conflict diagnostic once, encrypted unknown remote size wire -1 vs plain plaintext, worker deferred observability coalescing |
| `StoreObservabilityTest` | 3 | v0.8 Phase 8c ARCH-08/XFER-09 store: `recordSyncObservability` atomic merges concurrent edits, corrupt new collections backed up while logs/rules/records untouched, global diagnostic eviction aggregated into newest run metric at Store boundary |
| `DavConditionalTest` | 6 | Phase 5 DAV-10 pure conditional/backoff helpers; Phase 8c malformed percent escapes in lock tokens rejected with RFC 3986 parity: RFC 4918 If header tagged/untagged lists/Not case-insensitive/lock tokens any absolute URI scheme Coded-URL/entity tags RFC etagc incl brackets/empty entity tag rejected/resource tags path-absolute or absolute-URI rejecting `#`/whitespace between tagged lists/injection+overlength guards/Lock-Token formatting; strict IMF-fixdate GMT format/require seconds truncation/out-of-range reject |
| `RetryBackoffTest` | 7 | Phase 5 global 429 backoff tracker: per-client monotonic deadline wall only for HTTP-date delta rollback-safe, seconds/HTTP-date cap default 60s/config 0 disables/fromProfile default, fallback 1s missing/malformed, extend-only, 50ms cancellation-aware slices checking OkHttp call cancel/thread interrupt/concurrent extension, applied outermost to global+retry+probe/control waits prompt cancel, existing 2s per-request retry cap preserved |
| `TransferJobGraphTest` | 17 | v0.8 Phase 8i ARCH-03 Slice A job/action/stage model: canonical per-kind stages, `StageSpec.stoppableBefore`/`commitBoundary`, `StageKind.COMMIT_COPY`, safe composite boundaries (replace-upload atomic trash→upload→verify→commit; replace-download verify temp→backup/promote; conflict-copy commit before restore), `GroupOutcome`/`GroupResult.committedStages`/`PARTIAL_COMMIT`, `JobPlanInput.syncMode` TWO_WAY default, conflict eligibility (`syncMode`/integrity marker/keep-both), delete/expiry baseline `MISSING_BASELINE_RECORD`, `conflictCopyPaths`/`extraPathKeys`, `JobLifecycle` tracking/lifecycleStage, defensive copies, per-kind stage validation used by `AtomicJobGroup` |
| `PathLockRegistryTest` | 8 | v0.8 Phase 8i ARCH-03 Slice A path locks: deterministic lock keys, acquisition/release/conflict/reentrancy, account normalization scheme/host/default port only preserving URL path case (`/DAV` vs `/dav`), path validation/defensive copies, concurrent registry behavior |
| `TransferConcurrencyTest` | 6 | v0.8 Phase 8i ARCH-03 Slice A concurrency primitives: shared bounded admission tokens, round-robin lane heads/lane fairness, dependency-aware admission (no download starvation/deadlock), per-instance worker caps shared across concurrent `run()` calls, zero/partial capacity guards |
| `JobSchedulerTest` | 30 | v0.8 Phase 8i ARCH-03 Slice A scheduler/AtomicJobGroup: dependency validation/enforcement stable topological order, transitive `DEPENDENCY_FAILED`/`BLOCKED`/`FAIL_FAST`, cycle/self-dependency single error, iterative DFS/toposort 10k/5k scale tests, bounded fair queue phase-ordered plans no download starvation/deadlock, hook failures isolated (`ScheduleResult.hookFailures`, no outcome change), caller cancellation only when inactive, `afterGroup` once per group/invalid/implicit groups, `SchedulerAdmissionTracker` stats fix/no underflow, worker caps per-instance shared, safe stop boundaries/committed stages, `AtomicJobGroup` validation |
| `TransferJournalTest` | 22 | v0.8 Phase 8j XFER-07 Slice S1 pure journal model/codec: schema v1 strict duplicate-key/depth/UTF-8/surrogate/control scanner, round-trip/unknown fields/limits, outcome/stage/direction/action/errorClass/heartbeat/cap consistency, tombstone/conflict-copy/heartbeat/PLANNED/expiry/TTL rules, deterministic full-field tie-breaks + protected-stage-first, unmodifiable `JournalState`, redacted `toString`/`Valid`, structural privacy validation paths SafetyPaths/field allowlists/URI scheme/absolute/SAF/Windows markers/credential/header/body/approval/nonce rejection including Base64-decoded Basic padded/unpadded bounded token/delimiters, legitimate names `Basic English.pdf`/`password:notes.txt`/`docs/primary:notes.txt` allowed, corrupt input never throws |
| `TransferJournalStoreTest` | 13 | v0.8 Phase 8j XFER-07 Slice S1 bounded store: separate Preferences DataStore `noBackupFilesDir/transfer_journal.preferences_pb` singleton path, `Committed`/`Rejected` only after durable edit success (write failure not Committed), post-transform failure `Failed`, protected/recovery-critical stages excluded TTL pruning, explicit `expiresAt>0`, caps 256 entries/128 per rule/8 runs/256 KiB/field caps/default TTL 7 d, protected stages fail-closed over cap, corruption file+JSON backup, backup copy failure preserves raw, `clearAll` removes backup, `clearRule` never backs up valid raw, fail-closed atomic updates/no default `tryUpdate`, deterministic duplicate tie-break protected-stage priority, no tokens/paths/secrets |
| `SyncListingPersistenceTest` | 21 | v0.8 Phase 8k DAV-02 S3 listing state persistence: canonical per-rule codec/DataStore `sync_listing_states_json` round-trip/defaults/strict outer decode/corrupt drop+ok=false backup, per-rule 8 MiB/total 16 MiB/1000 rules deterministic eviction incl outer cap recheck after canonicalization, Store fresh identity-verified `loadSyncListingState(s)` single snapshot/path-case-preserving account binding, fresh rule enabled/profile-bound `saveSyncListingState`, atomic `commitSyncListingAndSyncedIfRule` single edit with rollback/mismatch rejection, old→no-records transition/removal/corrupt-only saveSyncedFiles, `clearSyncListingState`/`clearAllSyncListingStates`, clear hooks rule identity/scope/mode/filter/tree/passphrase/explicit record reset/profile delete/account username/URL change/profile record clear/config import REPLACE/MERGE failed intact/corrupt-oversize, disable preserves/rejects late writes, rename keeps/orphans pruned, ConfigArchive excludes/import clears atomically, corrupt `"sync listing states"` backup mapping, canonical entry cache/`encodeValidated` hot path + 1000-state performance, boundary/race/stale-state tests, no tokens/paths/secrets logs/debug/share/archive |
| `SyncCollectionClientTest` | 24 | v0.8 Phase 8l DAV-02 S4 REPORT transport: exact REPORT URL+trailing slash/Depth 0/Content-Type/exact body/no Want-Digest/Expect, path validation, same-origin default-port origin derivation/strict explicit origin validation pre-request, idempotent retry 429/502/503/504/network + Retry-After/global backoff, REPORT-only cancellation predicate before retries/backoff slices/global-cooldown slices/body reads (call cancel/thread interrupt in-flight; mid-connect limitation), 207 bounded ≤8 MiB/clamped streamed single-buffer parse/oversize/chunked rejection, fallbacks TOKEN_EXPIRED/LIMIT_EXCEEDED/UNSUPPORTED_PROTOCOL matching S2, hard `HttpStatusException` 401/non-token 403/404/429/other5xx/redirects/non-207 2xx preserving status/Retry-After no leaks, strict UTF-8 single-parse 403/507 bodies, redacted `Multistatus`/Fallback `toString`, encoded wire-path length cap, RemoteApi default fail-closed `UNSUPPORTED_PROTOCOL`, no engine/token commit/UI/probe wiring |
| `RemoteContentVerificationTest` | 34 | v0.8 Phase 8h SYNC-02 optional remote content verification: opt-in global `verifyRemoteContent=false` strict bool not RuleIdentity, corrupt/non-boolean StateCodec fail-closed false preserving other settings, ConfigArchive strict bool/old archive decode false/roundtrip, Settings `RemoteVerifyUi` card/help/trust warning/summary/FormPreservation dirty/save/reset/rebase; plain rules listing comparable server checksum (`getcontentmd5`/checksum DAV-09 SHA-256 direct, MD5/SHA-512 fresh local read, constant-time) else bounded streaming GET wire/plaintext compare, response `Digest` verifying streamed GET bytes; encrypted one streaming GET listing/response wire Digest + streaming decrypt plaintext SHA-256 compare local/recorded baseline no plaintext temp; fresh local proof hashes/hash cache not trusted; contradictory duplicate same-algorithm checksums fail closed mismatch/identical dedupe; BASELINE match records normally/mismatch unresolved protected conflict no record both sides preserved resolvable via `resolveConflicts`/no keep-both copy; network/unsupported/unreadable/malformed fail closed errors no record; post-resume server/DAV-09 checksum preferred no extra body GET else streaming wire SHA-256 vs assembled temp before decrypt/promotion; ambiguous PUT recovery HEAD checksum preserved/uploaded-digest fallback streaming remote compare uploaded wire SHA-256/mismatch safe no record error/DAV-09 markers preserved; destructive guards recorded `localHash` before remote delete propagation/replace-upload/local delete propagation/replace-download overwrite/expiry local delete, legacy/missing localHash fails closed blocks, mismatch blocks/preserves/conflict; explicit `resolveConflicts`/trash sweeps/keep-both conflict-copy uploads bypass verification; verification GET single attempt/no engine retry, cooperative per-read cancel, pause waits in-flight verification op before safe boundary, no file-progress advance/no metrics-diagnostics byte pollution, retries not attributed to delete/replace diagnostics, verification GETs reuse client/bandwidth limiter; destructive pause/cancel `abandonFile()` cleanup; engine helper behavior preserved |
| `LiveWebDavTest` (real rclone) | 5 | byte-exact PUT/HEAD/GET round-trip incl. unicode/space names, nested dir, empty file, second client sees identical bytes; encrypted upload/download/wrong-passphrase/tamper; missing folder + bad credentials fail loudly; MKCOL idempotent; PUT-to-existing precondition (skipped on rclone, enforced on Nextcloud) |

Instrumented (`androidTest`, compiled only via `:app:assembleDebugAndroidTest`,
never run on this host/CI): `KeystoreCryptoInstrumentedTest` (3 tests:
context binding, tamper, legacy blob; never deletes a pre-existing
production Keystore alias), `StoreInstrumentedTest` (5 tests:
profile/rule/settings/secrets round-trip, record clearing, conditional
merge, fresh profiles, legacy URL migration; skips on devices with existing
app data and restores captured empty state on teardown), `MainActivitySmokeTest`
(1 test: launches resumed + `FLAG_SECURE`).

### Release checklist self-tests (QA-07)

`scripts/release-check-test.sh` exercises `scripts/release-check.sh` with
stub binaries and fixture repos: **220 assertions passed** (0 failed) on
2026-12-31 after post-release hotfix `81ccd57` (172 at Phase 7). Covers
clean/dirty/non-git repo checks, comment/quote-aware
version parsing and tag agreement, changelog/docs freshness/overrides,
ambient vs `env.sh` sourcing + failure rollback, Gradle task selection
(signing configured vs blank), test XML totals/failures, live readiness
HTTP 500/timeout/curl diagnostics and TERM-ignoring server KILL cleanup,
APK discovery/CN/SHA-256/`SHA256SUMS` binding (including renamed APK alias),
portable numeric build-tools selection, atomic report, secret non-printing,
the manual GH workflow `--ambient-env` flag, and (hotfix `81ccd57`) legacy
`Signer #N` + v3 `Vx.y Signer:` parsing, real v0.7.0 release APK sample,
mixed v1/v3 dedupe, multi-signer all-CN verification, SHA-1/MD5 ignored,
`--expected-cn`/`RELEASE_CHECK_EXPECTED_CN`, and malformed/missing signer
failure cases. Actual real v0.7.0 APK output passes APK signature parsing.
Limits: stub binaries only (no real GitHub Actions/Gradle run), checksum
alias `app-release.apk`, rollback only five env vars + PATH, readiness
diagnostics lack rclone log, no nested block comments/triple quotes in
parser, ambient strictness.

### Real bugs caught by the live suite

- rclone gzips responses when OkHttp sends `Accept-Encoding: gzip`. GET was
  transparently decompressed, **HEAD was not** — `headSize()` returned the
  compressed length (20 for a 26-byte file) and upload verification would
  have failed / recorded wrong sizes. Fix: send `Accept-Encoding: identity`,
  reject forced Content-Encoding on GET, and ignore HEAD sizes on encoded
  responses.
- rclone's WebDAV server ignores `If-None-Match` on PUT (documented above).

## Data-loss scenarios covered by tests

| Scenario | Expected | Test |
|---|---|---|
| Multi-rule run: rule 1 uploads/expires, rule 2 runs after | Rule 1's records/tombstones survive (atomic merge per rule) | `SyncEngineTest.multiRuleRunKeepsEveryRulesRecords` |
| Upload failed this run (remote copy vanished) | Expired local file is KEPT, never deleted | `SyncEngineTest.expiryKeptWhenRemoteCopyMissingAndUploadFailsThisRun` |
| Path is a conflict this run | Expired local file is KEPT | `SyncEngineTest.expiryKeptWhenFileIsInConflictThisRun` |
| Remote file missing or size changed vs record | Expired local file is KEPT (local is the only good copy) | `SyncEngineTest.expiryKeptWhenRemoteIsNoLongerListed` |
| Another enabled rule still needs the document | Expiry delete skipped | `SyncEngineTest.expiryBlockedWhenAnotherEnabledRuleStillNeedsTheSameDocument` |
| Unrelated rule with same filename | Does not block, its file is kept | `SyncEngineTest.expiryOtherRuleGuardUsesDocumentIdentityNotRelativePath` |
| Rule edited/deleted/disabled mid-run | Records not resurrected; expiry stops; deleted rule leaves no zombie records | `SyncEngineTest.ruleEditedMidRunDoesNotResurrectClearedRecords`, `ruleDeletedMidRunDoesNotLeaveZombieRecords`, `expiryStopsWhenTheRuleIsDisabledDuringTheRun` |
| Rule edited (folder/remote/filters/encryption changed) | Old records/tombstones cleared; old folder grant released if unused | UI `FolderForm` + `RuleIdentity`, `SyncEngineTest.ruleEditedMidRun…` |
| Rule deleted | Its records/tombstones are removed | UI `FoldersScreen` atomic update |
| Encrypted tombstone, another device uploaded a new version | Re-downloaded (size changed) | `EdgeCasesTest` (`plannerEncryptedTombstoneReDownloadsWhenRemoteSizeChanged`) |
| File on both sides, different size | Conflict, neither side overwritten (all modes) | `PlannerTest`, `EdgeCasesTest`, `SyncEngineTest.twoWayUploadsAndDownloadsMissingFilesAndKeepsConflicts` |
| Encrypted file edited locally | Conflict via expected on-wire size | `PlannerTest` |
| Expired download deleted locally | Not re-downloaded while remote unchanged; re-downloaded when remote size changes | `SyncEngineTest.expiredDownloadIsDeletedTombstonedNotReDownloadedAndRefreshedOnRemoteChange` |
| File edited after sync (size or mtime) | Never auto-deleted; with effective baseline hash (`record.localHash ?: migratedLocalHashes`) present, same-size/same-mtime edits (including legacy expired record edited same run after migration) and unreadable files are kept (file+record, no tombstone/deletion, skip logged, may repeat); unchanged legacy expires/deletes; legacy null-hash with no migrated hash keeps metadata-only expiry | `SyncEngineTest.expiryKeepsSameSizeEditAndDropsItsRecord`, `expiryKeepsFilesWhenProviderReportsNoMtime`, `HashHardeningTest.expiryHashGuardKeepsEditedOrUnreadableFileAndDeletesUnchanged`, `HashHardeningTest.expiryUsesMigratedHashToCatchSameRunEditAndStillDeletesUnchangedLegacy` |
| Symlink/dir now at recorded URI | Never deleted | `SyncEngineTest.expiryNeverDeletesADirectoryAtTheRecordsUri` |
| Timestamp before sync (clock change) | Not expired | `EdgeCasesTest` |
| Wrong passphrase / tampered / truncated encrypted file | Hard failure, no plausible plaintext written, temp cleaned | `FileCryptoTest`, `EdgeCasesTest`, `SyncEngineTest.wrongPassphraseDownloadFailsAndLeavesNoTargetOrTempBehind`, `DownloadResumeTest`, `LiveWebDavTest` |
| WDS4 padded/tampered length or padding, > `MAX_PLAIN_SIZE` | Failure, no plausible plaintext, no cleartext length in header | `FileCryptoTest` WDS4 tests, `EncryptedFoldersAndPaddingTest` |
| Interrupted download mid-stream | Resumes with Range/If-Range only on strong ETag; weak/missing ETag or `200` restarts from zero; temp cleaned on failure/cancel; conditional 200/206 requires matching response ETag. Cross-run (strong ETag + known size): keeps `.wds-part-<key>` + authenticated v2 sidecar (full SHA-256 received wire prefix digest, 128-bit profile-bound binding, HMAC-SHA256 tag, ≤2048 bytes) across retryable exhaustion/cancellation with >0 wire bytes, resumes next run at offset after key/name/stat/metadata/binding/digest validation, complete adopted temp promotes without GET; validated final temp digest whenever resumed; invalid/tampered/forged/legacy v1/unauthenticated pairs discard temp+sidecar and full-redownload from byte 0 with existing target/record untouched; deleted on 412/final 416/4xx/size/cap/decrypt/hash/target/snapshot/race failures or stale >7 days (progress-gated refresh); weak/missing ETag or unknown size gets within-run only; sidecar contains no plaintext names/credentials/paths, local plaintext partial may remain up to 7 days; best-effort tamper-evidence only | `DownloadResumeTest`, `CrossRunResumeTest`, `ResumeSidecarTest`, `DownloadCapTest`, `WebDavClientTest` |
| Download at/over caps | Exactly 8 GiB accepted at pre-GET check, 8 GiB+1 rejected before GET, unknown-size 512 MiB enforced via 206 total | `DownloadCapTest`, `SyncEngineTest` |
| Another device wrote a file after our listing | PUT fails on `If-None-Match: *` instead of overwriting; download target race aborts | `WebDavClientTest.putThrowsOn412`, `SyncEngineTest.uploadRejectedByCreateOnlyGuard…`, `downloadTargetRaceAbortsKeepingTheExistingFile` |
| Provider auto-renames created folders | Abort safely, no files misplaced | `SyncEngineTest.providerAutoRenamedDirectoryAbortsSafelyInsteadOfMisplacingFiles` |
| Destructive delete wants to trash old copy | Moved to `.wds-trash*` first; move failure leaves original + record untouched; retention sweep honours stamp and 0 = forever | `TrashTest`, `EncryptedFoldersAndPaddingTest` |
| Conflict resolution / deletion propagation / replace | Moves discarded or replaced copy to trash, only removes records for succeeded paths; one-way rules never mutate the opposite side | `TrashTest`, `FinalReviewFixesTest`, `EncryptedFoldersAndPaddingTest`, `SyncEngineTest` |
| Sibling rules share a trash location | Retention uses max days across enabled siblings; any 0 = keep forever disables sweep; stamp-only sweep leaves arbitrary files untouched; exact `.wds-trash` never synced even with hidden | `FinalReviewFixesTest`, `TrashTest` |
| Remote ETag changed since baseline, or same-size edit after sync | With Propagate edits on, a remote-only edit auto-downloads in two-way/download-only rules when local is unchanged (conditional GET with strong ETag, strict response validation, verified temp, old local → trash, baseline updated); both-sides-changed, upload-only remote-only, and unknown/0 local metadata stay conflicts; uploads record post-upload stat baseline when available; deletion propagation still blocked by changed ETag; failed/conflicted paths keep old baseline so retries and conflicts persist safely across runs | `FinalReviewFixesTest`, `PlannerTest`, `TrashTest`, `EncryptedFoldersAndPaddingTest`, `DownloadResumeTest` |
| Remote edit races a local edit during replace download | Mid-sync target re-check confirms by matching local hash even when provider metadata is unknown, or requires known local size ≥ 0 and mtime > 0 without a hash; hash mismatch/unreadable or changed target aborts safely; missing metadata without hash aborts with "cannot confirm local file unchanged during download, kept existing"; keeps existing local file, creates no backup/trash, cleans temp, leaves baseline unchanged | `FinalReviewFixesTest`, `HashHardeningTest` |
| Remote edit with Propagate edits on | Two-way/download-only remote-only edit (ETag mismatch or size/mtime) auto-downloads when local unchanged; both-changed and upload-only remote-only stay conflicts (keep-both still applies to two-way); download-only local-only stays conflict | `FinalReviewFixesTest`, `PlannerTest`, `TrashTest` |
| Weak/malformed ETags | Never used as If-Match/If-Range resume validators or for cross-run resume (compat mode included); remote-only size/mtime edit still auto-downloads via fresh GET without If-Match; replace downloads/keep-both canonical restore pass strong listing ETag + require compatible 200/206 response ETag (strong exact, weak RFC 9110 weak comparison); default mode passes weak listing ETag as expectedEtag and fails closed on malformed listing ETag/missing/mismatch; plain new downloads pass null; default weak/no-ETag replace-upload/delete/KEEP_LOCAL MOVE stat re-probe fails closed on unconfirmable remote and always aborts on definite size/mtime mismatch; replace-upload falls back to trash+create after confirmed stat match, MOVE without If-Match. Opt-in `allowWeakServerEtags` (default false; not identity) proceeds through trash-backed paths with a compatibility note when unconfirmable, passes expectedEtag=null for weak/missing/malformed/unusable listing ETags on replace downloads (local snapshot/hash, verified temp, local trash backup still active), keeps strong ETag paths strict, and logs once-per-listing diagnostic when compat off; `resolveConflicts` surfaces listing/compat notes in failure IOException and success log | `WeakCompatTest`, `HashHardeningTest`, `FinalReviewFixesTest`, `WebDavClientTest`, `DownloadResumeTest`, `WebDavUrlAndCodecTest` |
| Resume sidecar tamper/binding/legacy | Deterministic bounded ASCII v2 `WDS-RESUME-SIDECAR` (≤2048 bytes) ordered expected wire size ≤8 GiB, exact received bytes, base64url strong ETag ≤512 bytes, enc flag, full SHA-256 received partial wire prefix, 128-bit profile-bound binding, HMAC-SHA256 tag; strict decode rejects legacy v1/unknown/truncation/control/non-ASCII/duplicates/reorder/unknown/malformed/bounds/bad key/tag without throwing; production `AndroidResumeKeyProvider` wrapped 32-byte per-install secret via `KeystoreCrypto` AES-GCM AAD `resume-sidecar-key:v1` app-private prefs process-wide locked/cached commit+read-back checked, corrupt regeneration/null fail-safe; every temp streaming wire digest, `writeRaw` fail-closed, final temp re-verification whenever resumed (incl ranged retry fallback), `resumeUsed` reset on 200, lazy `wa` open, encrypted ciphertext digest, checksum/decrypt order unchanged; legacy/unauthenticated/tampered pairs discard for full redownload; backups excluded | `ResumeSidecarTest`, `CrossRunResumeTest`, `EngineTestSupport`, `SecurityUiTest`/manifest inspection |
| Replace-existing local backup/promote | Old local moves to local trash via rename or verified copy fallback (source size known; source/copy SHA-256 verified before deleting original; unknown size fails closed); temp promoted by rename or verified copy into target name (name/size/hash checks); failure deletes only created target, restores backup by rename or verified copy-back (NonCancellable during cancellation), else backup stays safely in local trash with name in error; non-atomic crash window may leave partial target + backup in trash (manual/next-sync recovery) | `ReplaceFallbackTest`, `TrashTest`, `CrossRunResumeTest` |
| Content-hash local baselines | `localHash` stored on upload/replace/conflict-copy/download/replace-download/keep-both canonical; legacy migration hashes only strict size+mtime matches and never overwrites; replace-download pre-check mismatch/unreadable → late conflict preserving both sides/no trash/baseline retained; keep-both restore succeeds with unknown metadata when hash matches; delete-local hash mismatch keeps local, removes stale record, logs skip; next sync uploads local (two-way/upload-only) or leaves untouched (download-only); expiry hash guard uses record or migrated hash, keeps edited/unreadable local and record, deletes unchanged legacy; legacy null hash with no migrated hash keeps metadata fallback | `HashHardeningTest`, `ContentHashTest`, `FinalReviewFixesTest`, `EncryptedFoldersAndPaddingTest`, `WebDavUrlAndCodecTest` |
| Local hash cache scope/invalidation/caps | Opt-in default off; entries keyed ruleId+relativePath with v2 length-prefixed scope binding rule identity/profile account/local tree or MediaStore source/remote path/mode/filters/encryption settings; reuse only exact scope/path/algorithm `sha256-v1`/size/mtime; unknown/odd metadata never cached/reused; edits/renames/deletions/delete propagation/expiry/downloads/replacements/conflict resolution local trash KEEP_REMOTE/rule disable-delete-identity change/profile account removal/import invalidate/prune; cache excluded from ConfigArchive/debug/diagnostics/share and cleared atomically on import; caps 20k/rule 50k total 8 MiB UTF-8 with oldest-first eviction and exact persisted suffix; cold restart memory equals disk; cache write failure swallowed | `LocalHashCacheTest`, `HashCacheIntegrationTest`, `TransferProgressTest` |
| Remote content verification fails closed / conflicts / bypasses | Opt-in global `verifyRemoteContent` default false; plain proof prefers comparable listing/DAV-09 checksum (SHA-256 direct, MD5/SHA-512 fresh local read, constant-time) else bounded streaming GET wire/plaintext hash; response `Digest` verifies streamed GET bytes not GET avoidance; encrypted always one streaming GET listing/response wire Digest + streaming decrypt plaintext SHA-256 compare local/recorded baseline no plaintext temp; local proof hashes always fresh/hash cache not trusted; contradictory duplicate same-algorithm checksums fail closed mismatch, identical dedupe; BASELINE match creates record, mismatch unresolved protected conflict no record/both preserved/resolvable via `resolveConflicts` no keep-both conflict copy; network/unsupported/unreadable/malformed fail closed no record; post-resume prefers server/DAV-09 checksum no extra GET else streaming remote wire SHA-256 vs assembled temp before decrypt/promotion; ambiguous PUT recovery HEAD checksum preserved/uploaded-digest fallback streaming compare uploaded wire SHA-256/mismatch safe no record error/DAV-09 markers preserved; destructive guards verify recorded `localHash` before remote delete propagation/replace-upload/local delete propagation/replace-download overwrite/expiry delete, legacy/missing localHash fails closed blocks when enabled, mismatch blocks/preserves/conflict; explicit conflict resolution/trash sweeps/keep-both conflict-copy normal uploads bypass verification; pause/cancel waits current verification op/abandonFile clears progress | `RemoteContentVerificationTest`, `BandwidthTest`, `TransferProgressTest`, `SyncEngineTest` |
| Sync listing delta/removal/fallback/paging | Pure module: canonical JSON v1 state/entries/identity/checksum; full-listing baseline/reconcile confirms removals only with full listing; any 404 incremental removal returns REMOVAL_CONFIRMATION_REQUIRED without snapshot mutation/descendant expansion/no delete synthesis; fallback/error/truncated/missing-invalid token/propsUnavailable/initial REPORT fail closed; equal-token replay NO_OP vs TOKEN_NOT_ADVANCED; path/traversal/control/duplicate/hierarchy/ancestor-file/dir→file-with-descendants rejected, file↔dir safe; clock rollback fails closed; pager accumulates truncated pages/discards partial merge/bounded visited-token cycle PAGING_NO_PROGRESS/rejects contradictions; policy 24 h/50/7 d + 403 token/507 limit + only narrow HTTP fallbacks without masking auth/rate-limit/5xx | `SyncListingStateTest` |
| Same-size/same-mtime local edit with **Verify file contents** + **Propagate edits** | Engine hashes extension-visible local files each sync; planner extends `localChanged` only when both record/current hashes are non-null: two-way/upload-only replaces upload, download-only/both-changed conflict; unreadable hash or legacy null hash falls back to metadata; `verifyContents` without `propagateEdits` does not prehash/change behavior; toggling is detection-only and resets nothing; legacy migration laundering remains on first run | `VerifyContentsTest`, `WebDavUrlAndCodecTest` |
| Newly seen matching file on both sides (unrecorded or after failed PUT recovery) | Creates `direction = "BASELINE"` record with one-time SHA-256 (reuses verify hash) without transfer; skips excluded/conflict/protected/unreadable paths; later hash/ETag/expiry guards apply; `syncedAt = now` starts/resets expiry timer for previously untracked files; snapshots metadata + local hash without proving remote bytes equal local (same-size create-both/post-recovery differing bytes can be recorded as synced) | `VerifyContentsTest` (`ambiguousRecoveryFailureThenBaselineAndDetectsSameSizeEdits`, `createBothSameSizeCreatesBaselineRecordWithoutTransfer`, `baselineSkipsExcludedConflictAndErrorPathsAndSkipsUnreadableBaseline`) |
| Download temp/plaintext hash read fails | Aborts fail-closed before backup/promote (`cannot verify content hash of downloaded <name>`), cleans temp, keeps old local/baseline and creates no record; applies to plain, encrypted plaintext temp, and replace downloads | `VerifyContentsTest` |
| Ambiguous PUT recovery | Accepted only with captured uploaded-byte digest (spool/encryption/request-body after full copy); missing digest throws `cannot confirm uploaded content hash after recovery` and next run creates `BASELINE`; no post-PUT live re-read; spooled digest computed pre-PUT so recovery can still accept a pre-existing same-size object if request never sent | `VerifyContentsTest` |
| Encrypted rule remote trash naming | Remote `.wds-trash/` basename hidden for any encrypted rule: token when `encryptFilenames` on, `<stamp>-<randomHex(8)>` for content-only/folder-name-only encryption; plaintext rules keep basename; collision suffix and retention stamp parsing unchanged; local `.wds-trash-<UTC>-<name>` remains plaintext on device | `VerifyContentsTest`, `TrashTest` |
| Advanced filters exclude a file on one/both sides | Filtered path is not uploaded/downloaded/replaced/conflicted/deleted; filtered records are fully inert (no hash migration/pre-hash, baseline refresh, expiry, deletion, delete propagation); toggle filter back re-detects conflicts if remote changed while hidden | `FileFilterTest`, `PlannerTest`, `SyncEngineTest` (`filteredRuleSyncsOnlyMatchingFilesAndNeverTouchesFilteredOutPaths`, `filterExclusionsDoNotTriggerDeletePropagation`, `metadataFilteredPathRecordStaysInertForExpiry`, `metadataHiddenRecordStaysInertAndConflictsWhenVisibleAgain`) |
| Metadata bounds with encrypted rule or unknown metadata | Unencrypted both present sides must pass own metadata; encrypted rules use local plaintext when present, remote-only skips bounds until downloaded/local; unknown size (`<0`)/mtime (`<=0`) fails active bounds; malformed/inverted filters fail closed | `FileFilterTest`, `PlannerTest`, `FilterFormUiTest`, `SyncEngineTest` (`encryptedMetadataFiltersUseLocalPlaintextSizeAndMtime`) |
| Invalid filter rule save/sync or conflict resolution on filtered path | Filter pre-validated before network/record mutation; `resolveConflicts` validates current filter, uses fresh local metadata for KEEP_LOCAL (including encrypted without record), leaves filtered paths untouched with failure log; conflict copies created/uploaded only when current path+local metadata filters pass else unresolved conflict with note | `SyncEngineTest` (`invalidFilterRuleFailsSafelyBeforeNetworkOrRecordMutation`, `invalidFilterVariantsFailBeforeNetworkOrRecordMutation`, `resolveConflictsValidatesFiltersAndSkipsFilteredOutPaths`, `resolveConflictsKeepLocalChecksFreshLocalMetadataInsteadOfStaleRecord`, `resolveConflictsKeepLocalEncryptedWithoutRecordChecksFreshLocalMetadata`, `conflictCopyGenerationRespectsCurrentPathAndMetadataFilters`), `RulesAndWorkerTest` |
| MediaStore duplicate content (hash dedupe) | Keeps lexicographically smallest path, logs count/example; skipped duplicate actions/expiry/conflicts suppressed; records inert/protected (not tombstoned/pruned/migrated/baseline-refreshed) including TWO_WAY+propagateDeletions/UPLOAD_ONLY/toggle; unreadable file unique via null sentinel (single read); unchanged record reuses persisted hash on path+strict size+mtime; computed hashes persist | `EngineSafetyTest` (`dedupeSkippedLocalPreservesTwoWayAndPropagateDeletionState`, `dedupeSkippedLocalIsNotUploadedOrConflictedInUploadOnly`, `smallerDuplicateAppearingWithDedupeToggledOnLeavesExistingSkippedRecordsUntouched`, `dedupeReusesRecordHashWhenMetadataMatchesAndRepersistsComputedHashes`, `unreadableMediaDedupeReadsOnceAndSkipsMigrationAndBaselineRehash`), `MediaStoreLayoutTest` |
| MediaStore expiry failure/overlap | Per-item `single()`/delete failure logs error, protects record, continues and counts failures so completed records merge; expiry conservatively skipped while any other enabled rule exists | `EngineSafetyTest` (`expiryDeleteFailureLogsErrorProtectsRecordAndKeepsCompletedTransfers`, `expiryLookupFailureLogsErrorProtectsRecordAndKeepsCompletedTransfers`, `mediaStoreExpirySkippedWhileAnyOtherEnabledRuleExists`) |
| MediaStore write/download/rename safety | Exact target MIME (PNG/MP4/unknown rejected), correct Images/Videos collection, `IS_PENDING` set/clear/cleanup, allowed top-level dirs, virtual root fail-closed, rename collision/MIME/RELATIVE_PATH/cross-collection rejection; API<29 writes fail with guidance; RecoverableSecurityException/ownership errors fail safely with clear messages; partial access fail-closed | `MediaStoreLayoutTest`, `EngineSafetyTest` (`mediaStoreDownloadUsesFinalExtensionAndMimeForMediaTempsAndRejectsUnknown`, MediaStore fake-FS tests) |
| Bandwidth-limited transfer pause/cancel/corrupt config | Only PUT request bodies and GET/Range response bodies throttled (wire bytes incl encrypted ciphertext); control requests/headers/probes/stat/quota/picker test/MKCOL/DELETE/COPY/MOVE/PROPFIND never throttled; pause/cancel releases upload pacing so current PUT finishes intact at link speed and engine stops at next safe file boundary (no partial remote overwrite), download release finishes clean temp/resume, worker cancel hard-aborts waits with cleanup; corrupt persisted values fail open unlimited/inherit; explicit rule `0` unlimited distinct from null inherit | `BandwidthTest` (`throttledPutPreservesProgressAndResponseChecksumComposition`, `injectedCancelledPredicateOnUploadReleasesPacingAndCompletesWholeBody`, `injectedCancelledPredicateAbortsThrottledDownloadPromptly`, `downloadReleasePredicateStopsPacingAndCompletesBody`, `controlRequestsAreNeverThrottledOrDownloadLimited`, `engineThrottlesEncryptedUploadByCiphertextAndComposesQuotaChecksum`, `bandwidthSettingsRoundTripLegacyDefaultsAndCorruptNormalization`, `ruleBandwidthOverridesRoundTripLegacyAndCorruptValuesDropToInherit`), `BandwidthUiTest`, `WebDavClientTest` |
| Rule advanced filter change | `RuleIdentity` includes all 8 advanced fields (glob lists order-insensitive normalized; regex/whitespace verbatim; blank patterns preserve identity); changing clears rule records/tombstones; filter labels/chips/inspector reflect changes | `RulesAndWorkerTest` (`ruleIdentityIncludesAllAdvancedFilterFieldsAndNormalizesGlobSets`), `WebDavUrlAndCodecTest` (`advancedFilterFieldsRoundTripAndLegacyRulesKeepDefaults`), `FilterFormUiTest` |
| Deferred scheduled rule | Per-rule DEFERRED logs + app-level summary show Deferred in health; DEFERRED ignored by scheduling latest-run map so blocked rule retries with backoff, not NOT_DUE; mixed runs log only actual rule runs | `RulesAndWorkerTest` (`workerGateKeepsDeferredRuleBlockedForRetryAndNotDueOnlyAfterActualRun`, `workerDeferralsEmitPerRuleAttributedLogsAndKeepGlobalSummary`), `RuleConditionsTest` (`perRuleDeferredLogsDoNotCountAsActualRunsForScheduling`), `SyncPresentationTest` |
| Rule health totals/next-run wording | Tracked files/plaintext bytes count active records with known local size incl. real 0, encrypted unknown local contributes 0 not ciphertext, metadata-filtered inert records skipped when rules supplied; next-run wording approximate (global min worker interval; per-folder disabled/manual/no-log/due/overdue/future); latest-log ordering timestamp + later-index tie-break shared | `SyncPresentationTest` (`trackedTotals...`, `nextRunExpectationCovers...`, `workerIntervalHoursMatchesScheduler...`, `latestActivityHelpers...`, `ruleHealthSummary...`) |
| Misconfigured/invalid schedule | Invalid specs fail validation/save and are unscheduled; produce no DEFERRED logs/retry; schedule validation errors surfaced in health; manual Sync now still works | `CronExpressionTest`, `ScheduleEvaluatorTest`, `ScheduleFormUiTest`, `RulesAndWorkerTest`, `SyncPresentationTest` |
| Schedule cadence/catch-up/DST | Due/never-run/catch-up once within current local day's qualifying cron occurrences, no duplicate same-minute, manual run resets cadence, spring-forward gaps skipped/window transition, fall-back fires once at earlier offset, legacy schedule precedence/global gating preserved, worker tick 15-min minimum for calendar restrictions and legacy clamp | `ScheduleEvaluatorTest`, `ExpandedConditionsTest`, `RulesAndWorkerTest`, `ScheduleFormUiTest`, `SyncEngineTest` |
| Network/device condition and deferral classification | WIFI_ONLY unmetered+allowed transport vs ANY_NETWORK metered honoring allow flags; conflicting snapshot conservative; VPN/SSID fail-closed; speed unknown/0 never defer; thermal MODERATE/USB API guards; transient statuses defer/retry/log DEFERRED, routine schedule/manual/skip/invalid states are non-deferral success; documented status precedence | `ExpandedConditionsTest`, `RuleConditionsTest`, `RulesAndWorkerTest`, `SyncPresentationTest`, `ConditionFormUiTest` |
| Reboot/update/time/timezone reschedule | Reschedules periodic work and enqueues unique KEEP catch-up with same constraints/30-min linear backoff; stale catch-up cancelled; corrupt settings/rules/store-reset skips without cancelling existing work; valid manual-only cancels; rule toggle/delete/save reschedule | `RulesAndWorkerTest` (`rescheduleReceiver...`, `schedulerPlan...`), `SyncScheduler`/`ScheduleRescheduleReceiver` |
| Sensitive data in logs/diagnostics/pseudonyms | Strict secret redaction at all levels (PEM/URL userinfo/secret query keys/headers/JSON/XML/assignments/known/high-entropy), PATH/STRICT pseudonymous hashing, idempotence, bounded input/output caps, fail-closed malformed XML/JSON/URL, deterministic bundle within 128 KiB valid JSON with conservative settings-key filtering | `LogRedactionTest` (48), `DiagnosticsBundleTest` (20) |
| App lock transition security | Launch locked, timeout boundary, repeated background keeps timer, screen-off behavior, failed attempts saturating, invalid enabled config fail-closed, clock rollback fail-closed, disabled clears state; policy only (no UI/gate wiring) | `AppLockPolicyTest` (15) |
| Cancellation mid-run | Completed records/removals persisted before rethrow and before trash sweep; temp/copy inputs closed, partial copies deleted | `FinalReviewFixesTest`, `DownloadResumeTest` |
| Wrong/too-long/invalid encrypted folder token | Fail loudly, no plaintext fallback, no network mutation; only visible planned uploads/replacements validate new folder tokens | `EncryptedFoldersAndPaddingTest`, `EncryptedNamesTest` |
| Auth failure / 404 / redirect / 200 login page during listing | Rule error, never an "empty remote" that triggers wrong uploads | `WebDavClientTest` list/redirect tests |
| Server omits `getcontentlength` or SAF `length()` is -1 | Unknown size: never a conflict, never an expiry delete | `EdgeCasesTest`, `SyncConstraintsTest`, `SyncEngineTest.unknownLocalSizeIsSpooledWithRealLengthAndRecordedUnknown` |
| MKCOL returns 403 on existing collection (live) | Confirmed via PROPFIND and tolerated; truly missing still errors | `WebDavClientTest.ensureCollection…` tests |
| Corrupt stored JSON | Fallback to defaults, raw data backed up, `corruptKeys` surfaced, no crash | `WebDavUrlAndCodecTest` |
| Credentials at rest | Android Keystore AES-GCM, versioned blob + context AAD, `allowBackup=false`, `FLAG_SECURE` | `KeystoreCrypto`, manifest, `MainActivity` |
| Server password / passphrase in logs | Never logged; unreadable secret produces a clear re-entry message | `SyncEngineTest.unreadableStoredSecrets…`, code review |
| Mass-delete / mass-change brake trips | Blocked after plan+expiry candidates and before any destructive mutation/root MKCOL/temp cleanup/record pruning/expiry/trash sweep; no file/remote/record/baseline changes; earlier rules may have run; run stops at first blocked rule with `safetyBlockedCount`; manual confirm shows counts/percent/reason/fingerprint/rule and issues one-shot fresh-nonce approval; scheduled requires manual confirm or per-rule `allowMassDeletes`; replay/expired/mismatched approvals blocked | `SafetyTest`, `EngineSafetyTest`, `SafetyUiTest`, `RulesAndWorkerTest` |
| Unsafe rule-root or untracked/tombstone deletion attempt | `SafetyPaths` rejects blank/root/dot/dot-dot/separator/backslash/NUL/control; remote strictly below root; local resolved descendant never tree root; opaque SAF falls back authority+doc-id; legal names preserved; unsafe listing name becomes non-confirmable path safety block; planner requires non-tombstone baseline; engine refuses delete without baseline; delete record pruning deferred until safety allows; expiry exact child+root; download backup root; null display-name fail closed; 404/proxy empty listing guard; no cascade rule-root deletion | `SafetyTest`, `EngineSafetyTest`, `SafetyUiTest`, `SyncEngineTest`, `PlannerTest` |
| Manual sync state on rotation/process death | Unique foreground WorkManager job monitored by `SyncViewModel` | `WorkerDecision` mapping; on-device follow-up |

## Not yet covered (needs a real device; follow-up)

- v0.8 Phases 8i–8l: covered by new JVM suites `TransferJobGraphTest` 17 (0.939 s), `PathLockRegistryTest` 8 (0.196 s), `TransferConcurrencyTest` 6 (0.002 s), `JobSchedulerTest` 30 (1.874 s), `TransferJournalTest` 22 (0.989 s), `TransferJournalStoreTest` 13 (0.771 s), `SyncListingPersistenceTest` 21 (8.479 s), `SyncCollectionClientTest` 24 (4.010 s) and changed `ConfigArchiveTest` 47 (51.327 s), `DebugBundleExportTest` 12 (1.120 s), `WebDavUrlAndCodecTest` 35 (0.032 s); combined live-rclone verification on merged `906074b` passed (`/tmp/opencode/v08-phase2e-live.log`, `EXIT:0`, BUILD SUCCESSFUL): 1851 total = 1850 passed + 1 rclone skip, 0 failures/errors, 91 suites; worktrees `5f7becc` 86/1732 (1727+5), `4ea42f9` 84/1706 (1701+5), `0ce5d37` 84/1731 (1726+5), `4427fee` 90/1827 (1822+5); main XML total 246.33 s. Not covered on this host: ARCH-03 no engine/parallel/settings/UI wiring (Slice A default unused); Slice B1 worktree `v08-arch03-b1` in progress not merged (thread-safe engine support/wiring sequential unchanged, no settings/parallel); no device/Compose tests for any parallel/queue UI; XFER-07 S1 no engine/Store/UI/ConfigArchive wiring, single-process assumption, Android `noBackupFilesDir`/backup exclusion inspected not device-tested, protected-stage fail-closed-over-cap; DAV-02 S3 no engine REPORT wiring/opt-in UI, disable preserves/rejects late writes/toggle-off clear deferred S5/S6, path-case account binding documented, no Android device tests; DAV-02 S4 REPORT transport exists but no engine/token commit/UI/opt-in and probe does not issue REPORT; no live compliant REPORT server (rclone lacks REPORT; MockWebServer/fakes/unit tests primary); 404 S5 missing-root contract, paging loop bounds/repeated-token/removal confirmation/staleness/atomic commit/safety rollback S5, S6 live skip/stale conformance/UI switch; explicit origin override caller-trusted/test-only; REPORT-only cancellation tiny non-REPORT delta; `Multistatus.toString` static errorMessage. Research `/tmp/opencode/arch03-xfer01-research.md` (344 lines), `/tmp/opencode/xfer07-research.md` (1381 lines), `/tmp/opencode/dav02-dav07-research.md` (557 lines); owner decisions pending; reviews `REVIEW.md` §§41–44.
- Historical v0.8 Phase 8h SYNC-02 remote content verification: covered by JVM `RemoteContentVerificationTest` 34 (4.676 s), changed `BandwidthTest` 34 (2.077 s), `TransferProgressTest` 17 (0.008 s) and support `EngineTestSupport.kt`; main combined live-rclone verification on merged `13e95a1` passed (`/tmp/opencode/v08-phase2d-live.log`, `EXIT:0`, BUILD SUCCESSFUL): 1707 total = 1706 passed + 1 rclone skip, 0 failures/errors, 83 suites; worktree final `v08-sync02-fix` `1f3d942` 1707 total = 1702 passed + 5 skipped, 83 suites (`/tmp/opencode/v08-sync02-fix.log`); main XML total 222.57 s. Not covered on this host: no Compose/device tests for Settings verification card/help/trust warning/summary row or verification progress/abandon UI; no real SAF/MediaStore/encrypted device verification of streaming decrypt/hash over large files; no real-server remote verification matrix beyond MockWebServer/fake engine/live rclone non-verifying path; global toggle only/no per-rule override/not `RuleIdentity`; encrypted always streaming GET/decrypt; destructive requires recorded `localHash` (legacy/missing records block destructive when enabled); baseline mismatches no keep-both conflict copy (resolvable via existing `resolveConflicts`); explicit conflict resolution/trash-retention sweeps/keep-both conflict-copy normal uploads intentionally bypass verification; verification GET single attempt/no engine retry loop (shared client transport behavior applies), pause waits for current verification operation; extra network/IO opt-in; response `Digest` cannot avoid GET; ConfigArchive schema v1 older strict readers reject new archives because `verifyRemoteContent` always emitted (new readers decode old archives as false); P2 notes final quick delta `markPaused` partial bytes direct-use/pre-existing, direct tracker test throttle interval. Reviews `REVIEW.md` §40. In-flight unmerged worktrees (not merged): ARCH-03 Slice A `d77d9ac` + fix agent running (8 new files; reviews no P0, P1s composite safe boundaries/conflict intermediate commit/dependency enforcement/queue fairness/hook isolation being fixed); XFER-07 S1 `8636c97` (4 new files; reviews underway, P1s store Committed on durable write failure + TTL protected entries being addressed); research docs `/tmp/opencode/arch03-xfer01-research.md` + `/tmp/opencode/xfer07-research.md`.
- Historical v0.8 Phase 8f/8g DAV-02 S2 + SYNC-01/ARCH-04: covered by JVM `SyncListingStateTest` 37, `LocalHashCacheTest` 22, `HashCacheIntegrationTest` 27, `TransferProgressTest` 16 and support `EngineTestSupport.kt`; main combined live-rclone verification on merged `1d00641` passed (`/tmp/opencode/v08-phase2c-live.log`, `EXIT:0`, BUILD SUCCESSFUL): 1671 total = 1670 passed + 1 rclone skip, 0 failures/errors, 82 suites; worktrees DAV-02 S2 final `e383389` 1621/80 (1616+5), SYNC-01/ARCH-04 final `8217cc1` 1634/81 (1629+5). Not covered on this host: DAV-02 S2 is pure only — no engine/state/UI/client wiring (S3–S6), no store/snapshot persistence/archive/backup/share/clear integration, no atomic state+token+records commit, no REPORT transport or token-first full PROPFIND baseline, no remote delete derivation from REPORT, no Android/device tests; no positive live DAV-02 server (rclone lacks REPORT; MockWebServer/fakes/unit tests primary); opaque-token replay only equal detectable bounded by 24 h/50/7 d/clock rollback; schema v1 no legacy v0; responseFallbackReason does not simulate maxFiles/malformed-entry path checks (P2 KDoc overclaim + 100k boundary test gap). SYNC-01/ARCH-04 — Android/device instrumentation absent (JVM/fake-FS/Store-level only); no Compose UI tests for Settings card/help/hashing labels/notifications (pure/helper tests only); no real SAF/MediaStore data/media store binding/performance measurement on device; same-size+same-mtime stale-hash heuristic risk (strict verifyContents users keep cache off/clear; destructive/post-download/restore guards fresh); opt-in default OFF owner decision pending; entries retained while disabled until cleared/evicted/import/rule/profile changes; fixed caps/checkpoint cadence; hashing progress reuses SCANNING phase; no per-rule toggle; cache excluded from config/debug/diagnostics bundles/no archive; archive payload schema v1 so older strict readers reject new archives because `localHashCacheEnabled` always emitted (new readers decode old); scope-validated update only; no cross-run background worker beyond inline checkpoints. Reviews `REVIEW.md` §§38–39.
- Historical v0.8 Phase 8d/8e SYNC-03 resume sidecars + QA-03 conformance tests: Historical v0.8 Phase 8d/8e SYNC-03 resume sidecars + QA-03 conformance tests: covered by JVM `ResumeSidecarTest` 11, `CrossRunResumeTest` 51, `SyncCollectionConformanceTest` 9, `DavLockConformanceTest` 5, `WebDavClientConformanceTest` 13 and support `EngineTestSupport.kt`; main combined live-rclone verification on `6028808` passed (`/tmp/opencode/v08-phase2b-live.log`, `EXIT:0`): 1584 total = 1583 passed + 1 rclone skip, 0 failures/errors, 79 suites; worktrees SYNC-03 final `3f6843a` 1557/76 (1552+5), QA-03 `bd23f94` 1552/78 (1547+5). Not covered on this host: Android/device instrumentation for `AndroidResumeKeyProvider` (Keystore/SharedPreferences wiring; pure JVM helpers + engine fail-closed tested), cross-process key-provider lock/cache invalidation after runtime wipe/corruption until process restart, zero-byte `wa` mtime edge, best-effort tamper-evidence against a local attacker with app-private + Keystore/process access, non-atomic sidecar rewrite torn window, ConfigArchive/backup sidecar/key support (not implemented), unencrypted partial plaintext persistence up to 7 days; QA-03 partial PUT/chunk container (not implemented/covered), REPORT transport/token store/paging/engine fallback (not implemented; raw OkHttp + direct parser tests only), L1 lock wiring (no WebDavClient LOCK/UNLOCK workflow), exhaustive caps/fuzz/engine flows remain in existing suites; strict fail-closed RFC literal example decisions (literal RFC 6578 §3.8/§3.9 `MISSING_RESOURCETYPE`, RFC 4918 §10.4.9 weak ETag with spaces rejected by RFC 9110 `etagc`, §9.8.8/§9.9.6 empty `lock-token-submitted` rejected per §16 `(href+)`, sync-token `#`, rclone numeric tokens, `Second-0`). Reviews `REVIEW.md` §§36–37.
- Historical v0.8 Phase 8c DAV-02 S1, DAV-07 L1 and XFER-09/ARCH-08: covered by JVM
  `SyncCollectionTest` 48, `DavLockTest` 19, `TransferDiagnosticsTest` 8,
  `SyncMetricsTest` 30, `StoreObservabilityTest` 3 and changed
  `ConfigArchiveTest` 46, `DavConditionalTest` 6, `DebugBundleExportTest` 11,
  `DiagnosticsBundleTest` 25, `LogRedactionTest` 60, `SecurityUiTest` 14,
  `WebDavTransportAndStatusTest` 25, `WebDavUrlAndCodecTest` 34; main combined
  live-rclone verification on `122dec4` passed
  (`/tmp/opencode/v08-phase2-live.log`, `EXIT:0`): 1525 total = 1524 passed +
  1 rclone skip, 0 failures/errors, 75 suites; worktrees DAV-02 S1 fix
  `0d83a02` 1450/71 (1445+5), DAV-07 L1 fix `9a3d701` 1422/71 (1417+5),
  metrics fix `43b59f2` 1457/73 (1452+5). Not covered on this host: positive
  live DAV-02 REPORT/live DAV-07 LOCK server (rclone lacks REPORT → 405 and has
  non-compliant bare numeric lock tokens/404 lockdiscovery/201 existing LOCK;
  strict rejection is documented; MockWebServer/fakes remain primary
  conformance harness); no `WebDavClient`/`RemoteApi` REPORT transport or lock
  methods (not implemented S4/L3); no token/snapshot store/merge/reconciliation
  or engine opt-in/fallback/safety wiring (S2/S3/S5); no L2 capability/state
  persistence or engine lock coordination; no real Compose Home/Logs
  observability card rendering/large-font/scroll behavior; no on-device
  DataStore concurrency/crash/process-death verification beyond
  `StoreObservabilityTest`; no real server error-body classification matrix
  beyond MockWebServer/unit tests; no archive retention/import of observability;
  no Compose/device instrumentation tests. Owner decisions pending on DAV-02
  opt-in/fallback/removal confirmation/staleness/token persistence and DAV-07
  go-no-go/noncompliant policy/UI visibility/templates (research
  `/tmp/opencode/dav02-dav07-research.md`). Reviews `REVIEW.md` §§33–35.
- Historical v0.8 Phase 8b XFER-04 bandwidth limits: covered by JVM
  `BandwidthTest` 33,
  `BandwidthUiTest` 5 and changed `ConfigArchiveTest` 44, `RulesAndWorkerTest`
  46, `WebDavClientTest` 86, `WebDavUrlAndCodecTest` 32; main combined
  live-rclone verification on `8ab3752` passed (`/tmp/opencode/v08-bandwidth-live.log`,
  `EXIT:0`): 1402 total = 1401 passed + 1 rclone skip, 70 suites; worktree
  `/tmp/opencode/wt/v08-bandwidth-fix` 1402 total = 1397 passed + 5 skipped,
  70 suites. Not covered on this host: real Compose Settings/FolderForm card
  rendering/validation/focus/large-font UI, on-device network-metered
  detection/`ConnectivityManager` callbacks, real network pacing/throughput
  accuracy/long sleeps, production WorkManager/coroutine cancel flow on
  device, cross-rule concurrency (not implemented: rules sequential), mid-run
  Wi-Fi→mobile handoff profile change (sampled once by design), separate
  bandwidth schedule/window (not implemented). Delta P2 doc note
  `sync/Bandwidth.kt:45` KDoc “test-only” vs production download hard-cancel
  `WebDavClient.kt:227`; `REVIEW.md` §32.
- v0.7 Phase 8 polish certificate expiry warnings + report copy/share:
  covered by JVM `CertExpiryUiTest` 6 and `ServerSettingsUiHelpersTest` 13
  (pure-helper labels/no-leak/action visibility); worktree polish XML 1279
  total = 1274 passed + 5 skipped, 64 suites; main combined live-rclone
  verification on `b6c80b1` passed (`/tmp/opencode/v07-phase8-live.log`, `EXIT:0`): 1279 total = 1278
  passed + 1 rclone skip, 0 failures/errors, 64 suites. Not covered on this host: real Compose
  rendering/layout of warning cards and report dialog, clipboard service,
  `ACTION_SEND` chooser launch + `FLAG_ACTIVITY_NEW_TASK` Activity-context
  branch, share-failure clipboard fallback/liveRegion feedback/error color,
  EXPIRING_SOON red styling, stale CA warning brief linger, direct huge-input
  `CertExpiryUi` cap ordering, custom CA/client cert warning integration with
  real Keystore/PKCS#12 decrypt on device, pinned fingerprint expiry
  (UNKNOWN by design), no push/automated rotation. P2 notes `REVIEW.md` §29.
- Historical v0.7 Phase 7 MediaStore + release checklist: covered by JVM
  `MediaStoreLayoutTest` 14 and fake-FS `EngineSafetyTest` (33 total) plus
  `scripts/release-check-test.sh` 172 stub assertions at Phase 7 (220 after
  hotfix `81ccd57`); worktree fix2 XML 1272
  total = 1267 passed + 5 skipped, 63 suites; main combined live-rclone
  verification on `81f8535` passed (`/tmp/opencode/v07-phase7-live2.log`, `EXIT:0`):
  1272 total = 1271 passed + 1 rclone skip, 0 failures/errors, 63 suites. Not
  covered on this host: real device MediaStore queries/collections/`IS_PENDING`
  pending-row cleanup/permissions/Android 13 runtime dialogs/API 34 partial
  selection behavior/`RecoverableSecurityException` ownership failures/
  `MediaStore.delete` provider behavior/rejected API<29 writes; real Compose
  source selector/cards/inspector labels/warnings; cross-rule SAF↔MediaStore
  overlap detection (not implemented; MediaStore expiry skipped with any
  other enabled rule); legacy `DATA` provider behavior; instrumentation
  coverage gap for MediaStore (androidTest compiled only). Release-check
  self-tests use stub binaries (no real GitHub Actions/Gradle/apksigner);
  checksum filename alias `app-release.apk`; rollback limited to five env
  vars + PATH; readiness diagnostics omit rclone log; parser no nested block
  comments/triple quotes; ambient toolchain requires `JAVA_HOME`/java +
  `ANDROID_HOME` build-tools `aapt2` (any set `WEBDAV_AAPT2_OVERRIDE` valid);
  workflow skips live/APK signing. P2 notes `REVIEW.md` §§27–28.
- Historical v0.7 Phase 1 capability probe/TLS/proxy/transport: covered by JVM +
  MockWebServer + local TLS test-server tests (`ServerCapabilitiesTest` 10,
  `WebDavTransportAndStatusTest` 11, `TlsProxyTest` 15, `Phase1bFixesTest` 17,
  `ServerSettingsUiHelpersTest` 9; test-only TLS fixtures under
  `app/src/test/resources/tls/`, valid to 2036, not packaged). Not covered on
  this host: real-device certificate/Keystore import and PKCS#12 re-import
  after restore; UX-06 report rendering/copy/share (Phase 8 wires copy/share
  UI and adds expiry warnings; no Compose/device tests); live proxy/SOCKS/mTLS servers; capability probe against diverse
  real servers (rclone live suite passed on main 630 passed + 1 skipped, 34
  suites, but no multi-server live matrix); deep
  csync/checksum/partial-PUT (not implemented); cert expiry warnings were
  added in Phase 8 UI for custom CA/client cert (pinned UNKNOWN; manual
  rotation, no automated rotation); hostname verification policy override
  (always on); TLS version hints (not implemented); keep-alive tuning (not
  implemented); `Expect` against servers that silently ignore it (can wait up
  to read timeout); HTTP-date Retry-After long sleeps (capped 2 s);
  `If`/lock tokens, COPY 207, `If-Unmodified-Since`, global 429 backoff (not
  implemented then; Phase 5 at `436c9e4` adds these as exposed hooks/helpers,
  still not engine-wired; share/copy pure helpers added but report dialog not
  wired then; Phase 8 wires the dialog Copy/Share buttons).
- v0.7 Phase 2 filters/templates/health: covered by JVM tests (`FileFilterTest`
  19, `FilterFormUiTest` 18, `RuleTemplatesUiTest` 8; expanded `PlannerTest`
  30, `RuleConditionsTest` 7, `RuleOverlapTest` 7, `RulesAndWorkerTest` 12,
  `SyncEngineTest` 68, `SyncPresentationTest` 16, `WebDavUrlAndCodecTest` 17).
  Not covered on this host: Compose/instrumented UI rendering/clicks for
  advanced filter editor/tester, template picker/dialogs, health cards/Home/
  inspector and help snippets (pure-helper UI tests only; `androidTest` compile
  only); Android `Store` persistence of `WorkerDeferrals` notices not directly
  JVM-tested; tester models single-side local metadata rather than two-sided
  symmetric unencrypted remote behavior; ReDoS protection is deterministic
  char-access budget not a hard timeout (no absolute ReDoS guarantee);
  directory pruning not implemented; custom saved templates not persisted;
  date inputs are text not pickers; overlap checks conservative; focused
  final delta verification of `64d5a2e` complete: no P0/P1 (P2 notes: DEFERRED
  log volume on persistent deferrals — up to `MAX_DEFERRALS` retries per
  period, 30-min backoff, deliberate trade-off, could rotate 200-entry log
  cap; pre-existing manual/global scheduling edge now reflected in UI
  wording, KDoc at `SyncPresentation.kt:304-305` slightly broader than global
  branch — known note; no other issues); live-rclone verification on main
  (`64d5a2e`) passed 709 total = 708 passed + 1 rclone skip, 0 failures, 37
  suites.
- v0.7 Phase 6 automation runtime wiring: covered by JVM/helper tests
  (`AutomationRuntimeTest` 25; expanded `ConfigArchiveUiTest` 22,
  `RulesAndWorkerTest` 44; main live 1234 total = 1233 passed + 1 rclone
  skip, 62 suites; fix2 worktree 1229 passed + 5 skipped, 62 suites). Not
  covered on this host: real Android BroadcastReceiver/goAsync PendingResult
  lifecycle and receiver-level result crash regression (pure finisher helper
  only); WorkManager enqueue/5s await/unique UUID names/KEEP/backoff/busy
  retry on device; actual manifest permission enforcement and API<34/34+
  sentFromUid resolution; Activity deep-link delivery/lifecycle/rotation/
  saved-state/restored-intent behavior and dirty-form discard dialog; plugin
  editor Compose UI, Keyguard device-credential prompt/gate rotation/process
  death, Locale/Tasker host interop and REQUEST_QUERY round-trip; plugin
  approval SharedPreferences persistence across real processes; Settings
  Automation card UI; audit persistence through real DataStore/Logs UI;
  background OPEN_RULE launch restrictions; no Android/Compose/WorkManager
  instrumentation tests (androidTest compile only); P2 notes `REVIEW.md`
  §26.
- v0.7 Phase 5 safety brakes/root protection/DAV conditionals-deep probe:
  covered by JVM tests (`SafetyTest` 19, `EngineSafetyTest` 20,
  `SafetyUiTest` 9, `DavConditionalTest` 5, `RetryBackoffTest` 7; expanded
  `WebDavTransportAndStatusTest` 22, `ServerCapabilitiesTest` 16,
  `ServerSettingsUiHelpersTest` 12, `PropfindParserTest` 19,
  `WebDavUrlAndCodecTest` 23, `RulesAndWorkerTest` 44; main live 1208 total =
  1207 passed + 1 rclone skip, 61 suites). Not covered on this host:
  Compose/instrumented rendering/clicks for safety block/confirm dialogs and
  scope help note; on-device safety-blocked notification/Explainable UI;
  process-local approval replay semantics across processes; opaque OEM SAF
  provider hierarchy verification; engine temp cleanup/temp deferral on real
  SAF; DAV conditionals/COPY/If-Unmodified-Since are exposed hooks not
  engine-wired and not exercised against a live server; global 429 cooldown
  persistence/reset API absent and cancellation of real OkHttp calls/task
  interruption tested via pure helpers; share/copy builders were not wired
  into report dialog at Phase 5 (Phase 8 wires Copy/Share buttons; no Compose
  copy/share test); supplementary Unicode Cf tag
  controls not stripped; empty entity-tag strictness intentional; P2 notes
  `REVIEW.md` §§24–25.
- Historical v0.7 Phase 4b UI/backup/automation contract: covered by JVM tests
  (`TransferUiTest` 14, `ConfigArchiveUiTest` 21, `AutomationContractTest`
  18, `AutomationLinksAndPluginTest` 14; expanded `ConfigArchiveTest` 41,
  `RulesAndWorkerTest` 42; live main 1124 total = 1123 passed + 1 rclone skip,
  56 suites). Not covered on this host: Compose/instrumented UI rendering/
  clicks for Home active-transfer card, Settings config backup card/dialogs,
  privacy toggle, pause/resume/cancel buttons, SAF create/open document
  pickers/writes, Activity rotation/lock-gate state survival, PBKDF2/Keystore
  re-encryption on device, real process-death/paused-card/notification
  behavior, active-sync guard across processes (process-local), Android
  receiver/worker/WorkManager integration beyond pure helpers; automation
  contract has no runtime receiver/plugin activity/intent filters/deep-link UI
  handler/audit persistence/Manifest permission; pure-JVM/helper tests only;
  P2 notes `REVIEW.md` §§22–23.
- v0.7 Phase 4 backends (historical at `5b1729a`): covered by JVM tests (`ConfigArchiveTest` 40,
  `TransferProgressTest` 15, `TransferControlTest` 8; expanded
  `RulesAndWorkerTest` 40, `SyncEngineTest` 87, `TrashTest` 40,
  `WebDavClientTest` 72, `WebDavUrlAndCodecTest` 22). Not covered on this
  host: Compose/instrumented UI (none added for Phase 4); Android
  notifications/NotificationHelper/channel/PendingIntent/receiver
  broadcasting and WorkManager retry enqueue/cancel behavior are pure-tested
  only (compile/inspection only); real device pause/resume/cancel and
  process-death recovery (pause state is process-local; no recovery
  implemented); in-app transfer dashboard/queue UI and notification privacy
  UI toggle (not implemented); config export/import UI/SAF/KDF progress/
  Keystore re-encryption/schema migration (not implemented); per-rule result
  grouping (app-level aggregate; helpers unused); config archive strict
  validation of legacy/corrupt settings/String zeroization limitation; P2
  notes `REVIEW.md` §§20–21; config archive delta verification complete no
  P0/P1; final P1 cancel-running-retry fixed `5b1729a` and its focused delta verified no P0/P1/P2; worktree XML **1054 total = 1049
  passed + 5 live skipped, 52 suites**; main live-rclone verification on `5b1729a` passed (`/tmp/opencode/v07-phase4-live2.log`, `EXIT:0`): 1054 total = 1053 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 52 suites; lint debug+release clean (6 pre-existing hints); debug +
  androidTest APKs built.
- v0.7 Phase 3c security UI/integration: covered by JVM tests
  (`AppLockPolicyTest` 15, `AppLockUiTest` 16, `SecurityUiTest` 13,
  `DebugBundleExportTest` 10, `LogRedactionTest` 58, `DiagnosticsBundleTest`
  22, `SyncPresentationTest` 29, `WebDavUrlAndCodecTest` 21). Not covered on
  this host: real Compose/root gate rendering/clicks or Keyguard device-credit
  prompt/system credential flows; Intent/Keyguard/screen-off broadcast/SAF
  wiring and Activity-lifecycle behavior (compile/inspection only); on-device
  rotation/lock-gate disposal/SAF document picker/write cancellation;
  `SyncViewModel.consumeMessage` direct unit test (UI wiring + pure clear
  helper tested); real Android notifications content (counts-only/no log text
  by code); process-death durability for pending debug export (in-memory
  128 KiB only); generic PATHS heuristic cost/over-redaction edge cases;
  Compose/instrumented UI tests for Settings sections, redacted Logs/Home/
  Folders/inspector/conflict review/completion snackbar; no debug bundle
  import/archive/retention UI, no notification content-hiding/sync metrics.
  **Final closure verification of `d629a1c` complete: no P0/P1** (P2 notes:
  `SyncViewModel.consumeMessage` has no direct unit test though UI
  wiring/clear helper tested; generic path heuristic bounded/conservative
  over-redaction limits; prepared over-bound conflict chunks cost scales; no
  Compose/instrumented tests); worktree XML **947 total = 942 passed + 5 live
  skipped, 49 suites**; main live-rclone verification passed
  (`/tmp/opencode/v07-security-ui-live.log`, `EXIT:0`): **947 total = 946 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 49 suites**; lint clean (6 pre-existing hints);
  debug + androidTest APKs built.
- Historical v0.7 Phase 3 schedules/conditions/reliability/security/UI:
  covered by JVM tests (`CronExpressionTest` 8, `ScheduleEvaluatorTest` 26,
  `ExpandedConditionsTest` 9, `LogRedactionTest` 48, `DiagnosticsBundleTest`
  20, `AppLockPolicyTest` 15, `ScheduleFormUiTest` 20, `ConditionFormUiTest`
  5, `DiagnosticsUiTest` 6; expanded `RulesAndWorkerTest` 24,
  `SyncEngineTest` 69, `WebDavUrlAndCodecTest` 19,
  `SyncPresentationTest` 27, `RuleConditionsTest` 7). Not covered on this
  host: Compose/instrumented UI rendering/clicks for schedule editor, cron
  preview/validation debounce, condition controls, schedule-only why-didn't-
  run/battery card; security helpers now wired in Phase 3c above; on-device
  Ethernet/USB/VPN/metered/speed/power-save/thermal/SSID readings, battery
  optimization exemption intent, boot/package/time/timezone broadcasts,
  WorkManager catch-up/Doze behavior and exact-alarm absence; final delta
  verification of UI fix2/merge `4f91d4c` complete: no P0/P1 (P2 notes:
  CronExpression LRU eviction/concurrency not unit-tested (cache hit/trim
  tested); off-main UI coroutine cancellation not exercised by Compose/UI
  tests (safe by inspection); save status checks pending-cron before non-cron
  errors (field-level non-cron errors still immediate); live-rclone
  verification on main passed 892 total = 891 passed + 1 rclone skip, 0
  failures, 46 suites.
- Instrumented `androidTest` suite (`KeystoreCryptoInstrumentedTest`,
  `StoreInstrumentedTest`, `MainActivitySmokeTest`): **compiled only** on
  this host and CI; not executed (no device/emulator/KVM). Run on a device
  or KVM emulator with `./gradlew :app:connectedDebugAndroidTest`. Tests are
  now safe on populated devices (Keystore tests never delete a pre-existing
  production alias; Store tests skip when app data exists and restore safely).
- SAF picker grant across reboot, permission revocation, SD-card providers,
  `DocumentFile.createFile` auto-rename behaviour on a specific OEM provider,
  and append behaviour (`openOutput` mode) behind Range resume on real SAF
  providers.
- `SafLocalFs` real implementation (pure engine logic is tested via the
  fake; SAF glue is review-verified).
- WorkManager foreground execution, battery/charging intent, Doze and
  `POST_NOTIFICATIONS` flow on Android 13–16.
- `KeystoreCrypto` round-trip on device (requires AndroidKeyStore).
- UI smoke at 360 dp / 600 dp / 840 dp, 200% font and dark mode (no
  emulator/KVM on the build host).
- Manual "Sync now" job lifecycle across process death on device.
- New v0.3.0–v0.5.0 UI paths (wizard steps, per-folder conditions form,
  conflict review dialog, theme setting, trash retention, padded-sizes and
  folder-name switches), the new weak/missing ETag compatibility switch/chip/
  inspector (Batch B), Digest auth and certificate pinning against a live
  TLS server, and per-folder condition enforcement in SyncWorker are
  review/JVM-unit-verified only on this host (no device/emulator).
- UI-only glue paths are review-verified, not unit-tested (no Robolectric/
  Compose test dependency): snackbar event pipeline, passphrase-change
  confirmation and record clearing, settings apply/discard dialogs, SAF
  pending-grant release, `SyncWorker` `ForegroundInfo` type/order, and the
  `SyncViewModel` completion message during rotation.
- Cross-run download resume is implemented only for strong quoted ETags +
  known listing size ≥ 0 (Batch A `454036b`); weak/missing ETag or unknown size
  remains within-run only, and there is still no upload resume and no generic
  WebDAV chunking (uploads remain plain PUTs). Cross-run pairs live in the
  target folder as visible hidden local metadata (`.wds-part-<key>` +
  `.wds-resume-<key>`; strict v1 sidecar with size/base64url ETag/enc flag, no
  plaintext names/content) and unencrypted partial plaintext may persist
  locally up to 7 days after cancellation/network failure; expired/orphan
  files are swept locally. Merged-tree live-rclone verification at `c0eba36`
  passed (557 total = 556 passed + 1 skipped, 29 suites), but no real-SAF/OEM
  provider test exercises cross-run resume or sidecar cleanup on this host.
- Replace-existing downloads support a copy-promote fallback when the SAF
  provider cannot rename (Batch A `454036b`): backup via move-to-trash with
  hash-verified copy fallback (source size must be known; unknown size still
  fails closed), promote by rename or verified copy with name/size/hash
  checks, restore backup on failure (NonCancellable on cancellation) or leave
  it in local trash with its name in the message. Residual limitation: killing
  the process mid-copy is non-atomic and can leave a partial target plus the
  backup in trash; the next sync handles it or the user recovers manually.
  No real-SAF/OEM-provider run of copy-promote/restore or crash-recovery is
  covered on this host.
- Post-upload `stat` unavailable leaves the remote ETag/mtime baseline
  unknown until the next listing merge; same-size remote edits before then
  may not be detected.
- Coarse/same-size/same-mtime local edits with equal known size+mtime can
  still look unchanged to the planner when remote is unchanged and **Verify
  file contents** is off; destructive paths (replace download, delete-local,
  expiry, keep-both restore) are hash-guarded, and the local edit is not
  proactively uploaded until metadata or remote changes or a transfer occurs.
  With **Verify file contents** + **Propagate edits**, extension-visible local
  files are hashed each sync (battery/IO cost) and hash mismatches become
  local-side changes; verifyContents requires Propagate edits, hashes only
  extension-visible local files, does not affect expiry/delete/keep-both guards
  (always hash-guarded), and legacy null/unreadable hashes fall back to
  metadata. Legacy migration still launders a pre-existing same-size+mtime
  content edit on first run (verifyContents does not fix that).
- Newly seen matching files on both sides get a `BASELINE` record with a
  one-time SHA-256 even when verifyContents is off (unreadable files are
  skipped); `syncedAt = now` starts/resets the delete-after-sync expiry timer
  for previously unrecorded matching files. One-time hashing cost applies per
  baseline record. Accepted baseline semantics: a baseline snapshots
  local/remote metadata plus the local hash without proving remote bytes equal
  local bytes — a same-size create-both or post-ambiguous-recovery pair with
  differing bytes can be recorded as synced (a later local deletion with
  deletion propagation could then move the remote copy to trash). Legacy
  migration hashes only when recorded size+mtime strictly match; legacy
  null-hash records keep metadata fallback until migrated/transferred.
- Download temp/plaintext hash failure aborts fail-closed before
  backup/promote (temp cleaned, old local/baseline kept, no record).
  Ambiguous PUT recovery requires the captured uploaded-byte digest; missing
  digest fails closed (`cannot confirm uploaded content hash after recovery`)
  and the next run creates a `BASELINE` record; there is no post-PUT live
  re-read. Residual caveat: spooled digests are computed before the PUT, so
  recovery can still accept a pre-existing same-size object if the request was
  never sent (digest present).
- Remote `.wds-trash/` basenames are hidden for any encrypted rule (token
  when file-name hiding is on, `<stamp>-<randomHex(8)>` for content-only or
  folder-name-only encryption); plaintext rules keep `<stamp>-<basename>`.
  Local `.wds-trash-<UTC>-<name>` siblings remain plaintext on the device.
- Weak/missing ETag remote-only auto-download uses a fresh GET without
  `If-Match`/`If-Range`; mid-download remote changes rely on response
  ETag/size validation and local snapshot protection, not `If-Match`.
  Replacement downloads against weak server ETags require a compatible GET
  response ETag in default mode (servers listing a weak ETag but
  omitting/altering it fail safely); opt-in `allowWeakServerEtags` passes
  `expectedEtag = null` for weak/missing/malformed/unusable listing ETags
  with a compatibility note while keeping the local snapshot/hash guard,
  verified temp, and local trash backup active. Strong listing ETags always
  keep `If-Match`/`If-Range` and strict validation; cross-run resume remains
  strong-ETag only even in compat mode. Compat residual risks: stat
  exceptions/timeouts or missing metadata proceed only when opted in; trash
  retention window limits recovery of replaced/deleted copies; malformed
  listing ETag treated as no ETag only in compat mode; old copies still go to
  trash.
- Pre-mutation Depth-0 stat re-probe has a residual non-atomic race between
  stat and MOVE/PUT (trash preserves old copy); definite size/mtime mismatches
  are evaluated first and always abort (weak/matching/malformed/missing ETags
  never mask a definite change, default or compat mode); blank-ETag stat
  fallback is size-only when listing mtime is unknown; empty quoted ETags are
  rejected strictly; default mode fails weak/no-ETag remote
  mutation/resolution paths safely with a reason + capability hint, and
  compat mode proceeds only on explicit opt-in through the existing
  trash-backed paths with a logged compatibility note. `resolveConflicts`
  surfaces listing diagnostic and compat notes in failure IOException and logs
  success compat notes as a success log entry.
- Delete-after-sync expiry hash keep-skip may repeat on later runs until
  resolved.
- A narrow backup→promote TOCTOU window remains possible after the pre-backup
  local snapshot check.
- No automatic newer-wins conflict policy (explicit resolution/keep-both
  only).
- Real-server verification of Range/`If-Range`/`If-Match`, Depth-0 `stat`,
  and WebDAV `MOVE` behaviour is covered by MockWebServer + engine fakes,
  not `LiveWebDavTest` (rclone does not exercise all Range/ETag edge cases).
- WDS4 padded and folder-token formats are covered by unit/engine tests;
  no live-server round-trip or cross-version migration test on a real server.
- Dependency verification metadata is committed and covers unit, debug,
  release and androidTest configurations; fresh-cache CI runs are the
  practical validation. Released v0.5.0 (`4649bfe`, tag `v0.5.0`) is
  historical; v0.5.1 was **released 2026-12-28 at `727cb39`** (tag `v0.5.1`;
  PR #1 setup-gradle SHA bump merged as `f3502ad` with CI green; PR #3 Gradle
  wrapper + 10 deps deferred). Released v0.5.1 has 468 tests = 463 non-live +
  5 live; historical merged-tree live-rclone verification at `af0315e` was
  **BUILD SUCCESSFUL — 468 total = 467 passed + 1 skipped, 0 failures** (4/5
  `LiveWebDavTest` pass; 1 rclone precondition skip), `lintDebug` +
  `lintRelease` clean; without live env 463 passed + 5 skipped.
- Current release: **v0.7.0 released 2026-12-31 at `fb1a215`** (tag
  `v0.7.0`; release workflow `52925532793` success; published APK + checksums
  verified); Phase 8 code at **`b6c80b1`** (feature `20d9ed6`, merge
  `b6c80b1` on Phase 7 docs `255d73f`); version **`0.7.0`/10**. Current
  mainline HEAD **`81ccd57`** (post-release QA-07 V3 parser hotfix; CI green
  `52927249026`; docs follow-up pending commit). Main CI on release commit
  `fb1a215` green (`52923520195`).
  **Worktree polish
  `/tmp/opencode/wt/v07-polish` XML: 1279 total = 1274 passed + 5
  `LiveWebDavTest` skipped, 0 failures/errors, 64 suites**; **main combined
  live-rclone verification on `b6c80b1` passed (`/tmp/opencode/v07-phase8-live.log`, `EXIT:0`)**: 1279
  total = 1278 passed + 1 rclone skip, 0 failures/errors, 64 suites; +7 tests/+1 suite vs Phase 7 1272/63 (new
  `CertExpiryUiTest` 6, `ServerSettingsUiHelpersTest` 12→13); lint
  debug+release clean (6 pre-existing hints); debug+androidTest APKs built.
  Reviews: Phase 8 2 specialist reviews no P0/P1 (P2 notes EXPIRING_SOON red
  styling, stale CA warning brief linger, direct huge-input cap ordering,
  share-failure clipboard fallback error color, no Compose instrumentation
  tests, pinned fingerprint UNKNOWN; `REVIEW.md` §29). Historical Phase 7
  (`81f8535`, docs `e83ac33`): 1272/63 (worktree 1267+5; main live 1271+1;
  QA + Media review deltas no P0/P1; `REVIEW.md` §§27–28); historical Phase 6
  (`2aaee30`, docs `e83ac33`): 1234/62 (worktree 1229+5); historical Phase 5
  (`436c9e4`, docs `92c9d3a`): 1208/61 (worktrees safety 1174/59, DAV
  1158/58; deltas no P0/P1); historical Phase 4b (`198d28e`, docs `ffc8d1e`):
  1124/56 (worktrees UI 1092/54, automation 1086/54; P0/P1 fixed
  `82b4aaa`/`cf9f062`, deltas no P0/P1); historical Phase 4 backends
  (`5b1729a`, docs `ffc8d1e`): 1054/52; historical Phase 3c (`d629a1c`, docs
  `f74e841`): 947/49; historical Phase 3 (`4f91d4c`, docs `e23e95e`):
  892/46; historical Phase 2 (`64d5a2e`): 709/37; historical Phase 1
  (`95416d5`): 631/34; historical released **`v0.6.0`** at `f4ce09a` (tag
  `v0.6.0`; release-prep docs `15ae7f8`): 557 tests across 29 suites, live
  rclone passed 556 passed + 1 skipped, without live env 552 passed + 5
  skipped; prior v0.5.1 released 2026-12-28 at `727cb39`; PR #1 merged
  `f3502ad`, PR #3 deferred.
- Historical v0.7 Phase 8 limitations: certificate expiry warnings are
  informational UI only for custom CA/client cert chains (pinned SHA-256
  fingerprint only → UNKNOWN no warning; rotation remains manual
  import/replace/remove, no push/automated rotation); EXPIRING_SOON uses error
  red styling; stale CA warning can linger briefly when same profile CA
  changes (cards reparse in LazyColumn on dispose/re-enter, no session cache);
  direct huge `CertExpiryUi` input size cap after trim/isBlank (App paths
  bounded); report share failure clipboard fallback marked error color; no
  Compose/device instrumentation tests for warnings, clipboard, share chooser,
  Activity-context NEW_TASK branch or liveRegion feedback; P2 notes
  `REVIEW.md` §29.
- Historical v0.7 Phase 7 limitations: MediaStore no device/instrumented
  tests (JVM layout/permission/fake-FS only; instrumented APK compiled),
  Android 14 partial access unsupported for sync (fail-closed),
  RecoverableSecurityException consent flow absent (fails safely), API<29
  writes/downloads unsupported, allowed top-level dirs limited, 50k
  per-collection cap, cross-rule SAF↔MediaStore overlap not detected
  (MediaStore expiry skipped while any other enabled rule exists), skipped
  duplicate unrecorded rehash-later caveat, legacy DATA deprecated;
  release-check stub-binary self-tests, checksum filename alias
  app-release.apk, rollback only five env vars+PATH, readiness diagnostics no
  rclone log, parser no nested block comments/triple quotes, ambient
  strictness, workflow skips live/APK signing.
- Historical v0.7 Phase 6 limitations: automation pre-Android14 sender package
  unresolved (manifest signature permission is the control; audit shows
  `permission-verified`/`unknown`); plugin opt-in default-off but any
  installed app can replay an approved configured bundle incl confirmed
  bypass while enabled; approval clear on disable/import best-effort outside
  atomic import transaction; import warning direct/merge nuance/core
  ConfigArchive unsanitized outside UI wrapper; process-local 60s denial
  audit cooldown; deep-link pending confirmation saved-state only (process
  death/task clear loses it); no app-level automation queue cap/UUID names;
  OPEN_RULE launch restrictions; audit entries unattributed `ruleId=null`;
  no Android/Compose/WorkManager instrumentation tests.
- Historical v0.7 Phase 2 limitations: filters match file paths only (no
  directory pruning), overlap checks stay conservative, deterministic
  char-access ReDoS budget not hard timeout/no absolute ReDoS guarantee,
  tester models single-side local metadata, date fields are validated text
  not pickers, custom saved templates not persisted, templates leave
  encryption/schedule/notifications/paths/server untouched, rule-health
  next-run wording is heuristic/approximate (WorkManager/Doze delays) with no
  storage/quota summary or quick actions, tracked totals approximated for
  legacy/incomplete records, pure-helper UI tests only (no Compose/
  instrumented UI tests), Android `Store` persistence of `WorkerDeferrals`
  notices not directly JVM-tested; `.wdsignore` (RULE-02), rich notifications
  (AUTO-07), date picker, visual schedule picker/cron preview, full overlap/
  diff preview and full guided onboarding/remediation remain unimplemented
  (UX-07/UX-11 Partial); focused final delta verification of `64d5a2e`
  complete: no P0/P1 with P2 notes above; live-rclone verification on main
  (`64d5a2e`) passed 709 total = 708 passed + 1 rclone skip, 0 failures, 37
  suites.
- Historical v0.7 Phase 1 limitations (`95416d5`): capability probe no deep
  csync/checksum/partial-PUT probe, copy/share absent, sync-collection
  advertised-only; custom CA adds to system trust, pinned leaf overrides CA,
  hostname verification always on, TLS version hints absent, PKCS12
  device-bound re-import after restore; per-profile proxy only, SOCKS auth
  stored but unsupported by OkHttp, HTTP Basic proxy auth only; no keep-alive
  tuning, ignored Expect waits up to read timeout, retry sleep capped 2 s;
  no automated cert expiry warning/rotation at Phase 1 (Phase 8 adds UI expiry
  warnings for custom CA/client cert; pinned fingerprint UNKNOWN; manual
  rotation, no push/automated rotation; report Copy/Share wired); remaining DAV-10
  If/lock tokens, COPY 207, If-Unmodified-Since, global 429 backoff; DAV-13
  recommendations only.
- Earlier v0.6.0 P2/limitations remain (unencrypted
  partial plaintext up to 7 days, copy-promote crash window, unknown-size
  backup fails closed, weak-compat residual risks, cross-run resume
  strong-ETag/known-size only, local `.wds-trash-*` plaintext, `8b8c050`
  BASELINE/verifyContents P2s).

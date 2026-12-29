# Detailed plan — WebDAV Sync v1

Refined requirements: `REQUIREMENTS.md`. Toolchain copied from the proven
`/home/naresh/repo/mcq` setup (read-only reference): Gradle wrapper 9.6.1,
AGP 9.4.1, Kotlin 2.2.10, Compose BOM 2026.09.00, compileSdk 37 / targetSdk
36 / minSdk 26, JDK 17, `~/android-sdk`, QEMU AAPT2 override on this ARM64
NixOS host via `apk-build/env.sh` (see `BUILDING.md`).

## Review log (what changed after independent reviews)

> Historical v1 design notes. Where the text below conflicts with the code
> (WDS2 vs WDS3/WDS4 format, regex parser, worker ordering, manual sync,
> trash, Range resume, encrypted folder names), the **v0.5.0 architecture
> and delivery notes**, the later **verify contents / BASELINE / fail-closed
> hashes / trash privacy** section, and the **Batch A/B (resume fallback +
> weak ETag compat)** section at the end are the current source of truth.

Two reviews of the requirements/plan and three reviews of the UI ran before
freezing this design. Decisions adopted:

- **Delete-after-sync tombstones** (blocker): an expired, deleted download
  becomes a tombstone record and is not re-downloaded while the remote size
  is unchanged; tombstones are pruned when the remote file disappears.
  Deletion requires an unchanged **size + mtime** fingerprint; a document
  another enabled rule still needs is never deleted. Edited files are kept
  and their record dropped.
- **Overlap validation** (blocker): enabled rules that can touch the same
  file (same local folder or same account+remote dir with overlapping
  extension filters) are rejected at save time; same folder + disjoint
  types remains allowed. Re-enabling a disabled rule re-runs the check.
- **Missing-files semantics + conflict policy** stated explicitly (no edit
  propagation; same-size edits undetectable; renames/deletes not
  propagated — documented, not accidental).
- **Chunked AEAD (WDS2)** replaces whole-file GCM: Android's Conscrypt may
  buffer whole-file AEAD, and `CipherInputStream` can swallow tag failures
  as EOF. Each 64 KiB chunk has its own tag, verified before plaintext is
  written; terminal chunk detects truncation; trailing bytes rejected.
  Expected on-wire size (`FileCrypto.encryptedSize`) gives encrypted
  conflicts. PBKDF2-HMAC-SHA256 120k iterations per file (salt in header).
- **Foreground worker** (`setForeground`, `dataSync` service type,
  `FOREGROUND_SERVICE_DATA_SYNC` + `POST_NOTIFICATIONS` permissions) so
  long transfers are not cut at WorkManager's ~10 min limit; battery
  deferral retries with 30 min linear backoff, max 2 retries.
- **HTTP client hardening**: pre-emptive Basic auth, redirects disabled
  (OkHttp would turn 301 on PROPFIND/PUT into GET), trailing-slash
  collection URLs, `If-None-Match: *` on PUT, `Accept-Encoding: identity`
  (found via live rclone test: gzip HEAD reported compressed size), HEAD
  size untrusted on encoded responses, PROPFIND errors throw.
- **Transfer verification**: downloads land in `.wds-part-*` siblings,
  size/tag-verified, then renamed (copy fallback); a target appearing
  mid-download aborts without deleting it. Uploads are HEAD-size verified;
  on mismatch the engine does NOT delete the remote file (it could be
  another device's complete copy) — it logs the error instead. A
  changed-during-upload check avoids recording a torn read as synced.
- **Single-flight**: `SyncEngine` mutex + fresh state reload under lock, so
  manual and periodic runs cannot interleave or overwrite each other's
  records.
- **SAF**: persisted grant on picker result, warning if the provider
  refuses persistence, grant released only when no surviving rule uses the
  tree, delete confirmations for servers/rules/log clear, disable-
  encryption confirmation.
- **Encryption scope kept in v1** (owner's wish-list) with confirmation
  and irrecoverable-passphrase warning instead of deferral.
- **UI modernisation** (owner request): adaptive Material 3 shell —
  bottom `NavigationBar` <600 dp, `NavigationRail` 600–839 dp, permanent
  sidebar (`PermanentNavigationDrawer` + account footer) ≥840 dp; teal
  light/dark scheme, edge-to-edge; cards/chips/empty states; FAB + detail
  forms with sticky Save/Cancel bars; test-gated server save; LazyColumn
  lists; logs with All/Errors filter; icons from `material-icons-core`
  only (extended is the 34 MB trap; one custom folder vector).

Second review round after implementation (data-safety reviewer + UI
reviewer), all applied:

- **Shared record list across rules**: one `synced` list is carried through
  the whole run and saved after each rule; per-rule snapshots no longer
  clobber other rules' records/tombstones.
- **Expiry preconditions as a pure function** (`SyncConstraints.expiryDecision`):
  delete only if the run was clean for that file, the remote listing still
  shows the recorded size, no other enabled rule needs the doc, and the
  local size+mtime fingerprint is strictly unchanged (unknown `-1`/missing
  mtime → keep). Failed uploads/conflicts/outputs are protected paths.
- **Rule identity**: editing folder/account/remote/filters/recursive/
  encryption clears that rule's records and releases an unused old folder
  grant; deleting a rule removes its records; records outside the current
  tree/filters are pruned defensively; overlap is re-checked against fresh
  state inside the save IO.
- **Encrypted tombstones** compare remote size like plain ones (changed
  remote re-downloads); `..` traversal segments are dropped.
- **Upload verification** uses structured HEAD outcomes: `Failed` aborts
  the upload record, `Unsupported`/`Encoded` are tolerated, `Size`
  mismatches error without deleting the remote object. Unknown local size
  (`-1`) spools to a temp file for a known Content-Length.
- **PROPFIND** requires HTTP 207 + `<multistatus`; absolute-URL hrefs are
  reduced to their path (raw URI first, then percent-decode); empty
  `<getcontentlength>` is unknown (-1), never 0; self-entry skip is an
  exact path comparison (a child named like the collection is kept);
  hidden files are skipped on both sides.
- **Download fallback**: partial target deleted on copy failure; response
  body always closed; moved-URI derived from the tree if re-list misses it.
- **MKCOL tolerance** (found on the owner's live server, "MKCOL 403"):
  403/409/301/400/404 → PROPFIND existence probe → retry without trailing
  slash → probe again → only then error.
- **UI review fixes**: server test-gate snapshots values before the network
  call and disables fields while busy; logs filter highlight corrected;
  theme `background`/`onBackground`/inverse colours added; re-enabling
  encryption after confirming off requires a new passphrase; non-secret
  form fields + screen/edit state are `rememberSaveable`; root scope for
  saves; ServerCard chips and delete-day presets wrap in `FlowRow`; rail
  and sidebar destinations scroll on short heights; `imePadding()` +
  `adjustResize`; sidebar Logs badge; snackbar status cleared before show;
  FolderForm uses `weight(1f)` scroll + sticky bar; Folders screen
  redirects to Servers when no account exists.

## Architecture (single module `:app`, package `com.webdavsync`)

```
MainActivity ── MaterialTheme (teal light/dark) + enableEdgeToEdge
   └─ ui/App.kt  WebDavSyncApp: adaptive shell + screens
        Home (dashboard, Sync now), Servers (+ServerForm), Folders (+FolderForm),
        Settings, Logs — hoisted state/status/SyncEngine invocation
   ├─ data/Store.kt        DataStore<Preferences> + JSON (kotlinx-serialization):
   │                       profiles, rules, settings, synced-file records, logs (≤200)
   │   data/Models.kt      ServerProfile, FolderRule, AppSettings, enums,
   │                       SyncedFileRecord (size/mtime/remoteSize/tombstone), SyncLogEntry
   ├─ crypto/KeystoreCrypto.kt  Android Keystore AES-GCM for passwords/passphrases
   │   crypto/FileCrypto.kt     pure-JVM WDS3 chunked AES-256-GCM + PBKDF2 (legacy WDS2 decrypt)
   ├─ sync/ExtensionFilter.kt   pure: include/exclude matching
   │   sync/Planner.kt          pure: diff → uploads/downloads/conflicts (+tombstones,
   │                            expected encrypted sizes)
   │   sync/RuleOverlap.kt      pure: save-time overlap validation
   │   sync/PropfindParser.kt   pure linear-tokenizer PROPFIND multistatus parser
   │   sync/WebDavPaths.kt      pure: URL joining/encoding, `.enc` name mapping
   │   sync/SyncConstraints.kt  pure: battery/charging + size+mtime fingerprint + expiry
   │   sync/WebDavClient.kt     OkHttp: PROPFIND(list/test), MKCOL, PUT, HEAD, GET, DELETE
   │   sync/SyncEngine.kt       SAF walk + planner + verified transfers + records + expiry
   ├─ worker/SyncWorker.kt  CoroutineWorker (foreground): battery gate → engine.runAll()
   │   worker/SyncScheduler.kt WorkManager periodic request from AppSettings
   └─ ui/App.kt
```

Persistence without Room (v1): one DataStore, each collection as a JSON
string. Logs capped at 200; synced-file records are one row per tracked
file and are pruned of stale tombstones. Room is the later option if the
record set grows past a few thousand.

## Sync algorithm (per rule)

1. Resolve profile (decrypt password) and SAF tree (`DocumentFile`).
2. `MKCOL` the remote directory only for upload/two-way rules (never for
   download-only — the share may be read-only).
3. List local files (recursive if enabled; hidden files skipped) →
   `relativePath → (size, uri, mtime)`.
4. List remote files (PROPFIND Depth 1 per directory, BFS; failure aborts
   the rule) → `relativePath → size`; for encrypted rules strip `.enc`.
5. `Planner.plan(...)`:
   - UploadOnly: local files absent remotely (filtered).
   - DownloadOnly: remote files absent locally (filtered, tombstones
     suppressed while remote size unchanged).
   - TwoWay: both. Present on both with different size (or guarded
     expected-encrypted-size mismatch) → conflict, logged, never moved.
6. Transfers streaming; encrypted uploads spool to a cache temp file
   (known length). Downloads land in a unique `.wds-part-<8hex>`, are
   size-bounded and verified, then renamed (copy fallback); a target
   appearing mid-download aborts without touching it.
7. Record success in `synced_files` (localUri, ruleId, relativePath,
   localSize, localModified, remoteSize, direction, syncedAt,
   tombstone=false), merged atomically per rule on fresh state.
8. Expiry pass: for records older than N days (N>0) and after a clean run:
   re-check fresh state per file (rule still enabled/unchanged, remote copy
   confirmed, known unchanged size+mtime, recorded URI still the same file,
   no other enabled rule needs the doc); else keep. Deletes mark a
   tombstone. Already-gone docs become tombstones too.
9. Prune tombstones whose remote path is gone and records no longer
   matching the rule; save records; append a log entry with outcome and
   ruleId.

## Scheduling / constraints

- `SyncScheduler.schedule(context, settings)`: unique periodic work
  ("webdav-sync-periodic"), interval 1/4/6/12/24 h (0 = cancel), network
  UNMETERED (Wi-Fi/unmetered) or CONNECTED (any), `requiresCharging` if
  set, `ExistingPeriodicWorkPolicy.UPDATE`, 30 min linear backoff.
- Worker reads the sticky battery intent and pure
  `SyncConstraints.shouldRunNow(...)` BEFORE `setForeground`; if deferred →
  `Result.retry()` (up to two attempts, then failure; next period still
  runs). It then promotes itself with the `dataSync` FGS type (API 29+),
  catching FGS restriction errors, and runs the engine under its mutex.
- "Sync now" (Home hero, top-bar refresh, in-app) enqueues a unique
  one-time foreground WorkManager job with `KEY_MANUAL=true` via
  `SyncViewModel` (bypassing schedule/network/battery gates); busy and the
  completion message survive rotation and process recreation.

## Encryption format (FileCrypto, exact)

Current **WDS3**: `WDS3` magic (4 B) ‖ iterations (uint32 BE) ‖ salt
(16 B) ‖ baseNonce (8 B) ‖ chunks. Chunk i: `uint32BE(cipherLen)` ‖
ciphertext ‖ tag(16 B), nonce = baseNonce ‖ uint32BE(i), AAD = magic ‖
iteration params/header ‖ chunk index/plainLen/isLast. Data chunks 64 KiB,
never empty; terminal chunk plainLen 0, isLast 1. Key =
PBKDF2-HMAC-SHA256(passphrase, salt, 600_000, 256 bit). Remote name =
`<name>.enc`. Legacy **WDS2** (120,000 iterations, 28-byte header,
baseNonce-derived per-chunk nonce) is still decrypted; new files are always
WDS3. `FileCrypto.encryptedSizes(n)` returns both expected on-wire sizes so
existing WDS2 remote files are not flagged as conflicts.

The exact byte layout precedes each chunk; see `FileCrypto.kt` constants and
`FileCryptoTest` for the authoritative format.

## Testing

See `TESTING.md` for the matrix. Released v0.5.1 was verified live at
`af0315e`: 468 total = 467 passed + 1 skipped, 0 failures (live rclone run; 463
non-live + 5 live, the `If-None-Match` precondition test skips on rclone).
v0.5.1 **released 2026-12-28 at `727cb39`** (tag `v0.5.1`; version `0.5.1`/8;
PR #1 merged `f3502ad` CI green; PR #3 deferred). Released v0.5.0 baseline was
419 = 414 non-live + 5 live.

**`feat/verify-contents` merged locally as `8b8c050`** on `f3502ad` (PR #1)
+ `727cb39` (released v0.5.1); documented at `481b425`. On top of `481b425`,
Batch A is merged as `454036b` and Batch B + consolidated fixes as `c0eba36`;
**main/origin HEAD is `15ae7f8`** (`454036b` + `c0eba36` + docs, pushed, CI
green `52446140010`); release-prep docs dirty pending supervisor commit and
tag/release; version is **`0.6.0`/9**; **v0.6.0 release prepared** (tag/release
pending supervisor; prior v0.5.1 released 2026-12-28 at `727cb39`). **Current
tree: 557 tests (552 non-live + 5 live) across 29 suites**; **merged-tree
live-rclone verification passed at `c0eba36`**: **BUILD SUCCESSFUL — 557 total
= 556 passed + 1 skipped, 0 failures, 29 suites** (4/5 `LiveWebDavTest` pass,
1 rclone precondition skip); without live env **552 non-live passed + 5
skipped**, 0 failures/errors;
`lintDebug` + `lintRelease` clean (6 pre-existing hints). **Delta verification
complete: no P0/P1** (only P2 test-coverage notes: no direct cancel inside
`moveLocalToTrash` copy-drain test, `resolveConflicts` success-log listing
diagnostic note not directly tested, pre-existing blank-ETag mtime-unknown
size-only fallback; code correct by inspection); A 3 reviews + B 3 reviews done,
consolidated fixes applied. Deltas: +89 vs v0.5.1 468; +57 vs `481b425` 500:
new `CrossRunResumeTest` 30, `ReplaceFallbackTest` 9, `WeakCompatTest` 17,
`WebDavUrlAndCodecTest` 11→12. Historical merged `8b8c050` live-rclone
verification: **500 total = 499 passed + 1 skipped** (4/5 `LiveWebDavTest`
pass, 1 rclone precondition skip), 0 failures/errors, 26 suites; without live
env 495 passed + 5 skipped; delta verification complete no P0/P1; P2 notes
documented (BASELINE snapshot/diff-bytes semantics + expiry-timer reset,
verifyContents dependency/visible-only/legacy fallback/laundering, local trash
plaintext on device). 29 suites include `CrossRunResumeTest` 30,
`ReplaceFallbackTest` 9, `WeakCompatTest` 17, `VerifyContentsTest` 30,
`HashHardeningTest` 25, `ContentHashTest` 3, 65 MockWebServer
`WebDavClientTest` tests, 56 end-to-end `SyncEngineTest` tests, 38 `TrashTest`,
40 `DownloadResumeTest`, 29 `EncryptedFoldersAndPaddingTest`, 43
`FinalReviewFixesTest`, 23 `PlannerTest`, 12 `WebDavUrlAndCodecTest`, 4
`DownloadCapTest`, and 5 opt-in `LiveWebDavTest` tests against a real rclone
WebDAV server (run in CI). Historical released v0.5.1 suite had 468 tests
(463 non-live + 5 live; +32 vs the 436 docs baseline, +49 vs v0.5.0 419);
hash hardening at `af0315e` had 25 suites with `HashHardeningTest` 25,
`ContentHashTest` 2, `WebDavUrlAndCodecTest` 10.
Gates: `:app:testDebugUnitTest :app:lintDebug :app:lintRelease
:app:assembleDebug :app:assembleDebugAndroidTest` (unsigned release R8
smoke) locally and in CI. On-device
smoke/instrumented tests (SAF grant across reboot, WorkManager/Doze,
Keystore, UI layouts) remain a documented follow-up — the `androidTest`
suite compiles only, no emulator/KVM on this host or CI.

## Build / release

- Local: `. apk-build/env.sh && ./gradlew :app:testDebugUnitTest
  :app:lintDebug :app:assembleDebug $WEBDAV_AAPT2_OVERRIDE --no-daemon`
- CI (`.github/workflows/build-apk.yml`, x86-64, pinned actions + Gradle
  wrapper validation/cache): test + lint + assemble debug + unsigned R8
  release smoke build, uploads debug APK + `SHA256SUMS` + reports; second
  job runs `LiveWebDavTest` against a throwaway rclone WebDAV server.
- Release (`.github/workflows/release.yml`): tag-driven (`vX.Y.Z` must
  match `versionName`), signs with a private keystore from GitHub secrets,
  verifies the certificate is not the debug key, publishes the signed APK
  and `SHA256SUMS` to a GitHub release.
- Fixed debug keystore committed (public `android` credentials), so local
  and CI debug APKs share one signer. Never used for release builds.

## Milestones

1. ✅ Docs, scaffold, build env (adapted from MCQ build scripts).
2. ✅ Independent reviews of requirements/plan; decisions applied.
3. ✅ Pure logic modules + unit tests.
4. ✅ Models + DataStore + KeystoreCrypto.
5. ✅ WebDavClient + SyncEngine (hardened after review).
6. ✅ Worker + scheduler.
7. ✅ Modern Compose UI (adaptive sidebar shell, teal light/dark).
8. ✅ Exhaustive tests (195 in the v0.2.0 suite, incl. live rclone server) + lint + APK.
9. ✅ Git repo on GitHub `npnpatidar/webdav-sync`, push, CI run, APK.
10. ✅ Notification + summary with APK path and SHA-256.
11. ✅ v0.1.0/v0.1.1 releases; consolidated 7-agent review (`REVIEW.md`).
12. ✅ v0.2.0 review fixes (all P0 and most P1 findings), Obiente-inspired UI
    adaptations (health badges, inspector sheet, dashboard, Logs search +
    outcome filters, SyncViewModel/WorkManager manual sync, animations),
    signed release workflow, remote-folder picker, 198 tests.
13. ✅ Second-round independent reviewers on v0.2.0; fix findings; release
    v0.2.0; on-device smoke tests.
14. ✅ v0.3.0: per-folder conditions (schedule/network/charging/notifications), guided add wizard, Folders labels, hidden files, encrypted filenames, Digest auth, pinned certificates, retries/upload recovery, conflict review, theme preference/tokens/reduced motion/previews, version catalog; 215 tests. v0.3.1 explicit conflict resolution.
15. ✅ v0.4.0: opt-in edit and deletion/rename propagation with ETag baselines/conditionals; conditional download replace; keep-both conflict copies.
16. ✅ v0.5.0 (released): trash & retention before destructive deletes, within-run Range-resume downloads, WDS4 padded encryption, `wdsd1-` encrypted folder names, ETag/MOVE hardening, post-upload `stat` baselines, direction-aware one-way deletion propagation, shared stamp-only trash retention, strict If-Match/206/200 validation, instrumented `androidTest` suite compiled in CI, fresh-CI dependency verification metadata; 419 tests (414 non-live + 5 live). Final review round complete with no P0 unfixed; signed release CN verified locally.
17. ✅ Post-v0.5.0 follow-ups on main (`b82a138` + docs `1e4be0a` + `82b255e`; released in v0.5.1 at `727cb39`): remote-edit auto-download/ETag policy, P0 baseline integrity, P1 mid-sync local-edit guard; `82b255e` weak-ETag GET response validation (3 `WebDavClientTest` tests → 439 total = 434 non-live + 5 live).
18. ✅ Hash hardening merged and pushed at `af0315e` on `82b255e` and **released in v0.5.1 on 2026-12-28 at `727cb39`**: `localHash` content baselines (uploads/replace/conflict-copy/downloads; one-time strict-metadata migration; legacy null fallback), replace-download pre-check late conflict, hash-confirmed keep-both restore even with unknown provider metadata, delete-local/expiry hash guards (expiry uses `effectiveBaselineHash = record.localHash ?: migratedLocalHashes[relativePath]` to catch same-run legacy edits while unchanged legacy still expires/deletes), expectedEtag weak-ETag GET response validation, fail-closed Depth-0 stat re-probe for weak/no-ETag replace-upload fallback/delete-remote/KEEP_LOCAL MOVE; 3 initial reviewers + delta verification complete (no P0 open; remaining P1 fixed; P2 documented); 468 tests total (467 passed + 1 skipped with live rclone; 463 passed + 5 skipped without live env); `HashHardeningTest` 25; lint clean; merged-tree live-rclone verification passed at `af0315e`. PR #1 merged `f3502ad` (CI green); PR #3 deferred.
19. ✅ Branch `feat/verify-contents` merged as **`8b8c050`** (on `f3502ad` PR #1 + `727cb39`; docs at `481b425`; included in v0.6.0 release prep): opt-in `verifyContents` (requires propagateEdits; extension-visible local files; detection-only, not identity; UI switch gated/helper/reset/chip only effective; expiry/delete/keep-both remain independently hash-guarded; legacy null/unreadable fallback; migration laundering not fixed), `BASELINE` records for newly seen matching files (one-time hash even verifyContents off; skips unreadable; `syncedAt = now` starts/resets delete-after-sync timer; accepted snapshot semantics — metadata + local hash without proving remote bytes equal local), fail-closed download temp hash and ambiguous PUT recovery requiring captured uploaded-byte digest (missing digest fails closed; next run baselines; spooled pre-PUT digest caveat), remote trash basename privacy under any encrypted rule (token when file names hidden, `<stamp>-<randomHex(8)>` otherwise; local trash plaintext on device), pre-hash cancellation + `ContentHash` per-chunk callback, unreadable legacy not reopened; **500 tests = 499 passed + 1 skipped with live rclone** (4/5 live pass, 1 precondition skip) / **495 non-live passed + 5 live skipped without live env**, 0 failures, 26 suites (+32 vs v0.5.1 468 / +12 since 488 review pass); `lintDebug` + `lintRelease` clean; merged-tree live-rclone verification passed at `8b8c050`; delta verification complete (no P0/P1; P2 notes documented; `REVIEW.md` §12).
20. ✅ **Batch A** — merged as **`454036b`** on `481b425` (included in v0.6.0 release prep): replace-existing copy-promote fallback (move-to-local-trash backup with verified copy fallback requiring known source size + SHA-256 source/copy verification; promote by rename or verified copy with name/size/hash checks; failure deletes only created target, restores backup by rename or verified copy-back under NonCancellable; else old copy stays safely in local trash with name in message; non-atomic crash window documented; unknown-size backup fails closed; local-trash copy fallback hash-verifies before deleting original) and cross-run download resume (strong quoted ETag + known listing size ≥ 0 only; weak/missing ETag/unknown size within-run only; key first 32 hex of SHA-256(`ruleId\nrelativePath\nremotePath`); stable `.wds-part-<key>`/`.wds-resume-<key>`; strict v1 sidecar `v=1`/`size=`/`etag=` base64url strong ETag/`enc=0|1`, ≤1024 bytes, all four required, no plaintext names/content; pair kept on retryable exhaustion/cancellation with >0 wire bytes; deleted on success/412/final 416/malformed/4xx/size/cap/decrypt/hash/target/promote/snapshot/invalid/non-resumable; complete adopted temp promotes without GET; encrypted resumes ciphertext then decrypts; replace-existing participates with snapshot/hash guard; octet-stream extensionless-safe stable names fall back to random non-resumable temp; 7-day expiry, 1-hour orphan sweep; `.wds-part-*`/`.wds-resume-*` reserved local+remote even includeHidden; privacy note unencrypted partial plaintext may persist locally up to 7 days; no upload resume/generic chunking). **3 reviewers found no P0; P1 fixes applied** (children error swallow, remote `.wds-resume-*` reserved, stable temp MIME, backup hash, sidecar strictness, complete temp promote without GET, 128-bit key); consolidated fixes applied; **delta verification complete: no P0/P1** (P2 test-coverage notes only: no direct cancel inside `moveLocalToTrash` copy-drain test, `resolveConflicts` success-log listing diagnostic note not directly tested, pre-existing blank-ETag mtime-unknown size-only fallback; code correct by inspection); merged-tree live-rclone verification passed at `c0eba36` (557 total = 556 passed + 1 skipped, 0 failures, 29 suites; without live env 552 passed + 5 skipped).
21. ✅ **Batch B + consolidated fixes** — merged as **`c0eba36`** on `454036b` (included in v0.6.0 release prep): opt-in `allowWeakServerEtags` (default false, not identity, legacy JSON false, UI switch "Allow weak/missing ETag servers" with warning/subtitle/summary/chip/inspector), default fail-closed with reason + capability hint, `verifyRemoteUnchangedBeforeMutation` Confirmed/Changed/Unconfirmable with definite size/mtime mismatches first/always Changed, compat trash-backed paths with compatibility note, replace-download/keep-both expectedEtag handling (strong always strict/conditional; default weak passed/weak-validated; malformed fail closed default; compat null+note; plain new null; cross-run resume strong-ETag only), once-per-listing diagnostic, `resolveConflicts` notes in failure IOException + success log entry. **3 reviewers + consolidated fixes applied** (design P0/P1 classification + diagnostic fixes); **delta verification complete: no P0/P1** (P2 test-coverage notes only, same three as above; code correct by inspection). Current tree **557 tests = 552 non-live passed + 5 live skipped without live env** / **merged-tree live-rclone 556 passed + 1 skipped**, 0 failures, **29 suites** (+89 vs v0.5.1 468 / +57 vs `481b425` 500: new `CrossRunResumeTest` 30, `ReplaceFallbackTest` 9, `WeakCompatTest` 17, `WebDavUrlAndCodecTest` 11→12); lint debug+release clean (6 pre-existing hints); `REVIEW.md` §13.
22. ⏳ Remaining optional/P2: automatic newer-wins conflict policy (with loser saved to trash/conflict copy), running instrumented tests on a device/KVM emulator, on-device verification of SAF/Keystore/WorkManager/real TLS pinning, PR #3 (Gradle wrapper + 10 deps group) deferred — regenerate metadata before merging if revisited (PR #1 merged `f3502ad`; PR #2 closed/superseded), MockWebServer `takeRequest()` short timeout, release workflow least-privilege split; optional P2 test-coverage additions from delta verification (cancel inside `moveLocalToTrash` copy-drain test, direct `resolveConflicts` success-log listing diagnostic test, blank-ETag mtime-unknown size-only fallback test); copy-promote non-atomic crash window (partial target + backup in trash; manual/next-sync recovery); unencrypted partial plaintext retention up to 7 days; weak-compat residual risks (stat exceptions/timeouts/missing metadata only opted in; trash retention recovery window; stat→MOVE/PUT race; malformed listing ETag treated as no ETag only compat mode); cross-run resume strong-ETag/known-size only (no upload resume); with Verify file contents off local-only same-size/same-mtime edits with remote unchanged not proactively uploaded (destructive paths hash-guarded); legacy migration laundering (verifyContents does not fix it); BASELINE one-time hash cost, `syncedAt` starts/resets expiry timer, snapshot/diff-bytes semantics (same-size create-both/post-recovery differing bytes can be recorded synced; later local deletion with deletion propagation could trash remote copy); verifyContents requires Propagate edits and hashes extension-visible local files only; local `.wds-trash-*` plaintext on device; spooled pre-PUT digest residual caveat; blank-ETag stat fallback size-only when listing mtime unknown, stat residual race, empty quoted ETags rejected strictly, weak server ETag response requirement, expiry skip repeat, backup→promote TOCTOU.


## v0.2.0 architecture and review resolution (2026-12-26)

The v0.2.0 tree rewrites several layers flagged in `REVIEW.md`:

- **WebDAV layer**: `WebDavUrl` validates/normalises base URLs;
  `WebDavClient` implements `RemoteApi`, uses UTF-8 Basic auth, reads
  bodies with an 8 MiB cap, maps HTTP errors (401/403/404/405/409/413/423/
  429+Retry-After/503/507) with actionable messages, never follows
  redirects, requires the self entry on PROPFIND listings, probes before
  accepting MKCOL 405/403 and retries without slash, and returns explicit
  `HeadResult` outcomes. `PropfindParser` is a linear tokenizer tree
  parser (depth/node caps, no entity expansion, propstat-status aware).
- **Crypto**: `FileCrypto` WDS3 (PBKDF2 600k, random base nonce,
  authenticated header, chunked AES-256-GCM) with legacy WDS2 decrypt and
  `PassphrasePolicy`. `KeystoreCrypto` uses versioned blobs
  (`0x01||iv||ct`) with AAD context per secret (`profile:<id>:password`,
  `rule:<id>:passphrase`), legacy fallback and `tryDecrypt`.
- **Data**: `data/StateCodec.kt` pure JSON codec; `Store` exposes
  `stateFlow` and atomic `edit` operations (`updateSynced`,
  `updateRulesAndSynced`, `updateProfiles`, log ops, corrupt backups);
  `AppState` tracks `corruptKeys`, `storeReset`, `lastSeenLogId`;
  `SyncLogEntry` has structured `outcome` and optional `ruleId`.
- **Engine**: `EngineDeps(store: SyncStore, fs: LocalFs, remotes:
  RemoteFactory, secrets: SecretCrypto, clock: EngineClock)` with
  production `SafLocalFs`/`WebDavClient` wiring and in-memory test fakes.
  `runAll()` reloads fresh state per rule, merges records atomically,
  guards against mid-run rule edits/deletes/disable, validates expiry
  preconditions against fresh state right before each delete, uses unique
  temp files, verifies sizes/HEAD, and logs `ruleId` + outcome. Legacy
  WDS2 files remain supported on download/decrypt/planner expected sizes.
- **Worker**: `SyncWorker` declares `dataSync` FGS type guarded by API
  level, checks battery before `setForeground`, catches FGS restriction
  errors, logs cancellation, uses testable `WorkerDecision`, and supports
  `KEY_MANUAL` runs started by `SyncViewModel` via unique one-time work.
- **UI**: `SyncViewModel`; `SyncPresentation` pure health/log helpers;
  folder inspector bottom sheet (Overview/Activity/Rules); Logs search,
  counted outcome chips and expandable cards; Home dashboard headline +
  "Needs attention" card; adaptive launcher icon/themes; `FLAG_SECURE`;
  accessibility semantics fixes; animations (keyed list items, log
  expand).
- **Obiente/native inspiration**: AGPL-3.0 reference used only for
  patterns/pure-model ideas (no code copied): health badge, read-only
  inspector, dashboard summary, Logs activity upgrades, state/motion
  touches. Heavier ideas (guided wizard, conflict resolution UI, token
  extraction, reduced-motion provider) are deferred; destructive and
  swipe-to-delete patterns were rejected. Details in the task handoff.

Second-round reviewers (security/crypto, engine/data, UI/accessibility,
build/CI/tests/docs) are re-run on this tree; findings are logged in
`REVIEW.md` §7 with resolution status.

## v0.5.0 architecture and delivery notes (2026-12-26)

v0.4.0 added ETag baselines (`DAV:getetag`), conditional `PUT`/`DELETE`/
`GET If-Match` (412 stops safely), opt-in edit/deletion propagation, explicit
conflict resolution (v0.3.1), keep-both conflict copies and conditional
download replacement with backup/restore. v0.5.0 builds on that:

- **Trash & retention (SyncEngine)**: destructive operations (conflict
  resolution, deletion propagation, no-ETag replace upload, replace-download,
  remote edit propagated to phone) move the old copy to hidden trash first —
  remote `<ruleRoot>/.wds-trash/<UTC stamp>-<name>` via WebDAV `MOVE`
  (`Destination` absolute URL, `Overwrite: F`, optional `If-Match`, only
  201/204 success, never retried; 412/409 fail safely), local
  `.wds-trash-<UTC stamp>-<name>` sibling (rename, or verified
  copy-then-delete fallback; unknown source size refuses copy fallback).
  Failures leave original + record untouched and log an error. With a usable
  ETag, a propagated server edit replaces in place via conditional `PUT
  If-Match` instead of trash. Per-rule `trashRetentionDays` (default 30,
  0 = keep forever) controls bounded, failure-tolerant sweeps run during sync
  after record merge: only entries carrying a valid UTC stamp are swept (no
  mtime fallback; arbitrary non-engine files in `.wds-trash*` untouched),
  shared trash locations (same local tree or same profile account +
  normalized remote root) use the maximum days across enabled sibling rules
  and any 0 disables sweeping there; download-only rules never sweep remote
  trash. Historically v0.5.0 hid trash basenames only when file-name hiding
  was on; `8b8c050` (see section below) hides remote
  trash basenames for any encrypted rule. Reserved names
  (`.wds-trash*`, `.wds-part-*`, `.wds-old-*`, exact local `.wds-trash`; Batch A
  later adds `.wds-resume-*`) are never synced even with hidden files on. Delete-after-sync expiry still
  deletes local files directly (after its guards) and is intentionally not
  trashed.
- **Within-run Range-resume downloads**: `WebDavClient.openGetRange` sends
  `Range: bytes=<offset>-`, `If-Range` and `If-Match`; returns `Full` (200),
  `Partial` (206 with validated `Content-Range`/ETag), `PreconditionFailed`
  (412) or `Unsatisfiable` (416, parsed total). Only strong quoted ETags are
  resume validators; weak/missing ETags restart from zero. Conditional 206
  requires a present response ETag strongly matching every sent validator;
  conditional 200 requires a present matching ETag; `If-Match` rejects
  wildcard `*`, whitespace/control and malformed values client-side.
  `SyncEngine` downloads raw wire bytes into one `.wds-part-*` temp across up
  to `MAX_DOWNLOAD_ATTEMPTS = 4` attempts (retryable network/408/429/5xx with
  clamped `Retry-After`), validates 206 start/end/total and ETag, restarts
  once on 200/416/provider append-ignore, enforces per-attempt and overall
  caps (listing size / exactly-8-GiB boundary / 512 MiB unknown), supports
  providers reporting temp size `-1` via bounded counted bytes, and for
  encrypted files decrypts the complete ciphertext temp into a second plain
  temp, cleaning both on success/failure/cancellation (including
  provider-renamed temps). Resume does not persist across runs (superseded by
  Batch A cross-run resume below).
  Replace-existing downloads require provider rename support (old file moved
  to local trash, temp renamed in; copy-promote fallback intentionally not
  implemented, clear error keeps previous file) — superseded by Batch A
  copy-promote fallback below.
- **WDS4 padded encryption**: `FileCrypto` supports `WDS4` (32-byte header,
  same magic/params layout as WDS3 but no length in header): payload is
  `uint64BE(plainLength) || plaintext || zero padding` to
  `paddedPlainSize` = 4 KiB buckets of the real length (0 → 0), so ciphertext
  length is deterministic yet only bucket-rounded; length is encrypted and
  authenticated, validated against `0..MAX_PLAIN_SIZE` (8 GiB − 8 MiB,
  keeping WDS4 ciphertext under the 8 GiB download cap). Unknown local size
  falls back to WDS3; legacy WDS3/WDS2 decrypt unchanged and all three
  expected sizes are accepted when padding is on. Rule flag
  `padEncryptedSizes` is in identity/codec/UI.
- **Encrypted folder names**: `EncryptedNames` adds `wdsd1-` tokens using a
  separate key (`PBKDF2(passphrase, "webdav-sync-dirname-v1", 600k)`), not
  interchangeable with `wds1-` file tokens. `SyncEngine` maps logical
  subdirectories below the plaintext rule root to tokens (or reuses legacy
  plaintext dirs discovered in listings), lists remote trees decoding tokens
  to logical paths while retaining raw paths for uploads/deletes/trash;
  wrong/invalid tokens fail loudly, duplicate logical names fail listing.
  Folder-token validation covers only directories needed by visible planned
  uploads/replacements/two-way conflict copies; a too-long planned upload
  fails before MKCOL/PUT while unrelated/excluded long local folders do not
  fail the run. Rule flag `encryptFolderNames` is in identity/codec/UI. All
  devices need the updated app + same passphrase; the rule root stays
  visible.
- **ETag/MOVE baselines & hardening**: `WebDavClient.stat` (Depth-0 PROPFIND)
  returns `RemoteStat(size, lastModified, etag)` best-effort; upload,
  replace-upload and conflict-copy records store post-upload baselines when
  available (null baseline otherwise until next listing merge). Changed
  remote ETag vs record baseline turns propagation/replace into conflicts
  instead of destructive actions in v0.5.0 (the edit-propagation part is
  superseded by the post-v0.5.0 follow-up below; deletion propagation still
  blocks on changed ETag). Weak/malformed ETags are filtered to null
  for all conditional PUT/GET/MOVE/DELETE paths (replace-upload falls back to
  trash+create, replace-download fresh GET, MOVE without If-Match,
  resolveConflicts same). One-way deletion propagation is direction-aware:
  upload-only local deletion moves remote to trash and deleted remote is
  re-uploaded from local; download-only remote deletion moves local to trash
  and local deletion never mutates remote/no `.wds-trash` MKCOL; two-way
  unchanged. Keep-both copies only for two-way rules. Cancellation checks in
  every transfer/delete/conflict loop persist completed records/removals
  under `NonCancellable` before rethrow and merge before sweeps.
  `resolveConflicts` takes the mutex non-blocking (fail fast if busy),
  KEEP_REMOTE works without profile/password, KEEP_LOCAL reports clear
  unreadable-secret errors, identity is rechecked before record removal.
  MOVE only accepts 201/204 and is never retried; trash sweeps never fail
  sync; `ensureCollection` preserves segment whitespace.
- **Instrumented suite & CI**: `app/src/androidTest/` has
  `KeystoreCryptoInstrumentedTest`, `StoreInstrumentedTest` and
  `MainActivitySmokeTest` (safe on populated devices: Keystore tests never
  delete a pre-existing production alias; Store tests skip when app data
  exists and restore state); CI runs `:app:assembleDebugAndroidTest` (compile
  check only). Dependency verification metadata covers all configurations
  including androidTest artifacts; fresh CI cache builds pass. `androidTest`
  is not executed on the build host/CI (no device/KVM).
- **Final review round (completed)**: three independent reviewers
  (design/domain+security, implementation/integration, tests/build/CI) on
  `8d2e96c`; all findings fixed in `5dad38c`–`a9e9a61`, no P0 left unfixed
  (see `REVIEW.md` §9). Signed `assembleRelease` locally verified with
  private keystore; `apksigner` shows V3 signer DN
  `CN=WebDAV Sync, OU=Release, O=npnpatidar, L=India, ST=India, C=IN`,
  SHA-256 `b56f9df1b3e937f40c8194752ef3f06732666c7a6bb9a43b85595a5ad3aa948d`.
- **Remaining optional/P2 work**: automatic newer-wins conflict policy (must
  still save the loser safely), running androidTest on device/KVM, real
  device verification (SAF/Keystore/WorkManager/TLS pinning), PR #3 deferred
  (#2 closed/superseded; PR #1 merged as `f3502ad`; regenerate metadata
  before merging), MockWebServer `takeRequest()` short timeout,
  release workflow least-privilege split; replace-existing downloads require
  provider rename support (historical; superseded by Batch A copy-promote
  fallback below); post-upload `stat` unavailable leaves baseline
  unknown until next listing merge. `v0.4.0` tag has no GitHub release
  (leave tag alone).

### Post-v0.5.0 follow-up — edit-propagation ETag policy and safety fixes (historical; released in v0.5.1 at `727cb39`, 2026-12-28)

Merged follow-up `b82a138` (on released v0.5.0 commit `4649bfe`;
subsequently `82b255e`; see the content-hash/weak-ETag section below; **v0.5.1
released 2026-12-28 at `727cb39`**) changes the `Propagate edits` ETag policy plus safety
fixes:

- A baseline ETag mismatch (only when both baseline and listing ETags are
  non-empty) is folded into `remoteChanged` alongside size/mtime instead of
  immediately becoming a conflict.
- Two-way and download-only rules auto-download a remote-only edit
  (`replaceDownloads`) when local is provably unchanged (known local size
  ≥ 0, both local mtimes > 0, same size+mtime): conditional GET with strong
  ETag, strict response ETag validation, verified temp, old local moved to
  `.wds-trash-*`, record baseline updated. Weak/missing ETag still
  auto-downloads remote size/mtime edits via a fresh GET without
  `If-Match`/`If-Range`; mid-download remote changes rely on response
  ETag/size validation and local snapshot protection, not `If-Match`.
- Both-sides-changed still conflicts (keep-both copies unchanged);
  upload-only remote-only edits still conflict; download-only local-only
  edits stay conflicts and upload-only local-only edits still upload;
  unknown local size, unknown/0 local mtime, or local change stays a
  conservative conflict.
- Deletion propagation is unchanged: a changed remote ETag still blocks
  `deleteRemotes`/remote delete propagation.
- P0 baseline integrity: failed/conflicted paths (upload/download/replace
  failures, `deleteRemotes`/`deleteLocals` failures, conflict paths,
  unresolved conflict-copy failures) keep their previous remote ETag/mtime
  baseline; `mergeRuleRecords` refreshes baselines only for non-protected
  existing records while fresh successful transfer records store new
  baselines. Failed auto-downloads retry next run, both-changed conflicts
  persist across runs instead of becoming overwrites, and failed downloads
  after local deletion retry instead of becoming remote deletion.
- P1 mid-sync local-edit safety: before a replace download (`replaceDownloads`
  or keep-both canonical restore) backs up/promotes, it requires known local
  snapshot metadata (size ≥ 0, mtime > 0) and re-checks the local target
  against the planned snapshot (size and mtime); unknown/unconfirmable
  metadata aborts before backup with "cannot confirm local file unchanged
  during download, kept existing", disappeared/changed target aborts with
  error; keeps the existing local file, creates no backup/trash, cleans temp,
  and leaves the record baseline unchanged (protected). Applies to keep-both
  canonical restores on providers with unknown local metadata.
- Known P2 limitations (historical v0.5.1 stage): coarse/same-size/same-mtime local edits with equal
  known size+mtime can still look unchanged (old local copy stays in local
  `.wds-trash-*` when replaced); weak/missing ETag auto-download uses a fresh
  GET without `If-Match`, so mid-download remote changes rely on response
  ETag/size validation and local snapshot protection rather than conditional
  GET; narrow backup→promote TOCTOU remains possible after the pre-backup
  snapshot check. `8b8c050` (§ below) adds opt-in content
  verification for visible local files (requires Propagate edits), BASELINE
  records, fail-closed download/PUT hashes, and trash basename privacy.
- Tests (historical `b82a138` stage; released v0.5.1 total was 468 — see below; merged `8b8c050` is 500 — see verify-contents section):
  436 total (431 non-live + 5 live; without live env 431 passed +
  5 skipped, 0 failures); +17 tests vs v0.5.0 (`FinalReviewFixesTest` 28→42,
  `PlannerTest` 20→23), changed-ETag tests updated in `TrashTest` (38) and
  `EncryptedFoldersAndPaddingTest` (29); includes
  `keepBothCanonicalRestoreAbortsWhenLocalSnapshotMetadataUnknown` (unknown
  size/mtime; superseded by hash-confirmation tests in the section below) and
  `sameSizeMtimeOnlyLocalEditDuringReplaceDownloadAbortsSafely`; author
  reports `lintDebug` + `lintRelease` clean. Delta review complete
  (`REVIEW.md` §10).

### Content-hash and weak-ETag hardening (historical; merged at `af0315e`, released in v0.5.1 at `727cb39`)

Hash hardening merged into main at `af0315e` on `82b255e` (3 initial
reviewers + delta safety verification complete: no P0 open, P1s fixed, P2
documented; **v0.5.1 released 2026-12-28 at `727cb39`**; CI green
`52070898662` at `880aa32`; PR #1 merged `f3502ad`, PR #3 deferred) adds:

- `SyncedFileRecord.localHash: String?` = SHA-256 hex of local plaintext at
  sync; stored on uploads (hash of bytes actually uploaded during
  spool/encryption/streaming), replace uploads, conflict-copy uploads,
  downloads (verified plaintext temp), replace downloads, keep-both canonical
  downloads. One-time migration hashes legacy non-tombstone records only when
  recorded size+mtime strictly match current local (never overwrites non-null;
  migrated hash used same run); legacy null-hash records keep metadata
  fallback until migrated/transferred.
- Replace-download pre-check compares current local hash against record/migrated
  hash; mismatch/unreadable → late conflict preserving both files, no
  overwrite/trash, baseline retained (keep-both applies if enabled; repeats
  otherwise). Legacy null-hash first replace allowed by metadata with runtime
  hash snapshot. `downloadFile` replace guard hash match confirms content even
  with unknown provider metadata (keep-both canonical restore succeeds), hash
  mismatch/unreadable aborts; without hash strict metadata guard remains.
- Delete-local propagation: baseline hash mismatch/unreadable keeps local,
  removes stale record, logs skip; next sync two-way/upload-only uploads local
  to restore remote; download-only leaves local untouched without remote
  mutation. Delete-after-sync expiry hash-guarded using
  `effectiveBaselineHash = record.localHash ?: migratedLocalHashes[relativePath]`:
  legacy null-hash expired records edited same run after start-of-run
  migration are kept (file+record, no tombstone/deletion, content-changed
  log); unchanged legacy still expires/deletes; edited/unreadable kept with
  record, skip logged, may repeat; legacy null with no migrated hash keeps
  metadata-only expiry.
- Weak/missing ETag response validation: replace downloads and keep-both
  canonical restore pass listing ETag as `expectedEtag` to GET; real client
  requires compatible 200/206 response ETag (strong exact; weak RFC 9110
  §8.8.3.2 weak comparison; missing/mismatch/malformed fails safely; plain new
  downloads pass null). Malformed listing ETag on replace fails closed.
- Pre-mutation Depth-0 `stat` re-probe for weak/no-ETag replace-upload fallback
  (trash old + create-only PUT), delete-remote MOVE, and `resolveConflicts`
  KEEP_LOCAL MOVE: fail closed (no MOVE/PUT/trash) on null stat, malformed
  expected ETag, missing/incompatible ETag from stat, unknown/mismatched size,
  or known missing/mismatched mtime; strong-ETag paths keep `If-Match`; residual
  non-atomic race remains and servers without working stat fail these paths
  safely.
- Remaining limitations (historical v0.5.1; superseded by `8b8c050` verify-contents section below): local-only same-size/same-mtime edits with remote
  unchanged were invisible to planner by default (destructive paths
  hash-guarded; not proactively uploaded until metadata/remote change/transfer;
  opt-in verifyContents + propagateEdits now detects extension-visible local
  edits at hashing cost); legacy migration
  launder; download-temp hash failure and ambiguous PUT recovery could record
  null hash (now fail-closed: missing digest errors and next run baselines;
  spooled pre-PUT digest caveat remains); blank-ETag stat fallback size-only when
  listing mtime unknown; stat re-probe non-atomic residual race; empty quoted
  ETags rejected strictly; weak/no-ETag weak server ETag response requirement;
  migration only on known unchanged size+mtime/legacy null fallback; expiry
  keep-skip may repeat; narrow backup→promote TOCTOU.
- Tests (historical v0.5.1 stage): 468 total (463 non-live + 5 live; without live env 463 passed +
  5 skipped, 0 failures) across 25 suites; +32 vs 436 docs baseline / +29 vs
  `82b255e` (main `82b255e` itself had 439 tests = +3 `WebDavClientTest` from
  weak-ETag validation); +49 vs v0.5.0 419. New `HashHardeningTest` 25
  (including `expiryUsesMigratedHashToCatchSameRunEditAndStillDeletesUnchangedLegacy`),
  `ContentHashTest` 2; `FinalReviewFixesTest` 43, `WebDavClientTest` 65,
  `WebDavUrlAndCodecTest` 10, `PlannerTest` 23, `TrashTest` 38,
  `EncryptedFoldersAndPaddingTest` 29. `lintDebug` + `lintRelease` clean;
  merged-tree live-rclone verification at `af0315e`: BUILD SUCCESSFUL, 468
  total = 467 passed + 1 skipped, 0 failures (4/5 live pass, 1 rclone
  precondition skip); without live env 463 passed + 5 skipped. Delta
  verification complete; merged at `af0315e` (`REVIEW.md` §11).

### Verify contents, BASELINE records, fail-closed hashes and trash privacy (historical; merged locally at `8b8c050`, docs at `481b425`)

`feat/verify-contents` merged locally as **`8b8c050`** on top of `f3502ad`
(PR #1) and `727cb39` (released v0.5.1); docs at `481b425`. At that historical
stage version was `0.5.1`/8; these changes are now included in **v0.6.0
release prep** (2026-12-29); later Batch A/B are in the section below. Adds:

- **Opt-in `FolderRule.verifyContents`** (default false; detection-only; NOT
  in `RuleIdentity`; `StateCodec` legacy default false / round-trip true):
  UI switch **Verify file contents** disabled with helper "Requires Propagate
  edits", resets when propagation is off, saved as `verifyContents &&
  propagateEdits`; chip/summary/inspector only when effective. Engine hashes
  only extension-visible local files each sync when `verifyContents &&
  propagateEdits`; `Planner` extends `localChanged` only when both record and
  current hashes are non-null: two-way/upload-only → `replaceUploads`,
  download-only → conflict, both changed → conflict; legacy null/unreadable
  metadata fallback. Hash read failure/null metadata fallback; expiry/delete/
  keep-both guards remain independently hash-guarded. Cost: reads/hashes
  visible local files each sync (battery/IO). Limitation: legacy migration
  still launders pre-existing same-size+mtime edits on first run; requires
  Propagate edits.
- **`BASELINE` records**: `SyncedFileRecord(direction = "BASELINE")` created
  for both-present, previously unrecorded, visible, in-sync paths (no planned
  action, no conflict/protected) using precomputed verify hash or one-time
  SHA-256 (skips unreadable). One-time hash cost even with verifyContents off.
  Closes ambiguous-PUT recovery one-shot (next run baselines instead of silent
  no-op) and pre-existing "created both sides same path/size never baselined"
  gap; baseline records trigger normal hash/ETag/expiry guards thereafter;
  `syncedAt = now` starts/resets delete-after-sync expiry timer for previously
  untracked matching files. Accepted P2 semantics: snapshots local/remote
  metadata + local hash without proving remote bytes equal local — a same-size
  create-both or post-ambiguous-recovery pair with differing bytes can be
  recorded as synced (later local deletion with deletion propagation could
  move the remote copy to trash).
- **Fail-closed null-hash handling**: download temp hash failure aborts before
  backup/promote (`cannot verify content hash of downloaded <name>`), temp
  cleaned, old local/baseline preserved, no record. Ambiguous PUT recovery
  accepted only with captured uploaded-byte digest (from spool/encryption/
  RequestBody after full copy); missing digest throws `cannot confirm uploaded
  content hash after recovery: <name>` — next run creates `BASELINE`; no
  post-PUT live re-read. Residual caveat: spooled digest computed before PUT,
  so recovery can still accept a pre-existing same-size object if request
  never sent (digest present); recovery flow documented.
- **Trash privacy**: remote `.wds-trash/` basename hidden for ANY encrypted
  rule: `<stamp>-<token>` when `encryptFilenames` on; `<stamp>-<randomHex(8)>`
  (16 hex chars) for content-only or folder-name-only encryption; plaintext
  rules keep `<stamp>-<basename>`. Collision suffix/retention stamp parsing
  unchanged. Local `.wds-trash-<UTC>-<name>` siblings remain plaintext on
  device (documented local-only). This supersedes the historical v0.5.0 note
  above ("encrypted rules hide trash basenames" only when file-name hiding
  was on).
- **Cancellation/robustness**: pre-hash loop `ensureActive` per file;
  `ContentHash.sha256` optional per-chunk callback; unreadable legacy records
  not re-opened during migration.
- Tests (historical `8b8c050` stage): **500 total = 499 passed + 1 skipped** with live rclone
  (4/5 `LiveWebDavTest` pass, 1 precondition skip), 0 failures/errors across
  **26 suites**; merged-tree live-rclone verification passed at `8b8c050`;
  without live env **495 non-live passed + 5 live skipped**, 0 failures. `VerifyContentsTest` 30 (was 19 at 488 review pass),
  `ContentHashTest` 3 (was 2), `WebDavUrlAndCodecTest` 11 (was 10),
  `SyncEngineTest` 56, other suites unchanged from v0.5.1 468. +32 vs v0.5.1
  468 (new `VerifyContentsTest` 30, `ContentHashTest` 2→3,
  `WebDavUrlAndCodecTest` 10→11); +12 since the 488 review pass
  (`VerifyContentsTest` 19→30, `WebDavUrlAndCodecTest` 10→11). `lintDebug` +
  `lintRelease` clean. Delta verification complete: **no P0/P1**; remaining
  P2 notes above and in `REVIEW.md` §12.
- Remaining limitations: verifyContents requires Propagate edits, hashes only
  extension-visible local files, costs a read/hash of each visible local file
  every sync, does not affect expiry/delete/keep-both guards (always
  hash-guarded), legacy null/unreadable hashes fall back to metadata; legacy
  migration laundering of pre-existing same-size+mtime edits is not fixed;
  BASELINE one-time hash cost even with verifyContents off, `syncedAt = now`
  starts/resets delete-after-sync timer, unreadable local skipped, and
  snapshot/diff-bytes semantics accepted (same-size create-both/post-recovery
  differing bytes can be recorded synced; later local deletion with deletion
  propagation could trash remote copy); ambiguous PUT recovery spooled pre-PUT
  digest caveat; local `.wds-trash-*` siblings remain plaintext on device;
  earlier v0.5.1 P2s remain unless superseded (blank-ETag stat fallback
  size-only when listing mtime unknown, stat residual race, strict empty
  quoted ETags, weak server ETag response requirement, expiry skip repeat,
  backup→promote TOCTOU; replace rename support and no cross-run resume are
  superseded by Batch A below; no newer-wins policy). Delta verification
  complete: no P0/P1.

### Batch A/B — replace copy-promote fallback, cross-run download resume, weak/missing ETag compatibility (merged locally as `454036b` + `c0eba36` on `481b425`; 2026-12-29)

- **Batch A (`454036b`, merged from local branch `feat/resume-fallback`) — replace-existing
  copy-promote fallback**: backup of existing local via move-to-local-trash
  with verified copy fallback (source size known; source/copy SHA-256 verified
  before deleting original; unknown-size backup still fails closed); promote
  temp via normal rename or verified copy into `baseName` (name/size/hash
  checks); failure deletes only created target and restores backup (rename or
  verified copy-back), else old stays safely in local trash with name in
  message; cancellation during restore runs under `NonCancellable`; non-atomic
  crash window documented (kill mid-copy can leave partial target + backup in
  trash; next sync handles/recover manually). Local trash copy fallback now
  hash-verifies source/copy before deleting original.
- **Batch A — cross-run download resume**: eligible only with strong quoted
  ETag + known listing size ≥ 0 (weak/missing ETag or unknown size stays
  within-run only, no sidecar); key = first 32 hex (128-bit) of
  SHA-256(`ruleId\nrelativePath\nremotePath`); stable hidden files
  `.wds-part-<key>` + `.wds-resume-<key>` in target folder; sidecar strict v1
  format `v=1`, `size=`, `etag=` (base64url strong ETag), `enc=0|1`; ≤1024
  bytes; all four required; corrupt/invalid/version mismatch/enc mismatch/
  size/etag mismatch/temp missing/size ≤0 or >expected/either mtime ≤0/stale
  >7 days → pair deleted and fresh start. No plaintext names/content in
  sidecar; local metadata size/encoded ETag/enc flag visible locally;
  unencrypted partial plaintext may persist locally up to 7 days after
  cancellation/network failure (privacy note). Pair kept on retryable
  network/read exhaustion and `CancellationException` when >0 wire bytes;
  deleted on success, 412, final 416, malformed/4xx, size/cap mismatch,
  decrypt/hash failure, target race/promote/snapshot failure, invalid sidecar,
  non-resumable. Complete adopted temp (`size == expected`) promotes directly
  next run without GET (no 416 re-download); encrypted resumes ciphertext then
  decrypts; replace-existing downloads participate with snapshot/hash guard;
  stable temp/sidecar creation uses octet-stream extensionless-safe names and
  falls back to random non-resumable temp if provider renames/rejects. 7-day
  pair expiry (either temp or sidecar mtime ≤0 treated stale), 1-hour orphan
  temp/sidecar sweep; `.wds-part-*`/`.wds-resume-*` reserved local AND remote
  (ignored even includeHidden; old orphan/expired files deleted by local
  sweep). No upload resume/generic chunking (still plain PUT only).
- **Batch B (`c0eba36` on `454036b`, merged from `feat/weak-compat`) — weak/missing ETag
  compatibility + diagnostics + review fixes**: `allowWeakServerEtags` (default
  false, not `RuleIdentity`, legacy JSON default false, UI switch "Allow
  weak/missing ETag servers" with warning/subtitle/summary/chip/inspector).
  Default fail-closed unchanged: `verifyRemoteUnchangedBeforeMutation` returns
  Confirmed/Changed/Unconfirmable; definite size/mtime mismatches evaluated
  FIRST and always Changed (weak/matching/malformed/missing ETag never masks
  definite change; weak ETag match never overrides explicit size/mtime mismatch
  default or weak mode); Changed always aborts replaceUploads no-strong-ETag
  fallback, deleteRemotes, resolveConflicts KEEP_LOCAL (no MOVE/PUT/trash,
  record/remote preserved). Unconfirmable (null stat/stat exception/unknown
  size/missing mtime/missing or malformed stat ETag/malformed expected ETag)
  fails closed by default with reason + capability hint ("enable 'Allow
  weak/missing ETag servers' …"); with flag on proceeds through existing
  trash-backed paths (remote MOVE/create; old copies in trash subject to trash
  retention default 30/0 forever) and logs compatibility note with reason
  (`weak-server compatibility used for <action> on <path> (<reason>)`).
  Replace downloads + keep-both canonical restore expected ETag: strong
  listing ETag always passed/strong-validated + If-Match/If-Range in both
  modes; default weak listing ETag passed as expectedEtag and weak-validated
  per RFC 9110; missing listing ETag already null; malformed listing ETag
  fails closed before GET in default mode; with flag on
  weak/missing/malformed/unusable listing ETag passes `expectedEtag = null`
  with compat note (local snapshot/hash guard, verified temp, local trash
  backup still active). Plain new downloads always expectedEtag null. Cross-run
  resume remains strong-ETag only even with compat flag on. Diagnostics:
  once-per-listing note when files exist, propagation enabled, compat off, and
  any listing ETag is weak/missing/unusable ("server returns
  weak/missing/unusable ETags; replace/delete propagation … may stop safely
  until 'Allow weak/missing ETag servers' is enabled"); resolveConflicts
  surfaces listing diagnostic notes and compat notes in failure IOException +
  logs success compat note as success log entry. Compat residual risks: stat
  exceptions/timeouts or missing metadata proceed only when opted in; trash
  retention window limits recovery of replaced/deleted copies; stat→MOVE/PUT
  non-atomic race remains; malformed listing ETag treated as no ETag only in
  compat mode; trash-backed paths still preserve old copies in trash.
- **Reviews/tests:** Batch A 3 reviewers (no P0; P1 fixes: children error
  swallow, remote `.wds-resume-*` reserved, stable temp MIME, backup hash,
  sidecar strictness, complete temp, 128-bit key) + Batch B 3 reviewers
  (design P0/P1 classification fixed, diagnostic fixes); consolidated fixes
  applied; **delta verification complete: no P0/P1** (only P2 test-coverage
  notes: no direct cancel inside `moveLocalToTrash` copy-drain test,
  `resolveConflicts` success-log listing diagnostic note not directly tested,
  pre-existing blank-ETag mtime-unknown size-only fallback; code correct by
  inspection). **Merged-tree live-rclone verification passed at `c0eba36`**:
  **557 total = 556 passed + 1 skipped, 0 failures, 29 suites** (4/5
  `LiveWebDavTest` pass, 1 rclone precondition skip); without live env **557
  total = 552 non-live passed + 5 `LiveWebDavTest` skipped**, 0 failures/errors
  across **29 suites** (XML verified: `CrossRunResumeTest` 30,
  `ReplaceFallbackTest` 9, `WeakCompatTest` 17, `WebDavUrlAndCodecTest` 12,
  `ContentHashTest` 3, `VerifyContentsTest` 30); +89 vs v0.5.1 468 / +57 vs
  `481b425` 500. Lint debug+release clean (6 pre-existing hints). **Main/origin
  HEAD `15ae7f8`** (`454036b` + `c0eba36` + docs, pushed, CI green
  `52446140010`); release-prep docs dirty pending supervisor commit and
  tag/release; version **`0.6.0`/9**; **v0.6.0 release prepared** (tag/release
  pending supervisor). Reviews: `REVIEW.md` §13.

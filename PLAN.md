# Detailed plan — WebDAV Sync v1

Refined requirements: `REQUIREMENTS.md`. Toolchain copied from the proven
`/home/naresh/repo/mcq` setup (read-only reference): Gradle wrapper 9.6.1,
AGP 9.4.1, Kotlin 2.2.10, Compose BOM 2026.09.00, compileSdk 37 / targetSdk
36 / minSdk 26, JDK 17, `~/android-sdk`, QEMU AAPT2 override on this ARM64
NixOS host via `apk-build/env.sh` (see `BUILDING.md`).

## Review log (what changed after independent reviews)

> Historical v1 design notes. Where the text below conflicts with the code
> (WDS2 vs WDS3 format, regex parser, worker ordering, manual sync), the
> **v0.2.0 architecture and review resolution** section at the end is the
> current source of truth.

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

See `TESTING.md` for the matrix. 198 tests in the suite: pure-JVM logic
suites, 37 MockWebServer `WebDavClientTest` tests, 38 end-to-end
`SyncEngineTest` tests, and 5 opt-in `LiveWebDavTest` tests against a real
rclone WebDAV server (run in CI). Gates: `:app:testDebugUnitTest
:app:lintDebug :app:assembleDebug` plus an unsigned `:app:assembleRelease`
R8 smoke build locally and in CI. On-device smoke tests (SAF grant across
reboot, WorkManager constraints, Keystore, UI layouts) remain a documented
follow-up — no emulator/KVM on this host.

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
14. ✅ v0.3.0: per-folder conditions (schedule/network/charging/notifications), guided add wizard, Folders labels, hidden files, encrypted filenames, Digest auth, pinned certificates, retries/upload recovery, conflict review, theme preference/tokens/reduced motion/previews, version catalog; 215 tests.
15. ⏳ Edit propagation, resumable transfers, on-device instrumented tests.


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

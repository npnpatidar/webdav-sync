# Detailed plan — WebDAV Sync v1

Refined requirements: `REQUIREMENTS.md`. Toolchain copied from the proven
`/home/naresh/repo/mcq` setup (read-only reference): Gradle wrapper 9.6.1,
AGP 9.4.1, Kotlin 2.2.10, Compose BOM 2026.09.00, compileSdk 37 / targetSdk
36 / minSdk 26, JDK 17, `~/android-sdk`, QEMU AAPT2 override on this ARM64
NixOS host via `apk-build/env.sh` (see `BUILDING.md`).

## Review log (what changed after independent reviews)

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
   │   crypto/FileCrypto.kt     pure-JVM WDS2 chunked AES-256-GCM + PBKDF2
   ├─ sync/ExtensionFilter.kt   pure: include/exclude matching
   │   sync/Planner.kt          pure: diff → uploads/downloads/conflicts (+tombstones,
   │                            expected encrypted sizes)
   │   sync/RuleOverlap.kt      pure: save-time overlap validation
   │   sync/PropfindParser.kt   pure regex-based PROPFIND multistatus parser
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
   (known length). Downloads land in `.wds-part-<name>`, verify, rename.
7. Record success in `synced_files` (localUri, relativePath, localSize,
   localModified, remoteSize, direction, syncedAt, tombstone=false).
8. Expiry pass: for records older than N days (N>0): block if another
   enabled rule needs the doc; skip (and drop record) if fingerprint
   changed; else delete local doc and mark record tombstone. Already-gone
   docs become tombstones too.
9. Prune tombstones whose remote path is gone; save records; append log.

## Scheduling / constraints

- `SyncScheduler.schedule(context, settings)`: unique periodic work
  ("webdav-sync-periodic"), interval 1/4/6/12/24 h (0 = cancel), network
  UNMETERED (Wi-Fi/unmetered) or CONNECTED (any), `requiresCharging` if
  set, `ExistingPeriodicWorkPolicy.UPDATE`, 30 min linear backoff.
- Worker calls `setForeground` first; reads sticky battery intent; pure
  `SyncConstraints.shouldRunNow(...)` false → `Result.retry()` (up to two
  attempts, then failure; next period still runs).
- "Sync now" (Home hero, top-bar refresh, in-app) calls
  `SyncEngine.runAll()` under the same mutex, bypassing gates.

## Encryption format (FileCrypto, exact)

`WDS2` magic (4 B) ‖ salt (16 B) ‖ baseNonce (8 B) ‖ chunks…
Chunk i: `uint32BE(cipherLen)` ‖ ciphertext ‖ tag(16 B), nonce =
baseNonce ‖ uint32BE(i), AAD = magic ‖ uint64BE(i) ‖ plainLen(u64) ‖
isLast(0/1). Data chunks 64 KiB, never empty; terminal chunk plainLen 0,
isLast 1. Key = PBKDF2-HMAC-SHA256(passphrase, salt, 120_000, 256 bit).
`encryptedSize(n) = 28 + Σ(4+len+16) + 20`. Remote name = `<name>.enc`.

## Testing

See `TESTING.md` for the matrix. 95 tests: pure-JVM logic suites,
MockWebServer `WebDavClientTest` (17), and opt-in `LiveWebDavTest` (4)
against a real rclone WebDAV server. Gates: `:app:testDebugUnitTest
:app:lintDebug :app:assembleDebug` locally and in CI. On-device smoke
tests (SAF grant across reboot, WorkManager constraints, Keystore) remain
a documented follow-up — no emulator/KVM on this host.

## Build / release

- Local: `. apk-build/env.sh && ./gradlew :app:testDebugUnitTest
  :app:lintDebug :app:assembleDebug $WEBDAV_AAPT2_OVERRIDE --no-daemon`
- CI (`.github/workflows/build-apk.yml`, x86-64): test + lint + assemble
  debug, uploads `app-debug` artifact.
- Fixed debug keystore committed (public `android` credentials), so local
  and CI debug APKs share one signer. Not for store distribution.

## Milestones

1. ✅ Docs, scaffold, build env (adapted from MCQ build scripts).
2. ✅ Independent reviews of requirements/plan; decisions applied.
3. ✅ Pure logic modules + unit tests.
4. ✅ Models + DataStore + KeystoreCrypto.
5. ✅ WebDavClient + SyncEngine (hardened after review).
6. ✅ Worker + scheduler.
7. ✅ Modern Compose UI (adaptive sidebar shell, teal light/dark).
8. ✅ Exhaustive tests (95, incl. live rclone server) + lint + APK.
9. ⏳ Git repo on GitHub `npnpatidar/webdav-sync`, push, CI run, APK.
10. ⏳ Notification + summary with APK path and SHA-256.

# Exhaustive multi-agent review — WebDAV Sync @ `d192847`

Seven independent read-only reviewers covered: WebDAV/Nextcloud protocol,
data safety & sync semantics, security & cryptography, Android platform &
background execution, UI/UX & accessibility, tests/build/CI/release, and
requirements traceability. This file consolidates their findings, deduplicated
and ordered by severity. Line numbers refer to commit `d192847`.

> **Historical baseline review; current status is in §49 (v0.8 Phase 8q ARCH-03 Slice B2 at `56f09c5`; unreleased, version `0.7.0`/10, `v0.8.0` pending owner; branch `feature/v1-webdav-sync`, **4 commits ahead of `origin/main` `0349a82`**; docs pending commit/push/CI). Historical Phase 8p status is in §48 (merged locally at `22323f9`/docs `405ee98`, 1973/99). Historical Phase 8o status is in §47 (merged locally at `0326321`/docs `629a130`, 1963/97). Historical Phase 8m/8n status is in §§45–46 (merged locally at `bc69a81`/docs `629a130`, 1927/96). Historical Phase 8i–8l status is in §§41–44 (`906074b`, 1851/91). Historical Phase 8h status is in §40 (`13e95a1`, 1707/83). Historical Phase 8f/8g status is in §§38–39 (`1d00641`/docs `5606fbe`, 1671/82). Historical Phase 8d/8e status is in §§36–37 (merged locally at `6028808`/docs `09e2004`, 1584/79). Historical Phase 8c status is in §§33–35 (merged locally at `122dec4`/docs `983898e`, 1525/75). Historical Phase 8b status is in §32 (`8ab3752`/docs `f100017`), Phase 1 in §§30–31 (`c88a7b9`), v0.7 Phase 8 release status in §29 (`b6c80b1`; released in v0.7.0 on 2026-12-31 at `fb1a215`, tag `v0.7.0`, GitHub Release published/verified). Pre-v0.8 mainline HEAD was `81ccd57` post-release QA-07 release-check V3 parser hotfix (CI green `52927249026`), then post-release docs `7017f67` on `origin/main`. Historical: §§27–28 Phase 7 (`81f8535`), §26 Phase 6 (`2aaee30`), §§24–25 Phase 5 (`436c9e4`), §§22–23 Phase 4b (`198d28e`), §§20–21 Phase 4 backends (`5b1729a`).**

**Status: not ready for release-grade use.** 1 platform blocker, several
high-severity data-loss/feedback/security issues, and real gaps in automated
testing of the engine and UI were confirmed. Pure-logic safety design and the
WebDAV client's core safeguards were verified sound.

---

## 0. Verdicts by review

| Review | Verdict |
|---|---|
| 1. WebDAV / Nextcloud protocol | Not yet fully Nextcloud-hardened: 1 High (UTF-8 Basic auth), 9 Medium |
| 2. Data safety & sync semantics | Do not ship with "data must not be lost" bar until B1 + H1 fixed |
| 3. Security & cryptography | No Critical; 2 High (passphrase/KDF policy, debug-signed APK), 2 Medium |
| 4. Android platform & background | **Not ready for Android 15/16**: blocking FGS type crash; H1 silent FGS failure; H2 manual sync lifetime |
| 5. UI/UX & accessibility | Not ready: snackbar regression silences all feedback; forms lose drafts; diagnostics transient |
| 6. Tests, build, CI, release | Changes requested: engine glue/crypto/Store/worker/UI untested; CI no release/live/checksum; version/branch metadata wrong |
| 7. Requirements traceability | Functional core delivers the wish-list; several refinements need owner confirmation; "exhaustive testing" overclaimed |

---

## 1. P0 — Blocking (fix before the next APK)

### P0-1. Scheduled background sync crashes on Android 14/15/16 — `ForegroundInfo` lacks the runtime FGS type
`worker/SyncWorker.kt:31,75` creates `ForegroundInfo(NOTIFICATION_ID, notification)` →
`foregroundServiceType = 0`. WorkManager 2.11.2 calls
`startForeground(id, notification, 0)`; an explicit `0` overrides the manifest
`dataSync`, and Android 14+ throws `InvalidForegroundServiceTypeException`
inside `SystemForegroundService` (main thread). WorkManager catches only
`ForegroundServiceStartNotAllowedException`/`SecurityException`, so the process
**crashes**. This affects every periodic run on the owner's device; manual
"Sync now" is unaffected.
**Fix:** `ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)` + regression test.

### P0-2. All snackbar feedback is never displayed (regression introduced in v0.1.1)
`ui/App.kt:186-192`: `LaunchedEffect(status)` sets `status = null` *before*
`showSnackbar(msg)`. `status` is the effect key → recomposition cancels the
effect coroutine → `showSnackbar` is cancelled → the snackbar is removed before
it fades in. Result: validation errors, test-connection diagnostics (incl. the
Nextcloud guidance), "saved/deleted" confirmations and sync summaries are all
silent.
**Fix:** clear *after* the suspending call (`try { showSnackbar } finally { if (status == msg) status = null }`) or use a monotonically increasing event id / `Channel`. Add a Compose UI test asserting a snackbar node appears.

### P0-3. Changing an encrypted rule's passphrase can delete the last decryptable local copy
`ui/App.kt:1806-1814,1832-1843`; `sync/SyncEngine.kt:588-659`; `sync/Planner.kt:61-67`.
Records are not cleared when only the passphrase changes (`identityChanged`
excludes it). Old remote files stay encrypted with the old passphrase while the
device now only knows the new one. After `deleteAfterDays`, expiry sees the
ciphertext size unchanged, local fingerprint unchanged → deletes local
plaintext. Remote ciphertext is no longer decryptable unless the user
remembers the old passphrase; new uploads create a mixed-passphrase tree.
Also no UI warning that changing the passphrase makes existing remote files
unreadable on this device.
**Fix:** treat a new passphrase as a key-generation change: clear records/tombstones and warn/confirm explicitly. Consider a generation marker on records and refusing expiry deletes across generations.

### P0-4. UI rule mutations race a running sync: stale snapshot restores records / expiry runs after rule disabled
`sync/SyncEngine.kt:76-113,148-286,262`; `ui/App.kt:1659-1682,1832-1844,1512-1516`.
The engine loads state once under its private mutex; UI mutations do not take
that lock. Confirmed scenarios: rule deleted mid-run → engine finishes it,
deletes files/expiry, and saves the whole list including its old records →
**zombie records** forever; rule edited (folder/filters/encryption) mid-run →
UI-cleared records restored; rule disabled or `deleteAfterDays` set to 0
mid-run → engine still expiry-deletes; editing rule B while A runs restores B's
cleared records.
**Fix:** share one mutex with UI mutations, or save deltas per rule after reloading fresh state and drop records for rules that no longer exist/changed identity (e.g. `ruleGeneration` in rule + record); re-read rule enabled/deleteAfterDays right before each expiry delete.

### P0-5. Manual "Sync now" is owned by the Activity composition scope
`ui/App.kt:177-215`; `sync/SyncEngine.kt:76-113,262,89`.
Rotation/config change cancels `rememberCoroutineScope`; blocking OkHttp calls
finish but the first suspension (`saveSyncedFiles`/`addLog`) throws
`CancellationException`, which `runCatching` catches and then re-throws from
`addLog` — files transferred for that rule are not recorded/logged, remaining
rules skipped. Backgrounding exposes the run to process death (no service/FGS).
`busy` resets on recreation while the old thread may still hold the mutex, so
"Sync now" reports `skippedBusy`. Form save/test coroutines have the same
lifetime issue.
**Fix:** run manual sync as a `OneTimeWorkRequest` (unique `KEEP`) through the
same foreground worker, or an application-scoped controller/foreground service.
Rethrow `CancellationException` before `runCatching`; persist progress per
rule; observe WorkInfo/log state in the UI.

---

## 2. P1 — High severity (fix before calling release-grade / data-safe)

### Data safety
- **H2 Other-rule expiry guard wrong both ways** (`SyncEngine.kt:617-628`):
  two unrelated rules with the same relative filename (e.g. `IMG_0001.jpg` in
  `/Photos` and `/Documents`) block each other's expiry (feature silently
  broken); cross-tree records for the same physical doc (nested/opaque SAF) are
  missed, so one rule can delete a file another enabled rule still needs. Fix:
  canonical doc identity `(treeId, docId)` when path-like; skip tombstones;
  compare `relativePath` only within the same tree; use fresh rule state.
- **M1 Expiry may delete a directory** (`SyncEngine.kt:604-659`): `doc.delete()`
  has no `doc.isFile && name matches` guard; a 0-byte record whose URI now
  resolves to a folder (mtime 0) could recursively delete the folder.
- **Strict fingerprint caveat**: README "edited files are never deleted" is
  stronger than code — when the provider reports `lastModified()==0`, only size
  is checked. Reword docs; consider refusing expiry when mtime is 0.
- **M5 Engine/UI/file state races in UI**: `toggleEnabled` checks overlap
  against a stale snapshot; server delete uses snapshot; rule delete does two
  separate edits; `addLog` non-atomic; duplicate server profiles pointing to the
  same account aren't detected as overlap (`RuleOverlap` compares `profileId`
  only).
- **M6 Corrupt JSON silently decodes to empty** (`Store.kt:45-54`): no warning
  or backup before overwrite.
- **M7 Encryption toggle on populated rules**: disabling leaves remote
  `*.enc` files that are then listed/downloaded as opaque `.enc` duplicates;
  enabling on existing plaintext remote causes permanent conflicts/decrypt
  errors. Document/guard with warnings and a "fresh remote folder"
  recommendation; detect non-WDS2 files on encrypted rules as conflicts.
- **M9 Partial remote uploads** can later be downloaded as complete when the
  local file disappeared (server-dependent; document or verify via ETag).
- **M10 Encrypted upload changed during spool** records the stale listing
  `localSize/Modified` → expiry never deletes that file (safe but inconsistent).

### WebDAV / Nextcloud
- **F1 Basic auth uses ISO-8859-1** (`WebDavClient.kt:37`): OkHttp's
  `Credentials.basic(u,p)` defaults to ISO-8859-1 while Nextcloud/SabreDAV
  expects UTF-8 (RFC 7617 charset="UTF-8"). Non-ASCII passwords/usernames fail
  with 401 and can trip Nextcloud brute-force throttling. Fix:
  `Credentials.basic(username, password, Charsets.UTF_8)` + test.
- **F2 Raw-space Base URL breaks self-entry skip** (`WebDavClient.kt:262-266`):
  `URI("https://host/.../John Doe")` throws → basePath "" → self collection
  queued as child → recursive PROPFIND `/Photos/Photos/` 404 → rule always
  fails. Fix: derive decoded base path from OkHttp `HttpUrl`.
- **F3 Segment trimming corrupts whitespace names** (`WebDavPaths.kt:11-15`):
  `" a.txt"` downloads `a.txt` content under the wrong name (silent wrong
  content), uploads loop with 412, folders 404. Fix: never trim segment
  contents; trim only user-entered `remotePath` at save.
- **F4 HEAD 403 treated as "unsupported"** (`WebDavClient.kt:222`): silently
  skips upload verification. Only 405/501 should be Unsupported; 403 → Failed
  (optionally PROPFIND Depth 0 / Range fallback).
- **F5 PROPFIND parser ignores `propstat` status and self-closing tags**
  (`PropfindParser.kt:34-57`): an empty/self-closing property in a 404
  propstat can mask the real 200 propstat → size `-1` or folder classified as
  file; also numeric XML entities not decoded, path-absolute href query kept,
  namespace-unaware `contains("collection")`.
- **F6 Empty/partial 207 accepted as an empty folder** (`WebDavClient.kt:62-69,110-119`):
  tombstones pruned and all files re-uploaded. Require the parsed self-entry
  for the requested collection and a closing multistatus (or real XML parser).
- **F7 No Nextcloud chunked upload v2 / Range resume / retries**: large files
  fail with proxy/PHP limits (413/504) and restart from zero; 429/503/connection
  resets fail the rule immediately. Implement chunked v2 for Nextcloud/large
  files, Range resume, bounded retry honoring `Retry-After`; or document limits.
- **F8 Raw HTTP codes only** for 423 Locked, 429 throttled, 413/507 quota,
  503 maintenance, 401/403 during listing (which currently prints "not a WebDAV
  multistatus response (HTTP 401)"). Central `httpFailure(method, path, code, retryAfter)`.
  Persist more than the first 5 messages per rule.
- **F9 Malformed Base URL crashes Test connection** (`WebDavClient.kt:80-82`;
  `App.kt:1340-1341,1436`): `request()` is outside `try`; `https://` or bad port
  throws `IllegalArgumentException` in a `scope.launch` → crash. Validate with
  `toHttpUrlOrNull()`, reject userinfo/query/fragment, wrap UI call.
- **F10 `.enc` suffix stripped from folders too** (`SyncEngine.kt:341-343`):
  any folder named `*.enc` breaks encrypted rules. Apply only to files.
- **F16 MKCOL 405 blindly accepted** even when a *file* occupies the path;
  `collectionExists` accepts a Depth-0 response for a file; 401/403 probe
  treated as "not exists". **F17** `ensureCollection` is called per uploaded
  file → redundant MKCOL/PROPFIND storm.
- Low: GET forced-gzip not handled (F12); HEAD `Content-Encoding: identity`
  treated as encoded, HEAD missing Content-Length fails (F13); output stream
  leak if `openGet` throws (F14); hidden dotfiles undocumented (F18);
  `/remote.php/dav` root passes test connection (F20); 3xx diagnostics lack
  Location/https hint (F21); Nextcloud forbidden names `.part`/`.filepart`
  yield raw 400 (F22).

### Android platform & background
- **H1 Foreground promotion can fail silently** on Android 12+ background FGS
  restrictions, Android 15 `dataSync` 6 h/24 h budget, Android 16 job quota.
  WorkManager swallows `ForegroundServiceStartNotAllowedException` → run
  continues without FGS and is cut at the ~10 min job limit with no log.
  `setForeground` runs before the battery gate (notification flash on deferred
  runs), no `onStopped`/`stopReason` logging, no battery-optimisation exemption
  check/deep-link (REQUIREMENTS claims the app asks; it only shows text).
  Wrap `setForeground` in `try/catch`, evaluate battery first, log FGS/stop
  reasons, add onboarding button.
- **M4 POST_NOTIFICATIONS never requested** (hidden FGS notification on Android
  13+ fresh installs), no `contentIntent`, no completion/failure notification.
- **M2 UI state loaded once**, never refreshed on resume / DataStore flow →
  background sync results stay invisible until another UI action.
- **M3 DataStore failure can crash the UI** (no corruption handler / try-catch)
  and JSON decode runs on the main thread.
- **M5 SAF auto-renamed directories/files silently accepted**: directory
  `photos (1)` becomes untracked → duplicate downloads each run; `renameTo`
  returning true with an auto-renamed display name can record a derived URI of
  a pre-existing `a.txt` on case-insensitive providers (possible later expiry
  delete of the wrong file). Verify returned names; use the URI returned by
  rename; never guess.
- **M6 Copy-fallback download** writes directly to the real name; process death
  mid-copy leaves a truncated file under the final name (rename-unsupported
  providers only).
- **M7 SAF performance**: repeated full `listFiles()` per segment and per
  download (O(N²) provider calls).
- **M9 Worker retry semantics**: battery deferral retries drift the period
  phase; transient all-rule failures return `failure` → next attempt only
  after the full interval (up to 24 h). Consider bounded `Result.retry()` for
  transient errors.
- **M10 SAF grants**: taken at pick time and leaked on cancel/re-pick; READ|WRITE
  can fail on read-only providers (should fall back to READ and honour the
  returned grant flags); documented picker restrictions (storage root,
  `Download`) missing from UI/README.
- **M11** No launcher icon; `Theme.Material.NoActionBar` is the dark platform
  theme → dark splash/flash in light mode. **M12** `allowBackup=false` without
  `dataExtractionRules`/`fullBackupContent`.
- Rethrow `CancellationException` in `runAll` and `doWork` (M1).

### Security & cryptography
- **H1 Weak passphrase policy + PBKDF2 120k** (OWASP recommends ≥600k for
  PBKDF2-HMAC-SHA256): 1–2 character passphrases accepted; offline dictionary
  attack by a server/backup thief is cheap; per-file PBKDF2 cost multiplies for
  many small files. Enforce minimum length/strength, raise iterations, add a
  versioned header (WDS3) with kdfId/iterations/chunkSize while still
  decrypting WDS2.
- **H2 Shipping the debug-signed, debuggable APK**: the committed debug keystore
  is public, so anyone can sign an "update" for `com.webdavsync` that keeps the
  app UID and the AndroidKeyStore master key → decrypt/exfiltrate all stored
  server passwords and rule passphrases. Also `adb run-as` on debuggable builds
  exposes app-private DataStore. Create a private release keystore (secrets),
  ship a signed, minified, non-debuggable release APK from CI, assert
  `debuggable=false`, and rotate credentials if a debug APK was used with real
  secrets.
- **M1 Untrusted-server DoS**: the PROPFIND block regex is quadratic on
  adversarial input (`"<"*80_000` ≈ 21 s measured on JVM; 1 MB ≈ 50 min),
  `resp.body.string()` has no size cap (OOM), recursion/entries unbounded. Cap
  bodies (4–8 MB), cap depth/entries, replace regex with a pull parser (or
  bound the namespace prefix) + regression tests.
- **M2 Keystore decrypt failures mishandled**: after restore/key loss, "Test
  connection" decrypts to `""` → misleading 401; `trustedExistingKey` allows
  saving undecryptable ciphertext without testing; engine logs only technical
  exception text. Add `tryDecrypt` and explicit "re-enter password/passphrase"
  flows.
- Low: whiteout metadata/logs + D2D exclusion rules (L1); decrypt writes
  plaintext to temp before the trailing-bytes check; stale temp residue (L2);
  no HTTP→HTTPS redirect hint (L3); OkHttpClient per rule never evicted, no
  call timeout (L4); exact plaintext size leakage undocumented (L5);
  `PBEKeySpec` not cleared; `testedKey` string holds plaintext password (L7);
  no FLAG_SECURE (L8); URL userinfo/query accepted (L9); Keystore ciphertext
  not AAD-bound, unversioned, key creation not synchronized (L6); supply chain:
  actions tag-pinned, no wrapper checksum/verification metadata/Dependabot,
  OkHttp 4.12.0 old (CVE-2026-129482 not applicable — no CertificatePinner)
  (L12).

### UI/UX & accessibility
- **H2 Unsaved form drafts silently lost** on tab switch, adaptive branch
  change (600/840 dp) and Back (no confirmation). `rememberSaveable` does not
  survive leaving composition; no `SaveableStateHolder`; Settings draft uses
  `remember(settings)`. Hoist form ids above `BoxWithConstraints`, wrap
  destination in `SaveableStateHolder(screen.name)`, add discard confirm, make
  Settings draft saveable.
- **H3 Connection diagnostics only in a 4 s snackbar**, not inline (README says
  inline); inline OK row depends on remember-only `testedKey`. Hold test state
  (`Idle/Testing/Ok/Failed`) in `ServerForm`, render `WarningCard` under the
  URL field; add 2FA app-password hint as password supporting text.
- **M1/M2/M3/M18 Accessibility semantics**: All/Errors pills, delete-day and
  battery presets convey selection visually only (no `selected` semantics — use
  `FilterChip`/`SegmentedButton`); `SelectableRow` has two focus stops and no
  `Role.RadioButton` selected state; clickable Cards/Rows lack Button role
  (`Card(onClick)`); Log expand lacks affordance/expanded state, duplicate
  status icon description.
- **M4/M5/M6/M7 Font-scale/layout**: battery presets `Row` overflows at
  fontScale 2.0; StickyActionBar Cancel squeezed at large fonts/narrow widths;
  nav labels overflow at 2.0; EmptyState not scrollable; Logs FlowRow rows
  touch; `widthIn(max=760).fillMaxWidth` order wrong (content >760 dp on
  1060 dp+ windows).
- **M10/M11/M12** `busy` stuck if sync throws (no try/finally); mutating UI
  still active during sync; FolderForm fields editable during save; validation
  mostly snackbar-only; snackbar overlays StickyActionBar.
- **M13** Conflict-only runs labelled "Failed"/counted in Errors while summary
  says errors 0 → explicit outcome enum (`SUCCESS/CONFLICTS/ERROR`).
- **M14/M15/M16/M17** No launcher icon / dark platform splash / unused
  `app_name`; no `contentIntent`, no POST_NOTIFICATIONS request, no completion
  notification; no battery-optimisation settings button; Logs badge not
  announced & never acknowledged.
- Low: hero `BrandMark` invisible (primaryContainer on primaryContainer);
  light card separation 1.06:1; copy inconsistencies ("Add a server first
  (Servers tab)" on rail, "No server added", "reliable hourly runs", "inline");
  top bar shows tab name not form title; refresh icon means Sync now; IME Next
  on last field; `imePadding` double bottom gap; BackHandler no predictive
  back; ~all strings hardcoded.

### Tests, build, CI, release
- **A1 SyncEngine glue has zero direct tests** (expiry, tombstone bookkeeping,
  upload verification, temp/rename, shared records, single-flight, pruning).
  Refactor behind `LocalFs`/`RemoteFactory`/`SecretStore`/`Clock`/`SyncRepository`
  and add pure-JVM `SyncEngineTest` with fakes + MockWebServer.
- **A2 FileCrypto tests weak**: 19 broad `assertThrows(Exception)`, ineffective
  plaintext-absence assertion, no golden WDS2 fixture / header/magic check, no
  chunk-length tamper, no no-plaintext-on-tamper, no nonce/salt uniqueness.
- **A3 WebDavClientTest** broad exceptions; leftover MockWebServer responses not
  detected; 412/404/500 paths don't assert method/path/headers.
- **A4 PropfindParser** tests thin: no multi-propstat, no realistic Nextcloud
  fixture, no empty/self-closing length, no large/malicious XML, weak XXE test.
- **A5/A6** untested statuses (429/507/423), PUT/GET redirects, HEAD missing CL,
  exception diagnostics, exact Authorization, streaming; 405 semantics vs
  REQUIREMENTS; LiveWebDavTest env gating only URL (user/pass default),
  fragile cleanup, unasserted cleanup claim.
- **A7** no tests for Store/Models codec, KeystoreCrypto, SyncWorker,
  SyncScheduler, UI; dead `androidTestImplementation` runner.
- **B1 Kotlin compiler 2.2.10 vs resolved kotlin-stdlib 2.3.20** (via
  kotlinx-serialization-json 1.11.0) — align.
- **B2** no dependency verification / wrapper checksum / wrapper validation.
- **B3** CI never runs `assembleRelease`/R8; release unsigned.
- **B4** lint: 20 warnings + 1 hint not gated (MissingApplicationIcon,
  DataExtractionRules, UnusedResources app_name, UseKtx, OldTargetApi,
  GradleDependency/NewerVersionAvailable, AutoboxingStateCreation,
  ModifierParameter).
- **B5/D1** versionCode 1 / versionName 0.1.0 for both v0.1.0 and v0.1.1;
  footer shows 0.1.0. **D2** v0.1.1 notes claim MKCOL tolerance as new though it
  was already in v0.1.0; only Nextcloud guidance/diagnostics are new; CI does
  not run the 4 live tests (91 run, 4 skipped); v0.1.1 notes omit debug-signed
  caveat. **D3** no SHA256SUMS asset. **D4** tags remote-only/lightweight.
- **C1 GitHub default branch is the stale `feature/v1-webdav-sync`** (cb6bd4b,
  93 tests, old README); `main` has d192847. Set default branch to `main`, retire
  the stale branch, protect main.
- **C2** no tag-triggered release workflow/signing/checksum asset. **C3** no
  Gradle caching, actions tag-pinned (setup-java v4 deprecated). **C4** no
  test/lint report artifacts, no release smoke, no live-rclone job, no
  instrumented job.
- Docs: PLAN.md:189 says WebDavClientTest 17 (actual 26); TESTING.md:76 wrong
  test name; PLAN milestones 9/10 still ⏳; TESTING "needs a real device" frames
  testable logic as device-only and lists KeystoreCrypto as covered; README/
  BUILDING build-tools mismatch CI (36.0.0); README "inline" claim; README
  "edited files are never deleted" overclaim.

---

## 3. Verified correct (reviewers confirmed)

- **WDS2 crypto core**: per-chunk nonces `baseNonce||uint32BE(index)` with
  per-file random salt/key; AAD binds magic/index/plainLen/isLast; tag verified
  via `doFinal` before any plaintext write; terminal chunk + trailing-byte
  rejection; bounded chunk lengths; `encryptedSize()` exact at all boundaries;
  blank passphrase guard; wrong-passphrase message has no oracle.
- **Keystore**: AES-256-GCM, `setUserAuthenticationRequired(false)`, 12-byte
  Keystore IV, 128-bit tag, payload length guard; decrypt done on IO.
- **No secret logging**: no Log/println/logging interceptor; errors contain
  only codes/paths; Authorization never logged.
- **Redirects disabled** both HTTP/HTTPS → Basic header not leaked; 200 HTML /
  login pages rejected (207 + multistatus required); XXE not expanded.
- **If-None-Match honoured by Nextcloud/SabreDAV with 412**; fixed
  Content-Length streaming PUT (no chunked); MKCOL codes match SabreDAV (405
  existing, 409 missing parent, 403 forbidden, 400 invalid name).
- **Engine safety**: no remote file ever deleted by the engine; downloads
  temp→verify→rename with race guard; uploads HEAD-verified; `ExpiryDecision`
  pure function covers protected paths / remote-intact / other-rule /
  fingerprint; tombstones suppress re-download while remote size unchanged;
  encrypted tombstones compare ciphertext size; unknown sizes never conflict;
  hidden files skipped both sides; exact self-entry skip; shared record list.
- **UI theme**: all text/container pairs pass WCAG AA in light and dark
  (computed); colour never sole carrier for status; 48 dp targets; adaptive
  breakpoints; hoisted screen/busy/scope; non-secret fields saveable; passwords
  not saveable; server test gate snapshots values; destructive confirms;
  FolderForm scroll + sticky bar verified (not reproducible as "not
  scrollable").
- **Manifest**: minimal permissions, only launcher exported, FGS service merge
  + `FOREGROUND_SERVICE_DATA_SYNC` present (runtime type missing → P0-1 only).
- **WorkManager**: intervals/unique name/UPDATE/backoff/periodic reset
  semantics verified against 2.11.2 bytecode; battery gate sticky broadcast safe
  for targetSdk 36.
- **Repo hygiene**: no build dirs/APKs/secrets tracked; debug keystore
  intentionally public; release asset SHA matches notes; CI green on main.

---

## 4. Refinements needing an owner decision

1. **Insta-sync** is implemented as manual "Sync now", not real-time file
   watching (SAF has no reliable change events; MediaStore observer for
   DCIM/Pictures is ~0.5–1 day extra). Keep or extend?
2. **Default schedule** is manual-only (0) until the user saves Settings. OK,
   or default to e.g. 4 h Wi-Fi-only?
3. **Network gate** is global and binary (Wi-Fi/unmetered vs any network incl.
   mobile data); not per-rule or per-SSID. OK?
4. **Phone "sidebar"**: phone portrait shows the bottom NavigationBar; the
   permanent sidebar appears ≥840 dp and a rail at 600–839 dp. Keep adaptive
   Material 3, or add a hamburger modal drawer on phones too?
5. **Delete-after-sync**: local-only, remote never deleted, tombstones prevent
   re-download while remote size unchanged; uploaded files are removed from the
   phone after N days with the only copy on the server. Confirm.
6. **Battery % ignored while charging**; manual Sync now bypasses all gates.
7. **Encryption**: filenames/extensions visible, same passphrase on every
   device, no key exchange. Passphrase change / toggling encryption on existing
   rules needs a policy (block vs warn + clear records).
8. **Background-sync prerequisite**: if the device needs battery-optimisation
   exemption for FGS start, make "Unrestricted battery usage" an explicit
   onboarding step.

---

## 5. Recommended fix sequence

**Phase 1 — P0 blockers (small, high impact)**
1. `ForegroundInfo(..., FOREGROUND_SERVICE_TYPE_DATA_SYNC)` + test.
2. Snackbar effect fix (`status` cleared after `showSnackbar`) + Compose UI test.
3. Passphrase change: clear records/tombstones + confirm dialog.
4. Engine/UI mutation lock or per-rule delta save + fresh-state expiry re-check.
5. Manual Sync now via foreground `OneTimeWorkRequest` (or app-scoped controller);
   rethrow `CancellationException`.

**Phase 2 — P1 correctness/security/UX**
- Other-rule guard canonical identity; `doc.isFile` guard; expiry mtime policy.
- `Credentials.basic(..., UTF_8)`; HttpUrl base path; no segment trimming;
  HEAD 403 → Failed; propstat-200 parsing + self-entry requirement; `.enc`
  files only; malformed URL validation; `httpFailure` mapping; per-run dir
  cache; 405/`collectionExists` isCollection.
- PROPFIND body cap + linear parser; passphrase minimum length + PBKDF2 ≥600k
  with versioned header; `tryDecrypt` flows.
- Release signing via private keystore + CI release job; stop shipping debug APK
  with real credentials.
- FGS fallback logging, battery exemption button, POST_NOTIFICATIONS request,
  notification tap; DataStore corruption handler + Flow refresh; SAF rename /
  dir-name verification; FileChooser grant flags; cancellation rethrow.
- UI: SaveableStateHolder + hoisted form ids + discard confirm; inline test
  diagnostics; semantics (FilterChip, selectable rows, Card(onClick)); 2.0 font
  fixes; `widthIn(max=760).fillMaxWidth()`; busy try/finally; conflict outcome
  enum; launcher icon + DayNight theme + dataExtractionRules.

**Phase 3 — tests/CI/release**
- DI refactor + SyncEngine tests (expiry matrix, upload/download verify, temp
  handling, shared records, single-flight, pruning); FileCrypto golden vector +
  strict exceptions; MockWebServer request-count/exception tests; Nextcloud XML
  fixtures; Store codec tests; Robolectric Worker/Scheduler/UI tests; rclone
  live job in CI; assembleRelease smoke; wrapper validation + dependency
  verification + SHA-pinned actions + Gradle cache; reports + SHA256SUMS
  artifacts; tag-driven versionCode/Name and release workflow; fix default
  branch to main; docs corrections.

---

## 6. Source reports
Per-reviewer notes saved at `/tmp/opencode/webdav-sync-review-notes.md`.


---

## 7. Resolution status — v0.2.0 working tree (2026-12-26)

This tree addresses **all P0 findings and most P1 findings** in the v0.2.0
working tree (tests, lint clean, R8 release build verified). The remaining
P1/deferred items and second-round findings are listed below and in the
second review pass notes. Some UI/worker glue paths are review-verified or
on-device follow-ups, not JVM-unit-tested (see TESTING.md).

### P0 — all fixed

- **P0-1 (Android 14+ FGS crash):** `SyncWorker` now creates
  `ForegroundInfo` with `ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC` on
  API 29+ (and the type-less constructor on 26–28), catches
  `IllegalStateException`/`SecurityException` around `setForeground`, and
  checks battery before promoting the worker. Tests: `RulesAndWorkerTest`.
- **P0-2 (snackbar never shown):** `StatusEvent` pipeline clears the
  status after showing (with `finally`), keeps long messages visible
  longer; manual-sync results flow through `SyncViewModel` messages.
- **P0-3 (passphrase change deletes decryptable copy):** changing the
  passphrase/identity requires explicit confirmation and clears that
  rule's records atomically (`RuleIdentity`, `updateRulesAndSynced`);
  in-flight runs cannot resurrect records (`SyncEngineTest`).
- **P0-4 (UI mutations race running sync):** `Store` edits are atomic
  (`updateRulesAndSynced`, `updateProfiles`, `updateSynced`); the engine
  reloads fresh state per rule, merges records atomically, skips
  writing when a rule is edited/deleted/disabled mid-run, and re-checks
  fresh rule state before every expiry delete (see `SyncEngineTest`
  mid-run tests).
- **P0-5 (manual sync tied to Activity):** manual "Sync now" is a unique
  one-time foreground WorkManager job (`SyncViewModel`), surviving
  rotation/background/process death, with single-flight semantics in the
  engine.

### P1 — fixed (highlights)

- **Data safety:** corrupt JSON backed up + reported (`StateCodec`,
  `Store`); strict size+mtime fingerprint (both > 0); expiry requires a
  clean run, confirmed remote, known mtime, matching file at URI, rule
  still enabled and no other enabled rule needing the document; unique
  temp downloads + target-race abort + rename fallback; provider
  auto-rename abort; unknown local size spooling; duplicate logical remote
  names fail; stale temp sweep; rule identity / overlap checks include
  duplicate accounts.
- **WebDAV/Nextcloud:** UTF-8 Basic auth, URL validation/normalisation,
  redirect diagnostics (no auto-follow), 8 MiB body cap, linear-time
  PROPFIND parser with caps/status-awareness/self-entry requirement,
  explicit `HeadResult` (403 is failure, 405/501 unsupported, encoded or
  missing-length not trusted), MKCOL probe-before-405 and slash retry,
  explicit HTTP error mapping (401/403/404/409/413/423/429+Retry-After/
  503/507), GET rejects forced Content-Encoding, listing failures abort
  rules, shared OkHttp client.
- **Android platform:** API-guarded FGS type, battery gate before
  foreground, POST_NOTIFICATIONS request flow, storage-not-low
  constraint, battery-optimisation shortcut, completion notification
  channel + content intent, `FLAG_SECURE`, backup/data-extraction rules,
  adaptive launcher icon + themes.
- **Security/crypto:** WDS3 (600k PBKDF2, random base nonce,
  authenticated header) with legacy WDS2 decrypt, `PassphrasePolicy`,
  password/key zeroing, versioned Keystore blobs with context AAD and
  legacy fallback, clear unreadable-secret messages, release signing from
  secrets (never debug key), ProGuard rules, release R8 verified.
- **UI/UX/a11y:** snackbar fixed, FilterChip selected states, outcome-
  aware logs, unambiguous empty states, form discard guards, snapshot
  saves, read-only SAF picker warning + pending grant release, stored
  password unreadable flow, inline connection-test errors, duplicate
  account warning, atomic toggle/delete with fresh overlap check,
  large-font action bar stacking, 760 dp content width, IME/insets
  handling, per-rule health badges, inspector sheet, Logs search/filters,
  accessibility roles/state descriptions/live regions, animations.
- **Tests/build/CI/release:** 198 tests incl. 37 client + 41 engine tests
  and live suite; lint `abortOnError` + `warningsAsErrors`; Gradle wrapper
  checksum; SHA-pinned CI actions with wrapper validation/cache; live
  rclone job; tag-version consistency gate; signed release workflow with
  SHA256SUMS; dependabot; `.editorconfig`; CHANGELOG.

### Round 2 review fixes (second pass)

- Keystore legacy blobs whose random IV begins with the version byte 0x01
  now fall back to legacy layout on versioned-auth failure; framing logic
  covered by new JVM `KeystoreCryptoTest`.
- DataStore file corruption handler now writes a reset sentinel (so the
  "data was reset" warning is reachable) and copies the raw corrupt
  preferences file to `datastore/webdav_sync_corrupt_backup.preferences_pb`;
  a consistent single DataStore instance per process is used.
- PROPFIND hrefs are XML-unescaped exactly once (no double decoding of
  literal `&amp;lt;` / `&amp;#x2F;` names).
- Downloads are bounded while streaming: known sizes are capped at the
  listed size, unknown sizes at `MAX_UNKNOWN_REMOTE_BYTES` (512 MiB), so a
  misbehaving server cannot fill storage before the post-copy check.
- Legacy profiles with credentials embedded in `baseUrl` are migrated on
  `Store.load()` (username/password moved into proper fields, password
  encrypted with Keystore), and `WebDavClient` rejects userinfo URLs.
- FolderForm: newly picked grants are released only on deliberate discard
  (not on rotation or after save); local `saving` guard prevents double
  saves and disables inputs; persistent inline warning for read-only /
  non-persisted folder picks; Settings dirty guard now also covers system
  Back and keeps the apply dialog open with progress while saving;
  SyncViewModel completion message uses retained StateFlow (not lost during
  rotation); disabled rules no longer show "Syncing"; scrollable inspector
  tabs; snackbar lifted above sticky action bars; splash icon background
  contrast; accessibility labels/headings; Logs now uses attention strip,
  day groups and "Show older runs" pagination; blank CI secrets handled;
  `lintRelease` runs in CI; unused coroutines-test dependency and test
  tautologies removed; `dist/` ignored; live test `@After` guard fixed.

### Feature added after round 2: remote-folder picker

- `FolderForm` now has **Browse server folders** next to Remote directory:
  a dialog lists the selected server's folders (PROPFIND Depth 1), with
  breadcrumbs, per-folder search, retry / go-to-parent error recovery,
  inline **New folder here** (MKCOL via `ensureCollection`), and a confirm
  action (`Use this folder` / `Use account root`). Manual path entry stays.
  Pure helpers in `ui/RemoteFolderUi.kt` are covered by
  `RemoteFolderPickerTest` (breadcrumbs, parent, folder-name validation,
  subdirectory filtering/search/sorting).

### Round 3 verification fixes

- Known-size download cap now also has an absolute 8 GiB limit (rejects
  larger listed sizes before GET), preventing hostile `Long.MAX_VALUE`
  sizes from bypassing the bound; engine test added.
- Conditional record merge/expiry accepts fresh profiles and verifies the
  server account identity (URL/username) inside the store transaction, so
  changing a profile mid-run neither resurrects old-account records nor
  allows expiry deletion; two engine tests added.
- Cancellation during expiry persists both expiry tombstones and completed
  transfer records from the same run.
- Re-typing an unchanged passphrase on an existing rule reuses the existing
  ciphertext instead of resetting records/tombstones silently.
- Legacy profile migration runs inside a single DataStore edit over fresh
  profiles, aborts for a profile if password encryption fails (never drops
  the password), and sanitizes profiles for display before load migration
  completes. `store_reset` is acknowledged via a Dismiss action on Home
  rather than immediately, so the persistent warning is visible.
- P3 noted for later: UI busy state currently observes only the manual
  WorkManager job, not an in-progress scheduled background run.

### Still open / deferred

> Historical v0.2.0/early-v0.3 status. Several items below (resumable downloads,
> encrypted file/folder names and padding, conflict resolution UI, dependency
> verification metadata, range/crypto hardening) were delivered in
> v0.3.0–v0.5.0; see §8 and §9 (completed final review) for current status.

- On-device verification (SAF grant across reboot, WorkManager/Doze,
  AndroidKeyStore.provider encryption, UI at 360/600/840 dp, 200% font,
  dark mode) — no emulator/KVM on the build host. UI-only paths (snackbar
  pipeline, passphrase-change confirm, settings apply/discard dialogs,
  pending-grant disposal, WorkManager/FGS wiring) are review-verified only.
- Large-file hardening: Nextcloud chunked upload / Range resume / request
  retries are not implemented (plain PUT streams the whole object; a
  failed large upload restarts from zero). *Range resume and retries were
  added in v0.5.0; Nextcloud chunked upload remains intentionally not
  implemented.*
- Dependency verification metadata (`gradle/verification-metadata.xml`) is
  now committed and verified in local builds.
- SAF providers that cannot rename: copy fallback writes the verified temp
  content to the final name directly (a crash between copy and cleanup can
  leave a duplicate temp file; target race is still checked before promote).
- Guided Add-folder wizard, token/theme extraction and reduced-motion
  provider (Obiente-inspired, deferred); Settings dirty/apply guard and
  Logs attention/day-grouping were added in round 2.
- Interactive conflict resolution UI (deliberately not built; policy
  stays non-destructive).


---

## 8. v0.3.0 scope notes (2026-12-26)

Added: per-folder conditions (schedule/network/allowed Wi-Fi/roaming/charging/
battery/notifications), guided Add-folder wizard, labeled Folder cards
(Local Folder / Remote Folder / Sync Conditions), hidden files, encrypted
file names, conflict review dialog with sizes, Digest auth, pinned
self-signed certificates (TOFU fingerprint confirmation), transient retries
and upload recovery, appearance setting, storage summary, reduced motion,
theme tokens extraction, Compose previews, version catalog, background busy
state, searchable server picker, folder-card long-press actions, and the
remote-folder picker. No Nextcloud-specific protocols (no OAuth, no
provider chunked-upload endpoints); Nextcloud help text remains guidance.

Still open (v0.4.0 adds opt-in edit and deletion/rename propagation): resumable
Range/partial transfers, automatic conflict overwrite (explicit review
resolution is implemented in v0.3.1),
encrypted folder names / padding to hide approximate size, on-device
instrumented tests (host has no emulator/KVM), and dependency verification
metadata.

> These v0.3.0 open items were delivered in v0.4.0–v0.5.0; see §9 below
> for the current status.

---

## 9. v0.4.0–v0.5.0 review-round status (2026-12-26)

v0.4.0 added ETag baselines and opt-in edit/deletion propagation, explicit
conflict resolution (v0.3.1), keep-both conflict copies and conditional
download replacement. v0.5.0 added trash/retention, within-run Range-resume
downloads, WDS4 padded encryption, `wdsd1-` encrypted folder names, the
instrumented `androidTest` suite (compile-only in CI) and completed
dependency verification metadata.

> **Post-v0.5.0 update (v0.5.1 released 2026-12-28 at `727cb39`):** the ETag
> edit-propagation policy described below was conservative in released v0.5.0
> (an ETag mismatch always became a conflict). Post-v0.5.0 follow-ups
> `b82a138` remote-edit auto-download + safety, `1e4be0a` docs,
> `82b255e` weak-ETag GET response validation, `af0315e` content-hash
> baselines + weak-ETag safeguards, `880aa32` docs were released in v0.5.1
> at `727cb39`; PR #1 merged as `f3502ad` (CI green); PR #3 deferred. See
> §10–§11 for historical v0.5.1 review records; `feat/verify-contents`
> (merged locally as `8b8c050`) is §12. The v0.5.0 statements remain historical for
> that release; deletion propagation still blocks on an ETag mismatch.
> Remote-edit delta review complete (§10). Content-hash/weak-ETag hardening:
> 3 reviewers + delta safety verification complete — no P0 open, P1s fixed,
> P2 limitations documented; merged at `af0315e` (§11).

Findings raised in the independent review rounds on these features and
fixed in the tree (commit hashes in `git log v0.4.0..8d2e96c`):

- **Crypto P0 — WDS4 cleartext length leak**: the first WDS4 design exposed
  the exact plaintext length in the cleartext header. Fixed (`21e42be`):
  WDS4's header now carries no length/plaintext; the exact length is an
  authenticated encrypted payload prefix, padding is validated zero and
  length-bound, `MAX_PLAIN_SIZE` keeps padded ciphertext under the 8 GiB
  download cap. Covered by `FileCryptoTest` WDS4 tests and
  `EncryptedFoldersAndPaddingTest`.
- **Trash P0/P1s**: remote retention originally aged entries by server
  mtime (a just-trashed old file could be swept immediately) and the new
  rule flags were not wired through identity/codec/UI. Fixed (`7668cd0`,
  `111b230`, `8d2e96c`, `a9e9a61`): retention ages only entries with a
  valid UTC stamp embedded in the trash name (no mtime fallback; arbitrary
  non-engine files in `.wds-trash*` are left untouched), flags wired and in
  `RuleIdentity`, trash move failures are fail-safe, MOVE accepts only
  201/204 and is not retried, download-only rules never sweep remote trash,
  reserved names excluded, encrypted trash basenames hidden. Shared trash
  locations (same local tree or same profile+normalized remote root) use
  the maximum `trashRetentionDays` across enabled sibling rules; any `0`
  (keep forever) disables sweeping there. Exact local `.wds-trash` is
  excluded even with hidden files enabled.
- **Range P0/P1s**: wildcard `Content-Range` totals and weak/missing ETags
  on replace paths could splice/replace partial data; temp cleanup missed
  provider-renamed/decrypt-failure/cancellation paths. Fixed (`82471f1`,
  `fadae82`, `315ac1b`, `a9e9a61`): strong quoted ETag only as resume
  validator, strict 206 validation of start/end/total and response ETag
  (must match sent validator), 200 with `If-Match` requires present matching
  response ETag, wildcard total on unknown-size listing rejected, bounded
  attempts + caps (boundary tests in `DownloadCapTest`: exactly 8 GiB
  accepted at the pre-GET check, 8 GiB+1 rejected pre-GET, unknown-size
  512 MiB via 206 totals, within-cap works), ciphertext/plaintext two-temp
  cleanup in all exits. Covered by `DownloadResumeTest`, `DownloadCapTest`
  and `WebDavClientTest`.
- **ETag/MOVE hardening** (v0.5.0): changed remote ETag vs baseline blocked
  delete-propagation/replace as a conflict (post-v0.5.0 edit propagation
  supersedes the replace/conflict part for two-way/download-only rules when
  local is unchanged — see §10; delete propagation still blocks);
  conflict-copy restore is conditional where an ETag exists; MOVE success
  only 201/204. Final review
  (`a9e9a61`) filtered weak/non-strong ETags to null for all conditional
  PUT/GET/MOVE/DELETE paths (replace-upload falls back to trash+create,
  replace-download does a fresh GET, delete-propagation MOVE without
  If-Match, conflict resolution same); `If-Match` rejects wildcard `*`,
  whitespace/control/malformed values client-side.
- **Build/CI/tests**: `androidTest` suite added and compiled in CI
  (`759178b`); dependency verification metadata completed for fresh CI
  caches including aapt2/BOMs/androidTest artifacts (`e2ecd52`).
  Instrumented tests made safe (`5dad38c`): Keystore tests never delete a
  pre-existing production alias; Store tests skip on devices with existing
  app data and restore state.

### Final-tree review round (completed)

Three independent read-only reviewers (design/domain + security;
implementation/integration; tests/build/CI) reviewed the `8d2e96c` tree and
the version bump. All findings were fixed; **no P0 remains unfixed**.

Fix commits since `8d2e96c`:

- **`5dad38c` (instrumented-test safety)**: `KeystoreCryptoInstrumentedTest`
  snapshots production alias existence and deletes it only if the test
  created it; `StoreInstrumentedTest` skips (JUnit `Assume`) on any device
  with existing profiles/rules/records/logs/settings/reset warning/corrupt
  backup and restores the captured empty state on teardown.
- **`619ddbf` (UI copy/gating)**: accurate encryption, trash/replacement and
  padding warnings (padding may fall back to unpadded WDS3; conditional PUT
  in place vs trash fallback; disabling file hiding exposes `wds1-*` literal
  names and resets records; non-`.enc` remote files ignored/reported, not
  conflicts; folder root stays plaintext; legacy folders readable/reused);
  keep-both conflict copies switch only for two-way rules and is saved false
  on one-way rules; conflict review labels encrypted server sizes as
  encrypted on-wire sizes.
- **`315ac1b` (protocol/client)**: `ensureCollection` preserves segment
  whitespace (MKCOL for lead/trail-space folder names); new
  `RemoteStat` + `RemoteApi.stat`/`WebDavClient.stat` Depth-0 PROPFIND for
  post-upload baselines (null on non-207/malformed/collection/IO); strict
  conditional GET validation (206 with sent validator requires matching
  response ETag; 200 with `If-Match` requires present matching ETag);
  `If-Match` sanity rejects wildcard `*`/whitespace/control/malformed
  values; cap boundary tests (`DownloadCapTest`).
- **`a9e9a61` (engine/planner)**: post-upload ETag/mtime baselines from
  best-effort `stat` stored for upload/replace-upload/conflict-copy records
  (same-size remote edits conflict/never overwritten/never trashed in
  v0.5.0; post-v0.5.0 merged follow-up `b82a138` auto-downloads remote-only
  edits when local is unchanged and keeps both-changed/upload-only/unknown-local
  conflicts — see §10; if
  `stat` unavailable baseline stays null until the next listing merge);
  corrected one-way deletion propagation (upload-only: local deletion moves
  remote to trash, remote deletion leaves/re-uploads local; download-only:
  remote deletion moves local to trash, local deletion never mutates remote
  and does no `.wds-trash` MKCOL; two-way unchanged); weak/non-strong ETags
  filtered for conditionals; shared trash retention uses maximum days across
  enabled sibling rules sharing local tree or profile+normalized remote root
  with any `0` disabling sweeps; only engine-stamped trash entries swept (no
  mtime fallback); exact local `.wds-trash` excluded even with hidden files;
  keep-both restricted to two-way; cancellation checks in transfer/delete/
  conflict loops and completed records/removals persisted under
  `NonCancellable` before rethrow, with final merge before trash sweep;
  providers reporting temp size `-1` work by trusting counted bounded bytes
  (encrypted GCM/length verified); `resolveConflicts` takes run mutex
  non-blocking (fails fast if busy), KEEP_REMOTE works without
  profile/password, KEEP_LOCAL reports clear unreadable-secret errors, rule
  identity rechecked before record removal; folder-token validation limited
  to directories needed by visible planned uploads/replacements/two-way
  conflict copies (reusing legacy plaintext dirs), too-long planned upload
  fails before MKCOL/PUT; stream leaks fixed in trash/download copy
  fallbacks and conflict-copy creation; padding-skipped note logged per
  unpadded fallback upload; replace-existing downloads still require
  provider rename support (copy-promote fallback intentionally not
  implemented, clear error) — historical v0.5.0 note, superseded by Batch A
  copy-promote fallback in §13.
- **`FinalReviewFixesTest` (28)** and **`DownloadCapTest` (4)** added, plus
  expanded `WebDavClientTest` (62 total), `DownloadResumeTest` (40),
  `EncryptedFoldersAndPaddingTest` (29), `PlannerTest` (20); total 419
  tests (414 non-live + 5 live).

**Verified release checks (local):**

- Final local verification build with live rclone at `a9e9a61`
  (`/tmp/opencode/final-build.log`, `BUILD SUCCESSFUL`, `EXIT:0`,
  `:app:testDebugUnitTest :app:lintDebug :app:lintRelease :app:assembleDebug
  :app:assembleDebugAndroidTest`): 419 tests total, **418 passed + 1
  skipped, 0 failures/errors** (414 non-live all pass; 4/5 live pass, rclone
  precondition skip). Results in `app/build/test-results/testDebugUnitTest/
  TEST-*.xml`.
- Signed `assembleRelease` with the private release keystore passed;
  `apksigner verify --print-certs` shows V3 signer certificate DN
  `CN=WebDAV Sync, OU=Release, O=npnpatidar, L=India, ST=India, C=IN`,
  SHA-256 `b56f9df1b3e937f40c8194752ef3f06732666c7a6bb9a43b85595a5ad3aa948d`.
  No debug-key substitution; private key details are not recorded here.
- CI runs on pushed `8d2e96c` (`Build & Test`, including live-webdav) were
  green; v0.5.0 was subsequently released from `4649bfe` (tag `v0.5.0`).
  Post-v0.5.0 follow-ups `b82a138`, `1e4be0a`, `82b255e`, `af0315e`, `880aa32`
  were released in **v0.5.1 on 2026-12-28 at `727cb39`** (tag `v0.5.1`;
  468 tests; remote-edit delta review complete, §10; content-hash + weak-ETag
  hardening 3 reviews + delta verification complete, merged at `af0315e`,
  §11). PR #1 (setup-gradle SHA bump) merged as `f3502ad` (CI green); PR #3
  (Gradle wrapper + 10 deps) deferred. `feat/verify-contents` merged locally
  as `8b8c050` (§12).

**Remaining documented P2s / limitations (not fixed):**

- `WebDavClientTest` MockWebServer `takeRequest()` without a short timeout
  (test-only hardening).
- Release workflow least-privilege split (workflow-level `contents: write`
  not narrowed).
- Dependabot PR #1 (setup-gradle SHA bump) was merged as `f3502ad` (CI
  green); PR #3 (Gradle wrapper + 10 deps group; #2 wrapper-only bump was
  closed/superseded by #3) is **deferred**; regenerate
  `gradle/verification-metadata.xml` before ever merging PR #3.
- `v0.4.0` tag exists on origin without a GitHub release (predates metadata
  fix; leave tag alone).
- Cross-run resume not implemented; automatic newer-wins conflict policy not
  implemented; `androidTest` runs only on device/KVM; replace-existing
  downloads require provider rename support; post-upload `stat` unavailable
  leaves baseline unknown until next listing merge.

---

## 10. Post-v0.5.0 follow-up — edit-propagation ETag policy and safety fixes (historical; released in v0.5.1 at `727cb39`, 2026-12-28)

**Status:** merged at `b82a138` on top of released v0.5.0 commit `4649bfe`
(docs committed in `1e4be0a`; v0.5.1 version bumped in the release commit).
Follow-up review findings (P0 baseline refresh, P1 mid-sync replace guard,
unknown metadata P1, P2 test gaps) are **fixed**. **Delta review complete:** no
P0 remaining; the unknown-metadata keep-both edge P1 was fixed; P2 notes remain
documented below. Subsequent main commits: `82b255e` weak-ETag GET response
validation (3 new `WebDavClientTest` tests → 439 total) and `af0315e` content-hash
hardening (§11); pushed through `880aa32`, CI green `52070898662`. **v0.5.1
released 2026-12-28 at `727cb39`** (tag `v0.5.1`); PR #1 merged `f3502ad`
(CI green); PR #3 deferred. The `feat/verify-contents` branch is §12.

**Change:** with **Propagate edits** on, a baseline ETag mismatch (only when
both baseline and listing ETags are non-empty) is now folded into
`remoteChanged` alongside remote size/mtime change instead of immediately
forcing a conflict. In two-way and download-only rules, a remote-only edit
auto-downloads (`REPL↓`) when local is provably unchanged (known local size
≥ 0, both local mtimes > 0, same size and mtime): conditional GET with strong
ETag, strict response ETag validation, verified temp, old local moved to
`.wds-trash-*`, record baseline updated. Weak/missing ETags still
auto-download remote size/mtime edits via a fresh GET without
`If-Match`/`If-Range`.

**Rationale:** owner direction — remote edits are expected in two-way sync.
Treating every baseline ETag mismatch as a conflict left multi-device
two-way edits needing manual resolution even when the phone copy had not
changed; remote-only edits should propagate like remote size/mtime edits.

**Safety properties & fixed findings:**

- both-sides-changed still conflicts (keep-both conflict copies unchanged);
  upload-only remote-only edits still conflict (cannot download); download-only
  local-only edits remain conflicts and upload-only local-only edits still
  replace the upload; unknown local size or 0/unknown local mtime is a
  conservative conflict; transport 412 still stops without overwriting;
  weak/malformed ETags are never sent as `If-Match`; deletion propagation is
  unchanged — a changed remote ETag still blocks `deleteRemotes`/remote delete
  propagation; replace-download keeps the local trash backup/rename/restore
  safety path.
- **P0 baseline integrity (fixed):** failed or conflicted paths
  (`protectedPaths`: uploads/downloads/replace failures,
  `deleteRemotes`/`deleteLocals` failures, conflict paths, unresolved
  conflict-copy failures) keep their previous remote ETag/mtime baseline;
  `mergeRuleRecords` refreshes baselines only for non-protected existing
  records, while fresh successful transfer records still store new baselines.
  Result: failed auto-downloads retry next run; both-changed conflicts persist
  across runs instead of turning into overwrites; failed downloads after
  local deletion retry instead of becoming remote deletion.
- **P1 mid-sync local-edit safety (fixed):** before a replace download
  (`replaceDownloads` or keep-both canonical restore) backs up/promotes, it
  requires known local snapshot metadata (size ≥ 0, mtime > 0) and re-checks
  the local target against the planned snapshot (size and mtime). Unknown/
  unconfirmable metadata aborts before backup with "cannot confirm local file
  unchanged during download, kept existing"; a disappeared/changed target
  also aborts with an error. Either way it keeps the existing local file,
  creates no backup/trash, cleans temp, and leaves the record baseline
  unchanged (protected); applies to keep-both canonical restores on providers
  with unknown metadata. **Delta P1 fix:** unknown local metadata in keep-both
  canonical restore now aborts safely (previously the guard could be skipped
  when metadata was unknown).
- **Remaining P2 limitations:** coarse/same-size/same-mtime local edits with
  equal known size+mtime can still look unchanged to the planner (the old
  local copy is preserved in local `.wds-trash-*` when replaced); weak/missing
  ETag auto-download uses a fresh GET without `If-Match`/`If-Range`,
  so mid-download remote changes rely on response ETag/size validation and
  local snapshot protection rather than conditional GET; a narrow
  backup→promote TOCTOU window remains after the pre-backup snapshot check.
- **P2 test gaps (fixed):** changed weak ETag same-size remote edit via
  fresh GET, mtime-only remote change auto-download, unknown local size
  conservative conflict, same-size mtime-only local edit during replace
  download, and keep-both canonical restore with unknown local snapshot
  metadata (`keepBothCanonicalRestoreAbortsWhenLocalSnapshotMetadataUnknown`,
  unknown size and unknown mtime) are covered.

**Tests (historical `b82a138` stage; released v0.5.1 total was 468 — see §11; merged `8b8c050` is 500 — see §12):**
merged-tree results without live env (`TEST-*.xml`): **436 total
= 431 passed + 5 live skipped, 0 failures/errors** — 17 new tests vs v0.5.0:
`FinalReviewFixesTest` 28→42 (remote-only ETag edit auto-download in
two-way/download-only, upload-only conflict, both-changed same-size conflict,
second-device baseline update + third sync no-op, weak/missing ETag download
vs unknown-local-size/mtime conflict; **P0** failed replace-download keeps
old baseline and retries, both-changed conflict keeps baseline across runs,
failed download after local deletion keeps baseline then retries; **P1**
mid-sync local edits during replace-download/keep-both canonical restore
abort safely keeping existing local, no trash, temp cleaned, baseline
unchanged; `keepBothCanonicalRestoreAbortsWhenLocalSnapshotMetadataUnknown`
unknown size/mtime aborts before backup; `sameSizeMtimeOnlyLocalEditDuringReplaceDownloadAbortsSafely`;
**P2** changed weak ETag same-size remote edit downloads via fresh GET,
mtime-only remote change auto-downloads), `PlannerTest` 20→23 (ETag
mismatch mode/local-change matrix, unknown local size/mtime conservative
conflicts). Updated changed-ETag tests in `TrashTest` (38) and
`EncryptedFoldersAndPaddingTest` (29) now expect auto-download with old copy
trashed. Author reports `lintDebug` + `lintRelease` clean. Released v0.5.0
baseline was 419 total (414 non-live + 5 live; 418 passed + 1 skipped with
live rclone at `a9e9a61`).

---

## 11. Content-hash baselines and weak-ETag hardening (historical; merged at `af0315e`, released in v0.5.1 at `727cb39`)

**Status:** merged at commit `af0315e` on top of main `82b255e` (which follows
`b82a138`/`1e4be0a` on v0.5.0 `4649bfe`); pushed through `880aa32` with CI
`Build & Test` green `52070898662`; **released in v0.5.1 on 2026-12-28 at
`727cb39`** (tag `v0.5.1`; PR #1 merged `f3502ad` CI green; PR #3 deferred).
Three initial independent reviewers found
**no P0**; P1/P2 fixes applied (upload digest timing, expiry hash guard,
migrated hash same-run use, fail-closed stat/expectedEtag, malformed test parity,
tests). **Delta safety verification complete:** no P0; remaining P1 fixed —
`applyExpiry` now uses
`effectiveBaselineHash = record.localHash ?: migratedLocalHashes[relativePath]`
so legacy null-hash expired records edited in the same run after start-of-run
migration are kept (file+record, no tombstone/deletion, content-changed log)
while unchanged legacy still expires/deletes; P2 limitations documented below.
No P0 open. Subsequent changes for `verifyContents`, `BASELINE` records,
fail-closed download/PUT hashes and trash privacy are reviewed in §12.

**Changes:**

- **`localHash` content baselines:** `SyncedFileRecord.localHash: String?` is
  the SHA-256 hex of local plaintext content at sync. Stored on uploads (hash
  of bytes actually uploaded, computed during spool/encryption/request-body
  streaming), replace uploads, conflict-copy uploads, downloads (verified
  plaintext temp), replace downloads, and keep-both canonical downloads. Model
  + codec round-trip with legacy default null. One-time migration hashes
  legacy non-tombstone records only when recorded size+mtime strictly match
  current local (never overwrites a non-null hash; migrated hash is used in
  the same run); legacy null-hash records keep metadata fallback until
  migrated/transferred.
- **Replace-download pre-check:** compares current local hash against
  record/migrated hash; mismatch or unreadable local becomes a **late
  conflict** (both files preserved, no overwrite/trash, baseline retained;
  keep-both applies when enabled; repeats on later runs without keep-both).
  Legacy null-hash first replace is allowed by metadata and passes the runtime
  hash as expected snapshot.
- **Replace guard / keep-both hash confirmation:** `downloadFile` replace
  guard confirms content by hash match even when provider metadata is unknown
  (so keep-both canonical restore succeeds on unknown metadata when the hash
  matches); hash mismatch/unreadable aborts; without a hash the strict
  metadata guard (unknown metadata aborts) remains. No backup/trash is created
  on abort; temp cleaned; baseline protected.
- **Delete-local propagation hash guard:** if baseline hash (record or
  migrated) is present and current local hash differs/unreadable, local is
  kept, stale record removed, skip logged; next sync two-way/upload-only
  uploads local to restore remote; download-only leaves local untouched without
  remote mutation.
- **Delete-after-sync expiry hash guard:** uses
  `effectiveBaselineHash = record.localHash ?: migratedLocalHashes[relativePath]`;
  legacy null-hash expired records edited in the same run after start-of-run
  migration are kept (file+record, no tombstone/deletion, content-changed
  log); unchanged legacy still expires/deletes; edited/unreadable local file
  and record are kept (skip logged, may repeat on later runs); legacy null
  hash with no migrated hash keeps metadata-only expiry. Pre-existing
  same-size+mtime edit before migration remains an inherent legacy
  limitation.
- **Weak/missing ETag response validation (`expectedEtag`):** replace downloads
  (`replaceDownloads` + keep-both canonical restore) pass listing ETag as
  `expectedEtag` to GET; the real client (`82b255e`) requires compatible
  200/206 response ETag — strong exact comparison for strong tags, RFC 9110
  §8.8.3.2 weak comparison for weak tags (missing/mismatch/malformed expected
  → fail-safe error). Plain new downloads pass null and do not require a GET
  response ETag. Malformed listing ETag on replace downloads now fails closed
  (error, local/baseline preserved); servers listing weak ETag but
  omitting/altering it on GET fail replace downloads safely.
- **Pre-mutation Depth-0 `stat` re-probe:** when no strong ETag is available,
  replace-upload fallback (trash old + create-only PUT), delete-remote MOVE,
  and `resolveConflicts` KEEP_LOCAL MOVE re-probe remote via Depth-0 PROPFIND.
  Fail closed (no MOVE/PUT/trash) on null stat, malformed expected ETag,
  expected ETag missing/incompatible from stat, unknown/mismatched size, or
  known expected mtime missing/mismatched from stat. Strong-ETag paths continue
  using `If-Match`. Residual non-atomic race between stat and MOVE/PUT remains
  (trash preserves old copy); servers without working Depth-0 stat fail
  weak/no-ETag remote mutation/resolution paths safely.

**Remaining limitations (P2, documented at v0.5.1):** local-only same-size/same-mtime
edits with remote unchanged remain invisible to the planner when
`verifyContents` is off (destructive paths replace download, delete-locals,
expiry, keep-both restore are hash-guarded, but the local edit is not
proactively uploaded until metadata/remote change/transfer); legacy migration
can launder a pre-existing same-size+mtime edit into the baseline; v0.5.1
download-temp hash failure degraded to `localHash = null` and ambiguous PUT
recovery could record null hash (**fixed fail-closed in §12, merged at `8b8c050`**);
blank-ETag stat fallback is size-only when listing mtime is unknown; stat
re-probe non-atomic residual race; empty quoted ETags are rejected strictly;
replace downloads against weak server ETags require a compatible GET response
ETag; expiry hash keep-skip may repeat until resolved; narrow backup→promote
TOCTOU remains after the pre-backup snapshot check. §12 (`8b8c050`) adds opt-in
`verifyContents` + `propagateEdits` detection for extension-visible local files
and `BASELINE` records (one-time hash cost; `syncedAt = now` starts/resets expiry
timer).

**Tests:** merged-tree live-rclone verification at `af0315e` (`TEST-*.xml`):
`:app:testDebugUnitTest :app:lintDebug :app:lintRelease :app:assembleDebug
:app:assembleDebugAndroidTest --rerun-tasks` with `WEBDAV_TEST_URL`/`USER`/
`PASSWORD` against rclone was BUILD SUCCESSFUL — **468 total = 467 passed +
1 skipped, 0 failures/errors** across 25 suites (4/5 `LiveWebDavTest` pass;
1 rclone precondition skip), `lintDebug` + `lintRelease` clean. Without live
env (`/tmp/opencode/wt/hash-baseline` XML): **468 total = 463 passed + 5
skipped, 0 failures/errors**. +32 vs
the prior 436 docs baseline / +29 vs `82b255e` (+49 vs v0.5.0 419): new
`HashHardeningTest` 25 (including
`expiryUsesMigratedHashToCatchSameRunEditAndStillDeletesUnchangedLegacy`),
`ContentHashTest` 2, `WebDavClientTest` 65 (+3 from `82b255e`),
`FinalReviewFixesTest` 43, `WebDavUrlAndCodecTest` 10; `PlannerTest` 23,
`TrashTest` 38, `EncryptedFoldersAndPaddingTest` 29. Verified live at
`af0315e` (4/5 live pass, 1 rclone precondition skip), `lintDebug` +
`lintRelease` clean; without live env 463 passed + 5 skipped.

---

## 12. Verify contents, BASELINE records, fail-closed hashes and trash privacy (historical; merged locally at `8b8c050`, docs at `481b425`)

**Status (historical):** merged locally as **`8b8c050`** on top of `f3502ad`
(PR #1) and `727cb39` (released v0.5.1); docs at `481b425`. At that historical
stage version was `0.5.1`/8; these changes are now included in **v0.6.0
release prep** (2026-12-29). **Three reviewers found
no P0**; 3 initial reviewers + **delta verification complete: no P0/P1**
(P1/P2 fixes applied: verifyContents gating/scope, BASELINE records,
unreadable legacy double-open, pre-hash cancellation, test tightening).
**Merged-tree live-rclone verification passed at `8b8c050`**; remaining P2
notes documented below. No source/build/version/CI changes beyond `8b8c050`.
Superseded limits described here (replace rename support, no cross-run
resume) are addressed by Batch A/B in §13; earlier P2 notes remain where not
superseded.

**Changes reviewed:**

- **Opt-in `FolderRule.verifyContents`** (default false; detection-only; NOT
  in `RuleIdentity`; `StateCodec` legacy rules default false and round-trip
  true). UI switch **Verify file contents** disabled with helper "Requires
  Propagate edits", resets when propagation is off, saved as
  `verifyContents && propagateEdits`; chip/summary/inspector only when
  effective. Engine hashes only extension-visible local files each sync when
  `verifyContents && propagateEdits`; `Planner` extends `localChanged` only
  when both record and local hashes are non-null: two-way/upload-only →
  `replaceUploads`, download-only → conflict, both/changed → conflict; legacy
  null/unreadable metadata fallback. Hash read failure/null metadata falls
  back; verifyContents does not affect expiry/delete/keep-both guards (always
  hash-guarded separately). Cost: reads/hashes visible local files each sync
  (battery/IO). Limitation: legacy migration can still launder a pre-existing
  same-size+mtime edit on first run; verifyContents+propagateEdits does not
  fix that and requires Propagate edits.
- **BASELINE records**: engine creates `direction = "BASELINE"`
  `SyncedFileRecord` for both-present, previously unrecorded, visible,
  in-sync paths (no planned action, no conflict/protected path) using
  precomputed verify hash or one-time SHA-256 (skips unreadable). One-time
  hash cost even with verifyContents off. Closes ambiguous-PUT recovery
  one-shot (next run baselines instead of silent no-op) and pre-existing
  "created both sides same path/size never baselined" gap; baseline records
  trigger normal hash/ETag/expiry guards thereafter (`syncedAt = now`
  starts/resets delete-after-sync expiry timer for previously untracked
  matching files). Accepted P2 semantics: snapshots local/remote metadata +
  local hash without proving remote bytes equal local — a same-size
  create-both or post-ambiguous-recovery pair with differing bytes can be
  recorded as synced (later local deletion with deletion propagation could
  then move the remote copy to trash).
- **Fail-closed null-hash handling**: download temp hash failure aborts before
  backup/promote (`cannot verify content hash of downloaded <name>`), temp
  cleaned, old local/baseline preserved, no record. Ambiguous PUT recovery
  accepted only with captured uploaded-byte digest (digest from
  spool/encryption/RequestBody after full copy); missing digest throws
  (`cannot confirm uploaded content hash after recovery: <name>`) — next run
  creates a `BASELINE` record; no post-PUT live re-read. Residual caveat:
  spooled digest is computed before PUT, so recovery can still accept a
  pre-existing same-size object if the request never sent (digest present);
  recovery flow documented.
- **Trash privacy**: remote `.wds-trash/` basename hidden for ANY encrypted
  rule: `<stamp>-<token>` when `encryptFilenames` on; `<stamp>-<randomHex(8)>`
  (16 hex chars) when content-only or folder-name-only encryption; plaintext
  rules keep `<stamp>-<basename>`. Collision suffix/retention stamp parsing
  unchanged. Local `.wds-trash-<UTC>-<name>` siblings remain plaintext on
  device (documented local-only).
- **Cancellation/robustness**: pre-hash loop `ensureActive` per file;
  `ContentHash.sha256` optional per-chunk callback; unreadable legacy records
  not re-opened during migration.

**Tests (historical `8b8c050`):** **500 total = 499 passed + 1 skipped** with live rclone at
`8b8c050` (4/5 `LiveWebDavTest` pass, 1 rclone precondition skip), 0
failures/errors across **26 suites**; merged-tree `:app:testDebugUnitTest
:app:lintDebug :app:lintRelease :app:assembleDebug
:app:assembleDebugAndroidTest --rerun-tasks` with `WEBDAV_TEST_URL`/`USER`/
`PASSWORD` against rclone was BUILD SUCCESSFUL; without live env **495
non-live passed + 5 live skipped**, 0 failures. `VerifyContentsTest` 30 (was 19
at the 488 review pass), `ContentHashTest` 3 (was 2), `WebDavUrlAndCodecTest`
11 (was 10), `SyncEngineTest` 56, other suites unchanged from v0.5.1 468.
+32 vs v0.5.1: new `VerifyContentsTest` 30, `ContentHashTest` 2→3,
`WebDavUrlAndCodecTest` 10→11; +12 since the 488 review pass
(`VerifyContentsTest` 19→30, `WebDavUrlAndCodecTest` 10→11). `lintDebug` +
`lintRelease` clean.

**Remaining limitations (P2, documented):** verifyContents requires Propagate
edits, hashes only extension-visible local files, costs a read/hash of each
visible local file every sync, does not affect expiry/delete/keep-both guards
(always hash-guarded), and legacy null/unreadable hashes fall back to metadata;
legacy migration laundering of pre-existing same-size+mtime edits is not fixed.
BASELINE records hash unseen matching files once even when verifyContents is
off (`syncedAt = now` starts/resets delete-after-sync timer; unreadable local
skipped) and snapshot metadata + local hash without proving remote bytes equal
local — a same-size create-both or post-ambiguous-recovery pair with differing
bytes can be recorded as synced (later local deletion with deletion propagation
could move the remote copy to trash); accepted baseline consequence. Ambiguous
PUT recovery uses a pre-PUT spooled digest so a pre-existing same-size object
can still be accepted if the request was never sent. Remote trash basenames are
hidden under any encrypted rule, but local `.wds-trash-*` siblings remain
plaintext on device. Earlier v0.5.1 P2 limits remain unless superseded
(blank-ETag stat fallback size-only when listing mtime unknown, stat residual
race, strict empty quoted ETags, weak server ETag response requirement, expiry
skip repeat, backup→promote TOCTOU, no newer-wins policy; replace rename
support and no cross-run resume are superseded by Batch A in §13). Delta
verification complete: no P0/P1.

---

## 13. Batch A + Batch B review: replace copy-promote fallback, cross-run download resume, weak/missing ETag compatibility (historical; merged as `454036b` + `c0eba36` on `481b425`; released in v0.6.0 at `f4ce09a`, 2026-12-29)

**Status (historical release-prep snapshot; v0.6.0 was subsequently released 2026-12-29 at `f4ce09a`):** Batch A is merged as
**`454036b`** and Batch B + consolidated fixes as **`c0eba36`** on
`454036b`, both on top of `481b425`. The release-prep tree was `15ae7f8`
(`454036b` + `c0eba36` + docs, CI green `52446140010`); version `0.6.0`/9
(tag `v0.6.0` at `f4ce09a`); prior v0.5.1 released 2026-12-28 at `727cb39`;
PR #1 merged `f3502ad`, PR #3 deferred. **Review status:
Batch A 3 reviewers + Batch B 3 reviewers complete; consolidated fixes
applied; delta verification complete: no P0/P1** (only P2 test-coverage notes:
no direct cancel inside `moveLocalToTrash` copy-drain test, `resolveConflicts`
success-log listing diagnostic note not directly tested, pre-existing
blank-ETag mtime-unknown size-only fallback; code correct by inspection).
**Merged-tree live-rclone verification passed at `c0eba36`**: BUILD SUCCESSFUL
(`:app:testDebugUnitTest :app:lintDebug :app:lintRelease :app:assembleDebug
:app:assembleDebugAndroidTest --rerun-tasks` + rclone env), **557 total = 556
passed + 1 skipped, 0 failures, 29 suites** (4/5 `LiveWebDavTest` pass, 1
rclone precondition skip); without live env **557 total = 552 non-live passed
+ 5 `LiveWebDavTest` skipped, 0 failures/errors across 29 suites**; lint debug
+ release clean (6 pre-existing hints). Deltas: +89 vs released v0.5.1 (468);
+57 vs `481b425` (500): new `CrossRunResumeTest` 30, `ReplaceFallbackTest` 9,
`WeakCompatTest` 17, `WebDavUrlAndCodecTest` 11→12; `ContentHashTest` 3 and
`VerifyContentsTest` 30 unchanged. Per-suite counts: `CrossRunResumeTest` 30,
`ReplaceFallbackTest` 9, `WeakCompatTest` 17, `WebDavUrlAndCodecTest` 12,
`ContentHashTest` 3, `VerifyContentsTest` 30, `HashHardeningTest` 25,
`DownloadResumeTest` 40, `TrashTest` 38, `EncryptedFoldersAndPaddingTest` 29,
`SyncEngineTest` 56, `WebDavClientTest` 65, `FinalReviewFixesTest` 43,
`PlannerTest` 23, `LiveWebDavTest` 5 skipped, others unchanged.

**Batch A — replace-existing copy-promote fallback (`454036b`):**
- Backup of existing local via move-to-local-trash with verified copy
  fallback (source size known; source/copy SHA-256 verified before deleting
  original; unknown-size backup still fails closed). Promote temp via normal
  rename or verified copy into `baseName` (name/size/hash checks). Failure
  deletes only the created target; restores backup by rename or verified
  copy-back (inside `NonCancellable` when cancellation interrupts), else old
  copy stays safely in local trash with name in message. Non-atomic crash
  window documented: kill mid-copy can leave partial target + backup in trash;
  next sync handles/recover manually. Local trash copy fallback now
  hash-verifies source/copy before deleting the original.

**Batch A — cross-run download resume (`454036b`):**
- Eligible only with strong quoted ETag + known listing size ≥ 0; weak/missing
  ETag or unknown size → within-run resume only, no sidecar. Key = first 32 hex
  (128-bit) of SHA-256(`ruleId\nrelativePath\nremotePath`); stable hidden files
  `.wds-part-<key>` + `.wds-resume-<key>` in target folder. Sidecar strict v1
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

**Batch B — weak/missing ETag compatibility + diagnostics (`c0eba36` on `454036b`):**
- `allowWeakServerEtags` default false, NOT a `RuleIdentity` field, legacy JSON
  default false, round-trips true; UI switch **Allow weak/missing ETag
  servers** with warning subtitle, folder summary, chip **Weak ETag
  compatibility**, inspector row. Default fail-closed unchanged:
  `verifyRemoteUnchangedBeforeMutation` returns Confirmed/Changed/Unconfirmable;
  definite size/mtime mismatches evaluated FIRST and always Changed (even
  compat on; malformed/missing/weak ETag never masks a definite change; weak
  ETag match never overrides explicit size/mtime mismatch default or weak
  mode); Changed always aborts for replaceUploads no-strong-ETag fallback,
  deleteRemotes, resolveConflicts KEEP_LOCAL (no MOVE/PUT/trash; record/remote
  preserved). Unconfirmable (null stat/stat exception/unknown size/missing
  mtime/missing or malformed stat ETag/malformed expected ETag) fails closed by
  default with reason + capability hint ("enable 'Allow weak/missing ETag
  servers' …"); with flag on proceeds through existing trash-backed paths
  (remote MOVE/create; old copies in trash subject to trash retention default
  30 / 0 forever) and logs compatibility note with reason (`weak-server
  compatibility used for <action> on <path> (<reason>)`).
- Replace downloads + keep-both canonical restore expected ETag: strong listing
  ETag always passed/strong-validated + If-Match/If-Range in both modes;
  default weak listing ETag passed as expectedEtag and weak-validated per RFC
  9110; missing listing ETag already null; malformed listing ETag fails closed
  before GET in default mode; with flag on weak/missing/malformed/unusable
  listing ETag passes `expectedEtag = null` with compat note (local
  snapshot/hash guard, verified temp, local trash backup still active). Plain
  new downloads always expectedEtag null. Cross-run resume remains strong-ETag
  only even with compat flag on.
- Diagnostics: once-per-listing note when files exist, propagation enabled,
  compat off, and any listing ETag is weak/missing/unusable ("server returns
  weak/missing/unusable ETags; replace/delete propagation … may stop safely
  until 'Allow weak/missing ETag servers' is enabled"); resolveConflicts
  surfaces listing diagnostic notes and compat notes in failure IOException +
  logs success compat note as success log entry.
- Compat residual risks: stat exceptions/timeouts or missing metadata proceed
  only when opted in; trash retention window limits recovery of
  replaced/deleted copies; stat→MOVE/PUT non-atomic race remains; malformed
  listing ETag treated as no ETag only in compat mode; trash-backed paths
  still preserve old copies in trash.

**Review findings and consolidated fixes:**
- **Batch A:** 3 independent reviewers found **no P0**. P1 fixes applied:
  local children listing errors no longer swallowed into empty listing (fail
  run without deleteRemotes/trash); remote `.wds-resume-*` reserved/filtered;
  stable temp/sidecar MIME uses octet-stream extensionless-safe names; backup
  copy fallback hashes source/copy before deleting original; sidecar parser
  strict (all four required keys, no duplicates/unknowns, ≤1024 bytes, strict
  size/base64url/enc validation); complete adopted temp promotes without GET;
  resume key is 128-bit path-isolated. Consolidated fixes applied; delta
  verification complete: no P0/P1 (P2 test-coverage notes only: no direct
  cancel inside `moveLocalToTrash` copy-drain test, `resolveConflicts`
  success-log listing diagnostic note not directly tested, pre-existing
  blank-ETag mtime-unknown size-only fallback; code correct by inspection).
- **Batch B:** 3 independent reviewers found design P0/P1 classification issues
  (fixed: definite size/mtime mismatches first/always abort, strong-ETag
  strictness with compat on) and diagnostic issues (fixed: once-per-listing
  listing diagnostic, `resolveConflicts` note surfacing in failure IOException
  and success log); consolidated fixes applied; delta verification complete:
  no P0/P1 (same P2 test-coverage notes only; code correct by inspection).
- **Tests (historical release-prep snapshot; released in v0.6.0 at `f4ce09a`):** **merged-tree live-rclone
  verification passed at `c0eba36`**: **557 total = 556 passed + 1 skipped,
  0 failures, 29 suites** (4/5 `LiveWebDavTest` pass, 1 rclone precondition
  skip); without live env **552 non-live passed + 5 live skipped**, 0
  failures/errors, 29 suites; lint debug + release clean (6 pre-existing
  hints).

**Remaining limitations / P2 notes:** delta verification complete no P0/P1
with P2 test-coverage notes only (no direct cancel inside `moveLocalToTrash`
copy-drain test, `resolveConflicts` success-log listing diagnostic note not
directly tested, pre-existing blank-ETag mtime-unknown size-only fallback; code
correct by inspection); unencrypted partial plaintext may persist locally up to
7 days; copy-promote has a non-atomic crash window (kill mid-copy can leave
partial target + backup in trash; manual/next-sync recovery); unknown-size
backup copy fallback fails closed; weak-compat residual stat/metadata/trash
retention/malformed-ETag risks proceed only on explicit opt-in; cross-run
resume is strong-ETag + known-size only (no upload resume/generic chunking);
local `.wds-trash-*` siblings stay plaintext on device; earlier `8b8c050`
verify-contents/BASELINE/laundering P2s and older v0.5.1 P2s remain unless
superseded (backup→promote TOCTOU, expiry skip repeat, etc.); no newer-wins
policy.

---

## 14. v0.7 Phase 1 review: capability probe/report/health UI, TLS/CA/client certs, proxy, transport controls, status/encoding hardening (historical; merged locally as `5f4442a` + `68dbb61` + `95416d5` on `2ea53d1`, docs `677c09f`, 2026-12-29; superseded as current by §15)

**Status (historical):** Phase 1 was merged into local main — `5f4442a`
(Phase 1a protocol core), `68dbb61` (Phase 1b TLS/proxy/capability UI), and
`95416d5` (review fixes) on plan commit `2ea53d1`; Phase 1 docs were committed
at `677c09f` (pushed, CI green). At Phase 1 merge time `origin/main` was still
`2ea53d1`; Phase 2 (§15 historical) followed on `677c09f`, Phase 3 (§§16–18 historical) followed on `4f91d4c`/`e23e95e`, and historical Phase 3c (§19) followed at `d629a1c`/docs `f74e841`; current local HEAD is Phase 7 (§§27–28) at `81f8535` with `origin/main` `e83ac33` pending docs commit/push/CI. Version is still `0.6.0`/9 and `v0.7.0`
release is pending owner. **Review status: Phase 1a 3 independent reviewers +
Phase 1b 3 independent reviewers complete (6 total); review fixes applied in
`95416d5`; delta verification complete: no P0/P1, only P2 notes documented**
(legacy message fallback missing 507 code; direct-`<prop>` responses without
status line tolerated; capability report dropped on edit-and-revert;
cert-chain ordering edge; P12 base64 fingerprint/encode main-thread work).
**Live-rclone verification on Phase 1 main completed at that time: BUILD
SUCCESSFUL —
631 total = 630 passed + 1 skipped, 0 failures, 34 suites** (4/5
`LiveWebDavTest` pass, 1 rclone precondition skip; `/tmp/opencode/
v07-merge-live.log`, `EXIT:0`); without live env **631 total = 626 non-live
passed + 5 `LiveWebDavTest` skipped, 0 failures**; `lintDebug` + `lintRelease`
clean; `assembleDebug` + `assembleDebugAndroidTest` compiled. Deltas vs
released v0.6.0 (557, 29 suites): +74 tests across 5 new suites and 3
expanded suites — new `ServerCapabilitiesTest` 10,
`WebDavTransportAndStatusTest` 11, `TlsProxyTest` 15, `Phase1bFixesTest` 17,
`ServerSettingsUiHelpersTest` 9; `PropfindParserTest` 15→18,
`WebDavPathsTest` 4→9, `WebDavUrlAndCodecTest` 12→16.

**Scope delivered (DAV-01/UX-06 partial-done-with-limits, DAV-03 Done-with-
limits, DAV-05 Done-with-limits, DAV-06 Done-with-limits, DAV-10 Partial,
DAV-12 Done, DAV-13 Partial, SEC-05 Partial/Done-with-limits):**
- **Capability probe/report/UI (DAV-01, UX-06, `5f4442a`/`68dbb61`):**
  `WebDavClient.probeCapabilities` + `ServerCapabilities` from OPTIONS and root
  Depth-0 PROPFIND (Depth-1 fallback): DAV classes, allowed methods,
  Server/MS-Author-Via, Depth-0/1 support, ETag presence/strength,
  `supported-report-set`/sync-collection advertisement, LOCK/COPY/MOVE/MKCOL/
  DELETE/PUT flags, quota available/used, self-entry reports, notes/errors;
  conservative defaults, never throws on HTTP/network/malformed responses.
  `ServerSettingsUi` summary/recommendations/report lines/form validation;
  report tied to config fingerprint, persisted only on committed save, stale
  reports cleared. Limits: no deep csync/checksum/partial-PUT probe; no
  capability report copy/share; sync-collection advertised-only; DAV-13
  recommendations only (no automatic fallbacks/presets).
- **TLS/cert management (DAV-03, SEC-05, `5f4442a`/`68dbb61`):** custom CA PEM
  import (validated, added to system trust; pinned leaf takes precedence),
  PKCS#12 client cert encrypted in Keystore with metadata/removal UI and
  confirmations, expired/future pinned certs rejected, pin validated as 64 hex,
  hostname verification always on, unreadable-secret guidance, cert parsing off
  main thread/debounced, Trust-server-certificate fetch supports proxy/mTLS/
  transport (temporarily disables trust/hostname only to show fingerprint; sends
  no server credentials). Limits: TLS version hints absent; PKCS12 device-bound
  re-import after restore/device change; no automated expiry warning/rotation.
- **Proxy (DAV-05, `5f4442a`/`68dbb61`):** per-profile HTTP/SOCKS proxy wired
  through shared `WebDavClientConfig` to all calls/test/probe/picker; HTTP Basic
  407 proxy auth via OkHttp proxy authenticator; proxy password encrypted in
  Keystore; clearing username clears password; validation. Limits: per-profile
  only (no global proxy/PAC); SOCKS credentials stored but unsupported by
  OkHttp; HTTP Basic proxy auth only.
- **Transport controls (DAV-06, `5f4442a`):** per-profile connect/read/write
  timeouts 1..600 s (default 15/120/120), `maxRequestAttempts` 1..10 default 2
  (1 = no retry; legacy `retryCount` migration), HTTP/2 toggle, `Expect:
  100-continue` on PUT with 417 retry-once without Expect, HTTPS-only validated
  before client/TLS/proxy/key construction, injected OkHttp timeout preservation
  and forced no-redirect. Limits: no keep-alive tuning; ignored Expect waits up
  to read timeout; automatic retry sleep capped 2 s.
- **Status/encoding hardening (DAV-10, DAV-12, `5f4442a`/`95416d5`):**
  HTTP-date Retry-After strict GMT/UTC/ISO-Z, strict 207 multistatus for
  MOVE/DELETE/PUT/putReplace/deleteRemoteConditional with capped failure detail
  (10 failures/4096 chars), strict status parsing for listings/root capability,
  413/423/424/507/417/429 messages, upload ambiguity treats 207/507/all 4xx
  except 408 as explicit; locale-independent percent encoding, path/Unicode/
  whitespace/traversal/no-double-encoding tests. Remaining DAV-10: `If`
  header/lock tokens, COPY 207, `If-Unmodified-Since`, global 429 backoff;
  live cross-server/fuzz matrix remains QA-02/QA-04.
- **Shared wiring/review fixes (`95416d5`):**
  `WebDavClientConfig.fromProfile`/`WebDavClient.fromProfile` used by engine,
  connection test, probe and picker; form save preserves all fields; capability
  report tied to config fingerprint and persisted only on committed save; cert
  parsing off main thread/debounced; FlowRow large-font fixes. New main files
  `ProfileSecrets.kt`, `ProxyConfig.kt`, `WebDavClientConfig.kt`,
  `ServerSettingsUi.kt`, `ServerCapabilities.kt`, `RetryAfter.kt`; test-only TLS
  fixtures under `app/src/test/resources/tls/` (RSA-2048/SHA-256 CA/server/
  client incl. expired/future fixtures; passwords `serverpass`/`clientpass`;
  valid to 2036; not packaged). Review-fix highlights covered by
  `Phase1bFixesTest`: mixed propstat failure reasons, malformed/missing
  href/status rejection, 207 message sanitization/caps, capability header
  merge only successful/405, strict ETag strength, conservative root probe,
  strict HTTP-date parser, Expect 417 retry-once preserving create-only,
  explicit 207/507/4xx upload failures, injected timeout/no-redirect, profile
  clamping, strict status lines, failure detail caps, HTTPS/embedded-credential
  validation before TLS/proxy/key material.

**Review findings:** Phase 1a 3 reviewers + Phase 1b 3 reviewers reviewed the
domain/security/protocol/UI changes; findings fixed in `95416d5` (TLS/proxy/
capability report/transport hardening, parser/status strictness, UI/form
wiring). **Delta verification is complete: no P0/P1; only P2 notes
documented:** legacy message fallback missing 507 code; direct-`<prop>`
responses without status line tolerated; capability report dropped on
edit-and-revert; cert-chain ordering edge; P12 base64 fingerprint/encode
main-thread work.

**Remaining P2/test gaps / limits:** delta verification complete: no P0/P1,
with P2 notes documented (legacy message fallback missing 507 code;
direct-`<prop>` responses without status line tolerated; capability report
dropped on edit-and-revert; cert-chain ordering edge; P12 base64
fingerprint/encode main-thread work); no real-device
verification of Keystore/PKCS#12 import/restore re-import, TLS trust/CA/mTLS,
proxy/SOCKS, or UI rendering/copy/share; TLS version hints, keep-alive tuning,
automated cert expiry warning/rotation, capability copy/share, deep
csync/checksum/partial-PUT probe absent; SOCKS auth unsupported by OkHttp; HTTP
Basic proxy auth only; per-profile proxy only; custom CA added to system trust;
hostname verification always on; ignored Expect waits up to read timeout; retry
sleep capped 2 s; `If`/lock tokens, COPY 207, `If-Unmodified-Since`, global 429
backoff not implemented; DAV-13 recommendations only; live cross-server/fuzz
matrix QA-02/QA-04 pending. Prior v0.6.0 §13 P2s/limitations remain unless
superseded.


---

## 15. v0.7 Phase 2 review: advanced filters, filter editor/tester, rule templates and rule health (historical; merged as `53c2e5b` backend + `e505a24` UI/templates/health + `d772c00` backend fixes + `5a27d4d` UI/worker fixes + `64d5a2e` final review fixes on Phase 1 docs commit `677c09f`, docs `3b8c3c8`, 2026-12-30; superseded as current by §§16–18)

**Status (historical):** **Phase 2 merged into local main** — `53c2e5b`
(advanced file filters backend), `e505a24` (filter UI, templates, rule
health), `d772c00` (backend review fixes), `5a27d4d` (UI/worker review fixes)
and `64d5a2e` (final review fixes) on Phase 1 docs commit `677c09f` (Phase 1
code `5f4442a` + `68dbb61` + `95416d5` on `2ea53d1`; §14 historical).
**At Phase 2 time `origin/main` was still `677c09f`** until Phase 2 docs push
(later `3b8c3c8`); Phase 3 (§§16–18 historical) followed at `4f91d4c`/`e23e95e`,
and historical Phase 3c (§19) followed at `d629a1c`/docs `f74e841`; current
local HEAD is Phase 4b (§§22–23) at `198d28e` with `origin/main` `ffc8d1e`
pending docs commit/push/CI; version is still `0.6.0`/9 and `v0.7.0` release
is pending owner. **Review status:** Phase 2a backend 3 independent reviewers +
Phase 2b UI 3 independent reviewers complete (no P0; P1s fixed in `d772c00`,
`5a27d4d`, `64d5a2e`); two delta reviews (backend/UI) found P1s fixed in
`64d5a2e` (`resolveConflicts` fresh local metadata, deferred-log scheduling);
**a focused final delta verification of `64d5a2e` is complete: no P0/P1** (P2
notes: DEFERRED log volume on persistent deferrals — up to `MAX_DEFERRALS`
retries per period, 30-min backoff, deliberate trade-off, could rotate the
200-entry log cap; pre-existing manual/global scheduling edge now reflected in
UI wording, KDoc at `SyncPresentation.kt:304-305` slightly broader than the
global branch — known note; no other issues), and **live-rclone verification
on main (`64d5a2e`) passed** (`/tmp/opencode/v07-filters-final-live.log`,
`EXIT:0`): **709 total = 708 passed + 1 rclone skip, 0 failures/errors, 37
suites**. At final worktree `/tmp/opencode/wt/v07-filters-final` (`64d5a2e`):
**709 total = 704 non-live passed + 5 `LiveWebDavTest` skipped, 0 failures, 37
suites**; lint debug+release clean; debug+androidTest APKs built.

**Scope delivered (RULE-01/RULE-04 Done-with-limits, RULE-03 Done-with-limits,
RULE-06 Partial/Done-with-limits, UX-07 Partial, UX-11 Partial):**
- **Advanced filters backend (RULE-01/RULE-04, `53c2e5b`/`d772c00`/`64d5a2e`):**
  eight new `FolderRule` fields (`includePatterns`, `excludePatterns`,
  `includeRegex`, `excludeRegex`, `minFileSizeBytes`, `maxFileSizeBytes`,
  `modifiedAfterEpochMs`, `modifiedBeforeEpochMs`) + pure `FileFilter.kt`.
  Glob `*`/`?` within a segment, `**` crosses `/` with DOTALL and
  consecutive-star run collapse, `**/` matches zero+ directories, slashless
  patterns match basename at any depth, leading `/` stripped, whitespace
  significant, case-sensitive; regex Java whole-path `matches()` DOTALL;
  pattern/regex length 256 and 100 glob patterns/list; validation rejects
  blank/oversized/invalid regex/negative or inverted bounds; deterministic
  per-match char-access budget `MAX_MATCH_STEPS = 100_000` fails closed
  (include budget-exceeded does not match; exclude budget-exceeded is treated
  as excluded) — not a hard timeout/no absolute ReDoS guarantee. Bounds
  inclusive; unknown size `<0`/mtime `<=0` fails active bounds; file paths
  only (not directories); AND across categories, OR includes, excludes win.
  `Planner` symmetric enforcement before all plan categories: unencrypted both
  present sides must pass each side's own metadata; encrypted rules use local
  plaintext when a local copy exists (remote wire size/server mtime ignored),
  remote-only skips bounds until downloaded/local. Hidden records fully inert
  (no hash migration/pre-hash/baseline refresh/expiry; no deletion of filtered
  files); filtered paths untouched. Conflict copies created/uploaded only if
  pass current path+local metadata filters else unresolved conflict with note;
  `resolveConflicts` validates current filter, uses fresh local metadata for
  KEEP_LOCAL/safety for KEEP_REMOTE, leaves filtered paths untouched with
  failure log; invalid filters pre-validated before network/record mutation.
  `RuleIdentity` includes all fields (glob lists normalized sorted/deduped
  order-insensitive; regex/whitespace verbatim; blank patterns preserved);
  changes clear records; `EngineRules.recordBelongsToRule` checks path
  filters; metadata-filtered records stay inert even if remote changes while
  hidden and re-visible conflict detected. Overlap stays conservative for
  advanced filters (no false-negative relaxation).
- **Filter editor/tester UI (RULE-01/RULE-04/UX-07, `e505a24`/`5a27d4d`/`64d5a2e`):**
  collapsible Advanced filters in `FolderForm` (new/edit/wizard): patterns one
  per line (whitespace preserved, blank lines dropped, CRLF safe), optional
  include/exclude regex, min/max size with Bytes/KiB/MiB/GiB (binary 1024),
  modified after/before validated `yyyy-MM-dd` text fields (no date picker;
  minimum 1970 epoch >=0; non-aligned stored epochs preserved when text
  unchanged; explicit-zone helpers). Tester/preview with sample path/size/date
  shows INCLUDED/EXCLUDED + reason using shared `FileFilter` semantics
  (single-side local metadata model; encrypted note/warning when metadata
  bounds active). Inline validation blocks wizard Continue/Save; auto-expand
  advanced section on error + error count header; summaries/chips/cards/
  inspector; dirty/discard/snapshot preservation; large-font FlowRow/scroll.
- **Rule templates (RULE-03, `e505a24` + fixes):** built-in templates All
  files (two-way), Photos backup, Documents two-way, Offline mirror, Large
  media backup; legacy wizard preset labels/CSV preserved; wizard/edit picker
  with confirmation on edited drafts and edit overwrite warning; selection
  tracking clears on manual managed-field edits; templates never touch
  encryption/schedule/notifications/paths/server; custom saved templates NOT
  persisted.
- **Rule health (RULE-06, `e505a24`/`5a27d4d`/`64d5a2e`):** pure
  `SyncPresentation` health helpers/UI in folder cards/Home/inspector: latest
  outcome/status, conflict count, tracked files/plaintext bytes (local size
  incl. real 0; encrypted unknown local contributes 0 not ciphertext;
  metadata-filtered inert records skipped when rules supplied; legacy/
  incomplete snapshots approximated), approximate next-run wording (global
  rules `Background schedule (approx.) · about every X h` using effective
  worker interval min(global, per-folder) matching `SyncScheduler`;
  per-folder derives from latest actual run vs `scheduleHours` incl.
  disabled/manual/no-log eligible/due/overdue; WorkManager/Doze may delay),
  shared latest-log timestamp + later-index tie-break Home/Logs/Inspector;
  worker per-rule `DEFERRED` logs with app-level summary via `WorkerGate` /
  `WorkerDeferrals`; `RuleConditions.latestRunByRule` ignores DEFERRED for
  scheduling so deferred rules retry with backoff (not `NOT_DUE`) while latest
  DEFERRED log shows Deferred in health; mixed runs log only actual rule runs;
  no storage/quota summary or quick actions.
- **Help snippets (UX-07/UX-11):** filter syntax/examples, encrypted metadata
  note, weak-ETag/capability pointer, conflict-copy filter note, trash manual
  restore note. Schedule picker/visual cron and full guided onboarding/
  remediation not complete. RULE-02 (`.wdsignore`) and AUTO-07 (rich
  notifications) remain Planned.
- **Files:** added `sync/FileFilter.kt`, `ui/FilterFormUi.kt`,
  `ui/RuleTemplatesUi.kt`; changed `Models.kt`, `Planner.kt`, `SyncEngine.kt`,
  `LocalFs.kt` (`EngineRules`), `RuleOverlap.kt`, `RuleConditions.kt`,
  `worker/SyncWorker.kt` (`WorkerDeferrals`, `WorkerGate`), `WebDavClient.kt`
  (buffer-limit label MiB), `ui/SyncPresentation.kt`, `ui/App.kt`.

**Review findings / fixes:** Phase 2a backend 3 reviewers + Phase 2b UI 3
reviewers completed with no P0; P1 findings fixed in `d772c00` (backend:
keep filtered records inert, harden matcher) and `5a27d4d` (UI/worker: filter
UI hardening, health timing, deferred attribution). Two delta reviews
(backend/UI) found P1s fixed in `64d5a2e`: `resolveConflicts` checks fresh
local metadata (including encrypted KEEP_LOCAL without record) instead of
stale record metadata; DEFERRED logs no longer count as actual runs for
scheduling so deferred rules retry with backoff rather than becoming NOT_DUE.
A focused final delta verification of `64d5a2e` is **complete: no P0/P1**;
only P2 notes remain: (1) DEFERRED log volume on persistent deferrals — up to
`MAX_DEFERRALS` retries per period (30-min backoff, deliberate trade-off;
could rotate the 200-entry log cap); (2) pre-existing manual/global scheduling
edge is now reflected in UI wording (KDoc at `SyncPresentation.kt:304-305`
slightly broader than the global branch — known note); no other issues.
Live-rclone verification on main (`64d5a2e`) passed: **709 total = 708 passed
+ 1 rclone skip, 0 failures/errors, 37 suites** (`/tmp/opencode/
v07-filters-final-live.log`, `EXIT:0`); lint debug+release clean; debug +
androidTest APKs built.

**Remaining P2/test gaps / limits:** pure-helper UI tests only — no Compose
or instrumented UI tests for advanced filter editor/tester, template picker/
dialogs, health cards/Home/inspector or help snippets (`androidTest` compile
only); Android `Store` persistence of `WorkerDeferrals` notices not directly
JVM-tested; filter tester models single-side local metadata rather than
two-sided symmetric unencrypted remote behavior; deterministic char-access
ReDoS budget not a hard time interrupt (no absolute ReDoS guarantee); no
custom saved templates; modified-date inputs are validated text fields not
date pickers; filters apply to file paths only, not directories; overlap
checks conservative; next-run wording heuristic/approximate (WorkManager/Doze
delays) with no storage/quota summary or quick actions; schedule picker/
visual cron, full overlap/diff preview and full guided onboarding/remediation
incomplete; final-delta P2 notes above (DEFERRED log volume on persistent
deferrals up to `MAX_DEFERRALS` retries per period on 30-min backoff,
deliberate trade-off, could rotate 200-entry log cap; pre-existing manual/
global scheduling edge reflected in UI wording, KDoc at
`SyncPresentation.kt:304-305` slightly broader than global branch; no other
issues). Live-rclone verification on main (`64d5a2e`) passed 709 total = 708
passed + 1 rclone skip, 0 failures/errors, 37 suites; lint clean; debug +
androidTest APKs built. Prior §14 Phase 1 P2s/limitations and historical
v0.6.0 P2s remain unless superseded.

## 16. v0.7 Phase 3a review: flexible schedules, expanded conditions and background reliability (historical; superseded by §19 Phase 3c; merged at `4f91d4c` via merge `293f6df`: `62a568d` backend, `309fa46` review fixes, `82bbf53` final fixes; 2026-12-30)

**Status (historical; superseded by §19):** merged locally at `4f91d4c` on Phase 2 docs `3b8c3c8`
(`origin/main` still `3b8c3c8`; docs dirty pending commit/push/CI); version
`0.6.0`/9; `v0.7.0` release pending owner. **Schedules/conditions/reliability
verified:** Phase 3a 3 independent reviewers + 2 delta review rounds + fix
rounds (`62a568d` → `309fa46` → `82bbf53`), no open P0/P1 on contract cases;
remaining P2/limits documented below. **Live-rclone verification on main
(`4f91d4c`) passed** (`/tmp/opencode/v07-phase3-ui-live.log`, `EXIT:0`): **892
total = 891 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 46
suites**; main XML non-live equivalent 887 passed + 5 skipped.

**Scope delivered (AUTO-02 Done-with-limits, AUTO-03 Done-with-limits,
AUTO-08 Partial):**
- **Schedules (AUTO-02, `62a568d`/`309fa46`/`82bbf53`):** `ScheduleSpec`/
  `TimeWindow` on `FolderRule`/`AppSettings`; interval 15..10080 min; ISO
  weekdays 1..7 (empty=all); same-day half-open local HH:mm windows (list; no
  visual picker/drag-drop/overlap/diff preview); 5-field numeric cron
  lists/ranges/steps DOW 0/7 Sunday with Vixie star-flag DOM+DOW semantics
  (`*`/`*/step` star flag AND, both explicit OR); weekday/cron contradiction
  validation via exact 400-year Gregorian feasibility table; `nextRun` bounded
  146097 days covering Feb-29+weekday/century gaps; cron+interval combined;
  `skipIfRecentMinutes` 1..10080; priority -10..10 effective clamp;
  due/never-run/catch-up once within current local day's qualifying cron
  occurrences/no duplicate same-minute; DST spring-forward gaps skipped/window
  start at transition, fall-back fires once at earlier offset; legacy
  `scheduleHours`/perFolderConditions precedence preserved when spec null;
  global legacy gating enforced (`scheduleHours<=0` MANUAL_ONLY even offline;
  interval NOT_DUE from last non-DEFERRED non-future run); scheduler tick:
  calendar restrictions (cron/weekdays/windows) 15-min min tick, interval-only
  interval, legacy hours Long clamp 15..525600, mixed global/per-folder min,
  invalid specs unscheduled; invalid schedules flagged Needs review/validation
  blocks save and produce no DEFERRED logs/retry; manual runs reset cadence (no
  trigger field); WorkManager periodic min 15 best-effort/cron minute
  precision best-effort/no exact alarms.
- **Expanded conditions (AUTO-03, `62a568d`/`309fa46`):** `NetworkSnapshot`
  ethernet/vpn/metered/usb/networkSpeedKbps/powerSave/thermalStatus; rule+
  settings fields `allowEthernet`, `allowUsb`, `allowVpn`, `pauseInPowerSave`,
  `pauseOnThermalStress`, `minNetworkSpeedKbps`; `WIFI_ONLY` requires
  `unmetered && !metered` plus allowed transport; `ANY_NETWORK` allows metered
  while honoring allow flags; conflicting snapshot conservative; VPN over
  allowed Wi-Fi SSID may fail closed if wifiName unavailable (on-device
  untested); thermal MODERATE(2) API 29+, USB transport API 31+, speed nominal
  downstream link kbps unknown/0 never defer; transient deferral statuses
  NETWORK/VPN/POWER_SAVE/THERMAL/SPEED/BATTERY; routine states NOT_DUE/
  MANUAL_ONLY/SCHEDULE_WINDOW/SCHEDULE_WEEKDAY/SKIP_RECENT/INVALID_SCHEDULE are
  non-deferral success (no retry/DEFERRED log churn); `describeStatus`
  precedence documented (schedule eligibility/invalid/window/weekday/skip/not-
  due before network/VPN/transports/SSID/roaming/speed/battery/power-save/
  thermal; manual-only before network disconnect).
- **Background reliability (AUTO-08, `62a568d`/`82bbf53`):**
  `ScheduleRescheduleReceiver` (`RECEIVE_BOOT_COMPLETED`; `BOOT_COMPLETED`,
  `MY_PACKAGE_REPLACED`, `TIME_SET`, `TIMEZONE_CHANGED`; exported protected
  broadcasts; rethrows CancellationException; finally finish) reschedules
  periodic + enqueues one-time unique catch-up `webdav-sync-catch-up`
  ExistingWorkPolicy.KEEP same constraints/30-min linear backoff; `schedule()`
  cancels stale catch-up; corrupt settings/rules/store-reset skips update/
  catch-up without cancelling existing work, valid manual-only cancels; rule
  toggle/delete reschedule off-main; rule save reschedules; battery-
  optimization status card (API guard, `ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS`,
  no new permission) + Doze guidance.
- **Files:** `sync/CronExpression.kt`, `sync/ScheduleEvaluator.kt`,
  `worker/ScheduleRescheduleReceiver.kt`; changed `Models.kt`,
  `RuleConditions.kt`, `worker/SyncScheduler.kt`, `worker/SyncWorker.kt`,
  `SyncEngine.kt`, `ui/SyncPresentation.kt`, `ui/SyncViewModel.kt`, manifest.

**Review findings / fixes:** 3 independent reviewers covered schedule model/
evaluator/DST/cron validation, condition semantics/precedence and scheduler/
worker/receiver reliability. P1 findings fixed in `309fa46` (tick alignment,
global legacy gating, condition hardening) and `82bbf53` (reschedule on rule
toggle/delete, stale catch-up cleanup). Two delta rounds verified the fixes.
Remaining P2/contract notes: no exact alarms or watchdog; periodic ticks and
cron minute precision are best-effort (WorkManager/Doze may delay); preview is
approximate; no visual schedule picker/drag-drop/overlap-diff preview;
same-day windows only (overnight split); invalid schedules are unscheduled and
produce no DEFERRED logs/retry; manual runs reset cadence/no trigger field;
no per-network profiles; speed is nominal/unknown never defers; VPN+SSID on-
device behavior untested; USB/thermal API guards; corrupt servers/logs still
reschedule; startup self-heal corruptKeys caveat; onboarding limited to
battery card.

## 17. v0.7 Phase 3 security/privacy core review: log redaction, diagnostics bundle and app-lock policy (historical; superseded by §19 Phase 3c, which wires these helpers; merged at `4f91d4c` via merge `2b4bfc8`: `f0cef84` core, `78fc32b` fixes, `45d5a00` fixes + fast-forward `c5ee7c5`, `e36f3c1`, `0b30ff8`, `c437c1d`; 2026-12-30)

**Status (historical; superseded by §19):** merged locally at `4f91d4c` on Phase 2 docs `3b8c3c8`
(`origin/main` still `3b8c3c8`; docs dirty pending commit/push/CI); version
`0.6.0`/9; `v0.7.0` release pending owner. **Security review verified:** 3
independent reviewers + adversarial delta rounds fix2–fix6 + closure delta
**no P0/P1 on contract cases**; remaining P2 notes/limits documented below.
**These are pure helpers and are not wired to UI/settings/lock gate/export
yet.** Live-rclone verification on main passed 892 total = 891 passed + 1
rclone skip, 0 failures/errors, 46 suites.

**Scope delivered (SEC-01 Partial, SEC-04 Partial + UX-05 Partial):**
- **App lock (SEC-01, `f0cef84`/`78fc32b`):** pure `AppLockPolicy`;
  `LockMethod NONE/BIOMETRIC/PIN/BIOMETRIC_OR_PIN`; timeouts
  0/15/30/60/120/300s; `lockOnScreenOff`; launch locked; resume timeout
  boundary; repeated background keeps timer; screen-off; failed attempts
  saturating; invalid enabled settings (NONE/timeout not in set) fail closed
  across transitions; clock rollback (`now < backgroundedAt`) fail closed
  (recommend monotonic Android integration); disabled clears state.
  `FLAG_SECURE` is already set globally in baseline `MainActivity` (not
  missing). Limits: no BiometricPrompt/PIN UI, settings persistence/lock-gate
  wiring, intent/widget gating, lockout/audit, notification hiding.
- **Log redaction (SEC-04, `f0cef84`/`78fc32b`/`45d5a00`/fixes):** levels
  NONE/PATHS/STRICT; strict redaction at all levels for PEM/URL userinfo/
  secret query keys (incl. `;`, brackets, percent-encoded up to 3 passes)/
  sensitive headers incl. folded continuations/assignments (JSON/XML/quoted/
  angle/prefixed/underscore keys)/known secrets/high-entropy heuristic; PATHS
  hashes supplied file paths/basenames/segments/URL paths/conflicts; STRICT
  hashes whole URLs/hosts/IPv4/domains/emails/rule/profile names/sensitive
  values/rule ids; 12-hex unkeyed SHA-256 pseudonyms stable correlation with
  offline-dictionary risk documented; MAX_INPUT_CHARS 256 KiB safe token-
  boundary drop/MAX_OUTPUT_CHARS 64 KiB; 1-char path segments skipped; IPv6
  not auto-detected STRICT; Base64 `/` heuristic excludes; XML linear scanner
  handles CDATA/nested same-name/attributes redacted/self-closing preserves
  following text/unclosed or malformed closing consumes to end; JSON
  composite object/array values redacted balanced/unclosed fail closed; URL
  authority heuristics fail-closed; `name:digits` without delimiter ambiguity
  remains host:port documented; nested URL query recursion depth 3 + fallback
  strips malformed userinfo; fragment always redacted idempotent trailing
  punctuation; KDoc matches.
- **Diagnostics bundle (SEC-04/UX-05, `f0cef84`/`78fc32b`):** pure
  `DiagnosticsBundle` deterministic JSON `formatVersion`, injected metadata/
  counts/safe settings map/logs/notes, 128 KiB UTF-8 byte cap
  (`maxBundleBytes`, binary drop oldest valid JSON, legacy `MAX_BUNDLE_CHARS`
  deprecated alias), 200 newest logs, MAX_CONTEXTS 20/log & 200 total
  conflicts with `fieldsTruncated`, settings secret-key conservative substring
  filter (false positives `keyboard*`/`monkey*`/`hashtag*`/`author*`
  documented; `wifiOnly` allowed, `wifiName` rejected), duplicate trimmed
  settings keys deterministic smallest value wins, negative
  `generatedAtEpochMs` coerced 0, safe filename; non-circular structural-
  secret scanner tests without knownSecrets. Limits: no debug export/share
  UI, log retention/archive, notification hiding or sync metrics yet.
- **Files:** `sync/AppLockPolicy.kt`, `sync/LogRedaction.kt`,
  `sync/DiagnosticsBundle.kt`; tests `AppLockPolicyTest` 15,
  `LogRedactionTest` 48, `DiagnosticsBundleTest` 20.

**Review findings / fixes:** 3 independent reviewers plus adversarial delta
rounds fix2–fix6 (`78fc32b`, `45d5a00`, `c5ee7c5`, `e36f3c1`, `0b30ff8`,
`c437c1d`) closed redaction scanner regressions, XML/JSON/query/header/
fragment/URL-authority/malformed-userinfo gaps, linearity/overflow/backtracking
issues, bundle byte-cap/determinism/conflict caps and app-lock fail-closed/
rollback/disabled transitions. Closure delta on contract cases: **no P0/P1**.
Remaining P2 notes/limits: unkeyed 12-hex SHA-256 pseudonyms allow offline
dictionary correlation risk (documented); 1-char path segments skipped; IPv6
not auto-detected at STRICT; Base64 `/` heuristic may miss values; `name:digits`
without delimiter remains documented host:port ambiguity; settings-key filter
is conservative substring-based with false positives `keyboard*`/`monkey*`/
`hashtag*`/`author*` (documented); `FLAG_SECURE` baseline only; helpers not
wired to UI/lock gate/export; no debug export/share UI, log retention/archive,
notification hiding, sync metrics, BiometricPrompt/PIN UI, settings
persistence, intent/widget gating, lockout/audit; Android integration should
use monotonic elapsed time for app-lock timeouts. No P0/P1 contracted findings
remain.

## 18. v0.7 Phase 3 UI review: schedule/conditions editor, diagnostics UI and help (historical; superseded by §19 Phase 3c; merged at `4f91d4c` via merge `4f91d4c`: `8036048` UI, `b1b1b9a` fixes, `b7dc9e4` final fixes; UI final delta verification complete: no P0/P1)

**Status (historical; superseded by §19):** merged locally at `4f91d4c` on Phase 2 docs `3b8c3c8`
(`origin/main` still `3b8c3c8`; docs dirty pending commit/push/CI); version
`0.6.0`/9; `v0.7.0` release pending owner. **Review status:** UI 3 independent
reviewers + 2 delta/fix rounds (`8036048` → `b1b1b9a` → `b7dc9e4`); **final
delta verification of UI fix2/merge `4f91d4c` is complete: no P0/P1** —
P2 notes: CronExpression LRU eviction/concurrency not unit-tested (cache hit/trim
tested); off-main UI coroutine cancellation not exercised by Compose/UI tests
(safe by inspection); save status checks pending-cron before non-cron errors
(field-level non-cron errors still immediate).
**Live-rclone verification on main (`4f91d4c`) passed**
(`/tmp/opencode/v07-phase3-ui-live.log`, `EXIT:0`): **892 total = 891 passed
+ 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 46 suites**; main XML
non-live equivalent 887 passed + 5 skipped; lint debug+release clean; debug +
androidTest APKs built.

**Scope delivered (UX-05 Partial, UX-07 Partial, UX-11 Partial):**
- **Schedule/conditions editor (`8036048`/`b1b1b9a`/`b7dc9e4`):** off-main
  cached cron validation/description (bounded LRU parse cache, Cron pending
  save guard); off-main next-3 preview (60s bucket, actual cron occurrences,
  calendar-only single next instant); legacy chips disabled while advanced
  spec active with note; Settings canonical dirty reset; worker tick draft
  preview; priority Text+steppers; condition fields/validation/summaries;
  schedule+conditions/battery/Doze hints; schedule-only “Why didn't it run?”
  hiding healthy eligible/not-due and showing blocked/invalid/deferred reasons
  with clear manual-only vs schedule-only labels; battery-optimization status
  card API guard + existing settings intent + no new permission.
- **Files:** `ui/ScheduleFormUi.kt`, `ui/ConditionFormUi.kt`,
  `ui/DiagnosticsUi.kt`; changed `ui/App.kt`, `ui/SyncPresentation.kt`,
  `ui/SyncViewModel.kt`; tests `ScheduleFormUiTest` 20,
  `ConditionFormUiTest` 5, `DiagnosticsUiTest` 6, `SyncPresentationTest`
  16→27.

**Review findings / fixes:** UI 3 reviewers + 2 delta/fix rounds; fixes in
`b1b1b9a` (editor state/previews/diagnostics) and `b7dc9e4` (reconcile hidden
per-folder fields on toggle-off/dirty reset, align cron catch-up previews with
evaluator semantics, legacy vs advanced summary preservation). **Final delta
verification of UI fix2/merge `4f91d4c` complete: no P0/P1** —
P2 notes: CronExpression LRU eviction/concurrency not unit-tested (cache hit/trim
tested); off-main UI coroutine cancellation not exercised by Compose/UI tests
(safe by inspection); save status checks pending-cron before non-cron errors
(field-level non-cron errors still immediate).
Remaining P2 notes/limits: pure-helper UI tests only — no Compose/instrumented
UI tests for editor/preview/condition controls/diagnostics/help (`androidTest`
compile only); no visual schedule picker/drag-drop; no visual cron/window
picker; no overlap/diff preview; preview approximate (60s bucket, WorkManager/
Doze); same-day windows only; no exact alarms/watchdog; speed nominal;
VPN+SSID/thermal/USB/battery-optimization on-device untested; app lock/
redaction/bundle helpers were not wired at Phase 3 (now wired in Phase 3c,
see §19; notifications remain unhidden); no full guided onboarding/
remediation; `FLAG_SECURE` already baseline global. Historical
§15 Phase 2 P2s, §16/§17 Phase 3 backend/security P2s and §14/§13 historical
P2s remain unless superseded.

## 19. v0.7 Phase 3c security UI/integration review: app-lock gate, display redaction and debug bundle export (historical; superseded as current by §§27–28 (Phase 7; Phase 6 §26, Phase 5 §§24–25, Phase 4b §§22–23 and Phase 4 §§20–21 historical); merged locally at `d629a1c`: `f8af5d3` feature, `0836f9c` review fixes, `d260a6f` fix2, `d629a1c` fix3; linear on Phase 3 docs `e23e95e`; 2026-12-30)

**Status (historical):** local branch `feature/v1-webdav-sync` at `d629a1c`
(4 commits ahead of `origin/main` `e23e95e`; docs dirty pending commit/push/CI);
version `0.6.0`/9; `v0.7.0` release pending owner. **Main live-rclone
verification on `d629a1c` passed** (`/tmp/opencode/v07-security-ui-live.log`, `EXIT:0`): **947 total = 946 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 49 suites**. **Review status:** 3 specialist reviews of `f8af5d3`
(no P0; P1s fixed in `0836f9c`/`d260a6f`/`d629a1c`); multiple focused delta
re-reviews; **final closure verification of `d629a1c` is complete: no P0/P1**
— P2 notes: `SyncViewModel.consumeMessage` has no direct unit test though UI
wiring/clear helper tested; generic path heuristic is bounded/conservative
with deliberate over-redaction limits; prepared over-bound conflict chunks
are privacy-covering but cost scales; no Compose/instrumented tests.
**Worktree verification `/tmp/opencode/wt/v07-security-ui-fix2`: 947 total =
942 passed + 5 `LiveWebDavTest` skipped, 0 failures/errors, 49 suites**;
+55 tests/+3 suites vs Phase 3 892/46 (+39 new-suite +16 changed-suite):
new `AppLockUiTest` 16, `SecurityUiTest` 13, `DebugBundleExportTest` 10;
changed `LogRedactionTest` 48→58, `DiagnosticsBundleTest` 20→22,
`SyncPresentationTest` 27→29, `WebDavUrlAndCodecTest` 19→21; intermediate
feature 924/49, fixes 934, fix2 943, fix3 947; lint debug+release clean (6
pre-existing hints); debug + androidTest APKs built.

**Scope delivered (SEC-01 Done-with-limits, SEC-04 Done-with-limits,
UX-05 Partial updated, UX-11 Partial updated):**
- **App lock (SEC-01):** persisted `appLockEnabled=false`,
  `appLockTimeoutSeconds=60` (0/15/30/60/120/300; persisted
  invalid/negative/overflow/non-numeric normalized to 60 on decode;
  programmatic invalid still fails closed), `appLockOnScreenOff=false`
  (corrupt flags fail closed enabled=true/screen-off=false). Pure
  `AppLockPolicy` + `ui/SecurityUi.kt` `AppLockController` (no Android
  imports) wired with monotonic `SystemClock.elapsedRealtime`; root Compose
  gate covers every screen/dialog/snackbar and composes no content when
  locked; launch locked, resume timeout boundary, timeout 0 immediate,
  repeated background preserves first timestamp, screen-off receiver lock
  when configured, clock rollback fail closed, invalid enabled config fail
  closed even after auth, device insecure fails closed/never auto-unlocks,
  enabling while unlocked locks immediately on save, disabling clears
  state/attempts. Unlock via system device credential
  `KeyguardManager.createConfirmDeviceCredentialIntent(null, "Unlock WebDAV
  Sync")` (PIN/pattern/password/biometric per system); cancel/failure stays
  locked; missing activity/keyguard/insecure handled safely; insecure/invalid
  guidance + `ACTION_SECURITY_SETTINGS` fallback `ACTION_SETTINGS`; no
  auto-unlock/bypass. Settings “App lock” section enable
  disabled/blocked with guidance/shortcut when insecure, timeout
  Immediate/15s/30s/1m/2m/5m, lock on screen off, description, validation
  blocks save; `FLAG_SECURE` already baseline. Limits: device credential only
  (no in-app PIN), no androidx.biometric prompt library, no lockout/audit/
  per-profile audit, no notification/widget gating, no Compose/device
  instrumentation tests (Intent/Keyguard/SAF wiring compile/inspection only);
  invalid-config recovery via clearing app data/reinstall/system settings.
- **Log privacy controls/display redaction (SEC-04; display+export wired,
  notifications still out):** persisted `logRedactionLevel` String default
  `NONE` (always removes secrets); unknown/corrupt persisted
  non-string/unknown normalized to `PATHS`, missing/blank `NONE`; UI levels
  None (secrets only)/Paths/Strict with accurate descriptions/limits note.
  State-derived `RedactionUiContext` covers rule/profile names, rule
  `localLabel`/`localTreeUri`/decoded/display components/`remotePath`,
  profile base-URL path, synced record relative paths/URIs, log conflict
  paths, usernames/hosts/SSIDs/encrypted blobs (no decryption). Display
  redaction applied to Logs list/filter/attention/detail/conflict review,
  Home recent/folder rows, Folders inspector overview/activity,
  `SyncViewModel` completion snackbar; search filters redacted display text;
  conflict resolution uses raw paths internally; encrypted blobs treated as
  known secrets without decrypting. `PreparedRedactor`/`RedactionUiContext`
  cached matchers, snapshot built/warmed off-main (`Dispatchers.Default`),
  SYNCHRONIZED lazy, batched log redaction with loading states, off-main
  stale-context drops. Bounded generic PATHS/STRICT heuristic: absolute/
  relative/Windows/UNC paths, spaced/parenthesized chains and URL/file-URI
  tails, angle/quote/apostrophe/inner-quote-delimited paths, `@`/`=` inside
  path/filename tokens, `content://`/`file://` URIs, standalone filenames
  with common extensions (not TLD-like com/net/org/local), unicode. Limits:
  anchored path/URL tails up to 4 continuation tokens/2048 URL chars, generic
  path 512 chars, standalone filename max 2 continuations/3 words with case
  guards, input 256 KiB/output 64 KiB, unkeyed 12-hex placeholders/offline
  dictionary caveat, conservative over-redaction of path-like prose, PATHS
  does not guarantee rule/profile names visible (may hide segments/
  descriptors), arbitrary extensionless folder/display names only hidden
  when known from state, helper Prepared over-bound conflict chunks
  privacy-covering but cost scales (UI context includes all state log
  conflicts so one pass normally), notifications content counts-only/no log
  text already, no sync metrics/notification content hiding option yet.
- **Sanitized debug bundle export (UX-05):** Settings “Privacy & diagnostics”
  export via SAF `CreateDocument("application/json")` with
  `DiagnosticsBundle.fileName(now)`; pure
  `SecurityUi.buildDebugBundleInput` from saved state/logs + injected app
  version/device info/counts/safe settings summary keys (no secrets/certs/
  SSIDs/URLs/passphrases) + knownSecrets (profiles usernames/hosts/SSIDs/
  encrypted blobs) + rule/profile names + file paths (records relative
  paths/URIs/local folder metadata/conflicts); export redaction forced
  >=PATHS; `DiagnosticsBundle.build` on `Dispatchers.IO` (deterministic JSON,
  128 KiB UTF-8 byte cap, 200 newest logs, bounded conflicts, truncation
  indicators). Activity-scoped `DebugBundleExportViewModel`/
  `DebugBundleExportState` outside lock gate survives rotation/lock-gate
  disposal/unlock (in-memory bounded 128 KiB payload, not process-death
  durable), pure transitions prepare overwrite/concurrent validation/write
  success/error/cancel/message clear, one-shot `consumeMessage` wired, SAF
  write on viewModelScope+IO app context, cleanup pending on success/cancel/
  error, no bundle content logged; export uses saved settings not unsaved
  drafts; limits: no import/archive/retention UI (existing Store 200-log
  cap), no process-death pending export durability, no Compose/instrumented
  tests; debug bundle status message one-shot consumed (no stale replay).
  UX-11 updated with app-lock/device-credential guidance/security-settings
  shortcut + redaction/export limits notes.
- **Files:** new `ui/SecurityUi.kt`; changed `data/Models.kt`,
  `data/StateCodec.kt`, `sync/LogRedaction.kt`, `ui/App.kt`,
  `ui/SyncPresentation.kt`, `ui/SyncViewModel.kt`; tests new
  `AppLockUiTest` 16, `SecurityUiTest` 13, `DebugBundleExportTest` 10;
  changed `LogRedactionTest` 48→58, `DiagnosticsBundleTest` 20→22,
  `SyncPresentationTest` 27→29, `WebDavUrlAndCodecTest` 19→21.

**Review findings / fixes:** 3 specialist reviews of `f8af5d3` found no P0;
P1s were PATHS path leaks/generic path misses and invalid persisted timeout
lockout/unrecoverable recovery, plus P2s; fixes in `0836f9c` (generic path
redaction/misses, app-lock recovery + persisted timeout normalization, export
state/ViewModel), `d260a6f` (spaced/delimited paths, export transitions) and
`d629a1c` (full spaced/delimited path spans); multiple focused delta
re-reviews; **final closure verification of `d629a1c` complete: no P0/P1** —
P2 notes: `SyncViewModel.consumeMessage` has no direct unit test though UI
wiring/clear helper tested; generic path heuristic is bounded/conservative
with deliberate over-redaction limits; prepared over-bound conflict chunks
are privacy-covering but cost scales; no Compose/instrumented tests.
Remaining P2/limits: app-lock device-credential/Keyguard/screen-off/SAF
wiring is compile/inspection-only (no Compose/device instrumentation tests);
no in-app PIN/biometric library/lockout/audit; no notification/widget gating;
log redaction applies to in-app logs + exported bundles only (notifications
counts-only/no log text already; no content-hiding option yet); no sync
metrics/structured transfer events/log retention/archive/debug import UI;
pending debug export is in-memory only (not process-death durable);
unkeyed 12-hex pseudonyms offline-dictionary caveat; PATHS may hide rule/
profile names/segments; extensionless arbitrary names only hidden when known
from state; main live-rclone verification on `d629a1c` passed (`/tmp/opencode/v07-security-ui-live.log`, `EXIT:0`): 947 total = 946 passed + 1 rclone skip, 0 failures/errors, 49 suites. Historical §15 Phase 2, §16–18 Phase 3 and §14/§13
historical P2s remain unless superseded.

---

## 20. v0.7 Phase 4 review: SEC-02 encrypted configuration archive export/import engine (historical; superseded as current by §§22–23; merged locally via merge `07cb62f`: `df1d3b9` engine + `7293670` review fix `feat/v07-config-archive-fix`; linear on Phase 3c docs `f74e841`; 2026-12-30)

**Status (historical at Phase 4; superseded by Phase 4b at `198d28e`):** local branch `feature/v1-webdav-sync` was at `5b1729a`
(7 commits ahead of `origin/main` `f74e841`; docs later released at `ffc8d1e`);
version `0.6.0`/9; `v0.7.0` release pending owner. **Main live-rclone verification on `5b1729a` passed** (`/tmp/opencode/v07-phase4-live2.log`, `EXIT:0`): **1054 total = 1053 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 52 suites**.
**Worktree verification `/tmp/opencode/wt/v07-transfer-fix2`: 1054 total =
1049 passed + 5 `LiveWebDavTest` skipped, 0 failures/errors, 52 suites**
(Phase 4 combined; config archive adds +40 tests/+1 suite vs Phase 3c
947/49). **Review status:** 3 specialist reviews of `df1d3b9` found no P0;
P1s fixed in `7293670` (`feat/v07-config-archive-fix`); focused delta
verification complete: **no P0/P1**. P2/doc notes: raw+normalized passphrase length cap wording, minor account-mismatch isolation test gap, internal test-seam validation-failure zeroing note, char-vs-byte payload precheck note; strict validation of legacy/corrupt settings
(`logRedactionLevel` enum strict vs StateCodec normalization); passphrase
String memory limitation; remaining engine-only limits below.

**Scope delivered (SEC-02 Partial/Done-with-limits engine):** pure JVM
`sync/ConfigArchive.kt` with no UI/SAF integration.
`ConfigState(profiles, rules, settings, syncedFiles)` + `AppState.toConfigState`;
`ConfigSecrets` optional plaintext export secrets; separate `ImportedSecrets`;
`ConfigArchive.export(state, passphrase, includeSecrets=false, secrets=...,
createdAtEpochMs, appVersion)` / `importArchive(archive, passphrase,
existing?, ImportOptions(REPLACE|MERGE, FAIL|SKIP_EXISTING|
REPLACE_EXISTING))`; `ImportResult(state, secrets, metadata, mode,
skippedRuleIds?, warnings...)`; `ConfigArchiveException` secret-free cause
null. Format `webdav-sync-config` formatVersion 1 payloadSchemaVersion 1;
KDF PBKDF2WithHmacSHA256 export 310,000 iterations, import bounds
210,000..310,000, random 16-byte salt; AES-256-GCM random 12-byte nonce
128-bit tag; length-prefixed AAD binds format/version/schema/KDF alg/salt/
iters/cipher/nonce/timestamp/appVersion; strict JSON/base64/UTF-8 with
duplicate JSON keys rejected in envelope and authenticated payload including
nested/escaped-equivalent keys (bounded linear scanner depth 256). Caps:
archive 16 MiB, payload 8 MiB, passphrase max 1024, appVersion 64 ASCII
printable, profiles 200, rules 1000, records 50k, list 1024, schedule windows
256, field caps IDs/names/URLs/paths/secrets/P12. Wrong passphrase/tamper
share generic `DECRYPT_FAILED`; header errors are specific/secret-free;
redacting `toString` on secrets/payload; payload buffers zeroed in finally/
early size checks/best-effort key cleanup with immutable-String zeroization
limitation documented.

Passphrase policy: non-blank min 8 chars max 1024 (raw and NFC-normalized
lengths capped), NFC-normalised on export/import so NFC/NFD interoperate; no
weak-pass archives (unreleased). Device-bound Keystore ciphertexts stripped
by default on export (`encryptedPassword`, `encryptedClientP12`,
`encryptedClientCertPassword`, `encryptedProxyPassword`,
`encryptedPassphrase`) and imported payload rejects non-empty Keystore-bound
fields; `includeSecrets=true` embeds plaintext secrets only inside encrypted
payload; imported secrets returned separately for UI Keystore re-encryption
contexts `profile:<id>:password`, `profile:<id>:client-p12`,
`profile:<id>:client-cert-password`, `profile:<id>:proxy-password`,
`rule:<id>:passphrase`.

Import validation parity with runtime: `FileFilter.validate` (regex
≤256+compile, glob limits/blanks, size/date bounds), `ScheduleEvaluator.validate`
(window start<end, cron syntax/semantic, weekday/window, interval/skip
bounds), `RuleOverlap.conflictsWith` on enabled rules archive/REPLACE/MERGE/
cross-overlap (disabled and disjoint-extension same-root allowed), plus
ID/ref/duplicate/dangling validation. REPLACE restores exact archive state
(empty archive default settings/empty); MERGE keeps existing settings with
conflict policies FAIL default/SKIP_EXISTING/REPLACE_EXISTING; SKIP_EXISTING
profile account mismatch (base URL/username via `RuleOverlap.sameProfileAccount`)
skips imported rules/records/secrets with `skippedRuleIds` + id-free
warnings, same-account attach; REPLACE_EXISTING rule with omitted imported
records clears existing records for that rule id (forces rescan), replaced
profile changed account clears old rule records, skipped retain existing
records/secrets, imported secrets only added/replaced; pure/no partial
mutation. Included profiles/rules/settings/synced records incl tombstones/
sync metadata; excluded physical SAF/remote trash folders, resume sidecars,
logs, corruption markers/`lastSeenLogId`/`storeReset`.

**Review findings / fixes:** 3 specialist reviews (security/cryptography,
data semantics/merge validation, compatibility/test coverage) found no P0;
P1s fixed in `7293670` — strict import validation parity with runtime
filters/schedules/overlap and account-mismatch isolation for SKIP_EXISTING
(skip rules/records/secrets without overwriting same-account data), plus
hardened duplicate-key/secret/merge behavior. Focused delta verification of
`7293670` complete: **no P0/P1**. Remaining P2/limits: engine only — no
UI/SAF export/import, KDF progress, secret re-encryption wiring, schema
migration (v1 only), trash/sidecar/log archive, per-field selective export
beyond secrets, passphrase String memory limitation, strict validation of
legacy/corrupt settings; P2 doc notes raw+normalized passphrase length cap wording, minor account-mismatch isolation test gap, internal test-seam validation-failure zeroing note, char-vs-byte payload precheck note; worktree
`ConfigArchiveTest` 40; `REVIEW.md` §19 remains historical Phase 3c.

---

## 21. v0.7 Phase 4 review: XFER-02/03/ARCH-03 transfer progress/controls and AUTO-07/SEC-04 rich notifications + notification content privacy backend (historical; superseded as current by §§22–23; merged locally via merge `73cca8f`: `6200201` backend + `af1a6c8` review fix `feat/v07-transfer-fix`, plus fast-forward `5b1729a` transfer fix2; linear on Phase 3c docs `f74e841`; 2026-12-30)

**Status (historical at Phase 4; superseded by Phase 4b at `198d28e`):** local branch `feature/v1-webdav-sync` was at `5b1729a`
(7 commits ahead of `origin/main` `f74e841`; docs later released at `ffc8d1e`);
version `0.6.0`/9; `v0.7.0` release pending owner. **Main live-rclone verification on `5b1729a` passed** (`/tmp/opencode/v07-phase4-live2.log`, `EXIT:0`): **1054 total = 1053 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 52 suites**.
**Worktree verification `/tmp/opencode/wt/v07-transfer-fix2`: 1054 total =
1049 passed + 5 `LiveWebDavTest` skipped, 0 failures/errors, 52 suites**;
lint debug+release clean (6 pre-existing hints); debug+androidTest APKs
built; config archive delta complete no P0/P1. **Review status:** Transfer backend 3 specialist reviews found no P0; P1s
fixed in `af1a6c8` (`feat/v07-transfer-fix`); delta reviews complete; final P1
cancel-running-retry fixed `5b1729a` and its focused delta verified: **no
P0/P1/P2**. P2/limits notes: per-rule result notifications remain app-level
aggregate (`RunSummary` aggregate; per-rule group/id helpers implemented/
tested unused); pause/control state process-local with no process-death
recovery; Resume starts a fresh immediate worker; rules sequential; no
in-app transfer dashboard/queue UI (UX-01) or notification privacy UI toggle;
no per-file pause/mid-PUT-GET abort; no crash journal/worker pool (ARCH-03/
XFER-07); Android receiver/helper/WorkManager integration pure-tested only
(no Compose/device instrumentation tests); Cancel active retry worker
requests cooperative cancel only (no WorkManager cancel abort).

**Scope delivered:**
- **Progress (XFER-03 foundation):** `sync/TransferProgress.kt` `SyncPhase`
  IDLE/SCANNING/UPLOADING/DOWNLOADING/CONFLICT/DELETING/DONE/PAUSED/
  CANCELLED; `SyncProgressSnapshot` rule/queue index/name/path/files/bytes
  totals/current file/avg speed/ETA/errors/completion/updated;
  `TransferProgressTracker` injected clock ≤1/s throttle + immediate
  terminal, paused time excluded from speed, unknown/zero totals no
  misleading ETA/no divide, monotonic clamping across replay/encrypted,
  actual completed/bytes in report (`markDone` preserves actuals not planned
  totals), overflow saturation, `forNotification(hideContent)` strips
  ruleId/name/path, `markStoppedBetweenRules` next-rule snapshot, listener
  exceptions swallowed.
- **Controls/engine (XFER-02/ARCH-03 foundation):** `sync/TransferControl.kt`
  `TransferState` IDLE/RUNNING/PAUSED/CANCELLED, `TransferSource`,
  `TransferControl` thread-safe atomic transitions (cancel terminal/idempotent
  wins; resume after cancel ignored; early pause/cancel preserved through
  `beginRun`; listeners/waiters outside lock; owner-checked cleanup),
  process-local `ActiveTransferControl` registry with source tracking.
  Engine optional tracker/control preserves signatures; plan totals from
  plan actions; per-file start/bytes/complete/fail; pause/cancel only at safe
  file boundaries (in-flight file finishes; no mid-PUT/GET abort); blocker
  checks around scanning/listing/hashing/planning/action loops/between
  conflict-copy upload→canonical download/inside expiry and local/remote trash
  sweep before destructive deletes; completed records persist
  `NonCancellable`; stopped runs defer expiry/sweep preserve records/baselines
  protect planned paths; stopped rule logs SUCCESS boundary messages/app-level
  between rules; `RunSummary.paused/cancelled`; `WorkerDecision` paused/
  cancelled SUCCESS; conflict double-fail fixed; deletion phase DELETING;
  callback safety. `WebDavClient` `putWithProgress`/
  `putReplaceWithProgress`/`openGetRangeWithProgress` default no-op overloads
  streaming without buffering, replay monotonic, encrypted ciphertext mapped
  onto plaintext total; existing behavior preserved.
- **Notifications/actions (AUTO-07 Partial/Done-with-limits backend/worker):**
  `worker/NotificationContent.kt`/`NotificationHelper.kt`/
  `SyncNotificationActionReceiver.kt` (exported=false manifest receiver,
  explicit immutable PendingIntents, action allowlist no extras safe when
  process absent); channels `background_sync` low progress + `sync_status`
  default; foreground indeterminate→determinate bar bytes/files/speed/ETA/
  current file/rule unless hidden; actions Pause/Cancel running, Resume/
  Cancel paused, Pause/Resume/Cancel/Review/Retry routing; completion summary
  counts/errors/generic remediation; conflict Review opens MainActivity;
  Retry/Resume enqueues one-time unique `webdav-sync-retry` KEEP manual
  `KEY_MANUAL=true` + `KEY_RETRY=true` with CONNECTED/storage-not-low/
  no-charging constraints bypassing schedule/conditions so resumed/error/
  manual-only rules sync; Cancel active retry worker requests cooperative
  cancel only (no WorkManager cancel abort), Cancel active periodic/manual or
  no active also cancels pending retry work; paused/result notification IDs/
  stale IDs; cancel flicker prevention; existing per-rule notify flags
  preserved.
- **Notification content privacy (SEC-04 Partial backend; UI toggle
  pending):** `AppSettings.hideNotificationContent=false` new field;
  StateCodec legacy/roundtrip; corrupt non-boolean fails closed true
  preserving other fields; corrupt whole settings JSON fallback
  `AppSettings(hideNotificationContent=true)` with ok=false while missing/
  legacy settings default false; `NotificationContentBuilder`/
  `TransferProgressTracker.forNotification` hides rule names/paths/error text
  keeping counts/status when true.

**Files/tests:** new `sync/TransferProgress.kt`, `sync/TransferControl.kt`,
`worker/NotificationContent.kt`, `worker/NotificationHelper.kt`,
`worker/SyncNotificationActionReceiver.kt`; changed `AndroidManifest.xml`,
`data/Models.kt`, `data/StateCodec.kt`, `sync/SyncEngine.kt`,
`sync/WebDavClient.kt`, `worker/SyncScheduler.kt`, `worker/SyncWorker.kt`;
tests new `TransferProgressTest` 15, `TransferControlTest` 8; changed
`RulesAndWorkerTest` 24→40 (+16), `SyncEngineTest` 69→87 (+18),
`TrashTest` 38→40 (+2), `WebDavClientTest` 65→72 (+7),
`WebDavUrlAndCodecTest` 21→22 (+1). Worktree total 1054/52 (+107 tests/+3
suites vs Phase 3c 947/49: config archive +40/+1 suite, transfer backend
+32/+2 suites, transfer fixes +30, transfer fix2 +5).

**Review findings / fixes:** Transfer backend 3 specialist reviews found no
P0; P1s fixed in `af1a6c8` (harden transfer stop boundaries, control races,
notification/action safety, content privacy fail-closed settings, retry/
cancel routing); delta reviews complete; final P1 cancel-running-retry fixed
`5b1729a` (cancel running retry worker cooperatively instead of aborting
WorkManager work) and its focused delta verified: **no P0/P1/P2**. Remaining P2/limits and
test gaps as listed in Status; historical §19 Phase 3c remains historical.

---

## 22. v0.7 Phase 4b review: transfer dashboard, notification privacy toggle and SEC-02 configuration backup UI (historical; superseded as current by §§27–28; merged locally via merge `eecc281`: `507eb3c` feature + `82b4aaa` review fixes `feat/v07-phase4-ui-fix`; linear on Phase 4 backend docs `ffc8d1e`; 2026-12-30)

**Status (historical; superseded as current by §§27–28):** local branch `feature/v1-webdav-sync` at `198d28e`
(6 commits ahead of `origin/main` `ffc8d1e`; docs dirty pending commit/push/CI);
version `0.6.0`/9; `v0.7.0` release pending owner. **Main live-rclone verification on `198d28e` passed** (`/tmp/opencode/v07-phase4b-live.log`, `EXIT:0`): **1124 total = 1123 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 56 suites**. **UI fix worktree `/tmp/opencode/wt/v07-phase4-ui-fix`: 1092 total = 1087 passed + 5 `LiveWebDavTest` skipped, 0 failures/errors, 54 suites**; lint debug+release clean (6 pre-existing hints); debug+androidTest APKs built. **Review status:** 3 specialist reviews of `507eb3c` found a P0 merge-import secret wipe (MERGE import without secrets cleared existing saved secrets on retained/skipped entries) plus P1s (job generation tokens allowed stale snapshot/non-atomic import; APPLYING phase cancellation race; Settings stale baseline/drafts could overwrite imported settings) and P2s; fixed in `82b4aaa` (preserve secrets and make import atomic/fresh-state/race-safe). Focused delta verification complete: **no P0/P1**. P2/limits notes: active-sync guard's final check inside the store transaction is process-local (not cross-process); no Compose/device instrumentation tests; no backup scheduling or separate encryption settings; no interactive warning reconciliation; archive v1 only/no migration; pending SAF/import state in Activity-scoped ViewModel is not process-death durable; PBKDF2 mid-call is non-abortable; Kotlin String passphrase/payload zeroization limitation; Store single-transaction M3 caveat documented; UX-01 dashboard remains active-transfer only.

**Scope delivered:**
- **Transfer dashboard/hub (XFER-02/XFER-03/AUTO-07 UI):** `ActiveTransfer`
  process-local StateFlow hub snapshot (`progress`, `source`, `paused`,
  `cancelled`, `startedAtMs`, `control`); manual/scheduled/retry publishing via
  `SyncWorker`/`SyncViewModel`; initial SCANNING, terminal clears, paused
  retained with `control=null`; owner-scoped `publishOwned`/
  `publishRetainedPaused`/`clearIfControl`/`releaseIfOwner`;
  `SyncViewModel.pauseActiveTransfer`/`resumeActiveTransfer`/
  `cancelActiveTransfer`/`clearPausedTransfer`; Home dashboard/card via
  `ui/TransferUi.kt` with phase/rule/queue/current path/files/bytes/percent/
  speed/ETA/errors/expandable details, redaction-aware via SecurityUi cache
  (ready context retained during log/synced rebuilds, dropped on profile/rule/
  level changes; card hidden while context unavailable for non-NONE),
  Pause/Resume/Cancel, "Resume starts a new sync run" when retained paused,
  FlowRow/48dp/live region/large font; paused-card Cancel safely cancels
  pending retry and dismisses paused notification.
- **Notification privacy toggle (SEC-04/AUTO-07):** Settings "Hide
  notification content" switch wired persists/dirty/reset/FormPreservation;
  backend hides rule names/paths/error text keeping counts/status; default
  false; corrupt field/whole-settings fail-closed true with `ok=false`;
  missing/legacy default false.
- **SEC-02 configuration backup UI (Done-with-limits):** Settings →
  Configuration backup export passphrase+confirm masked NFC bounds, optional
  Include saved secrets default off (decrypts ProfileSecrets + rule
  passphrase; skips unreadable client-cert password if p12 unreadable;
  secret-free warnings; handles missing secrets), off-main PBKDF2
  310k/encryption with cancellation checks before/after, SAF
  CreateDocument("application/json") filename, IO write, passphrases cleared/
  references released, generation tokens prevent stale jobs/cancel/errors
  clobbering new operations, Activity-scoped ConfigArchiveViewModel pending
  state survives rotation/lock gate (not process-death durable), safe errors
  with no secrets/logs/snackbars. Import SAF OpenDocument
  ("application/json") bounded 16 MiB stream read, passphrase, default MERGE
  + Stop on conflict (FAIL), choose Replace/Merge and FAIL/SKIP_EXISTING/
  REPLACE_EXISTING, explicit confirmations for Replace and
  Merge+ReplaceExisting; ConfigArchive.openArchive/mergeArchive split
  preserves importArchive; Store.applyConfigImport single atomic DataStore
  transaction reading fresh state (config keys only; preserves logs/
  lastSeenLogId/corruptKeys/storeReset; concurrent record updates not
  overwritten; corrupt backups preserved); pre-encrypted secrets flow
  re-encrypts only fields in ImportedSecrets updating target ids; untouched/
  skipped retained ciphertexts preserved; added/replaced/failed present fields
  blank/null with secret-free warnings never plaintext; REPLACE/SKIP/
  REPLACE_EXISTING/account-mismatch semantics preserved; APPLYING
  non-cancellable phase hides Stop/Cancel/shows Saving; cancel honored before
  apply; summaries/errors generation-gated; active-sync guard UI/VM/store
  (process-local ActiveTransfer/Control + busy; aborts safely before writes;
  final guard process-local not cross-process), scheduler rescheduled after
  success, Settings external-change reconcile rebases drafts/baseline with
  notice, import read/apply errors visible/saveable.
- **Review fixes (`82b4aaa`):** preserve retained/skipped secrets on merge
  imports; split archive open/merge and perform fresh-state merge + one
  atomic Store transaction; pre-encrypt imported secrets ahead of transaction;
  generation-gated async results and non-cancellable APPLYING boundaries;
  Settings external-change rebase; active-transfer owner guard and
  paused-card cancel routing.

**Files/tests:** new `ui/ConfigArchiveUi.kt`, `ui/TransferUi.kt`; changed
`data/Store.kt`, `sync/ConfigArchive.kt`, `sync/TransferControl.kt`,
`sync/TransferProgress.kt`, `ui/App.kt`, `ui/SecurityUi.kt`,
`ui/SyncViewModel.kt`, `worker/SyncNotificationActionReceiver.kt`,
`worker/SyncWorker.kt`; tests new `TransferUiTest` 14,
`ConfigArchiveUiTest` 21; changed `ConfigArchiveTest` 40→41 (+1),
`RulesAndWorkerTest` 40→42 (+2). UI-only worktree total 1092/54 (+38 tests/+2
suites vs Phase 4 baseline 1054/52). Combined main live 1124/56 includes
automation contract suites (§23).

---

## 23. v0.7 Phase 4b review: AUTO-04/SEC-08 automation contract core (Partial, pure contract only; historical; superseded as current by §§27–28; merged locally via merge `198d28e`: `507570e` contract + `cf9f062` review fixes `feat/v07-automation-fix`; linear on Phase 4 backend docs `ffc8d1e`; 2026-12-30)

**Status (historical; superseded as current by §§27–28):** local branch `feature/v1-webdav-sync` at `198d28e`
(6 commits ahead of `origin/main` `ffc8d1e`; docs dirty pending commit/push/CI);
version `0.6.0`/9; `v0.7.0` release pending owner. **Automation fix worktree
`/tmp/opencode/wt/v07-automation-fix`: 1086 total = 1081 passed + 5
`LiveWebDavTest` skipped, 0 failures/errors, 54 suites**; lint debug+release
clean (6 pre-existing hints); debug+androidTest APKs built; merge integrity
verified. Combined main live-rclone verification on `198d28e` passed
(`/tmp/opencode/v07-phase4b-live.log`, `EXIT:0`): **1124 total = 1123 passed +
1 rclone skip, 0 failures/errors, 56 suites**. **Review status:** 3 specialist
reviews of `507570e` found a P1 where automation audit entries carried a
non-null `ruleId`, so `RuleConditions.latestRunByRule`/`SyncPresentation`
health/schedule/next-run treated audit entries as actual sync runs and
hijacked rule health/schedule; plus P2s (deep-link/plugin/auth edge
hardening); fixed in `cf9f062` (keep automation audit out of sync runs and
harden links). Focused delta verification complete: **no P0/P1/P2 on the
contract**. Remaining limits/notes: pure contract only — no Manifest
permission/protectionLevel decision, no exported receiver/plugin activity/
intent filters/deep-link UI handler/audit persistence/runtime wiring;
confirmation enforcement and privileged-system allowlist binding pending;
integration must derive CallerIdentity from Binder/PackageManager and use
generated descriptions because the conservative sanitizer cannot detect
arbitrary plain words.

**Scope delivered:**
- **Contract/request (`AutomationContract.kt`):** permission constant
  `com.webdavsync.permission.TRIGGER_AUTOMATION` (protectionLevel deferred);
  wire actions `com.webdavsync.automation.action.*` SYNC_RULE/SYNC_ALL/
  PAUSE_SYNC/CANCEL_SYNC/OPEN_RULE/OPEN_SETTINGS; extras RULE_ID/
  BYPASS_CONDITIONS with strict exact booleans true/false/1/0; strict
  allowlists/caps (action/ruleId/key 128, value 256, 8 extras); ruleId
  charset `[A-Za-z0-9][A-Za-z0-9._~-]{0,127}` (non-ASCII/other stored ids not
  externally addressable); bypass default false respects RuleConditions,
  skips condition gates only never enabled/safety, disabled rules never run,
  pause/cancel cooperative active-transfer only.
- **Deep links (`AutomationDeepLink.kt`):** `webdavsync://settings|logs|
  transfer|rule/<id>|rule/<id>/sync?action=sync&bypassConditions=false`;
  strict ASCII/2048/percent/traversal/encoded slash/backslash/null/duplicates/
  unknown rejection; no destructive routes; optional query safe default
  false; `DeepLink.requiresUserConfirmation`/`DeepLinkAccessPolicy` treat
  explicit bypass as a request, not authorization; integration must confirm
  after lock gate.
- **Plugin (`AutomationPlugin.kt`):** Locale/Tasker/MacroDroid constants
  version 1, flat string map/JSON strict duplicate keys/allowlist/caps,
  PluginRequest subset (no OPEN_SETTINGS), notices bounded blurb 160/
  description 320, setting/action only not condition plugin.
- **Security/audit (`AutomationSecurity.kt`):** CallerIdentity same-app/
  permission/privileged-system policy with generic denial; integration must
  derive from Binder/PackageManager not extras; AuditRecord/auditLogEntry
  always `ruleId=null` so RuleConditions/SyncPresentation health/schedule/
  next-run ignore audit entries (target id in sanitized message only);
  sanitized/bounded AuditRecord/CallerIdentity toString; sanitizeAuditDetail
  redacts STRICT first with optional context then strips Unicode bidi/format/
  control/lone surrogates, collapses whitespace, safe-boundary truncates ≤256
  (input cap 2048, log message 512); LogOutcome mapping SUCCESS/ERROR; shares
  200-log cap; conservative sanitizer cannot detect random plain words so
  integration uses generated descriptions.
- **Review fixes (`cf9f062`):** audit entries never attributed as rule runs;
  deep-link/plugin/security hardening and tests.

**Files/tests:** new `automation/AutomationContract.kt`,
`AutomationDeepLink.kt`, `AutomationPlugin.kt`, `AutomationSecurity.kt`;
tests new `AutomationContractTest` 18, `AutomationLinksAndPluginTest` 14
(+32 tests/+2 suites). Automation-only worktree 1086/54. Combined main live
on `198d28e`: 1124 total = 1123 passed + 1 rclone skip, 56 suites (+70 tests/
+4 suites vs Phase 4 backend baseline 1054/52; new `TransferUiTest` 14,
`ConfigArchiveUiTest` 21, `AutomationContractTest` 18,
`AutomationLinksAndPluginTest` 14; changed `ConfigArchiveTest` 40→41,
`RulesAndWorkerTest` 40→42). Version remains `0.6.0`/9; `v0.7.0` release
pending owner.



## 24. v0.7 Phase 5 review: SYNC-11/15 mass-delete safety brakes and rule-root/never-synced protection (historical; superseded as current by §§27–28; Done-with-limits; merged locally at `436c9e4`; 2026-12-31)

**Status (historical; superseded as current by §§27–28):** local mainline `feature/v1-webdav-sync` at `436c9e4`
(5 commits ahead of `origin/main` `92c9d3a`; docs dirty pending commit/push/
CI); version `0.6.0`/9; `v0.7.0` release pending owner. **Main live-rclone
verification on `436c9e4` passed** (`/tmp/opencode/v07-phase5-live.log`,
`EXIT:0`): **1208 total = 1207 passed + 1 rclone `LiveWebDavTest` skip, 0
failures/errors, 61 suites**. **Safety fix worktree
`/tmp/opencode/wt/v07-safety-fix`: 1174 total = 1169 passed + 5
`LiveWebDavTest` skipped, 0 failures/errors, 59 suites**; lint debug+release
clean (6 pre-existing hints); debug+androidTest APKs built. Safety feature
committed as `5c3110f` (`feat/v07-safety`); review fixes `5f53991`
(`feat/v07-safety-fix`); fast-forwarded onto mainline before DAV merge
`436c9e4`. **Review status:** 3 specialist reviews of `5c3110f` found no P0;
P1 expiry-brake/`applyExpiry` clock+snapshot divergence was fixed in
`5f53991` (aligned expiry-brake snapshots and hardened safety approvals).
Focused delta verification complete: **no P0/P1**. P2 notes: approval replay
registry is process-local and bounded at 128 entries with evict-oldest;
parse/evaluate expiry boundary asymmetry remains documented; merge integrity
verified.

**Scope delivered:**
- **SYNC-11 mass-delete/mass-change safety brakes (Done-with-limits):**
  counted destructive ops = local deletes/trash, remote deletes/trash,
  local/remote replace ops, keep-both conflict replacements and precomputed
  expiry deletions; trash-retention sweep excluded; denominator
  `max(localVisible, remoteVisible, tracked, 1)`; defaults
  `massDeleteMaxPercent=25`, `massDeleteMaxCount=50`,
  `massDeleteMinCountForPercent=5`; count blocks `> maxCount`, percent blocks
  `>= floor && percent > maxPercent`; per-rule nullable overrides fall back
  to normalized global on null/invalid; empty-side guard when one side 0
  while other/tracked non-empty including both 0 + tracked; bypass via
  per-rule `allowMassDeletes=true` or one-shot `SafetyApproval(ruleId,
  fingerprint SHA-256, expiresAtEpochMs 5min TTL, nonce)` only count/percent/
  empty-side never path/root, invalid/expired/mismatched/replay blocked
  (`APPROVAL_REPLAY`), approval max TTL/size parse bounds, process-local
  bounded replay registry 128 evict-oldest. Blocked run evaluated after plan
  + expiry candidates and before any destructive mutation/remote root
  create/temp cleanup/record pruning/expiry/trash sweep; temp cleanup and
  MKCOL deferred until after safety. Blocked rule returns early with no
  file/remote/record/baseline changes (earlier rules may have run); run stops
  after first blocked rule, `safetyBlockedCount` aggregated. WorkerDecision
  safety-blocked SUCCESS only if `errors==0`, mixed errors follow normal
  retry/failure; blocked log/UI/notification wording precise and notification
  privacy-aware; manual confirmation dialog shows counts/percent/reason/
  fingerprint/rule and reruns one-shot approval with fresh nonce; scheduled
  worker requires manual confirm or per-rule `allowMassDeletes`; Explainable
  blocked state health/why-didn't-run safety branch ahead of ERROR; scope UI
  help note.
- **SYNC-15 rule-root & never-synced protection (Done-with-limits):**
  `SafetyPaths` rejects blank/root/`.`/`..`/leading-trailing-duplicate
  separators/backslash/NUL/control; remote targets strictly below rule root;
  local SAF resolved descendants never tree root; opaque SAF providers only
  authority+distinct document-id fallback; legal names preserved
  (leading/trailing spaces/dots, Unicode, colon, percent, internal spaces);
  unsafe local/remote listing names become non-confirmable path safety blocks
  (no retry/confirm advice); planner requires non-tombstone baseline for
  delete propagation (untracked/tombstones protected); engine defensively
  refuses deletes without baseline; delete record pruning deferred until
  safety allows; expiry exact resolved child + root check; download replace
  backup passes root; null display names resolve doc-id basename or fail
  closed; `resolveConflicts` path/root guards; no cascade rule-root deletion/
  tree root retained; 404/proxy empty-listing guard and root creation after
  safety; StateCodec normalizes global safety fields; corrupt per-rule
  evaluation falls back safe.
- **Limits:** trash-retention sweep and explicit per-path `resolveConflicts`
  are not counted (resolveConflicts path/root guarded, user-confirmed per
  path); multi-rule runs surface only the first blocked plan and stop; no
  mass-rename brake yet (rename tracking future); no dry-run preview before
  dialog (run then confirm); dialog lists files from only the first blocked
  rule; approval replay registry process-local; tiny/legal deletes
  unaffected; opaque SAF provider cannot verify path hierarchy; engine temp
  cleanup deferred on block documented.

**Files/tests:** new `sync/Safety.kt`, `ui/SafetyUi.kt`; changed
`data/Models.kt`, `data/StateCodec.kt`, `sync/LocalFs.kt`,
`sync/SyncEngine.kt`, `ui/App.kt`, `ui/SyncPresentation.kt`,
`ui/SyncViewModel.kt`, `worker/NotificationContent.kt`,
`worker/SyncWorker.kt`. Tests new `SafetyTest` 19, `EngineSafetyTest` 20,
`SafetyUiTest` 9 (+48 tests/+3 suites); changed `RulesAndWorkerTest` 42→44
(+2), `WebDavUrlAndCodecTest` 22→23 (+1 safety defaults/worker wording).
Safety-only worktree live-less 1174/59 (1169 passed + 5 skipped).

---

## 25. v0.7 Phase 5 review: DAV-10 remaining conditionals/COPY/global 429 backoff and DAV-01 deep probe/share helpers (historical; superseded as current by §§27–28; DAV-10 Partial/Done-with-limits; DAV-01 Partial updated; merged locally at `436c9e4`; 2026-12-31)

**Status (historical; superseded as current by §§27–28):** local mainline `feature/v1-webdav-sync` at `436c9e4`
(5 commits ahead of `origin/main` `92c9d3a`; docs dirty pending commit/push/
CI); version `0.6.0`/9; `v0.7.0` release pending owner. **Main live-rclone
verification on `436c9e4` passed** (`/tmp/opencode/v07-phase5-live.log`,
`EXIT:0`): **1208 total = 1207 passed + 1 rclone `LiveWebDavTest` skip, 0
failures/errors, 61 suites**. **DAV fix worktree
`/tmp/opencode/wt/v07-dav-fix`: 1158 total = 1153 passed + 5 `LiveWebDavTest`
skipped, 0 failures/errors, 58 suites**; lint debug+release clean (6
pre-existing hints); debug+androidTest APKs built; merge integrity verified.
DAV feature committed as `a1126aa` (`feat/v07-dav`); review fixes `36eea0f`
(`feat/v07-dav-fix`); merged as `436c9e4` onto safety fix `5f53991`. **Review
status:** 3 specialist reviews of `a1126aa` found no P0; P1s fixed in
`36eea0f`: (1) global 429 backoff used blocking/uncancellable wall-clock
waits and extension handling was unsafe; (2) share text leaked URLs/usernames
and Unicode/surrogate truncation could corrupt output. Focused delta
verification complete: **no P0/P1**. P2 notes: supplementary Unicode Cf tag
controls are not stripped by the share control stripper; empty entity-tag
strictness is documented/intentional; share/copy builders are not wired into
the App report dialog.

**Scope delivered:**
- **DAV-10 conditionals/COPY/429 (Partial/Done-with-limits):** new
  `sync/DavConditional.kt` (If header builder/validator RFC 4918 tagged/
  untagged lists, `Not` case-insensitive, lock tokens any absolute URI scheme
  Coded-URL, entity tags RFC etagc incl brackets with empty entity tag `""`
  rejected intentionally strict, resource tags path-absolute/absolute-URI
  rejecting `#` fragments/whitespace between tagged lists/injection+
  overlength guards, Lock-Token formatting) and `sync/RetryBackoff.kt`.
  `RetryAfter.kt` adds `HttpDates.formatGmt`/`requireFormatGmt` strict
  IMF-fixdate GMT seconds truncated/out-of-range reject. `WebDavClient`
  conditional overloads `putReplaceConditional`, `deleteRemoteConditional`
  4-arg, `moveRemoteConditional`, `copyRemote`/`copy` supporting
  If/If-Match/If-Unmodified-Since (`If-Match` precedence; all validated
  before network; If-Unmodified-Since omitted when If-Match present); COPY
  Destination base+encoded path preserving base path/removing `..`/empty
  segments, Overwrite default F data-safe optional T, not auto-retried,
  status 201/204 true/412/409 false/207 strict multistatus all-2xx or
  failure capped detail 10/4096/mapped 423/424/507/others; RemoteApi default
  methods backward-compatible. Global `RetryAfterTracker` per-client
  monotonic deadline (wall only for date delta, rollback-safe) honoring
  seconds/HTTP-date cap default 60s (`WebDavClientConfig.globalBackoffMaxSeconds`
  default 60, 0 disables; `fromProfile` inherits default, no profile field
  yet) fallback 1s missing/malformed, extend-only, 50ms cancellation-aware
  slices checking OkHttp call cancel/thread interrupt/concurrent extension,
  applied outermost to global+retry+probe/control waits (prompt cancel),
  existing 2s per-request retry cap preserved. Limits: If/lock helpers and
  conditional mutations/COPY/If-Unmodified-Since are exposed APIs/hooks not
  auto-wired into `SyncEngine`/lock support DAV-07/rename/mirror (COPY not
  used by engine yet); cooldown per-client/process memory no persistence/no
  public reset API; sync-collection advertised-only; tests adapted not
  weakened.
- **DAV-01 deep probe/share helpers (Partial updated):** OPTIONS methods/
  headers COPY/MOVE/LOCK/UNLOCK + PROPFIND root `supportedlock`/quota/
  sync-collection/notes; `ServerCapabilities` fields `unlockSupported`,
  `partialPutSupported` null=unknown no unsafe trial,
  `digestChecksumSupported` null=unknown no unsafe trial, computed
  `copyMoveSupported` defaults/legacy JSON compat; supportedlock parsing only
  200 propstat/write scopes, malformed/negative quota→null; Depth0/Depth1
  fallback preserved; headers only successful/405; recommendations extended;
  pure share/copy helpers `buildShareText`/`capabilityReportClipboardText`/
  `capabilityReportShareText`/summary strict allowlisted structured output:
  raw Server/MS-Author-Via reduced to presence flags, notes/errors counts,
  non-standard methods/reports dropped, STRICT redaction, Unicode bidi/format
  stripping BMP with supplementary Cf tag-control limitation, surrogate-safe
  truncation/caps, aliases same pipeline, no credentials/URLs/usernames.
  Limits: share/copy builders not wired into `CapabilityReportDialog`/App.kt
  (App.kt unowned), report dialog still lacks copy/share UI; partial PUT/
  digest unknown; sync-collection advertised-only; no REPORT trial.

**Files/tests:** new `sync/DavConditional.kt`, `sync/RetryBackoff.kt`;
changed `sync/PropfindParser.kt`, `sync/RetryAfter.kt`,
`sync/ServerCapabilities.kt`, `sync/WebDavClient.kt`,
`sync/WebDavClientConfig.kt`, `ui/ServerSettingsUi.kt`, `ui/App.kt`,
`ui/SyncPresentation.kt`, `worker/NotificationContent.kt`,
`sync/ConfigArchive.kt`; test files adapted/expanded including `ConfigArchiveTest`,
`EngineTestSupport`, `FinalReviewFixesTest`, `HashHardeningTest`,
`SyncEngineTest`, `TrashTest`, `VerifyContentsTest`, `WeakCompatTest`,
`WebDavClientTest`. Tests new
`DavConditionalTest` 5, `RetryBackoffTest` 7; changed
`WebDavTransportAndStatusTest` 11→22 (+11), `ServerCapabilitiesTest` 10→16
(+6), `ServerSettingsUiHelpersTest` 9→12 (+3), `PropfindParserTest` 18→19
(+1); `ConfigArchiveTest` 41 and `SyncEngineTest` 87 unchanged in live XML.
DAV-only worktree live-less 1158/58 (1153 passed + 5 skipped). Combined main
live on `436c9e4`: 1208 total = 1207 passed + 1 rclone skip, 61 suites
(+84 tests/+5 suites vs Phase 4b 1124/56).

---

---

## 26. v0.7 Phase 6 review: AUTO-04/SEC-08 automation runtime wiring, deep links and plugin runtime (historical; superseded as current by §§27–28; AUTO-04/SEC-08 Done-with-limits; merged locally at `2aaee30`; 2026-12-31)

**Status (historical):** local mainline `feature/v1-webdav-sync` at `2aaee30`
(4 commits ahead of `origin/main` `3649eca`; docs dirty pending commit/push/
CI); version `0.6.0`/9; `v0.7.0` release pending owner. **Main live-rclone
verification on `2aaee30` passed** (`/tmp/opencode/v07-phase6-live.log`,
`EXIT:0`): **1234 total = 1233 passed + 1 rclone `LiveWebDavTest` skip, 0
failures/errors, 62 suites**. Fix2 worktree equivalent
`/tmp/opencode/wt/v07-automation-runtime-fix2`: **1234 total = 1229 passed +
5 `LiveWebDavTest` skipped, 0 failures/errors, 62 suites**; lint debug+release
clean (6 pre-existing hints); debug+androidTest APKs built. Commits:
`569734e` feature (`feat/v07-automation-runtime`), `c077603` review fixes
(`feat/v07-automation-runtime-fix`), `74e8499` fix2
(`feat/v07-automation-runtime-fix2`), merge `2aaee30` (automation onto Phase 5
docs `3649eca`).

**Review status:** 3 specialist reviews of the automation runtime (`569734e`)
found **P0** async receivers calling receiver-level `setResult` after
`goAsync` (crash / contract violation), plus P1s: plugin crafted
bundle/bypass acceptance, API<34 caller identity fail-open, automation queue
KEEP drops (dependency chain could drop later requests), plugin denial log
spam, deep-link/plugin-editor lifecycle issues, and ConfigArchive import
re-opt-in of automation plugins. All fixed in `c077603`. Delta review found
P1 automation chain drop on failure (an earlier request failure/cancellation
could drop later queued requests), fixed by removing the dependency chain and
using independent per-request unique work in `74e8499`, plus P2 fixes. Final
delta verification of `74e8499`/`2aaee30` complete: **no P0/P1**.

**P2 notes / limits:**
- 5-second enqueue await timeout can audit FAILED if WorkManager accepts the
  request just after timeout and it still runs later ("timeout-but-runs"
  audit caveat).
- Config import warning nuance: production merge path (`mergeAndApplyImportedConfig`)
  emits the warning; direct `applyImportedConfigWithWarnings` exposes the same
  warning channel, while `applyImportedConfig` returns state only and core
  `ConfigArchive` APIs remain unsanitized outside the UI wrapper.
- Approval clearing on disable/import is best-effort outside the atomic
  import transaction and uses SharedPreferences `apply`.
- No app-level automation queue cap; per-request unique work names use UUIDs
  with opportunistic `pruneWork` cleanup.
- Android/Compose/WorkManager wiring is pure-helper JVM tested only; no
  instrumentation tests (receiver lifecycle/goAsync result, actual manifest
  permission enforcement/API<34 sentFromUid, WorkManager enqueue/backoff/busy
  retry, Activity lifecycle/Keyguard/Locale host interaction, SharedPreferences
  cross-process, DataStore/Logs UI).
- Pre-Android14 sender package is unresolved (manifest signature permission
  is the control; audit package `permission-verified`/`unknown`); plugin
  opt-in is an explicitly weaker model (any installed app can replay an
  approved configured bundle, including confirmed bypass, while enabled);
  rate limiter is process-local with injectable clock; deep-link pending
  confirmation is saved-state only (process death/task clear loses it);
  navigation/invalid links/plugin editor interactions are not audited;
  `OPEN_RULE` background Activity launch is best-effort; audit entries are
  unattributed (`ruleId=null`, target id in sanitized message only).

**Scope delivered:**
- **Broadcast receiver / SEC-08:** manifest custom signature permission
  `com.webdavsync.permission.TRIGGER_AUTOMATION`
  (`protectionLevel="signature"`); exported `AutomationReceiver` guarded by
  permission only exposes sync rule/all/pause/cancel actions; caller resolver
  uses `sentFromUid` API 34+ and pre-34 manifest signature-permission evidence
  only (`permission-verified`/`unknown`), never Binder/`Process.myUid`
  fallback; spoofed `isSameApp` denied; untrusted rejected before extras
  conversion with generic result/no side effects; strict request/extra parsing
  and worker input validation (blank rule filter = all, strict bypass boolean,
  reject invalid/disabled/missing rules); non-bypass enforces `RuleConditions`
  incl schedule/network/battery; explicit bypass skips condition gates only
  never enabled/safety; pause/cancel cooperative active control; every attempt
  audited ALLOWED/DENIED/TRIGGERED/NO_OP/NOT_FOUND/FAILED via
  `AutomationAudit`/`auditLogEntry` ruleId=null appended
  `Store.appendAutomationAudit` (shared 200-log cap/corrupt backup/safe/shown
  Logs/ignored by rule health/schedule); `goAsync` PendingResult wrapper
  delivers/finishes exactly once.
- **Queue/worker:** independent per-request unique work
  `webdav-sync-automation-<uuid>` KEEP + `automation-sync` tag + 15s linear
  backoff; enqueue awaits `Operation.await()` off-main bounded 5s; TRIGGERED
  only after accepted enqueue, failure FAILED; no app queue cap/opportunistic
  `pruneWork`; busy automation retries indefinitely until success/OS/user
  cancel (no `MAX_DEFERRALS` skip) while bounded independent real errors
  remain; source precedence RETRY > AUTOMATION > MANUAL > PERIODIC;
  TransferUi label Automation.
- **Deep links:** `MainActivity` `singleTop` + VIEW/BROWSABLE
  `webdavsync://settings|logs|transfer|rule/<id>|rule/<id>/sync`; saveable
  saved-state pending event/confirmation with restored sequence id/no replay
  restored intents; processed only inside unlocked content; sync never
  auto-runs; confirmation dialog bypass warning/distinct confirm; confirm
  enqueues worker+audit, cancel NO_OP, missing NOT_FOUND, invalid safe
  message; dirty folder form discard prompt (`formDirtyInitialized` rotation
  guard); navigation/invalid links/plugin editor interactions not audited.
- **Plugin runtime:** Locale/Tasker editor Activity
  `EDIT_SETTING`/`REQUEST_QUERY` (query fast-path immediate bounded
  blurb/description without UI), rule picker, fresh bypass confirmation
  (incoming bypass reset), validated flat `EXTRA_BUNDLE`/blurb/description,
  Activity-scoped device-credential gate ViewModel (rotation keeps unlocked,
  process death resets, loading/insecure/cancel fail closed, no rule names
  before unlock), accessibility selectable/toggleable semantics;
  `AutomationPluginFireReceiver` `FIRE_SETTING` exported, opt-in
  `AppSettings.automationPluginsEnabled=false` default/corrupt fail-closed
  false, strict codec/extras/size-before-keySet/Parcel caps, requires opt-in
  AND approved canonical SHA-256 bundle hash stored by editor in bounded
  SharedPreferences max 50 dedupe/prune; unapproved/malformed/disabled denied
  audited rate-limited (60s process-wide denial cooldown, injectable clock);
  any installed app can replay an approved configured bundle (incl bypass if
  user confirmed) while enabled; approvals cleared when disabling opt-in and
  on config import success; import forces `automationPluginsEnabled=false` +
  warning; `OPEN_RULE` background launch best-effort/requested audited;
  Settings Automation card toggle/warning/help/dirty/FormPreservation/save.

**Files/tests:** new main files `automation/AutomationRuntime.kt`,
`AutomationReceiver.kt`, `AutomationPluginFireReceiver.kt`,
`AutomationPluginActivity.kt`, `AutomationReceiverSupport.kt`,
`AutomationPluginApprovals.kt`, `AutomationAuditRateLimiter.kt`,
`AutomationPluginSupport.kt`, `AutomationPluginGateViewModel.kt`,
`ui/AutomationUi.kt`; changed `AndroidManifest.xml`, `MainActivity.kt`,
`automation/AutomationPlugin.kt`, `automation/AutomationSecurity.kt`,
`data/Models.kt`, `data/StateCodec.kt`, `data/Store.kt`,
`sync/TransferControl.kt`, `ui/App.kt`, `ui/ConfigArchiveUi.kt`,
`ui/SyncViewModel.kt`, `ui/TransferUi.kt`, `worker/SyncScheduler.kt`,
`worker/SyncWorker.kt`. Tests new `AutomationRuntimeTest` 25 (+1 suite);
changed `ConfigArchiveUiTest` 21→22 (+1 import forces automation plugins
disabled); `RulesAndWorkerTest` 44 unchanged count with automation busy/
failure assertions; `AutomationContractTest` 18 and
`AutomationLinksAndPluginTest` 14 unchanged. Combined main live on `2aaee30`:
1234 total = 1233 passed + 1 rclone skip, 62 suites (+26 tests/+1 suite vs
Phase 5 1208/61); fix2 worktree live-less 1229 passed + 5 skipped, 62 suites.

---

## 27. v0.7 Phase 7 review: QA-07 release checklist automation (`scripts/release-check.sh`, `scripts/release-check-test.sh`, manual `.github/workflows/release-check.yml`) — QA-07 Done-with-limits/Partial; merged locally at `c359c13`/`ab57250`; 2026-12-31 (historical; superseded as current by §29)

**Status at Phase 7 (historical; superseded by Phase 8 at `b6c80b1`):** local
mainline `feature/v1-webdav-sync` at `81f8535` (7 commits ahead of
`origin/main` `e83ac33` at the time; docs dirty pending commit/push/CI);
version `0.6.0`/9; `v0.7.0` release pending owner. QA commits linear on
Phase 6 docs `e83ac33`: `1ce6c86` feature (`feat/v07-release-check`),
`ab57250` review fixes (`feat/v07-release-check-fix`), merge `c359c13`.
Self-tests `scripts/release-check-test.sh`: **172 assertions passed, 0
failed** (stub binaries). Review deltas complete: **no P0/P1**.

**Review status:** 3 specialist reviews of the release checklist script
found:
- **P1:** host-specific `apk-build/env.sh` (NixOS/QEMU aapt2 setup) broke
  the GitHub Actions workflow that has no such host layout.
- **P2s:** checksum verification alias/renamed APK handling, environment
  rollback coverage, live readiness diagnostics, parser edge cases, ambient
  toolchain strictness, secret printing/atomic report hardening and Windows/
  shell portability details.

All findings fixed in `ab57250`:
- workflow explicitly opts into `--ambient-env`; script prefers/validates an
  ambient `JAVA_HOME` + `ANDROID_HOME` toolchain (build-tools `aapt2`, and a
  set `WEBDAV_AAPT2_OVERRIDE` must point to an existing path), only falls
  back to sourcing `apk-build/env.sh` when ambient is incomplete, and rolls
  back five env vars + `PATH` if sourcing fails or yields an invalid
  toolchain.
- checksum verification binds the filename as well as hash (`base`,
  `app-release.apk` alias, `./`/`*` markers) and supports `--apk`.
- live readiness uses `curl --fail`, reports exit/status/timeout/error
  diagnostics, picks a free port, and ensures TERM→KILL cleanup/trap cleanup
  even on stubborn servers/signals; passwords/secrets are never printed.
- version parser is comment/quote-aware; docs freshness/overrides, clean git
  tracked/untracked, tag/HEAD agreement, changelog non-empty version section,
  Gradle task matrix (release only when signing non-blank configured),
  test XML totals/failures/errors/skipped, portable numeric build-tools
  apksigner selection with CN `WebDAV Sync` override + cert/APK SHA-256,
  atomic report and manual-only owner gate verified by tests.

**Delta review:** complete — no P0/P1. Remaining P2 notes/limits:
- Self-tests use stub binaries; no real GitHub Actions run, real Gradle/
  Android SDK build, or real `apksigner` invocation.
- Checksum filename alias `app-release.apk` is accepted for a renamed APK.
- Environment rollback covers only the five `env.sh` vars (`JAVA_HOME`,
  `ANDROID_HOME`, `ANDROID_SDK_ROOT`, `WEBDAV_AAPT2_OVERRIDE`, `PATH`).
- Live readiness diagnostics do not include the rclone log.
- Version parser handles no nested block comments or triple-quoted strings.
- Ambient mode requires `JAVA_HOME`/java + `ANDROID_HOME` with build-tools
  `aapt2`; any set `WEBDAV_AAPT2_OVERRIDE` must be valid.
- Manual workflow skips live/APK signing; it uploads the report and never
  commits/pushes/tags/signs/publishes.

**Scope delivered:** `scripts/release-check.sh` (executable bash, 1305
lines) with flags `--help`, `--tag`, `--apk`, `--root`, `--report`,
`--expected-cn`, `--skip-gradle`, `--skip-build`, `--skip-live`,
`--skip-apk`, `--skip-docs-version`, `--allow-unreleased`, `--ambient-env`/
`--no-project-env` (`RELEASE_CHECK_AMBIENT_ENV=1`); `scripts/release-check-test.sh`
(996 lines, 172 assertions); `.github/workflows/release-check.yml` manual
`workflow_dispatch` with optional tag/allow-unreleased, pinned actions,
read-only permissions, `--ambient-env --skip-live --skip-apk --report`, and
report artifact upload. Checks clean git tracked/untracked (non-git fixture
WARN), comment/quote-aware versionName/versionCode parsing, `--tag` ==
`v<versionName>`/HEAD tag agreement, CHANGELOG non-empty version section,
docs freshness README/PLAN/HANDOFF/TESTING mention version (overrides),
Gradle ambient/env handling, unit/lintDebug/lintRelease/assembleDebug/
assembleDebugAndroidTest (+assembleRelease only when signing configured and
no `--apk`), test XML totals/failures/errors/skipped, optional live rclone
matrix readiness (`curl --fail` 200/207 timeouts diagnostics free port/start/
stop TERM→KILL bounded trap cleanup/auth), APK discovery/`--apk`, latest
build-tools apksigner portable numeric selection/CN `WebDAV Sync` env
override/print cert SHA256, APK SHA256 + `SHA256SUMS` filename+hash binding,
atomic report, secrets never printed; manual owner release gate remains.

---

## 28. v0.7 Phase 7 review: AUTO-09 MediaStore camera backup source/template + fixes — AUTO-09 Done-with-limits; merged locally at `81f8535`/`ba0445c`; 2026-12-31 (historical; superseded as current by §29)

**Status at Phase 7 (historical; superseded by Phase 8 at `b6c80b1`):** local
mainline `feature/v1-webdav-sync` at `81f8535` (7 commits ahead of
`origin/main` `e83ac33` at the time; docs dirty pending commit/push/CI);
version `0.6.0`/9; `v0.7.0` release pending owner. Media commits linear on QA
merge `c359c13`: `1036c8b` feature (`feat/v07-media`), `0205de4`
review fixes (`feat/v07-media-fix`), merge `ba0445c`, fast-forward
`81f8535` (`feat/v07-media-fix2` P2 guards). Worktree fix2
`/tmp/opencode/wt/v07-media-fix2` XML: **1272 total = 1267 passed + 5
`LiveWebDavTest` skipped, 0 failures/errors, 63 suites**; **main combined
live-rclone verification on `81f8535` passed** (`/tmp/opencode/v07-phase7-live2.log`,
`EXIT:0`): **1272 total = 1271 passed + 1 rclone skip, 0 failures/errors,
63 suites**; lint debug+release clean
(6 pre-existing hints); debug+androidTest APKs built. Review deltas complete:
**no P0/P1**.

**Review status:** 3 specialist reviews of the MediaStore feature/fixes
found **no P0**, with P1s:
- hash dedupe could skip local files/records unsafely (two-way/deletion
  propagation/toggle paths) and re-read/hash cost/perf;
- Android 14 partial media access (`READ_MEDIA_VISUAL_USER_SELECTED`) could
  be treated as full library access;
- `RecoverableSecurityException`/ownership failures and expiry lookup/
  delete failures could throw uncaught;
- MIME/collection corruption and API 26–28 write behavior (JPEG coercion,
  wrong Images/Videos collection, pending flags, top-level dirs);
- camera_backup template claims didn't match upload-only/dedupe behavior;
- dedupe performance on repeated/unreadable reads.

All findings fixed in `0205de4`:
- dedupe after filters before planning keeps lexicographically smallest,
  logs count/example, unreadable files unique via null sentinel, reuses
  persisted `localHash` on unchanged records, persists computed hashes;
  skipped duplicate paths stay in local presence maps and suppress all
  actions/expiry/conflicts while their records are inert/protected (not
  tombstoned/pruned/migrated/baseline-refreshed; safe TWO_WAY+
  propagateDeletions/UPLOAD_ONLY/toggle); local-within-run only, disable per
  rule.
- Android 14 partial selection fails closed with clear IOException + UI
  full-access/settings guidance; runtime permission request includes
  `VISUAL_USER_SELECTED`, status refresh/deny guidance/app-settings button;
  rules savable without permission and sync fails clearly.
- media writes/renames/deletes map `RecoverableSecurityException`/
  ownership failures to distinct clear messages (consent flow not
  implemented, fails safely; delete no throw from API); API<29 writes/
  downloads fail with distinct Android 10+/upload-only/SAF guidance and no
  `WRITE_EXTERNAL_STORAGE`; exact MIME from target extension (PNG/MP4,
  unknown rejected, no JPEG coercion), correct collection, `IS_PENDING`
  set/clear/cleanup, allowed top-level dirs, virtual root fail-closed, rename
  collision/MIME/`RELATIVE_PATH`/cross-collection rejection.
- expiry per-item guards (`single()`/delete failures log error/protect
  record/continue/count failures so completed records merge); MediaStore
  expiry conservatively skipped while any other enabled rule exists.
- template `camera_backup` upload-only photos+videos temp exclusions dedupe
  on clears deleteAfterDays/propagateDeletions/propagateEdits/verifyContents/
  conflict copies; SAF templates clear source; destructive MediaStore
  warnings + API<29 warning; source selector UI/cards/inspector labels/
  dedupe switch.
- `MediaStoreLayout` pure mapping API 29 `RELATIVE_PATH`/legacy `DATA`
  rejecting empty segments, MIME/source filtering, Unicode/safe segments,
  deterministic collision disambiguation, duplicate display names
  `name (id).ext`, per-collection 50k cap+1 overflow clear error, mutation-
  invalidated cache, permission check before cache; `AndroidLocalFs`
  composite routes `mediastore://` + `content://media/...` to MediaStore
  else SAF; `MediaStoreSource` sentinels/StateCodec normalization/ConfigArchive
  rejection/`RuleIdentity` source-not-dedupe/`RuleOverlap` shared media
  overlays.

**Delta review:** complete — no P0/P1. Remaining P2 notes/limits:
- Expiry single-item edge and unreadable dedupe re-read were fixed in
  `81f8535`.
- No device/instrumented MediaStore tests — pure JVM `MediaStoreLayoutTest`
  14 (layout/filtering/collision/cap/permissions) and fake-FS
  `EngineSafetyTest` 33 only; instrumented APK compiled, not run.
- Android 14 partial access unsupported for sync; `RecoverableSecurityException`
  consent flow absent (fails safely with clear message); API<29 writes
  unsupported; allowed top-level dirs limited to DCIM/Pictures/Movies/
  Download; 50k per-collection cap; cross-rule SAF↔MediaStore overlap not
  auto-detected (MediaStore expiry skipped with any other rule); skipped
  duplicates unrecorded and may be rehashed later if no record exists;
  legacy `DATA` deprecation.

**Files/tests:** new main file `sync/MediaStoreFs.kt`; changed
`AndroidManifest.xml`, `data/Models.kt`, `data/StateCodec.kt`,
`sync/ConfigArchive.kt`, `sync/LocalFs.kt`, `sync/RuleOverlap.kt`,
`sync/Safety.kt`, `sync/SyncEngine.kt`, `ui/App.kt`,
`ui/RuleTemplatesUi.kt`. Tests: worktree fix2 XML **1272 total = 1267
passed + 5 skipped, 63 suites**; +38 tests/+1 suite vs Phase 6 1234/62 (new
`MediaStoreLayoutTest` 14; changed `WebDavUrlAndCodecTest` 23→27,
`ConfigArchiveTest` 41→42, `AutomationRuntimeTest` 25 unchanged count with
MediaStore assertions, `RuleTemplatesUiTest` 8→12, `SafetyTest` 19→21,
`EngineSafetyTest` 20→33); feature +22/+1 (1256), fix `0205de4` +14 (1270),
fix2 `81f8535` +2 (1272); QA self-tests 172 assertions.

---

---

## 29. v0.7 Phase 8 polish review: certificate expiry warnings + capability report copy/share UI — SEC-05 Done-with-limits, UX-06 Done-with-limits, DAV-01 Partial updated; merged at `b6c80b1`; released in v0.7.0 on 2026-12-31 at `fb1a215` (historical; superseded as current by §§30–31)

**Status (released):** code built into **v0.7.0 released 2026-12-31 at `fb1a215`** (annotated tag `v0.7.0`; GitHub Release published/verified non-draft/non-prerelease; assets `webdav-sync-v0.7.0.apk` 2,565,681 B + `SHA256SUMS`, checksum `ca9bdd1c62fcf0c7b77d8141cafcca11ac6ae933bd2e9d4183b5ccbb736f39bd`, V3 signer DN `CN=WebDAV Sync, OU=Release, O=npnpatidar, L=India, ST=India, C=IN`, cert SHA-256 `b56f9df1b3e937f40c8194752ef3f06732666c7a6bb9a43b85595a5ad3aa948d`); release workflow `52925532793` success; main CI on `fb1a215` green (`52923520195` build + live-webdav); local signed release build on `fb1a215` passed unit/lint/debug/androidTest/assembleRelease (1279 tests, 0 failures; local APK SHA differs from published authoritative CI asset due non-reproducible build, cert SHA matches). **Current main HEAD:** `81ccd57` post-release QA-07 release-check V3 parser hotfix, CI green `52927249026`; post-release docs follow-up pending commit (tag `v0.7.0` remains at `fb1a215`). Version `0.7.0`/10; prior v0.6.0 released 2026-12-29 at `f4ce09a`. Phase 8 commits linear on Phase 7 docs `255d73f`: feature `20d9ed6` (`feat/v07-polish`), merge `b6c80b1`. Worktree polish
`/tmp/opencode/wt/v07-polish` XML: **1279 total = 1274 passed + 5
`LiveWebDavTest` skipped, 0 failures/errors, 64 suites**; **main combined
live-rclone verification on `b6c80b1` passed (`/tmp/opencode/v07-phase8-live.log`, `EXIT:0`)** (1279 total = 1278 passed + 1 rclone skip, 0 failures/errors, 64 suites). +7
tests/+1 suite vs Phase 7 1272/63: new `CertExpiryUiTest` 6, changed
`ServerSettingsUiHelpersTest` 12→13 (+1). Lint debug+release clean (6
pre-existing hints); debug + androidTest APKs built. **Review complete: no
P0/P1.**

**Review status:** 2 specialist reviews of the Phase 8 polish found **no
P0/P1**. Remaining P2 notes/limits:
- `EXPIRING_SOON` warning uses the error red styling rather than a warning/
  amber color.
- Stale custom CA expiry warning can linger briefly when the same profile's
  CA changes (could clear before reparse; no session cache, cards reparse in
  `LazyColumn` on dispose/re-enter).
- `CertExpiryUi` direct huge-input size cap is applied after `trim`/
  `isBlank` (App paths are bounded so this is a direct-call edge).
- Share-failure clipboard fallback is marked with error color even though the
  copy succeeded.
- No Compose instrumentation tests for warnings, clipboard, share chooser,
  Activity-context `FLAG_ACTIVITY_NEW_TASK` branch or liveRegion feedback.
- Pinned server certificate stores only a SHA-256 fingerprint, so its expiry
  is reported `UNKNOWN` with no warning (documented limitation).

**Scope delivered:** new pure `ui/CertExpiryUi.kt` helpers parse X.509 expiry
from PEM/DER/bare Base64/PKCS#12 client chains through existing `TlsCertificates`
helpers/fixtures with an injected clock, configurable 30-day default
threshold, statuses OK/EXPIRING_SOON(days)/EXPIRED/UNPARSEABLE/UNKNOWN, leaf
selection for chains, earliest expiry for custom CA bundles, ceil-day/
boundary/overflow guards; malformed/blank input never throws; warning strings
carry only safe labels/local dates. Server settings TLS section shows
informational (non-save-blocking) warnings for custom CA bundles and client
cert chains after off-main decrypt/validation; server cards show an async
off-main custom CA warning (no client cert there); rotation remains manual
via existing import/replace/remove; pinned fingerprint-only is UNKNOWN.
`CapabilityReportDialog` adds Copy/Share buttons using sanitized
`capabilityReportClipboardText`/`capabilityReportShareText` builders
(allowlisted structured data, no URLs/credentials/server free text,
Unicode/surrogate/caps), hidden when no report exists; clipboard/
`ACTION_SEND` chooser uses `runCatching` and `FLAG_ACTIVITY_NEW_TASK` only
when no Activity; share failure falls back to clipboard with inline accessible
`liveRegion` feedback/error color; FlowRow labels/descriptions and pure
`ServerSettingsUi` action/feedback helpers. Statuses: SEC-05
Done-with-limits, UX-06 Done-with-limits, DAV-01 Partial updated (copy/share
UI limitation removed; deep probe/partial PUT/digest/sync-collection
advertised-only/no REPORT trial remain).

**Files/tests:** new main `ui/CertExpiryUi.kt`, new test
`CertExpiryUiTest.kt` (6); changed `ui/App.kt`, `ui/ServerSettingsUi.kt`,
`ServerSettingsUiHelpersTest.kt` (12→13). Worktree polish XML **1279 total =
1274 passed + 5 skipped, 64 suites**; main combined live-rclone verification
on `b6c80b1` passed (`/tmp/opencode/v07-phase8-live.log`, `EXIT:0`): 1279 total = 1278 passed + 1 rclone skip, 0 failures/errors, 64 suites.
**Post-release QA-07 hotfix (`81ccd57`, on `origin/main`):** `scripts/release-check.sh` failed APK signature verification on the real v3-only v0.7.0 release APK because it accepted only legacy `Signer #N` output; fixed to accept both `Signer #N certificate ...` (v1) and `Vx.y Signer: certificate ...` (v2/v3), deduplicate repeated signer DN/SHA-256 entries in mixed output, require every signer CN to match `--expected-cn`/`RELEASE_CHECK_EXPECTED_CN`, ignore SHA-1/MD5 digest lines, and print each signer cert SHA-256. Self-tests expanded 172→220 assertions (v3-only, real v0.7.0 sample, mixed dedupe, multi-signer, missing/SHA-1-only/no-signer, env CN, etc.) passing; actual real v0.7.0 APK parsing now passes the APK signature check. Script 1422 lines; hotfix CI run `52927249026` green; local worktree clean-git check failure was only because the tested tree was dirty. Tag `v0.7.0` remains at `fb1a215` (hotfix and docs follow-up not in tag; normal post-release state).

Release metadata: version `0.7.0`/10; released at `fb1a215` (tag `v0.7.0`); historical pre-v0.8 main HEAD `81ccd57` (post-release QA-07 hotfix, CI green `52927249026`) then post-release docs `7017f67` on `origin/main`.

## 30. v0.8 Phase 1a review: performance harness and seeded fuzz/property tests — ARCH-07 Done-with-limits/Partial, QA-04 Done-with-limits/Partial; commit `73097dc` (`feat/v08-perf-fuzz`); merged into local HEAD `c88a7b9`; unreleased (version `0.7.0`/10; `v0.8.0` pending owner)

**Status:** code merged locally at `c88a7b9` on branch `feature/v1-webdav-sync` (4 ahead of `origin/main` `7017f67`; no local `main`; docs pending commit/push/CI). Worktree `/tmp/opencode/wt/v08-perf-fuzz` XML: **1295 total = 1290 passed + 5 `LiveWebDavTest` skipped, 0 failures/errors, 66 suites** (+16 tests/+2 suites over v0.7.0 1279/64: new `PerformanceHarnessTest` 9, `FuzzPropertyTest` 7). Main combined live-rclone verification on `c88a7b9` passed (`/tmp/opencode/v08-phase1-live.log`, `EXIT:0`): 1347 total = 1346 passed + 1 rclone skip, 68 suites; lint clean (6 hints); debug+androidTest APKs built.

**Review status:** 1 specialist review of the performance/fuzz work found **no P0/P1**. Remaining P2 notes:
- Performance report write is non-atomic (a crash/interruption can leave a partial report file).
- `scripts/perf-harness.sh` report extraction parses JUnit XML with formatter-sensitive assumptions (Gradle/JUnit formatting changes could break extraction).
- Some `perf-harness.sh` flags have no self-tests (no dedicated script test harness covering all combinations).
- Fuzz properties include a wall-clock budget assertion (slow/loaded CI hosts could make it flaky).
- Fuzz/property reference oracle shares filter methods with production in places (less independent than a separate oracle).

**Scope delivered:** `PerformanceHarnessTest` 9 deterministic benchmarks: 10k/100k planner trees, encrypted conflict-heavy planning, 50k file filters, 10k-entry multistatus XML, 16 MiB streaming hash, 10k Unicode URLs/paths, 5k URL normalization, 10k StateCodec; generous thresholds (~6 s) and `PERF` markers. Main XML suite time 3.081 s; full `perf-harness.sh` report suite_time 2.525 s with marker elapsed 55–769 ms against 10–15 s ceilings. Executable `scripts/perf-harness.sh` (254 lines) supports `--quick`, `--report <path>` (and `--report=`), `--root <dir>`, `--ambient-env`/`--no-project-env`, `--help`; runs only `PerformanceHarnessTest` with rerun/no-daemon/plain, extracts per-test timings + PERF markers without secrets, exits Gradle status. `FuzzPropertyTest` 7 seeded deterministic tests: file filter never throws/invalid fails closed, Planner invariants across modes/encrypted/tombstones/filters, hostile XML depth/node caps, URL/path roundtrip/no double encoding, StateCodec corrupt JSON fallback, pre-KDF ConfigArchive malformed headers, LogRedaction random-secret leak; ~1.876 s in main XML. Statuses: ARCH-07 Done-with-limits/Partial, QA-04 Done-with-limits/Partial.

**Files/tests:** new test `PerformanceHarnessTest.kt` (9), `FuzzPropertyTest.kt` (7), executable `scripts/perf-harness.sh` (254 lines). Not covered: no script self-tests for all flags, formatter-sensitive XML parsing, non-atomic report, no PBKDF2 benchmark/fuzz, wall-clock fuzz assertion, shared filter reference oracle, remaining fuzz surfaces (sidecar/chunk manifests, conflict policy matrix, version rotation, KeyStore crypto).

## 31. v0.8 Phase 1b review: quota preflight, checksum verification and server presets/fallbacks — DAV-08 Done-with-limits/Partial, DAV-09 Done-with-limits/Partial, DAV-13 Partial/Done-with-limits; feature `1515a11` (`feat/v08-dav`), review fixes `56aae78` (`feat/v08-dav-fix`), merge `c88a7b9`; unreleased (version `0.7.0`/10; `v0.8.0` pending owner)

**Status:** merged locally at `c88a7b9` on branch `feature/v1-webdav-sync` (4 ahead of `origin/main` `7017f67`; no local `main`; docs pending commit/push/CI; **unreleased**). Worktree `/tmp/opencode/wt/v08-dav-fix` XML: **1331 total = 1326 passed + 5 `LiveWebDavTest` skipped, 0 failures/errors, 66 suites** (+52 tests/+2 suites over v0.7.0 1279/64: new `QuotaAndChecksumTest` 33, `ServerPresetsTest` 11; changed `ConfigArchiveTest` 42→43, `PropfindParserTest` 19→20, `ServerSettingsUiHelpersTest` 13→14, `WebDavClientTest` 72→74, `WebDavUrlAndCodecTest` 27→30). **Main combined live-rclone verification on `c88a7b9` passed** (`/tmp/opencode/v08-phase1-live.log`, `EXIT:0`): **1347 total = 1346 passed + 1 rclone skip, 0 failures/errors, 68 suites**; lint clean (6 hints); debug+androidTest APKs built.

**Review status:** 3 specialist reviews of DAV-08/09/13 found **no P0**, with P1s plus P2s fixed in `56aae78`; delta verification of the fixes complete: **no P0/P1**. P1s fixed:
- Upload checksum mismatch could lose the protection on the next run: corrupt remote could be silently accepted as a `BASELINE`/cleaned record. Fixed by persisting `SyncedFileRecord.integrityMismatch=true` (StateCodec/ConfigArchive legacy default false), Planner conflict/local-only re-upload/no local deletion behavior, no conflict-copy/restore of corrupt remote, explicit KEEP_LOCAL/KEEP_REMOTE resolution exits safely, and verified transfer replaces the marker cleanly.
- Encrypted/padded quota undercount: planned wire-byte calculations now use exact WDS3/WDS4 padded encrypted sizes for uploads, replace uploads and conflict copies (and budget decrements use actual `remoteSize`).
- Associated P2s from the reviews fixed in `56aae78` (quota/preset hardening).

Remaining P2 note from delta verification:
- Double late-quota skip note: when a late conflict triggers a lazy quota fetch/block, the note can be emitted twice in the combined log/summary path. Harmless duplicate wording; documented.

**Scope delivered:** DAV-08 `sync/Quota.kt` `QuotaResult`/`QuotaPreflight`/formatting/IEC/used%/validation/overflow; `uploadWireBytes` WDS3/WDS4 padded encrypted sizes for uploads/replace/conflict copies; late-conflict lazy quota budget/fail-open note; `WebDavClient.fetchQuota` non-mutating Depth-0 root quota-only PROPFIND structured unsupported/malformed/HTTP/network result + cancellation propagation/interrupted mapping/redirect diagnosis; engine preflight once per rule when uploads/replace/conflict copies planned & persisted `quotaSupported != false`, blocks all planned uploads/replace/conflict-copy uploads before MKCOL/transfer when remaining < planned wire bytes, records/protects paths, downloads/deletes continue, actual `quotaBlockedUploads`, exact message, unknown/unsupported/fetch error/unknown-size fail open with note (known lower-bound overflow blocks), remaining budget decremented by actual remote size; worker quota-only failures immediate FAILURE vs mixed bounded retry; quota-specific notification remediation hint + privacy-safe worker log hint; UI quota lines IEC/% cards/form/report/share `reported at last connection test`. Limits: no Depth-1 quota fallback, no cross-rule cache, no periodic refresh/stale race, 206 Digest ignored, no rollback of corrupt remote object.
DAV-09 `sync/Checksum.kt` strict `getcontentmd5` hex/base64 MD5, RFC 3230 `Digest` headers comma lists/base64/hex/aliases/unknown/malformed/oversize caps, generic `checksum` `alg=digest` (+digest XML alias parsed not requested), strongest SHA-512>SHA-256>MD5, constant-time compare, streaming helpers/`DigestSet` cached/reset for replays; `Want-Digest sha-256,md5` GET/PUT/HEAD; PropfindParser requests getcontentmd5+checksum, parses getcontentmd5/checksum/digest, malformed ignore note; `RemoteEntry` checksum optional; client checksum-aware GET/PUT/HEAD/Range/Full/Partial/Head/GetResponse/PutResult hooks preserving legacy APIs + RemoteApi defaults; engine verifies downloads listing + Full GET response Digest over raw wire bytes before decrypt/promote (ciphertext encrypted), mismatch discards temp/protects record/old local untouched/no record; persistent `integrityMismatch` marker behavior above; upload verifies PUT response checksum over actual wire bytes incl encrypted/spooled/replayed digest-auth/417, ambiguous recovery HEAD checksum when present, mismatch fails safe/no record; 206 partial response Digest documented ignored while listing checksum still applies. Limits: no vendor Nextcloud/OC props, capability fields stay unknown, legacy APIs unchanged, corrupt remote not auto-deleted, streaming verify cancellation limit, marker requires explicit conflict resolution/transfer.
DAV-13 `sync/ServerPresets.kt` `STANDARD`/`LEGACY_WEAK_ETAG`/`HTTP1_CONSERVATIVE`/`LEGACY_COMPAT`/`NO_DEPTH0_STAT` explicit field-only apply preserving other fields, exact changes/risk/resulting active limits/retained-risk notes, detect exact/custom mismatch, recommendations filter active/no-op/healthy/unknown never auto-applied; `ServerProfile` fields `allowWeakServerEtags=false`/`disableDepth0Stat=false` StateCodec/ConfigArchive strict/legacy defaults, corrupt non-boolean fails profile decode; engine effective weak=rule OR profile; `disableDepth0Stat` skips post-upload stat baseline and pre-mutation stat replace/delete/conflict fail-closed unless weak compat on; same-size remote edit risk window before next listing documented/tested; UI preset selector scrollable confirmation dialog exact changes/resulting active limits/risk, apply recommended only if report suggests + confirmation targeting next applicable preset, active preset/limits form/cards/report hints. Limits: no silent fallback, no rule rewriting, no Compose instrumentation tests.

**Files/tests:** new main `sync/Quota.kt`, `sync/Checksum.kt`, `sync/ServerPresets.kt`; changed `data/Models.kt`, `data/StateCodec.kt`, `sync/ConfigArchive.kt`, `sync/Planner.kt`, `sync/PropfindParser.kt`, `sync/SyncEngine.kt`, `sync/WebDavClient.kt`, `ui/App.kt`, `ui/ServerSettingsUi.kt`, `worker/NotificationContent.kt`, `worker/SyncWorker.kt`; new tests `QuotaAndChecksumTest.kt` (33), `ServerPresetsTest.kt` (11); changed tests `ConfigArchiveTest.kt` (42→43), `PropfindParserTest.kt` (19→20), `ServerSettingsUiHelpersTest.kt` (13→14), `WebDavClientTest.kt` (72→74), `WebDavUrlAndCodecTest.kt` (27→30), `EngineTestSupport.kt`.

Release metadata: version remains `0.7.0`/10; **v0.8 Phase 1 unreleased** merged locally at `c88a7b9` (4 ahead of `origin/main` `7017f67`; docs pending commit/push/CI; `v0.8.0` pending owner); historical v0.7.0 released at `fb1a215` (tag `v0.7.0`).


## 32. v0.8 Phase 8b review: per-profile and per-rule bandwidth limits — XFER-04 Done-with-limits/Partial; feature `5f65bbe` (`feat/v08-bandwidth`), review fixes `3fad070` (`feat/v08-bandwidth-fix`), merge `8ab3752`; unreleased (version `0.7.0`/10; `v0.8.0` pending owner) (historical; superseded as current by §§33–35)

**Status:** merged locally at `8ab3752` on branch `feature/v1-webdav-sync` (3 ahead of `origin/main` `7781f62`, the Phase 1 docs/PR base; no local `main`; docs pending commit/push/CI; **unreleased**). Worktree `/tmp/opencode/wt/v08-bandwidth-fix` XML: **1402 total = 1397 passed + 5 `LiveWebDavTest` skipped, 0 failures/errors, 70 suites**. **Main combined live-rclone verification on `8ab3752` passed** (`/tmp/opencode/v08-bandwidth-live.log`, `EXIT:0`): **1402 total = 1401 passed + 1 rclone skip, 0 failures/errors, 70 suites**; lint debug+release clean (6 pre-existing hints); debug+androidTest APKs built. +55 tests/+2 suites vs Phase 1 `7781f62` 1347/68: new `BandwidthTest` 33 (1.731 s), `BandwidthUiTest` 5 (0.015 s); changed `ConfigArchiveTest` 43→44, `RulesAndWorkerTest` 44→46 (+2; Phase 1 documentation listed 45 but the base `7781f62` test/XML count is 44), `WebDavClientTest` 74→86, `WebDavUrlAndCodecTest` 30→32. Main XML total ~187.7 s; worktree ~136.5 s.

**Review status:** 3 specialist reviews (safety, implementation, tests/docs) found **no P0**, with one P1 and associated P2s fixed in `3fad070`; **delta verification complete: no P0/P1, all P1/P2 closed**. Author was a different agent from reviewers. P1 fixed:
- Production pause/cancel did not interrupt bandwidth waits: `BandwidthRuntime` was not wired from production `RemoteFactory`→factory→`WebDavClientConfig`→`WebDavClient`, and pause/cancel did not release limiter waits. Fixed by passing the real runtime through production wiring, wiring engine `TransferControl` pause/cancel to cooperative **release** and coroutine-job cancellation to hard-cancel+release, re-checking predicates every ≤50 ms slice, and keeping uploads safe: **uploads never abort mid-PUT** (pause/cancel releases pacing so the current PUT finishes intact at link speed and the engine stops at the next safe file boundary; no partial remote overwrite), while **downloads** release pacing and finish quickly with clean temp/resume state and worker cancellation hard-aborts waits with existing temp/resume cleanup. In-flight files still transfer remaining bytes at full link speed on pause/cancel (bounded by network, not the cap).

P2s fixed in `3fad070`:
- Limiter debt refund on aborted wait/throw/release made synchronized with no double refund; skip pacing; write bounds validation before sleeping/overflow; len==0 no-op; real-time concurrency test flake made deterministic; `resolveConflicts` metered limits wired from UI (`SyncViewModel.currentNetworkMetered`/pure `networkMeteredFromState`); sampled-once network profile documented (`resolveMeteredNetwork` precedence, worker live snapshot + conservative metered fallback, manual `KEY_METERED_NETWORK` hint fallback; mid-run Wi-Fi→mobile handoff keeps sampled limits until next run); corrupt persisted bandwidth values fail open to unlimited/inherit documented; added missing tests (worker hint precedence, VM helper, factory→client integration, injected cancel predicate, encrypted/quota/checksum composition, 206 shared limiter, control bypasses stat/probe/quota/MOVE/COPY).

Remaining P2 note from delta verification (doc-only):
- `sync/Bandwidth.kt:45` KDoc still labels the `cancelled` predicate “test-only” although production download hard-cancel now uses it (`WebDavClient.kt:227`), contradicted by `Bandwidth.kt:188-190,228-232`. No runtime impact; documentation cleanup for a future touch.

**Scope delivered:** units KiB/s (1024 B/s), `0`=unlimited, valid range 0..1_000_000; `AppSettings` 4 global fields appended (`uploadLimitKiBps`, `downloadLimitKiBps`, `meteredUploadLimitKiBps`, `meteredDownloadLimitKiBps`, default 0); `FolderRule` 4 nullable overrides appended (`null`=inherit global, explicit `0`=unlimited); StateCodec invalid/negative/wrong-type→0, above max clamp, rule invalid/out-of-range/string→null/inherit preserving explicit 0, corrupt settings fail-closed retained; ConfigArchive strictly rejects out-of-range globals/rule overrides (null/0/max valid); `RuleIdentity.sameIdentity` excludes all bandwidth fields (edits never clear records); FormPreservation/templates preserve values. `sync/Bandwidth.kt`: pure `BandwidthLimits`/`Bandwidth.resolve` effective global vs per-rule + `meteredNetwork` (unmetered/Wi-Fi vs metered/mobile; conservative unknown/missing/disconnected→metered), validation/formatting/summaries, `BandwidthRuntime`; token-bucket `BandwidthLimiter` burst `min(rate, 64 KiB)`, thread-safe aggregate reservation, injectable monotonic clock/sleep, ≤1 MiB chunking, ≤50 ms interrupt-aware sleep slices, unlimited no-op fast path, synchronized no-double debt refund on aborted wait/throw/release, overflow-safe; one upload + one download limiter per WebDavClient/rule run shared across streams/transfers; `ThrottledInputStream`/`ThrottledOutputStream` (+okio sources/sinks) pace read/write/skip, mark/reset delegates/re-paces, write validates off/len/overflow before sleeping, len==0 no-op, close/flush/error propagation. Only PUT request bodies and GET/Range response bodies throttled (wire bytes incl encrypted ciphertext); control requests/headers/probes/stat/quota picker connection-test/MKCOL/DELETE/COPY/MOVE/PROPFIND never throttled; composes progress/checksum/DigestSet/quota/safety. UI: Settings “Bandwidth limits” card 4 validated KiB/s fields (0 unlimited) with help explaining body-only transfers/shared per-run limits/schedules-conditions gate runs (no separate bandwidth schedule/window); FolderForm per-rule override toggle/fields blank=inherit/0=unlimited/global defaults shown/validation/preview; effective summaries/review/conditions card chip/inspector; pure `ui/BandwidthUi.kt` + tests; no Compose instrumentation.

**Limits:** no cross-rule concurrency (rules sequential, fresh limiters per rule run); pause/cancel upload finish-at-link-speed residual (current PUT finishes intact, no partial remote overwrite); network profile sampled once per run (mid-run Wi-Fi→mobile handoff keeps sampled limits until next run); corrupt persisted bandwidth values fail open to unlimited/inherit; no separate bandwidth schedule/window; no Compose/device instrumentation tests.

**Files/tests:** new main `sync/Bandwidth.kt`, `ui/BandwidthUi.kt`; changed `data/Models.kt`, `data/StateCodec.kt`, `sync/ConfigArchive.kt`, `sync/WebDavClient.kt`, `sync/WebDavClientConfig.kt`, `sync/SyncEngine.kt`, `worker/SyncWorker.kt`, `ui/SyncViewModel.kt`, `ui/App.kt`; new tests `BandwidthTest.kt` (33), `BandwidthUiTest.kt` (5); changed tests `ConfigArchiveTest.kt` (43→44), `RulesAndWorkerTest.kt` (44→46), `WebDavClientTest.kt` (74→86), `WebDavUrlAndCodecTest.kt` (30→32). Not covered on this host: real Compose Settings/FolderForm card rendering/focus/large-font UI, on-device network-metered detection (`ConnectivityManager`/active-network snapshot), real network pacing/throughput accuracy/long sleeps, production WorkManager/coroutine cancel flow on device, cross-rule concurrency (not implemented), mid-run handoff profile change (sampled once by design), separate bandwidth schedule/window (not implemented).

Release metadata: version remains `0.7.0`/10; **v0.8 Phase 8b unreleased** merged locally at `8ab3752` (3 ahead of `origin/main` `7781f62`; docs pending commit/push/CI; `v0.8.0` pending owner); Phase 1 at `c88a7b9`/`7781f62` 1347/68 (`REVIEW.md` §§30–31); historical v0.7.0 released at `fb1a215` (tag `v0.7.0`).

## 33. v0.8 Phase 8c review: DAV-02 Slice 1 RFC 6578 sync-collection protocol primitives — DAV-02 Partial (S1 only, default unused); feature `d48e2ca` (`feat/v08-dav02-s1`), review fixes `0d83a02` (`feat/v08-dav02-s1-fix`), merge `9095908`; merged locally at `122dec4` on Phase 8b docs `f100017`; unreleased (version `0.7.0`/10; `v0.8.0` pending owner)

**Status:** merged locally at `122dec4` on branch `feature/v1-webdav-sync` (12 commits / 3 merges ahead of `origin/main` `f100017`; no local `main`; docs pending commit/push/CI; **unreleased**). Worktree `/tmp/opencode/v08-dav02-s1-fix.log` XML (at `0d83a02`): **1450 total = 1445 passed + 5 `LiveWebDavTest` skipped, 0 failures/errors, 71 suites** (+48 tests/+1 suite over Phase 8b `f100017` 1402/70: new `SyncCollectionTest` 48, 0.149 s on main XML). **Main combined live-rclone verification on `122dec4` passed** (`/tmp/opencode/v08-phase2-live.log`, `EXIT:0`): **1525 total = 1524 passed + 1 rclone skip, 0 failures/errors, 75 suites**; lint debug+release clean (6 pre-existing hints); debug+androidTest APKs built. No production behavior change: module default unused.

**Review status:** 3 specialist reviews (spec/design, implementation, tests/docs) found **no P0**, with P1s plus P2s fixed in `0d83a02`; delta verification of fixes complete: **no P0/P1**. Author was a different agent from reviewers. P1s fixed:
- Missing ancestor/descendant and contradictory-delta validation: removed collection + changed member/descendant and contradictory trees were accepted (changed file + descendant remains allowed per RFC 6578 §3.5.1/3.5.2). Fixed with hierarchy validation rejecting contradictory cases via `CONTRADICTORY_HREF`.
- Missing initial-sync context: `parse` lacked `initialSync`; removed entries are prohibited on initial sync (RFC 6578 §3.4). Fixed with `initialSync` context (`INITIAL_SYNC_REMOVED_ENTRY`), wrong-namespace fail-closed (`WRONG_NAMESPACE`), token-only response OK, non-DAV response ignored.
- Fallback/truncation fields were left populated/usable-looking; error-body raw flags were not status-gated; all-404 propstat handling was wrong. Fixed by clearing fallback/truncation/error fields with `ok && complete` gating docs, status-gating error flags, treating all-404 propstat as changed entry `propsUnavailable=true`, plus XML robustness, padded token/href rejection, negative size -1, and stronger tests.

P2s addressed in `0d83a02`: stricter-than-RFC shapes documented, XML strictness edges (comments/CDATA/PIs/duplicate attrs/declarations/entities), stream over-read/zero-read bounds, mixed-text CDATA whitespace preserved, padded token/href rejected (KDoc aligned), surrogate collision/timing, negative `getcontentlength` → -1, token equality validates both, test gaps closed.

Remaining P2 notes from delta verification:
- Minor test gaps: non-DAV `responsedescription` and stream initial-sync removal cases not directly tested.
- Expanded-name duplicate attributes via different prefixes not covered as a dedicated test.
- Hierarchy validation prefix allocation is bounded but implementation detail; no P0/P1 behavior issue.

**Scope delivered (S1 only, default unused, zero behavior change):** new `sync/SyncCollection.kt`, `SyncCollectionTest` 48: `buildReportBody(syncToken, syncLevel, limit)` RFC 6578 §6.1 element order/DAV namespace/escaped opaque token/empty initial/`1|infinite`/optional `nresults` 1..100000/existing PROPFIND property set (`resourcetype, getcontentlength, getlastmodified, getetag, getcontentmd5, checksum`); constants `REPORT_METHOD`, `REPORT_DEPTH 0`, `CONTENT_TYPE`, caps matching parser/client; `SyncLevel` + `syncLevelFor(recursive)`; strict bounded namespace-aware `parse(xml, requestPath, expectedOrigin?, limits?, initialSync=false)` + InputStream overload → `SyncCollectionResponse`; changed `SyncCollectionEntry` (href/relativePath, size -1 unknown, raw+parsed lastModified, isCollection/isDirectory, etag, checksum, malformed/`propsUnavailable`); report-only `SyncCollectionRemoved` top-level 404 no propstat (no remote delete synthesis/descendant expansion); child 403 `supported-report`/`sync-traversal-supported` fallback; request-URI 507 truncation `truncated/complete/nextSyncToken`; duplicate/contradictory hierarchy `CONTRADICTORY_HREF`; `initialSync` removal/wrong namespace fail-closed; same-origin absolute href + strict decoded href descendant validation; XML hardening/caps; token helpers `validateSyncToken`/`isValidSyncToken`/`syncTokensEqual` (constant-time approximate; validates both); status-gated error helpers `parseErrorBody`/`isTokenExpiredResponse`/`isLimitExceededResponse`/`classifyHttpError`; padded token/href rejected; negative size -1; `ctag` removed from DAV-02 wording (non-standard). Intentional fail-closed strictness: multi-href responses, query/fragment hrefs, token `#`, padded token/href, non-declaration PIs rejected.

**Limits/follow-ups:** no `WebDavClient`/`RemoteApi` REPORT transport/retry idempotence/MockWebServer matrix (S4); no token/snapshot store/merge/reconciliation (S2/S3); no engine opt-in/fallback/safety wiring (S5); callers must pass origin + apply `SafetyPaths`/rule-root; removed collections reported only; no sync-token logging/redaction integration; parser cannot prove server completeness on initial reports (S2/S5 contract + periodic full reconciliation); owner decisions pending (opt-in exposure/fallback/removal confirmation/staleness/token persistence; research `/tmp/opencode/dav02-dav07-research.md`, `PLAN.md` §8 R20) with technical recommendations recorded, none claimed decided.

**Files/tests:** new main `sync/SyncCollection.kt`; new test `SyncCollectionTest.kt` (48). Not covered on this host: real RFC 6578 server positive matrix (live rclone lacks REPORT → 405; MockWebServer/fakes primary), REPORT transport/retry, token store/snapshot reconciliation/engine fallback/safety wiring, token logging/redaction.

Release metadata: version remains `0.7.0`/10; **v0.8 Phase 8c unreleased** merged locally at `122dec4` (12 commits / 3 merges ahead of `origin/main` `f100017`; docs pending commit/push/CI; `v0.8.0` pending owner); Phase 8b historical `8ab3752` 1402/70 (`REVIEW.md` §32); Phase 1 `c88a7b9` 1347/68 (§§30–31); historical v0.7.0 released at `fb1a215` (tag `v0.7.0`).

## 34. v0.8 Phase 8c review: DAV-07 L1 RFC 4918 LOCK/UNLOCK protocol primitives — DAV-07 Research (L1 pure primitives only; not wired); feature `25f54bc` (`feat/v08-dav07-l1`), review fixes `c6302be` (`feat/v08-dav07-l1-fix`) and `9a3d701`, merge `910d62c`; merged locally at `122dec4`; unreleased (version `0.7.0`/10; `v0.8.0` pending owner)

**Status:** merged locally at `122dec4` (same branch/base as §33; **unreleased**; no behavior/capability/UI/storage change). Worktree `/tmp/opencode/v08-dav07-l1-fix.log` XML (at `9a3d701`): **1422 total = 1417 passed + 5 `LiveWebDavTest` skipped, 0 failures/errors, 71 suites** (+20 tests/+1 suite over Phase 8b base 1402/70: new `DavLockTest` 19, 0.687 s on main XML; changed `DavConditionalTest` 5→6, 0.042 s). **Main combined live-rclone verification on `122dec4` passed** (`/tmp/opencode/v08-phase2-live.log`, `EXIT:0`): **1525 total = 1524 passed + 1 rclone skip, 0 failures/errors, 75 suites**; lint debug+release clean (6 pre-existing hints); debug+androidTest APKs built.

**Review status:** 3 specialist reviews found **no P0**, with a P1 plus P2s fixed in `c6302be`; delta review found a remaining P1 + P2 fixed in `9a3d701`; quick delta verification complete: **no P0/P1**. Author was a different agent from reviewers. P1 fixed:
- Quadratic XML text accumulation in parser: fixed with linear `StringBuilder` accumulation and cap enforcement (no quadratic growth on many alternating text/comment/CDATA chunks), plus linear performance test.
- Delta P1: `validateHref` did not enforce RFC 3986 percent-escape validity for `lockroot`/`DAV:error` hrefs. Fixed in `9a3d701` with malformed percent escapes rejected; also strict propstat status-line leniency fixed.
- P2s fixed in `c6302be`: stream cap over-read (bounded reads never over-read), `parseTimeout` trim/control handling, malformed percent escapes rejected in `DavLock` + `DavConditional` parity, XML well-formedness strictness (comments/closing tags/PIs/declarations/DTD/entities), all-`lockentry` cap (not only returned entries), bounded `parseLockDiscoveryFromMultistatus`/`parseSupportedLockFromMultistatus`, strict error content models/href association/status mapping (`expectedConditionsForHttpStatus`, non-standard `no-such-lock` ignored/documented), case-insensitive ABNF literals, redacted `toString` (no token leak), Depth infinity explicit-only exposure, docs/tests/fuzz.

Remaining P2 notes from quick delta:
- `%Z` malformed percent-escape test gap only (no production issue found).

**Scope delivered (L1 only, not wired):** new `sync/DavLock.kt`, `DavLockTest` 19, `DavConditionalTest` 5→6: pure RFC 4918 LOCK create/refresh + UNLOCK builders, strict XML escaping, explicit required `Depth` enum validation (infinity explicit-only warning; future engine must enforce Depth 0 file-only, never lock unmapped/root — unmapped LOCK creates empty resource), validated Timeout bounds (`Second-N` 1..2^32-1, case-insensitive ABNF; `Second-0` rejected documented stricter fail-safe), body-less refresh with `If: (<token>)`, strict `Lock-Token` Coded-URL; token validator parity with `DavConditional` absolute-URI + RFC 3986 percent-escape validation (both modules updated: malformed `%` escapes rejected); bounded namespace-aware parsers for `lockdiscovery`/`supportedlock`/`DAV:error` (String/InputStream; strict XML well-formedness, DTD/entity rejection, caps); bounded PROPFIND multistatus extraction `parseLockDiscoveryFromMultistatus`/`parseSupportedLockFromMultistatus`; strict error content models/`hrefsByCondition`/status mapping `expectedConditionsForHttpStatus`; models `LockScope`/`LockDepth`/`LockType`/`LockTimeout`/`ActiveLock`/`LockDiscovery`/`SupportedLockInfo`, fail-closed capability helpers, timeout expiry/refresh-margin helpers; redacted `toString`. No behavior/capability/UI/storage change.

**Limits/follow-ups:** L2 capability/state persistence (`ServerCapabilities` scopes/`lockDiscoverySupported`, opt-in rule flag/lease codec/archive) deferred; L3+ WebDavClient/RemoteApi methods/retry/status mapping/engine lock coordination deferred/research (recommendation: research/defer engine locking; live rclone v1.76.1 LOCK non-compliant bare numeric tokens/404 lockdiscovery/201 existing LOCK — strict rejection; locks advisory RFC 4918 §7.2; keep strict `DavConditional`; file Depth 0 exclusive only if ever wired; keep `If-Match`; narrow 405/501/415 fallback only; abort on 423/412/409/auth/noncompliant/lost; UNLOCK finally; no auto-retry LOCK); multistatus matching exact validated href equality no normalization/trailing-slash equivalence; owner decisions pending (go-no-go/noncompliant policy/UI visibility/templates; research `/tmp/opencode/dav02-dav07-research.md`, R20) with technical recommendations recorded, none claimed decided.

**Files/tests:** new main `sync/DavLock.kt`; changed `sync/DavConditional.kt`; new test `DavLockTest.kt` (19); changed `DavConditionalTest.kt` (5→6). Not covered on this host: positive live compliant LOCK server (rclone non-compliant strict rejection only), client/engine locking/L2 persistence, real device/Compose UI/capability report lock display.

Release metadata: version remains `0.7.0`/10; **v0.8 Phase 8c unreleased** merged locally at `122dec4` (12 commits / 3 merges ahead of `origin/main` `f100017`; docs pending commit/push/CI; `v0.8.0` pending owner); Phase 8b historical `8ab3752` 1402/70 (§32); Phase 1 `c88a7b9` 1347/68 (§§30–31); historical v0.7.0 released at `fb1a215` (tag `v0.7.0`).

## 35. v0.8 Phase 8c review: XFER-09 transfer diagnostics + ARCH-08 local sync metrics/history — XFER-09 Done-with-limits/Partial, ARCH-08 Done-with-limits/Partial; feature `25cde1e` (`feat/v08-metrics`), review fixes `42c7118` (`feat/v08-metrics-fix`), `4294241`, `43b59f2`; merge `122dec4`; merged locally at `122dec4`; unreleased (version `0.7.0`/10; `v0.8.0` pending owner)

**Status:** merged locally at `122dec4` (same branch/base as §33; **unreleased**). Worktree `/tmp/opencode/v08-metrics-fix.log` XML (final `43b59f2`): **1457 total = 1452 passed + 5 `LiveWebDavTest` skipped, 0 failures/errors, 73 suites** (+55 tests/+3 suites over Phase 8b base 1402/70: new `TransferDiagnosticsTest` 8, `SyncMetricsTest` 30, `StoreObservabilityTest` 3, plus changed suites; changed suites in main XML: `ConfigArchiveTest` 44→46, `DebugBundleExportTest` 10→11, `DiagnosticsBundleTest` 22→25, `LogRedactionTest` 58→60, `SecurityUiTest` 13→14, `WebDavTransportAndStatusTest` 22→25, `WebDavUrlAndCodecTest` 32→34; support `EngineTestSupport.kt` no count change). **Main combined live-rclone verification on `122dec4` passed** (`/tmp/opencode/v08-phase2-live.log`, `EXIT:0`): **1525 total = 1524 passed + 1 rclone skip, 0 failures/errors, 75 suites**; lint debug+release clean (6 pre-existing hints); debug+androidTest APKs built. New suite timings on main XML: `TransferDiagnosticsTest` 0.003 s, `SyncMetricsTest` 1.216 s, `StoreObservabilityTest` 0.424 s; changed `ConfigArchiveTest` 53.041 s, `DebugBundleExportTest` 1.444 s, `DiagnosticsBundleTest` 2.879 s, `LogRedactionTest` 7.533 s, `SecurityUiTest` 0.059 s, `WebDavTransportAndStatusTest` 1.512 s, `WebDavUrlAndCodecTest` 0.038 s; total XML 189.325 s.

**Review status:** 3 specialist reviews found **no P0**, with P1s + P2s fixed in `42c7118`; delta review found two P1s fixed in `4294241`; second delta review found **no P0/P1 production**, with two P2 test weaknesses fixed in `43b59f2`. Author was a different agent from reviewers. P1s fixed:
- Unbounded persisted/displayed strings: `relativePath`/`ruleId`/`errorClass`/`direction`/`outcome`/`deferredReason` were not capped; server href could be up to 8 MiB; `PreparedRedactor.redactDiagnostics` not chunked; >256 KiB path bypassed dictionary. Fixed in `42c7118` with caps path 512/ruleId 128/enum 64 + control stripping + surrogate-safe truncation, normalization at StateCodec/Store/merge/bundle/UI, chunked redaction.
- Cancellation/mid-run exception lost partial run counters (canned `RunSummary(cancelled=true)`/`errors=1` zeroed counts). Fixed with `RuleRunStats` partial counters + `RuleRunFailure` preserving actual counts and records/stop behavior.
- Empty-state debug bundle shape changed via real UI path (`SecurityUi` always non-null summary). Fixed with null summary when history empty + zero-summary omission, keeping legacy/empty bundle shape unchanged.
- Delta P1s from `SyncedFileRecord.remoteSize=-1`: `ConfigArchive.validateRecord` rejected `<0` (export/import failed) and Planner direct size comparison treated unknown-vs-unknown unchanged/churn. Fixed in `4294241` with separate `DownloadedFile.wireBytes`, `effectiveRecordRemoteSize` preserving non-negative fallback, and diagnostics wire `-1` encrypted unknown only.

P2s fixed in `42c7118`: unknown enum-like values rendered raw/unredacted (now `UNKNOWN` labels normalized), global-cap diagnostics evictions not in `diagnosticsOmitted` (now counted), duplicate quota-blocked conflict diagnostic (single), encrypted unknown-size wire bytes plaintext fallback (now `-1`), retry counter missed Digest replay/OkHttp retry handling (Digest replay/417/range counted; OkHttp-internal transparent retries documented uncounted), Logs card non-scrollable (now inside LazyColumn), repeated DEFERRED rows crowding history (same rule/reason coalesced moved newest/end), test gaps (new StoreObservabilityTest etc.). P2 notes after `4294241` (docs/order/surrogate/deletedExpired+quota tests) addressed; final P2 test weaknesses fixed in `43b59f2` (vacuous eviction test, weak encrypted baseline assertion).

**Scope delivered (XFER-09 + ARCH-08):** new `sync/TransferDiagnostics.kt`: stable error classes/status mapping (401/403/404/408/409/412/413/423/424/429/507/5xx/network/TLS/checksum/protocol/cancel/IO), safe labels, deterministic `formatEntry`/`formatSummary`, bounded collector; per-transfer local-only entries with logical relative path + structured fields (no raw exception prose/URLs/credentials/server bodies); caps 50/run + 100 global, `diagnosticsOmitted` counts per-run + global evictions (except batches without any history metric, documented limitation), logs stay capped 200; engine injectable monotonic clock; retries via `RemoteApi.requestRetryCount` default 0 + WebDavClient interceptor/417/Digest-auth replay/range retries (OkHttp-internal retries uncounted documented); ambiguous PUT recovery separate flag; plaintext vs wire bytes (encrypted unknown `-1`, plain unknown plaintext); checksum verified/resume used/HTTP status/error class/quota/safety/paused/cancelled; failed-attempt bytes excluded; new safe messages 408/412/500/502/504. Debug bundle optional `transferDiagnostics`/`runHistory`/`metricsSummary` redacted NONE/PATHS/STRICT, normalized before dictionary, staged 128 KiB cap, legacy/empty shape unchanged via SecurityUi null summary + zero-summary omission; `LogRedaction.redactDiagnostics`/`redactDiagnostic`/`redactRuleId` chunked + surrogate-safe caps. New `sync/SyncMetrics.kt`: run-history models/aggregation/retention 50 runs, overflow-safe totals, IEC bytes + duration formatting, per-rule summaries/history rows, bounded normalization caps (path 512/ruleId 128/enum 64/control strip/surrogate-safe truncation); new `TransferDiagnosticEntry`/`SyncRunMetric` models; `AppState.transferDiagnostics`/`runMetrics` persisted via StateCodec+Store keys (`transfer_diagnostics_json`, `run_metrics_json`) legacy defaults/corrupt fail-closed/normalization/caps/atomic `recordSyncObservability` with corrupt backup; partial run counters via `RuleRunStats`/`RuleRunFailure` (cancel/exception preserve actual counts, records/stop behavior preserved); `DownloadedFile.wireBytes` separate from non-negative `SyncedFileRecord.remoteSize` (ConfigArchive/Planner invariant preserved); Home summary + recent 3 runs; Logs summary + recent 5 runs + recent 5 diagnostics (card inside LazyColumn) via redacted display paths + SyncPresentation helpers; `UNKNOWN` labels for corrupt enum fields; DEFERRED coalescing same rule/reason moved to newest/end; ConfigArchive excludes observability like logs; no telemetry/network/permissions.

**Limits:** failed-attempt bytes excluded; expiry sweeps/user conflict resolution not individual diagnostics; cancellation before/outside rule may lack history entry; repeated deferrals with changed reason/real run append; batch without history drops global eviction count; OkHttp internal retries uncounted; no archive retention/import; logs remain capped 200; no Compose/device tests.

**Files/tests:** new main `sync/TransferDiagnostics.kt`, `sync/SyncMetrics.kt`; changed `data/Models.kt`, `data/StateCodec.kt`, `data/Store.kt`, `sync/ConfigArchive.kt`, `sync/DiagnosticsBundle.kt`, `sync/LogRedaction.kt`, `sync/SyncEngine.kt`, `sync/WebDavClient.kt`, `ui/App.kt`, `ui/SecurityUi.kt`, `ui/SyncPresentation.kt`, `worker/SyncWorker.kt`; new tests `TransferDiagnosticsTest.kt` (8), `SyncMetricsTest.kt` (30), `StoreObservabilityTest.kt` (3); changed tests `ConfigArchiveTest.kt` (44→46), `DebugBundleExportTest.kt` (10→11), `DiagnosticsBundleTest.kt` (22→25), `LogRedactionTest.kt` (58→60), `SecurityUiTest.kt` (13→14), `WebDavTransportAndStatusTest.kt` (22→25), `WebDavUrlAndCodecTest.kt` (32→34), support `EngineTestSupport.kt`. Not covered on this host: real Compose Home/Logs card rendering/large-font/scroll behavior, on-device DataStore concurrency/crash/process-death verification beyond `StoreObservabilityTest`, full real-server error classification matrix, archive retention/import, device UI/instrumentation tests.

Release metadata: version remains `0.7.0`/10; **v0.8 Phase 8c unreleased** merged locally at `122dec4` (12 commits / 3 merges ahead of `origin/main` `f100017`; docs pending commit/push/CI; `v0.8.0` pending owner); Phase 8b historical `8ab3752` 1402/70 (§32); Phase 1 `c88a7b9` 1347/68 (§§30–31); historical v0.7.0 released at `fb1a215` (tag `v0.7.0`).

## 36. v0.8 Phase 8d review (historical; superseded as current by §§38–39): SYNC-03 authenticated/digest-protected resume sidecars — SYNC-03 Done-with-limits/Partial; feature `33b83ae` (`feat/v08-sync03`), review fixes `e4fae1c` (`feat/v08-sync03-fix`) and `3f6843a`, merge `6028808`; merged locally at `6028808` on Phase 8c docs `983898e`; unreleased (version `0.7.0`/10; `v0.8.0` pending owner)

**Status:** merged locally at `6028808` on branch `feature/v1-webdav-sync` (7 commits ahead of `origin/main` `983898e`; no local `main`; docs pending commit/push/CI; **unreleased**). Main combined live-rclone verification on `6028808` passed (`/tmp/opencode/v08-phase2b-live.log`, `EXIT:0`): **1584 total = 1583 passed + 1 rclone skip, 0 failures/errors, 79 suites**; lint debug+release clean (6 pre-existing hints); debug+androidTest APKs built. Worktree `/tmp/opencode/v08-sync03-fix.log` XML (final `3f6843a`): **1557 total = 1552 passed + 5 `LiveWebDavTest` skipped, 0 failures/errors, 76 suites** (+32 tests/+1 suite over Phase 8c base 1525/75: new `ResumeSidecarTest` 11 at 0.137 s, `CrossRunResumeTest` 30→51 at 46.441 s, support `EngineTestSupport.kt`). Main XML total 200.36 s.

**Review status:** 3 specialist reviews (security/safety, implementation, tests/docs) all found **no P0/P1**, with P2s fixed in `e4fae1c`; delta verification found **one remaining P1** fixed in `3f6843a`; second delta verification complete: **no P0/P1**. Author was a different agent from reviewers. P2s fixed in `e4fae1c`:
- Omitted profile/server/local tree identity in the sidecar binding: added 128-bit profile-bound resume binding (ruleId/profileId/canonical base URL/username/auth scheme/local tree URI/relative+remote path length-prefixed SHA-256, no plaintext; filename key unchanged; rule rename stable).
- Final temp digest not rechecked (concurrent tamper window): added streaming final temp digest re-verification before checksum/decrypt/promote when resumed.
- 7-day retention could be extended by zero-progress refreshes: sidecar refresh progress-gated (only when new bytes appended; no zero-progress retention drift).
- `AndroidResumeKeyProvider` commit result ignored/multi-instance race/per-file Keystore overhead: process-wide-locked/cached key provider with commit check/read-back checks and pure helpers.
- Cancellation during verification orphaned temp: verification cancellation removes candidate temp+sidecar.
- `resumeUsed` not cleared on full-200 reset: reset on full-200.
- Codec allowed weak ETags (engine enforces strong): documented/kept codec tolerance while engine enforces strong-ETag resume eligibility.
- Production key is a wrapped random 32-byte secret (KeystoreCrypto AES-GCM + AAD) not device-backed HMAC: documented as best-effort tamper-evidence.
- Missing/weak tests added.

P1 fixed in `3f6843a`:
- Final digest guard was skipped when `resumeUsed && resumeDigest==null` (ranged retry with `crossRunEligible=false`/key fail-closed). Fixed by maintaining the streaming wire digest for every download temp, always updating/failing closed in `writeRaw`, running final re-verification whenever resumed and failing closed if absent/mismatch; lazy `wa` open avoids zero-byte-retry mtime drift; added full-engine auth/local-tree invalidation and password-absent sidecar tests.

Remaining P2 notes from second delta:
- Sidecar no-base-URL assertion checks hostname only.
- Streaming SHA-256 now runs on every fresh download (bounded/micro overhead).
- Zero-byte `wa` mtime test slightly indirect.

**Scope delivered (Done-with-limits/Partial):** new pure `sync/ResumeSidecar.kt`: deterministic bounded ASCII v2 format magic `WDS-RESUME-SIDECAR` version 2 with ordered fields expected wire size (≤8 GiB), exact received wire-byte count, base64url ETag (≤512 bytes), encrypted flag, full SHA-256 of received partial wire prefix, 128-bit profile-bound resume binding, HMAC-SHA256 tag; `MAX_BYTES=2048`; strict decode rejects legacy v1/unknown versions/truncation/control/non-ASCII/duplicate/reordered/unknown fields/malformed encodings/invalid bounds/missing/wrong-length keys/bad tags and never throws on untrusted input; `DigestAccumulator` streaming SHA-256 bounded buffer (64 KiB default capped 256 KiB), overflow/`maxBytes`, snapshot/incremental; constant-time `MessageDigest.isEqual`. New `sync/ResumeAuth.kt`: `ResumeKeyProvider` injected via `EngineDeps.resumeKeyProvider` default fail-closed `ResumeAuth.FAIL_CLOSED`; production `AndroidResumeKeyProvider` 32-byte per-install SecureRandom secret wrapped with existing `KeystoreCrypto` AES-GCM dedicated AAD `resume-sidecar-key:v1`, app-private SharedPreferences `webdav_sync_resume_auth`/`resume_hmac_key_v1`, process-wide lock/cache/commit-result/read-back checks, corrupt/unreadable regeneration, returns null on Keystore/prefs failure. No plaintext names/password/base URL/account in sidecar; backups excluded (`allowBackup=false`, data extraction rules). Changed `sync/SyncEngine.kt`: cross-run pair validation before any Range append/splice (key present, names/stat, bounded sidecar read, decode/HMAC, metadata match expected size/strong ETag/encrypted flag/128-bit binding, received>0 ≤ expected, temp size exact, positive mtimes ≤7-day age, streaming SHA-256 prefix digest constant-time); invalid/tampered/forged/legacy/unauthenticated pairs discard temp+sidecar full redownload from byte 0; existing target/record untouched; sidecar checkpointed after each response append and refreshed on cancellation/retryable exhaustion only when new bytes appended (progress-gated); torn stale sidecar fails closed; cancellation during verification removes candidate temp+sidecar; every download temp maintains streaming wire digest (cross-run, unknown-size, key-unavailable fallback); `writeRaw` fails closed if digest missing; final temp re-verification runs whenever `resumeUsed`, fails closed if digest absent/mismatch, discards temp+sidecar/no promote/old local+record untouched; encrypted rules digest ciphertext wire bytes; decryption/checksum ordering and DAV-09 checksum verification unchanged; lazy `wa` open on first new byte (zero-byte ranged retries don't bump mtime); `resumeUsed` cleared on full-200 reset; sidecar I/O bounded/private; sweep/7-day expiry preserved; single full streaming prefix digest (no per-chunk digest list, constant bounded sidecar, incremental checkpoints); in-place sidecar rewrite (`wt`) torn writes detected via HMAC/structure.

**Limits:** local attacker with app-private access + app Keystore/process access can forge (best-effort tamper-evidence, no device-backed HMAC); non-atomic in-place sidecar rewrite (torn writes detected not prevented); resume disabled fail-safe full redownload if key provider absent/Keystore failure; no sidecar/key support in ConfigArchive/backups; no Android/device instrumentation for provider (pure JVM helpers + engine fail-closed tested); `AndroidResumeKeyProvider` process-wide lock is process-local not cross-process; cache not invalidated after runtime wipe/corruption until process restart (fail-safe next start); zero-byte `wa` mtime edge; sidecar codec accepts weak ETag (engine enforces strong).

**Files/tests:** new main `sync/ResumeSidecar.kt`, `sync/ResumeAuth.kt`; changed main `sync/SyncEngine.kt`; new test `ResumeSidecarTest.kt` (11); changed tests `CrossRunResumeTest.kt` (30→51), support `EngineTestSupport.kt`. Not covered on this host: Android/device instrumentation for `AndroidResumeKeyProvider` (Keystore/SharedPreferences wiring), cross-process key-provider lock/cache invalidation after runtime wipe/corruption until process restart, zero-byte `wa` mtime edge, best-effort tamper-evidence against a local attacker with app-private + Keystore/process access, non-atomic sidecar rewrite torn window, ConfigArchive/backup sidecar/key support (not implemented), unencrypted partial plaintext persistence up to 7 days.

Release metadata: version remains `0.7.0`/10; **v0.8 Phase 8d unreleased** merged locally at `6028808` (7 commits ahead of `origin/main` `983898e`; docs pending commit/push/CI; `v0.8.0` pending owner); Phase 8c historical at `122dec4`/docs `983898e` 1525/75 (§§33–35); historical v0.7.0 released at `fb1a215` (tag `v0.7.0`).

## 37. v0.8 Phase 8e review (historical; superseded as current by §§38–39): QA-03 DAV protocol conformance tests — QA-03 Partial/Done-with-limits (tests-only); feature `f7701c3` (`feat/v08-qa03`), review comment/citation cleanup `bd23f94`, merge `b31ef1f`; merged locally at `6028808` on Phase 8c docs `983898e`; unreleased (version `0.7.0`/10; `v0.8.0` pending owner)

**Status:** merged locally at `6028808` (same branch/base as §36; **unreleased**; tests-only, no production behavior change). Worktree `/tmp/opencode/v08-qa03.log` XML (at `bd23f94`): **1552 total = 1547 passed + 5 `LiveWebDavTest` skipped, 0 failures/errors, 78 suites** (+27 tests/+3 suites over Phase 8c base 1525/75: new `SyncCollectionConformanceTest` 9 at 0.329 s, `DavLockConformanceTest` 5 at 0.159 s, `WebDavClientConformanceTest` 13 at 0.760 s; XML sum 1.248 s). **Main combined live-rclone verification on `6028808` passed** (`/tmp/opencode/v08-phase2b-live.log`, `EXIT:0`): **1584 total = 1583 passed + 1 rclone skip, 0 failures/errors, 79 suites**; lint debug+release clean (6 pre-existing hints); debug+androidTest APKs built.

**Review status:** 1 read-only review found **no P0/P1** and **no production bugs**; P2 comment/citation issues fixed in `bd23f94`:
- RFC 5323 §5.17 internal cap 100000 wording corrected.
- Duplicate-href test added.
- §3.8 literal comment clarified + `MISSING_RESOURCETYPE` strictness note added.
- Distinct §9.10.8 example added.
- Parser-level no-DELETE-synthesis limitation documented.
- Review noted strict fail-closed RFC literal-example decisions (see limits below), not defects.

**Scope delivered (tests-only):** new `SyncCollectionConformanceTest` 9: MockWebServer/real-client conformance for RFC 6578 sync-collection request bodies/parser (§3.8–§3.13 examples adapted for requested resourcetype; §5.1 If), literal `MISSING_RESOURCETYPE` fail-closed behavior, changed/removed/403 traversal/507 truncation/hierarchy/initialSync validation, hostile/malformed XML caps, exact request counts/no leaks/hangs. New `DavLockConformanceTest` 5: RFC 4918 L1 lock builders/parsers/examples/error/multistatus/hostile inputs + rclone numeric token rejection, `Second-0` stricter rejection. New `WebDavClientConformanceTest` 13: conditional If/ETag/COPY/MOVE/207/status sanitization/encoding, quota root Depth-0 non-mutating PROPFIND, Want-Digest/Digest checksum GET/PUT/HEAD/Range/PROPFIND + malformed inputs, capability probe OPTIONS/PROPFIND fallback.

**Strict fail-closed RFC literal decisions (documented):** literal RFC 6578 §3.8/§3.9 examples omit requested `resourcetype` → `MISSING_RESOURCETYPE`; literal RFC 4918 §10.4.9 weak ETag with spaces rejected by strict RFC 9110 `etagc`; literal RFC 4918 §9.8.8/§9.9.6 empty `lock-token-submitted` rejected per §16 `(href+)`; sync-token `#` rejected; rclone numeric tokens rejected; `Second-0` rejected stricter than ABNF.

**Limits:** partial PUT/chunk container not implemented/not covered; REPORT transport/token store/paging/engine fallback not implemented (raw OkHttp + direct parser tests only); L1 lock unwired (no WebDavClient LOCK/UNLOCK workflow); existing suites remain primary for exhaustive caps/fuzz/engine flows; suites overlap existing coverage moderately but add RFC literal/exact-wire/hostile cases; no positive live DAV-02/DAV-07 server available (rclone lacks REPORT; live lock non-compliant), so MockWebServer/fakes remain primary conformance harness.

**Files/tests:** new tests `SyncCollectionConformanceTest.kt` (9), `DavLockConformanceTest.kt` (5), `WebDavClientConformanceTest.kt` (13). No main source/build/deps/CI/scripts/version changes. Not covered on this host: partial PUT/chunk container, REPORT transport/token store/paging/engine fallback, L1 lock client/engine workflow, exhaustive caps/fuzz/engine flows (existing suites).

Release metadata: version remains `0.7.0`/10; **v0.8 Phase 8e unreleased** merged locally at `6028808` (7 commits ahead of `origin/main` `983898e`; docs pending commit/push/CI; `v0.8.0` pending owner); Phase 8d §36; Phase 8c historical `122dec4`/docs `983898e` 1525/75 (§§33–35); historical v0.7.0 released at `fb1a215` (tag `v0.7.0`).

## 38. v0.8 Phase 8f review (historical; superseded as current by §40): DAV-02 S2 sync listing snapshot/delta reconciliation — DAV-02 Partial (S1 + S2 pure modules; no engine/state/UI/client wiring; default unused/zero behavior change); feature `21cef20` (`feat/v08-synclisting`), review fixes `e383389` (`feat/v08-synclisting-fix`), merge `18036ef`; merged locally at `1d00641` on `origin/main` docs `09e2004`; unreleased (version `0.7.0`/10; `v0.8.0` pending owner)

**Status:** merged locally at `1d00641` on branch `feature/v1-webdav-sync` (**7 commits ahead of `origin/main` `09e2004`**; no local `main`; docs pending commit/push/CI; **unreleased**). Main combined live-rclone verification on merged `1d00641` passed (`/tmp/opencode/v08-phase2c-live.log`, `EXIT:0`, BUILD SUCCESSFUL): **1671 total = 1670 passed + 1 rclone skip, 0 failures/errors, 82 suites**; lint debug+release clean (6 pre-existing hints); debug+androidTest APKs built. Worktree `/tmp/opencode/v08-synclisting-fix.log` XML (final `e383389`): **1621 total = 1616 passed + 5 `LiveWebDavTest` skipped, 0 failures/errors, 80 suites** (+37 tests/+1 suite over Phase 8e base 1584/79: new `SyncListingStateTest` 37 at 0.817 s). Main XML total 215.31 s.

**Review status:** 3 specialist reviews (spec/data-safety, implementation, tests/docs) found **no P0/P1** (pure module; caller contracts for S3/S5 documented), with P2s fixed in `e383389`; delta verification complete: **no P0/P1**, with P2 notes below. Author was a different agent from reviewers. P2s fixed in `e383389`:
- `malformedChecksumFiles` file-only parity (directories not counted as malformed files).
- `responseFallbackReason` completeness: MISSING_TOKEN/INVALID_TOKEN/PROPS_UNAVAILABLE/LIMIT_EXCEEDED paths.
- `finishFullReconcile`/`confirmRemovalsWithFullListing` clock rollback rejection (`CLOCK_ROLLBACK`) and negative timestamp validation.
- Pager visited-token bounded cycle detection and complete equal-token no-op alignment (`NO_OP` unchanged vs `TOKEN_NOT_ADVANCED` differing; truncated still fails).
- Depth parity: directories ≤32 segments, files ≤33.
- Pre-1970 negative epoch accepted matching `PropfindParser`.
- Unpaired surrogate JSON validation.
- Trust-boundary docs/tests; expanded tests `SyncListingStateTest` 26→37.

Remaining P2 notes from delta verification:
- `responseFallbackReason` KDoc overclaims relative to maxFiles/malformed-entry validation done later in merge result.
- 100k exact acceptance boundary test missing.

**Scope delivered (Partial S1+S2 pure; default unused):** new `sync/SyncListingState.kt`: models `SyncListingState`, `SyncListingEntry` (raw remote-relative path, collection flag, size -1 unknown, parsed/raw modified, ETag, checksum+malformed), `SyncListingIdentity` (ruleId/profileId/SHA-256 account-binding/origin/local-tree hashes/normalized remote root/identity fingerprint), `SyncListingChecksum`, `SyncListingLimits`; deterministic canonical JSON v1 `SyncListingCodec.encode/decode/decodeOrNull` entries sorted/defaults/nulls, unknown future fields tolerated, strict duplicate-key/depth/UTF-8/surrogate scanner, caps 8 MiB/100k entries/files/4096 path-href/2048 token/32 depth (dirs ≤32 segments, files ≤33); corrupt/missing/oversize/invalid structured failure never throws untrusted; `baselineFromFullListing`/`beginFullReconcile`/`finishFullReconcile`/`confirmRemovalsWithFullListing` root self collection ignored/dirs+files validated/token required validated/counters reset/identity+clock rollback checked; `applyIncremental(state, response, requestPath, nowMs, origin, initialSync, limits, expectedIdentity, syncLevel, expectedRequestToken)` + context overload only ok&&complete applies; fallback/error/truncated/missing-invalid token/propsUnavailable/initial REPORT fail closed; equal-token replay NO_OP unchanged vs TOKEN_NOT_ADVANCED; path/traversal/control/duplicate/hierarchy/ancestor-file/dir→file-with-descendants rejected; file↔dir transitions safe; clock rollback fails closed; removal confirmation: any 404 returns REMOVAL_CONFIRMATION_REQUIRED (commitAllowed=false/requiresFullReconcile/requiresRemovalConfirmation/pending markers; no snapshot mutation/descendant expansion; only full-listing confirmation drops absent entries; no remote/local delete synthesis); paging `beginIncrementalPaging`/`SyncListingPager.addPage`/`applyIncrementalPages` accumulates truncated pages, finalizes token/state only on complete page, failed/incomplete discards partial merge, visited-token bounded cycle detection PAGING_NO_PROGRESS, equal-token complete page NO_OP/TOKEN_NOT_ADVANCED, rejects duplicate/no-progress/base-token-loop/cross-page contradictions/caps; `SyncListingPolicy` 24 h/50 reports/7 d token age inclusive/injectable nowMs/clock rollback full reconcile/`evaluateIncremental`/`shouldUseIncremental`/`needsFullReconcile`/`httpFallbackReason` (403 valid-sync-token, 507 number-of-matches-within-limits, 400/405/409/415/422/501 only; 401/non-token-403/429/other-5xx normal errors)/`responseFallbackReason`/`needsRemovalConfirmation`; `clearIfIdentityChanged`; `toRemoteListingView()` raw files/identity remotePaths/remoteDirs incl `""` root/malformedChecksumFiles files-only count; `commitAllowed/complete` only APPLIED/NO_OP; never persists/plans; performance 10k entries ~0.34 s.

**Limits/follow-ups (S3/S5 contracts):** S3 store excluded from ConfigArchive/backups/share, clear on rule delete/profile account change/identity change/import/toggle-off, atomic state+token+records commit only after record merge/safety with identity recheck, pending removals result markers only not persisted (old state/token remains so removals replay); S5 token-first full PROPFIND baseline (capture token before authoritative complete listing), pass account binding/identity/expected guards (optional guards must be passed by adapter; expectedRequestToken compared to stored state token not sent token), href/requestPath cross-checks owned by S1/caller, apply filters/reserved-name/encryption mapping when constructing engine RemoteListing, notes from malformed checksum count, use policy/pager/HTTP classification without masking auth errors/full confirmation/safety before commit/never derive remote deletes from REPORT; opaque tokens cannot be ordered only equal replay detectable bounded by 24 h/50/7 d full reconciliation/clock rollback; schema v1 no legacy v0 (missing/corrupt/unknown version → full PROPFIND); unknown JSON fields tolerated; responseFallbackReason does not simulate maxFiles/malformed-entry path checks (callers must check merge result); no Android/device tests; no positive live DAV-02 REPORT server (rclone lacks REPORT; MockWebServer/fakes/unit tests primary).

**Files/tests:** new main `sync/SyncListingState.kt`; new test `SyncListingStateTest.kt` (37). `EngineTestSupport.kt` touched in merged range (support, no count change); no build/deps/CI/scripts/version changes. Not covered on this host: no engine/state/UI/client wiring (S3–S6), no store/snapshot persistence/archive/backup/share/clear integration, no atomic state+token+records commit, no REPORT transport/token-first baseline, no remote delete derivation from REPORT, no Android/device tests.

Release metadata: version remains `0.7.0`/10; **v0.8 Phase 8f unreleased** merged locally at `1d00641` (7 commits ahead of `origin/main` `09e2004`; docs pending commit/push/CI; `v0.8.0` pending owner); Phase 8e historical `6028808`/docs `09e2004` §§36–37; Phase 8c historical `122dec4`/docs `983898e` 1525/75 §§33–35; historical v0.7.0 released at `fb1a215` (tag `v0.7.0`).

## 39. v0.8 Phase 8g review (historical; superseded as current by §40): SYNC-01 opt-in local hash cache and progressive hashing + ARCH-04 storage integration — SYNC-01 Done-with-limits/Partial, ARCH-04 Done-with-limits/Partial; feature `b567dc8` (`feat/v08-hashcache`, based on `6028808`), review fixes `69bb1f4`, `8217cc1` (`feat/v08-hashcache-fix`), merge `1d00641`; merged locally at `1d00641` on `origin/main` docs `09e2004`; unreleased (version `0.7.0`/10; `v0.8.0` pending owner)

**Status:** merged locally at `1d00641` (same branch/base as §38; **unreleased**). Main combined live-rclone verification on merged `1d00641` passed (`/tmp/opencode/v08-phase2c-live.log`, `EXIT:0`, BUILD SUCCESSFUL): **1671 total = 1670 passed + 1 rclone skip, 0 failures/errors, 82 suites**; lint debug+release clean (6 pre-existing hints); debug+androidTest APKs built. Worktree `/tmp/opencode/v08-hashcache-fix.log` XML (final `8217cc1`): **1634 total = 1629 passed + 5 `LiveWebDavTest` skipped, 0 failures/errors, 81 suites** (+50 tests/+2 suites over Phase 8e base 1584/79: new `LocalHashCacheTest` 22 at 3.763 s, `HashCacheIntegrationTest` 27 at 11.71 s, changed `TransferProgressTest` 15→16 (+1) at 0.012 s, support `EngineTestSupport.kt`).

**Review status:** 3 specialist reviews (data safety/design, implementation, tests/docs) found **no P0**, with **two P1s** and P2s fixed in `69bb1f4`; delta review found **one P1** fixed in `8217cc1`; final delta verification complete: **no P0/P1/P2**. Author was a different agent from reviewers. P1s fixed:
- **Quadratic/repeated full-cache rewrite checkpointing at the 50k cap:** every 200 hashes re-encoded/rewrote the whole cache; Store `stateFlow` re-decoded; binary-search full encodes over cap. Fixed with adaptive checkpoint cadence 200→doubling→4,000 entries plus 2 s time-based; single-pass newest-first UTF-8 byte-measured encoder (no binary-search full encodes); normalized fast path; Store single-entry decoded-cache keyed by raw equality.
- **Legacy hash migration ignored pause/cancel and never cleared hashing progress:** fixed with per-file cooperative stop/`ensureActive` in migration/prehash/baseline and `finishHashing` in finally/immediate emit.
- **Delta P1 in `8217cc1`:** Store decoded-cache was seeded with the pre-trim list when encoding drops oldest entries to fit the 8 MiB cap, so memory/UI could show unpersisted entries until restart/bypass eviction. Fixed with `EncodedLocalHashCache` returning the exact persisted newest suffix; Store seeds from persisted entries; Store-level 3-rule/60k→50k/8 MiB cold-restart test added.

P2s fixed in `69bb1f4`/`8217cc1`: hashing progress label wired in `TransferUi`/`ActiveTransferCard`/`NotificationContent` with phase gating/clamping/privacy; archive schema version 1 forward-compat documented (new setting always emitted; older strict readers reject new archives); Store scope-mismatch/mid-run disabled entries rejected and scope filtered; transfer-seeded hashes checkpointed via `recordKnown`; 8 MiB character vs UTF-8 bytes fixed; scope delimiter/path validation/overflow/JSON strictness hardened; help text omissions corrected; test gaps closed (plus Store-level tests); v1 scope purge for rule on write/upgrade; hashing UI phase==SCANNING gating; done clamp.

**Scope delivered (Done-with-limits/Partial):** new pure `sync/LocalHashCache.kt`: entries keyed `(ruleId, relativePath)` + SHA-256 v2 length-prefixed `scope` binding rule identity/profile account (canonical base URL+username)/local tree or MediaStore source/remote path/mode/filters/encryption settings; reuse only exact scope/path/algorithm `sha256-v1`/size/mtime; unknown/odd metadata (`size<0`, `mtime<=0`) never cached/reused; path validation via `SafetyPaths.isSafeRelativePath`; deterministic bounded normalization dedupe/per-rule cap 20,000/total cap 50,000/UTF-8 byte cap 8 MiB (oldest-first eviction deterministic tie-breaks; single-pass newest-first byte-budget encode); adaptive progressive checkpoint cadence 200→doubling→4,000 staged entries or 2 s monotonic (overflow-safe) inline sync coroutine no new background worker/thread; all staged writes flushed on success/early stop/exception/cancellation via runRule finally NonCancellable; interrupted BASELINE/migration resumes without rehashing completed cached files. `AppSettings.localHashCacheEnabled` default off strict bool corrupt→false, `AppState.localHashCache`, `LocalHashCacheEntry`; `StateCodec.decodeLocalHashCache/encodeLocalHashCache` missing→empty ok, corrupt/oversize/semantic-invalid→empty ok=false backup preserved, strict duplicate-key/depth/UTF-8 cap; `EncodedLocalHashCache` exact persisted suffix; Store key `local_hash_cache_json` atomic scope/rule/enabled/setting-validated `updateLocalHashCache`/`removeLocalHashCachePaths`/`saveLocalHashCache`/`clearLocalHashCache` (only update validates fresh rule/profile/scope/settings; others atomic+corrupt backup) single-entry decoded cache keyed by raw equality seeded from persisted entries (memory matches disk/cold restart; external edits invalidate; corrupt backup/preserve), rejects late writes if rule deleted/disabled/scope changed/settings disabled mid-run; legacy v1-scope entries valid but never reused and purged for rule on write/upgrade. Engine cache use only non-destructive local hashing: verifyContents pre-hash/MediaStore dedupe/legacy hash migration/BASELINE snapshots/conflict local hash/upload+download+conflict-copy seeding; post-download verification/restore verification/destructive replace/delete/expiry guards read fresh; cooperative pause/cancel per file in migration/prehash/baseline with try/finally progress cleanup; invalidation/pruning on local edits/renames/deletions/delete propagation/expiry/downloads/replacements/conflict resolution local trash KEEP_REMOTE/rule disable-delete-identity change/profile account-removal/config import; cache write failures swallowed never fail sync; progress `SyncProgressSnapshot.hashing/hashFilesCompleted/hashFilesTotal` + `TransferProgressTracker.startHashing/updateHashing/finishHashing` throttled reusing `SCANNING` phase; `SyncPresentation.hashingProgressLabel` clamp; `TransferUi`/`ActiveTransferCard`/`NotificationContent` wire hashing label/count/bar gated phase==SCANNING+clamped+hideNotificationContent privacy; `HashCacheUi` help text includes verifyContents/migration/BASELINE/upload+download seeding/MediaStore dedupe/conflict reuse/trust warning; Settings card toggle/status/entry count/Clear hash cache (clears cache only); FormPreservation/settings draft/dirty/save/reset; ConfigArchive includes strict bool setting/excludes cache/import clears cache atomically (`Store.applyConfigImport` + pure `ConfigArchiveUi` helper); debug/diagnostics bundle unchanged/no secrets.

**Limits/owner decisions:** opt-in default OFF (`localHashCacheEnabled=false`; owner may change default/UI wording, add per-rule control, or approve broader use); entries retained while disabled until cleared/evicted/import/rule/profile changes; same-size+same-mtime stale-hash risk inherent heuristic (strict verifyContents users keep off/clear; destructive/post-download/restore guards fresh); fixed caps/checkpoint cadence; hashing progress reuses SCANNING phase; no per-rule toggle; cache excluded from config/debug/diagnostics bundles/no archive; archive payload schema remains v1 so older strict readers reject new archives because `localHashCacheEnabled` always emitted (documented; new readers decode old archives); scope-validated update only; no cross-run background worker beyond inline checkpoints; no Compose/device instrumentation; P2 notes archive schema v1 forward-compat and owner default/wording decision.

**Files/tests:** new main `sync/LocalHashCache.kt`, `ui/HashCacheUi.kt`; changed main `data/Models.kt`, `data/StateCodec.kt`, `data/Store.kt`, `sync/ConfigArchive.kt`, `sync/SyncEngine.kt`, `sync/TransferProgress.kt`, `ui/App.kt`, `ui/ConfigArchiveUi.kt`, `ui/SyncPresentation.kt`, `ui/TransferUi.kt`, `worker/NotificationContent.kt`; new tests `LocalHashCacheTest.kt` (22), `HashCacheIntegrationTest.kt` (27); changed `TransferProgressTest.kt` (15→16), support `EngineTestSupport.kt`. No build/deps/CI/scripts/version changes. Not covered on this host: Android/device instrumentation (JVM/fake-FS/Store-level only); Compose Settings card/help/hashing labels/notifications UI; real SAF/MediaStore data/media store binding/performance on device; cross-process/crash persistence beyond Store-level/cold restart tests; heuristic stale-hash risk on same-size+same-mtime edits (strict verifyContents users advised off/clear; destructive guards fresh); fixed caps/checkpoint cadence; SCANNING-phase progress reuse; cache excluded from archive/debug/diagnostics/share; older strict archive readers reject new archives due emitted `localHashCacheEnabled`; scope-validated update only.

Release metadata: version remains `0.7.0`/10; **v0.8 Phase 8g unreleased** merged locally at `1d00641` (7 commits ahead of `origin/main` `09e2004`; docs pending commit/push/CI; `v0.8.0` pending owner); Phase 8f §38; Phase 8d/8e historical `6028808`/docs `09e2004` §§36–37; Phase 8c historical `122dec4`/docs `983898e` 1525/75 §§33–35; historical v0.7.0 released at `fb1a215` (tag `v0.7.0`).

## 40. v0.8 Phase 8h review (historical; superseded as current by §§41–44): SYNC-02 optional remote content verification — SYNC-02 Done-with-limits/Partial (opt-in global `AppSettings.verifyRemoteContent=false`; no per-rule override/not `RuleIdentity`); feature `b1c0672` (`feat/v08-sync02`), review fixes `25a9dd3` and `1f3d942` (`feat/v08-sync02-fix`), merge `13e95a1`; merged locally at `13e95a1` on `origin/main` docs `5606fbe` (**4 commits ahead of `origin/main` `5606fbe`**; no local `main`; docs pending commit/push/CI); unreleased (version `0.7.0`/10; `v0.8.0` pending owner)

**Status:** merged locally at `13e95a1` on branch `feature/v1-webdav-sync` (**4 commits ahead of `origin/main` `5606fbe`**; no local `main`; docs pending commit/push/CI; **unreleased**). Main combined live-rclone verification on merged `13e95a1` passed (`/tmp/opencode/v08-phase2d-live.log`, `EXIT:0`, BUILD SUCCESSFUL): **1707 total = 1706 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 83 suites**; lint debug+release clean (6 pre-existing hints); debug+androidTest APKs built. Worktree `/tmp/opencode/wt/v08-sync02-fix` final `1f3d942` (`/tmp/opencode/v08-sync02-fix.log`): **1707 total = 1702 passed + 5 `LiveWebDavTest` skipped, 0 failures/errors, 83 suites**. Main XML total **222.57 s**. +36 tests/+1 suite over base `5606fbe` 1671/82: new `RemoteContentVerificationTest` 34 (4.676 s); changed `BandwidthTest` 33→34 (+1, 2.077 s), `TransferProgressTest` 16→17 (+1, 0.008 s); support `EngineTestSupport.kt` unchanged count.

**Review status:** 3 specialist reviews (data-safety/design, implementation, tests/docs) found **no P0/P1**, with P2s fixed in `25a9dd3`; delta verification found **no P0/P1** with P2s fixed in `1f3d942`; final quick delta verification complete: **no P0/P1**, only non-blocking notes below. Author was a different agent from reviewers. P2s fixed in `25a9dd3`:
- Disabled expiry exact-string comparison parity vs enabled canonical constant-time comparison.
- `hashLocalNodeFresh` open/read wrapping fail-closed (open/read/close errors handled).
- Single fresh replace-download hash reused for guard + `expectedLocalHash` (avoid duplicate fresh read; post-GET snapshot guard preserved).
- Destructive pause progress cleanup (no stale active-file/progress on guarded stop paths).
- Baseline early-stop drains collected conflicts/errors/notices/failedPaths without creating records, expiry or sweep.
- Accurate trust/help copy in Settings verification UI (Digest arrives with GET and verifies streamed bytes; not GET avoidance).
- Retry/pause/bypass/baseline-mismatch documentation corrected (verification GET single attempt no engine retry, pause waits in-flight verification op, explicit resolution/trash sweeps/conflict-copy uploads bypass verification, baseline mismatch protected conflict without keep-both copy).
- Contradictory duplicate same-algorithm listing/response checksums fail closed mismatch; identical dedupe.
- Verification retry accounting isolated from delete/replace diagnostic attempts.
- Test gaps added.
- Delta P2s fixed `1f3d942`: `completeFile(0L)` produced false bytes/filesCompleted on pause/cancel during destructive guards and trust copy said "Digest headers" inaccurately → added `TransferProgressTracker.abandonFile()` (clears active file/restores committed bytes/no false `filesCompleted`), used in destructive guard pause/cancel stop paths; `markPaused` clears stale active-file fields; corrected copy.

P2 notes (final quick delta, non-blocking): `markPaused` partial-bytes behavior is direct-use/pre-existing; direct `TransferProgressTracker` test throttle interval.

**Scope delivered (Done-with-limits/Partial):** opt-in global `AppSettings.verifyRemoteContent=false` strict bool (no per-rule override; not `RuleIdentity`); corrupt/non-boolean StateCodec fails closed false preserving other settings; ConfigArchive strict bool, old archives decode false, payload schema v1 (older strict readers reject new archives because `verifyRemoteContent` is always emitted — documented limit; new readers decode old archives as false); Settings UI card/help/trust warning/summary row in new `ui/RemoteVerifyUi.kt` via `FormPreservation` dirty/save/reset/rebase. Verification proof: plain rules prefer comparable listing server checksum (`RemoteEntry.checksum`/`getcontentmd5`/`checksum` DAV-09; SHA-256 direct, MD5/SHA-512 by fresh local read, constant-time) else bounded streaming full GET hashing wire/plaintext compare; response `Digest` arrives with GET and verifies streamed bytes, not a GET-avoidance mechanism; encrypted rules server checksum covers ciphertext → one streaming GET verifying listing/response wire `Digest`, streaming-decrypt to plaintext SHA-256 hasher compare plaintext to local/recorded baseline, no plaintext temp; local proof hashes always fresh/hash cache not trusted; contradictory duplicate same-algorithm listing/response checksums fail closed mismatch, identical dedupe. BASELINE match creates baseline normally; mismatch becomes unresolved protected conflict (no baseline record, both sides preserved, resolvable via existing `resolveConflicts`; intentionally no keep-both conflict copy/`CONFLICT` phase documented). Network/unsupported/unreadable/malformed fail closed errors no record. Post-resume after resumed assembly prefers server/DAV-09 checksum (no extra body GET) else bounded streaming remote GET wire SHA-256 vs assembled temp before decrypt/promotion. Ambiguous PUT recovery preserves HEAD checksum path; uploaded-digest fallback streams remote compare uploaded wire SHA-256 before accepting recovery, mismatch safe no record/error, DAV-09 integrity markers preserved. Destructive guards verify recorded `localHash` before remote delete propagation, remote replace-upload, local delete propagation, replace-download overwrite and expiry local deletion; legacy/missing `localHash` fails closed blocks destructive ops when enabled; mismatch blocks/preserves/conflict. Explicit `resolveConflicts`, trash-retention sweeps and keep-both conflict-copy uploads beyond normal ambiguous recovery intentionally bypass verification (documented KDoc/UI). Verification GET single attempt no engine retry/backoff loop (shared client transport behavior applies); cancellation cooperative per-read; pause waits for in-flight verification GET/hash/decrypt before next safe boundary; no file-progress advance and no metrics/diagnostics byte pollution; verification retry counts not attributed to delete/replace diagnostic attempts; verification GETs reuse configured client/bandwidth limiter. Destructive pause/cancel uses `TransferProgressTracker.abandonFile()` (clears active file/restores committed bytes/no false `filesCompleted`) and `markPaused` clears stale active-file fields. `SyncEngine.runRuleInternal` split helpers (`processReplaceUploads`/`processDeletePropagation`/`processConflictCopies` etc.) behavior preserved for JVM method-size limit; `uploadFile`/`putWithRecovery` suspend; `hashLocalNodeFresh` wraps open/read/close fail-closed; replace-download reuses one fresh pre-GET hash for guard+`expectedLocalHash` (post-GET snapshot guard preserved).

**Limits:** global toggle only/no per-rule override; encrypted verification always requires streaming GET/decrypt; destructive verification requires recorded `localHash` (legacy records block destructive when enabled); baseline mismatches no keep-both conflict copies; explicit conflict resolution/trash sweeps/conflict-copy normal uploads not verified; verification GET no engine retry loop; pause waits for current verification operation; extra network/IO cost opt-in; no Compose/device tests; response `Digest` cannot avoid GET; ConfigArchive schema v1 older strict readers reject new archives because `verifyRemoteContent` always emitted (new readers decode old archives as false); P2 notes above.

**Files/tests:** new main `ui/RemoteVerifyUi.kt`; changed main `data/Models.kt`, `data/StateCodec.kt`, `sync/ConfigArchive.kt`, `sync/SyncEngine.kt`, `sync/TransferProgress.kt`, `ui/App.kt`; new test `RemoteContentVerificationTest.kt` (34); changed `BandwidthTest.kt` (33→34), `TransferProgressTest.kt` (16→17); support `EngineTestSupport.kt` unchanged. No build/deps/CI/scripts/version changes. Not covered on this host: Compose/device tests for Settings verification card/help/trust warning/summary or verification progress/abandon UI; real SAF/MediaStore/encrypted large-file streaming decrypt/hash verification on device; real-server remote verification matrix (MockWebServer/fake engine/live rclone only); response `Digest` cannot avoid GET; global toggle only/no per-rule override; encrypted always streaming GET/decrypt; destructive requires recorded `localHash` (legacy records block destructive when enabled); baseline mismatches no keep-both conflict copies; explicit resolution/trash sweeps/conflict-copy normal uploads unverified; verification GET single attempt/no engine retry loop; pause waits current verification op.

**Other in-flight worktrees (not merged; noted in HANDOFF):** ARCH-03 Slice A `d77d9ac` + fix agent running (8 new files; reviews no P0, P1s composite safe boundaries/conflict intermediate commit/dependency enforcement/queue fairness/hook isolation being fixed); XFER-07 S1 `8636c97` (4 new files; reviews underway, P1s store Committed on durable write failure + TTL protected entries being addressed); research docs `/tmp/opencode/arch03-xfer01-research.md` + `/tmp/opencode/xfer07-research.md`.

Release metadata: version remains `0.7.0`/10; **v0.8 Phase 8h unreleased** merged locally at `13e95a1` (4 commits ahead of `origin/main` `5606fbe`; docs pending commit/push/CI; `v0.8.0` pending owner); historical Phase 8f/8g §§38–39 at `1d00641`/docs `5606fbe`; historical Phase 8d/8e `6028808`/docs `09e2004` §§36–37; Phase 8c historical `122dec4`/docs `983898e` 1525/75 §§33–35; historical v0.7.0 released at `fb1a215` (tag `v0.7.0`).

## 41. v0.8 Phase 8i review: ARCH-03 Slice A transfer job graph, path locks, concurrency primitives and job scheduler — ARCH-03 Partial (Slice A primitives only; default unused/unwired/zero behavior change); feature `d77d9ac` (`feat/v08-arch03-a`), review fixes `5f7becc` (`feat/v08-arch03-a-fix`), merge `637cf96`; merged locally at `637cf96` (final local HEAD `906074b` after Phases 8j–8l, **14 commits ahead of `origin/main` `3e5eb7f`**; no local `main`; docs pending commit/push/CI); unreleased (version `0.7.0`/10; `v0.8.0` pending owner)

**Status:** merged locally on branch `feature/v1-webdav-sync` at `637cf96`; final merged HEAD after all four phases `906074b` (**14 commits ahead of `origin/main` `3e5eb7f`**; docs pending commit/push/CI; **unreleased**). Combined live-rclone verification on merged `906074b` passed (`/tmp/opencode/v08-phase2e-live.log`, `EXIT:0`, BUILD SUCCESSFUL): **1851 total = 1850 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 91 suites**; lint debug+release clean (6 pre-existing hints); debug+androidTest APKs built. Worktree final `/tmp/opencode/wt/v08-arch03-a-fix` `5f7becc` (`/tmp/opencode/v08-arch03-a-fix.log`): **86 suites / 1732 total = 1727 passed + 5 `LiveWebDavTest` skipped, 0 failures/errors**. +61 tests/+4 suites vs base `3e5eb7f` 1707/83: new `TransferJobGraphTest` 17 (0.939 s), `PathLockRegistryTest` 8 (0.196 s), `TransferConcurrencyTest` 6 (0.002 s), `JobSchedulerTest` 30 (1.874 s).

**Review status:** 3 specialist reviews (data-safety/design, implementation, tests/docs) found **no P0**; P1s fixed in `5f7becc`. Delta verification found **no P0/P1** (only minor doc/test notes). Author was a different agent from reviewers. P1s fixed in `5f7becc`:
- Composite stages were not safe-boundary aware (replace-upload could stop between trash/PUT; replace-download/conflict copy backed up local before download/verify; conflict copy lacked intermediate copy commit) → `StageSpec.stoppableBefore`/`commitBoundary`, `StageKind.COMMIT_COPY`, canonical per-kind stages (replace-upload atomic trash→upload→verify→commit; replace-download verify temp then backup/promote; conflict-copy commit before restore; `GroupOutcome`/`GroupResult.committedStages`/`PARTIAL_COMMIT`).
- Scheduler ignored dependencies → dependency validation/enforcement, stable topological order, transitive `DEPENDENCY_FAILED`/`BLOCKED`/`FAIL_FAST`.
- Bounded global queue starved download lane on phase-ordered plans → shared bounded admission tokens + round-robin lane heads/dependency-aware scheduling (no download starvation/deadlock).
- Hook cancellation/afterCommit errors could abort/FAIL committed groups → isolated hook failures (`ScheduleResult.hookFailures`, no outcome change; caller cancellation only when inactive); `afterGroup` once per group/invalid/implicit; removed unreachable `CALLER_CANCELLED`.

P2s addressed in `5f7becc`: conflict eligibility (`syncMode`/integrity markers/keep-both), delete/expiry baseline presence `MISSING_BASELINE_RECORD`, conflict-copy extra path keys, per-kind canonical stages, `JobStateMachine` integration, queue stats underflow (`SchedulerAdmissionTracker` stats fix), afterGroup implicit groups, recursive DFS deep chains (iterative DFS/toposort/self-dep single error + 10k/5k scale tests), account binding URL path case (scheme/host/default port only preserving path case), defensive copies, worker caps per-run (per-instance shared across concurrent `run()`), test gaps.

**Scope delivered (Partial — Slice A primitives only):** new `sync/TransferJob.kt`, `sync/PathLockRegistry.kt`, `sync/TransferConcurrency.kt`, `sync/JobScheduler.kt`; `JobPlanInput.syncMode` default TWO_WAY, conflict eligibility/integrity marker/keep-both, `conflictCopyPaths`/`extraPathKeys` helper, per-kind stage validation used by `AtomicJobGroup`, `JobLifecycle` tracking/`lifecycleStage`.

**Limits:** Slice A primitives only, default unused/unwired, no engine integration, no settings/parallel UI, zero behavior change. Slice B1 in progress worktree `/tmp/opencode/wt/v08-arch03-b1` (`feat/v08-arch03-b1` from `f920339`, not merged; thread-safe engine support primitives/wiring, sequential behavior unchanged, no settings/parallel yet). Owner decisions pending from `/tmp/opencode/arch03-xfer01-research.md` (344 lines): default concurrency keep 1/1 opt-in vs 2/2; global vs per-rule UI; thermal/battery policy; failure policy `CONTINUE` default; Digest/dispatcher clamp; archive schema; parallel scope uploads/downloads only vs deletes; AUTH breaker; v0.8 cut A+B vs C/D.

**Files/tests:** new main `sync/TransferJob.kt`, `sync/PathLockRegistry.kt`, `sync/TransferConcurrency.kt`, `sync/JobScheduler.kt`; new tests `TransferJobGraphTest.kt` (17), `PathLockRegistryTest.kt` (8), `TransferConcurrencyTest.kt` (6), `JobSchedulerTest.kt` (30). No build/deps/CI/scripts/version changes. Not covered on this host: no engine/parallel/settings/Compose/device tests; Slice B1 untested/unmerged; in-memory primitives only (no crash persistence).

Release metadata: version remains `0.7.0`/10; **v0.8 Phases 8i–8l unreleased** merged locally at `906074b` (14 commits ahead of `origin/main` `3e5eb7f`; docs pending commit/push/CI; `v0.8.0` pending owner); historical Phase 8h §40 at `13e95a1`; Phase 8f/8g §§38–39; Phase 8d/8e §§36–37; Phase 8c §§33–35; historical v0.7.0 released at `fb1a215` (tag `v0.7.0`).

## 42. v0.8 Phase 8j review: XFER-07 Slice S1 crash-safe transfer journal model, strict codec and bounded store — XFER-07 Partial (Slice S1 pure model/store only; no wiring/default unused); feature `8636c97` (`feat/v08-xfer07-s1`), review fixes `26505bd`, `682b90c` and `4ea42f9` (`feat/v08-xfer07-s1-fix`), merge `5f46d49`; merged locally at `5f46d49` (final local HEAD `906074b` after Phases 8k–8l); unreleased (version `0.7.0`/10; `v0.8.0` pending owner)

**Status:** merged locally on branch `feature/v1-webdav-sync` at `5f46d49`; final merged HEAD after all four phases `906074b` (**14 commits ahead of `origin/main` `3e5eb7f`**; docs pending commit/push/CI; **unreleased**). Combined live-rclone verification on merged `906074b` passed (`/tmp/opencode/v08-phase2e-live.log`, `EXIT:0`, BUILD SUCCESSFUL): **1851 total = 1850 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 91 suites**; lint debug+release clean (6 pre-existing hints); debug+androidTest APKs built. Worktree final `/tmp/opencode/wt/v08-xfer07-s1-fix` `4ea42f9` (`/tmp/opencode/v08-xfer07-s1-fix.log`): **84 suites / 1706 total = 1701 passed + 5 `LiveWebDavTest` skipped, 0 failures/errors**. +35 tests/+2 suites vs base `3e5eb7f` 1707/83: new `TransferJournalTest` 22 (0.989 s), `TransferJournalStoreTest` 13 (0.771 s). Intermediate worktree counts: feature/fix history included 84 suites / 1706 total at `4ea42f9`; final log repeated build successful.

**Review status:** 3 specialist reviews found **no P0**; P1s fixed in `26505bd`. Delta verifications `26505bd`/`682b90c`/`4ea42f9` found **no P0/P1** with minor P2s closed. Author was a different agent from reviewers. P1s fixed:
- `tryUpdate` returned `Committed` after DataStore write failure (flags assigned inside edit lambda before durable write) → store marks `Committed`/`Rejected` only after durable edit success; post-transform failures become `Failed`.
- TTL pruning dropped protected/recovery-critical stages (`IN_FLIGHT`, `REMOTE_TRASH_INTENT`, `REMOTE_TRASHED`, `LOCAL_BACKED_UP`, `PROMOTED`, `INTEGRITY_MARKER`, `AMBIGUOUS`, `NEEDS_ATTENTION`) → excluded from TTL pruning, protected stages never evicted (fail-closed over cap).

P2s fixed `26505bd`/`682b90c`/`4ea42f9`: privacy validation over/under-blocking (paths SafetyPaths, field allowlists, URI scheme/absolute/SAF/credential/header/body/approval/nonce rejection including Base64-decoded Basic padded/unpadded bounded token/delimiters; legitimate names `Basic English.pdf`/`password:notes.txt`/`docs/primary:notes.txt` allowed); outcome/stage/direction/conflict/tombstone/heartbeat/cap consistency; removed default interface fail-open `tryUpdate`; corruption backup copy failure preserves raw/`clearAll` removes backup/`clearRule` never backs up valid raw; default `expiresAt=0` prune trap/explicit `expiresAt>0`; duplicate tie-break input-order dependence/protected-stage-first full-field deterministic tie-breaks; redaction gaps (`entryKey` hash prefix/raw Valid JSON); immutability copies; run TTL doc/code mismatch/custom caps; wall-clock test; test gaps. Delta P2s: unpadded Basic credentials, absolute/SAF/Windows markers in non-path/path fields, conflict-copy tombstone, duplicate tie-break protected stage, doc/test notes (broadened Basic delimiter boundaries, bounded token cap before decode, precise SAF primary root).

**Scope delivered (Partial — Slice S1 pure model/codec/store):** new `sync/TransferJournal.kt` pure model/codec with schema v1 strict codec (duplicate-key/depth/UTF-8/surrogate/control scanner), outcome/stage/direction/action/errorClass/PLANNED/conflict-stage/heartbeat/cap consistency, deterministic tie-breaks/protected-first, unmodifiable `JournalState`, redacted `toString`/`Valid`, structural privacy validation. New `data/TransferJournalStore.kt` separate Preferences DataStore `noBackupFilesDir/transfer_journal.preferences_pb` singleton/corruption file+JSON backup/fail-closed atomic updates, `clearRule`/`clearAll`, durable `Committed`/`Rejected` only after edit success/post-transform failure `Failed`, protected stages excluded TTL, caps 256 entries/128 per rule/8 runs/256 KiB/field caps/default TTL 7 d/protected stages never evicted fail-closed over cap.

**Limits:** no walk of engine/Store/UI/ConfigArchive yet; default unused/no wiring. Android `Context`/`noBackupFilesDir`/backup exclusion inspected/documented not device-tested; single-process assumption. Follow-ups S2 generation/merge hooks, S3 engine intents upload/replace/delete/expiry, S4 downloads/conflict stages/sidecar cleanup, S5 worker/app-start maintenance/notifications, S6 XFER-01 parallel. Research `/tmp/opencode/xfer07-research.md` (1381 lines).

**Files/tests:** new main `sync/TransferJournal.kt`, `data/TransferJournalStore.kt`; new tests `TransferJournalTest.kt` (22), `TransferJournalStoreTest.kt` (13). No build/deps/CI/scripts/version changes. Not covered on this host: no engine/Store/UI/ConfigArchive integration tests, no Android device tests for `noBackupFilesDir`/backup exclusion, single-process only.

Release metadata: version remains `0.7.0`/10; **v0.8 Phases 8i–8l unreleased** merged locally at `906074b` (14 commits ahead of `origin/main` `3e5eb7f`; docs pending commit/push/CI; `v0.8.0` pending owner); historical Phase 8h §40 at `13e95a1`; Phase 8f/8g §§38–39; Phase 8d/8e §§36–37; Phase 8c §§33–35; historical v0.7.0 released at `fb1a215` (tag `v0.7.0`).

## 43. v0.8 Phase 8k review: DAV-02 Slice S3 sync listing state persistence and atomic record commits — DAV-02 Partial (S1–S4 delivered; no engine REPORT wiring/opt-in UI); feature `b43b7bd` (`feat/v08-dav02-s3`), review fixes `0ce5d37` (`feat/v08-dav02-s3-fix`), merge `f920339`; merged locally at `f920339` (final local HEAD `906074b` after Slice S4); unreleased (version `0.7.0`/10; `v0.8.0` pending owner)

**Status:** merged locally on branch `feature/v1-webdav-sync` at `f920339`; final merged HEAD after all four phases `906074b` (**14 commits ahead of `origin/main` `3e5eb7f`**; docs pending commit/push/CI; **unreleased**). Combined live-rclone verification on merged `906074b` passed (`/tmp/opencode/v08-phase2e-live.log`, `EXIT:0`, BUILD SUCCESSFUL): **1851 total = 1850 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 91 suites**; lint debug+release clean (6 pre-existing hints); debug+androidTest APKs built. Worktree final `/tmp/opencode/wt/v08-dav02-s3-fix` `0ce5d37` (`/tmp/opencode/v08-dav02-s3-fix.log`): **84 suites / 1731 total = 1726 passed + 5 `LiveWebDavTest` skipped, 0 failures/errors**. +24 tests/+1 suite vs base `3e5eb7f` 1707/83: new `SyncListingPersistenceTest` 21 (8.479 s); changed `ConfigArchiveTest` 46→47 (+1, 51.327 s), `DebugBundleExportTest` 11→12 (+1, 1.120 s), `WebDavUrlAndCodecTest` 34→35 (+1, 0.032 s).

**Review status:** 3 specialist reviews found **no P0/P1**; P2s fixed in `0ce5d37`. Delta verification found **no P0/P1** (minor notes). Author was a different agent from reviewers. P2s fixed:
- Default `SyncStore.loadSyncListingStates()` was not identity-verified and double-loaded `load()` (TOCTOU) → single snapshot/identity-filtered per key.
- Account binding/clear comparison lowercased the full URL path (`/DAV` vs `/dav`) → path-case-preserving listing account binding/clear hooks (legacy `RuleOverlap.sameProfileAccount`/records unchanged documented).
- Outer 16 MiB cap not rechecked after canonicalization → canonicalized outer total cap deterministic eviction ok=false.
- `saveSyncedFiles` dropped listing states for legitimately zero-record rules → old→no-records transition/removal/corrupt-only handling.
- Worst-case 1000-state/16 MiB write amplification untested → Store canonical entry cache/`encodeValidated` hot path + 1000-state performance test.
- KDoc disable/toggle-off contract aligned (disable retains bounded state/rejects late writes; toggle-off clear S5/S6); boundary/race/stale-state tests.

**Scope delivered (Partial — S3 store/persistence; S1–S4 delivered):** new `sync/SyncListingStoreCodec.kt`; `AppState.syncListingStates: Map<String,String>` ruleId→S2 canonical JSON under DataStore key `sync_listing_states_json`; per-rule 8 MiB/total 16 MiB/1000 rules deterministic eviction; outer strict decode/corrupt drop+ok=false backup. Store fresh identity-verified `loadSyncListingState(s)`, fresh rule enabled/profile-bound `saveSyncListingState`, atomic `commitSyncListingAndSyncedIfRule` single edit records+listing state with rollback/mismatch rejection, `clearSyncListingState`/`clearAllSyncListingStates`; clear hooks rule identity/scope/mode/filter/tree/passphrase/explicit record reset/profile delete/account username/URL change/profile record clear/config import REPLACE/MERGE failed intact/corrupt-oversize; disable preserves but rejects writes; rename keeps; orphans omitted/pruned; corrupt key `"sync listing states"` backup mapping; ConfigArchive excludes state/import clears atomically (`ConfigArchiveUi` helper); no tokens/paths/secrets in logs/debug/share/archive.

**Limits:** no engine REPORT wiring/opt-in UI (S4/S5/S6); state device-local excluded from ConfigArchive/backups/share; path-case-preserving listing account binding documented while legacy `RuleOverlap.sameProfileAccount`/records remain case-insensitive; disable retains bounded state/rejects late writes, toggle-off clear S5/S6; no Android/device tests.

**Files/tests:** new main `sync/SyncListingStoreCodec.kt`; changed main `data/StateCodec.kt`, `data/Store.kt`, `sync/ConfigArchive.kt`, `sync/SyncListingState.kt`, `ui/ConfigArchiveUi.kt`; new test `SyncListingPersistenceTest.kt` (21); changed tests `ConfigArchiveTest.kt` (46→47), `DebugBundleExportTest.kt` (11→12), `WebDavUrlAndCodecTest.kt` (34→35), support `EngineTestSupport.kt`. No build/deps/CI/scripts/version changes. Not covered on this host: no engine REPORT/paging/removal/safety wiring, no config import UI Compose/instrumented tests, no Android/device tests.

Release metadata: version remains `0.7.0`/10; **v0.8 Phases 8i–8l unreleased** merged locally at `906074b` (14 commits ahead of `origin/main` `3e5eb7f`; docs pending commit/push/CI; `v0.8.0` pending owner); historical Phase 8h §40 at `13e95a1`; Phase 8f/8g §§38–39; Phase 8d/8e §§36–37; Phase 8c §§33–35; historical v0.7.0 released at `fb1a215` (tag `v0.7.0`).

## 44. v0.8 Phase 8l review: DAV-02 Slice S4 REPORT sync-collection client transport — DAV-02 Partial (S1–S4 delivered; REPORT transport exists but no engine/token commit/UI/opt-in and probe does not issue REPORT); feature `4bcd74a` (`feat/v08-dav02-s4`), review fixes `4427fee` (`feat/v08-dav02-s4-fix`), merge `906074b`; merged locally at `906074b` (**14 commits ahead of `origin/main` `3e5eb7f`**; no local `main`; docs pending commit/push/CI); unreleased (version `0.7.0`/10; `v0.8.0` pending owner)

**Status:** merged locally on branch `feature/v1-webdav-sync` at `906074b` (**14 commits ahead of `origin/main` `3e5eb7f`**; no local `main`; docs pending commit/push/CI; **unreleased**). Combined live-rclone verification on merged `906074b` passed (`/tmp/opencode/v08-phase2e-live.log`, `EXIT:0`, BUILD SUCCESSFUL): **1851 total = 1850 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 91 suites**; lint debug+release clean (6 pre-existing hints); debug+androidTest APKs built. Worktree final `/tmp/opencode/wt/v08-dav02-s4-fix` `4427fee` (`/tmp/opencode/v08-dav02-s4-fix.log`): **90 suites / 1827 total = 1822 passed + 5 `LiveWebDavTest` skipped, 0 failures/errors**. +24 tests/+1 suite vs base `3e5eb7f` 1707/83: new `SyncCollectionClientTest` 24 (4.010 s).

**Review status:** 3 specialist reviews found **no P0/P1**; P2s fixed in `4427fee`. Delta verification found **no P0/P1** (minor notes below). Author was a different agent from reviewers. P2s fixed:
- Result `toString` could expose tokens/hrefs/paths → redacted `Multistatus`/Fallback `toString`.
- 207 was double-buffered → direct `response.body.byteStream()` through cancellation-aware wrapper into `SyncCollection.parse(InputStream)` no double buffering.
- Cancellation predicate not observed mid-flight/retry/cooldown → REPORT-only predicate before retries/backoff slices/global-cooldown slices/body reads (call cancel/thread interrupt abort in-flight; mid-connect predicate limitation documented).
- Origin override unvalidated pre-request → explicit origin strict validation pre-request + encoded wire-path length cap.
- 403/507 error-body lenient UTF-8 + double parse → strict UTF-8 single-parse bodies + `classifyParsedHttpFallback`.
- KDoc 404/S5 contract missing; expanded tests (chunked/oversize/error bodies/strict UTF-8/cancellation/redaction/default-port/encoded traversal).

P2 notes (delta, non-blocking): `Multistatus.toString` includes static errorMessage; REPORT-only retry check has tiny non-REPORT delta; test coverage notes.

**Scope delivered (Partial — S4 REPORT transport; S1–S4 delivered):** new `sync/SyncCollectionClient.kt` (`SyncCollectionFallbackReason`/`SyncCollectionReportResult`/`classifyHttpFallback`/`classifyParsedHttpFallback`); `RemoteApi.reportSyncCollection` default fail-closed `UNSUPPORTED_PROTOCOL`; `WebDavClient.reportSyncCollection` REPORT URL+trailing slash/`Depth: 0`/`Content-Type`/exact body/no `Want-Digest`/`Expect`, path validation, origin derived same-origin default-port equivalence (explicit override caller-trusted/test-only; production must derive), REPORT in idempotent retry list (429/502/503/504/network + Retry-After/global backoff), cancellation, 207 bounded ≤8 MiB/clamped parse streamed direct, fallbacks TOKEN_EXPIRED/LIMIT_EXCEEDED/UNSUPPORTED_PROTOCOL matching S2, hard `HttpStatusException` for 401/non-token 403/404/429/other 5xx/redirects/non-207 2xx preserving status/Retry-After no leaks, 404 hard error is S5 missing-root contract.

**Limits:** no engine/token commit/opt-in UI wiring; no automatic REPORT in probe; no live compliant REPORT server (rclone lacks REPORT), so MockWebServer/fakes/unit tests remain primary harness; 404 missing-root handling, paging loop bounds/repeated-token/removal confirmation/staleness/atomic commit/safety rollback deferred to S5; S6 live skip/stale conformance comment/UI switch; explicit origin override caller-trusted/test-only; REPORT-only cancellation check has tiny non-REPORT delta.

**Files/tests:** new main `sync/SyncCollectionClient.kt`; changed main `sync/WebDavClient.kt` (plus S4 test support as listed); new test `SyncCollectionClientTest.kt` (24). No build/deps/CI/scripts/version changes. Not covered on this host: no live compliant REPORT server, no engine/token commit/UI/probe wiring, no Android/device tests, S5 paging/removal/commit/safety paths untested.

Release metadata: version remains `0.7.0`/10; **v0.8 Phases 8i–8l unreleased** merged locally at `906074b` (14 commits ahead of `origin/main` `3e5eb7f`; docs pending commit/push/CI; `v0.8.0` pending owner); historical Phase 8h §40 at `13e95a1`; Phase 8f/8g §§38–39; Phase 8d/8e §§36–37; Phase 8c §§33–35; historical v0.7.0 released at `fb1a215` (tag `v0.7.0`).

## 45. v0.8 Phase 8m review: ARCH-03 Slice B1 thread-safe engine support primitives and wiring — ARCH-03 Partial (Slice A + B1 merged; Slice B2 stage extraction + RuleRecordCommitter wiring remains; C/D v0.9); feature `61b9c70` (`feat/v08-arch03-b1`), review fixes `be482dc` (`feat/v08-arch03-b1-fix`), merge `7e02e47`; merged locally at `7e02e47` (final local HEAD `bc69a81` after Phase 8n, **7 commits ahead of `origin/main` `06ea828`**; no local `main`; docs pending commit/push/CI); unreleased (version `0.7.0`/10; `v0.8.0` pending owner)

**Status:** merged locally on branch `feature/v1-webdav-sync` at `7e02e47`; final merged HEAD after Phase 8n `bc69a81` (**7 commits ahead of `origin/main` `06ea828`**; docs pending commit/push/CI; **unreleased**). Combined live-rclone verification on merged `bc69a81` passed (`/tmp/opencode/v08-phase2f-live.log`, `EXIT:0`, BUILD SUCCESSFUL): **1927 total = 1926 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 96 suites**; lint debug+release clean (6 pre-existing hints); debug+androidTest APKs built; main XML total 251.27 s. Worktree final `/tmp/opencode/wt/v08-arch03-b1-fix` `be482dc` (`/tmp/opencode/v08-arch03-b1-fix.log`): **94 suites / 1880 total = 1875 passed + 5 `LiveWebDavTest` skipped, 0 failures/errors** (XML 189.73 s). ARCH-03 B1 delta vs base `06ea828` 1851/91 live: **+53 tests/+4 suites** — new `QuotaBudgetTest` 7 (0.567 s), `HashCacheSessionTest` 12 (0.130 s), `RuleRecordCommitterTest` 15 (0.067 s), `Arch03B1EquivalenceTest` 6 (1.913 s) = +40/+4; changed `TransferDiagnosticsTest` 8→10 (+2, 0.033 s), `TransferProgressTest` 17→27 (+10, 0.055 s), `QuotaAndChecksumTest` 33→34 (+1, 2.120 s) = +13.

**Review status:** 3 specialist reviews (data-safety/design, implementation, tests/docs) found **no P0**; P1s and P2s fixed in `be482dc`; delta verification found **no P0/P1** (only minor P2 notes). Author was a different agent from reviewers. P1s fixed in `be482dc`:
- `QuotaBudget.updateRemainingBytes` double-counted/over-authorised with open reservations and reservation handles were not bound to the owning budget → open-reservation ownership bound to the owning budget, cross-budget settlement no-op, base+open-reservation reconciliation without double credit/debit, single settlement, saturation/conservation tests.
- `TransferProgressTracker` multi-active pause/resume lost active partial bytes/monotonic aggregate, and the mixed legacy/multi progress API double-counted bytes/files with named jobs → pause retains active jobs/partial internally and hides snapshot, `markResumed` restores primary, paused speed excluded, monotonic aggregate, commit partial on cancel-done; legacy/multi bridging targets legacy/primary oldest named job without shadow duplicate, `startFile` commits active, and capacity overflow rejects a new distinct job (empty id documented) without evicting or reusing active commits.
- Mixed legacy/multi bridging now avoids double-counting with named jobs while preserving legacy APIs and existing sequential behavior.

P2s addressed in `be482dc`: progress overflow silent eviction loss; `HashCacheSession` compute-vs-invalidate/retain TOCTOU (per-path compute tokens cancelled by invalidate/retain/recordKnown/newer staged writes so stale compute never stages/persists; lock-free volatile disabled fast path; `checkpointMutex` documented); `RuleRecordCommitter` partial-commit retry duplication, `flush()` success after rejection, callback-under-mutex reentrancy deadlock and wall-clock default (per-queue independent commit/retention/return semantics, auto-flush per-queue docs, rejection, monotonic `nanoTime` clock, reentrancy documented); `shouldCheckpoint` positive-near-MaxLong `now==last` (`now<=last` false); unbounded `localTrashMutexes` (per-run cleared in finally); COW conflicts O(n²) (synchronized snapshot list O(1)); progress check-then-mutate/force emission and no-op emission suppression; diagnostics sort/deterministic sequence doc; golden test previously compared two new-code runs; worker-thread assertions/test gaps; worker failure capture. Golden `Arch03B1EquivalenceTest` now asserts explicit expected logs/diagnostics/metrics/records/done snapshots across conflict/quota/expiry/deletion/encrypted scenarios.

**Scope delivered (Partial — Slice A + B1):** new `sync/QuotaBudget.kt` and `sync/RuleRecordCommitter.kt`; `HashCacheSession` extracted/guarded in `sync/LocalHashCache.kt`; synchronized deterministic sequence in `sync/TransferDiagnostics.kt`; multi-active bounded 16 APIs + legacy preservation in `sync/TransferProgress.kt`; `SyncEngine` quota/hash/stats/trash mutex wiring, synchronized conflict snapshot list O(1), per-run `localTrashMutexes` cleared in finally, no-op emission suppression, worker failure capture. Workers remain 1/1/sequential with no observable sequential behavior change; no settings/parallel/Models/UI changes.

**Limits:** Slice B2 stage extraction + `RuleRecordCommitter` wiring remains; C/D v0.9. No settings/parallel/Models/UI changes; workers stay 1/1/sequential. Owner decisions pending from `/tmp/opencode/arch03-xfer01-research.md` (344 lines): default concurrency keep 1/1 opt-in vs 2/2, global vs per-rule UI, thermal/battery policy, failure policy `CONTINUE` default, Digest/dispatcher clamp, archive schema, parallel scope uploads/downloads only vs deletes, AUTH breaker, v0.8 cut A+B vs C/D.

**Files/tests:** new main `sync/QuotaBudget.kt`, `sync/RuleRecordCommitter.kt`; changed main `sync/LocalHashCache.kt`, `sync/TransferProgress.kt`, `sync/TransferDiagnostics.kt`, `sync/SyncEngine.kt`; new tests `QuotaBudgetTest.kt` (7), `HashCacheSessionTest.kt` (12), `RuleRecordCommitterTest.kt` (15), `Arch03B1EquivalenceTest.kt` (6); changed tests `TransferDiagnosticsTest.kt` (8→10), `TransferProgressTest.kt` (17→27), `QuotaAndChecksumTest.kt` (33→34), support `EngineTestSupport.kt`. No build/deps/CI/scripts/version changes. Not covered on this host: no engine parallel/settings/Compose/device tests; Slice B2/C/D untested/unmerged; worker-thread/sequential equivalence only on JVM fakes.

Release metadata: version remains `0.7.0`/10; **v0.8 Phase 8m unreleased** merged locally at `7e02e47` / final local HEAD `bc69a81` (7 commits ahead of `origin/main` `06ea828`; docs pending commit/push/CI; `v0.8.0` pending owner); historical Phase 8i §41 at `637cf96`; historical Phase 8j §42 at `5f46d49`; Phase 8k §43; Phase 8l §44; historical Phase 8h §40 at `13e95a1`; Phase 8f/8g §§38–39; Phase 8d/8e §§36–37; Phase 8c §§33–35; historical v0.7.0 released at `fb1a215` (tag `v0.7.0`).

## 46. v0.8 Phase 8n review: XFER-07 Slice S2 journal generation invalidation and atomic record merge — XFER-07 Partial (Slices S1 + S2 merged; no engine wiring/journal writes/recovery/UI/worker; S3–S6 remain); feature `f4b28ca` (`feat/v08-xfer07-s2`), review fixes `d2e7b85` and `fdcaeed` (`feat/v08-xfer07-s2-fix`), merge `bc69a81`; merged locally at `bc69a81` (**7 commits ahead of `origin/main` `06ea828`**; no local `main`; docs pending commit/push/CI); unreleased (version `0.7.0`/10; `v0.8.0` pending owner)

**Status:** merged locally on branch `feature/v1-webdav-sync` at `bc69a81` (**7 commits ahead of `origin/main` `06ea828`**; docs pending commit/push/CI; **unreleased**). Combined live-rclone verification on merged `bc69a81` passed (`/tmp/opencode/v08-phase2f-live.log`, `EXIT:0`, BUILD SUCCESSFUL): **1927 total = 1926 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 96 suites**; lint debug+release clean (6 pre-existing hints); debug+androidTest APKs built; main XML total 251.27 s. Worktree final `/tmp/opencode/wt/v08-xfer07-s2-fix` `fdcaeed` (`/tmp/opencode/v08-xfer07-s2-fix.log`): **92 suites / 1874 total = 1869 passed + 5 `LiveWebDavTest` skipped, 0 failures/errors** (XML 192.41 s). XFER-07 S2 delta vs base `06ea828` 1851/91 live: **+23 tests/+1 suite** — new `TransferJournalStoreIntegrationTest` 23 (1.587 s).

**Review status:** 3 specialist reviews found **no P0**; P1s and P2s fixed in `d2e7b85`/`fdcaeed`; delta verifications found **no P0/P1** after the final marker-tombstone fix. Author was a different agent from reviewers. P1s fixed:
- Stale/upsert completion unconditionally cleared an existing integrity marker/tombstone/newer baseline → completion safety guard (older completion no-op, equal upsert preserves protection/baseline, strictly newer clean transfer clears flags, tombstones preserve integrity and advance timestamps, older/equal protected removals rejected, markers preserve tombstone equal+newer, counts applied/changed accurate; Planner safety tests added).
- Corrupt config backup missing rules/profiles and corrupt synced backup overwrote existing → corrupt rules/profiles/synced fill-only-if-absent backups in the same atomic edit, raw preserved, backup failure rolls back.
- Profile auth (Basic↔Digest) change did not bump journal generation → generation profile comparison now includes normalized auth and path-case-sensitive URL; Basic↔Digest bumps via `saveProfile`/`saveProfiles`/`updateProfiles`; orphan-rule profile addition bumps; invalid/blank unchanged URL does not bump.

P2s addressed in `d2e7b85`/`fdcaeed`: invalid/blank URL unchanged extra bump; adding profile matching orphan rule profileId no bump; `JournalMerge.apply` direct `MAX_COMPLETIONS` cap (explicit 256/257 tests); `currentJournalGeneration` read failure returned 0 (`CONFIG_GENERATION_UNAVAILABLE=-1` sentinel, apply rejects negative, `isCurrentGeneration` rejects negative, InMemory parity); generation printed in `toString` (redacted); nullable binding+generation footgun (required non-null binding + non-negative generation, `INVALID_REQUEST`/`STALE_GENERATION`); integrity-marker insert/update field/zero-size parity with engine (nullable marker numeric fields null preserve unknown vs explicit 0, engine marker insert parity `UPLOAD`, remote baseline `0`/null etag-hash, explicit zero sizes, update preserves remote baseline/unknown local fields); `updateSynced` removals no-bump decision documented with reset bump/journal-store-untouched assertions; InMemory parity limits; test gaps.

**Scope delivered (Partial — S2 generation invalidation + atomic record merge; S1–S2 delivered):** `journal_generation` main DataStore preference outside `AppState`/`ConfigState`/`ConfigArchive`; `SyncStore.currentJournalGeneration` default 0 and read-failure sentinel `CONFIG_GENERATION_UNAVAILABLE=-1`; atomic bumps on successful config import REPLACE/MERGE, rule delete/enabled/identity/scope/account change/record removal-reset, `saveSyncedFiles` removal/reset only, profile delete/account URL-username-auth/`clearRecordsForProfile`/`updateProfiles`, normalized Basic↔Digest auth changes, orphan-rule profile additions; unrelated edits no bump; invalid/blank URL unchanged no bump; `updateSynced` removals no bump. `TransferJournal` generation helpers + `invalidateForGeneration` (schema unchanged). New `sync/TransferJournalMerge.kt` (`JournalRuleBinding`/`JournalCompletion`/`completionsFromEntry`/`JournalMerge.apply`/`JournalCompletionResult`/`JournalMergeStatus`). `Store.applyJournalCompletions` single-edit atomic merge fresh enabled rule/profile/binding/generation, protect paths, fill-only-if-absent corrupt backups in same atomic edit with raw preserved/backup failure rollback, idempotent upsert/tombstone/removal/integrity/`localUri` semantics, stale/identity/disabled reject, concurrent UI edits preserved, journal store untouched. `ConfigArchive` schema unchanged/KDoc only; InMemory parity.

**Limits:** no engine wiring/journal writes/recovery/UI/worker; S3–S6 remain (S3 engine upload/replace/delete/expiry intents; S4 downloads/conflict stages/sidecar cleanup; S5 best-effort clear/status/UI; S6 XFER-01 parallel). Single-process/no cross-process lock; InMemory parity limits; S3/S4 pass binding+generation+protected paths/trim after merge; Android device tests absent. Research `/tmp/opencode/xfer07-research.md` (1381 lines).

**Files/tests:** new main `sync/TransferJournalMerge.kt`; changed main `data/Store.kt`, `sync/TransferJournal.kt`, `sync/ConfigArchive.kt` (KDoc only/schema unchanged); new test `TransferJournalStoreIntegrationTest.kt` (23); support `EngineTestSupport.kt`; S1 test suites unchanged. No build/deps/CI/scripts/version changes. Not covered on this host: no engine wiring/journal writes/recovery/UI/worker, no S3–S6 flows, no Android/device tests, single-process/no cross-process lock, InMemory parity limits.

Historical release metadata (Phase 8o): version remains `0.7.0`/10; **v0.8 Phase 8o unreleased** merged locally at `0326321` (3 commits ahead of `origin/main` `629a130`; docs pending commit/push/CI; `v0.8.0` pending owner); historical Phases 8m/8n §§45–46 at `bc69a81`/docs `629a130`; historical Phase 8i–8l §§41–44 at `906074b`; historical Phase 8h §40 at `13e95a1`; historical Phase 8f/8g §§38–39; historical Phase 8d/8e §§36–37; historical Phase 8c §§33–35; historical v0.7.0 released at `fb1a215` (tag `v0.7.0`).

## 47. Historical v0.8 Phase 8o review: DAV-02 Slice S5 opt-in sync-collection engine flow — DAV-02 Partial (S1–S5 delivered; S6 UI/help/capability wording/live skip/stale conformance comment remains; default opt-in off); feature `969670d` (`feat/v08-dav02-s5`), review fixes `5bd017e` (`feat/v08-dav02-s5-fix`), merge `0326321`; merged locally at `0326321` (**3 commits ahead of `origin/main` `629a130`**; no local `main`; docs pending commit/push/CI); unreleased (version `0.7.0`/10; `v0.8.0` pending owner)

**Status:** merged locally on branch `feature/v1-webdav-sync` at `0326321` (**3 commits ahead of `origin/main` `629a130`**; no local `main`; docs pending commit/push/CI; **unreleased**). Combined live-rclone verification on merged `0326321` passed (`/tmp/opencode/v08-phase2g-live.log`, `EXIT:0`, BUILD SUCCESSFUL): **1963 total = 1962 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 97 suites**; lint debug+release clean (6 pre-existing hints); debug+androidTest APKs built; main XML total 253.13 s. Worktree final `/tmp/opencode/wt/v08-dav02-s5-fix` `5bd017e` (`/tmp/opencode/v08-dav02-s5-fix.log`): **97 suites / 1963 total = 1958 passed + 5 `LiveWebDavTest` skipped, 0 failures/errors** (XML 200.08 s). Initial S5 `969670d` (`/tmp/opencode/v08-dav02-s5.log`): 97 suites / 1953 total = 1948 passed + 5 skipped (XML 198.77 s; `SyncCollectionEngineTest` 26, `SyncCollectionTest` 48; fix +7/+3 = +10). Delta vs base `629a130` 1927/96 live: **+36 tests/+1 suite** — new `SyncCollectionEngineTest` 33 (6.75 s); changed `SyncCollectionTest` 48→51 (+3, 0.10 s); support `EngineTestSupport.kt` changed (no count change). No existing suite count changes. Note: initial task brief expected `SyncCollectionEngineTest` 36; exact main XML shows 33 new engine tests plus 3 new token-parser tests in `SyncCollectionTest` (total +36).

**Review status:** 3 specialist reviews (data-safety/design, implementation, tests/docs) found **no P0**; P1s and P2s fixed in `5bd017e`; delta verifications found **no P0/P1**. Author was a different agent from reviewers. P1s fixed:
- Cancellation during the token-response body read escaped as `IOException`/`RuleRunFailure` instead of `CancellationException` (`readReportBodyBounded` missing a cancellation-aware wrapper/translation versus REPORT) → cancellation-aware token body stream + `IOException`→`CancellationException` translation + token PROPFIND tagged for retry/backoff/global-cooldown cancel predicate; call cancel/thread interrupt abort in-flight; predicate-only cannot interrupt a blocked socket mid-call, documented.
- Removal-confirmation/fallback retained the old snapshot/token (`persistBaseline=false`), so every remote deletion/token expiry/unsupported REPORT replayed REPORT→token PROPFIND→full PROPFIND each run until 24 h/7 d staleness → clean fallback/removal confirmation now rebuilds/confirms a reconciled baseline with fresh token via S2 `finishFullReconcile`/`confirmRemovalsWithFullListing` and commits atomically with records so the next run resumes incremental; abnormal paused/cancelled/error/safety-blocked/commit-mismatch/token-unavailable retain old state/token; no remote deletes and pending removals are not persisted.

P2s addressed in `5bd017e`: fallback/confirmation token-fetch coupling (unconditional fetch/discard and hard token errors aborting a valid full listing) → token fetched only when baseline can be persisted; unavailable proceeds full listing without persist; existing state transient token-only IOException/non-auth HTTP proceeds full listing with old state + sanitized note; auth 401/403 and cancellation propagate; full reconcile clock-rollback guard via `finishFullReconcile` (old timestamps/state retained + `CLOCK_ROLLBACK` note); raw baseline excludes reserved names while REPORT deltas include them (hierarchy conflict/churn) → raw baseline captures all server paths including reserved/hidden/encrypted before filtering while projection still filters reserved; `fetchSyncToken` 403 maps graceful `PROPERTY_UNSUPPORTED` versus REPORT 403 hard wording; strict parser/transport/parity/cancellation/test gaps added (parser branches/limits/transport retry/redirect/oversize/UTF-8/DTD/IO/raw snapshot parity/non-recursive level 1/cancellation token-listing/identity commit rejection/baseline size cap/projection `SafetyPathException` fallback); weak fallback-note assertion tightened scenario-specific notes. Delta verifications no P0/P1 (minor P2 notes: `fetchSyncToken` KDoc 403/auth wording + missing cancellation cross-reference; token text-length branch reachability; fallback-path abnormal retention not individually parameterized).

**Scope delivered (Partial — S1–S5; S6 remains; default opt-in off):** `FolderRule.useSyncCollection=false` appended (per-rule default OFF; owner UI/exposure decisions pending S6; excluded from `RuleIdentity`; strict StateCodec corrupt false preserving fields; ConfigArchive strict raw boolean validation/old archive default false/export-import includes; forms/presets/templates preserve stored value, no visible toggle S6; Store `saveRules`/`updateRulesAndSynced` clear only that rule's listing state on any toggle (off→on fresh baseline, true→true preserved, records/tombstones kept)). Token-first baseline: `RemoteApi.fetchSyncToken`/`WebDavClient.fetchSyncToken` Depth-0 PROPFIND for `DAV:sync-token` only, strict `SyncCollection.parseSyncTokenPropfind` (root/namespace/self response/propstat/status/duplicate/limits/token validation/redacted `SyncTokenPropfindResult.toString`), token fetched BEFORE authoritative recursive PROPFIND; full-listing raw entries captured including reserved/hidden/encrypted before filtering; baseline via S2 `baselineFromFullListing`/`finishFullReconcile` with fresh `SyncListingBinding.identityFor`, level/counters/timestamps; persisted via S3 atomic commit; unavailable/malformed/missing token → full listing no new state persist + sanitized note; initial token fetch auth 401/403 propagate; transient token-only IOException/non-auth HTTP on fallback proceeds full listing with old state + note; REPORT 403 hard unless valid-sync-token; token PROPFIND 403 graceful `PROPERTY_UNSUPPORTED` documented; cancellation-aware token body read maps cancel/thread interrupt/predicate IOException→CancellationException (call cancel/thread interrupt abort in-flight; predicate-only cannot interrupt blocked socket mid-call documented). Incremental REPORT: `lastCapabilities.syncCollectionSupported == false` skips REPORT/token with note; unknown/true attempts via S2 pager (`beginIncrementalPaging`/`addPage` bounded/visited tokens; `initialSync=false`, `limit=null`, `origin=null` internally derived); sync-level recursive infinite/non-recursive 1; policy staleness 24 h/50 reports/7 d token age/clock rollback/level mismatch → full reconcile; 404 REPORT falls back existing missing-root creation flow; hard 401/403/429/5xx/IO propagate; fallback/malformed/propsUnavailable/unsupported traversal/truncation-page failure/projection failure → token-first authoritative full PROPFIND; clean fallback/removal confirmation rebuilds reconciled baseline with fresh token via `finishFullReconcile`/`confirmRemovalsWithFullListing` and commits atomically with records so next run resumes incremental; abnormal paused/cancelled/error/safety-blocked/commit mismatch/token unavailable retain old state/token; no remote delete synthesis/pending removals never persisted; any REPORT 404 triggers token-first full confirmation; NO_OP unchanged; projection parity mirrors full listing reserved/hidden/encryption/decryption/collision/remoteDirs/notes/checksum/weak ETag/plaintext-ignored/root and falls back on `SafetyPathException`/IO; tests parity plain/Unicode/hidden/filters/reserved/dirs/encrypted/checksum/reserved delta/removal. Atomic commit: `Store.commitSyncListingAndSyncedIfRule` single DataStore edit records transform matching existing merge + new encoded listing state with fresh enabled rule/profile/identity/opt-in match; only clean non-paused/cancelled/error runs; safety-blocked/paused/cancelled/error/commit-mismatch/concurrent edit-delete leave old state/token + records intact; old token retained so changes replay; records/planner/safety/quota/checksum/resume/hash cache/verify/bandwidth/metrics/diagnostics unchanged; conflict resolution remains full PROPFIND no token changes. Privacy: tokens/paths not in logs/debug/share/archive (sanitized enum notes); ConfigArchive excludes state; listing state device-local private; no UI toggle yet (S6).

**Limits:** no visible opt-in toggle/help text/server capability wording yet (S6); no live compliant RFC 6578 server verified (rclone lacks REPORT; MockWebServer/fakes only); `origin` derived internally (engine passes null); conflict resolution full PROPFIND; REPORT/token cancellation predicate-only mid-socket limitation; capability explicitly false profiles full-listing + old state retained; fallback/confirmation abnormal retention not individually parameterized in tests; no Compose/device tests; owner decisions pending S6 exposure/help/capability wording.

**Files/tests:** changed main `data/Models.kt`, `data/StateCodec.kt`, `data/Store.kt`, `sync/ConfigArchive.kt`, `sync/RuleOverlap.kt` (KDoc), `sync/SyncCollection.kt`, `sync/SyncCollectionClient.kt`, `sync/SyncEngine.kt`, `sync/WebDavClient.kt`, `ui/App.kt` (form preservation), `ui/RuleTemplatesUi.kt`; new test `SyncCollectionEngineTest.kt` (33); changed `SyncCollectionTest.kt` (48→51); support `EngineTestSupport.kt`; no build/deps/CI/scripts/version changes. Not covered on this host: no visible S6 toggle/help/capability wording, no live compliant RFC 6578 server, no Compose/device tests; in-flight unmerged worktree DAV-02 Slice S6 `v08-dav02-s6` from `0326321`.

Historical release metadata (Phase 8o): version remains `0.7.0`/10; **v0.8 Phase 8o unreleased** merged locally at `0326321` (3 commits ahead of `origin/main` `629a130`; docs pending commit/push/CI; `v0.8.0` pending owner); historical Phases 8m/8n §§45–46 at `bc69a81`/docs `629a130`; historical Phase 8i–8l §§41–44 at `906074b`; historical Phase 8h §40 at `13e95a1`; historical Phase 8f/8g §§38–39; historical Phase 8d/8e §§36–37; historical Phase 8c §§33–35; historical v0.7.0 released at `fb1a215` (tag `v0.7.0`).

## 48. v0.8 Phase 8p review: DAV-02 Slice S6 incremental sync UI, help and capability wording — DAV-02 Done-with-limits/Partial (S1–S6 delivered; experimental per-rule toggle default off; owner decisions pending exposure/help/trust/templates/fallback notes); feature `83404fe` (`feat/v08-dav02-s6`), review fixes `3375875` (`feat/v08-dav02-s6-fix`), merge `22323f9`; merged locally at `22323f9` (**3 commits ahead of `origin/main` `405ee98`**; no local `main`; docs pending commit/push/CI); unreleased (version `0.7.0`/10; `v0.8.0` pending owner)

## 49. Historical v0.8 Phase 8q review (superseded as current by §§50–51): ARCH-03 Slice B2 sequential job-stage executor and RuleRecordCommitter wiring — ARCH-03 Partial (Slice A + B1 + B2 merged; workers hardcoded 1 upload/1 download; no settings/parallel/Models/UI changes; Slice C/D v0.9 remain); feature `1843999` (`feat/v08-arch03-b2`), review fixes `8bdcf44` and `9315799` (`feat/v08-arch03-b2-fix`), merge `56f09c5`; merged locally at `56f09c5` (**4 commits ahead of `origin/main` `0349a82`**; no local `main`; docs pending commit/push/CI); unreleased (version `0.7.0`/10; `v0.8.0` pending owner)

**Status:** merged locally on branch `feature/v1-webdav-sync` at `56f09c5` (**4 commits ahead of `origin/main` `0349a82`**; no local `main`; docs pending commit/push/CI; **unreleased**). Combined live-rclone verification on merged `56f09c5` passed (`/tmp/opencode/v08-phase2i-live.log`, `EXIT:0`, BUILD SUCCESSFUL): **2007 total = 2005 passed + 2 skipped, 0 failures/errors, 100 suites** (skipped = `LiveWebDavTest` precondition 4 pass +1 skip + `LiveSyncCollectionTest` 1 skip dedicated env absent); lint debug+release clean (6 pre-existing hints); debug+androidTest APKs built; main XML total 253.98 s. Worktree final `/tmp/opencode/wt/v08-arch03-b2-fix` `9315799` (`/tmp/opencode/v08-arch03-b2-fix.log`): **98 suites / 1997 total = 1992 passed + 5 `LiveWebDavTest` skipped, 0 failures/errors**. Initial B2 `1843999`: 98 suites / 1978 total = 1973 passed + 5 skipped. Delta vs base `0349a82` 1973/99 live (1971 pass +2 skip): **+34 tests/+1 suite** — new `Arch03B2EquivalenceTest` 30 (3.918 s); changed `RuleRecordCommitterTest` 15→19 (+4, 0.089 s). No build/deps/version/CI/scripts changes.

**Review status:** 3 specialist reviews (data-safety/design, implementation, tests/docs) found **no P0**; P1s and P2s fixed in `8bdcf44`; delta verification found two remaining P1s plus P2s fixed `9315799`; final quick delta verification found **no P0/P1/P2**. Author was a different agent from reviewers. P1s fixed in `8bdcf44`:
- Conflict pause/cancel between PREFLIGHT and COPY_LOCAL dropped the conflict from unresolved/summary/log because the handled mark was set in preflight while COPY_LOCAL is stoppable-before → handled mark only on actual resolution/skip/fail/copy commit/deferral; stopped-before-copy stays in unresolved/log/protected.
- `RuleJobExecutor.runPhase` ignored `ScheduleResult.validationErrors`, failing open into a clean phase/S5 token advance → validation errors fail closed (`JobValidationException`) with no stages/S5 advance.
- Lossy PathKey fallbacks lost account/root/local identity/collisions and invalid remote path mapped to root `""` → no lossy fallback (invalid path/root/local identity throw, distinct scopes preserved, extras same binding).

P2s addressed in `8bdcf44`: `FAIL_FAST` vs `CONTINUE` KDoc contradiction; extra stop boundaries after preflight skipped mutations while old loop completed/progress went stale; `observeControl` side effects before non-stoppable stages; escaping stage/hook failure dropped earlier completed records; expiry halt scheduled no-op groups; conflict-copy extra path key not group lock; RuleRunList/Map API/views/phase-local unguarded maps; commitBatch KDoc contradiction; `testSchedulerHooks` visibility; weak encrypted golden/single-path injection; committer `commitBatch` failure tests; executor edges. Delta verification found two remaining P1s fixed in `9315799`:
- Expiry pre-delete boundary off-by-one (`{0,3}` should be `{0,2}`); pause after VERIFY/before DELETE was masked and deleted anyway; final `shouldStop` added before `fs.delete`; tests.
- Paused progress overwritten by CONFLICT phase → guard `enterPhase` with `stopReason==null`; test paused upload with non-empty conflicts.
- Additional P2s fixed in `9315799`: `extraPaths` `.take` truncation → fail closed >15; blank `localTreeUri` invalid; `runPhase` pre-validates before scheduler/no hooks on invalid; `RuleRunList.addAll` index validation; tests.

**Scope delivered (Partial — Slice A + B1 + B2; C/D v0.9 remain):** new `sync/RuleJobExecutor.kt` wraps existing `JobScheduler` hardcoded 1 upload/1 download (`FailurePolicy.FAIL_FAST` only for escaping stage/hook/cancel errors; per-action failures caught inside engine handlers continue), builds canonical `AtomicJobGroup` per planned path via `JobStages.forKind` preserving Planner order/duplicate paths, PathKey account/root/local binding fail-closed invalid identities/paths/roots, extraPaths same binding/fail-closed >15; pre-validates groups before scheduler/stages/hooks; stage-index-aware stop boundaries: ordinary actions stop before PREFLIGHT (atomic action body once started), conflicts boundaries `{0,5,7}` (COPY_LOCAL start, copy commit safe boundary, restore start) with deferred restore safe stop after COMMIT_COPY, expiry boundaries `{0,2}` (delete boundary) with final `shouldStop` before `fs.delete`, COMMIT index not a stop point. Engine phases driven through scheduler: uploads PREFLIGHT→UPLOAD (verify inside `uploadFile`)→VERIFY_UPLOAD no-op→COMMIT; downloads/replace downloads PREFLIGHT guards + atomic `downloadFile` inside DOWNLOAD/PROMOTE_LOCAL + COMMIT (replace backup/promote inside atomic download); replace uploads PREFLIGHT verify/stop, TRASH_REMOTE fallback, UPLOAD→VERIFY_UPLOAD→COMMIT non-stoppable after trash; deletes PREFLIGHT baseline/root/hash safety, VERIFY_BASELINE, TRASH, COMMIT after verified trash; conflicts integrity/non-keep-both resolved/skip/fail/committed/deferred marking only on actual outcome, stopped-before-copy kept in unresolved/log/protected, keep-both COPY_LOCAL→UPLOAD→COMMIT_COPY commits copy record then safe deferred restore/PROMOTE_LOCAL→COMMIT; expiry PREFLIGHT fresh rule/provider/root, VERIFY_BASELINE protected/other-rule/hash, DELETE_LOCAL + tombstone, halt skips remaining without hooks; pause/cancel progress phase guard `stopReason` (no CONFLICT overwrite); escaping non-cancel stage/hook failures persist completed records/removals/tombstones NonCancellable before rethrow no S5 listing advance; cancellation partial merge NonCancellable; remote trash naming+MOVE serialized per trash dir mutex cleared with local mutexes; per-phase action maps ConcurrentHashMap; thread-safe RuleRunList/Set/Map wrapper semantics/read-only snapshots/testSchedulerHooks `@Volatile`; canonical stage stubs documented for C/D. `RuleRecordCommitter` wired: `commitBatch(records, overrideCommit)` records-only forced merge callback including empty batches for prune/tombstone/baseline refresh (no hash flush); `flushHashOnly()` independent never retries failed records; one committer per rule run no auto-flush mid-run same persistence timing/write counts; non-S5 merges via `Store.updateSyncedIfRule`, S5 merges via single callback `commitSyncListingAndSyncedIfRule` preserving atomic listing+records; fresh rule/identity/account/opt-in rechecks/rejection unchanged; HashCacheSession checkpoints/flushes via committer hash queue same mutex; `mergeRuleRecords` null-committer fallback retained; planning-time `deps.store.updateSynced` stale-filter prune and explicit `resolveConflicts` direct Store writes unchanged.

**Limits:** Slice A+B1+B2 sequential only — workers hardcoded 1 upload/1 download, default sequential/no settings/parallel/Models/UI changes, no observable sequential behavior change, no Compose/device tests. RuleJobExecutor directly constructs canonical groups (`JobGraphBuilder` rejects duplicate paths/lacks dynamic fields/conflict-copy names/encrypted folder caches/late conflicts); conflict-copy runtime path key not scheduler-lock-covered (B2 sequential only). Deferred C/D: parallel worker pools/settings/UI/fail-fast policy/per-call retry attribution; `ensureLocalDir`/`ensureRemoteDir` compound check-then-act and `RuleRunMap` cross-key/phase-local states need single-flight/pre-creation before >1 workers; diagnostics/progress/bandwidth/remote-client parallel hardening; canonical stage no-op stub mappings documented; check-then-act limitations documented. Owner decisions pending from `/tmp/opencode/arch03-xfer01-research.md` (344 lines): default concurrency keep 1/1 opt-in vs 2/2 default, global vs per-rule concurrency UI, thermal/battery policy, failure policy (`CONTINUE` default recommended), Digest/dispatcher clamp, archive schema, parallel scope uploads/downloads only vs deletes, AUTH breaker, and v0.8 cut A+B vs C+D.

**Files/tests:** new main `sync/RuleJobExecutor.kt`; changed main `sync/SyncEngine.kt`, `sync/RuleRecordCommitter.kt`; new test `Arch03B2EquivalenceTest.kt` (30); changed `RuleRecordCommitterTest.kt` (15→19); no build/deps/CI/scripts/version changes. Not covered on this host: parallel workers/settings/UI (C/D not implemented), Compose/device tests, `JobGraphBuilder` dynamic duplicate/conflict-copy/encrypted folder caches/late conflicts (executor constructs canonical groups directly), concurrent `ensureLocalDir`/`ensureRemoteDir` check-then-act races and cross-key/phase-local `RuleRunMap` states before >1 workers, per-call retry attribution/diagnostics/progress/bandwidth/remote-client parallel hardening.

Release metadata: version remains `0.7.0`/10; **v0.8 Phase 8q unreleased** merged locally at `56f09c5` (4 commits ahead of `origin/main` `0349a82`; docs pending commit/push/CI; `v0.8.0` pending owner); historical Phase 8p §48 at `22323f9`; historical Phase 8o §47 at `0326321`/docs `629a130`; historical Phases 8m/8n §§45–46 at `bc69a81`; historical Phases 8i–8l §§41–44 at `906074b`; historical Phase 8h §40 at `13e95a1`; historical Phase 8f/8g §§38–39; historical Phase 8d/8e §§36–37; historical Phase 8c §§33–35; historical v0.7.0 released at `fb1a215` (tag `v0.7.0`).


## 50. v0.8 Phase 8r review: XFER-07 Slice S3a opt-in engine write-ahead transfer journal recording — XFER-07 Partial (Slices S1+S2+S3a merged; records/recovery-ready state only; no replay/reconciliation/S2 completion merge yet; S3b/S4/S5/S6 remain; journal disabled default); feature `35602e9` (`feat/v08-xfer07-s3a`), review fixes `d31602a` and `32ea1bc` (`feat/v08-xfer07-s3a-fix`), merge `46d03f1`; merged locally at `46d03f1` (**7 commits ahead of `origin/main` `1e3fa00`**; no local `main`; docs pending commit/push/CI); unreleased (version `0.7.0`/10; `v0.8.0` pending owner)

**Status:** merged locally on branch `feature/v1-webdav-sync` at `46d03f1` (**7 commits ahead of `origin/main` `1e3fa00`**; no local `main`; docs pending commit/push/CI; **unreleased**). Combined live-rclone verification on merged `46d03f1` passed (`/tmp/opencode/v08-phase2j-live.log`, `EXIT:0`, BUILD SUCCESSFUL): **2091 total = 2089 passed + 2 skipped, 0 failures/errors, 102 suites** (skipped = `LiveWebDavTest` precondition 4 pass +1 skip + `LiveSyncCollectionTest` 1 skip dedicated env absent); lint debug+release clean (6 pre-existing hints); debug+androidTest APKs built; main XML total 350.68 s. Worktree final `/tmp/opencode/wt/v08-xfer07-s3a-fix` `32ea1bc` (`/tmp/opencode/v08-xfer07-s3a-fix.log`): **101 suites / 2076 total = 2070 passed + 6 skipped, 0 failures/errors** (XML 203.52 s). Delta vs base `1e3fa00` 2007/100 live (2005 pass +2 skip): XFER-07 S3a **+69 tests/+1 suite** — new `TransferJournalEngineTest` 69 (3.384 s); companion DAV-07 L2 +15/+1 (`DavLockCapabilityTest` 13, `ConfigArchiveTest` 47→48, `ServerSettingsUiHelpersTest` 15→16). No build/deps/version/CI/scripts changes.

**Review status:** 3 specialist reviews (data-safety/design, implementation, tests/docs) found **no P0**; P1s and P2s fixed in `d31602a`; delta verification found one remaining P1 (local provider auto-rename/collision suffix mismatch) plus tests fixed in `32ea1bc`; final quick delta found **no P0/P1** with minor P2 notes. Author was a different agent from reviewers. P1s fixed in `d31602a`:
- Outcome-write failure followed by the failure handler transitioned durable `IN_FLIGHT → FAILED` on a recovered store, contradicting the last-intent contract (tests masked it) → outcome-failure tracking blocks `recordFailure` overwrite, leaving the durable intent.
- `start()` never pruned bounds, so after 8 retained runs the 9th ACTIVE header was rejected `CAP_EXCEEDED` → journal stuck/fail-closed every mutation → start pre-prune/reserved slot/post-prune/fail-closed protected cap.
- Pre-MOVE/delete trash references were not durable for replace-upload/delete-remote/delete-local/expiry intents (`backupRef` null; crash after side effect before `REMOTE_TRASHED`/outcome was unrecoverable due to timestamp/random/encrypted trash names) → precomputed durable remote/local trash destinations persisted in the intent before MOVE/rename and reused by actual moves (encrypted refs, reservation cleanup, conflict fail-safe).

Delta found one P1 fixed in `32ea1bc`: local provider auto-rename/collision suffix mismatch — prepared intent/outcome kept unsuffixed ref while the actual trash file was suffixed and there was no recheck under the move lock → `prepareLocalTrashName` fails closed on listing errors; prepared move lock revalidates strict listing/target absent/source present; exact target verified after rename; mismatch attempts restore original path (restore success `FAILED` backupRef cleared; restore failure protected `AMBIGUOUS` with actual safe suffixed trash ref; records/tombstones never advanced/data preserved); copy fallback rejects provider-renamed copies; recorder `recordFailure clearBackupRef`; remote prepared move pre-move/conflict failures clear never-created backupRef, transport ambiguous keeps ref, KDoc 4 attempts exact/no retry; tests.

P2s addressed in `d31602a`: finish load failure fail-open trim → fail-closed no trim/status; broad prior-run protection (different actions/`VERIFIED_DONE` overwritten) → any non-evictable same rule/path protected regardless of action incl. `VERIFIED_DONE`; invalid supplied `backupRef` sanitize/drop → reject/omitted preserves existing; replace-upload stale record localHash snapshot → current local hash snapshot; unbounded `knownStages`/failed-write maps → bounded and cleared; post-side-effect outcome failure skipped quota/hash bookkeeping → verified side effect spends quota/caches hash; failed record merge zero errors marked FINISHED → `INTERRUPTED` retaining entries; disabled parity; prior-run protection transaction; expanded crash matrices (sealed ACTIVE/S5 commit+trim/outcome PUT count/no-journal scope boundaries/privacy).

Final quick delta minor P2 notes: `recordFailure` sanitizes supplied `backupRef` before `clearBackupRef`; KDoc minor; coverage gaps for remote transport keep-ref/copy-fallback rename/recorder clearBackupRef unit; DELETE_REMOTE transport failure recorded `FAILED` not `AMBIGUOUS` though ref is preserved.

**Scope delivered (Partial — Slices S1+S2+S3a; default disabled):** `EngineDeps.journalStore: TransferJournalStore? = null` default disabled; productionDeps remains null/disabled documented; `EngineDeps.journalHooks` test-only; new `sync/TransferJournalRecorder.kt`: per-rule start loads journal/fresh generation via `Store.currentJournalGeneration` negative sentinel fail-closed/invalidates generation-binding-disabled-missing rules/marks stale ACTIVE INTERRUPTED/creates ACTIVE run/prunes with reserved slot; `beginIntent` durably persists IN_FLIGHT/REMOTE_TRASH_INTENT before side effects fail-closed store/schema/cap/generation/prior protected conflict; `updateStage` REMOTE_TRASH_INTENT→REMOTE_TRASHED→IN_FLIGHT; `recordOutcome` VERIFIED_DONE before engine record merge; `recordFailure` FAILED/AMBIGUOUS allowlisted error class incl clearBackupRef; `recordIntegrityMarker`; finish statuses/trim current-run VERIFIED_DONE/INTEGRITY_MARKER only after clean successful record merge; paused/cancelled/error/safety-blocked/failed-commit/interrupted retain entries. `SyncEngine` journaled write-ahead intents/outcomes for uploads, replace uploads (strong ETag/trash fallback), remote deletes, local deletes, expiry deletes; precomputed durable trash refs/destinations; records existing engine merge/committer/S5 path via `onRecordMerge` observation only; no S2 completion merging/recovery in S3a; pre-existing pending entries/prior-run protection; trim only after engine merge/S5 token commit; privacy allowlist (sizes/mtimes/SHA-256/printable ETag/logical paths/refs; no URLs/credentials/secrets/bodies/approvals; redacted toString; archive/debug exclusion).

**Limits:** S3a records/recovery-ready state only — no replay/reconciliation/S2 `applyJournalCompletions` merge yet (S3b); downloads/conflict-copy/restore/explicit `resolveConflicts`/temp-sidecar-spool cleanup/`pendingCleanup` header not journaled (S4/S5); journal disabled default/production wiring owner decision; no recovery of INTERRUPTED/AMBIGUOUS/REMOTE_TRASHED yet; pre-existing pending entries can block intents fail-closed until S3b; expiry N/A backupRef; retention/TTL confirmation and recovery UX owner decisions pending.

**Files/tests:** new main `sync/TransferJournalRecorder.kt`; changed main `sync/SyncEngine.kt`; new test `TransferJournalEngineTest.kt` (69); support `EngineTestSupport.kt`; no build/deps/CI/scripts/version changes. Not covered on this host: S3b/S4/S5/S6 flows, recovery of INTERRUPTED/AMBIGUOUS/REMOTE_TRASHED, downloads/conflict-copy/restore/resolveConflicts/sidecar-spool/pendingCleanup journaling, production wiring (null/disabled), Compose/device tests, remote transport keep-ref/copy-fallback rename/recorder clearBackupRef unit gaps.

Release metadata: version remains `0.7.0`/10; **v0.8 Phase 8r unreleased** merged locally at `46d03f1` (7 commits ahead of `origin/main` `1e3fa00`; docs pending commit/push/CI; `v0.8.0` pending owner); historical Phase 8q §49 at `56f09c5`; historical Phase 8p §48 at `22323f9`; historical Phase 8o §47 at `0326321`/docs `629a130`; historical Phases 8m/8n §§45–46 at `bc69a81`; historical Phases 8i–8l §§41–44 at `906074b`; historical Phase 8h §40 at `13e95a1`; historical Phase 8f/8g §§38–39; historical Phase 8d/8e §§36–37; historical Phase 8c §§33–35; historical v0.7.0 released at `fb1a215` (tag `v0.7.0`).

## 51. v0.8 Phase 8s review: DAV-07 L2 persisted advisory lock capabilities, root capability parsing and probe fallback — DAV-07 Research/L1+L2 capability layer (advisory lock capability reporting/persistence/UI/probe fallback only; no engine lock acquisition/client LOCK-UNLOCK/rule opt-in toggle/lease persistence/active lock detail; engine coordination research/deferred owner go/no-go pending); feature `d7fece3` (`feat/v08-dav07-l2`), review fixes `4fb19eb` (`feat/v08-dav07-l2-fix`), merge `5c17762`; merged locally at `5c17762` (**7 commits ahead of `origin/main` `1e3fa00`**; no local `main`; docs pending commit/push/CI); unreleased (version `0.7.0`/10; `v0.8.0` pending owner)

**Status:** merged locally on branch `feature/v1-webdav-sync` at `5c17762` (parent of `46d03f1`; **7 commits ahead of `origin/main` `1e3fa00`**; no local `main`; docs pending commit/push/CI; **unreleased**). Combined live-rclone verification on merged `46d03f1` passed (`/tmp/opencode/v08-phase2j-live.log`, `EXIT:0`, BUILD SUCCESSFUL): **2091 total = 2089 passed + 2 skipped, 0 failures/errors, 102 suites** (skipped = `LiveWebDavTest` precondition 4 pass +1 skip + `LiveSyncCollectionTest` 1 skip dedicated env absent); lint debug+release clean (6 pre-existing hints); debug+androidTest APKs built; main XML total 350.68 s; `DavLockCapabilityTest` 121.620 s includes 120.18 s non-retry wait test. Worktree final `/tmp/opencode/wt/v08-dav07-l2-fix` `4fb19eb` (`/tmp/opencode/v08-dav07-l2-fix.log`): **101 suites / 2022 total = 2016 passed + 6 skipped, 0 failures/errors** (XML 479.16 s). Delta vs base `1e3fa00` 2007/100 live (2005 pass +2 skip): DAV-07 L2 **+15 tests/+1 suite** — new `DavLockCapabilityTest` 13 (121.620 s), changed `ConfigArchiveTest` 47→48 (51.989 s), `ServerSettingsUiHelpersTest` 15→16 (0.182 s); companion XFER-07 S3a +69/+1 (`TransferJournalEngineTest` 69 at 3.384 s). No build/deps/version/CI/scripts changes.

**Review status:** 3 specialist reviews (spec/data-safety, implementation, tests/docs) found **no P0/P1 code**; one docs-accuracy P1 (live-env pass/skip delta caveat) documented; P2s fixed in `4fb19eb`; delta verification found **no P0/P1** with minor P2 notes. Author was a different agent from reviewers. P2s fixed in `4fb19eb`:
- Strict persisted booleans via non-null `JsonElement` sentinel fields distinguishing legacy missing vs explicit JSON null; explicit null/strings/numbers/objects/arrays rejected with `SerializationException`; nullable fields omitted on encode (`@EncodeDefault(NEVER)`).
- Unreachable/tautological coordination guard removed/document serializer guarantee + honest forged-normalization tests; recommendation ordering prioritizes derived full coordination/`anyLockingAdvertised` so forged `lockSupported=false` with true prerequisites reports full coordination rather than “does not advertise locking”.
- Depth-1/large/malformed multistatus root-only bounded XML isolation preserving root namespace declarations so >256 siblings/>256 KiB/malformed siblings no longer degrade valid root lock flags.
- One-time legacy PROPFIND body fallback on HTTP 400/405/501 at each depth without `<lockdiscovery/>` preserving quota/ETag/legacy results with strict lock fields null/unknown/static note, no retry for 401/403/429/5xx/redirect/network/cancel; tests.

Delta minor P2 notes: no dedicated oversized isolated-root probe test; fallback non-retry matrix missing explicit redirect/cancel (though code/other tests cover); `legacyFallbackCode` recorded only when legacy probe succeeds.

**Scope delivered (Research/L1+L2 capability layer; advisory only, no engine locking):** `ServerCapabilities` tri-state persisted `exclusiveWriteLockSupported`/`sharedWriteLockSupported`/`lockDiscoverySupported` Boolean? null unknown; derived fail-closed `lockCoordinationSupported = unlockSupported && lockDiscoverySupported == true && exclusiveWriteLockSupported == true`; custom serializer persists normalized derived boolean/ignores forged/recomputes on decode/non-boolean rejection/legacy missing null/false; existing lockSupported/unlockSupported unchanged; compat constructors/copy overloads; `PropfindParser.RootCapabilityProps` strict lock booleans + malformed flags via DavLock multistatus parsers root href, loose legacy supportedLockScopes retained; `DavLock.supportsSharedWriteLock`; `WebDavClient.probeCapabilities` requests `<lockdiscovery/>`, strict 2xx valid incl zero active locks true, 404/absent/malformed false, null only root props unavailable; notes advisory-only scopes/discovery + “not used by sync engine”; no tokens/hrefs persisted; probe non-mutating/bounded/no LOCK; rclone noncompliant 404/bare tokens → coordination false; ConfigArchive validation; UI sanitized “Locking (advisory)” section/recommendations/share, dialog dynamic; quota/checksum/sync-collection lines unchanged; tests.

**Limits:** no engine lock acquisition/client LOCK-UNLOCK/rule opt-in toggle/lease persistence/active lock detail; engine coordination research/deferred owner go/no-go pending; no shared/collection engine locks; no live compliant lock server verified (rclone v1.76.1 non-compliant 404 lockdiscovery/bare numeric tokens/201 existing LOCK); advertised-vs-verified fail-safe; compatibility fallback leaves strict lock fields unknown; owner decisions pending engine go/no-go/noncompliant policy/UI visibility/templates.

**Files/tests:** changed main `sync/ServerCapabilities.kt`, `sync/PropfindParser.kt`, `sync/DavLock.kt`, `sync/WebDavClient.kt`, `sync/ConfigArchive.kt`, `ui/ServerSettingsUi.kt`; new test `DavLockCapabilityTest.kt` (13); changed tests `ConfigArchiveTest.kt` (47→48), `ServerSettingsUiHelpersTest.kt` (15→16), `ServerCapabilitiesTest.kt` (16 unchanged count), `WebDavClientConformanceTest.kt` (13 unchanged count), support `EngineTestSupport.kt`; no build/deps/CI/scripts/version changes. Not covered on this host: engine locking (not implemented; advisory only), live compliant lock server, Compose/device tests for advisory capability UI/share, oversized isolated-root probe test, explicit redirect/cancel fallback non-retry matrix, `legacyFallbackCode` when legacy probe fails.

Release metadata: version remains `0.7.0`/10; **v0.8 Phase 8s unreleased** merged locally at `5c17762` (7 commits ahead of `origin/main` `1e3fa00`; docs pending commit/push/CI; `v0.8.0` pending owner); Phase 8r §50 at `46d03f1`; historical Phase 8q §49 at `56f09c5`; historical Phase 8p §48 at `22323f9`; historical Phase 8o §47 at `0326321`/docs `629a130`; historical Phases 8m/8n §§45–46 at `bc69a81`; historical Phases 8i–8l §§41–44 at `906074b`; historical Phase 8h §40 at `13e95a1`; historical Phase 8f/8g §§38–39; historical Phase 8d/8e §§36–37; historical Phase 8c §§33–35; historical v0.7.0 released at `fb1a215` (tag `v0.7.0`).

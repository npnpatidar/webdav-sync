# WebDAV Sync for Android

Selectively sync folders on a phone ↔ a private/self-hosted WebDAV server
(built for Nextcloud). Each folder rule has its own direction, file-type
filter, remote directory, expiry and encryption settings — the same local
folder can feed several rules, e.g. `*.jpg → /photos` and `*.pdf → /docs`.

**Current version:** **0.6.0 (versionCode 9)** — `v0.6.0` is **released** at
`f4ce09a` (tag `v0.6.0`; changelog `[0.6.0] - 2026-12-29`). `v0.5.1` was
released 2026-12-28 at `727cb39` (tag `v0.5.1`; PR #1 setup-gradle SHA bump
merged as `f3502ad` with CI green; PR #3 Gradle wrapper + 10 deps deferred).

**v0.7 Phase 5 is merged into local mainline** at **`436c9e4`** (branch
`feature/v1-webdav-sync`, 5 commits ahead of `origin/main` **`92c9d3a`**):
safety feature `5c3110f` + review fixes `5f53991`, DAV feature `a1126aa` +
review fixes `36eea0f`, merge `436c9e4` (DAV merged onto `5f53991`; safety
fast-forwarded first). Docs are dirty pending commit/push/CI; version stays
**`0.6.0`/9** and the **v0.7.0 release is pending owner**. **Main live-rclone
verification on `436c9e4` passed** (`/tmp/opencode/v07-phase5-live.log`,
`EXIT:0`): **1208 total = 1207 passed + 1 rclone `LiveWebDavTest` skip, 0
failures/errors, 61 suites**. Non-live worktree equivalents: safety fix
worktree **1174 total = 1169 passed + 5 `LiveWebDavTest` skipped, 59
suites**; DAV fix worktree **1158 total = 1153 passed + 5 skipped, 58
suites**. +84 tests/+5 suites vs Phase 4b baseline 1124/56 (new `SafetyTest`
19, `EngineSafetyTest` 20, `SafetyUiTest` 9, `DavConditionalTest` 5,
`RetryBackoffTest` 7; changed `WebDavTransportAndStatusTest` 11→22,
`ServerCapabilitiesTest` 10→16, `ServerSettingsUiHelpersTest` 9→12,
`PropfindParserTest` 18→19, `WebDavUrlAndCodecTest` 22→23,
`RulesAndWorkerTest` 42→44; `ConfigArchiveTest` 41 and `SyncEngineTest` 87
unchanged in live XML). `lintDebug` + `lintRelease` clean (6 pre-existing
hints); debug + androidTest APKs built.
Phase 5 delivers:
- **SYNC-11 mass-delete / mass-change safety brakes (Done-with-limits)**:
  counted destructive operations are local deletes/trash, remote deletes/
  trash, local/remote replace ops, keep-both conflict replacements and
  precomputed expiry deletions; trash-retention sweep excluded. Denominator
  `max(localVisible, remoteVisible, tracked, 1)`; defaults
  `massDeleteMaxPercent=25`, `massDeleteMaxCount=50`,
  `massDeleteMinCountForPercent=5`; count blocks `> maxCount`, percent blocks
  `>= floor && percent > maxPercent`; nullable per-rule overrides fall back to
  normalized global on null/invalid; empty-side guard when one side is 0
  while other/tracked non-empty (including both 0 + tracked). Bypass only via
  per-rule `allowMassDeletes=true` or one-shot `SafetyApproval(ruleId,
  fingerprint SHA-256, expiresAtEpochMs 5min TTL, nonce)` waiving
  count/percent/empty-side only, never path/root; invalid/expired/mismatched/
  replay blocked (`APPROVAL_REPLAY`); approval parse bounds; process-local
  bounded replay registry (128 evict-oldest). Blocked run evaluated after
  plan + expiry candidates and before any destructive mutation/remote root
  create/temp cleanup/record pruning/expiry/trash sweep; temp cleanup and
  MKCOL deferred until after safety. Blocked rule returns early with no
  file/remote/record/baseline changes (earlier rules may have run); run stops
  after first blocked rule with `safetyBlockedCount`; WorkerDecision
  safety-blocked SUCCESS only if `errors==0` (mixed errors follow normal
  retry/failure); blocked log/UI/notification wording precise and privacy-
  aware; manual confirmation dialog shows counts/percent/reason/fingerprint/
  rule and reruns one-shot approval with fresh nonce; scheduled worker
  requires manual confirm or per-rule `allowMassDeletes`; Explainable blocked
  state health/why-didn't-run safety branch ahead of ERROR. Limits:
  trash-retention sweep and explicit per-path `resolveConflicts` not counted
  (path/root guarded, user-confirmed per path); multi-rule first blocked plan
  only and run stops; no mass-rename brake yet; no dry-run preview before
  dialog (run then confirm); files from only first blocked rule dialog;
  process-local replay registry; tiny/legal deletes unaffected; scope UI
  help note.
- **SYNC-15 rule-root & never-synced protection (Done-with-limits)**:
  `SafetyPaths` rejects blank/root/`.`/`..`/leading-trailing-duplicate
  separators/backslash/NUL/control; remote targets strictly below rule root;
  local SAF resolved descendants never tree root; opaque SAF providers only
  authority + distinct document-id fallback; legal names preserved
  (leading/trailing spaces/dots, Unicode, colon, percent, internal spaces);
  unsafe local/remote listing names become non-confirmable path safety blocks
  (no retry/confirm advice); planner deletion propagation requires a
  non-tombstone baseline (untracked/tombstones protected); engine refuses
  deletes without baseline; delete record pruning deferred until safety
  allows; expiry exact resolved child + root check; download replace backup
  passes root; null display names resolve doc-id basename or fail closed;
  `resolveConflicts` path/root guards; no cascade rule-root deletion/tree
  root retained; 404/proxy empty-listing guard and root creation after
  safety; StateCodec normalizes global safety fields, corrupt per-rule
  evaluation falls back safe. Limits: opaque SAF provider cannot verify path
  hierarchy; engine temp cleanup deferred on block documented.
- **DAV-10 remaining protocol status (Partial/Done-with-limits; hooks
  exposed, engine integration future)**: new `sync/DavConditional.kt` and
  `sync/RetryBackoff.kt`. `If` header builder/validator (RFC 4918
  tagged/untagged lists, case-insensitive `Not`, lock tokens any absolute URI
  scheme Coded-URL, entity tags RFC etagc incl brackets with empty `""`
  rejected intentionally strict, resource tags path-absolute/absolute-URI
  rejecting `#` fragments, whitespace between tagged lists, injection/
  overlength guards, Lock-Token formatting); `HttpDates.formatGmt`/
  `requireFormatGmt` strict IMF-fixdate seconds truncated/out-of-range
  rejected; client conditional overloads `putReplaceConditional`,
  `deleteRemoteConditional` 4-arg, `moveRemoteConditional`, `copyRemote`/
  `copy` supporting If/If-Match/If-Unmodified-Since (`If-Match` precedence;
  validated before network; `If-Unmodified-Since` omitted when `If-Match`
  present), COPY Destination built from base+encoded path preserving base
  path/removing `..`/empty segments, `Overwrite` default `F` data-safe
  optional `T`, COPY not auto-retried, status 201/204 true/412/409 false/207
  strict multistatus all-2xx or failure capped detail 10/4096/mapped
  423/424/507/others, `RemoteApi` default methods backward-compatible. Global
  `RetryAfterTracker` per-client monotonic deadline (wall only for date
  delta, rollback-safe) honoring seconds/HTTP-date cap default 60s
  (`WebDavClientConfig.globalBackoffMaxSeconds` default 60, 0 disables;
  `fromProfile` inherits default, no profile field yet) fallback 1s
  missing/malformed, extend-only, 50ms cancellation-aware slices checking
  OkHttp call cancel/thread interrupt/concurrent extension, applied outermost
  to global + retry + probe/control waits (prompt cancel), existing 2s
  per-request retry cap preserved. Limits: `If`/lock helpers and conditional
  mutations/COPY/`If-Unmodified-Since` are exposed APIs/hooks not auto-wired
  into `SyncEngine`/lock support DAV-07/rename/mirror (COPY not used by
  engine yet); cooldown per-client/process memory no persistence/public reset
  API; sync-collection advertised-only; tests adapted not weakened.
- **DAV-01 deep probe/report share helpers (Partial updated)**: OPTIONS
  methods/headers COPY/MOVE/LOCK/UNLOCK + PROPFIND root `supportedlock`/
  quota/sync-collection/notes; `ServerCapabilities` fields
  `unlockSupported`, `partialPutSupported` (null=unknown no unsafe trial),
  `digestChecksumSupported` (null=unknown no unsafe trial), computed
  `copyMoveSupported` (defaults/legacy JSON compat); supportedlock parsing
  only 200 propstat/write scopes, malformed/negative quota→null; Depth0/
  Depth1 fallback preserved; headers only successful/405; recommendations
  extended; pure share/copy helpers `buildShareText`/
  `capabilityReportClipboardText`/`capabilityReportShareText`/summary strict
  allowlisted structured output with raw Server/MS-Author-Via reduced to
  presence flags, notes/errors counts, non-standard methods/reports dropped,
  STRICT redaction, Unicode bidi/format stripping (BMP; supplementary Cf tag
  controls limitation), surrogate-safe truncation/caps, aliases same
  pipeline, no credentials/URLs/usernames. Limits: share/copy button not
  wired into `CapabilityReportDialog`/`App.kt` (App.kt unowned), report
  dialog still lacks copy/share UI; partial PUT/digest unknown;
  sync-collection advertised-only; no REPORT trial.
- **Phase 5 reviews:** safety 3 specialist reviews found no P0; P1 expiry
  brake/applyExpiry clock+snapshot divergence fixed `5f53991`; delta complete
  no P0/P1 (P2: approval replay registry bounded 128 evict-oldest process-
  local, parse/evaluate expiry boundary asymmetry; `REVIEW.md` §24). DAV 3
  specialist reviews found no P0; P1 global 429 blocking/uncancellable +
  wall-clock/extension and share-text URL/username leakage + Unicode/
  surrogate truncation fixed `36eea0f`; delta complete no P0/P1 (P2:
  supplementary Unicode Cf tag controls not stripped by share control
  stripper, empty entity-tag strictness documented/intentional, share/copy
  builders not wired App dialog; `REVIEW.md` §25). Merge integrity verified.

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
§14). See [CHANGELOG.md](CHANGELOG.md) `[Unreleased]` for Phase 5 (current)
and Phase 4b/4/3c/3/2/1 (historical), `[0.6.0] - 2026-12-29` for released v0.6.0,
and `[0.5.1] - 2026-12-28` for prior history.

## Features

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
- **Automation contracts (v0.7 Phase 4b, AUTO-04/SEC-08 partial; not wired)**:
  pure JVM contract for external broadcasts, deep links, Locale/Tasker/
  MacroDroid plugin bundles/notices, caller authorization and sanitized audit
  entries; see the Phase 4b status above and `REVIEW.md` §23. No manifest
  permission/receiver/plugin activity/intent filters/runtime wiring yet.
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
  hints absent, ignored `Expect` may wait up to the read timeout, no automated
  certificate expiry warning/rotation.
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
  usernames) but are not yet wired into the report dialog. Limits: partial
  PUT/digest unknown (no unsafe trial); capability report copy/share UI still
  absent (`CapabilityReportDialog`/App.kt not wired); `sync-collection` is
  advertised-only; no REPORT trial.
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
  `sync-collection` advertised-only; no REPORT trial.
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
- **Resumable downloads (cross-run)**: within-run retries use
  `Range`/`If-Range`/`If-Match` with a strong ETag only (weak or missing ETags
  restart from zero), validate `206` `Content-Range`, require the response
  ETag to match sent validators, restart safely on `200`/`416` or provider
  append failure, and bound attempts (4) and size per attempt. A conditional
  `200` must prove `If-Match` with a matching ETag. Cross-run resume is
  eligible only with a strong quoted ETag plus known listing size ≥ 0; weak or
  missing ETags and unknown sizes keep within-run resume only (no sidecar).
  Stable hidden files `.wds-part-<key>` and `.wds-resume-<key>` live in the
  target folder, where `<key>` is the first 32 hex chars (128-bit) of
  SHA-256(`ruleId\nrelativePath\nremotePath`). The strict v1 sidecar (≤1024
  bytes, all four fields required) stores `v=1`, `size=`, `etag=` (base64url
  strong ETag), and `enc=0|1`; it contains no plaintext names or content
  (local metadata is locally visible). The pair survives retryable
  network/read exhaustion and cancellation when >0 wire bytes were written,
  and is deleted on success, 412, final 416, malformed/4xx, size/cap mismatch,
  decrypt/hash failure, target race/promote/snapshot failure, invalid sidecar,
  or non-resumable paths. A complete adopted temp (`size == expected`) is
  promoted directly on the next run without GET (no 416 re-download);
  encrypted downloads resume ciphertext then decrypt; replace-existing
  downloads participate with the snapshot/hash guard. Corrupt/invalid/version
  or enc mismatch/size or ETag mismatch/missing temp/size out of bounds/zero
  mtime/stale >7 days discards the pair and starts fresh; 1-hour orphan sweeps
  remove leftover temps/sidecars. Stable temp/sidecar creation uses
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
  200/ignores Range or the provider cannot append. Cross-run resume (Batch A
  `454036b`) is limited to strong quoted ETags plus known listing size ≥ 0 and
  stores a strict visible v1 sidecar (expected wire size, base64url strong
  ETag, encryption flag; no plaintext names/content) beside a stable
  `.wds-part-<key>` temp; weak/missing ETags or unknown size get within-run
  resume only. Unencrypted partial plaintext may persist locally up to 7 days
  after cancellation/network failure (privacy note); pairs are discarded on
  invalid/mismatched metadata, 412/final 416/4xx, size/cap/decrypt/hash/target
  failures, or after 7 days, and 1-hour orphan sweeps clean residue. Replacing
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
  device change; there is no automated certificate expiry warning/rotation.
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
  advertises; no REPORT trial. Pure share/copy helpers are strict allowlisted/
  redacted (no credentials/URLs/usernames, STRICT redaction, Unicode bidi/
  format stripping BMP) but are not wired into `CapabilityReportDialog`/
  `App.kt`; report dialog has no copy/share button yet; supplementary Unicode
  Cf tag controls are not stripped by the share control stripper; empty
  entity-tag strictness is documented/intentional. Capability-aware behavior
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
  weakened. DAV-01 — share/copy helpers pure only, report dialog not wired;
  partial PUT/digest unknown; no REPORT trial; supplementary Unicode Cf tag
  controls not stripped by share stripper. P2 notes `REVIEW.md` §§24–25.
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
```

## Docs

- [REQUIREMENTS.md](REQUIREMENTS.md) — refined requirements
- [PLAN.md](PLAN.md) — architecture, review decisions, plan
- [TESTING.md](TESTING.md) — test matrix, live server suite, data-loss cases
- [BUILDING.md](BUILDING.md) — this machine's exact build path and signing
- [REVIEW.md](REVIEW.md) — consolidated reviews + resolution status
- [CHANGELOG.md](CHANGELOG.md) — release history
- [HANDOFF.md](HANDOFF.md) — detailed session handoff/onboarding

## Testing status

**1208 tests on current Phase 5 mainline (`436c9e4`)** — live-rclone
verification on main passed (`/tmp/opencode/v07-phase5-live.log`, `EXIT:0`):
**1208 total = 1207 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors
across 61 suites**. Non-live worktree equivalents: safety fix worktree
`/tmp/opencode/wt/v07-safety-fix` = **1174 total = 1169 passed + 5 opt-in
`LiveWebDavTest` skipped, 59 suites**; DAV fix worktree
`/tmp/opencode/wt/v07-dav-fix` = **1158 total = 1153 passed + 5 skipped, 58
suites**. +84 tests/+5 suites vs Phase 4b baseline 1124/56 (new `SafetyTest`
19, `EngineSafetyTest` 20, `SafetyUiTest` 9, `DavConditionalTest` 5,
`RetryBackoffTest` 7 = +60; changed `WebDavTransportAndStatusTest` 11→22 (+11),
`ServerCapabilitiesTest` 10→16 (+6), `ServerSettingsUiHelpersTest` 9→12 (+3),
`PropfindParserTest` 18→19 (+1), `WebDavUrlAndCodecTest` 22→23 (+1),
`RulesAndWorkerTest` 42→44 (+2); `ConfigArchiveTest` 41 and `SyncEngineTest`
87 unchanged). `lintDebug` + `lintRelease` clean (6 pre-existing hints); debug
+ androidTest APKs built. Phase 5 commits are linear on Phase 4b docs
`92c9d3a` on branch `feature/v1-webdav-sync` (5 ahead); **`origin/main` is
`92c9d3a`** (docs dirty pending commit/push/CI). Version stays `0.6.0`/9;
**v0.7.0 release pending owner**. Review: safety 3 specialist reviews (no P0;
P1 expiry brake/applyExpiry clock+snapshot divergence fixed `5f53991`; delta
complete no P0/P1; P2 notes approval replay bounded 128 process-local, parse/
evaluate expiry boundary asymmetry; `REVIEW.md` §24); DAV 3 specialist reviews
(no P0; P1 global 429 blocking/uncancellable + wall-clock/extension and
share-text URL/username leakage + Unicode/surrogate truncation fixed
`36eea0f`; delta complete no P0/P1; P2 notes supplementary Unicode Cf tag
controls not stripped, empty entity-tag strictness documented/intentional,
share/copy builders not wired App dialog; `REVIEW.md` §25); merge integrity
verified. P2/test gaps: pure-JVM/helper tests only (no Compose/instrumented UI
tests; `androidTest` compile only); safety brakes exclude trash sweep and
explicit per-path resolveConflicts, stop at first blocked rule, no
mass-rename brake/dry-run preview, process-local replay registry; opaque SAF
hierarchy unverifiable; DAV conditionals/COPY/429 hooks not engine-wired,
cooldown memory-only; DAV-01 share/copy not wired and partial PUT/digest
unknown.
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
Coverage includes pure-JVM logic, MockWebServer WebDAV client tests (72),
config archive engine/UI (41+21), transfer progress/control/UI (15+8+14),
automation contract/link/plugin (18+14), Phase 5 safety/engine/UI (19+20+9),
DAV conditionals/backoff (5+7), notification/worker helpers,
capability probe/UI helpers, TLS/CA/client-cert/proxy tests,
transport/status hardening, parser/codec/presentation helpers, schedule/
cron/condition evaluator+UI helpers, redaction/diagnostics bundle/app-lock
policy + security UI/export tests, advanced filter engine/UI/template/health
helpers (`FileFilterTest` 19, `FilterFormUiTest` 18, `RuleTemplatesUiTest` 8,
`SyncPresentationTest` 29, `RulesAndWorkerTest` 44,
`RuleConditionsTest` 7, `RuleOverlapTest` 7, `CronExpressionTest` 8,
`ScheduleEvaluatorTest` 26, `ExpandedConditionsTest` 9, `LogRedactionTest`
58, `DiagnosticsBundleTest` 22, `AppLockPolicyTest` 15, `AppLockUiTest` 16,
`SecurityUiTest` 13, `DebugBundleExportTest` 10,
`ScheduleFormUiTest` 20, `ConditionFormUiTest` 5, `DiagnosticsUiTest` 6),
Keystore blob framing, trash/retention (40), Range resume (40), download caps
(4), encrypted folders/padding (29), final review fixes (43), planner (30),
hash hardening (25), content hash (3), verify contents (30), cross-run resume
(30), replace fallback (9), weak ETag compatibility (17), URL/codec (22),
paths (9), and end-to-end `SyncEngine` tests (87) against in-memory
SAF/WebDAV fakes. Lint debug + release (`abortOnError`,
`warningsAsErrors`), R8 release builds and `:app:assembleDebugAndroidTest`
compile run in CI. The 3 instrumented `androidTest` classes are compiled only
(no device/KVM on host/CI); see TESTING.md for the on-device follow-up list
and signed-release verification.

# WebDAV Sync for Android

Selectively sync folders on a phone ↔ a private/self-hosted WebDAV server
(built for Nextcloud). Each folder rule has its own direction, file-type
filter, remote directory, expiry and encryption settings — the same local
folder can feed several rules, e.g. `*.jpg → /photos` and `*.pdf → /docs`.

**Current version:** **0.6.0 (versionCode 9)** — `v0.6.0` is **released** at
`f4ce09a` (tag `v0.6.0`; changelog `[0.6.0] - 2026-12-29`). `v0.5.1` was
released 2026-12-28 at `727cb39` (tag `v0.5.1`; PR #1 setup-gradle SHA bump
merged as `f3502ad` with CI green; PR #3 Gradle wrapper + 10 deps deferred).

**v0.7 Phase 3c (security UI/integration) is merged into local main** at
**`d629a1c`** (branch `feature/v1-webdav-sync`, 4 commits ahead of
`origin/main` **`e23e95e`**): `f8af5d3` feature (app-lock gate/settings, log
privacy controls/display redaction, debug bundle export), `0836f9c` review
fixes (generic path redaction, app-lock recovery/normalization, export
state), `d260a6f` fix2 (spaced/delimited paths, export transitions), `d629a1c`
fix3 (full spaced/delimited path spans), linear on Phase 3 docs `e23e95e`.
Docs are dirty pending commit/push/CI; version stays **`0.6.0`/9** and the
**v0.7.0 release is pending owner**. **Worktree XML
`/tmp/opencode/wt/v07-security-ui-fix2/app/build/test-results/testDebugUnitTest`:
947 total = 942 passed + 5 `LiveWebDavTest` skipped, 0 failures/errors, 49
suites**; **main live-rclone verification on `d629a1c` passed** (`/tmp/opencode/v07-security-ui-live.log`, `EXIT:0`): **947 total = 946 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 49 suites**. Phase 3c replaces the earlier pure
helpers with wired features:
- **App lock (SEC-01 done-with-limits)** — persisted `appLockEnabled=false`,
  `appLockTimeoutSeconds=60` (0/15/30/60/120/300; persisted invalid
  timeout/flags normalized safely on decode, corrupt flags fail closed),
  `appLockOnScreenOff=false`; pure `AppLockPolicy` + `AppLockController` wired
  with monotonic clock in a root Compose gate (no content composed when
  locked; launch locked, resume timeout boundary, timeout 0 immediate,
  repeated background keeps first timestamp, screen-off lock when configured,
  rollback fail closed, invalid enabled config fail closed even after auth,
  insecure device fails closed never auto-unlocks, enabling locks immediately
  on save, disabling clears state/attempts). Unlock uses Android's system
  device-credential prompt (`KeyguardManager.createConfirmDeviceCredentialIntent`,
  PIN/pattern/password/biometric per system); cancel/failure stays locked;
  guidance + security-settings shortcut fallback. Settings “App lock” section
  (enable blocked with guidance when device insecure, timeout
  Immediate/15s/30s/1m/2m/5m, lock on screen off, device screen lock
  description, validation blocks save). Limits: device credential only (no
  in-app PIN), no androidx.biometric prompt library, no lockout/audit,
  notification/widget gating still out, no Compose/device instrumentation
  tests; recovery from invalid in-memory config via clear data/reinstall/
  system settings.
- **Log privacy controls and display redaction (SEC-04 done-with-limits;
  notifications still out)** — persisted `logRedactionLevel` String default
  `NONE` (secrets always removed), unknown/corrupt persisted value normalized
  to `PATHS`, missing/blank `NONE`; UI levels None (secrets only)/Paths/Strict
  with descriptions/limits note. State-derived `RedactionUiContext` covers
  rule/profile names, rule labels/tree URIs/decoded/display components/remote
  paths, profile base-URL paths, synced record relative paths/URIs, log
  conflict paths, usernames/hosts/SSIDs/encrypted blobs (never decrypted).
  Redaction applies to Logs list/filter/attention/detail/conflict review,
  Home recent/folder rows, Folders inspector overview/activity,
  `SyncViewModel` completion snackbar; search matches redacted display text;
  conflict resolution uses raw paths. Cached `PreparedRedactor`/context with
  off-main snapshot/warm-up (`Dispatchers.Default`, SYNCHRONIZED lazy),
  batched redaction/loading states, stale-context drops. Generic PATHS/STRICT
  bounded heuristic covers absolute/relative/Windows/UNC paths,
  spaced/parenthesized chains and URL/file-URI tails, quote/angle/apostrophe/
  inner-quote-delimited paths, `@`/`=` tokens, `content://`/`file://` URIs,
  standalone filenames with common extensions (not TLD-like
  com/net/org/local), unicode. Limits: anchored path/URL tails up to 4
  continuation tokens/2048 URL chars, generic path 512 chars, standalone
  filename max 2 continuations/3 words with case guards, input 256 KiB/output
  64 KiB, unkeyed 12-hex placeholders/offline dictionary caveat, conservative
  over-redaction of path-like prose, PATHS may hide rule/profile names/
  segments, extensionless arbitrary names only hidden when known from state,
  helper Prepared over-bound conflict chunks cost scales (UI context includes
  all state log conflicts so one pass normally), notifications already
  counts-only/no log text, no notification content-hiding option/sync metrics.
- **Sanitized debug bundle export (UX-05 partial updated)** — Settings
  “Privacy & diagnostics” export via SAF `CreateDocument("application/json")`
  with safe filename; pure `buildDebugBundleInput` from saved state/logs +
  injected app version/device info/counts/safe settings summary keys (no
  secrets/certs/SSIDs/URLs/passphrases) + knownSecrets/rule+profile names/file
  paths; export redaction forced ≥PATHS; `DiagnosticsBundle.build` on
  `Dispatchers.IO` (deterministic JSON, 128 KiB UTF-8 byte cap, 200 newest
  logs, bounded conflicts, truncation indicators). Activity-scoped
  `DebugBundleExportViewModel` outside the lock gate survives rotation/
  lock-gate disposal/unlock (in-memory bounded 128 KiB payload, not
  process-death durable), pure prepare overwrite/concurrent validation/write
  success/error/cancel/message transitions, one-shot `consumeMessage` wired
  (no stale replay), SAF write on viewModelScope+IO app context, pending
  cleanup on success/cancel/error, no bundle content logged; export uses saved
  settings not drafts. Limits: no import/archive/retention UI (existing Store
  200-log cap), no process-death pending export durability, no
  Compose/instrumented tests.

**Phase 3c verification/reviews:** worktree XML `/tmp/opencode/wt/v07-security-ui-fix2`
**947 total = 942 passed + 5 `LiveWebDavTest` skipped, 0 failures/errors, 49
suites**; +55 tests/+3 suites vs Phase 3 892/46 (+39 new-suite tests = new
`AppLockUiTest` 16, `SecurityUiTest` 13, `DebugBundleExportTest` 10; +16
changed-suite = `LogRedactionTest` 48→58, `DiagnosticsBundleTest` 20→22,
`SyncPresentationTest` 27→29, `WebDavUrlAndCodecTest` 19→21);
intermediate counts feature 924/49, fixes 934, fix2 943, fix3 947; lint
debug+release clean (6 pre-existing hints); debug + androidTest APKs built.
**Main live-rclone verification on `d629a1c` passed** (`/tmp/opencode/v07-security-ui-live.log`, `EXIT:0`): **947 total = 946 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 49 suites**. Reviews: 3 specialist reviews of
`f8af5d3` (no P0; P1s PATHS path leaks/generic path misses + invalid persisted
timeout lockout/unrecoverable recovery, plus P2s); fixes in
`0836f9c`/`d260a6f`/`d629a1c`; multiple focused delta re-reviews; **final
closure verification of `d629a1c` complete: no P0/P1** (P2 notes:
`SyncViewModel.consumeMessage` no direct unit test though UI wiring/clear
helper tested; generic path heuristic bounded/conservative over-redaction
limits; prepared over-bound conflict chunks cost scales; no Compose/
instrumented tests); remaining P2 notes in `REVIEW.md` §19.

**Historical Phase 3** (`4f91d4c`, docs `e23e95e`; superseded by Phase 3c):
flexible schedules (`ScheduleSpec`/`TimeWindow`/cron/validation/next-3
preview), expanded Ethernet/USB/VPN/metered/speed/power-save/thermal
conditions, `ScheduleRescheduleReceiver`/catch-up/battery card/schedule-only
why-didn't-run, pure `LogRedaction`/`DiagnosticsBundle`/`AppLockPolicy`
helpers and schedule/condition UI; **892 tests/46 suites** (live passed 891 +
1 rclone skip; non-live 887 passed + 5 skipped; `REVIEW.md` §§16–18).
Historical Phase 2 (`64d5a2e`): 709 total = 704 non-live passed + 5 skipped,
37 suites, live 708 passed + 1 skip; historical Phase 1 (`95416d5`): 631
total, 34 suites; historical v0.6.0 release (`f4ce09a`): 557 total, 29 suites.
See [CHANGELOG.md](CHANGELOG.md) `[Unreleased]` for Phase 3c (current) and
Phase 3/2/1 (historical), `[0.6.0] - 2026-12-29` for released v0.6.0, and
`[0.5.1] - 2026-12-28` for prior history.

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
  done-with-limits)**: Settings “Privacy & diagnostics” chooses redaction
  level None (secrets only), Paths or Strict; secrets are always removed.
  Redaction covers Logs list/filter/attention/detail/conflict review, Home
  recent/folder rows, Folders inspector overview/activity and the completion
  snackbar; log search matches redacted display text while conflict
  resolution still uses raw paths internally. State-derived dictionaries
  include rule/profile names, folder labels/URIs/remote paths, synced paths,
  conflict paths, usernames, hosts, SSIDs and encrypted Keystore blobs (never
  decrypted), with cached/prepared matchers built off-main. PATHS/STRICT add
  a bounded generic heuristic for absolute/relative/Windows/UNC paths,
  spaced/delimited path spans, URL/file-URI tails, `@`/`=` path tokens,
  `content://`/`file://` URIs, common-extension filenames and Unicode.
  Limits: anchored path/URL tails up to 4 continuation tokens/2048 URL chars,
  generic path 512 chars, standalone filename max 2 continuations/3 words
  with case guards; input 256 KiB/output 64 KiB; pseudonyms are 12-hex
  unkeyed SHA-256 (offline-dictionary risk); conservative over-redaction of
  path-like prose; PATHS may hide rule/profile names/segments and
  extensionless arbitrary names only when known from state; notifications
  are already counts-only/no log text (no content-hiding option yet) and
  sync metrics are not implemented.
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
- **Server capability probe and health screen (v0.7 Phase 1, partial)**: uses
  OPTIONS + root PROPFIND to report DAV classes, methods, Depth-0/1 support,
  ETag presence/strength, `sync-collection`/LOCK/COPY/MOVE/MKCOL flags, quota,
  server header, notes/errors, and actionable recommendations (e.g. enable
  weak/missing ETag compatibility). The report is tied to the server config
  fingerprint and persisted per profile only on a committed save; shown in the
  server settings/health UI. Limits: no deep csync/checksum/partial-PUT probe;
  capability copy/share absent; `sync-collection` is advertised-only.
- **Protocol/status hardening (v0.7 Phase 1)**: strict 207 Multi-Status parsing
  for MOVE/DELETE/PUT/putReplace/deleteRemoteConditional with per-resource
  failure detail capped at 10 failures/4096 chars; HTTP-date `Retry-After`
  (strict GMT/UTC/ISO-Z) with automatic retry sleep capped at 2 s; strict
  status parsing; clear 413/423/424/507/417/429 messages; upload ambiguity
  treats 207/507/all 4xx except 408 as explicit failure; locale-independent
  percent encoding with exact-once path/Unicode/whitespace/traversal tests.
  Remaining: `If` header/lock tokens, COPY 207, `If-Unmodified-Since`, global
  429 backoff.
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
- **Capability-probe limits (v0.7 Phase 1)**: the probe does not deep-test
  csync, checksum properties or partial PUT; `sync-collection` support is only
  what the server advertises; capability report copy/share is not implemented;
  capability-aware behavior is limited to recommendations (no automatic
  fallbacks/presets). The Trust-server-certificate fetch temporarily disables
  trust and hostname checks only to display the fingerprint and sends no
  server credentials.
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
- **Security/privacy limits (v0.7 Phase 3c)**: app lock uses only the device
  screen credential (no in-app PIN, no androidx.biometric prompt library); no
  lockout policy/per-profile audit, no notification/widget gating, and the
  Intent/Keyguard/screen-off/SAF wiring is compile/inspection-only (no
  Compose/device instrumentation tests). Persisted invalid timeout/flags are
  normalized safely on decode; invalid programmatic/in-memory config fails
  closed with guidance and recovery via clearing app data/reinstalling/system
  settings. Log redaction applies to logs shown in the app and exported debug
  bundles, not notifications (notifications are counts-only/no log text; no
  content-hiding option yet). Redaction pseudonyms are 12-hex unkeyed SHA-256
  (stable correlation with offline-dictionary risk documented); anchored
  path/URL tails cover up to 4 continuation tokens/2048 URL chars, generic
  path span 512 chars, standalone filename max 2 continuations/3 words with
  case guards; input 256 KiB/output 64 KiB; conservative over-redaction of
  path-like prose and partial hiding of long standalone spaced names are
  deliberate trade-offs; PATHS does not guarantee rule/profile names stay
  visible (segments/descriptors may be hidden) and arbitrary extensionless
  folder/display names are only hidden when known from state; occupied
  over-bound conflict chunks in prepared redaction are privacy-covering but
  cost scales (UI context includes all state log conflicts, normally one
  pass); sync metrics/structured transfer events/notification content hiding
  are not implemented. Debug bundle export has no import/archive/retention
  UI (existing Store 200-log cap), pending export state is in-memory only
  (not process-death durable), and `SyncViewModel.consumeMessage` has no
  direct unit test (UI wiring/clear helper tested).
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
  `.wdsignore` (RULE-02) and rich notifications (AUTO-07) remain unimplemented.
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

**947 tests on current local main** (`d629a1c`; worktree
`/tmp/opencode/wt/v07-security-ui-fix2` XML
`app/build/test-results/testDebugUnitTest`): **942 passed + 5 opt-in
`LiveWebDavTest` skipped, 0 failures/errors across 49 suites** (non-live
equivalent; **main live-rclone verification passed** (`/tmp/opencode/v07-security-ui-live.log`, `EXIT:0`): **947 total = 946 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 49 suites**). +55 tests/+3 suites vs Phase 3
892/46 (+39 new-suite +16 changed-suite): new `AppLockUiTest` 16,
`SecurityUiTest` 13, `DebugBundleExportTest` 10; changed `LogRedactionTest`
48→58, `DiagnosticsBundleTest` 20→22, `SyncPresentationTest` 27→29,
`WebDavUrlAndCodecTest` 19→21. Intermediate counts: feature `f8af5d3` 924/49,
fixes `0836f9c` 934, fix2 `d260a6f` 943, fix3 `d629a1c` 947. `lintDebug` +
`lintRelease` clean (6 pre-existing hints); debug + androidTest APKs built.
Phase 3c commits `f8af5d3`, `0836f9c`, `d260a6f`, `d629a1c` are linear on
Phase 3 docs `e23e95e` on branch `feature/v1-webdav-sync` (4 ahead);
**`origin/main` is still `e23e95e`** (docs dirty pending commit/push/CI).
Version stays `0.6.0`/9; **v0.7.0 release pending owner**. Review: 3
specialist reviews of `f8af5d3` (no P0; P1s PATHS path leaks/generic path
misses + invalid persisted timeout lockout/unrecoverable recovery, plus P2s);
fixes in `0836f9c`/`d260a6f`/`d629a1c`; multiple focused delta re-reviews;
**final closure verification of `d629a1c` complete: no P0/P1** (P2 notes:
`SyncViewModel.consumeMessage` has no direct unit test though UI wiring/clear
helper tested; generic path heuristic bounded/conservative over-redaction
limits; prepared over-bound conflict chunks cost scales; no
Compose/instrumented tests); remaining P2 notes documented in `REVIEW.md`
§19. P2/test gaps: pure-helper UI tests only (no Compose/instrumented UI
tests; `androidTest` compile only); app-lock device-credential/Keyguard/
screen-off/SAF wiring not device-tested; no lockout/audit, no in-app PIN or
androidx.biometric library, no notification/widget gating; log redaction not
applied to notifications (already counts-only/no log text; no content hiding)
or sync metrics (not implemented); no debug bundle import/archive/retention
UI and pending export not process-death durable; unkeyed 12-hex pseudonyms
offline-dictionary risk; PATHS may hide rule/profile names/segments;
extensionless arbitrary names only hidden when known from state; `name:digits`
host:port ambiguity and conservative settings-key false positives remain
documented; historical Phase 3 preview approximate/Doze, no visual schedule
picker/drag-drop, same-day windows only, no exact alarms/watchdog, speed
nominal, VPN+SSID/thermal/USB/battery-optimization on-device untested.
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
Coverage includes pure-JVM logic, MockWebServer WebDAV client tests (65),
capability probe/capability UI helpers, TLS/CA/client-cert/proxy tests,
transport/status hardening, parser/codec/presentation helpers, schedule/
cron/condition evaluator+UI helpers, redaction/diagnostics bundle/app-lock
policy + security UI/export tests, advanced filter engine/UI/template/health
helpers (`FileFilterTest` 19, `FilterFormUiTest` 18, `RuleTemplatesUiTest` 8,
`SyncPresentationTest` 29, `RulesAndWorkerTest` 24,
`RuleConditionsTest` 7, `RuleOverlapTest` 7, `CronExpressionTest` 8,
`ScheduleEvaluatorTest` 26, `ExpandedConditionsTest` 9, `LogRedactionTest`
58, `DiagnosticsBundleTest` 22, `AppLockPolicyTest` 15, `AppLockUiTest` 16,
`SecurityUiTest` 13, `DebugBundleExportTest` 10,
`ScheduleFormUiTest` 20, `ConditionFormUiTest` 5, `DiagnosticsUiTest` 6),
Keystore blob framing, trash/retention (38), Range resume (40), download caps
(4), encrypted folders/padding (29), final review fixes (43), planner (30),
hash hardening (25), content hash (3), verify contents (30), cross-run resume
(30), replace fallback (9), weak ETag compatibility (17), URL/codec (21),
paths (9), and end-to-end `SyncEngine` tests (69) against in-memory
SAF/WebDAV fakes. Lint debug + release (`abortOnError`,
`warningsAsErrors`), R8 release builds and `:app:assembleDebugAndroidTest`
compile run in CI. The 3 instrumented `androidTest` classes are compiled only
(no device/KVM on host/CI); see TESTING.md for the on-device follow-up list
and signed-release verification.

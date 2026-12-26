# Changelog

All notable changes to WebDAV Sync are documented here.
The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and versions use [Semantic Versioning](https://semver.org/).

## [Unreleased]

### Added
- ETag baselines (`DAV:getetag`) and conditional WebDAV replace (`PUT If-Match`,
  412 stops without overwriting) and conditional delete propagation
  (`DELETE If-Match`).
- Conditional downloads for replacement (`GET If-Match`): replacing an unchanged local copy
  or restoring a conflict's server copy is backed up and promoted safely; 412 keeps
  the existing local file untouched.
- Opt-in Keep-both conflict copies: on a two-sided conflict the phone version
  is saved as a synced `<name>.conflict-phone-<UTC timestamp>.<ext>` copy and
  the server version is restored at the original name. 225 tests.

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

[0.4.0]: https://github.com/npnpatidar/webdav-sync/releases/tag/v0.4.0
[0.3.1]: https://github.com/npnpatidar/webdav-sync/releases/tag/v0.3.1
[0.3.0]: https://github.com/npnpatidar/webdav-sync/releases/tag/v0.3.0
[0.2.0]: https://github.com/npnpatidar/webdav-sync/releases/tag/v0.2.0
[0.1.1]: https://github.com/npnpatidar/webdav-sync/releases/tag/v0.1.1
[0.1.0]: https://github.com/npnpatidar/webdav-sync/releases/tag/v0.1.0

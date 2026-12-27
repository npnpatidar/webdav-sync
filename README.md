# WebDAV Sync for Android

Selectively sync folders on a phone ↔ a private/self-hosted WebDAV server
(built for Nextcloud). Each folder rule has its own direction, file-type
filter, remote directory, expiry and encryption settings — the same local
folder can feed several rules, e.g. `*.jpg → /photos` and `*.pdf → /docs`.

**Current version:** 0.5.0 (versionCode 7) — v0.5.0 released. Post-v0.5.0
follow-up is merged locally at `b82a138` on top of `4649bfe` (docs pending
commit; v0.5.1 release pending owner decision, not in v0.5.0): with
**Propagate edits** on, a remote ETag mismatch is treated as a remote-side
edit and remote-only edits auto-download in two-way/download-only rules when
local is provably unchanged; failed/conflicted paths keep their prior
baseline and replace downloads guard against mid-sync local edits (aborting
safely on changed/unknown metadata). See [CHANGELOG.md](CHANGELOG.md)
`[Unreleased]`.

## Features

- **Multiple WebDAV accounts** — add as many server profiles as you need
  (home NAS, office Nextcloud, …). Every folder rule chooses its own
  account, and one sync run covers enabled rules across *all* accounts.
- **Per-folder conditions**: each folder can use the app-wide schedule,
  network, battery and notification settings or override them (schedule
  every 1/4/6/12/24 h or manual only, Wi-Fi/unmetered vs any network,
  allowed Wi-Fi names, roaming, charging-only, minimum battery %, and
  notification preferences for success/changes/errors). Manual Sync now
  bypasses them. Folder cards clearly label **Local Folder**, **Remote
  Folder** and **Sync Conditions**.
- **Guided add wizard**: pick the folder, direction and conditions step by
  step with review and file-type presets.
- **Per-folder direction**: upload only, download only, or two-way
  (uploads missing local files, downloads missing remote files; by default
  files on both sides are never overwritten).
- **Remote folder picker**: browse the selected WebDAV account's folders in
  a dialog (breadcrumbs, search, retry/parent recovery), create a new
  folder inline (MKCOL), or type the path manually. The same picker pattern
  is used for choosing where a rule syncs on the server.
- **Authentication**: Basic or Digest (RFC 7616/2617), plus optional SHA-256
  certificate pinning for self-signed servers (trust-on-first-use with a
  fingerprint confirmation). Transient WebDAV request failures are retried
  and ambiguous upload responses are verified with HEAD; `MOVE` is never
  retried.
- **File-type filter** per rule (include/exclude extensions), plus
  recursive on/off. Overlapping rules on one folder are rejected at save
  time unless their filters are disjoint; duplicate accounts for the same
  server URL + username are treated as one account for overlap checks.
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
  overwrite. Before replacing an existing local file (auto replace-download
  or keep-both canonical restore), the engine requires known local snapshot
  metadata (size ≥ 0, mtime > 0) and re-checks the local target against the
  planned snapshot (size and mtime). Unknown/unconfirmable metadata aborts
  before backup ("cannot confirm local file unchanged during download, kept
  existing"); a disappeared/changed target also aborts with an error —
  keeping the existing file, creating no backup/trash, cleaning temp, and
  leaving the baseline unchanged. Weak/missing ETags use a fresh GET without
  `If-Match`/`If-Range`; both sides changed, unknown/0 local size or mtime,
  or upload-only remote-only edits stay conflicts; download-only local-only
  edits stay conflicts (upload-only local-only edits replace the upload).
  Uploaded/replaced files capture a
  best-effort post-upload ETag/mtime baseline (Depth-0 PROPFIND `stat`); if
  the server does not provide `stat` metadata the baseline stays unknown
  until the next listing merge. Weak/non-strong ETags are never sent as
  `If-Match`; without a usable ETag, replace-upload falls back to moving the
  old remote copy to trash then create-only PUT, and replace-download does
  a fresh GET. One-way deletion propagation respects rule direction:
  upload-only moves a deleted local file's remote copy to trash (a deleted
  remote file is re-uploaded from local), download-only moves a deleted
  remote file's local copy to trash (a deleted local file never mutates the
  server and does not MKCOL `.wds-trash`), two-way propagates both ways;
  deletion propagation still refuses to delete remote copies when the
  remote ETag changed. Opt-in **Keep both sides on conflicts** (two-way
  rules only) saves the phone version as a synced conflict copy and
  restores the server version at the original name. Conflicts are listed in
  Logs with explicit Keep local / Keep remote resolution (moves the
  discarded side to trash after confirmation); for encrypted rules the
  review dialog labels server sizes as encrypted on-wire sizes. There is no
  automatic newer-wins policy.
- **Trash & retention before destructive deletes**: files removed by
  conflict resolution, deletion propagation, a replace without a usable
  ETag, replacing an existing download, or a remote edit propagated to the
  phone are moved to a hidden trash first — remote `<ruleRoot>/.wds-trash/`
  (WebDAV `MOVE` with `Overwrite: F` and optional `If-Match`) and local
  `.wds-trash-<UTC>-<name>` siblings. If a trash move fails, nothing is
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
  reserved `.wds-*` names (including exact local `.wds-trash`) are never
  synced, even with hidden files enabled.
- **Resumable downloads within a run**: interrupted downloads retry with
  `Range`/`If-Range`/`If-Match` using a strong ETag only (weak or missing
  ETags restart from zero), validate `206` `Content-Range` and require the
  response ETag to match sent validators, restart safely on a `200`/`416`
  or provider append failure, and bound attempts (4) and size per attempt.
  A conditional `200` must prove `If-Match` with a matching ETag. Encrypted
  downloads resume ciphertext into a temp and decrypt into a second verified
  temp; all temps are cleaned on failure, cancellation or provider rename,
  and providers reporting temp size `-1` still work via bounded counted
  bytes. Resume is within one run only — there is no cross-run partial file.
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
- **Authentication**: Basic or Digest (RFC 7616/2617), plus optional SHA-256
  certificate pinning for self-signed servers (trust-on-first-use with a
  fingerprint confirmation). Transient WebDAV request failures are retried
  and ambiguous upload responses are verified with HEAD; `MOVE` is never
  retried.
- **Activity log** with search, counted outcome filters (All / Issues /
  Failed / Conflicts / Success), outcome-aware icons, expandable cards,
  and per-folder attribution (each entry records its rule and outcome).
- **Per-folder health** — every folder card shows a badge (Not synced yet
  / Syncing / Last run clean / Needs review / Disabled) and its last-run
  time. Home has a status headline, a "Needs attention" summary and a
  setup checklist.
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
  Replace downloads (including keep-both canonical restores) require known
  local size ≥ 0 and mtime > 0 and abort safely if metadata is
  unknown/unconfirmable or the local target changed/disappeared against the
  planned snapshot (size/mtime). Weak/malformed ETags are never sent as
  `If-Match`
  (replace-upload falls back to trash+create, replace-download does a fresh
  GET without `If-Match`/`If-Range`, MOVE omits `If-Match`); with a fresh GET,
  mid-download remote changes rely on response ETag/size validation and local
  snapshot protection rather than `If-Match`. Uploads capture a best-effort
  post-upload baseline via Depth-0 PROPFIND `stat`; if `stat` is unavailable
  the baseline stays unknown until the next listing merge, so a same-size
  edit can go undetected until then. Coarse/same-size/same-mtime local edits
  with equal known size+mtime can also still look unchanged; the old local
  copy is preserved in local `.wds-trash-*` when replaced. A narrow
  backup→promote TOCTOU window remains after the pre-backup snapshot check.
  Older records or servers without ETag/last-modified have no baseline.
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
- Coarse/same-size/same-mtime edits may go undetected when no ETag baseline is
  known (or when a local edit keeps the same known size+mtime); the old local
  copy is preserved in `.wds-trash-*` when replaced. Renames are treated as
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
  sizes; ranged 206 totals also enforce the cap). Range resume is within a
  single run only (up to 4 attempts; no cross-run partial files), uses
  strong ETags only, validates 206/conditional-200 response ETags strictly,
  and restarts from zero when the server returns 200/ignores Range or the
  provider cannot append. Replacing an existing local file (edit
  propagation/conflict restore) requires SAF provider rename support: the
  old file is moved to local trash and the temp file renamed into place; a
  copy-promote fallback is intentionally not implemented and unsupported
  providers get a clear error leaving the previous file intact.
- Uploads are plain `PUT`s (no Nextcloud chunked-upload API, no resumable
  uploads / generic WebDAV chunking); a failed large upload restarts from
  zero on the next run. Ambiguous PUT responses get one safe HEAD-based
  recovery attempt.
- Trash retention sweeps are best-effort and bounded per run (remote sweep
  capped per run, local sweep caps visits/entries/depth); failures never
  fail sync but may leave old trash entries for a later run. Retention is
  shared per trash location using the maximum days of enabled sibling rules
  (any 0 = keep forever disables sweeping there), and only engine-stamped
  entries are swept (no mtime fallback; arbitrary files in `.wds-trash*` are
  left untouched). Delete-after-sync expiry still deletes the local copy
  directly (after its safety checks); it is intentionally not trashed.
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

**436 tests** (`./gradlew :app:testDebugUnitTest`): 431 non-live tests plus
5 opt-in `LiveWebDavTest` tests. On the merged local post-v0.5.0 follow-up
(`b82a138` on `4649bfe`) without live env: **431 passed, 5 skipped, 0
failures** (17 new tests vs v0.5.0: `FinalReviewFixesTest` 28→42 and
`PlannerTest` 20→23; changed-ETag tests in `TrashTest` 38 and
`EncryptedFoldersAndPaddingTest` 29 updated; author reports `lintDebug` +
`lintRelease` clean; counts from merged-tree worktree `TEST-*.xml`). The
released v0.5.0 local
verification at `a9e9a61` with live rclone was **419 tests = 418 passed, 1
skipped, 0 failures** (414 non-live + 5 live; the `If-None-Match`
precondition test skips on rclone because rclone ignores it; Nextcloud
enforces it). Coverage includes pure-JVM logic, MockWebServer WebDAV client
tests (62), crypto WDS2/WDS3/WDS4 and encrypted-name tests,
parser/codec/presentation helpers, Keystore blob framing, trash/retention
(38), Range resume (40), download caps (4), encrypted folders/padding (29),
final review fixes (42), planner (23), and end-to-end `SyncEngine` tests (56)
against in-memory SAF/WebDAV fakes. Lint debug + release (`abortOnError`,
`warningsAsErrors`), R8 release builds and `:app:assembleDebugAndroidTest`
compile run in CI. The 3 instrumented `androidTest` classes are compiled only
(no device/KVM on host/CI); see TESTING.md for the on-device follow-up list
and signed-release verification.

# WebDAV Sync for Android

Selectively sync folders on a phone ↔ a private/self-hosted WebDAV server
(built for Nextcloud). Each folder rule has its own direction, file-type
filter, remote directory, expiry and encryption settings — the same local
folder can feed several rules, e.g. `*.jpg → /photos` and `*.pdf → /docs`.

**Current version:** 0.4.0 (versionCode 6) — see [CHANGELOG.md](CHANGELOG.md).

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
  (uploads missing local files, downloads missing remote files; files on
  both sides are never overwritten).
- **Remote folder picker**: browse the selected WebDAV account's folders in
  a dialog (breadcrumbs, search, retry/parent recovery), create a new
  folder inline (MKCOL), or type the path manually. The same picker pattern
  is used for choosing where a rule syncs on the server.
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
  (64 KiB chunks, WDS3 format: PBKDF2-SHA256 600k iterations, random base
  nonce, authenticated header), files uploaded as `<name>.enc`. Legacy
  WDS2 files remain decryptable. Same passphrase needed on every device.
  Server passwords and passphrases are stored with an Android-Keystore
  AES-GCM key bound to their purpose (AAD context).
- **Safe by default**: a file present on both sides is never overwritten
  (size conflicts are logged as "Needs attention"), uploads use
  `If-None-Match: *` (honoured by Nextcloud), no deletion is ever
  propagated to the server, downloads write to a hidden temp file, verify
  size, and never clobber a target that appeared mid-transfer, and
  manual + scheduled runs never overlap. Corrupt stored data is backed up
  and recovered instead of crashing.
- **Server compatibility**: HTTPS or plain HTTP (LAN warning), Basic auth
  (UTF-8), redirects refused with diagnostics, gzip-safe HEAD,
  status-aware PROPFIND parsing with size/node limits, MKCOL tolerance
  for 403-on-existing and trailing-slash quirks, non-multistatus responses
  (e.g. a login page returned with 200) treated as errors rather than an
  empty folder.
- **Hidden files** can be included per rule; encrypted rules can optionally
  **hide file names** on the server with encrypted name tokens while legacy
  `<name>.enc` files remain readable.
- **Authentication**: Basic or Digest (RFC 7616/2617), plus optional SHA-256
  certificate pinning for self-signed servers (trust-on-first-use with a
  fingerprint confirmation). Transient WebDAV request failures are retried
  and ambiguous upload responses are verified with HEAD.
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

- **ETag-safe propagation**: edit/delete propagation uses `If-Match` ETags;
  a 412 means the server changed since listing and the operation stops
  instead of overwriting.
- By default sync is missing-files only. Opt-in **Propagate edits** applies
  one-sided edits when the other side is unchanged since the last sync
  (two-sided edits stay conflicts); opt-in **Propagate deletions & renames**
  deletes unchanged copies on the other side, while edits win over deletions. Conflicts are
  listed in Logs with local/remote sizes for manual review; there is no
  automatic overwrite action.
- Renames/deletions are not propagated: a vanished side may be re-created
  by the next sync and renames orphan the old remote copy.
- Basic auth over HTTPS (system-trusted certs). Digest-only and
  self-signed servers are not supported yet; plain HTTP works (LAN) with a
  warning.
- Local folders are chosen with the Android folder picker (SAF) — there is
  no typing `/sdcard/...` paths. Read-only picks can still be used for
  download-only rules; uploads need write access.
- Encrypted rules: file names/extensions remain visible on the server,
  plaintext lengths are inferable from the `.enc` size, and non-`.enc`
  remote files in an encrypted rule's directory are ignored (and reported
  in the log). There is no encrypted-filename support yet.
- Large encrypted uploads spool to the app cache directory before sending.
- Downloads are bounded against misbehaving servers: files larger than
  8 GiB are rejected, known remote sizes are capped at the listed size, and
  files whose size the server omits (`getcontentlength` missing) are capped
  at 512 MiB. Nextcloud reports sizes, so the 512 MiB cap only affects
  unusual servers.
- Uploads are plain `PUT`s (no Nextcloud chunked-upload API / Range resume);
  a failed large upload restarts from zero on the next run.
- Manual "Sync now" and periodic runs are best-effort background work:
  exempt the app from battery optimisation for reliable scheduled runs.
- Hidden files are skipped by default; enable "Include hidden files" per
  rule.
- No Nextcloud-specific protocols are implemented (no OAuth login flow, no
  chunked-upload API endpoints); Nextcloud guidance is shown only as help
  text. Large uploads use plain PUT with retries and lost-response recovery;
  partial uploads/downloads are not resumable across runs.
- Encrypted folder names remain visible; only base file names can be
  encrypted per rule (approximate plaintext length is still inferable).
- A file that is in conflict, or whose remote copy is missing/unconfirmed,
  is never expired/deleted; the log explains why. There is no per-conflict
  interactive resolution UI yet.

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
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
# APK: app/build/outputs/apk/debug/app-debug.apk
```

## Docs

- [REQUIREMENTS.md](REQUIREMENTS.md) — refined requirements
- [PLAN.md](PLAN.md) — architecture, review decisions, plan
- [TESTING.md](TESTING.md) — test matrix, live server suite, data-loss cases
- [BUILDING.md](BUILDING.md) — this machine's exact build path and signing
- [REVIEW.md](REVIEW.md) — consolidated 7-agent review + resolution status
- [CHANGELOG.md](CHANGELOG.md) — release history

## Testing status

**198 unit tests** (`./gradlew :app:testDebugUnitTest`): pure-JVM logic,
MockWebServer WebDAV client tests, crypto/parser/codec tests, Keystore
blob framing tests, presentation helpers, and end-to-end `SyncEngine` tests
against in-memory SAF/WebDAV fakes. Five `LiveWebDavTest` tests are opt-in
and run in CI against a throwaway rclone WebDAV server (one is skipped on
rclone because it ignores `If-None-Match` on PUT; Nextcloud enforces it).
Lint debug + release (`abortOnError`, `warningsAsErrors`) and R8 release
builds run in CI. On-device smoke tests
(SAF grant across reboot, WorkManager constraints, AndroidKeyStore) are
still pending — see TESTING.md.

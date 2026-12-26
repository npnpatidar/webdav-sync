# WebDAV Sync for Android

Selectively sync folders on a phone ↔ a private/self-hosted WebDAV server.
Each folder rule has its own direction, file-type filter, remote directory,
expiry and encryption settings — the same local folder can feed several
rules, e.g. `*.jpg → /photos` and `*.pdf → /docs`.

## Features

- **Multiple WebDAV accounts** — add as many server profiles as you need
  (home NAS, office Nextcloud, …). Every folder rule chooses its own
  account, and one sync run covers enabled rules across *all* accounts.
- **Per-folder direction**: upload only, download only, or two-way
  (uploads missing local files, downloads missing remote files).
- **File-type filter** per rule (include/exclude extensions), plus
  recursive on/off. Overlapping rules on one folder are rejected at save
  time unless their filters are disjoint.
- **Delete local after sync**: 0 = never, or N days counted from each
  file's successful, verified sync. Edited files are never deleted, and
  expired downloads are not pulled straight back (tombstones).
- **Background auto-sync** (WorkManager, foreground worker): manual only,
  every 1 / 4 / 6 / 12 / 24 hours. Global gates: unmetered-network-only or
  any network, charging-only, minimum battery %. **Sync now** (insta-sync)
  always runs immediately.
- **Optional client-side encryption** per rule: chunked AES-256-GCM
  (64 KiB chunks), files uploaded as `<name>.enc`. Same passphrase needed
  on every device. Server passwords are stored with an Android-Keystore
  AES-GCM key.
- **Safe by default**: a file present on both sides is never overwritten
  (size conflicts are logged), uploads use `If-None-Match: *` (honoured by
  compliant servers), no deletion is ever propagated to the server,
  delete-after-sync only deletes when the remote copy is confirmed intact
  and the local file is unedited, downloads are size/tag-verified before
  they appear under their real name, and manual + scheduled runs never
  overlap.
- **Server compatibility**: HTTPS or plain HTTP (LAN warning), Basic auth,
  redirects refused, gzip-safe HEAD, MKCOL tolerance for 403-on-existing
  and trailing-slash quirks, non-multistatus responses (e.g. a login page
  returned with 200) treated as errors rather than an empty folder.
- In-app sync log with All / Errors filter.
- **Modern adaptive UI** (Material 3, teal theme with light/dark and
  edge-to-edge): bottom navigation bar on phones, a navigation rail on
  mid-size screens, and a permanent **sidebar** on tablets/wide screens
  with account summary; dashboard cards, status chips, empty states,
  FABs, detail forms with sticky Save/Cancel bars, confirmation dialogs
  for destructive actions, test-before-save for servers.

## Nextcloud setup (important)

Nextcloud's WebDAV Base URL must include your username:

```
https://your-host/remote.php/dav/files/<nextcloud-username>
```

or the legacy alias `https://your-host/remote.php/webdav/`.
The **Remote directory** is then a folder *inside* your account, e.g.
`Photos` or `Remote_xyz` (the app creates it with MKCOL; you can also
create it in Nextcloud Files first). If the Base URL is missing
`files/<username>`, Nextcloud answers `MKCOL /files/xyz/` with **403**
(it reads `xyz` as a username) — "Test connection" now explains this
inline. Accounts with 2FA need a Nextcloud **app password**, not the
login password.

## v1 limitations (by design)

- Missing-files sync, not edit propagation: a file on both sides is left
  alone even if edited (same-size edits are undetectable — documented).
- Renames/deletions are not propagated: a vanished side may be re-created
  by the next sync and renames orphan the old remote copy.
- Basic auth over HTTPS (system-trusted certs). Digest-only and
  self-signed servers are not supported yet; plain HTTP works (LAN) with a
  warning.
- Local folders are chosen with the Android folder picker (SAF) — there is
  no typing `/sdcard/...` paths.
- Encrypted rules: file names/extensions remain visible on the server.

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
- [BUILDING.md](BUILDING.md) — this machine's exact build path

## Testing status

95 automated tests pass (pure-JVM logic, MockWebServer WebDAV client
integration, and a live rclone WebDAV server suite) plus lint. The live
suite caught and fixed a real gzip-HEAD size bug. On-device smoke tests
(SAF grant across reboot, WorkManager constraints, Keystore) are still
pending — see TESTING.md.

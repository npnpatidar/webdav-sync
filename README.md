# WebDAV Sync for Android

Selectively sync folders on a phone ↔ a private/self-hosted WebDAV server
(built for Nextcloud). Each folder rule has its own direction, file-type
filter, remote directory, expiry and encryption settings — the same local
folder can feed several rules, e.g. `*.jpg → /photos` and `*.pdf → /docs`.

**Current version:** **0.6.0 (versionCode 9)** — **v0.6.0 release prepared
2026-12-29** (tag/release pending supervisor). `v0.5.1` was released 2026-12-28
at `727cb39` (tag `v0.5.1`; PR #1 setup-gradle SHA bump merged as `f3502ad`
with CI green; PR #3 Gradle wrapper + 10 deps deferred). `feat/verify-contents`
was **merged locally as `8b8c050`**, documented at `481b425`. On top of
`481b425`, two batches are merged locally on main:

- **Batch A — `454036b`** (merged from local branch `feat/resume-fallback`):
  replace-existing copy-promote fallback (with hash-verified local-trash copy
  fallback) and cross-run download resume (strong ETag + known size only,
  `.wds-part-<key>` + `.wds-resume-<key>` pair, strict v1 sidecar, 7-day
  expiry).
- **Batch B + consolidated fixes — `c0eba36`** (merged from local branch
  `feat/weak-compat` on `454036b`): opt-in `allowWeakServerEtags`
  weak/missing ETag compatibility mode (default `false` fail-closed, not a
  `RuleIdentity` field), replace-download expected-ETag behavior, listing/
  resolution diagnostics, and review fixes.

**Main/origin HEAD is `15ae7f8`** (`454036b` + `c0eba36` + docs, pushed and CI
green `52446140010`). Release-prep docs are dirty pending supervisor commit
and tag/release. Version is `0.6.0`/9; **v0.6.0 release prepared** (tag pending
supervisor). Review status: Batch A 3 reviews + Batch B 3 reviews complete,
consolidated fixes applied, **delta verification complete: no P0/P1** (only
P2 test-coverage notes: no direct cancel inside `moveLocalToTrash` copy-drain
test, `resolveConflicts` success-log listing diagnostic note not directly
tested, pre-existing blank-ETag mtime-unknown size-only fallback; code correct
by inspection). **Merged-tree live-rclone verification passed at `c0eba36`**
(`:app:testDebugUnitTest :app:lintDebug :app:lintRelease :app:assembleDebug
:app:assembleDebugAndroidTest --rerun-tasks` + rclone env): **BUILD SUCCESSFUL
— 557 total = 556 passed + 1 skipped, 0 failures, 29 suites** (4/5
`LiveWebDavTest` pass, 1 rclone precondition skip); without live env **552
passed + 5 skipped**; lint debug + release clean (6 pre-existing hints).
Deltas: +89 vs released v0.5.1 (468); +57 vs `481b425` (500): new
`CrossRunResumeTest` 30, `ReplaceFallbackTest` 9, `WeakCompatTest` 17,
`WebDavUrlAndCodecTest` 11→12. The earlier merged change added opt-in
`verifyContents` (requires Propagate edits, extension-visible files),
`BASELINE` records (one-time hash; accepted snapshot semantics), fail-closed
download/PUT hash handling, and remote-trash basename privacy under any
encrypted rule (local trash stays plaintext on device). Contains the
post-v0.5.0 follow-ups `b82a138`, `1e4be0a`, `82b255e`, `af0315e`, `880aa32`.
With **Propagate edits** on, a remote ETag mismatch is treated as a
remote-side edit and remote-only edits auto-download in two-way/download-only
rules when local is provably unchanged; failed/conflicted paths keep their
prior baseline, replace downloads guard against mid-sync local edits (hash
confirmation or known size/mtime snapshot), local replace backup/promote works
even without provider rename (verified copy fallback), and hash-guarded
delete-local/expiry/keep-both paths avoid overwriting local edits. See
[CHANGELOG.md](CHANGELOG.md) `[0.6.0] - 2026-12-29` for the v0.6.0 changes,
and `[0.5.1] - 2026-12-28` for the prior released v0.5.1 history (v0.5.0
remains available as `[0.5.0]`).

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

**557 tests** (`./gradlew :app:testDebugUnitTest`): 552 non-live tests plus
5 opt-in `LiveWebDavTest` tests across 29 suites. Main/origin HEAD is
**`15ae7f8`** (`454036b` + `c0eba36` + docs, pushed and CI green
`52446140010`; `481b425` documented `feat/verify-contents` merged locally at
`8b8c050` on `f3502ad`/`727cb39`). Release-prep docs are dirty pending
supervisor commit and tag/release. Version is **`0.6.0`/9**; **v0.6.0 release
prepared** (tag pending supervisor); `v0.5.1` released 2026-12-28 at
`727cb39`; PR #1 merged as `f3502ad` CI green; PR #3 deferred.
**Merged-tree live-rclone verification passed at `c0eba36`**
(`:app:testDebugUnitTest :app:lintDebug :app:lintRelease :app:assembleDebug
:app:assembleDebugAndroidTest --rerun-tasks` + rclone env): **BUILD SUCCESSFUL
— 557 total = 556 passed + 1 skipped, 0 failures, 29 suites** (4/5 live pass,
1 rclone precondition skip); without live env: **557 total = 552 non-live
passed + 5 live skipped, 0 failures/errors**; `lintDebug` + `lintRelease`
clean (6 pre-existing hints).
**Delta verification complete: no P0/P1** (only P2 test-coverage notes: no
direct cancel inside `moveLocalToTrash` copy-drain test, `resolveConflicts`
success-log listing diagnostic note not directly tested, pre-existing
blank-ETag mtime-unknown size-only fallback; code correct by inspection). A 3
reviews + B 3 reviews done, consolidated fixes applied. Deltas: +89 vs
released v0.5.1 (468); +57 vs `481b425`/`8b8c050` (500): new
`CrossRunResumeTest` 30, `ReplaceFallbackTest` 9, `WeakCompatTest` 17,
`WebDavUrlAndCodecTest` 11→12. Historical merged-tree live-rclone verification
at `8b8c050` (`:app:testDebugUnitTest :app:lintDebug :app:lintRelease
:app:assembleDebug :app:assembleDebugAndroidTest --rerun-tasks` with
`WEBDAV_TEST_URL`/`USER`/`PASSWORD` against rclone): **BUILD SUCCESSFUL — 500
total = 499 passed + 1 skipped, 0 failures** (4/5 live pass, 1 rclone
precondition skip), 26 suites; lint debug + release clean; without live env
495 passed + 5 skipped. That was +32 vs released v0.5.1 (468): new
`VerifyContentsTest` 30, `ContentHashTest` 2→3, `WebDavUrlAndCodecTest`
10→11; +12 since the 488 review pass. Historical v0.5.1 live verification at
`af0315e` (before PR #1): merged-tree live-rclone (same Gradle task command
with `WEBDAV_TEST_URL`/`USER`/`PASSWORD` against rclone) **BUILD SUCCESSFUL:
468 total = 467 passed + 1 skipped, 0 failures** (463 non-live pass + 4/5 live
pass; 1 rclone precondition test skipped); `lintDebug` + `lintRelease` clean.
Historical main commit `82b255e` had **439 tests** (+3 `WebDavClientTest`
weak-ETag response tests vs `b82a138`). The released v0.5.0 local verification
at `a9e9a61` with live rclone was **419 tests = 418 passed, 1 skipped, 0
failures** (414 non-live + 5 live; the `If-None-Match` precondition test skips
on rclone because rclone ignores it; Nextcloud enforces it). Coverage includes
pure-JVM logic, MockWebServer WebDAV client tests (65), crypto WDS2/WDS3/WDS4
and encrypted-name tests, parser/codec/presentation helpers, Keystore blob
framing, trash/retention (38), Range resume (40), download caps (4), encrypted
folders/padding (29), final review fixes (43), planner (23), hash hardening
(25), content hash (3), verify contents (30), cross-run resume (30), replace
fallback (9), weak ETag compatibility (17), URL/codec (12), and end-to-end
`SyncEngine` tests (56) against in-memory SAF/WebDAV fakes. Lint debug +
release (`abortOnError`, `warningsAsErrors`), R8 release builds and
`:app:assembleDebugAndroidTest` compile run in CI. The 3 instrumented
`androidTest` classes are compiled only (no device/KVM on host/CI); see
TESTING.md for the on-device follow-up list and signed-release verification.

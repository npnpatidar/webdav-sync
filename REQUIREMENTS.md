# Requirements — WebDAV Sync (refined)

Source wish-list (Christmas wish 2027 screenshot): an Android app that
**selectively** syncs files to a private/self-hosted WebDAV server.

## R1. Server profiles (multiple accounts)
- **Multiple simultaneous WebDAV accounts**: unlimited server profiles;
  each has name, base URL, username, password. Folder rules pick their
  own profile; one sync run covers enabled rules across all accounts.
  Deleting a profile is blocked while rules still reference it.
- Passwords stored encrypted at rest (Android Keystore AES-GCM), never plain text.
- "Test connection" (WebDAV `PROPFIND`) before saving; saved secrets that
  can no longer be decrypted produce a clear "re-enter" message.
- Authentication: Basic (default) or Digest (RFC 7617/7616). Optional
  certificate pinning for self-signed servers (TOFU, SHA-256 leaf
  fingerprint confirmed by the user before pinning). No OAuth or
  provider-specific protocol.
- Base URL validated and normalised (http/https only, no userinfo/query/
  fragment). HTTPS strongly recommended; plain HTTP allowed with a visible
  warning (LAN use). Redirects are never followed automatically
  (diagnostics include the Location and an https hint).

## R2. Per-folder rules (the core of "selective")
Each rule binds: one server profile + one local folder (Storage Access
Framework picker, persisted permission) + one remote directory + settings:

| Setting | Values | Meaning |
|---|---|---|
| Direction | Upload only / Download only / Two-way (full) | Two-way uploads missing local files **and** downloads missing remote files |
| Extension filter | include list, exclude list (comma separated, case-insensitive, dots optional) | Empty include = all types. Excludes win over includes. The **same local folder may appear in several rules** with different filters/ranges mapping to **different remote directories** (e.g. `*.jpg` → `/photos`, `*.pdf` → `/docs`) |
| Recursive | on/off | Off = only files directly in the folder |
| Delete local after sync | 0 = never, N = days | Local file is deleted N days after its **successful, verified** sync, counted from the recorded sync time (upload *or* download). Only if the file's size and modified time are both known and unchanged since sync (edited files are kept; unknown mtime is never deleted); expiry is also hash-guarded using `effectiveBaselineHash = record.localHash ?: migratedLocalHashes[relativePath]` — legacy null-hash expired records edited same run after migration are kept (file+record, no tombstone/deletion, content-changed log); unchanged legacy still expires/deletes; edited/unreadable files and records are kept (skip logged, may repeat; legacy null with no migrated hash keeps metadata-only expiry). Deleted downloads become tombstones: they are not re-downloaded while the remote copy is unchanged. Remote copy is never deleted by this; expiry deletes the local file directly (not trashed) after all guards |
| Trash retention | days (default 30; 0 = keep forever) | Discarded/replaced copies from conflict resolution, deletion propagation and replacements are moved to remote `<ruleRoot>/.wds-trash/` (WebDAV `MOVE`, `Overwrite: F`, optional `If-Match`) or local `.wds-trash-<UTC>-<name>` siblings before deletion; failed move = no delete. Remote trash basenames are hidden for **any encrypted rule**: `<stamp>-<token>` when Hide file names is on (random-hex fallback if oversized), `<stamp>-<randomHex(8)>` (16 hex chars) for content-only or folder-name-only encryption; plaintext rules keep `<stamp>-<basename>`. Collision suffix/retention stamp parsing unchanged; local `.wds-trash-*` siblings remain plaintext on device (local-only). Entries older than N days are swept during sync (bounded, failure-tolerant; remote trash never swept by download-only rules; age by UTC stamp). Delete-after-sync expiry is not trashed |
| Encryption | on/off + passphrase | Optional per-rule client-side AES-256-GCM file encryption (see R8) |
| Pad encrypted sizes | on/off (needs encryption) | Writes opt-in WDS4 padded format: 4 KiB buckets, exact plaintext length encrypted/authenticated, unknown local size falls back to WDS3; max plaintext 8 GiB − 8 MiB; legacy WDS3/WDS2 accepted |
| Include hidden | on/off | Off (default) skips dot-prefixed files; on syncs them (engine temp/trash `.wds-*` names always skipped) |
| Hide file names | on/off (needs encryption) | Encrypts remote base names as `wds1-…` tokens (legacy 120k KDF); legacy `<name>.enc` files remain readable |
| Hide folder names | on/off (needs encryption) | Encrypts remote subfolder names below the plaintext rule root as domain-separated `wdsd1-…` tokens (600k PBKDF2); legacy plaintext folders remain readable/reused; >240-char tokens fail safely |
| Propagate edits | on/off (opt-in) | One-sided edits replace the unchanged other side via ETag-conditional `PUT`/`GET` (`If-Match`; transport 412 stops without overwrite). With edits on, a baseline ETag mismatch (both ETags present) counts as a remote-side change alongside size/mtime: in two-way/download-only rules a remote-only edit auto-downloads when local is provably unchanged (known size ≥ 0, both local mtimes > 0, same size+mtime; old local → trash; baseline updated); both-changed, upload-only remote-only, download-only local-only, and unknown/0 local metadata stay conflicts; upload-only local-only edits still upload. Failed/conflicted paths keep their prior ETag/mtime baseline; each record stores SHA-256 `localHash` (merged at `af0315e`, strict-metadata legacy migration). Replace downloads (including keep-both canonical restore) compare local hash against record/migrated hash (mismatch/unreadable → late conflict preserving both sides/no trash/baseline retained); hash match confirms content even with unknown provider metadata, otherwise known local size ≥ 0/mtime > 0 is required and missing metadata aborts before backup. Weak/no-ETag replace downloads pass listing ETag as expectedEtag and require compatible 200/206 response ETag (strong exact, weak RFC 9110 weak comparison; malformed/missing/mismatch fails closed); weak/no-ETag replace-upload fallback/delete-remote/KEEP_LOCAL MOVE re-probe Depth-0 stat and fail closed. Deletion propagation still blocks on changed ETag and uses localHash to skip changed locals. With **Verify file contents** also on, a local content-hash mismatch (both record/local hashes non-null) counts as localChanged for extension-visible local files (two-way/upload-only replace upload, download-only/both changed conflict; null/unreadable falls back to metadata). Freshly seen both-present matching files get a `BASELINE` record (one-time SHA-256 even when verifyContents is off, skips unreadable; `syncedAt = now` starts/resets delete-after-sync timer; accepted baseline semantics snapshot metadata + local hash without proving remote bytes equal local — same-size create-both/post-recovery differing bytes can be recorded synced and later local deletion with deletion propagation could trash the remote copy). Download temp hash failure aborts fail-closed before backup/promote; ambiguous PUT recovery requires captured uploaded-byte digest (missing digest fails closed; next run baselines) |
| Verify file contents | on/off (opt-in; requires Propagate edits) | Detection-only, **not** a `RuleIdentity` field (toggling does not clear records); legacy rules default false. When on with Propagate edits, engine hashes every extension-visible local file each sync (battery/IO cost; only visible files, hash read failure → null metadata fallback) and planner treats a hash mismatch (only when both record and current hashes are non-null) as a local-side edit: two-way/upload-only replace uploads, download-only/both changed conflict; legacy null-hash falls back to metadata. Does not affect expiry/delete/keep-both guards (always hash-guarded independently). UI switch "Verify file contents" disabled with helper "Requires Propagate edits", resets when propagation is off, saved as `verifyContents && propagateEdits`; chip/summary/inspector only when effective. Limitation: legacy migration still launders a pre-existing same-size+mtime edit on first run; verifyContents+propagateEdits does not fix that; requires Propagate edits |
| Propagate deletions & renames | on/off (opt-in) | When one side deletes a file, move the other side's unchanged copy to trash (ETag-conditional for remote; delete-local propagation keeps local, removes stale record and logs skip on localHash mismatch/unreadable, next sync uploads local to restore remote in two-way/upload-only or leaves untouched in download-only); edits win over deletions; renames appear as delete + new file |
| Keep both conflict copies | on/off (opt-in) | On a two-sided conflict save the phone version as a synced conflict copy and restore the server version at the original name (conditional where ETag exists; restore confirms content by matching hash even with unknown provider metadata, otherwise requires known metadata; localHash stored on copy and canonical records) |
| Per-folder conditions | on/off | When on, overrides app-wide conditions for this folder: schedule (manual/1/4/6/12/24 h), network mode, allowed Wi-Fi names, roaming, charging-only, minimum battery %, notification preferences (success/changes/error). Manual Sync now bypasses conditions |
| Enabled | on/off | Disabled rules are skipped by scheduled and manual sync |

Safety rules (multi-device, R4):
- Default sync never deletes remote files. Opt-in deletion propagation and
  explicit conflict resolution move the discarded side to trash first
  (remote `.wds-trash/`, local `.wds-trash-*`); a failed trash move aborts
  the operation safely. Remote trash basenames are hidden under any encrypted
  rule (token when Hide file names is on, random hex otherwise); local
  `.wds-trash-<UTC>-<name>` siblings remain plaintext on the device.
- If a file exists on both sides with different sizes, it is a **conflict**
  in every mode: skipped and logged, never silently overwritten. For
  encrypted rules the comparison uses the expected on-wire size (WDS2/WDS3
  and, when padded mode is on, WDS4). Same-size different-content edits may
  go undetected by default (documented); opt-in **Verify file contents** +
  **Propagate edits** detects local hash mismatches for extension-visible local
  files each sync (legacy migration laundering remains a limitation).
- Freshly seen both-present matching files that are not planned, conflicting
  or protected get a `direction = "BASELINE"` record with a one-time SHA-256
  even when Verify file contents is off (skips unreadable files; `syncedAt = now`
  starts/resets the delete-after-sync expiry timer for otherwise unrecorded
  matching files). Accepted baseline semantics: a baseline snapshots
  local/remote metadata plus the local hash without proving remote bytes equal
  local bytes — a same-size create-both or post-ambiguous-recovery pair with
  differing bytes can be recorded as synced (a later local deletion with
  deletion propagation could then move the remote copy to trash).
  Download temp hash read failure aborts fail-closed
  before backup/promote (temp cleaned, old local/baseline preserved, no
  record); ambiguous PUT recovery is accepted only with the captured
  uploaded-byte digest (missing digest fails closed; next run creates a
  BASELINE record; no post-PUT live re-read); spooled pre-PUT digest residual
  caveat documented.
- Default is missing-files sync. Opt-in edit propagation replaces the
  unchanged side using ETag conditionals (`PUT`/`GET If-Match`; transport 412
  stops without overwriting). With edits on, a baseline ETag mismatch (only
  when both baseline and listing ETags are non-empty) is treated as a
  remote-side change alongside size/mtime. In two-way and download-only
  rules a remote-only edit auto-downloads when local is provably unchanged
  (known local size ≥ 0, both local mtimes > 0, same size+mtime): conditional
  GET with strong ETag, strict response ETag validation, verified temp, old
  local moved to local trash, record baseline updated. Failed/conflicted paths
  (upload/download/replace failures, deletion failures, conflict paths,
  unresolved conflict-copy failures) keep their previous remote ETag/mtime
  baseline; only non-protected existing records refresh baselines, while
  fresh successful transfer records store new ones — failed auto-downloads
  retry, both-changed conflicts persist across runs, and failed downloads
  after local deletion retry instead of becoming remote deletion. Each
  non-tombstone record also stores a SHA-256 hex `localHash` of local plaintext
  at sync (uploads hash bytes actually uploaded during spool/encryption/
  streaming; downloads hash the verified plaintext temp; legacy migration only
  when recorded size+mtime strictly match and never overwrites non-null;
  migrated hash used same run; legacy null-hash keeps metadata fallback).
  Replace-download pre-check compares current local hash against
  record/migrated hash: mismatch/unreadable becomes a late conflict preserving
  both files, no overwrite/trash, baseline retained (keep-both applies if
  enabled; repeats without keep-both); legacy null-hash first replace allowed
  by metadata and passes runtime hash as expected snapshot. Before a replace
  download (`replaceDownloads` or keep-both canonical restore) backs up/
  promotes, it requires known local snapshot metadata (size ≥ 0, mtime > 0) or
  a matching confident local hash, and re-checks the local target against the
  planned snapshot; hash match confirms content even when provider metadata is
  unknown (keep-both canonical restore succeeds), hash mismatch/unreadable
  aborts; without hash unknown metadata aborts before backup ("cannot confirm
  local file unchanged during download, kept existing"); disappeared/changed
  targets abort with error; either keeps the existing local file, creates no
  backup/trash, cleans temp, and leaves the baseline unchanged. Delete-local
  propagation with baseline hash keeps local, removes stale record, logs skip
  on hash mismatch/unreadable (next sync two-way/upload-only uploads local to
  restore remote; download-only leaves local untouched without remote
  mutation). Delete-after-sync expiry is hash-guarded using
  `effectiveBaselineHash = record.localHash ?: migratedLocalHashes[relativePath]`:
  legacy null-hash expired records edited same run after start-of-run migration
  are kept (file+record, no tombstone/deletion, content-changed log); unchanged
  legacy still expires/deletes; edited/unreadable local and record kept (skip
  logged, may repeat on later runs); legacy null hash with no migrated hash
  keeps metadata-only expiry. Both sides
  changed, upload-only
  remote-only edits, download-only local-only edits, and unknown/0 local size
  or mtime (without hash confirmation) stay conflicts (keep-both copies still
  apply); upload-only
  local-only edits still replace the upload. Weak/malformed ETags are never
  sent as `If-Match`; replace downloads (including keep-both canonical restore)
  pass the listing ETag as `expectedEtag` and require compatible 200/206
  response ETag — strong exact comparison, weak RFC 9110 §8.8.3.2 weak
  comparison; missing/mismatch/malformed expected fails safely; plain new
  downloads pass null and do not require response ETag; malformed listing ETag
  on replace fails closed; servers listing weak ETag but omitting/altering it
  on GET fail replace downloads safely. Without a usable strong ETag,
  replace-upload fallback (trash old + create-only PUT), delete-remote MOVE,
  and `resolveConflicts` KEEP_LOCAL MOVE re-probe remote via Depth-0 PROPFIND
  and fail closed (no MOVE/PUT/trash) on null stat, malformed expected ETag,
  expected ETag missing/incompatible from stat, unknown/mismatched size, or
  known expected mtime missing/mismatched from stat; strong-ETag paths keep
  `If-Match`; residual non-atomic race remains and servers without working
  stat fail these paths safely. Uploads capture a best-effort post-upload
  ETag/mtime baseline via Depth-0 PROPFIND `stat` (if unavailable the baseline
  stays unknown until the next listing merge). With Verify file contents off,
  local-only same-size/same-mtime edits with remote unchanged are still
  invisible to the planner (destructive paths replace download, delete-local,
  expiry, keep-both restore are hash-guarded, but the local edit is not
  proactively uploaded until metadata/remote change/transfer); with Verify
  file contents + Propagate edits, extension-visible local files are hashed
  each sync and hash mismatches become local-side changes (extra battery/IO).
  Legacy migration can launder a pre-existing same-size+mtime edit and
  verifyContents does not fix that. Download-temp hash failure aborts
  fail-closed before backup/promote (no `localHash = null` degradation);
  ambiguous PUT recovery requires captured uploaded-byte digest, missing
  digest fails closed (`cannot confirm uploaded content hash after recovery`)
  and the next run creates a BASELINE record (no post-PUT live re-read);
  spooled pre-PUT digest residual caveat documented. BASELINE records hash
  unseen matching files once even when verifyContents is off and reset their
  expiry timer. Blank-ETag
  stat fallback is size-only when listing mtime is unknown; weak/no-ETag stat
  residual race; empty quoted ETags rejected strictly; weak server ETag
  response requirement; migration only on known unchanged size+mtime/legacy
  null fallback; expiry keep-skip may repeat until resolved; narrow
  backup→promote TOCTOU remains possible after the pre-backup local snapshot
  check.
  Deletion propagation
  is unchanged: a changed remote ETag still blocks remote deletion. Opt-in
  deletion propagation is
  direction-aware: upload-only local deletion moves remote to trash and a
  deleted remote is re-uploaded from local; download-only remote deletion
  moves local to trash and local deletion never mutates remote (no
  `.wds-trash` MKCOL); two-way moves the unchanged other side to trash; edits
  win. Keep-both conflict copies apply to two-way rules only. There is no
  automatic newer-wins conflict policy.
- Shared trash retention: enabled sibling rules sharing the same local tree
  or same profile account + normalized remote root use the maximum
  `trashRetentionDays`; any `0` (keep forever) disables sweeping there. Only
  engine-stamped trash entries are swept (no mtime fallback; arbitrary files
  in `.wds-trash*` untouched).
- Enabled rules must not overlap (same local folder or same
  account+remote directory with overlapping extension filters);
  overlapping saves are rejected. Same folder + disjoint types is allowed.
- Transfers are verified: uploads are checked with a HEAD size probe (a
  mismatch is logged and never recorded as synced; the remote object is
  NOT deleted because it may be another device's complete copy), downloads
  land in a temp file, are verified (including plaintext SHA-256; hash read
  failure aborts fail-closed before backup/promote), then moved into place.
  Downloads resume within a run using Range/If-Range/If-Match with strong
  ETags only, bounded attempts (4) and size caps, strict
  206/conditional-200 response ETag validation, restarting from zero on
  200/weak ETag; there is no cross-run resume. Providers reporting temp size
  `-1` work via bounded counted bytes. Ambiguous PUT recovery requires the
  captured uploaded-byte digest (missing digest fails closed; next run creates
  a BASELINE record; spooled pre-PUT digest residual caveat documented).
  Replace-existing downloads require provider rename support (old file to
  local trash, temp renamed in; copy-promote fallback intentionally not
  implemented). Manual and scheduled runs are single-flight (mutex) and
  always reload fresh state; conflict resolution fails fast if busy.
  Completed records/removals are persisted before cancellation rethrow and
  before trash sweeps.
- Delete-after-sync is allowed only when the run was clean for that file,
  the remote listing still shows the recorded size (remote confirmed
  intact), the local size+mtime are both known and unchanged, the recorded
  URI still resolves to the same file (never a directory), the rule is
  still enabled and unchanged mid-run, and no other enabled rule needs the
  same physical document. Editing a rule's folder/remote/filters/encryption
  flags clears that rule's records; deleting a rule removes them.
- All local writes use a unique hidden temp file (`.wds-part-<random>`),
  verify size before promoting, never replace a target that appeared
  mid-download, and abort if the SAF provider auto-renames a created
  directory. Stale temp files older than 1 h are swept; replacement
  backups use trash naming.
- Remote writes use `If-None-Match: *`; a 412 is an error and never
  overwrites another device's copy. `MKCOL` accepts 403/405 only after a
  PROPFIND confirms the collection exists (or is retried without slash) and
  preserves segment whitespace. WebDAV `MOVE` into trash is never retried
  and succeeds only on 201/204. `If-Match` rejects wildcard `*`,
  whitespace/control and malformed values client-side; conditional 206/200
  GET responses must carry a matching strong ETag.
- PROPFIND bodies are capped (8 MiB), parsed by a linear-time tokenizer
  with depth/node limits and no entity expansion; listing requires the
  folder's self entry and rejects unknown propstat statuses. It requests
  `getetag` for ETag baselines and conditionals; Depth-0 `stat` provides
  best-effort post-upload ETag/mtime baselines (null on failure/missing).
- MKCOL is only used for upload/two-way rules and tolerates servers that
  answer 403/405 for an existing collection (confirmed via PROPFIND) or
  reject the trailing slash.
- Missing-on-one-side files are what sync moves by default. Trash and
  reserved engine names (`.wds-*`) are never synced even with hidden files
  on.

## R3. Automatic expiry of synced local files
- Every successful upload/download records `(file, rule, time)`.
- A cleanup pass (after each sync run) deletes local files whose recorded
  time is older than the rule's "delete after N days".
- Files never successfully synced are never auto-deleted.

## R4. Multiple devices, one account
- Stateless w.r.t. the server: each run diffs local vs remote listings, so
  several phones can use the same account/remote folders.
- Conflict policy above prevents one device clobbering another's edits.

## R5. Scheduling
- Periodic background sync via WorkManager (long-running foreground
  worker, so large transfers are not cut at the ~10 min limit): **manual
  only (off), every 1 h, 4 h, 6 h, 12 h, 24 h**, 30 min linear retry backoff.
- **Insta-sync**: a "Sync now" button runs immediately, bypassing schedule
  and constraints (explicit user action), as a unique one-time foreground
  WorkManager job observed by `SyncViewModel` so it survives rotation,
  backgrounding and process death without duplicating runs.
- WorkManager minimum periodic interval is 15 min; system battery
  optimisation may delay runs — documented, app asks user to exempt it.

## R6. Network constraint (global setting)
- Wi-Fi / unmetered only, **or** any network including mobile data.
- Implemented as WorkManager `NetworkType.UNMETERED` vs `CONNECTED`.
  Manual insta-sync bypasses it.

## R7. Power constraints (global settings)
- "Only while charging" toggle → WorkManager `requiresCharging`.
- Minimum battery % (0 = off, else 1–100) → worker checks battery level at
  run time; if below threshold and not charging, the run is deferred
  (`Result.retry()`), not counted as failure.

## R8. Encryption ("ideally")
Refined into two layers:
1. **Always on:** TLS in transit (HTTPS), credentials & rule passphrases
   encrypted at rest with an Android-Keystore-wrapped AES-GCM key.
2. **Optional per rule:** client-side file encryption. Each file is
   chunked AES-256-GCM'd (64 KiB chunks) in WDS3 format (`WDS3` magic,
   PBKDF2-HMAC-SHA256 600,000 iterations, 16-byte salt, 8-byte random base
   nonce, authenticated header, unique nonce per chunk) and uploaded as
   `<name>.enc`; legacy WDS2 files remain decryptable. Opt-in padded WDS4
   uses deterministic 4 KiB buckets with the exact plaintext length inside
   the encrypted/authenticated payload (no cleartext length; max plaintext
   8 GiB − 8 MiB; unknown size falls back to WDS3). Opt-in hidden file names
   use `wds1-` tokens; opt-in hidden folder names use `wdsd1-` tokens with a
   separate domain-separated key (`webdav-sync-dirname-v1`, 600k PBKDF2)
   below the plaintext rule root; legacy plaintext folders remain
   readable/reused. Padding hides exact size only when it succeeds (unknown
   or oversized files upload unpadded WDS3 and log a note); disabling
   padding makes existing padded files conflicts; disabling file-name hiding
   exposes `wds1-*` literal names and resets sync records; folder tokens are
   validated only for visible planned uploads/replacements/two-way conflict
   copies, and >240-char tokens fail with an error (never plaintext
   fallback). The rule passphrase
   must pass a policy (>= 12 chars, >= 3 distinct chars) and be entered on
   every device that syncs that rule. Trade-off (documented in-app): without
   filename/folder-name hiding the server sees file/folder names and
   extensions; without size padding approximate plaintext lengths remain
   visible. Remote `.wds-trash/` basenames are hidden under any encrypted rule
   (token with Hide file names, random hex for content-only/folder-name-only
   encryption) so the shared trash root does not leak names; local
   `.wds-trash-*` siblings remain plaintext on device. WebDAV clients other
   than this app cannot read encrypted files.
   Non-`.enc` remote files in an encrypted rule's directory are ignored and
   reported in the log.

## R9. Observability
- Results of each run (uploaded/downloaded/skipped/error counts + messages)
  kept in an in-app log (last 200 entries), shown on the Logs screen with
  search, counted outcome filters (All / Issues / Failed / Conflicts /
  Success), expandable messages and per-folder attribution (`ruleId` +
  structured outcome: success / conflicts / error).
- Folder cards show per-rule health (Not synced yet / Syncing / Last run
  clean / Needs review / Disabled) and last-run time; a read-only folder
  inspector shows local ↔ remote mapping, direction, last runs and rules.
- Corrupt stored JSON is backed up (`<key>_corrupt_backup`) and reported
  instead of crashing; store updates are atomic (no lost records).

## Non-goals for v1
- Real-time/instant sync on file change (polling only; SAF folders have no
  reliable change events). "Insta-sync" = manual immediate run.
- Automatic newer-wins conflict policy (conflicts stay explicit; opt-in
  keep-both copies and trash-backed resolution only), versioning, shareable
  links, non-WebDAV backends.
- Direct `/sdcard` path typing: Android scoped storage requires the SAF
  folder picker.
- Nextcloud-specific protocols (OAuth, provider chunked-upload endpoints)
  and generic WebDAV resumable uploads/chunking; cross-run download resume.
- iOS/desktop clients.

## Status (v0.5.1 released 2026-12-28 at `727cb39`; `feat/verify-contents` merged locally as `8b8c050`; v0.5.2 pending owner)

Implemented: all R1–R9 above, including opt-in edit/deletion propagation,
verifyContents content verification (requires Propagate edits), trash/retention
(remote basename privacy under any encrypted rule), within-run Range-resume
downloads, WDS4 size padding, encrypted folder names, ETag conditionals with
post-upload baselines, BASELINE records for newly seen matching files,
fail-closed download/PUT hash handling, keep-both conflict copies, explicit
conflict resolution, and an instrumented `androidTest` suite that compiles in
CI. Final review round complete (all findings fixed, no P0 unfixed; see
`REVIEW.md` §9).

**Releases/PRs:** released v0.5.0 has 419 tests (414 non-live + 5 live).
**v0.5.1 released 2026-12-28 at `727cb39`** (tag `v0.5.1`, version `0.5.1`/8,
changelog `[0.5.1]`): 468 tests (463 non-live + 5 live); historical
merged-tree live-rclone verification at `af0315e`: BUILD SUCCESSFUL, 467
passed + 1 skipped, 0 failures (4/5 live pass with 1 rclone precondition
skip; without live env 463 passed + 5 skipped, 0 failures). Main HEAD is
`f3502ad` (PR #1 setup-gradle SHA bump merged, CI green); PR #3 (Gradle
wrapper + 10 deps) deferred. **`feat/verify-contents` merged locally as
`8b8c050`** on `f3502ad`/`727cb39`; main local HEAD is `8b8c050`, docs dirty
pending commit/push/CI (supervisor); version remains `0.5.1`/8; **v0.5.2
pending owner**. Has **500 tests = 499 passed + 1 skipped with live rclone**
(4/5 live pass, 1 rclone precondition skip) / **495 non-live passed + 5 live
skipped without live env**, 0 failures/errors across 26 suites (+32 vs v0.5.1
468: new `VerifyContentsTest` 30, `ContentHashTest` 2→3, `WebDavUrlAndCodecTest`
10→11; +12 since 488 review pass: `VerifyContentsTest` 19→30,
`WebDavUrlAndCodecTest` 10→11). `lintDebug` + `lintRelease` clean;
merged-tree live-rclone verification passed at `8b8c050`; delta verification
complete: **no P0/P1**; remaining P2 notes documented below/§12. Recent
features in v0.5.1 + `8b8c050`: ETag mismatch = remote-side edit,
auto-download remote-only edits in two-way/download-only when local unchanged,
baseline preservation on failed/conflicted paths, mid-sync replace guard/hash
confirmation, hash-confirmed keep-both restore, `localHash` content
baselines/migration, replace pre-check late conflicts, delete-local/expiry
hash guards (including migrated-hash same-run expiry guard), expectedEtag weak
comparison, fail-closed Depth-0 stat re-probe; `8b8c050` adds opt-in
`verifyContents` (requires propagateEdits, extension-visible files only, hash
cost, not identity; does not affect expiry/delete/keep-both guards; legacy
null/unreadable falls back to metadata; migration laundering not fixed),
BASELINE records (one-time hash even with verifyContents off, skips unreadable,
`syncedAt = now` starts/resets delete-after-sync timer; accepted snapshot
semantics: metadata + local hash without proving remote bytes equal local —
same-size create-both/post-recovery differing bytes can be recorded synced and
later local deletion with deletion propagation could trash remote copy),
fail-closed download temp hash and ambiguous PUT digest recovery (residual
spooled pre-PUT digest caveat), remote trash basename privacy under any
encrypted rule (local `.wds-trash-*` remains plaintext on device), pre-hash
cancellation, and legacy unreadable not reopened during migration.

Remaining optional/device/P2 work: automatic newer-wins policy, running
instrumented tests on a device/KVM emulator, on-device verification of
SAF/Keystore/WorkManager/TLS pinning, replace-existing-provider-rename
limitation, post-upload `stat` fallback, PR #3 deferred, and P2 limitations
(local-only same-size/same-mtime edits not proactively uploaded when
verifyContents is off, migration laundering (not fixed by verifyContents),
BASELINE one-time hash cost + timer start/reset + diff-bytes snapshot semantics,
verifyContents Propagate-edits dependency/visible-only/legacy fallback,
spooled pre-PUT digest caveat, local `.wds-trash-*` plaintext on device,
blank-ETag stat size-only fallback when listing mtime unknown, stat residual
race, empty quoted ETags rejected strictly, weak server ETag response
requirement, expiry skip repeat, backup→promote TOCTOU) (see `TESTING.md`,
`HANDOFF.md`).

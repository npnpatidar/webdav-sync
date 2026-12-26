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
| Delete local after sync | 0 = never, N = days | Local file is deleted N days after its **successful, verified** sync, counted from the recorded sync time (upload *or* download). Only if the file's size and modified time are both known and unchanged since sync (edited files are kept; unknown mtime is never deleted). Deleted downloads become tombstones: they are not re-downloaded while the remote copy is unchanged. Remote copy is never deleted by this |
| Encryption | on/off + passphrase | Optional per-rule client-side AES-256-GCM file encryption (see R8) |
| Include hidden | on/off | Off (default) skips dot-prefixed files; on syncs them (temp files always skipped) |
| Hide file names | on/off (needs encryption) | Encrypts remote base names (reversible AES-GCM key derived from passphrase); folder names stay visible; legacy `<name>.enc` files remain readable |
| Per-folder conditions | on/off | When on, overrides app-wide conditions for this folder: schedule (manual/1/4/6/12/24 h), network mode, allowed Wi-Fi names, roaming, charging-only, minimum battery %, notification preferences (success/changes/error). Manual Sync now bypasses conditions |
| Enabled | on/off | Disabled rules are skipped by scheduled and manual sync |

Safety rules (multi-device, R4):
- No deletion is ever propagated to the server.
- If a file exists on both sides with different sizes, it is a **conflict**
  in every mode: skipped and logged, never silently overwritten. For
  encrypted rules the comparison uses the expected on-wire size.
  Same-size different-content edits may go undetected (documented).
- v1 is missing-files sync, not edit propagation. Renames/deletions are
  not propagated: a missing side may be re-created next run, and a rename
  orphans the old remote copy.
- Enabled rules must not overlap (same local folder, or same
  account+remote directory, with overlapping extension filters);
  overlapping saves are rejected. Same folder + disjoint types is allowed.
- Transfers are verified: uploads are checked with a HEAD size probe (a
  mismatch is logged and never recorded as synced; the remote object is
  NOT deleted because it may be another device's complete copy), downloads
  land in a temp file, are verified, then moved into place. Manual and
  scheduled runs are single-flight (mutex) and always reload fresh state.
- Delete-after-sync is allowed only when the run was clean for that file,
  the remote listing still shows the recorded size (remote confirmed
  intact), the local size+mtime are both known and unchanged, the recorded
  URI still resolves to the same file (never a directory), the rule is
  still enabled and unchanged mid-run, and no other enabled rule needs the
  same physical document. Editing a rule's folder/remote/filters/encryption
  clears that rule's records; deleting a rule removes them.
- All local writes use a unique hidden temp file (`.wds-part-<random>`),
  verify size before promoting, never replace a target that appeared
  mid-download, and abort if the SAF provider auto-renames a created
  directory. Stale temp files older than 1 h are swept.
- Remote writes use `If-None-Match: *`; a 412 is an error and never
  overwrites another device's copy. `MKCOL` accepts 403/405 only after a
  PROPFIND confirms the collection exists (or is retried without slash).
- PROPFIND bodies are capped (8 MiB), parsed by a linear-time tokenizer
  with depth/node limits and no entity expansion; listing requires the
  folder's self entry and rejects unknown propstat statuses.
- MKCOL is only used for upload/two-way rules and tolerates servers that
  answer 403/405 for an existing collection (confirmed via PROPFIND) or
  reject the trailing slash.
- Missing-on-one-side files are what sync moves.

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
   `<name>.enc`; legacy WDS2 files remain decryptable. The rule passphrase
   must pass a policy (>= 12 chars, >= 3 distinct chars) and be entered on
   every device that syncs that rule. Trade-off (documented in-app): the
   server sees only ciphertext; file names, extensions and approximate
   plaintext lengths (from the `.enc` size) remain visible. WebDAV clients
   other than this app cannot read those files. Non-`.enc` remote files in
   an encrypted rule's directory are ignored and reported in the log.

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
- Deletion propagation, versioning, shareable links, non-WebDAV backends.
- Direct `/sdcard` path typing: Android scoped storage requires the SAF
  folder picker.
- iOS/desktop clients.

# Requirements — WebDAV Sync (refined)

Source wish-list (Christmas wish 2027 screenshot): an Android app that
**selectively** syncs files to a private/self-hosted WebDAV server.

## R1. Server profiles (multiple accounts)
- **Multiple simultaneous WebDAV accounts**: unlimited server profiles;
  each has name, base URL, username, password. Folder rules pick their
  own profile; one sync run covers enabled rules across all accounts.
  Deleting a profile is blocked while rules still reference it.
- Passwords stored encrypted at rest (Android Keystore AES-GCM), never plain text.
- "Test connection" (WebDAV `PROPFIND`) before saving.
- HTTPS strongly recommended; plain HTTP allowed with a visible warning (LAN use).

## R2. Per-folder rules (the core of "selective")
Each rule binds: one server profile + one local folder (Storage Access
Framework picker, persisted permission) + one remote directory + settings:

| Setting | Values | Meaning |
|---|---|---|
| Direction | Upload only / Download only / Two-way (full) | Two-way uploads missing local files **and** downloads missing remote files |
| Extension filter | include list, exclude list (comma separated, case-insensitive, dots optional) | Empty include = all types. Excludes win over includes. The **same local folder may appear in several rules** with different filters/ranges mapping to **different remote directories** (e.g. `*.jpg` → `/photos`, `*.pdf` → `/docs`) |
| Recursive | on/off | Off = only files directly in the folder |
| Delete local after sync | 0 = never, N = days | Local file is deleted N days after its **successful, verified** sync, counted from the recorded sync time (upload *or* download). Only if the file's size is unchanged since sync (edited files are kept). Deleted downloads become tombstones: they are not re-downloaded while the remote copy is unchanged. Remote copy is never deleted by this |
| Encryption | on/off + passphrase | Optional per-rule client-side AES-256-GCM file encryption (see R8) |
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
  intact), the local size+mtime are unchanged, and no other enabled rule
  needs the file. Editing a rule's folder/remote/filters/encryption clears
  that rule's records; deleting a rule removes them.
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
  and constraints (explicit user action).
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
   AES-256-GCM'd with a key derived from the rule passphrase
   (PBKDF2-HMAC-SHA256, random salt+IV per file) and uploaded as
   `<name>.enc`; downloads with the same passphrase are decrypted back.
   The same passphrase must be entered on every device that syncs that
   rule. Trade-off (documented in-app): the server sees only ciphertext,
   and WebDAV clients other than this app cannot read those files.

## R9. Observability
- Results of each run (uploaded/downloaded/skipped/error counts + messages)
  kept in an in-app log (last 200 entries), shown on the Logs screen.

## Non-goals for v1
- Real-time/instant sync on file change (polling only; SAF folders have no
  reliable change events). "Insta-sync" = manual immediate run.
- Deletion propagation, versioning, shareable links, non-WebDAV backends.
- Direct `/sdcard` path typing: Android scoped storage requires the SAF
  folder picker.
- iOS/desktop clients.

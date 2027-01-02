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
- **TLS/auth expansion (v0.7 Phase 1)**: custom CA certificate PEM import
  (added to system trust; pinned leaf still takes precedence; hostname
  verification always on), PKCS#12 client certificate stored encrypted in
  Android Keystore with metadata/removal confirmation UI and unreadable-secret
  guidance; pinned fingerprint validated as 64 hex chars; expired/future pinned
  certificates rejected; certificate parsing off the main thread/debounced;
  Trust-server-certificate fetch supports proxy/mTLS/transport (temporarily
  disables trust/hostname only to show the fingerprint; no server credentials
  sent). Limits: PKCS#12 Keystore entries are device-bound (re-import after
  restore/device change); TLS version hints not implemented; no automated
  certificate expiry warning/rotation in Phase 1 (Phase 8 adds pure
  `CertExpiryUi` UI expiry warnings for custom CA bundles and client certificate
  chains with injected clock, 30-day configurable threshold, statuses
  OK/EXPIRING_SOON(days)/EXPIRED/UNPARSEABLE/UNKNOWN, leaf selection for chains,
  earliest expiry for CA bundles, ceil-day/boundary/overflow guards and
  malformed/blank never throws; server settings TLS section and async server
  cards show informational non-blocking warnings; pinned SHA-256 fingerprint
  only is UNKNOWN/no warning; rotation remains manual import/replace/remove;
  limits: no push notification/automated rotation, no Compose instrumentation
  tests, P2s EXPIRING_SOON error-red styling/stale warning brief linger/direct
  huge-input cap ordering; `REVIEW.md` §29).
- **Proxy (v0.7 Phase 1)**: per-profile HTTP or SOCKS proxy host/port and
  optional username/password (proxy password encrypted in Keystore; clearing
  username clears password). Applies to all WebDAV calls, connection tests,
  capability probes and remote picker. HTTP Basic proxy auth is answered on 407
  through OkHttp's proxy authenticator (never origin `Authorization`). Limits:
  per-profile only (no global proxy/PAC); SOCKS credentials are stored but
  OkHttp does not support SOCKS authentication; HTTP Basic proxy auth only.
- **Transport controls (v0.7 Phase 1)**: per-profile connect/read/write
  timeouts 1..600 s (default 15/120/120), `maxRequestAttempts` total attempts
  1..10 (default 2; 1 = no retry; legacy `retryCount` JSON migrated), HTTP/2
  toggle (off forces HTTP/1.1), `Expect: 100-continue` on PUT with one 417
  retry without `Expect`, HTTPS-only validated before client/TLS/proxy/key
  construction, injected OkHttp timeout preservation and forced no-redirect.
  Limits: no keep-alive tuning; a server that silently ignores `Expect` can
  make OkHttp wait up to the read timeout; automatic retry sleep capped at 2 s.
- **Protocol/status conditionals, COPY and global 429 backoff (v0.7 Phase 5,
  DAV-10 Partial/Done-with-limits; hooks exposed, engine integration future)**:
  `sync/DavConditional.kt` `If` header builder/validator supports RFC 4918
  tagged/untagged lists, case-insensitive `Not`, lock tokens as Coded-URL with
  any absolute URI scheme, entity tags per RFC etagc including brackets (empty
  entity tag `""` rejected intentionally strict), resource tags path-absolute
  or absolute-URI rejecting `#` fragments, whitespace between tagged lists,
  injection/overlength guards and Lock-Token formatting. `RetryAfter.kt`
  `HttpDates.formatGmt`/`requireFormatGmt` produce/require strict IMF-fixdate
  GMT with seconds truncated and out-of-range rejected. `WebDavClient` adds
  conditional overloads `putReplaceConditional`, `deleteRemoteConditional`
  4-arg, `moveRemoteConditional`, `copyRemote`/`copy` supporting
  `If`/`If-Match`/`If-Unmodified-Since` (`If-Match` precedence; all validated
  before network; `If-Unmodified-Since` omitted when `If-Match` present).
  COPY `Destination` is built from base + encoded path preserving base path
  and removing `..`/empty segments; `Overwrite` defaults to `F` (data-safe)
  with optional `T`; COPY is never auto-retried; 201/204 true, 412/409 false,
  207 strict multistatus all-2xx or failure with capped detail (10/4096) and
  mapped 423/424/507/others; `RemoteApi` default methods keep backward
  compatibility. Global `RetryAfterTracker` (`sync/RetryBackoff.kt`) is
  per-client with monotonic deadline (wall only for HTTP-date delta,
  rollback-safe), honors seconds/HTTP-date with cap default 60s
  (`WebDavClientConfig.globalBackoffMaxSeconds` default 60, 0 disables;
  `fromProfile` inherits default, no profile field yet), fallback 1s missing/
  malformed, extend-only, 50ms cancellation-aware slices checking OkHttp call
  cancel/thread interrupt/concurrent extension, applied outermost to global +
  retry + probe/control waits (prompt cancel); existing 2s per-request retry
  cap preserved. Limits: exposed APIs/hooks not auto-wired into `SyncEngine`/
  lock support DAV-07/rename/mirror; COPY not used by engine yet; cooldown
  per-client/process memory no persistence/public reset API; sync-collection
  advertised-only; tests adapted not weakened.
- **Capability probe / server health (v0.7 Phase 1 + Phase 5, partial)**:
  OPTIONS + root PROPFIND report DAV classes, methods (incl. COPY/MOVE/LOCK/
  UNLOCK), Depth-0/1 support, ETag presence/strength,
  `sync-collection`/LOCK/COPY/MOVE/MKCOL flags, `supportedlock`, quota, server
  header, notes/errors and actionable recommendations (e.g. enable weak/missing
  ETag compatibility). Phase 5 adds `ServerCapabilities` fields
  `unlockSupported`, `partialPutSupported` (null=unknown, no unsafe trial),
  `digestChecksumSupported` (null=unknown, no unsafe trial), computed
  `copyMoveSupported` (defaults/legacy JSON compat); supportedlock parsing
  only 200 propstat/write scopes, malformed/negative quota→null; Depth-0/1
  fallback preserved; headers only successful/405; recommendations extended.
  Pure share/copy helpers (`buildShareText`/`capabilityReportClipboardText`/
  `capabilityReportShareText`/summary) produce strict allowlisted structured
  output: raw Server/MS-Author-Via reduced to presence flags, notes/errors
  counts, non-standard methods/reports dropped, STRICT redaction, Unicode
  bidi/format stripping (BMP; supplementary Cf tag controls limitation),
  surrogate-safe truncation/caps, aliases same pipeline, no credentials/URLs/
  usernames. Report is tied to config fingerprint and persisted per profile
  only on committed save; shown in server settings/health UI. Phase 8 at
  `b6c80b1` wires **Copy** and **Share** buttons in `CapabilityReportDialog`
  using the sanitized `capabilityReportClipboardText`/
  `capabilityReportShareText` builders (allowlisted structured data, no URLs/
  credentials/server free text, Unicode/surrogate/caps), hidden when no report
  exists; clipboard/`ACTION_SEND` chooser uses `runCatching` and
  `FLAG_ACTIVITY_NEW_TASK` only when no Activity; share-failure falls back to
  clipboard with inline accessible `liveRegion` feedback/error color; FlowRow
  labels/descriptions and pure `ServerSettingsUi` action/feedback helpers.
  Limits: partial PUT/digest unknown (no unsafe trial); `sync-collection`
  advertised-only in the capability probe (DAV-02 S1–S6 parser/state/store/
  REPORT transport/engine opt-in flow/experimental UI/help/capability wording
  delivered default off; capability advertised-not-verified, probe does not
  issue REPORT/no automatic REPORT probe, no capability verification); no
  Compose instrumentation tests;
  share-failure clipboard fallback marked error color P2; recommendations only
  (no automatic fallback/presets).
- Base URL validated and normalised (http/https only, no userinfo/query/
  fragment). HTTPS strongly recommended; plain HTTP allowed with a visible
  warning (LAN use). Redirects are never followed automatically
  (diagnostics include the Location and an https hint).

## R2. Per-folder rules (the core of "selective")
Each rule binds: one server profile + one local folder (Storage Access
Framework picker, persisted permission) + one remote directory + settings:

| Setting | Values | Meaning |
|---|---|---|
| Local source (v0.7 Phase 7, AUTO-09) | SAF folder (default) or MediaStore camera roll: photos / videos / photos & videos | Optional `FolderRule.mediaStoreSource?` (`MediaStoreSource` `IMAGES`/`VIDEOS`/`IMAGES_AND_VIDEOS`) with sentinel `localTreeUri` `mediastore://images`/`mediastore://videos`/`mediastore://images-videos`; **Camera backup (photos & videos)** template creates upload-only photos+videos rule with temp exclusions and hash dedupe on, clears delete-after-sync/edit/deletion/verify/conflict-copy propagation; SAF templates clear source. Read-only permissions `READ_MEDIA_IMAGES`/`READ_MEDIA_VIDEO`/`READ_MEDIA_VISUAL_USER_SELECTED` + `READ_EXTERNAL_STORAGE` maxSdk 32 (no write/manage storage); Android 14 partial selection unsupported for sync fails closed with clear guidance; rules savable without permission, sync fails clearly. MediaStore writes/downloads/renames/deletes: exact MIME from target extension (PNG/MP4, unknown rejected no JPEG coercion), correct Images/Videos collection, `IS_PENDING` set/clear/cleanup, allowed top-level dirs DCIM/Pictures/Movies/Download, virtual root create fail-closed, `RecoverableSecurityException`/ownership failures distinct clear messages (consent flow not implemented), API<29 writes distinct Android 10+/upload-only/SAF guidance, no `WRITE_EXTERNAL_STORAGE`; expiry per-item guards and skipped while any other enabled rule exists (SAF↔MediaStore overlap not auto-detected). Hash dedupe (`mediaStoreDedupeByHash=true`) local-within-run only after filters before planning: keeps lexicographically smallest, unreadable unique null sentinel, reuses persisted `localHash` on unchanged records, skipped duplicates inert/protected; no cross-run/remote hash dedupe. Limits: no device/instrumented MediaStore tests, partial access unsupported, consent flow absent, API<29 writes unsupported, allowed top-level dirs limited, 50k per-collection cap (overflow clear error), cross-rule overlap undetected, skipped duplicates unrecorded rehash later if no record, legacy `DATA` deprecated |
| Direction | Upload only / Download only / Two-way (full) | Two-way uploads missing local files **and** downloads missing remote files |
| Extension filter | include list, exclude list (comma separated, case-insensitive, dots optional) | Empty include = all types. Excludes win over includes. The **same local folder may appear in several rules** with different filters/ranges mapping to **different remote directories** (e.g. `*.jpg` → `/photos`, `*.pdf` → `/docs`) |
| Advanced filters (v0.7 Phase 2, RULE-01/RULE-04) | include/exclude glob patterns, include/exclude regex, min/max file size bytes, modified after/before epoch millis (plus filter tester/preview in UI) | Eight `FolderRule` fields (`includePatterns`, `excludePatterns`, `includeRegex`, `excludeRegex`, `minFileSizeBytes`, `maxFileSizeBytes`, `modifiedAfterEpochMs`, `modifiedBeforeEpochMs`). Glob: `*`/`?` within one segment, `**` crosses `/` with DOTALL and star-run collapse, `**/` matches zero+ dirs, slashless pattern matches basename at any depth, leading `/` stripped, whitespace significant, case-sensitive; regex Java whole-path `matches()` DOTALL; length limit 256, 100 glob patterns per list; validation rejects blank/oversized/invalid regex/negative or inverted bounds. Deterministic per-match `MAX_MATCH_STEPS` char-access budget fails closed for include/exclude (not a hard timeout; no absolute ReDoS guarantee). Bounds inclusive; unknown size `<0`/mtime `<=0` fails active bound; filters apply to file paths only (not directories). AND across categories, OR includes, excludes win. Symmetric planner/engine enforcement across all plan categories: unencrypted both present sides must pass each side's own metadata; encrypted rules local plaintext governs when local exists (remote ciphertext size/server mtime ignored; local-failing hidden on both sides), remote-only skips metadata bounds until downloaded/local. Filtered paths never uploaded/downloaded/replaced/conflicted/deleted; filtered records fully inert (no hash migration/pre-hash, baseline refresh, expiry, delete propagation); conflict copies created/uploaded only if current path+local metadata pass else unresolved conflict with note; `resolveConflicts` validates current filter, fresh local metadata for KEEP_LOCAL and safety for KEEP_REMOTE, filtered paths left untouched with failure log; invalid filter pre-validated before network/record mutation; `RuleIdentity` includes all fields (glob lists normalized sorted/deduped order-insensitive; regex/whitespace verbatim; blank patterns preserved), changes clear records; `EngineRules.recordBelongsToRule` checks path filters; metadata-filtered records stay inert and re-visible conflict detected; overlap checks conservative for advanced filters. Limits: paths only (no directory pruning), tester models single-side local metadata, date fields validated `yyyy-MM-dd` text (no date picker), conservative overlap |
| Recursive | on/off | Off = only files directly in the folder |
| Delete local after sync | 0 = never, N = days | Local file is deleted N days after its **successful, verified** sync, counted from the recorded sync time (upload *or* download). Only if the file's size and modified time are both known and unchanged since sync (edited files are kept; unknown mtime is never deleted); expiry is also hash-guarded using `effectiveBaselineHash = record.localHash ?: migratedLocalHashes[relativePath]` — legacy null-hash expired records edited same run after migration are kept (file+record, no tombstone/deletion, content-changed log); unchanged legacy still expires/deletes; edited/unreadable files and records are kept (skip logged, may repeat; legacy null with no migrated hash keeps metadata-only expiry). Deleted downloads become tombstones: they are not re-downloaded while the remote copy is unchanged. Remote copy is never deleted by this; expiry deletes the local file directly (not trashed) after all guards |
| Trash retention | days (default 30; 0 = keep forever) | Discarded/replaced copies from conflict resolution, deletion propagation and replacements are moved to remote `<ruleRoot>/.wds-trash/` (WebDAV `MOVE`, `Overwrite: F`, optional `If-Match`) or local `.wds-trash-<UTC>-<name>` siblings before deletion; failed move = no delete. Local rename/copy fallback requires known source size and hash-verifies source/copy before deleting the original; unknown-size copy fallback fails closed. Remote trash basenames are hidden for **any encrypted rule**: `<stamp>-<token>` when Hide file names is on (random-hex fallback if oversized), `<stamp>-<randomHex(8)>` (16 hex chars) for content-only or folder-name-only encryption; plaintext rules keep `<stamp>-<basename>`. Collision suffix/retention stamp parsing unchanged; local `.wds-trash-*` siblings remain plaintext on device (local-only). Entries older than N days are swept during sync (bounded, failure-tolerant; remote trash never swept by download-only rules; age by UTC stamp). Delete-after-sync expiry is not trashed |
| Encryption | on/off + passphrase | Optional per-rule client-side AES-256-GCM file encryption (see R8) |
| Pad encrypted sizes | on/off (needs encryption) | Writes opt-in WDS4 padded format: 4 KiB buckets, exact plaintext length encrypted/authenticated, unknown local size falls back to WDS3; max plaintext 8 GiB − 8 MiB; legacy WDS3/WDS2 accepted |
| Include hidden | on/off | Off (default) skips dot-prefixed files; on syncs them (engine temp/trash `.wds-*` names always skipped) |
| Hide file names | on/off (needs encryption) | Encrypts remote base names as `wds1-…` tokens (legacy 120k KDF); legacy `<name>.enc` files remain readable |
| Hide folder names | on/off (needs encryption) | Encrypts remote subfolder names below the plaintext rule root as domain-separated `wdsd1-…` tokens (600k PBKDF2); legacy plaintext folders remain readable/reused; >240-char tokens fail safely |
| Propagate edits | on/off (opt-in) | One-sided edits replace the unchanged other side via ETag-conditional `PUT`/`GET` (`If-Match`; transport 412 stops without overwrite). With edits on, a baseline ETag mismatch (both ETags present) counts as a remote-side change alongside size/mtime: in two-way/download-only rules a remote-only edit auto-downloads when local is provably unchanged (known size ≥ 0, both local mtimes > 0, same size+mtime; old local → trash; baseline updated); both-changed, upload-only remote-only, download-only local-only, and unknown/0 local metadata stay conflicts; upload-only local-only edits still upload. Failed/conflicted paths keep their prior ETag/mtime baseline; each record stores SHA-256 `localHash` (merged at `af0315e`, strict-metadata legacy migration). Replace downloads (including keep-both canonical restore) compare local hash against record/migrated hash (mismatch/unreadable → late conflict preserving both sides/no trash/baseline retained); hash match confirms content even with unknown provider metadata, otherwise known local size ≥ 0/mtime > 0 is required and missing metadata aborts before backup. Replace-existing local backup uses move-to-trash with verified copy fallback (source size known; source/copy SHA-256 verified) and promote uses rename or verified copy into baseName (name/size/hash checks); failure deletes only the created target and restores the backup (rename or verified copy-back, NonCancellable on cancellation), else old copy stays safely in local trash with name in message; non-atomic crash window documented (kill mid-copy can leave partial target + backup in trash; manual/next-sync recovery), unknown-size backup copy fallback fails closed. Strong listing ETags always pass/strong-validate with expectedEtag + If-Match/If-Range in both modes; default weak listing ETags pass as expectedEtag and weak-validate per RFC 9110; missing listing ETag already null; malformed listing ETag fails closed before GET in default mode; plain new downloads always expectedEtag null. Default weak/no-ETag replace-upload fallback/delete-remote/KEEP_LOCAL MOVE re-probe Depth-0 stat and fail closed on unconfirmable remote (null stat/stat exception/unknown size/missing mtime/missing or malformed stat/expected ETag); definite size/mtime mismatches always return Changed/abort even in compat mode. Opt-in Allow weak/missing ETag servers (below) lets unconfirmable checks proceed through trash-backed paths with a compatibility note; strong ETag paths stay strict. Deletion propagation still blocks on changed ETag and uses localHash to skip changed locals. With **Verify file contents** also on, a local content-hash mismatch (both record/local hashes non-null) counts as localChanged for extension-visible local files (two-way/upload-only replace upload, download-only/both changed conflict; null/unreadable falls back to metadata). Freshly seen both-present matching files get a `BASELINE` record (one-time SHA-256 even when verifyContents is off, skips unreadable; `syncedAt = now` starts/resets delete-after-sync timer; accepted baseline semantics snapshot metadata + local hash without proving remote bytes equal local — same-size create-both/post-recovery differing bytes can be recorded synced and later local deletion with deletion propagation could trash the remote copy). Download temp hash failure aborts fail-closed before backup/promote; ambiguous PUT recovery requires captured uploaded-byte digest (missing digest fails closed; next run baselines) |
| Allow weak/missing ETag servers | on/off (opt-in; default off; not identity) | Compatibility for servers with weak/missing/malformed/unusable ETags or no usable Depth-0 PROPFIND stat. Default off fails closed with reason + capability hint. Definite size/mtime mismatches are evaluated FIRST and always abort (weak/matching/malformed/missing ETag never masks a definite change, default or compat mode). When on, unconfirmable pre-mutation checks (null stat/stat exception/unknown size/missing mtime/missing or malformed stat/expected ETag) proceed through existing trash-backed paths (remote MOVE/create-only PUT; old copies go to trash subject to retention default 30/0 forever) and log a compatibility note with reason (`weak-server compatibility used for <action> on <path> (<reason>)`). Replace downloads/keep-both canonical restore with weak/missing/malformed/unusable listing ETag pass `expectedEtag = null` with a note; local snapshot/hash guard, verified temp, and local trash backup remain active. Strong listing ETags always keep strict expectedEtag/If-Match/If-Range validation; cross-run resume remains strong-ETag only even with compat on. Listing emits a once-per-listing diagnostic when files exist, propagation is on, compat is off, and any listing ETag is weak/missing/unusable; `resolveConflicts` surfaces listing/compat notes in failure IOException and logs success compat notes as success log entries. Residual risks: stat exceptions/timeouts or missing metadata proceed only when opted in; trash retention window limits recovery of replaced/deleted copies; stat→MOVE/PUT remains non-atomic; malformed listing ETag treated as no ETag only in compat mode; old copies still preserved in trash |
| Verify file contents | on/off (opt-in; requires Propagate edits) | Detection-only, **not** a `RuleIdentity` field (toggling does not clear records); legacy rules default false. When on with Propagate edits, engine hashes every extension-visible local file each sync (battery/IO cost; only visible files, hash read failure → null metadata fallback) and planner treats a hash mismatch (only when both record and current hashes are non-null) as a local-side edit: two-way/upload-only replace uploads, download-only/both changed conflict; legacy null-hash falls back to metadata. Does not affect expiry/delete/keep-both guards (always hash-guarded independently). UI switch "Verify file contents" disabled with helper "Requires Propagate edits", resets when propagation is off, saved as `verifyContents && propagateEdits`; chip/summary/inspector only when effective. Limitation: legacy migration still launders a pre-existing same-size+mtime edit on first run; verifyContents+propagateEdits does not fix that; requires Propagate edits |
| Propagate deletions & renames | on/off (opt-in) | When one side deletes a file, move the other side's unchanged copy to trash (ETag-conditional for remote; delete-local propagation keeps local, removes stale record and logs skip on localHash mismatch/unreadable, next sync uploads local to restore remote in two-way/upload-only or leaves untouched in download-only); edits win over deletions; renames appear as delete + new file |
| Keep both conflict copies | on/off (opt-in) | On a two-sided conflict save the phone version as a synced conflict copy and restore the server version at the original name (conditional where ETag exists; restore confirms content by matching hash even with unknown provider metadata, otherwise requires known metadata; localHash stored on copy and canonical records) |
| Per-folder conditions | on/off | When on, overrides app-wide conditions for this folder: schedule (manual/1/4/6/12/24 h), network mode, allowed Wi-Fi names, roaming, charging-only, minimum battery %, notification preferences (success/changes/error). Manual Sync now bypasses conditions |
| Enabled | on/off | Disabled rules are skipped by scheduled and manual sync |
| Mass-delete/mass-change safety brakes (v0.7 Phase 5, SYNC-11 done-with-limits) | global defaults + nullable per-rule overrides; `allowMassDeletes` | Counted destructive ops = local deletes/trash, remote deletes/trash, local/remote replace ops, keep-both conflict replacements, precomputed expiry deletions; trash-retention sweep excluded; denominator `max(localVisible, remoteVisible, tracked, 1)`. Defaults `massDeleteMaxPercent=25`, `massDeleteMaxCount=50`, `massDeleteMinCountForPercent=5`; count blocks `> maxCount`; percent blocks `>= floor && percent > maxPercent`; nullable per-rule overrides fall back to normalized global on null/invalid; empty-side guard when one side 0 while other/tracked non-empty including both 0 + tracked. Bypass via per-rule `allowMassDeletes=true` or one-shot `SafetyApproval(ruleId, fingerprint SHA-256, expiresAtEpochMs 5min TTL, nonce)` waiving only count/percent/empty-side, never path/root; invalid/expired/mismatched/replay blocked (`APPROVAL_REPLAY`); approval max TTL/size parse bounds; process-local bounded replay registry 128 evict-oldest. Blocked run evaluated after plan+expiry candidates and before any destructive mutation/remote root create/temp cleanup/record pruning/expiry/trash sweep; temp cleanup/MKCOL deferred until after safety; blocked rule returns early with no file/remote/record/baseline changes (earlier rules may have run); run stops after first blocked rule with `safetyBlockedCount`; WorkerDecision safety-blocked SUCCESS only `errors==0` (mixed errors follow normal retry/failure); blocked log/UI/notification wording precise and privacy-aware; manual confirmation dialog shows counts/percent/reason/fingerprint/rule and reruns one-shot approval with fresh nonce; scheduled worker requires manual confirm or per-rule `allowMassDeletes`; Explainable blocked state health/why-didn't-run safety branch ahead of ERROR; scope UI help note. Limits: trash-retention sweep & explicit per-path `resolveConflicts` excluded (path/root guarded, user-confirmed per path); multi-rule first blocked plan surfaced/run stops; no mass-rename brake yet; no dry-run preview before dialog (run then confirm); files from only first blocked rule dialog; replay registry process-local; tiny/legal deletes unaffected |
| Rule-root & never-synced protection (v0.7 Phase 5, SYNC-15 done-with-limits) | always on | `SafetyPaths` rejects blank/root/`.`/`..`/leading-trailing-duplicate separators/backslash/NUL/control; remote targets strictly below rule root; local SAF resolved descendants never tree root; opaque SAF providers only authority+distinct document-id fallback; legal names preserved (leading/trailing spaces/dots, Unicode, colon, percent, internal spaces); unsafe local/remote listing names become non-confirmable path safety blocks (no retry/confirm advice); planner deletion propagation requires a non-tombstone baseline (untracked/tombstones protected); engine defensively refuses deletes without baseline; delete record pruning deferred until safety allows; expiry exact resolved child + root check; download replace backup passes root; null display names resolve doc-id basename or fail closed; `resolveConflicts` path/root guards; no cascade rule-root deletion/tree root retained; 404/proxy empty-listing guard and root creation after safety; StateCodec normalizes global safety fields, corrupt per-rule override evaluation falls back safe. Limits: opaque SAF provider cannot verify path hierarchy; engine temp cleanup deferred on block documented |


Rule templates (v0.7 Phase 2 RULE-03 + Phase 7 AUTO-09): built-in templates
**All files (two-way)**, **Photos backup** (upload-only photos/videos, temp
exclusions), **Documents two-way**, **Offline mirror** (download-only all
files), **Large media backup** (upload-only photos/videos/RAW, temp
exclusions), and **Camera backup (photos & videos)** (Phase 7 MediaStore
upload-only photos+videos, temp exclusions, dedupe on, clears
deleteAfterDays/propagateDeletions/propagateEdits/verifyContents/conflict
copies; SAF templates clear the MediaStore source). Legacy wizard preset
labels/CSV preserved; wizard/edit picker confirms on edited drafts and warns
before overwriting an edited rule; selection clears on manual edits of managed
fields; templates never touch encryption, schedule, notifications, paths or
server. Limits: custom saved templates are NOT persisted.

Safety rules (multi-device, R4):
- Mass-delete/mass-change safety brakes (v0.7 Phase 5 SYNC-11): block destructive runs exceeding per-rule/global count (`>50` default), percent (`>25%` with floor 5) or empty-side guards over counted deletes/trash/replaces/keep-both/expiry, evaluated before any destructive mutation/root MKCOL/temp cleanup/record pruning/expiry/trash sweep; blocked rules return early without file/remote/record/baseline changes and the run stops at the first blocked rule (`safetyBlockedCount`); bypass only via `allowMassDeletes` or one-shot fingerprint approval (5min TTL/nonce, count/percent/empty-side only, never path/root; replay/invalid/expired/mismatch blocked; bounded process-local 128 replay registry); manual confirm dialog fresh-nonce approval, scheduled requires manual confirm or allowMassDeletes; trash-retention sweep and explicit per-path `resolveConflicts` excluded; no mass-rename brake/dry-run preview yet; tiny/legal deletes unaffected.
- Rule-root & never-synced protection (v0.7 Phase 5 SYNC-15): `SafetyPaths` rejects blank/root/dot/dot-dot/separator/backslash/NUL/control; remote strictly below rule root; local resolved descendants never tree root; opaque SAF authority+distinct doc-id fallback; legal names preserved; unsafe listing names are non-confirmable path safety blocks; deletion propagation requires a non-tombstone baseline and engine refuses deletes without baseline; delete record pruning deferred until safety allows; expiry exact child+root check; download replace backup root check; null display names fail closed; resolveConflicts path/root guards; no cascade rule-root deletion; 404/proxy empty-listing guard/root after safety; opaque provider hierarchy unverifiable and temp cleanup deferred on block documented.
- Advanced filters (v0.7 Phase 2): a path excluded by path metadata/globs/
  regex/size/date is never touched or deleted; records hidden by filters are
  inert (no expiry, hash migration, baseline refresh, delete propagation) and
  are re-checked when visible again (conflicts detected). Conflict copies and
  conflict resolution honor current filters/fresh local metadata; invalid
  filters fail before network/record mutation. Filtered conflict resolution
  paths are left untouched with a failure log.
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
  sent as `If-Match` and are never used for cross-run resume (even in compat
  mode). Strong listing ETags on replace downloads (including keep-both
  canonical restore) are always passed as `expectedEtag` and strong-validated
  with `If-Match`/`If-Range` in both modes; default weak listing ETags are
  passed and weak-validated per RFC 9110 §8.8.3.2; plain new downloads always
  pass null and do not require response ETag. Default mode fails closed on
  malformed listing ETag before GET, and on unconfirmable pre-mutation
  checks (null stat/stat exception/unknown size/missing mtime/missing or
  malformed stat/expected ETag) for replace-upload fallback (trash old +
  create-only PUT), delete-remote MOVE, and `resolveConflicts` KEEP_LOCAL MOVE;
  definite size/mtime mismatches are evaluated FIRST and always abort (weak/
  matching/malformed/missing ETag never masks a definite change, default or
  compat mode); strong-ETag paths keep `If-Match`; residual non-atomic
  stat→mutation race remains. Opt-in `allowWeakServerEtags` (default false;
  legacy JSON false; NOT identity) lets unconfirmable checks proceed through
  the existing trash-backed paths (old copies go to trash, subject to retention
  default 30/0 forever) with a logged compatibility note including reason, and
  lets replace downloads/keep-both canonical restore with weak/missing/
  malformed/unusable listing ETag pass `expectedEtag = null` with a note while
  local snapshot/hash guard, verified temp, and local trash backup remain
  active. Listing emits a once-per-listing diagnostic when files exist,
  propagation is on, compat off, and any listing ETag is weak/missing/
  unusable; `resolveConflicts` surfaces listing/compat notes in failure
  IOException and logs success compat notes as success log entries. Compat
  residual risks: stat exceptions/timeouts or missing metadata proceed only
  when opted in; trash retention window limits recovery of replaced/deleted
  copies; stat→MOVE/PUT remains non-atomic; malformed listing ETag is treated
  as no ETag only in compat mode; old copies still preserved in trash. Uploads capture a best-effort post-upload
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
  200/weak ETag. Cross-run resume (Batch A, `454036b`) is eligible only with a
  strong quoted ETag and known listing size ≥ 0; weak/missing ETags or unknown
  size get within-run resume only (no sidecar). Pairs use stable hidden
  `.wds-part-<key>` + `.wds-resume-<key>` in the target folder where key = first
  32 hex chars (128-bit) of SHA-256(`ruleId\nrelativePath\nremotePath`); strict
  v1 sidecar (`v=1`, `size=`, `etag=` base64url strong ETag, `enc=0|1`; ≤1024
  bytes, all four required) contains no plaintext names/content (local metadata
  is visible locally). Pair survives retryable network/read exhaustion and
  cancellation when >0 wire bytes were written; deleted on success, 412, final
  416, malformed/4xx, size/cap mismatch, decrypt/hash failure, target
  race/promote/snapshot failure, invalid sidecar, or non-resumable paths.
  Corrupt/invalid/version/enc/size/ETag mismatch/missing temp/size out of
  bounds/zero mtime/stale >7 days discards the pair and starts fresh. Complete
  adopted temp (`size == expected`) promotes directly next run without GET (no
  416 re-download); encrypted downloads resume ciphertext then decrypt;
  replace-existing downloads participate with snapshot/hash guard; stable
  temp/sidecar creation uses octet-stream extensionless-safe names and falls
  back to random non-resumable temp if provider renames/rejects; 7-day pair
  expiry and 1-hour orphan sweep. Privacy note: unencrypted partial plaintext
  may persist locally up to 7 days after cancellation/network failure. Providers
  reporting temp size `-1` work via bounded counted bytes. Ambiguous PUT
  recovery requires the captured uploaded-byte digest (missing digest fails
  closed; next run creates a BASELINE record; spooled pre-PUT digest residual
  caveat documented). Replace-existing downloads support providers without
  rename: old file moves to local trash via rename or hash-verified copy
  fallback (source size known; unknown size fails closed), temp is promoted by
  rename or verified copy into baseName (name/size/hash checks); failure
  deletes only the created target and restores backup (rename or verified
  copy-back, NonCancellable on cancellation), else old copy stays safely in
  local trash with name in message; non-atomic crash window can leave partial
  target + backup in trash (next sync handles/recover manually). Manual and
  scheduled runs are single-flight (mutex) and always reload fresh state;
  conflict resolution fails fast if busy. Completed records/removals are
  persisted before cancellation rethrow and before trash sweeps.
- Delete-after-sync is allowed only when the run was clean for that file,
  the remote listing still shows the recorded size (remote confirmed
  intact), the local size+mtime are both known and unchanged, the recorded
  URI still resolves to the same file (never a directory), the rule is
  still enabled and unchanged mid-run, and no other enabled rule needs the
  same physical document. Editing a rule's folder/remote/filters/encryption
  flags clears that rule's records; deleting a rule removes them.
- All local writes use a unique hidden temp file (`.wds-part-<random>`, or
  stable `.wds-part-<key>` for cross-run-resumable downloads) plus
  `.wds-resume-<key>` sidecar for resumable pairs, verify size before
  promoting, never replace a target that appeared mid-download, and abort if
  the SAF provider auto-renames a created directory. Stale temp/sidecar files
  are swept (1 h orphan sweep; 7-day valid pair expiry); replacement backups
  use trash naming. Reserved local/remote names are `.wds-trash*`,
  `.wds-part-*`, `.wds-resume-*`, `.wds-old-*` plus exact local `.wds-trash`,
  ignored even with hidden files on.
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
  reserved engine names (`.wds-trash*`, `.wds-part-*`, `.wds-resume-*`,
  `.wds-old-*`, exact local `.wds-trash`) are never synced locally or
  remotely, even with hidden files on; expired/orphan resume pairs are swept
  locally (old orphan/expired files deleted).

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
  worker, so large transfers are not cut at the ~10 min limit): legacy
  **manual only (off), every 1 h, 4 h, 6 h, 12 h, 24 h** remains supported
  (30 min linear retry backoff; corrupt legacy values clamped 15..525600 min).
- **Advanced flexible schedules (v0.7 Phase 3, AUTO-02 done-with-limits):**
  `ScheduleSpec` on global settings and per rule (`perFolderConditions` scope):
  `intervalMinutes` 15..10080; `cron` strict 5-field numeric expression
  (minute hour day-of-month month day-of-week; lists/ranges/steps; DOW 0/7
  Sunday; Vixie star-flag DOM+DOW semantics: `*`/`*/step` star flag AND, both
  explicit OR); ISO weekdays 1..7 (empty = all); multiple same-day half-open
  local HH:mm windows (overnight split; list only, no visual picker/drag-drop/
  overlap/diff preview); `skipIfRecentMinutes` 1..10080; combined cron+interval;
  priority -10..10 (effective clamp; orders eligible scheduled rules, ties
  preserve stored order). Validation rejects invalid fields/ranges and
  weekday/cron contradictions via exact bounded 400-year Gregorian
  feasibility; invalid specs flagged Needs review, block save in validation,
  are unscheduled and produce no DEFERRED logs/retry. `nextRun` bounded 146097
  days covers Feb-29+weekday/century gaps. Due/never-run/catch-up: fires once
  within the current local day's qualifying cron occurrences, no duplicate
  same-minute, manual runs reset cadence (no trigger field); DST spring-forward
  gaps skipped/window starts at transition, fall-back fires once at earlier
  offset; interval is absolute elapsed time. Legacy `scheduleHours` and
  per-folder precedence are preserved when `scheduleSpec` is null; global
  legacy gating enforced (`scheduleHours <= 0` MANUAL_ONLY even offline;
  interval NOT_DUE from last non-DEFERRED non-future run). Scheduler tick:
  any calendar restriction (cron/weekdays/windows) uses 15-min minimum tick,
  interval-only uses its interval, mixed global/per-folder uses minimum,
  invalid specs unscheduled. Manual Sync now still resets cadence. Limits:
  preview/WorkManager ticks approximate (min 15 min, Doze may delay; cron
  minute precision best-effort); no exact alarms/watchdog; no visual cron/
  window picker, drag-drop or overlap/diff preview; same-day windows only; no
  trigger field.
- **Insta-sync**: a "Sync now" button runs immediately, bypassing schedule
  and constraints (explicit user action), as a unique one-time foreground
  WorkManager job observed by `SyncViewModel` so it survives rotation,
  backgrounding and process death without duplicating runs.
- **Background reliability (v0.7 Phase 3, AUTO-08 partial):**
  `ScheduleRescheduleReceiver` (`RECEIVE_BOOT_COMPLETED`) reschedules periodic
  work after `BOOT_COMPLETED`, `MY_PACKAGE_REPLACED`, `TIME_SET` and
  `TIMEZONE_CHANGED` and enqueues one-time unique catch-up
  `webdav-sync-catch-up` (`ExistingWorkPolicy.KEEP`, same constraints, 30-min
  linear backoff); `schedule()` cancels stale catch-up; corrupt settings/rules/
  store-reset skips update/catch-up without cancelling existing work, valid
  manual-only cancels; rule toggle/delete/save reschedule; battery-optimization
  status card (API guard, existing settings intent, no new permission) and Doze
  guidance; schedule-only “Why didn't it run?” explains blocked/invalid/
  deferred reasons while hiding healthy eligible/not-due (manual-only wording
  clear/refers Sync now; scheduled labels schedule-only/device conditions not
  evaluated). Limits: no exact alarms/watchdog; onboarding limited to battery
  card; corrupt servers/logs still reschedule; startup self-heal corruptKeys
  caveat; manual runs reset cadence.
- WorkManager minimum periodic interval is 15 min; system battery
  optimisation may delay runs — documented, app asks user to exempt it.

## R6. Network constraint (global/per-folder)
- Wi-Fi / unmetered only, **or** any network including mobile data.
  Legacy `NetworkType.UNMETERED` vs `CONNECTED`; manual insta-sync bypasses.
- **Expanded network conditions (v0.7 Phase 3, AUTO-03 done-with-limits):**
  rule+settings `allowEthernet`, `allowUsb`, `allowVpn` (defaults true) and
  `minNetworkSpeedKbps` (0/unknown never defers); `NetworkSnapshot` carries
  ethernet/vpn/metered/usb/networkSpeedKbps/powerSave/thermalStatus;
  `WIFI_ONLY` requires `unmetered && !metered` plus an allowed transport;
  `ANY_NETWORK` allows metered while honoring allow flags (Ethernet/USB/VPN
  still gated); conflicting snapshot fields are treated conservatively;
  roaming/Wi-Fi SSID allow-list/charging/battery preserved; VPN over an allowed
  Wi-Fi SSID may fail closed if `wifiName` is unavailable (on-device
  untested); USB transport API 31+. Transient deferral statuses
  NETWORK/VPN/POWER_SAVE/THERMAL/SPEED/BATTERY retry/log DEFERRED with 30-min
  linear backoff; routine schedule states NOT_DUE/MANUAL_ONLY/
  SCHEDULE_WINDOW/SCHEDULE_WEEKDAY/SKIP_RECENT/INVALID_SCHEDULE are
  non-deferral success (no retry/DEFERRED churn); documented `describeStatus`
  precedence (schedule eligibility/invalid/window/weekday/skip/not-due before
  network/VPN/transports/SSID/roaming/speed/battery/power-save/thermal;
  manual-only before network disconnect). Limits: no per-network profiles;
  minimum speed is nominal downstream link kbps; VPN+SSID on-device untested.
  Manual insta-sync bypasses conditions.

## R7. Power constraints (global/per-folder)
- "Only while charging" toggle → WorkManager `requiresCharging`.
- Minimum battery % (0 = off, else 1–100) → worker checks battery level at
  run time; if below threshold and not charging, the run is deferred
  (`Result.retry()`), not counted as failure.
- **Power-save/thermal/speed (v0.7 Phase 3, AUTO-03):**
  `pauseInPowerSave` defers when battery saver active; `pauseOnThermalStress`
  defers when thermal status >= MODERATE(2) (API 29+ guard; production reads
  PowerManager thermal status); `minNetworkSpeedKbps` defers only when a known
  positive nominal downstream speed is below threshold (unknown/0 never
  defers). Manual Sync now bypasses.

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
- **Rule health (v0.7 Phase 2, RULE-06 partial/done-with-limits)**: folder
  cards, Home and inspector also show latest outcome/status (Clean / Conflict /
  Deferred / Error / No runs), conflict count, tracked active files/plaintext
  bytes (known local size incl. real 0; encrypted unknown local contributes 0
  not ciphertext; metadata-filtered inert records skipped when rules supplied;
  legacy/incomplete snapshots approximated), and approximate next-run wording
  (global rules: `Background schedule (approx.) · about every X h` using
  effective worker interval `min(global, per-folder)` matching
  `SyncScheduler`; per-folder from latest actual run vs `scheduleHours` incl.
  disabled/manual/no-log eligible/due/overdue; WorkManager/Doze may delay, so
  wording is heuristic). Latest-log ordering (newest timestamp + later-index
  tie-break) is shared across Home/Logs/Inspector. The worker emits per-rule
  `DEFERRED` logs with an app-level summary via `WorkerGate`/`WorkerDeferrals`;
  DEFERRED logs are ignored by scheduling (`RuleConditions.latestRunByRule`)
  so deferred rules retry with backoff, not `NOT_DUE`, while the latest
  DEFERRED log shows Deferred in health. Limits: approximate next-run,
  no storage/quota summary or quick actions.
- Corrupt stored JSON is backed up (`<key>_corrupt_backup`) and reported
  instead of crashing; store updates are atomic (no lost records).
- **Schedule/background diagnostics (v0.7 Phase 3):** schedule-only “Why
  didn't it run?” hides healthy eligible/not-due states and shows blocked/
  invalid/deferred reasons with clear manual-only (refers Sync now) vs
  scheduled (schedule-only/device conditions not evaluated) labels; battery-
  optimization status card (API guard, existing settings intent, no new
  permission) + Doze guidance; editor shows schedule validation/cron
  description/next-3 preview and worker tick preview. Limits: preview
  approximate/Doze, no exact alarms/watchdog; pure-helper UI tests only.
- **Privacy/diagnostics controls (v0.7 Phase 3c):** persisted
  `AppSettings.logRedactionLevel` String default `NONE` (always removes
  secrets); unknown/corrupt persisted non-string/unknown normalized to
  `PATHS`, missing/blank `NONE`; Settings “Privacy & diagnostics” levels None
  (secrets only)/Paths/Strict with accurate descriptions/limits note;
  state-derived `RedactionUiContext` includes rule/profile names, rule
  `localLabel`/`localTreeUri`/decoded/display components/`remotePath`,
  profile base-URL path, synced record relative paths/URIs, log conflict
  paths, usernames/hosts/SSIDs/encrypted blobs (no decryption). Display
  redaction applies to Logs list/filter/attention/detail/conflict review, Home
  recent/folder rows, Folders inspector overview/activity, `SyncViewModel`
  completion snackbar; search filters redacted display text; conflict
  resolution uses raw paths internally; encrypted blobs treated as known
  secrets without decrypting. Cached `PreparedRedactor`/context with
  off-main (`Dispatchers.Default`) snapshot/warm-up, SYNCHRONIZED lazy,
  batched log redaction with loading states, stale-context drops. Bounded
  generic PATHS/STRICT heuristic: absolute/relative/Windows/UNC paths,
  spaced/parenthesized chains and URL/file-URI tails, angle/quote/apostrophe/
  inner-quote-delimited paths, `@`/`=` inside path/filename tokens,
  `content://`/`file://` URIs, standalone filenames with common extensions
  (not TLD-like com/net/org/local), unicode. Sanitized debug bundle export in
  Settings via SAF `CreateDocument("application/json")` with safe
  `DiagnosticsBundle.fileName(now)`; pure `buildDebugBundleInput` from saved
  state/logs + injected app version/device info/counts/safe settings summary
  keys (no secrets/certs/SSIDs/URLs/passphrases) + knownSecrets (usernames/
  hosts/SSIDs/encrypted blobs) + rule/profile names + file paths (record
  paths/URIs/folder metadata/conflicts); export redaction forced >=PATHS;
  `DiagnosticsBundle.build` on `Dispatchers.IO` (deterministic JSON, 128 KiB
  UTF-8 byte cap, 200 newest logs, bounded conflicts, truncation indicators);
  Activity-scoped `DebugBundleExportViewModel`/`DebugBundleExportState`
  outside lock gate survives rotation/lock-gate disposal/unlock (in-memory
  bounded 128 KiB payload, not process-death durable), pure transitions
  prepare overwrite/concurrent validation/write success/error/cancel/message
  clear, one-shot `consumeMessage` wired, SAF write on viewModelScope+IO app
  context, pending cleanup on success/cancel/error, no bundle content logged;
  export uses saved settings not unsaved drafts. limits: log redaction applies to
  in-app logs + exported bundles; Phase 4 adds notification content privacy
  backend (`hideNotificationContent`, see R12) and Phase 4b wires the Settings
  UI toggle plus active-transfer card redaction context cache;
  no sync metrics/structured transfer events/log retention/archive/debug
  import UI, no process-death pending export durability, no Compose/
  instrumented tests; `SyncViewModel.consumeMessage` no direct unit test (UI
  wiring/clear helper tested);
  unkeyed 12-hex pseudonyms with offline-dictionary risk documented;
  anchored path/URL tails up to 4 continuation tokens/2048 URL chars, generic
  path 512 chars, standalone filename max 2 continuations/3 words with case
  guards; input 256 KiB/output 64 KiB; conservative over-redaction of
  path-like prose; PATHS may hide rule/profile names/segments; arbitrary
  extensionless folder/display names only hidden when known from state;
  prepared over-bound conflict chunks privacy-covering but cost scales (UI
  context includes all state log conflicts so one pass normally); `name:digits`
  host:port ambiguity and conservative settings-key false positives
  (`keyboard*`/`monkey*`/`hashtag*`/`author*`; `wifiOnly` allowed/`wifiName`
  rejected).

## R10. App lock and sensitive-screen handling (v0.7 Phase 3c wired)
- Persisted `AppSettings` fields `appLockEnabled=false`,
  `appLockTimeoutSeconds=60` (allowed 0/15/30/60/120/300; persisted
  invalid/negative/overflow/non-numeric normalized to 60 on decode;
  programmatic invalid still fails closed) and `appLockOnScreenOff=false`
  (corrupt flags fail closed enabled=true/screen-off=false).
- Pure `AppLockPolicy` + `ui/SecurityUi.kt` `AppLockController` (no Android
  imports) with `LockMethod` NONE/BIOMETRIC/PIN/BIOMETRIC_OR_PIN, timeout
  values 0/15/30/60/120/300 s, `lockOnScreenOff`; launch locked when enabled;
  resume after timeout locks (0 = immediate); repeated background events
  cannot extend the unlock window; screen-off locks when configured and
  starts timeout otherwise; failed attempts stay locked and saturate at
  `Int.MAX_VALUE`; invalid enabled settings (NONE method or disallowed
  timeout) fail closed across all transitions; clock rollback
  (`now < backgroundedAt`) fails closed; disabled clears locked/timer/attempts
  state.
- Android wiring uses monotonic `SystemClock.elapsedRealtime`; root Compose
  gate covers every screen/dialog/snackbar and composes no app content while
  locked; launch locked, resume timeout boundary, timeout 0 immediate,
  repeated background preserves first timestamp, screen-off receiver locks
  when configured, clock rollback fails closed, invalid enabled config fails
  closed even after auth, device becoming insecure fails closed and never
  auto-unlocks, enabling while unlocked locks immediately on save, disabling
  clears state/attempts. Unlock uses system device credential
  `KeyguardManager.createConfirmDeviceCredentialIntent(null, "Unlock WebDAV
  Sync")` (PIN/pattern/password/biometric per system); cancel/failure stays
  locked; missing activity/keyguard/insecure handled safely; insecure/invalid
  guidance + shortcut `ACTION_SECURITY_SETTINGS` fallback `ACTION_SETTINGS`;
  no auto-unlock/bypass. Settings “App lock” section (enable
  disabled/blocked if device not secure with guidance/security-settings
  shortcut, timeout Immediate/15s/30s/1m/2m/5m, lock on screen off,
  description device screen lock used, validation blocks save).
  `FLAG_SECURE` is already set globally in baseline `MainActivity`.
- Limits: device credential only (no in-app PIN), no androidx.biometric
  prompt library, no lockout policy/audit/per-profile audit, no
  notification/widget gating, no Compose/device instrumentation tests
  (Intent/Keyguard/SAF wiring compile/inspection only); invalid-config
  recovery via clearing app data/reinstall/system settings (persisted invalid
  timeout normalized so only programmatic/in-memory invalid remains).

## R11. Encrypted configuration export/import backup (v0.7 Phase 4/4b, SEC-02 done-with-limits)

- **Engine (Phase 4 at `5b1729a`; Phase 4b split):** pure JVM
  `sync/ConfigArchive.kt` with `ConfigState(profiles, rules, settings,
  syncedFiles)` + `AppState.toConfigState`; `ConfigSecrets` optional plaintext
  export secrets; separate `ImportedSecrets`; `export(state, passphrase,
  includeSecrets=false, secrets=..., createdAtEpochMs, appVersion)`;
  `openArchive`/`mergeArchive` split preserving `importArchive`/
  `ImportOptions(REPLACE|MERGE, FAIL|SKIP_EXISTING|REPLACE_EXISTING)`;
  `ImportResult(state, secrets, metadata, mode, skippedProfileIds/
  skippedRuleIds/replacedProfileIds/replacedRuleIds, warnings...)`;
  `ConfigArchiveException` secret-free cause null.
- **Format:** `webdav-sync-config` formatVersion 1 payloadSchemaVersion 1;
  KDF PBKDF2WithHmacSHA256 export 310,000 iterations, import bounds
  210,000..310,000, random 16-byte salt; AES-256-GCM random 12-byte nonce
  128-bit tag; length-prefixed AAD binds format/version/schema/KDF alg/salt/
  iters/cipher/nonce/timestamp/appVersion; strict JSON/base64/UTF-8 with
  duplicate JSON keys rejected in envelope and authenticated payload
  including nested/escaped-equivalent keys (bounded linear scanner depth
  256). Caps: archive 16 MiB, payload 8 MiB, passphrase max 1024, appVersion
  64 ASCII printable, profiles 200, rules 1000, records 50k, list 1024,
  schedule windows 256, field caps IDs/names/URLs/paths/secrets/P12. Wrong
  passphrase and tamper share generic `DECRYPT_FAILED`; header errors are
  specific/secret-free; redacting `toString` on secrets/payload; payload
  buffers zeroed in finally/early size checks/best-effort key cleanup;
  immutable-String zeroization limitation documented.
- **Passphrase & secrets:** non-blank min 8 chars max 1024 (raw and
  NFC-normalized lengths capped), NFC-normalised on export/import so NFC/NFD
  interoperate; no weak-pass archives (unreleased). Device-bound Keystore
  ciphertexts stripped by default on export (`encryptedPassword`,
  `encryptedClientP12`, `encryptedClientCertPassword`,
  `encryptedProxyPassword`, `encryptedPassphrase`); imported payload rejects
  non-empty Keystore-bound fields. `includeSecrets=true` embeds plaintext
  secrets only inside the encrypted payload; imported secrets returned
  separately for UI Keystore re-encryption contexts `profile:<id>:password`,
  `profile:<id>:client-p12`, `profile:<id>:client-cert-password`,
  `profile:<id>:proxy-password`, `rule:<id>:passphrase`.
- **Validation parity & merge semantics:** import validates with runtime
  `FileFilter.validate` (regex ≤256+compile, glob limits/blanks, size/date
  bounds), `ScheduleEvaluator.validate` (window start<end, cron syntax/
  semantic, weekday/window, interval/skip bounds), `RuleOverlap.conflictsWith`
  on enabled rules archive/REPLACE/MERGE/cross-overlap (disabled and
  disjoint-extension same-root allowed), plus ID/ref/duplicate/dangling
  validation. REPLACE restores exact archive state (empty archive → default
  settings/empty); MERGE keeps existing settings with conflict policies FAIL
  default/SKIP_EXISTING/REPLACE_EXISTING. SKIP_EXISTING on profile account
  mismatch (base URL/username via `RuleOverlap.sameProfileAccount`) skips
  imported rules/records/secrets with `skippedRuleIds` + id-free warnings;
  same-account attach allowed. REPLACE_EXISTING rule with omitted imported
  records clears existing records for that rule id (forces rescan); replaced
  profile changed account clears old rule records; skipped retain existing
  records/secrets; imported secrets only added/replaced; pure/no partial
  mutation. Included profiles/rules/settings/synced records including
  tombstones and sync metadata; excluded physical SAF/remote trash folders,
  resume sidecars, logs, corruption markers/`lastSeenLogId`/`storeReset`.
- **Configuration backup UI (Phase 4b at `198d28e`):** Settings →
  Configuration backup. Export uses masked passphrase+confirm fields
  (NFC-normalized, min 8/max 1024 raw+normalized lengths), optional “Include
  saved secrets” default off (decrypts existing `ProfileSecrets` and
  `rule:<id>:passphrase`; skips unreadable saved secrets, including unreadable
  client-cert password when p12 unreadable, with secret-free warnings; handles
  missing secrets), off-main PBKDF2 310k/encryption with cancellation checks
  before/after each stage (PBKDF2 itself non-abortable mid-call), SAF
  `CreateDocument("application/json")` filename, IO write, passphrases
  cleared/references released, generation tokens preventing stale jobs/
  cancel/errors from clobbering a new operation, Activity-scoped
  `ConfigArchiveViewModel` pending export/import state surviving rotation/lock
  gate (not process-death durable), secret-free summaries/errors with no
  secrets in logs/snackbars. Import: SAF `OpenDocument("application/json")`
  bounded 16 MiB stream read, passphrase, default MERGE + Stop on conflict
  (FAIL), choose Replace/Merge and FAIL/SKIP_EXISTING/REPLACE_EXISTING,
  explicit confirmations for Replace and Merge+ReplaceExisting;
  `Store.applyConfigImport` reads fresh state inside ONE atomic DataStore edit
  (single transaction for settings/profiles/rules/synced records, config keys
  only; preserves logs/`lastSeenLogId`/`corruptKeys`/`storeReset`; fresh
  in-transaction state so concurrent record updates are not overwritten;
  corrupt backup behavior preserved). Pre-encrypted secrets flow re-encrypts
  ONLY fields present in `ImportedSecrets` updating target ids; untouched/
  skipped retained ciphertexts preserved; added/replaced/failed present fields
  cleared to blank/null with secret-free warnings, never plaintext;
  REPLACE/SKIP/REPLACE_EXISTING/account-mismatch engine semantics preserved.
  APPLYING phase is non-cancellable and hides Stop/Cancel showing Saving;
  cancel honored before apply; summaries/errors generation-gated; active-sync
  guard checked in UI/VM/store (process-local ActiveTransfer/Control + busy;
  aborts safely before writes; final guard is process-local, not cross-process
  — documented caveat); scheduler rescheduled after success; Settings form
  external-change reconcile rebases drafts/baseline with notice so imported
  settings cannot be overwritten by stale save; import read/apply errors
  visible/saveable.
- **Limits:** no backup scheduling or separate encryption settings, no
  interactive warning reconciliation, archive v1 only/no migration, excludes
  physical trash folders/sidecars/logs, Kotlin String passphrase/payload
  zeroization limitation, no process-death durability for pending SAF/import
  state, final active-sync guard process-local/not cross-process, PBKDF2
  mid-call non-abortable, Store single-transaction M3 caveat documented; P2
  notes `REVIEW.md` §20/§22.

## R12. Transfer dashboard/controls, rich notifications, notification content privacy and configuration-independent privacy UI (v0.7 Phase 4/4b, XFER-02/03/ARCH-03/AUTO-07/SEC-04 partial/done-with-limits + final UI)

- **Progress backend (XFER-03):** `sync/TransferProgress.kt` `SyncPhase`
  IDLE/SCANNING/UPLOADING/DOWNLOADING/CONFLICT/DELETING/DONE/PAUSED/CANCELLED;
  `SyncProgressSnapshot` rule/queue index/name/path/files/bytes totals/current
  file/avg speed/ETA/errors/completion/updated; `TransferProgressTracker`
  injected clock ≤1/s throttle + immediate terminal, paused time excluded
  from speed, unknown/zero totals no misleading ETA/no divide, monotonic
  clamping across replay/encrypted, actual completed/bytes in report
  (`markDone` preserves actuals not planned totals), overflow saturation,
  `forNotification(hideContent)` strips ruleId/name/path,
  `markStoppedBetweenRules` next-rule snapshot, listener exceptions
  swallowed.
- **Controls/engine backend (XFER-02/ARCH-03):** `sync/TransferControl.kt`
  `TransferState` IDLE/RUNNING/PAUSED/CANCELLED, `TransferSource`,
  `TransferControl` thread-safe atomic transitions (cancel terminal/
  idempotent wins; resume after cancel ignored; early pause/cancel preserved
  through `beginRun`; listeners/waiters outside lock; owner-checked cleanup),
  process-local `ActiveTransferControl` registry with source tracking. Engine
  optional tracker/control preserves signatures; plan totals from plan
  actions; per-file start/bytes/complete/fail; pause/cancel only at safe file
  boundaries (in-flight file finishes; no mid-PUT/GET abort); blocker checks
  around scanning/listing/hashing/planning/action loops/between conflict-copy
  upload→canonical download/inside expiry and local/remote trash sweep before
  destructive deletes; completed records persist `NonCancellable`; stopped
  runs defer expiry/sweep preserve records/baselines/protect planned paths;
  stopped rule logs SUCCESS boundary messages/app-level between rules;
  `RunSummary.paused/cancelled`; `WorkerDecision` paused/cancelled SUCCESS;
  conflict double-fail fixed; deletion phase DELETING; callback safety.
  `WebDavClient` `putWithProgress`/`putReplaceWithProgress`/
  `openGetRangeWithProgress` default no-op overloads streaming without
  buffering, replay monotonic, encrypted ciphertext mapped onto plaintext
  total; existing behavior preserved.
- **Active-transfer hub + dashboard UI (Phase 4b at `198d28e`):**
  process-local `ActiveTransfer` StateFlow hub snapshot (`progress`, `source`,
  `paused`, `cancelled`, `startedAtMs`, `control`) with `publish`,
  `publishOwned`, `publishRetainedPaused`, `clearIfControl`,
  `releaseIfOwner`, `clear`; manual/scheduled/retry publishing via
  `SyncWorker`/`SyncViewModel`; initial SCANNING, terminal clears, paused
  retained with `control=null`; owner-scoped publishing prevents an older run
  overwriting a newer run. `SyncViewModel.pauseActiveTransfer`/
  `resumeActiveTransfer`/`cancelActiveTransfer`/`clearPausedTransfer`. Home
  dashboard/card via `ui/TransferUi.kt`: phase/rule/queue/current path/files/
  bytes/percent/speed/ETA/errors/expandable details, redaction-aware via
  SecurityUi context cache preserving ready context during log/synced
  rebuilds and dropping on profile/rule/level changes (no raw paths/names
  when redacted; card hidden while context unavailable for non-NONE),
  Pause/Resume/Cancel actions, "Resume starts a new sync run" when retained
  paused, FlowRow/48dp/live region/large font; paused-card in-app Cancel uses
  the safe router to cancel pending retry and dismiss the paused notification.
- **Notifications/actions backend (AUTO-07):**
  `worker/NotificationContent.kt`/`NotificationHelper.kt`/
  `SyncNotificationActionReceiver.kt` (exported=false manifest receiver,
  explicit immutable PendingIntents, action allowlist no extras safe when
  process absent); channels `background_sync` low progress + `sync_status`
  default; foreground indeterminate→determinate bar bytes/files/speed/ETA/
  current file/rule unless hidden; actions Pause/Cancel running, Resume/Cancel
  paused, Pause/Resume/Cancel/Review/Retry routing; completion summary
  counts/errors/generic remediation; conflict Review opens MainActivity;
  Retry/Resume enqueues one-time unique `webdav-sync-retry` KEEP manual
  `KEY_MANUAL=true` + `KEY_RETRY=true` with CONNECTED/storage-not-low/
  no-charging constraints bypassing schedule/conditions so resumed/error/
  manual-only rules sync; Cancel active retry worker requests cooperative
  cancel only (no WorkManager cancel abort), Cancel active periodic/manual or
  no active also cancels pending retry work; paused/result notification IDs/
  stale IDs; cancel flicker prevention; existing per-rule notify flags
  preserved.
- **Notification content privacy + UI (SEC-04):**
  `AppSettings.hideNotificationContent=false` new field; StateCodec legacy/
  roundtrip; corrupt non-boolean fails closed true preserving others; corrupt
  whole settings JSON fallback `AppSettings(hideNotificationContent=true)`
  with ok=false while missing/legacy settings default false;
  `NotificationContentBuilder`/`TransferProgressTracker.forNotification`
  hides rule names/paths/error text keeping counts/status when true. Phase 4b
  wires Settings "Hide notification content" switch: persists via dirty/save/
  reset/FormPreservation, default false, backend hides rule names/paths/error
  text counts/status remain; Settings form external-change reconcile rebases
  drafts/baseline with notice.
- **Limits:** per-rule result notifications remain app-level aggregate
  (`RunSummary` aggregate; per-rule group/id helpers implemented/tested
  unused); hub/pause/control state process-local with no process-death
  recovery (paused card lost, paused notification remains); Resume starts a
  fresh immediate worker; rules sequential; cooperative file-boundary pause/
  cancel only; no per-file pause/mid-transfer abort, crash journal or worker
  pool; Android receiver/helper/WorkManager integration pure-tested only (no
  Compose/device tests); UX-01 dashboard is active-transfer only (not a full
  historical queue/done/retry-error view); no sync metrics/structured
  transfer events/log retention; no Compose/instrumented tests; P2 notes
  `REVIEW.md` §21/§22.

## R13. External automation contracts (v0.7 Phase 4b contract foundation; superseded by Phase 6 runtime in R15)

- **Broadcast contract (`automation/AutomationContract.kt`):** custom
  permission constant `com.webdavsync.permission.TRIGGER_AUTOMATION`
  (protectionLevel decision deferred); wire actions
  `com.webdavsync.automation.action.SYNC_RULE`/`SYNC_ALL`/`PAUSE_SYNC`/
  `CANCEL_SYNC`/`OPEN_RULE`/`OPEN_SETTINGS`, extras `com.webdavsync.automation.
  extra.RULE_ID`/`BYPASS_CONDITIONS` with strict exact booleans
  `true`/`false`/`1`/`0`, strict allowlists/caps (action/ruleId/key 128,
  value 256, 8 extras), ruleId charset `[A-Za-z0-9][A-Za-z0-9._~-]{0,127}`
  (non-ASCII/other stored ids not externally addressable); bypass default
  false respects `RuleConditions`; bypass skips condition gates only, never
  enabled/safety; disabled rules never run; pause/cancel cooperative
  active-transfer only; errors secret-free.
- **Deep links (`AutomationDeepLink.kt`):**
  `webdavsync://settings|logs|transfer|rule/<id>|rule/<id>/sync?action=sync&bypassConditions=false`;
  strict ASCII/2048/percent/traversal/encoded slash/backslash/null/duplicates/
  unknown rejection; no destructive routes; optional query safe default false;
  `DeepLink.requiresUserConfirmation`/`DeepLinkAccessPolicy` treat explicit
  bypass as a request, not authorization (integration must confirm after lock
  gate).
- **Plugin (`AutomationPlugin.kt`):** Locale/Tasker/MacroDroid constants
  version 1, flat string map/JSON strict duplicate keys/allowlist/caps,
  `PluginRequest` subset (no OPEN_SETTINGS), notices bounded blurb 160/
  description 320, setting/action only not condition plugin.
- **Security/audit (`AutomationSecurity.kt`):** `CallerIdentity`
  same-app/permission/privileged-system policy with generic denial, integration
  must derive caller identity from Binder/PackageManager not extras; audit
  `AuditRecord`/`auditLogEntry` always `ruleId=null` so RuleConditions/
  SyncPresentation health/schedule/next-run ignore audit entries (target id
  only in sanitized message), sanitized/bounded toString, `sanitizeAuditDetail`
  redacts STRICT first with optional context then strips Unicode bidi/format/
  control/lone surrogates, collapses whitespace, safe-boundary truncates ≤256
  (input cap 2048, log message 512), `LogOutcome` mapping SUCCESS/ERROR,
  shares 200-log cap; conservative sanitizer cannot detect arbitrary plain
  words so integration uses generated descriptions.
- **Limits:** pure contract only — no Manifest permission/protectionLevel
  decision, no exported receiver/plugin activity/intent filters/deep-link UI
  handler/audit persistence/runtime wiring/confirmation enforcement;
  protectionLevel/privileged allowlist binding pending; P2 notes
  `REVIEW.md` §23.

## R14. v0.7 Phase 5 safety brakes, root protection and DAV conditionals/deep probe

- **SYNC-11 Done-with-limits** and **SYNC-15 Done-with-limits**: see R2 table
  entries and safety rules above. New main files `sync/Safety.kt`,
  `ui/SafetyUi.kt`; changed `data/Models.kt`, `data/StateCodec.kt`,
  `sync/LocalFs.kt`, `sync/SyncEngine.kt`, `ui/App.kt`,
  `ui/SyncPresentation.kt`, `ui/SyncViewModel.kt`,
  `worker/NotificationContent.kt`, `worker/SyncWorker.kt`; tests `SafetyTest`
  19, `EngineSafetyTest` 20, `SafetyUiTest` 9, expanded `RulesAndWorkerTest`
  44 and `WebDavUrlAndCodecTest` 23. Limits: trash-retention sweep and
  explicit per-path resolveConflicts excluded from safety count; first blocked
  rule only/run stops; no mass-rename brake or dry-run preview; approval replay
  registry bounded 128 evict-oldest/process-local; tiny/legal deletes
  unaffected; opaque SAF hierarchy unverifiable; temp cleanup deferred on
  block; scope UI help note; safety review delta complete no P0/P1 (P2:
  replay registry process-local, parse/evaluate expiry boundary asymmetry;
  `REVIEW.md` §24).
- **DAV-10 Partial/Done-with-limits** (hooks exposed; engine integration
  remains future): `sync/DavConditional.kt`, `sync/RetryBackoff.kt`,
  `RetryAfter.kt` strict GMT formatter, `WebDavClient` conditional overloads
  `putReplaceConditional`/`deleteRemoteConditional` 4-arg/
  `moveRemoteConditional`/`copyRemote`/`copy`, COPY Destination/Overwrite/
  207, remote API defaults, global `RetryAfterTracker` per-client monotonic
  deadline/cancellable slices/config `globalBackoffMaxSeconds` default 60
  (0 disables/fromProfile inherits default/no profile field yet)/fallback 1s/
  extend-only/outermost waits/2s per-request cap preserved. Limits: If/lock
  helpers and conditional mutations/COPY/If-Unmodified-Since not auto-wired
  into SyncEngine/lock support DAV-07/rename/mirror (COPY unused by engine
  yet); cooldown per-client/process memory no persistence/public reset API;
  sync-collection advertised-only; empty entity-tag strictness documented/
  intentional; tests adapted not weakened; DAV review delta complete no P0/P1
  (P2: share-text supplementary Cf tag controls not stripped, empty tag
  strictness, builders unwired; `REVIEW.md` §25).
- **DAV-01 Partial updated (Phase 5; Phase 8 at `b6c80b1` wires report dialog
  Copy/Share UI and removes the copy/share UI limitation; deep probe/partial
  PUT/digest/sync-collection advertised-only/no REPORT trial remain)**: deep probe fields `unlockSupported`,
  `partialPutSupported`/`digestChecksumSupported` null=unknown (no unsafe
  trial), computed `copyMoveSupported` legacy compat, supportedlock 200/write
  scopes, quota malformed/negative null, extended recommendations, pure
  allowlisted redacted share/copy helpers; changed `PropfindParser.kt`,
  `ServerCapabilities.kt`, `ServerSettingsUi.kt`, `ui/App.kt`,
  `worker/NotificationContent.kt`; tests `DavConditionalTest` 5,
  `RetryBackoffTest` 7, expanded `WebDavTransportAndStatusTest` 22,
  `ServerCapabilitiesTest` 16, `ServerSettingsUiHelpersTest` 12,
  `PropfindParserTest` 19; limits at Phase 5 were report dialog copy/share not
  wired (wired in Phase 8), partial PUT/digest unknown, sync-collection
  advertised-only/no REPORT trial, supplementary Cf tag controls limitation.
- **Phase 5 verification:** main live-rclone on `436c9e4` passed
  (`/tmp/opencode/v07-phase5-live.log`, `EXIT:0`): **1208 total = 1207 passed
  + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 61 suites**; worktree
  non-live equivalents safety fix `1174 total = 1169 passed + 5 skipped, 59
  suites`, DAV fix `1158 total = 1153 passed + 5 skipped, 58 suites`; +84
  tests/+5 suites vs Phase 4b 1124/56; lint debug+release clean (6 pre-existing
  hints); debug+androidTest APKs built. At that historical stage version was
  `0.6.0`/9; later released in v0.7.0 (2026-12-31 at `fb1a215`).

## R15. v0.7 Phase 6 external automation runtime, permissions, audit and emulator limits

- **Status:** AUTO-04 **Done-with-limits** and SEC-08 **Done-with-limits**
  (merged locally at `2aaee30` on Phase 5 docs `3649eca`); UX-11/UX-05
  **Partial updated**.
- **Manifest / permissions (`AndroidManifest.xml`):**
  - `<permission android:name="com.webdavsync.permission.TRIGGER_AUTOMATION"
    android:protectionLevel="signature" />`.
  - exported `<receiver>.automation.AutomationReceiver` with
    `android:permission="com.webdavsync.permission.TRIGGER_AUTOMATION"` and
    intent filter only for `SYNC_RULE`, `SYNC_ALL`, `PAUSE_SYNC`,
    `CANCEL_SYNC` actions (`OPEN_*` are not broadcast actions).
  - `MainActivity` `launchMode="singleTop"` plus exported VIEW/BROWSABLE
    intent filter scheme `webdavsync` (deep links
    `webdavsync://settings|logs|transfer|rule/<id>|rule/<id>/sync`;
    strict ASCII/2048/percent/traversal rejection from Phase 4b).
  - exported `.automation.AutomationPluginActivity` with `EDIT_SETTING` and
    `REQUEST_QUERY` filters (Locale/Tasker/MacroDroid plugin editor/query;
    `FLAG_SECURE`; query fast-path immediate bounded blurb/description without
    UI).
  - exported `.automation.AutomationPluginFireReceiver` with `FIRE_SETTING`
    filter.
- **Caller identity / authorization (`AutomationRuntime.kt`,
  `AutomationReceiver.kt`, `AutomationSecurity.kt`):** `sentFromUid` on API
  34+; pre-34 broadcast sender UID/package unresolved, so only manifest
  signature-permission evidence authorizes with audit package
  `permission-verified` (else `unknown`); never Binder/`Process.myUid`
  fallback; spoofed `isSameApp` denied; privileged allowlist restricted to
  system UIDs (0..9999) carrying `android`/`com.android.systemui`/
  `com.android.shell`/`com.android.settings`; authorization happens before
  any untrusted Bundle/extras conversion; untrusted callers receive a generic
  denial with no side effects. Broadcast `AuditOutcome`: ALLOWED, DENIED,
  TRIGGERED, NO_OP, NOT_FOUND, FAILED.
- **Request/worker semantics:** strict action/ruleId/extras/boolean caps
  (Phase 4b contract); worker input validates optional rule filter (blank =
  all enabled rules), strict bypass boolean, rejects invalid/disabled/missing
  rules; non-bypass enforces `RuleConditions` including schedule/network/
  battery; explicit bypass skips condition gates only, never disabled state
  or SYNC-11/15 safety brakes; pause/cancel request cooperative active-control
  stop at the next safe boundary. `OPEN_RULE` background Activity launch is
  requested/failed audited and best-effort; `OPEN_SETTINGS` is UI-only.
- **Audit persistence / Logs:** every attempt recorded through
  `AutomationAudit`/`auditLogEntry` (always `ruleId=null` so rule health/
  schedule/next-run ignore it; sanitized bounded detail, STRICT redaction,
  target id only in message) appended via `Store.appendAutomationAudit` into
  the shared 200-log list with corrupt-log backup and safe failure; entries
  visible in Logs (UX-05 Partial updated); broadcast DENIED attempts audited;
  plugin denial audit writes rate-limited by a process-wide 60s cooldown
  (injectable clock, bounded key state); navigation/invalid links/plugin
  editor interactions not audited.
- **Automation queue / worker:** each accepted request is an independent
  unique WorkManager item `webdav-sync-automation-<uuid>` with KEEP policy,
  `automation-sync` tag, 15s linear backoff and relaxed immediate
  constraints; enqueue awaits `Operation.await()` off-main bounded 5s and
  audits TRIGGERED only after accepted enqueue (failure/timeout FAILED; 5s
  timeout-but-may-still-run caveat); no app-level queue cap, opportunistic
  `pruneWork`; automation busy results RETRY indefinitely until success/OS/
  user cancellation (no `MAX_DEFERRALS` skip) while real sync errors remain
  bounded and independent; source precedence RETRY > AUTOMATION > MANUAL >
  PERIODIC; `TransferUi` label Automation.
- **Deep links:** `MainActivity` parses only `webdavsync:` intent data;
  restored intents are not re-parsed/replayed; pending event/confirmation is
  saveable saved-state (id + canonical route) with restored sequence id;
  processed only inside unlocked content behind app lock; sync links never
  auto-run; confirmation dialog shows bypass warning + distinct confirm;
  confirm enqueues worker and audits; cancel NO_OP; missing rule NOT_FOUND;
  invalid link shows safe message; dirty folder form prompts discard before
  opening a rule (`formDirtyInitialized` rotation guard);
  process-death/task-clear loses pending confirmation. Navigation/invalid
  links/plugin editor interactions are not audited.
- **Plugin runtime:** `AppSettings.automationPluginsEnabled=false` default;
  corrupt persisted values fail closed to false; StateCodec validation and
  Settings dirty/FormPreservation/save; disabling the toggle clears stored
  approvals; editor validates flat `EXTRA_BUNDLE`/blurb/description and stores
  only a bounded canonical SHA-256 bundle-hash approval in SharedPreferences
  (max 50, dedupe/prune); fire receiver requires opt-in AND approved hash;
  strict codec/extras/size-before-`keySet`/Parcel-bound caps; unapproved/
  malformed/disabled denied audited with 60s cooldown; any installed app can
  replay an approved configured bundle (including bypass if user confirmed)
  while enabled; `OPEN_RULE` supported from plugin fire (best-effort);
  editor app-lock device-credential gate uses Activity-scoped ViewModel
  (rotation keeps unlocked, process death re-requires auth, loading/insecure/
  cancel fail closed, no rule names before unlock); incoming bypass reset and
  fresh bypass confirmation; accessible selectable/toggleable semantics.
- **Config import interaction:** import forces
  `automationPluginsEnabled=false` and clears stored plugin approvals on
  success; warning `ConfigArchiveUi.AUTOMATION_PLUGINS_IMPORT_RESET_WARNING`
  emitted by production merge path/`applyImportedConfigWithWarnings` (direct
  `applyImportedConfig` state-only; core `ConfigArchive` APIs unsanitized
  outside UI wrapper); approval clear is best-effort outside the atomic
  import transaction (SharedPreferences apply).
- **Files:** new `automation/AutomationRuntime.kt`, `AutomationReceiver.kt`,
  `AutomationPluginFireReceiver.kt`, `AutomationPluginActivity.kt`,
  `AutomationReceiverSupport.kt`, `AutomationPluginApprovals.kt`,
  `AutomationAuditRateLimiter.kt`, `AutomationPluginSupport.kt`,
  `AutomationPluginGateViewModel.kt`, `ui/AutomationUi.kt`; changed
  `AndroidManifest.xml`, `MainActivity.kt`, `automation/AutomationPlugin.kt`,
  `automation/AutomationSecurity.kt`, `data/Models.kt`, `data/StateCodec.kt`,
  `data/Store.kt`, `sync/TransferControl.kt`, `ui/App.kt`,
  `ui/ConfigArchiveUi.kt`, `ui/SyncViewModel.kt`, `ui/TransferUi.kt`,
  `worker/SyncScheduler.kt`, `worker/SyncWorker.kt`.
- **Tests / limits:** main live-rclone on `2aaee30` passed
  (`/tmp/opencode/v07-phase6-live.log`, `EXIT:0`): **1234 total = 1233 passed
  + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 62 suites**; fix2
  worktree equivalent `/tmp/opencode/wt/v07-automation-runtime-fix2` **1234
  total = 1229 passed + 5 skipped, 62 suites**; +26 tests/+1 suite vs Phase 5
  1208/61 (new `AutomationRuntimeTest` 25; changed `ConfigArchiveUiTest`
  21→22; `RulesAndWorkerTest` 44 unchanged count with automation busy/
  failure assertions); lint debug+release clean (6 pre-existing hints);
  debug+androidTest APKs built. Review final delta no P0/P1 (P0 async
  receiver setResult after goAsync crash + P1s fixed `c077603`; P1 chain drop
  + P2s fixed `74e8499`; P2 notes 5s enqueue timeout-but-runs audit caveat,
  import warning direct/merge nuance, approval clear outside transaction/
  shared prefs apply, no app queue cap/UUID names, pure-helper-only Android
  wiring tests; `REVIEW.md` §26). Limits: pre-Android14 sender package
  unresolved (manifest signature permission control); signature permission
  only protects same-signer/privileged/granted callers; plugin opt-in replay/
  bypass model; process-local denial cooldown; deep-link saved-state only;
  no app queue cap; OPEN_RULE launch restrictions; audit entries unattributed
  `ruleId=null`; no Android/Compose/WorkManager instrumentation tests.

## R16. v0.7 Phase 7 MediaStore camera backup source/template and release checklist (AUTO-09 / QA-07)

- **Status:** AUTO-09 **Done-with-limits** (MediaStore camera backup source +
  `camera_backup` template + fixes) and QA-07 **Done-with-limits/Partial**
  (`scripts/release-check.sh` + `scripts/release-check-test.sh` + manual
  `.github/workflows/release-check.yml`) merged locally at `81f8535` on Phase 6
  docs `e83ac33`; branch `feature/v1-webdav-sync` 7 ahead at the time; docs
  dirty pending commit/push/CI then; at that historical stage version was
  `0.6.0`/9; later released in v0.7.0 (2026-12-31 at `fb1a215`).
- **AUTO-09 source/model:** `MediaStoreSource` enum `IMAGES`/`VIDEOS`/
  `IMAGES_AND_VIDEOS` with sentinels `mediastore://images`/`videos`/
  `images-videos`; `FolderRule.mediaStoreSource?` + `mediaStoreDedupeByHash=true`;
  `StateCodec` normalizes corrupt/legacy values and fails closed on invalid
  sentinels; `ConfigArchive` rejects invalid source/sentinel; `RuleIdentity`
  includes source (source change clears records) but not dedupe; `RuleOverlap`
  handles shared media overlays.
- **Layout / permissions / composite FS (`sync/MediaStoreFs.kt`,
  `sync/LocalFs.kt`):** pure `MediaStoreLayout` API 29 `RELATIVE_PATH`/legacy
  `DATA` rejecting empty segments, MIME/source filtering, Unicode/safe
  segments, deterministic dir/file collision disambiguation, duplicate display
  names `name (id).ext`, per-collection cap+1 overflow clear error (50k per
  collection, no silent truncation/starvation), mutation-invalidated cached
  listing, permission check before cache. `AndroidLocalFs` composite routes
  `mediastore://` and `content://media/...` to `MediaStoreLocalFs` else SAF.
  Manifest permissions `READ_MEDIA_IMAGES`, `READ_MEDIA_VIDEO`,
  `READ_MEDIA_VISUAL_USER_SELECTED` and `READ_EXTERNAL_STORAGE` maxSdk 32 (no
  write/manage storage). Android 14 partial media selection is unsupported for
  sync: fail-closed clear IOException + UI full-access/settings guidance
  (never treated as full access); runtime `RequestMultiplePermissions`
  includes `VISUAL_USER_SELECTED`, with permission status refresh/deny
  guidance/app-settings button; rule savable without permission, sync fails
  clearly.
- **Writes/renames/deletes/expiry:** exact MIME from target extension (PNG
  `image/png`, MP4 `video/mp4`, unknown rejected — no JPEG coercion), correct
  Images/Videos collection, `IS_PENDING` set/cleared/cleanup, allowed
  top-level dirs (DCIM/Pictures/Movies/Download) validation, virtual root
  create fail-closed, rename collision/MIME/`RELATIVE_PATH`/cross-collection
  rejection; `RecoverableSecurityException`/ownership failures mapped to
  distinct clear messages (consent flow not implemented; fails safely; delete
  no throw from API); API<29 writes/downloads fail with distinct Android 10+/
  upload-only/SAF guidance and no `WRITE_EXTERNAL_STORAGE`; expiry per-item
  guards (`single()`/delete failures log error/protect record/continue/count
  failures so completed records merge); MediaStore expiry conservatively
  skipped while any other enabled rule exists (SAF↔MediaStore overlap not
  auto-detected).
- **Hash dedupe/template/UI:** after filters before planning, keeps
  lexicographically smallest relative path, logs count/example, unreadable
  unique via null sentinel (avoids same-run rehash/re-read), existing
  unchanged records reuse persisted `localHash` on path+strict size+mtime
  match, computed hashes persist; skipped duplicate paths kept in local
  presence maps, all planned actions/expiry/conflicts suppressed, records
  inert/protected not tombstoned/pruned/migrated/baseline-refreshed (safe
  TWO_WAY+propagateDeletions/UPLOAD_ONLY/toggle); local-within-run only/no
  cross-run or remote hash dedupe/extra read cost/first run/changed cost,
  disable per rule. `camera_backup` template upload-only photos+videos temp
  exclusions dedupe on clears deleteAfterDays/propagateDeletions/
  propagateEdits/verifyContents/conflict copies; SAF templates clear source;
  destructive MediaStore warnings + API<29 warning; source selector UI/cards/
  inspector labels/dedupe switch.
- **QA-07 release checklist:** executable bash `scripts/release-check.sh`
  (1305 lines) with flags `--help`, `--tag`, `--apk`, `--root`, `--report`,
  `--expected-cn`, `--skip-gradle`, `--skip-build`, `--skip-live`,
  `--skip-apk`, `--skip-docs-version`, `--allow-unreleased`, `--ambient-env`/
  `--no-project-env`/`RELEASE_CHECK_AMBIENT_ENV=1`; `scripts/release-check-test.sh`
  (**220 assertions** after post-release QA-07 hotfix `81ccd57`; 172 at Phase 7;
  stub binaries); manual `.github/workflows/release-check.yml`
  `workflow_dispatch` (`--ambient-env --skip-live --skip-apk`, uploads report).
  Post-release hotfix `81ccd57` (`scripts/release-check.sh` 1422 lines):
  apksigner parser accepts both legacy `Signer #N` and v2/v3 `Vx.y Signer:`
  output, dedupes mixed output, requires every signer CN to match
  `--expected-cn`/`RELEASE_CHECK_EXPECTED_CN`, ignores SHA-1/MD5 digest lines,
  and passes the real v0.7.0 APK V3-only output; hotfix CI `52927249026`
  green.
  Checks clean git tracked/untracked (non-git WARN), comment/quote-aware
  versionName/versionCode parser, tag==v+versionName/current HEAD tag,
  CHANGELOG non-empty version section, docs freshness README/PLAN/HANDOFF/
  TESTING mention version (overrides), Gradle ambient preferred/validated or
  `env.sh` source with rollback on failure, tasks unit/lintDebug/lintRelease/
  assembleDebug/androidTest plus assembleRelease only when release signing
  non-blank env/properties configured and no `--apk`, test XML totals/
  failures/errors/skipped, optional live rclone matrix readiness `curl --fail`
  200/207 timeouts diagnostics free port/start/stop TERM→KILL bounded trap
  cleanup/auth, APK discovery/`--apk`, latest build-tools apksigner portable
  numeric selection/CN `WebDAV Sync` env override/print every signer cert
  SHA256 (V3/legacy formats), APK
  SHA256 + `SHA256SUMS` filename+hash binding, atomic report, secrets never
  printed, no commit/push/tag/sign/publish manual owner release gate.
  Limits: self-tests stub binaries no real GH Actions/Gradle run, checksum
  filename alias `app-release.apk` allowed for renamed APK, rollback only five
  `env.sh` vars/PATH, readiness diagnostics lacks rclone log, parser no nested
  block comments/triple quotes, ambient requires `JAVA_HOME`/java +
  `ANDROID_HOME` with build-tools `aapt2` and any set `WEBDAV_AAPT2_OVERRIDE`
  valid, workflow skips live/APK signing.
- **Files/tests/reviews:** new main files `sync/MediaStoreFs.kt`,
  `scripts/release-check.sh`, `scripts/release-check-test.sh`,
  `.github/workflows/release-check.yml`; changed `AndroidManifest.xml`,
  `data/Models.kt`, `data/StateCodec.kt`, `sync/ConfigArchive.kt`,
  `sync/LocalFs.kt`, `sync/RuleOverlap.kt`, `sync/Safety.kt`,
  `sync/SyncEngine.kt`, `ui/App.kt`, `ui/RuleTemplatesUi.kt`. Worktree fix2
  `/tmp/opencode/wt/v07-media-fix2` XML: **1272 total = 1267 passed + 5
  `LiveWebDavTest` skipped, 0 failures/errors, 63 suites**; main combined
  live-rclone verification on `81f8535` passed (`/tmp/opencode/v07-phase7-live2.log`,
  `EXIT:0`): 1272 total = 1271 passed + 1 rclone skip, 0 failures/errors,
  63 suites. +38 tests/+1 suite vs
  Phase 6 1234/62: new `MediaStoreLayoutTest` 14; changed
  `WebDavUrlAndCodecTest` 23→27, `ConfigArchiveTest` 41→42,
  `AutomationRuntimeTest` 25 unchanged count with MediaStore manifest-permission assertions,
  `RuleTemplatesUiTest` 8→12, `SafetyTest` 19→21, `EngineSafetyTest` 20→33;
  feature +22/+1 (1256), fix `0205de4` +14 (1270), fix2 `81f8535` +2 (1272);
  QA self-tests 172 assertions at Phase 7 (220 after hotfix `81ccd57`); lint
  debug+release clean (6 pre-existing hints); debug+androidTest APKs built. QA
  reviews found P1 host-specific
  env.sh breaking GH workflow + P2s fixed `ab57250`, delta no P0/P1
  (`REVIEW.md` §27); Media reviews found no P0, P1s (dedupe skipped locals/
  records, Android 14 partial access, RecoverableSecurityException/expiry
  uncaught, MIME/collection corruption/API 26–28 writes, template claim
  mismatch, dedupe perf) + P2s fixed `0205de4`, delta no P0/P1 (P2 expiry
  single edge/unreadable dedupe re-read fixed `81f8535`; instrumentation gap;
  `REVIEW.md` §28).

## R17. v0.7 Phase 8 polish: certificate expiry warnings and capability report copy/share UI (SEC-05 / UX-06 / DAV-01)

- **Status:** SEC-05 **Done-with-limits**, UX-06 **Done-with-limits**, DAV-01
  **Partial** updated; merged at `b6c80b1` on Phase 7 docs `255d73f`
  (feature `20d9ed6`, merge `b6c80b1`); **released in v0.7.0 on 2026-12-31 at
  `fb1a215`** (tag `v0.7.0`; version `0.7.0`/10; GitHub Release
  published/verified; release workflow `52925532793` success; main CI on
  `fb1a215` green `52923520195`; post-release QA-07 parser hotfix `81ccd57`
  on `origin/main`, CI green `52927249026`; docs follow-up pending commit);
  worktree polish `/tmp/opencode/wt/v07-polish` XML **1279 total = 1274 passed
  + 5 live skipped, 0 failures/errors, 64 suites**; main combined live-rclone
  verification on `b6c80b1` passed (`/tmp/opencode/v07-phase8-live.log`, `EXIT:0`): 1279 total = 1278
  passed + 1 rclone skip, 64 suites; +7 tests/+1 suite vs Phase 7 1272/63;
  2 specialist reviews no P0/P1 (`REVIEW.md` §29).
- **Certificate expiry warnings (`ui/CertExpiryUi.kt`, `ui/App.kt`,
  `ui/ServerSettingsUi.kt`):** pure X.509 expiry helpers parse PEM/DER/bare
  Base64/PKCS#12 client chains through existing TLS helpers/fixtures with an
  injected clock, configurable 30-day default threshold, statuses
  OK/EXPIRING_SOON(days)/EXPIRED/UNPARSEABLE/UNKNOWN, leaf selection for
  chains, earliest expiry for custom CA bundles, ceil-day/boundary/overflow
  guards, malformed/blank never throws, warning strings carry only safe labels
  and local dates. Server settings TLS section shows informational
  (non-save-blocking) warnings for custom CA bundles and client cert chains
  after off-main decrypt/validation; server cards show an async off-main
  custom CA warning (no client cert there). Rotation remains manual via
  existing import/replace/remove; pinned SHA-256 fingerprint only reports
  UNKNOWN (no warning).
- **Capability report copy/share UI (`ui/App.kt`, `ui/ServerSettingsUi.kt`):**
  `CapabilityReportDialog` Copy/Share buttons use sanitized
  `capabilityReportClipboardText`/`capabilityReportShareText` builders
  (allowlisted structured output, no URLs/credentials/server free text,
  Unicode/surrogate/caps), hidden when no report exists; clipboard/
  `ACTION_SEND` chooser with `runCatching` and `FLAG_ACTIVITY_NEW_TASK` only
  when no Activity; share-failure clipboard fallback + inline accessible
  `liveRegion` feedback/error color; FlowRow labels/descriptions and pure
  `ServerSettingsUi.capabilityReportActionUi`/feedback helpers. DAV-01
  copy/share UI limitation removed (deep probe/partial PUT/digest/
  sync-collection advertised-only/no REPORT trial remain).
- **Limits/P2:** pinned cert fingerprint expiry UNKNOWN/no warning; no push
  notification/automated rotation; EXPIRING_SOON warning uses error red
  styling; stale CA warning lingers briefly when same profile CA changes
  (no session cache; LazyColumn cards reparse on dispose/re-enter);
  `CertExpiryUi` direct huge-input size cap applied after trim/isBlank (App
  paths bounded); share-failure clipboard fallback marked error color; no
  Compose/device instrumentation tests for warnings/clipboard/share chooser/
  Activity-context flag/liveRegion feedback; P2 notes `REVIEW.md` §29.
- **Files/tests:** new main `ui/CertExpiryUi.kt`, new test
  `CertExpiryUiTest.kt` (6); changed `ui/App.kt`, `ui/ServerSettingsUi.kt`,
  `ServerSettingsUiHelpersTest.kt` (12→13). Worktree polish XML 1279 total =
  1274 passed + 5 skipped, 64 suites; main combined live-rclone verification on
  `b6c80b1` passed (`/tmp/opencode/v07-phase8-live.log`, `EXIT:0`): 1279 total = 1278 passed + 1 rclone skip, 0 failures/errors, 64 suites; lint debug+release clean (6 pre-existing hints); debug +
  androidTest APKs built.

## R18. v0.8 Phase 1: quota preflight, checksum verification, server presets/fallbacks, performance harness and fuzz/property tests (DAV-08 / DAV-09 / DAV-13 / ARCH-07 / QA-04)

- **Status:** **DAV-08 Done-with-limits/Partial**, **DAV-09 Done-with-limits/Partial**, **DAV-13 Partial/Done-with-limits**, **ARCH-07 Done-with-limits/Partial**, **QA-04 Done-with-limits/Partial**; merged locally at `c88a7b9` on post-release docs `7017f67` (branch `feature/v1-webdav-sync`, 4 ahead of `origin/main`, no local `main`; docs pending commit/push/CI; **unreleased**, version remains `0.7.0`/10, `v0.8.0` pending owner). Commits: `73097dc` ARCH-07/QA-04 tests/scripts (`feat/v08-perf-fuzz`), `1515a11` DAV-08/09/13 feature (`feat/v08-dav`), `56aae78` DAV review fixes (`feat/v08-dav-fix`), merge `c88a7b9` (DAV onto `73097dc`). **Main combined live-rclone verification on `c88a7b9` passed** (`/tmp/opencode/v08-phase1-live.log`, `EXIT:0`): **1347 total = 1346 passed + 1 rclone skip, 0 failures/errors, 68 suites**; lint clean (6 hints); debug+androidTest APKs built. Worktree equivalents: `/tmp/opencode/wt/v08-perf-fuzz` 1295 total (1290 passed + 5 skipped, 66 suites), `/tmp/opencode/wt/v08-dav-fix` 1331 total (1326 passed + 5 skipped, 66 suites). +68 tests/+4 suites vs v0.7.0 baseline 1279/64: new `PerformanceHarnessTest` 9, `FuzzPropertyTest` 7, `QuotaAndChecksumTest` 33, `ServerPresetsTest` 11; changed `ConfigArchiveTest` 42→43, `PropfindParserTest` 19→20, `ServerSettingsUiHelpersTest` 13→14, `WebDavClientTest` 72→74, `WebDavUrlAndCodecTest` 27→30. Reviews complete no P0/P1 (`REVIEW.md` §§30–31).
- **Quota display/preflight (`sync/Quota.kt`, `sync/WebDavClient.kt`, `sync/SyncEngine.kt`, `ui/ServerSettingsUi.kt`, `ui/App.kt`, `worker/NotificationContent.kt`, `worker/SyncWorker.kt`):** `QuotaResult`/`QuotaPreflight` model, IEC formatting, used %, validation/overflow guards; `uploadWireBytes` matches WDS3/WDS4 padded encrypted wire sizes for uploads, replaces and conflict copies; late-conflict lazy quota budget/fail-open note. `WebDavClient.fetchQuota` performs a non-mutating Depth-0 root quota-only PROPFIND with structured unsupported/malformed/HTTP/network result, cancellation propagation, interrupted mapping and redirect diagnosis. Engine preflights once per rule when uploads/replace/conflict copies are planned and persisted `quotaSupported != false`; blocks all planned uploads/replace/conflict-copy uploads before MKCOL/transfer when remaining < planned wire bytes, records/protects paths, downloads/deletes continue, counts actual `quotaBlockedUploads`, emits exact message; unknown/unsupported/fetch error/unknown size fail open with note (known lower-bound overflow blocks); remaining budget decremented by actual `remoteSize`. Worker quota-only failures are immediate FAILURE vs mixed bounded retry; quota-specific notification remediation hint + privacy-safe worker log hint. UI quota lines (IEC/% cards/form/report/share) labeled `reported at last connection test`.
- **Checksum verification (`sync/Checksum.kt`, `sync/PropfindParser.kt`, `sync/WebDavClient.kt`, `sync/SyncEngine.kt`, `sync/Planner.kt`, `data/Models.kt`, `data/StateCodec.kt`, `sync/ConfigArchive.kt`):** strict `getcontentmd5` hex/base64 MD5 and RFC 3230 `Digest` header parsing (comma lists/base64/hex/aliases/unknown/malformed/oversize caps), generic `checksum` `alg=digest` (digest XML alias parsed not requested), strongest algorithm SHA-512 > SHA-256 > MD5, constant-time compare, streaming helpers and cached/reset `DigestSet` for replays. `Want-Digest: sha-256,md5` on GET/PUT/HEAD; PropfindParser requests `getcontentmd5` + `checksum`, parses `getcontentmd5`/`checksum`/`digest`, malformed ignore note; `RemoteEntry` checksum optional; client checksum-aware GET/PUT/HEAD/Range/Full/Partial/Head/GetResponse/PutResult hooks preserving legacy APIs and `RemoteApi` defaults. Engine verifies downloads listing + Full GET response `Digest` over raw wire bytes before decrypt/promote (ciphertext for encrypted); mismatch discards temp/protects record/old local untouched/no record. Mismatch persists `SyncedFileRecord.integrityMismatch=true` marker (StateCodec/ConfigArchive legacy default false) so next run never silently BASELINEs/accepts corrupt remote: Planner treats marked both/remote-only paths as conflict, local-only re-upload when allowed, no local deletion; engine never conflict-copies/restores corrupt remote for marked paths; explicit KEEP_LOCAL/KEEP_REMOTE resolution exits safely; verified transfer replaces marker cleanly. Upload verifies PUT response checksum over actual wire bytes including encrypted/spooled/replayed digest-auth/417; ambiguous recovery HEAD checksum when present; mismatch fails safe/no record. 206 partial response `Digest` documented ignored (range-only) while listing checksum still applies.
- **Server presets/fallbacks (`sync/ServerPresets.kt`, `data/Models.kt`, `data/StateCodec.kt`, `sync/ConfigArchive.kt`, `sync/SyncEngine.kt`, `ui/ServerSettingsUi.kt`, `ui/App.kt`):** `STANDARD`/`LEGACY_WEAK_ETAG`/`HTTP1_CONSERVATIVE`/`LEGACY_COMPAT`/`NO_DEPTH0_STAT` explicit field-only apply preserving other fields; exact changes/risk/resulting active limits/retained-risk notes; detect exact/custom mismatch; recommendations filter active/no-op/healthy/unknown and never auto-apply. New `ServerProfile` fields `allowWeakServerEtags=false`/`disableDepth0Stat=false` with StateCodec/ConfigArchive strict/legacy defaults; corrupt non-boolean fails profile decode. Engine effective weak = rule OR profile; `disableDepth0Stat` skips post-upload stat baseline and fails closed pre-mutation stat replace/delete/conflict unless weak compat on; same-size remote edit risk window before next listing documented/tested. UI preset selector scrollable confirmation dialog exact changes/resulting active limits/risk, apply recommended only if report suggests + confirmation targeting next applicable preset, active preset/limits shown form/cards/report hints.
- **Performance harness + fuzz/property (`PerformanceHarnessTest` 9, `FuzzPropertyTest` 7, executable `scripts/perf-harness.sh`):** 9 deterministic benchmarks (10k/100k planner, encrypted conflict-heavy, 50k filters, 10k-entry XML, 16 MiB streaming hash, 10k Unicode URLs/paths, 5k URL normalization, 10k StateCodec) with generous ~6 s thresholds/`PERF` markers (main XML 3.081 s; full report suite_time 2.525 s; markers 55–769 ms against 10–15 s ceilings); script flags `--quick`, `--report`, `--root`, `--ambient-env`/`--no-project-env`, `--help`, extracts timings/report without secrets. 7 deterministic seeded fuzz/property tests (filter, Planner invariants across modes/encrypted/tombstones/filters, hostile XML depth/node caps, URL/path roundtrip/no-double-encode, StateCodec corrupt JSON, pre-KDF ConfigArchive headers, LogRedaction secret leak; main XML 1.876 s).
- **Limits/P2:** quota — no Depth-1 fallback, no cross-rule cache, no periodic refresh/stale race, 206 Digest ignored, no rollback of corrupt remote object; checksum — no vendor Nextcloud/ownCloud props, capability fields stay unknown, legacy APIs unchanged, corrupt remote not auto-deleted, streaming verify cancellation limit, marker requires explicit resolution/transfer; presets — no silent fallback, no rule rewriting, no Compose instrumentation tests, same-size remote edit window before next listing when stat disabled; performance/fuzz — XML parsing formatter-sensitive, report write non-atomic, no self-tests for some script flags, no PBKDF2 benchmark/fuzz, wall-clock fuzz assertion, reference oracle shares filter methods, remaining fuzz surfaces not covered. Reviews: perf/fuzz 1 review no P0/P1 (P2 notes above); DAV-08/09/13 3 specialist reviews no P0, P1s (upload checksum mismatch lost next-run BASELINE silent acceptance; encrypted/padded quota undercount) + P2s fixed `56aae78`; delta verification complete no P0/P1 (P2 note double late-quota skip note; `REVIEW.md` §§30–31).
- **Files/tests:** new main `sync/Quota.kt`, `sync/Checksum.kt`, `sync/ServerPresets.kt`, `scripts/perf-harness.sh`; changed `data/Models.kt`, `data/StateCodec.kt`, `sync/ConfigArchive.kt`, `sync/Planner.kt`, `sync/PropfindParser.kt`, `sync/SyncEngine.kt`, `sync/WebDavClient.kt`, `ui/App.kt`, `ui/ServerSettingsUi.kt`, `worker/NotificationContent.kt`, `worker/SyncWorker.kt`; new tests `PerformanceHarnessTest` 9, `FuzzPropertyTest` 7, `QuotaAndChecksumTest` 33, `ServerPresetsTest` 11; changed tests `ConfigArchiveTest` 42→43, `PropfindParserTest` 19→20, `ServerSettingsUiHelpersTest` 13→14, `WebDavClientTest` 72→74, `WebDavUrlAndCodecTest` 27→30 and `EngineTestSupport.kt`.

## R19. v0.8 Phase 8b: per-profile and per-rule bandwidth limits (XFER-04)

- **Status:** **XFER-04 Done-with-limits/Partial**; merged locally at `8ab3752` on Phase 1 docs/PR `7781f62` (branch `feature/v1-webdav-sync`, 3 ahead of `origin/main`, no local `main`; docs pending commit/push/CI; **unreleased**, version remains `0.7.0`/10, `v0.8.0` pending owner). Commits since `7781f62`: `5f65bbe` feature (`feat/v08-bandwidth`), `3fad070` review fixes (`feat/v08-bandwidth-fix`), merge `8ab3752`. **Main combined live-rclone verification on `8ab3752` passed** (`/tmp/opencode/v08-bandwidth-live.log`, `EXIT:0`): **1402 total = 1401 passed + 1 rclone skip, 0 failures/errors, 70 suites**; lint debug+release clean (6 pre-existing hints); debug+androidTest APKs built. Worktree `/tmp/opencode/wt/v08-bandwidth-fix` XML: **1402 total = 1397 passed + 5 `LiveWebDavTest` skipped, 70 suites**. +55 tests/+2 suites vs Phase 1 `7781f62` 1347/68: new `BandwidthTest` 33, `BandwidthUiTest` 5; changed `ConfigArchiveTest` 43→44, `RulesAndWorkerTest` 44→46 (+2; Phase 1 doc count 45 corrected to actual base 44), `WebDavClientTest` 74→86, `WebDavUrlAndCodecTest` 30→32. Reviews: 3 specialist reviews (safety, implementation, tests/docs) no P0; P1 production pause/cancel did not interrupt bandwidth waits + P2s fixed `3fad070`; **delta verification complete: no P0/P1, all P1/P2 closed**; one P2 doc-only note `sync/Bandwidth.kt:45` KDoc “test-only” `cancelled` predicate vs production download hard-cancel `WebDavClient.kt:227` (`REVIEW.md` §32).
- **Settings/model/codec:** units **KiB/s (1024 B/s)**; `0` = unlimited; valid range **0..1_000_000**. `AppSettings` 4 global fields appended (`uploadLimitKiBps`, `downloadLimitKiBps`, `meteredUploadLimitKiBps`, `meteredDownloadLimitKiBps`, default 0); `FolderRule` 4 nullable overrides appended (`uploadLimitKiBps`/`downloadLimitKiBps`/`meteredUploadLimitKiBps`/`meteredDownloadLimitKiBps`, `null` = inherit global, explicit `0` = unlimited). `StateCodec`: settings invalid/negative/wrong-type → 0, above max clamp to max; rule invalid/out-of-range/string → null/inherit while explicit 0 preserved; corrupt settings blob retains existing fail-closed behavior. `ConfigArchive` strictly rejects out-of-range globals/rule overrides (null/0/max valid). `RuleIdentity.sameIdentity` excludes all bandwidth fields (edits never clear records). FormPreservation/templates preserve values.
- **Pure model/limiter/streams (`sync/Bandwidth.kt`):** pure `BandwidthLimits`/`Bandwidth.resolve` effective global vs per-rule + `meteredNetwork` (unmetered/Wi-Fi vs metered/mobile; conservative unknown/missing/disconnected → metered), validation/formatting/summaries, `BandwidthRuntime(released, cancelled, clock, sleep)`. Token-bucket `BandwidthLimiter`: burst `min(rate, 64 KiB)`, thread-safe aggregate reservation, injectable monotonic clock/sleep, ≤1 MiB chunking, ≤50 ms interrupt-aware sleep slices, unlimited no-op fast path, debt refund on aborted wait/throw/release (synchronized, no double refund), overflow-safe; one upload + one download limiter per WebDavClient / rule run shared across streams/transfers; predicates checked each slice. `ThrottledInputStream`/`ThrottledOutputStream` (+ Okio sources/sinks): `skip` paces skipped bytes, mark/reset delegates and re-paces on reset, `write` validates off/len/overflow bounds before sleeping, len==0 no-op, close/flush/error propagation.
- **Throttled scope and composition:** only PUT request bodies and GET/Range response bodies are throttled (wire bytes including encrypted ciphertext); control requests/headers/probes/stat/quota picker connection-test/MKCOL/DELETE/COPY/MOVE/PROPFIND are never throttled; composes with progress/checksum/DigestSet/quota/safety.
- **Pause/cancel wiring (P1 fix):** engine wires `TransferControl` pause/cancel to cooperative **release** and coroutine-job cancellation to hard-cancel+release; **uploads never abort mid-PUT** (pause/cancel releases pacing so current PUT finishes intact at link speed; engine stops at next safe file boundary; no partial remote overwrite); **downloads** release pacing and finish quickly with clean temp/resume state, worker cancellation hard-aborts waits with existing temp/resume cleanup; in-flight file still transfers remaining bytes at full link speed on pause/cancel (bounded by network, not cap); limiter checks every ≤50 ms slice; production `RemoteFactory`→factory→`WebDavClientConfig`→`WebDavClient` passes real runtime (not defaults); `resolveConflicts` metered wired from UI (`SyncViewModel.currentNetworkMetered`/pure `networkMeteredFromState`). Metered detection: worker live active-network snapshot with conservative metered fallback; manual sync writes `KEY_METERED_NETWORK` input hint fallback; pure `resolveMeteredNetwork` precedence; network profile sampled once per run (mid-run Wi-Fi→mobile handoff keeps sampled limits until next run, documented). Corrupt persisted bandwidth values fail open to unlimited/inherit (documented).
- **UI:** Settings “Bandwidth limits” card 4 validated KiB/s fields (0 unlimited) with help explaining body-only transfers, shared per-run limits, schedules/conditions gate runs (no separate bandwidth schedule/window); FolderForm per-rule override toggle/fields blank=inherit/0=unlimited/global defaults shown/validation/preview; effective summaries/review/conditions card chip/inspector; `ui/BandwidthUi.kt` pure helpers + tests; no Compose instrumentation.
- **Limits:** no cross-rule concurrency (rules sequential), fresh limiters per rule run, pause/cancel upload finish-at-link-speed residual, sampled-once network profile, corrupt values fail open, no separate bandwidth schedule/window, no Compose/device instrumentation tests; test gaps closed per fix agent (worker hint precedence, VM helper, factory→client integration, injected cancel predicate, encrypted/quota/checksum composition, 206 shared limiter, control bypasses stat/probe/quota/MOVE/COPY); P2 doc-only KDoc `test-only` note (`sync/Bandwidth.kt:45`). **Files:** new `sync/Bandwidth.kt`, `ui/BandwidthUi.kt`; changed `data/Models.kt`, `data/StateCodec.kt`, `sync/ConfigArchive.kt`, `sync/WebDavClient.kt`, `sync/WebDavClientConfig.kt`, `sync/SyncEngine.kt`, `worker/SyncWorker.kt`, `ui/SyncViewModel.kt`, `ui/App.kt`; tests new `BandwidthTest` 33, `BandwidthUiTest` 5; changed `ConfigArchiveTest` 44, `RulesAndWorkerTest` 46, `WebDavClientTest` 86, `WebDavUrlAndCodecTest` 32. Review `REVIEW.md` §32.

## R20. v0.8 Phase 8c research and owner decisions (DAV-02 / DAV-07)

- **Status:** research completed 2026-12-31 IST (`/tmp/opencode/dav02-dav07-research.md`, 557 lines); implementation slices delivered in R21/R22. No owner decisions are claimed made.
- **Scope:** spec-grounded research with RFC 6578 (`REPORT sync-collection`, opaque `DAV:sync-token` URI, level `1` vs `infinite`, removed members top-level 404 without propstat, child 403 `supported-report`/`sync-traversal-supported`, initial sync no removals, 207 request-URI 507 truncation + partial token, top-level 507 `number-of-matches-within-limits`, 403 `valid-sync-token` fallback, duplicate URL prohibition, `ctag` not in RFC) and RFC 4918 (`LOCK`/`UNLOCK`/refresh, Coded-URL `Lock-Token`, Depth default infinity/only 0 or infinity, Timeout `Second-N`/`Infinite`, unmapped LOCK creates resource, existing LOCK 200, advisory locks §7.2, `If`/`If-Match`), citations/URLs, repository integration analysis, risk register, implementation sequencing and live rclone v1.76.1 findings (no REPORT support; non-compliant bare numeric lock tokens, 404 lockdiscovery, 201 on existing LOCK/PUT; no compliant Nextcloud/SabreDAV server available here).
- **Status update (v0.8 Phases 8k/8l/8o/8p/8s):** DAV-02 S1–S6 are now delivered (S3 store/persistence R31, S4 REPORT transport R32, S5 engine opt-in flow R35, S6 experimental UI/help/capability wording/live skip R36); DAV-07 L1 primitives R22 and L2 advisory capability layer R39 (`5c17762`) are delivered while engine locking remains research/deferred; owner decisions remain pending/documented below. S5 implemented the recorded technical recommendations: per-rule default-off `FolderRule.useSyncCollection` opt-in, token-first PROPFIND baseline then initial/incremental REPORT via S2, sanitized fallback note per run (no permanent auto-disable), any REPORT 404 triggers token-first full confirmation, fixed staleness defaults (24 h/50 reports/7 d token age), tokens/snapshots device-local and excluded from archive/log/share/diagnostics/help; DAV-07 L2 implemented persisted strict tri-state exclusive/shared write lock and lockdiscovery booleans, derived fail-closed `lockCoordinationSupported` (UNLOCK + exclusive write lock + lockdiscovery), sanitized advisory capability section/recommendations/share, root-only bounded XML isolation, one-time legacy PROPFIND body fallback without `<lockdiscovery/>`, no tokens/hrefs persisted, advisory-only notes/“not used by sync engine”, rclone noncompliance → coordination false; strictly reject bare/non-URI tokens and missing lockdiscovery (never relax `DavConditional`), if engine ever approved use file Depth-0 exclusive only (no shared/collection/root/unmapped locks), explicit Depth 0, keep `If-Match` + `If`, narrow 405/501/415 fallback only, abort on 423/412/409/auth/noncompliant/lost lock, UNLOCK in finally, no auto-retry LOCK, device-local/in-memory leases unless crash cleanup approved; keep `ctag` out of DAV-02; keep tokens/leases out of `ConfigArchive`/logs/share/diagnostics.
- **Owner decisions pending (not made):** **DAV-02** S6 experimental toggle visible per rule vs advanced/feature-flag placement, final wording/trust presentation, templates own switch vs preserve choice only, fallback notes beyond logs/notifications, live compliant server/Compose/device tests, capability advertised-not-verified/no automatic REPORT probe, default off preserves behavior (S5/S6 implemented technical recommendations for per-rule default-off opt-in, fallback note per run, 404 full confirmation, fixed staleness, token-first baseline, device-local tokens/snapshots, experimental UI/help/trust/sanitized capability wording/live skip); **DAV-07** L2 implemented the capability layer (R39) but engine go/no-go remains pending — only L1–L2 (advisory capability, no engine locks) vs fund engine L3–L5, and if engine: exclusive file Depth-0 only vs shared/collection locks, `Infinite` server timeout acceptance; non-compliant server policy — strict rejection vs relaxing token validation for compatibility (recommend strict); UI visibility for sync-collection runtime fallback and lock details beyond the current sanitized advisory booleans in report/share (report vs notifications/logs); engine lease persistence/crash cleanup choice; templates/opt-in exposure if engine locking is ever approved.
- **Acceptance/limits:** research doc exists with RFC citations, designs, risks and owner questions; S5 default-off opt-in engine flow (R35), S6 experimental UI/help/capability wording/live skip (R36), and DAV-07 L2 advisory capability layer (R39) are delivered; owner decisions remain pending on DAV-02 S6 exposure/help/trust/templates/fallback notes and DAV-07 engine coordination go/no-go/noncompliant policy/UI visibility/templates (L2 itself is implemented; engine locking is still not used).

## R21. v0.8 Phase 8c DAV-02 Slice 1: RFC 6578 sync-collection protocol primitives (Partial — S1 only; default unused)

- **Status:** **DAV-02 Partial — S1 protocol primitives only**; merged locally at `122dec4` on Phase 8b docs `f100017` (branch `feature/v1-webdav-sync`, 12 commits / 3 merges ahead of `origin/main`, no local `main`; docs pending commit/push/CI; **unreleased**, version remains `0.7.0`/10, `v0.8.0` pending owner). Commits: `d48e2ca` feature (`feat/v08-dav02-s1`), `0d83a02` review fixes (`feat/v08-dav02-s1-fix`), merge `9095908`. **Main combined live-rclone verification on `122dec4` passed** (`/tmp/opencode/v08-phase2-live.log`, `EXIT:0`): **1525 total = 1524 passed + 1 rclone skip, 0 failures/errors, 75 suites**; worktree DAV-02 S1 fix `0d83a02` 1450/71 (1445 passed + 5 skipped); `SyncCollectionTest` 48 (0.149 s); changed `DavConditionalTest` unrelated parity in R22; lint clean, debug+androidTest APKs built.
- **Delivered (`sync/SyncCollection.kt`, `SyncCollectionTest` 48):** `buildReportBody(syncToken, syncLevel, limit)` RFC 6578 §6.1 element order/DAV namespace/escaped opaque token/empty initial/`1|infinite`/optional `nresults` 1..100000/existing PROPFIND property set (`resourcetype, getcontentlength, getlastmodified, getetag, getcontentmd5, checksum`); constants `REPORT_METHOD`, `REPORT_DEPTH 0`, `CONTENT_TYPE`, caps matching parser/client; `SyncLevel` + `syncLevelFor(recursive)`; strict bounded namespace-aware `parse(xml, requestPath, expectedOrigin?, limits?, initialSync=false)` + InputStream overload → `SyncCollectionResponse`; changed `SyncCollectionEntry` (href/relativePath, size -1 unknown, raw+parsed lastModified, isCollection/isDirectory, etag, checksum, malformed/`propsUnavailable` semantics; all-404 propstat → changed entry `propsUnavailable=true`); report-only `SyncCollectionRemoved` top-level 404 with no propstat (no remote delete synthesis/descendant expansion); child 403 `supported-report`/`sync-traversal-supported` fallback; request-URI 507 truncation `truncated`/`complete`/`nextSyncToken`; duplicate/contradictory hierarchy rejection `CONTRADICTORY_HREF` (removed collection + changed member/descendant rejected; changed file + descendant allowed per RFC 6578 §3.5.1/3.5.2); `initialSync` removal rejection `INITIAL_SYNC_REMOVED_ENTRY` + `WRONG_NAMESPACE` fail-closed (token-only OK, non-DAV response ignored); same-origin absolute href + strict decoded href descendant validation; XML hardening/caps; token helpers `validateSyncToken`/`isValidSyncToken`/`syncTokensEqual` (constant-time approximate; validates both); status-gated error helpers `parseErrorBody`/`isTokenExpiredResponse`/`isLimitExceededResponse`/`classifyHttpError`; padded token/href rejected; negative size -1; `ctag` removed from DAV-02 wording (non-standard); intentional fail-closed strictness (multi-href responses, query/fragment hrefs, token `#`, padded token/href, non-declaration PIs rejected).
- **Limits/remaining S2–S6:** no `WebDavClient`/`RemoteApi` REPORT transport/retry idempotence/MockWebServer matrix (S4); no token/snapshot store/merge/reconciliation (S2/S3); no engine opt-in/fallback/safety wiring (S5); callers must pass origin + apply `SafetyPaths`/rule-root; removed collections reported only; no sync-token logging/redaction integration; parser cannot prove server completeness on initial reports (S2/S5 contract + periodic full reconciliation); owner decisions pending (R20). Intentionally strict shapes documented. Reviews: 3 specialist reviews no P0, P1s fixed `0d83a02`; delta verification no P0/P1 (P2 notes non-DAV responsedescription/stream initial-sync removal test gaps, expanded-name duplicate attrs via different prefixes, bounded hierarchy prefix allocation; `REVIEW.md` §33).
- **Files/tests:** new main `sync/SyncCollection.kt`; new test `SyncCollectionTest.kt` 48. Changed tests from this slice none (test file new); later metrics touched shared changed suites in R23.

## R22. Historical v0.8 Phase 8c DAV-07 L1: RFC 4918 LOCK/UNLOCK pure protocol primitives (Research — L1 delivered; L2 capability layer subsequently delivered in Phase 8s R39 at `5c17762`; engine locking still not used)

- **Status:** **DAV-07 Research — L1 pure primitives delivered**; merged locally at `122dec4` (same branch/base as R21; unreleased, version `0.7.0`/10, `v0.8.0` pending owner). Commits: `25f54bc` feature (`feat/v08-dav07-l1`), `c6302be` review fixes (`feat/v08-dav07-l1-fix`), `9a3d701` final fix, merge `910d62c`. **Main combined live-rclone verification on `122dec4` passed** (`/tmp/opencode/v08-phase2-live.log`, `EXIT:0`): **1525 total = 1524 passed + 1 rclone skip, 0 failures/errors, 75 suites**; worktree DAV-07 L1 fix `9a3d701` 1422/71 (1417 passed + 5 skipped); `DavLockTest` 19 (0.687 s), `DavConditionalTest` 5→6 (0.042 s); lint clean, debug+androidTest APKs built.
- **Delivered (`sync/DavLock.kt`, `DavLockTest` 19, `DavConditional.kt` parity):** pure RFC 4918 LOCK create/refresh + UNLOCK builders, strict XML escaping, explicit required `Depth` enum validation (infinity explicit-only warning; future engine must enforce Depth 0 file-only, never lock unmapped/root — unmapped LOCK creates empty resource), validated Timeout bounds (`Second-N` 1..2^32-1, case-insensitive ABNF; `Second-0` rejected documented stricter fail-safe), body-less refresh with `If: (<token>)`, strict `Lock-Token` Coded-URL; token validator parity with `DavConditional` absolute-URI + RFC 3986 percent-escape validation (both modules updated: malformed `%` escapes rejected); bounded namespace-aware parsers for `lockdiscovery`/`supportedlock`/`DAV:error` (String/InputStream; strict XML well-formedness, DTD/entity rejection, caps, linear text accumulation); bounded PROPFIND multistatus extraction `parseLockDiscoveryFromMultistatus`/`parseSupportedLockFromMultistatus`; strict error content models/`hrefsByCondition`/status mapping `expectedConditionsForHttpStatus`, non-standard `no-such-lock` ignored/documented; models `LockScope`/`LockDepth`/`LockType`/`LockTimeout`/`ActiveLock`/`LockDiscovery`/`SupportedLockInfo`, fail-closed capability helpers, timeout expiry/refresh-margin helpers; redacted `toString` for tokens. No behavior/capability/UI/storage change; not wired.
- **Limits/follow-ups:** L2 capability/state persistence (`ServerCapabilities` scopes/`lockDiscoverySupported`, opt-in rule flag/lease codec/archive) deferred at L1 and **subsequently delivered in Phase 8s R39** (strict tri-state lock booleans/derived coordination/probe fallback/UI advisory; no rule opt-in/lease codec/engine locking); L3+ WebDavClient/RemoteApi methods/retry/status mapping/engine lock coordination deferred/research; recommendation research/defer engine locking (live rclone v1.76.1 LOCK non-compliant bare numeric tokens/404 lockdiscovery/201 existing LOCK — strict rejection; locks advisory RFC 4918 §7.2; keep strict `DavConditional`; file Depth 0 exclusive only if ever wired; keep `If-Match`; narrow 405/501/415 fallback only; abort on 423/412/409/auth/noncompliant/lost; UNLOCK finally; no auto-retry LOCK); multistatus matching exact validated href equality no normalization/trailing-slash equivalence. Owner decisions pending (R20). Reviews: 3 specialist reviews no P0, P1 quadratic XML text accumulation + P2s fixed `c6302be`; delta P1 href percent escapes/status line leniency fixed `9a3d701`; quick delta no P0/P1 (P2 `%Z` test gap only; `REVIEW.md` §34).
- **Files/tests:** new main `sync/DavLock.kt`; changed `sync/DavConditional.kt`; new test `DavLockTest.kt` 19; changed `DavConditionalTest.kt` 5→6.

## R23. v0.8 Phase 8c XFER-09 transfer diagnostics + ARCH-08 local sync metrics/history (Done-with-limits/Partial)

- **Status:** **XFER-09 Done-with-limits/Partial** and **ARCH-08 Done-with-limits/Partial**; merged locally at `122dec4` (same branch/base as R21; unreleased, version remains `0.7.0`/10, `v0.8.0` pending owner). Commits: `25cde1e` feature (`feat/v08-metrics`), `42c7118` review fixes (`feat/v08-metrics-fix`), `4294241` remoteSize invariant fix, `43b59f2` tests, merge `122dec4`. **Main combined live-rclone verification on `122dec4` passed** (`/tmp/opencode/v08-phase2-live.log`, `EXIT:0`): **1525 total = 1524 passed + 1 rclone skip, 0 failures/errors, 75 suites**; worktree metrics fix final `43b59f2` 1457/73 (1452 passed + 5 skipped); `TransferDiagnosticsTest` 8 (0.003 s), `SyncMetricsTest` 30 (1.216 s), `StoreObservabilityTest` 3 (0.424 s); changed suites `ConfigArchiveTest` 44→46 (53.041 s), `DebugBundleExportTest` 10→11 (1.444 s), `DiagnosticsBundleTest` 22→25 (2.879 s), `LogRedactionTest` 58→60 (7.533 s), `SecurityUiTest` 13→14 (0.059 s), `WebDavTransportAndStatusTest` 22→25 (1.512 s), `WebDavUrlAndCodecTest` 32→34 (0.038 s), support `EngineTestSupport.kt`; lint clean, debug+androidTest APKs built. Local-only, no telemetry/network/permissions.
- **XFER-09 (`sync/TransferDiagnostics.kt`, engine/client/models/state/bundle/redaction/UI):** stable error classes/status mapping (401/403/404/408/409/412/413/423/424/429/507/5xx/network/TLS/checksum/protocol/cancel/IO), safe labels, deterministic `formatEntry`/`formatSummary`, bounded collector; per-transfer entries local-only logical relative path + structured fields (timestamp, ruleId?, direction, localBytes/wireBytes, durationMs, attempts/retries, outcome, errorClass/statusCode, checksumVerified/quotaBlocked/resumeUsed/ambiguousUpload/ambiguousRecovery/encrypted; no raw exception prose/URLs/credentials/server bodies); caps 50/run + 100 global, `diagnosticsOmitted` counts per-run + global evictions (except batches without any history metric documented limitation), logs stay capped 200; engine injectable monotonic clock; retries via `RemoteApi.requestRetryCount` default 0 + WebDavClient interceptor/417/Digest-auth replay/engine range retries (OkHttp-internal transparent retries uncounted documented); ambiguous PUT recovery separate flag; plaintext vs wire bytes (encrypted unknown `-1`, plain unknown plaintext); failed-attempt bytes excluded; new safe messages 408/412/500/502/504; debug bundle optional `transferDiagnostics`/`runHistory`/`metricsSummary` redacted NONE/PATHS/STRICT, normalized before dictionary, staged 128 KiB cap, legacy/empty shape unchanged via SecurityUi null summary + zero-summary omission; `LogRedaction.redactDiagnostics`/`redactDiagnostic`/`redactRuleId` chunked + surrogate-safe caps.
- **ARCH-08 (`sync/SyncMetrics.kt`, models/StateCodec/Store/UI):** run-history models/aggregation/retention 50 runs, overflow-safe totals, IEC bytes + duration formatting, per-rule summaries/history rows, bounded normalize caps (path 512/ruleId 128/enum 64/control strip/surrogate-safe truncation); `AppState.transferDiagnostics`/`runMetrics` persisted via StateCodec+Store keys `transfer_diagnostics_json`/`run_metrics_json` legacy defaults/corrupt fail-closed/normalization/caps/atomic `recordSyncObservability` with corrupt backup; partial run counters via `RuleRunStats`/`RuleRunFailure` (cancel/exception preserve actual counts, records/stop behavior preserved); `DownloadedFile.wireBytes` separate from non-negative `SyncedFileRecord.remoteSize` (ConfigArchive/Planner invariant preserved); Home summary + recent 3 runs; Logs summary + recent 5 runs + recent 5 diagnostics (card inside LazyColumn) via redacted display paths + SyncPresentation helpers; `UNKNOWN` labels for corrupt enum fields; DEFERRED coalescing same rule/reason moved to newest/end; ConfigArchive excludes observability like logs.
- **Limits:** failed-attempt bytes excluded; expiry sweeps/user conflict resolution not individual diagnostics; cancellation before/outside rule may lack history entry; repeated deferrals with changed reason/real run append; batch without history drops global eviction count; OkHttp internal retries uncounted; no archive retention/import; logs remain capped 200; no Compose/device tests. Reviews: 3 specialist reviews no P0; P1s unbounded persisted/displayed strings, cancellation/mid-run exception lost partial run counters, empty-state debug bundle shape changed + P2s fixed `42c7118`; delta two P1s from `SyncedFileRecord.remoteSize=-1` (ConfigArchive reject export/import; Planner unknown-vs-unknown unchanged/churn) fixed `4294241`; second delta no P0/P1 production, two P2 test weaknesses fixed `43b59f2` (vacuous eviction test, weak encrypted baseline assertion; `REVIEW.md` §35).
- **Files/tests:** new main `sync/TransferDiagnostics.kt`, `sync/SyncMetrics.kt`; changed main `data/Models.kt`, `data/StateCodec.kt`, `data/Store.kt`, `sync/ConfigArchive.kt`, `sync/DiagnosticsBundle.kt`, `sync/LogRedaction.kt`, `sync/SyncEngine.kt`, `sync/WebDavClient.kt`, `ui/App.kt`, `ui/SecurityUi.kt`, `ui/SyncPresentation.kt`, `worker/SyncWorker.kt`; new tests `TransferDiagnosticsTest` 8, `SyncMetricsTest` 30, `StoreObservabilityTest` 3; changed tests as listed above.

## R24. v0.8 Phase 8d SYNC-03: authenticated/digest-protected resume sidecars (Done-with-limits/Partial)

- **Status:** **SYNC-03 Done-with-limits/Partial**; merged locally at `6028808` on Phase 8c docs `983898e` (branch `feature/v1-webdav-sync`, 7 commits ahead of `origin/main` `983898e`; no local `main`; docs pending commit/push/CI; **unreleased**, version remains `0.7.0`/10, v0.7.0 released 2026-12-31 at `fb1a215`, `v0.8.0` pending owner). Commits: `33b83ae` feature (`feat/v08-sync03`), `e4fae1c` review fixes (`feat/v08-sync03-fix`), `3f6843a` final fix, merge `6028808`. **Main combined live-rclone verification on `6028808` passed** (`/tmp/opencode/v08-phase2b-live.log`, `EXIT:0`): **1584 total = 1583 passed + 1 rclone skip, 0 failures/errors, 79 suites**; worktree SYNC-03 final `3f6843a` **1557 total = 1552 passed + 5 skipped, 76 suites** (`/tmp/opencode/v08-sync03-fix.log`); `ResumeSidecarTest` 11 (0.137 s), `CrossRunResumeTest` 30→51 (46.441 s); lint debug+release clean (6 pre-existing hints), debug+androidTest APKs built.
- **Delivered (`sync/ResumeSidecar.kt`, `sync/ResumeAuth.kt`, `sync/SyncEngine.kt`):** new pure deterministic bounded ASCII sidecar v2 magic `WDS-RESUME-SIDECAR` version 2 ordered fields: expected wire size (≤8 GiB), exact received wire-byte count, base64url ETag (≤512 bytes), encrypted flag, full SHA-256 of received partial wire prefix, 128-bit profile-bound resume binding (ruleId/profileId/canonical base URL/username/auth scheme/local tree URI/relative+remote path length-prefixed SHA-256, no plaintext; filename key unchanged; rule rename stable), HMAC-SHA256 tag; `MAX_BYTES=2048`; strict decode rejects legacy v1/unknown versions/truncation/control/non-ASCII/duplicate/reordered/unknown fields/malformed encodings/invalid bounds/missing/wrong-length keys/bad tags and never throws on untrusted input; `DigestAccumulator` streaming SHA-256 bounded buffer (64 KiB default capped 256 KiB) overflow/`maxBytes` snapshot/incremental; constant-time `MessageDigest.isEqual`. `ResumeAuth.kt` `ResumeKeyProvider` injected via `EngineDeps.resumeKeyProvider` default fail-closed `ResumeAuth.FAIL_CLOSED`; production `AndroidResumeKeyProvider` 32-byte per-install SecureRandom secret wrapped with existing `KeystoreCrypto` AES-GCM dedicated AAD `resume-sidecar-key:v1`, app-private SharedPreferences `webdav_sync_resume_auth`/`resume_hmac_key_v1`, process-wide lock/cache/commit-result/read-back checks, corrupt/unreadable regeneration, returns null on Keystore/prefs failure (resume disabled fail-safe full redownload). No plaintext names/password/base URL/account in sidecar; backups excluded (`allowBackup=false`, data extraction rules). Engine cross-run pair validation before any Range append/splice: key present, names/stat, bounded sidecar read, decode/HMAC, metadata match expected size/strong ETag/encrypted flag/128-bit binding, received>0 ≤ expected, temp size exact, positive mtimes ≤7-day age, streaming SHA-256 prefix digest constant-time; invalid/tampered/forged/legacy/unauthenticated pairs discard temp+sidecar full redownload from byte 0; existing target/record untouched; sidecar checkpointed after each response append and refreshed on cancellation/retryable exhaustion only when new bytes appended (progress-gated, no zero-progress retention drift); torn stale sidecar fails closed; cancellation during verification removes candidate temp+sidecar; every download temp maintains streaming wire digest (cross-run, unknown-size, key-unavailable fallback); `writeRaw` fails closed if digest missing; final temp re-verification whenever `resumeUsed`, fails closed if digest absent/mismatch, discards temp+sidecar/no promote/old local+record untouched; encrypted rules digest ciphertext wire bytes; decryption/checksum ordering and DAV-09 checksum verification unchanged; lazy `wa` open on first new byte (zero-byte ranged retries don't bump mtime); `resumeUsed` cleared on full-200 reset; sidecar I/O bounded/private; 7-day expiry sweep preserved; single full streaming prefix digest; in-place sidecar rewrite (`wt`) torn writes detected via HMAC/structure.
- **Limits:** local attacker with app-private access + app Keystore/process access can forge (best-effort tamper-evidence, no device-backed HMAC); non-atomic in-place sidecar rewrite (torn writes detected not prevented); resume disabled fail-safe full redownload if key provider absent/Keystore failure; no sidecar/key support in ConfigArchive/backups; no Android/device instrumentation for provider (pure JVM helpers + engine fail-closed tested); `AndroidResumeKeyProvider` process-wide lock is process-local not cross-process; cache not invalidated after runtime wipe/corruption until process restart (fail-safe next start); zero-byte `wa` mtime edge; sidecar codec accepts weak ETag (engine enforces strong); unencrypted partial plaintext may persist locally up to 7 days.
- **Files/tests:** new main `sync/ResumeSidecar.kt`, `sync/ResumeAuth.kt`; changed main `sync/SyncEngine.kt`; new test `ResumeSidecarTest.kt` 11; changed `CrossRunResumeTest.kt` 30→51, support `EngineTestSupport.kt`. **Reviews:** 3 specialist reviews (security/safety, implementation, tests/docs) all no P0/P1; P2s binding omitted profile/server/local tree identity, final temp digest not rechecked, 7-day retention extended by zero-progress refreshes, `AndroidResumeKeyProvider` commit result ignored/multi-instance race/per-file Keystore overhead, cancellation during verification orphan temp, `resumeUsed` not cleared on full-200, codec weak ETags, missing/weak tests, production key wrapped random 32-byte secret not device-backed HMAC — fixed `e4fae1c`; delta found one remaining P1 (final digest guard skipped when `resumeUsed && resumeDigest==null` on ranged retry with `crossRunEligible=false`/key fail-closed) fixed `3f6843a`; second delta no P0/P1 (P2 notes sidecar no-base-URL hostname-only assertion, streaming SHA-256 on every fresh download bounded/micro overhead, indirect zero-byte mtime test; `REVIEW.md` §36).

## R25. v0.8 Phase 8e QA-03: DAV protocol conformance tests (Partial/Done-with-limits, tests-only)

- **Status:** **QA-03 Partial/Done-with-limits**; merged locally at `6028808` (same branch/base as R24; unreleased, version `0.7.0`/10, `v0.8.0` pending owner). Commits: `f7701c3` feature (`feat/v08-qa03`), `bd23f94` test comment/citation cleanup, merge `b31ef1f`. **Main combined live-rclone verification on `6028808` passed** (`/tmp/opencode/v08-phase2b-live.log`, `EXIT:0`): **1584 total = 1583 passed + 1 rclone skip, 0 failures/errors, 79 suites**; worktree QA-03 `bd23f94` **1552 total = 1547 passed + 5 skipped, 78 suites** (`/tmp/opencode/v08-qa03.log`); `SyncCollectionConformanceTest` 9 (0.329 s), `DavLockConformanceTest` 5 (0.159 s), `WebDavClientConformanceTest` 13 (0.760 s); lint clean, debug+androidTest APKs built.
- **Delivered (tests-only; new `SyncCollectionConformanceTest.kt` 9, `DavLockConformanceTest.kt` 5, `WebDavClientConformanceTest.kt` 13):** MockWebServer/real-client conformance for RFC 6578 sync-collection bodies/parser (§3.8–§3.13 examples adapted for requested `resourcetype`; literal §3.8/§3.9 omit requested `resourcetype` → `MISSING_RESOURCETYPE` fail-closed; §5.1 If), RFC 4918 L1 lock builders/parsers/examples/error/multistatus/hostile + rclone numeric token rejection, conditional If/ETag/COPY/MOVE/207/status sanitization/encoding, quota root Depth-0 non-mutating PROPFIND, Want-Digest/Digest checksum GET/PUT/HEAD/Range/PROPFIND + malformed, capability probe OPTIONS/PROPFIND fallback; no production bugs. Strict fail-closed RFC example decisions: literal RFC 6578 §3.8/§3.9 omit requested `resourcetype` → `MISSING_RESOURCETYPE`; literal RFC 4918 §10.4.9 weak ETag with spaces rejected by strict RFC 9110 `etagc`; literal RFC 4918 §9.8.8/§9.9.6 empty `lock-token-submitted` rejected per §16 `(href+)`; sync-token `#` rejected; rclone numeric tokens rejected; `Second-0` rejected stricter than ABNF.
- **Limits:** partial PUT/chunk container not implemented/not covered; REPORT transport/token store/paging/engine fallback not implemented (raw OkHttp + direct parser tests only); L1 lock unwired (no WebDavClient LOCK/UNLOCK workflow); existing suites remain primary for exhaustive caps/fuzz/engine flows; moderate overlap with existing coverage but adds RFC literal/exact-wire/hostile cases; no positive live DAV-02/DAV-07 server available (rclone lacks REPORT; live lock non-compliant), MockWebServer/fakes remain primary conformance harness.
- **Reviews:** 1 read-only review no P0/P1; P2 comment/citation issues fixed `bd23f94` (RFC 5323 §5.17 internal cap 100000 wording, duplicate-href test, §3.8 literal comment + `MISSING_RESOURCETYPE` strictness note, distinct §9.10.8 example, parser-level no-DELETE-synthesis limitation; `REVIEW.md` §37). No build/deps/CI/scripts/version changes.

## R26. v0.8 Phase 8f DAV-02 S2: sync listing snapshot/delta reconciliation pure module (Partial — S1 + S2; no engine/state/UI/client wiring; default unused)

- **Status:** **DAV-02 Partial — S1 + S2 pure modules**; merged locally at `1d00641` on `origin/main` docs `09e2004` (branch `feature/v1-webdav-sync`, **7 commits ahead of `origin/main` `09e2004`**; no local `main`; docs pending commit/push/CI; **unreleased**, version remains `0.7.0`/10, v0.7.0 released 2026-12-31 at `fb1a215`, `v0.8.0` pending owner). Commits: `21cef20` feature (`feat/v08-synclisting`), `e383389` review fixes (`feat/v08-synclisting-fix`), merge `18036ef`. **Main combined live-rclone verification on merged `1d00641` passed** (`/tmp/opencode/v08-phase2c-live.log`, `EXIT:0`, BUILD SUCCESSFUL): **1671 total = 1670 passed + 1 rclone skip, 0 failures/errors, 82 suites**; worktree DAV-02 S2 final `e383389` **1621 total = 1616 passed + 5 skipped, 80 suites** (`/tmp/opencode/v08-synclisting-fix.log`); `SyncListingStateTest` 37 (0.817 s); lint debug+release clean (6 pre-existing hints), debug+androidTest APKs built.
- **Delivered (`sync/SyncListingState.kt`, `SyncListingStateTest` 37; S1 `sync/SyncCollection.kt` `SyncCollectionTest` 48 from R21 remains pure):** models `SyncListingState`, `SyncListingEntry` (raw remote-relative path, collection flag, size `-1` unknown, parsed/raw modified, ETag, checksum+malformed), `SyncListingIdentity` (ruleId/profileId/SHA-256 account-binding/origin/local-tree hashes/normalized remote root/identity fingerprint), `SyncListingChecksum`, `SyncListingLimits`; deterministic canonical JSON v1 `SyncListingCodec.encode/decode/decodeOrNull` entries sorted/defaults/nulls, unknown future fields tolerated, strict duplicate-key/depth/UTF-8/surrogate scanner, caps 8 MiB/100k entries/files/4096 path-href/2048 token/32 depth (directories ≤32 segments, files ≤33); corrupt/missing/oversize/invalid structured failure never throws untrusted. `baselineFromFullListing`/`beginFullReconcile`/`finishFullReconcile`/`confirmRemovalsWithFullListing` root self collection ignored/dirs+files validated/token required validated/counters reset/identity+clock rollback checked; `applyIncremental(state, response, requestPath, nowMs, origin, initialSync, limits, expectedIdentity, syncLevel, expectedRequestToken)` + context overload only ok&&complete applies; fallback/error/truncated/missing-invalid token/propsUnavailable/initial REPORT fail closed; equal-token replay NO_OP unchanged vs TOKEN_NOT_ADVANCED; path/traversal/control/duplicate/hierarchy/ancestor-file/dir→file-with-descendants rejected; file↔dir transitions safe; clock rollback fails closed. Removal confirmation: any 404 returns REMOVAL_CONFIRMATION_REQUIRED (commitAllowed=false/requiresFullReconcile/requiresRemovalConfirmation/pending markers; no snapshot mutation/descendant expansion; only full-listing confirmation drops absent entries; no remote/local delete synthesis). Paging `beginIncrementalPaging`/`SyncListingPager.addPage`/`applyIncrementalPages` accumulates truncated pages, finalizes token/state only on complete page, failed/incomplete discards partial merge, visited-token bounded cycle detection PAGING_NO_PROGRESS, equal-token complete page NO_OP/TOKEN_NOT_ADVANCED, rejects duplicate/no-progress/base-token-loop/cross-page contradictions/caps. `SyncListingPolicy` 24 h/50 reports/7 d token age inclusive/injectable nowMs/clock rollback full reconcile/`evaluateIncremental`/`shouldUseIncremental`/`needsFullReconcile`/`httpFallbackReason` (403 valid-sync-token, 507 number-of-matches-within-limits, 400/405/409/415/422/501 only; 401/non-token-403/429/other-5xx normal errors)/`responseFallbackReason`/`needsRemovalConfirmation`; `clearIfIdentityChanged`; `toRemoteListingView()` raw files/identity remotePaths/remoteDirs incl `""` root/malformedChecksumFiles files-only count; `commitAllowed/complete` only APPLIED/NO_OP; never persists/plans; performance 10k entries ~0.34 s. **Default unused/zero behavior change; no engine/state/UI/client wiring.**
- **Limits/follow-ups (S3–S6):** S3 store excluded from ConfigArchive/backups/share, clear on rule delete/profile account change/identity change/import/toggle-off, atomic state+token+records commit only after record merge/safety with identity recheck, pending removals result markers only not persisted (old state/token remains so removals replay); S5 token-first full PROPFIND baseline (capture token before authoritative complete listing), pass account binding/identity/expected guards (optional guards must be passed by adapter; expectedRequestToken compared to stored state token not sent token), href/requestPath cross-checks owned by S1/caller, apply filters/reserved-name/encryption mapping when constructing engine RemoteListing, notes from malformed checksum count, use policy/pager/HTTP classification without masking auth errors/full confirmation/safety before commit/never derive remote deletes from REPORT; opaque tokens cannot be ordered only equal replay detectable bounded by 24 h/50/7 d full reconciliation/clock rollback; schema v1 no legacy v0 (missing/corrupt/unknown version → full PROPFIND); unknown JSON fields tolerated; responseFallbackReason does not simulate maxFiles/malformed-entry path checks (callers must check merge result); no Android/device tests; P2 notes `responseFallbackReason` KDoc overclaims vs maxFiles/malformed-entry validation and 100k exact acceptance boundary test missing. Owner decisions pending (R20).
- **Reviews:** 3 specialist reviews (spec/data-safety, implementation, tests/docs) no P0/P1 (pure module; caller contracts S3/S5); P2s fixed `e383389`: malformedChecksumFiles file-only parity; responseFallbackReason completeness (MISSING_TOKEN/INVALID_TOKEN/PROPS_UNAVAILABLE/LIMIT_EXCEEDED); finishFullReconcile/confirmRemovalsWithFullListing clock rollback rejection (CLOCK_ROLLBACK)/negative timestamp; pager visited-token bounded cycle detection + complete equal-token no-op alignment (NO_OP unchanged vs TOKEN_NOT_ADVANCED differing, truncated still fails); depth parity dirs ≤32 segments/files ≤33; pre-1970 negative epoch accepted matching PropfindParser; unpaired surrogate JSON validation; trust-boundary docs/tests; expanded tests 26→37. Delta verification no P0/P1 (P2 notes above; `REVIEW.md` §38).
- **Files:** new main `sync/SyncListingState.kt`; new test `SyncListingStateTest.kt` 37. No build/deps/CI/scripts/version changes.

## R27. v0.8 Phase 8g SYNC-01/ARCH-04: opt-in local hash cache and progressive hashing (Done-with-limits/Partial; `localHashCacheEnabled` default off)

- **Status:** **SYNC-01 Done-with-limits/Partial** and **ARCH-04 Done-with-limits/Partial**; merged locally at `1d00641` (same branch/base as R26; unreleased, version `0.7.0`/10, `v0.8.0` pending owner). Commits: `b567dc8` feature (`feat/v08-hashcache`, based on `6028808`), `69bb1f4` review fixes, `8217cc1` final fix (`feat/v08-hashcache-fix`), merge `1d00641`. **Main combined live-rclone verification on merged `1d00641` passed** (`/tmp/opencode/v08-phase2c-live.log`, `EXIT:0`, BUILD SUCCESSFUL): **1671 total = 1670 passed + 1 rclone skip, 0 failures/errors, 82 suites**; worktree SYNC-01/ARCH-04 final `8217cc1` **1634 total = 1629 passed + 5 skipped, 81 suites** (`/tmp/opencode/v08-hashcache-fix.log`); `LocalHashCacheTest` 22 (3.763 s), `HashCacheIntegrationTest` 27 (11.71 s), `TransferProgressTest` 15→16 (0.012 s); lint debug+release clean (6 pre-existing hints), debug+androidTest APKs built.
- **Delivered (`sync/LocalHashCache.kt`, `ui/HashCacheUi.kt`; changed Models/StateCodec/Store/ConfigArchive/SyncEngine/TransferProgress/App/ConfigArchiveUi/SyncPresentation/TransferUi/NotificationContent):** pure entries keyed `(ruleId, relativePath)` + SHA-256 v2 length-prefixed `scope` binding rule identity/profile account (canonical base URL+username)/local tree or MediaStore source/remote path/mode/filters/encryption settings; reuse only exact scope/path/algorithm `sha256-v1`/size/mtime; unknown/odd metadata (`size<0`, `mtime<=0`) never cached/reused; path validation via `SafetyPaths.isSafeRelativePath`; deterministic bounded normalization dedupe/per-rule cap 20,000/total cap 50,000/UTF-8 byte cap 8 MiB (oldest-first eviction deterministic tie-breaks; single-pass newest-first byte-budget encode); adaptive progressive checkpoint cadence 200→doubling→4,000 staged entries or 2 s monotonic (overflow-safe) inline sync coroutine no new background worker/thread; all staged writes flushed on success/early stop/exception/cancellation via runRule finally NonCancellable; interrupted BASELINE/migration resumes without rehashing completed cached files; `AppSettings.localHashCacheEnabled` default off strict bool corrupt→false, `AppState.localHashCache`, `LocalHashCacheEntry`; `StateCodec.decodeLocalHashCache/encodeLocalHashCache` missing→empty ok, corrupt/oversize/semantic-invalid→empty ok=false backup preserved, strict duplicate-key/depth/UTF-8 cap; `EncodedLocalHashCache` exact persisted suffix; Store key `local_hash_cache_json` atomic scope/rule/enabled/setting-validated `updateLocalHashCache`/`removeLocalHashCachePaths`/`saveLocalHashCache`/`clearLocalHashCache` (only update validates fresh rule/profile/scope/settings; others atomic+corrupt backup) single-entry decoded cache keyed by raw equality seeded from persisted entries (memory matches disk/cold restart; external edits invalidate; corrupt backup/preserve), rejects late writes if rule deleted/disabled/scope changed/settings disabled mid-run; legacy v1-scope entries valid but never reused and purged for rule on write/upgrade; engine cache use only non-destructive local hashing: verifyContents pre-hash/MediaStore dedupe/legacy hash migration/BASELINE snapshots/conflict local hash/upload+download+conflict-copy seeding; post-download verification/restore verification/destructive replace/delete/expiry guards read fresh; cooperative pause/cancel per file in migration/prehash/baseline with try/finally progress cleanup; invalidation/pruning on local edits/renames/deletions/delete propagation/expiry/downloads/replacements/conflict resolution local trash KEEP_REMOTE/rule disable-delete-identity change/profile account-removal/config import; cache write failures swallowed never fail sync; progress `SyncProgressSnapshot.hashing/hashFilesCompleted/hashFilesTotal` + `TransferProgressTracker.startHashing/updateHashing/finishHashing` throttled reusing `SCANNING` phase; `SyncPresentation.hashingProgressLabel` clamp; `TransferUi`/`ActiveTransferCard`/`NotificationContent` wire hashing label/count/bar gated phase==SCANNING+clamped+hideNotificationContent privacy; `HashCacheUi` help text includes verifyContents/migration/BASELINE/upload+download seeding/MediaStore dedupe/conflict reuse/trust warning; Settings card toggle/status/entry count/Clear hash cache (clears cache only); FormPreservation/settings draft/dirty/save/reset; ConfigArchive includes strict bool setting/excludes cache/import clears cache atomically (`Store.applyConfigImport` + pure `ConfigArchiveUi` helper); debug/diagnostics bundle unchanged/no secrets.
- **Limits/owner decisions:** opt-in default OFF (`localHashCacheEnabled=false`) — **owner decision pending** on default/UI wording; entries retained while disabled until cleared/evicted/import/rule/profile changes; same-size+same-mtime stale-hash risk inherent heuristic (strict verifyContents users keep off/clear; destructive/post-download/restore guards fresh); fixed caps/checkpoint cadence; hashing progress reuses SCANNING phase; no per-rule toggle; cache excluded from config/debug/diagnostics bundles/no archive; archive payload schema remains v1 so older strict readers reject new archives because `localHashCacheEnabled` always emitted (documented; new readers decode old archives); scope-validated update only; no cross-run background worker beyond inline checkpoints; no Compose/device instrumentation; P2 notes archive schema v1 forward-compat and owner default/wording decision.
- **Reviews:** 3 specialist reviews (data safety/design, implementation, tests/docs) no P0; two P1s: (1) quadratic/repeated full-cache rewrite checkpointing at 50k cap, (2) legacy hash migration ignored pause/cancel and never cleared hashing progress; P2s hashing progress label unused in TransferUi/notifications, archive schema version 1 forward-compat, Store scope-mismatch/mid-run disable, transfer-seeded hashes not checkpointed, 8 MiB char vs UTF-8 bytes, scope delimiter/path validation/overflow/JSON strictness, help text omissions, test gaps. Fixed `69bb1f4`: adaptive checkpoint cadence 200→doubling→4,000 + 2 s; single-pass newest-first UTF-8 byte-measured encoder; normalized fast path; Store single-entry decoded-cache keyed by raw equality; migration/prehash/baseline cooperative stop + finishHashing finally/immediate emit; TransferUi/ActiveTransferCard/NotificationContent hashing progress phase gating/clamping/privacy; Store rejects wrong-scope/mid-run disabled entries/filters scope; recordKnown seed checkpoints; UTF-8 byte cap; length-prefixed scope v2; SafetyPaths path validation; overflow-safe checkpoint math; strict duplicate-key/depth JSON scanner; updated help text; engine method extraction (behavior-preserving) for JVM method-size limit; +19 tests. Delta P1 fixed `8217cc1`: Store decoded-cache seeded with pre-trim list when encoding drops oldest entries to fit 8 MiB cap (memory/UI could show unpersisted entries until restart/bypass eviction) fixed with `EncodedLocalHashCache` exact persisted newest suffix; Store seeds from persisted entries; Store-level 3-rule/60k→50k/8 MiB cold-restart test; plus P2s (v1 scope purge for rule on write/upgrade, hashing UI phase==SCANNING gating, done clamp). Final delta verification no P0/P1/P2 (`REVIEW.md` §39).
- **Files/tests:** new main `sync/LocalHashCache.kt`, `ui/HashCacheUi.kt`; changed main `data/Models.kt`, `data/StateCodec.kt`, `data/Store.kt`, `sync/ConfigArchive.kt`, `sync/SyncEngine.kt`, `sync/TransferProgress.kt`, `ui/App.kt`, `ui/ConfigArchiveUi.kt`, `ui/SyncPresentation.kt`, `ui/TransferUi.kt`, `worker/NotificationContent.kt`; new tests `LocalHashCacheTest.kt` 22, `HashCacheIntegrationTest.kt` 27; changed `TransferProgressTest.kt` 15→16, support `EngineTestSupport.kt`. No build/deps/CI/scripts/version changes.

## R28. v0.8 Phase 8h SYNC-02: optional remote content verification (Done-with-limits/Partial; opt-in global `verifyRemoteContent` default off)

- **Status:** **SYNC-02 Done-with-limits/Partial**; merged locally at `13e95a1` on `origin/main` docs `5606fbe` (branch `feature/v1-webdav-sync`, **4 commits ahead of `origin/main` `5606fbe`**; no local `main`; docs pending commit/push/CI; **unreleased**, version remains `0.7.0`/10, v0.7.0 released 2026-12-31 at `fb1a215`, `v0.8.0` pending owner). Commits: `b1c0672` feature (`feat/v08-sync02`), `25a9dd3` review fixes, `1f3d942` final fix (`feat/v08-sync02-fix`), merge `13e95a1`. **Main combined live-rclone verification on merged `13e95a1` passed** (`/tmp/opencode/v08-phase2d-live.log`, `EXIT:0`, BUILD SUCCESSFUL): **1707 total = 1706 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 83 suites**; worktree final `/tmp/opencode/wt/v08-sync02-fix` `1f3d942` **1707 total = 1702 passed + 5 skipped, 83 suites** (`/tmp/opencode/v08-sync02-fix.log`); `RemoteContentVerificationTest` 34 (4.676 s), `BandwidthTest` 33→34 (2.077 s), `TransferProgressTest` 16→17 (0.008 s); lint debug+release clean (6 pre-existing hints), debug+androidTest APKs built; main XML total 222.57 s. +36 tests/+1 suite vs base `5606fbe` 1671/82.
- **Delivered (`ui/RemoteVerifyUi.kt`; changed `data/Models.kt`, `data/StateCodec.kt`, `sync/ConfigArchive.kt`, `sync/SyncEngine.kt`, `sync/TransferProgress.kt`, `ui/App.kt`):** opt-in global `AppSettings.verifyRemoteContent=false` strict bool (no per-rule override; not `RuleIdentity`); corrupt/non-boolean StateCodec fails closed false preserving other settings; ConfigArchive strict bool/old archives decode false/schema v1 (older strict readers reject new archives documented limit); Settings UI card/help/trust warning/summary row via FormPreservation dirty/save/reset/rebase. Proof: plain rules prefer comparable listing server checksum (`RemoteEntry.checksum`/getcontentmd5/checksum DAV-09 SHA-256 direct, MD5/SHA-512 fresh local read, constant-time) else bounded streaming full GET hashing wire/plaintext compare; response `Digest` arrives with GET verifying streamed bytes, not GET-avoidance mechanism; encrypted rules server checksum covers ciphertext → one streaming GET verify listing/response wire `Digest`, streaming-decrypt to plaintext SHA-256 hasher compare local/recorded baseline, no plaintext temp; local proof hashes always fresh/hash cache not trusted; contradictory duplicate same-algorithm listing/response checksums fail closed mismatch, identical dedupe. BASELINE match creates baseline normally; mismatch becomes unresolved protected conflict (no baseline record, both sides preserved, resolvable via existing `resolveConflicts`; intentionally no keep-both conflict copy/`CONFLICT` phase documented). Network/unsupported/unreadable/malformed fail closed errors no record. Post-resume after resumed assembly prefers server/DAV-09 checksum (no extra body GET), else bounded streaming remote GET wire SHA-256 vs assembled temp before decrypt/promotion. Ambiguous PUT recovery preserves HEAD checksum path; uploaded-digest fallback streams remote compare uploaded wire SHA-256 before accepting recovery, mismatch safe no record/error, DAV-09 integrity markers preserved. Destructive guards verify recorded `localHash` before remote delete propagation, remote replace-upload, local delete propagation, replace-download overwrite and expiry local deletion; legacy/missing `localHash` fails closed blocks destructive ops when enabled; mismatch blocks/preserves/conflict. Explicit `resolveConflicts`, trash-retention sweeps and keep-both conflict-copy uploads beyond normal ambiguous recovery intentionally bypass verification (documented KDoc/UI). Verification GET single attempt no engine retry/backoff loop (shared client transport behavior applies); cancellation cooperative per-read; pause waits in-flight verification GET/hash/decrypt before next safe boundary; no file-progress advance and no metrics/diagnostics byte pollution; verification retry counts not attributed to delete/replace diagnostic attempts; verification GETs reuse configured client/bandwidth limiter. Destructive pause/cancel uses `TransferProgressTracker.abandonFile()` (clears active file/restores committed bytes/no false `filesCompleted`), `markPaused` clears stale active-file fields. `SyncEngine.runRuleInternal` split helpers (`processReplaceUploads`/`processDeletePropagation`/`processConflictCopies` etc.) behavior preserved for JVM method-size limit; `uploadFile`/`putWithRecovery` suspend; `hashLocalNodeFresh` fail-closed open/read/close wrapping; replace-download reuses one fresh pre-GET hash for guard+`expectedLocalHash` (post-GET snapshot guard preserved).
- **Limits:** opt-in global toggle only/no per-rule override (owner decision pending on default/UI wording or per-rule override); encrypted verification always requires streaming GET/decrypt; destructive verification requires recorded `localHash` (legacy records block destructive when enabled); baseline mismatches no keep-both conflict copies; explicit conflict resolution/trash sweeps/conflict-copy normal uploads not verified; verification GET no engine retry loop; pause waits current verification operation; extra network/IO cost opt-in; no Compose/device tests; response `Digest` cannot avoid GET; ConfigArchive schema v1 older strict readers reject new archives because `verifyRemoteContent` always emitted (new readers decode old archives as false); P2 notes final quick delta `markPaused` partial bytes direct-use/pre-existing, direct tracker test throttle interval.
- **Reviews:** 3 specialist reviews (data-safety/design, implementation, tests/docs) no P0/P1; P2s fixed `25a9dd3` (disabled expiry exact-string comparison parity vs enabled canonical constant-time; `hashLocalNodeFresh` open/read wrapping; single fresh replace-download hash reuse; destructive pause progress cleanup; baseline early-stop drains conflicts/errors/notices/failedPaths without records/expiry/sweep; accurate trust/help copy; retry/pause/bypass/baseline-mismatch docs; contradictory duplicate checksum fail-closed; verification retry accounting isolation; test gaps added); delta no P0/P1 with P2s `completeFile(0L)` false bytes/filesCompleted on pause/cancel + trust copy "Digest headers" inaccuracy fixed `1f3d942` (`TransferProgressTracker.abandonFile()` + markPaused clears active-file used in destructive guard stops, corrected copy); final quick delta no P0/P1 (P2 notes above; `REVIEW.md` §40).
- **Files/tests:** new main `ui/RemoteVerifyUi.kt`; changed main `data/Models.kt`, `data/StateCodec.kt`, `sync/ConfigArchive.kt`, `sync/SyncEngine.kt`, `sync/TransferProgress.kt`, `ui/App.kt`; new test `RemoteContentVerificationTest.kt` 34; changed `BandwidthTest.kt` 33→34, `TransferProgressTest.kt` 16→17; support `EngineTestSupport.kt` unchanged. No build/deps/CI/scripts/version changes.
- **Subsequent phases (superseded in-flight note):** the formerly in-flight ARCH-03 Slice A and XFER-07 Slice S1 merged locally at `637cf96` and `5f46d49` (R29/R30), DAV-02 S3 at `f920339` (R31) and DAV-02 S4 at `906074b` (R32); ARCH-03 Slice B1 merged at `7e02e47` (R33), XFER-07 Slice S2 at `bc69a81` (R34), DAV-02 S5 at `0326321` (R35), DAV-02 S6 at `22323f9` (R36), and ARCH-03 Slice B2 at `56f09c5` (R37); subsequently DAV-07 L2 merged at `5c17762` (R39) and XFER-07 S3a at `46d03f1` (R38). Remaining: ARCH-03 C/D, XFER-07 S3b–S6, and DAV-07 engine go/no-go.

## R29. v0.8 Phase 8i ARCH-03 Slice A: transfer job graph, path locks, concurrency primitives and job scheduler (Partial — Slice A primitives only; default unused/unwired/zero behavior change)

- **Status:** **ARCH-03 Partial — Slice A primitives only**; merged locally at `637cf96` (final local HEAD `906074b` after Phases 8j–8k–8l, branch `feature/v1-webdav-sync`, **14 commits ahead of `origin/main` `3e5eb7f`**; no local `main`; docs pending commit/push/CI; **unreleased**, version remains `0.7.0`/10, `v0.7.0` released 2026-12-31 at `fb1a215`, `v0.8.0` pending owner). Commits: `d77d9ac` feature (`feat/v08-arch03-a`), `5f7becc` review fixes (`feat/v08-arch03-a-fix`), merge `637cf96`. **Combined live-rclone verification on merged `906074b` passed** (`/tmp/opencode/v08-phase2e-live.log`, `EXIT:0`, BUILD SUCCESSFUL): **1851 total = 1850 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 91 suites**; worktree final `/tmp/opencode/wt/v08-arch03-a-fix` `5f7becc` **86 suites / 1732 total = 1727 passed + 5 skipped** (`/tmp/opencode/v08-arch03-a-fix.log`); lint debug+release clean (6 pre-existing hints), debug+androidTest APKs built. +61 tests/+4 suites vs base `3e5eb7f` 1707/83: new `TransferJobGraphTest` 17 (0.939 s), `PathLockRegistryTest` 8 (0.196 s), `TransferConcurrencyTest` 6 (0.002 s), `JobSchedulerTest` 30 (1.874 s).
- **Delivered:** new `sync/TransferJob.kt` job/action/stage model with `StageSpec.stoppableBefore`/`commitBoundary`, canonical per-kind stages, `StageKind.COMMIT_COPY`, safe composite boundaries (replace-upload atomic trash→upload→verify→commit; replace-download verify temp then backup/promote; conflict-copy commit before restore), `GroupOutcome`/`GroupResult.committedStages`/`PARTIAL_COMMIT`, `JobPlanInput.syncMode` default TWO_WAY + eligibility/integrity marker/keep-both, delete/expiry baseline `MISSING_BASELINE_RECORD`, `conflictCopyPaths`/`extraPathKeys`, per-kind stage validation used by `AtomicJobGroup`, `JobLifecycle` tracking/`lifecycleStage`, defensive copies. New `sync/PathLockRegistry.kt` deterministic path locks and account normalization (scheme/host/default port only, preserving URL path case). New `sync/TransferConcurrency.kt` shared bounded admission tokens, round-robin lane heads/dependency-aware fairness (no download starvation/deadlock), per-instance worker caps shared across concurrent `run()` calls. New `sync/JobScheduler.kt` dependency validation/enforcement stable topological order/transitive `DEPENDENCY_FAILED`/`BLOCKED`/`FAIL_FAST`, iterative DFS/toposort (10k/5k scale tests, single self-dep error), isolated hook failures (`ScheduleResult.hookFailures`, no outcome change), caller cancellation only when inactive, `afterGroup` once per group/invalid/implicit, `SchedulerAdmissionTracker` stats fix/no underflow.
- **Limits:** Slice A primitives only — default unused/unwired/zero behavior change, no engine integration/settings/parallel UI; Slice B1 in-progress worktree `/tmp/opencode/wt/v08-arch03-b1` (`feat/v08-arch03-b1` from `f920339`, not merged; thread-safe engine support primitives/wiring, sequential behavior unchanged, no settings/parallel yet); no Android/Compose/device tests; in-memory primitives only (no crash persistence). Owner decisions pending from `/tmp/opencode/arch03-xfer01-research.md` (344 lines): default concurrency keep 1/1 opt-in vs 2/2; global vs per-rule UI; thermal/battery policy; failure policy `CONTINUE` default; Digest/dispatcher clamp; archive schema; parallel scope uploads/downloads only vs deletes; AUTH breaker; v0.8 cut A+B vs C/D.
- **Reviews:** 3 specialist reviews no P0; P1s composite safe boundaries/conflict copy intermediate commit/dependency enforcement/queue fairness/hook cancellation+afterCommit fixed `5f7becc`, plus P2s; delta verification no P0/P1 (minor doc/test notes; `REVIEW.md` §41).
- **Files/tests:** new main `sync/TransferJob.kt`, `sync/PathLockRegistry.kt`, `sync/TransferConcurrency.kt`, `sync/JobScheduler.kt`; new tests `TransferJobGraphTest.kt` (17), `PathLockRegistryTest.kt` (8), `TransferConcurrencyTest.kt` (6), `JobSchedulerTest.kt` (30). No build/deps/CI/scripts/version changes.

## R30. v0.8 Phase 8j XFER-07 Slice S1: crash-safe transfer journal model, strict codec and bounded store (Partial — Slice S1 pure model/store only; no wiring/default unused)

- **Status:** **XFER-07 Partial — Slice S1 pure model/codec/store only**; merged locally at `5f46d49` (branch `feature/v1-webdav-sync`; docs pending commit/push/CI; **unreleased**, version remains `0.7.0`/10, v0.8.0 pending owner). Commits: `8636c97` feature (`feat/v08-xfer07-s1`), `26505bd` + `682b90c` + `4ea42f9` fixes (`feat/v08-xfer07-s1-fix`), merge `5f46d49`. Combined live-rclone verification on merged `906074b` passed: **1851 total = 1850 passed + 1 rclone skip, 0 failures/errors, 91 suites**; worktree final `/tmp/opencode/wt/v08-xfer07-s1-fix` `4ea42f9` **84 suites / 1706 total = 1701 passed + 5 skipped** (`/tmp/opencode/v08-xfer07-s1-fix.log`); lint debug+release clean (6 hints), debug+androidTest APKs built. +35 tests/+2 suites vs base `3e5eb7f` 1707/83: new `TransferJournalTest` 22 (0.989 s), `TransferJournalStoreTest` 13 (0.771 s).
- **Delivered:** new `sync/TransferJournal.kt` pure model/codec with schema v1 strict decoder (duplicate-key/depth/UTF-8/surrogate/control scanner), outcome/stage/direction/action/errorClass/PLANNED/conflict-stage/heartbeat/cap consistency, full-field deterministic tie-breaks + protected-stage-first, unmodifiable `JournalState`, redacted `toString`/`Valid`, structural privacy validation (paths SafetyPaths, field allowlists, URI/absolute/SAF/Windows/credential/header/body/approval/nonce rejection including Base64-decoded Basic padded/unpadded bounded token/delimiters while allowing legitimate names `Basic English.pdf`/`password:notes.txt`/`docs/primary:notes.txt`). New `data/TransferJournalStore.kt` separate Preferences DataStore `noBackupFilesDir/transfer_journal.preferences_pb`, singleton, corruption file+JSON backup, fail-closed atomic updates, `clearRule`/`clearAll`; `Committed`/`Rejected` marked only after durable edit success (post-transform failure `Failed`); protected stages (`IN_FLIGHT`, `REMOTE_TRASH_INTENT`, `REMOTE_TRASHED`, `LOCAL_BACKED_UP`, `PROMOTED`, `INTEGRITY_MARKER`, `AMBIGUOUS`, `NEEDS_ATTENTION`) excluded from TTL pruning; caps 256 entries/128 per rule/8 runs/256 KiB/field caps/default TTL 7 d (protected stages never evicted, fail-closed over cap); corruption backup copy failure preserves raw, `clearAll` removes backup, `clearRule` never backs up valid raw; explicit `expiresAt > 0`; no default fail-open `tryUpdate`.
- **Limits:** no walk of engine/Store/UI/ConfigArchive yet; default unused/no wiring; single-process assumption; Android `Context`/`noBackupFilesDir`/backup exclusion inspected/documented not device-tested; follow-ups S2 generation/merge hooks, S3 engine intents upload/replace/delete/expiry, S4 downloads/conflict stages/sidecar cleanup, S5 worker/app-start maintenance/notifications, S6 XFER-01 parallel; research `/tmp/opencode/xfer07-research.md` (1381 lines).
- **Reviews:** 3 specialist reviews no P0; P1s durable-write Committed and TTL protected stages fixed `26505bd` + P2s; deltas `682b90c`/`4ea42f9` no P0/P1 (minor P2s closed; `REVIEW.md` §42).
- **Files/tests:** new main `sync/TransferJournal.kt`, `data/TransferJournalStore.kt`; new tests `TransferJournalTest.kt` (22), `TransferJournalStoreTest.kt` (13). No build/deps/CI/scripts/version changes.

## R31. v0.8 Phase 8k DAV-02 Slice S3: sync listing state persistence and atomic record commits (Partial — S1–S4 delivered; no engine REPORT wiring/opt-in UI)

- **Status:** **DAV-02 Partial — S1–S4 delivered**; merged locally at `f920339` (final merged HEAD `906074b` after Slice S4, branch `feature/v1-webdav-sync`; docs pending commit/push/CI; **unreleased**, version remains `0.7.0`/10, v0.8.0 pending owner). Commits: `b43b7bd` feature (`feat/v08-dav02-s3`), `0ce5d37` review fixes (`feat/v08-dav02-s3-fix`), merge `f920339`. Combined live-rclone verification on merged `906074b` passed: **1851 total = 1850 passed + 1 rclone skip, 0 failures/errors, 91 suites**; worktree final `/tmp/opencode/wt/v08-dav02-s3-fix` `0ce5d37` **84 suites / 1731 total = 1726 passed + 5 skipped** (`/tmp/opencode/v08-dav02-s3-fix.log`); lint debug+release clean (6 hints), debug+androidTest APKs built. +24 tests/+1 suite vs base `3e5eb7f` 1707/83: new `SyncListingPersistenceTest` 21 (8.479 s); changed `ConfigArchiveTest` 46→47 (51.327 s), `DebugBundleExportTest` 11→12 (1.120 s), `WebDavUrlAndCodecTest` 34→35 (0.032 s).
- **Delivered:** new `sync/SyncListingStoreCodec.kt`; `AppState.syncListingStates: Map<String,String>` ruleId→S2 canonical JSON under DataStore key `sync_listing_states_json`, per-rule 8 MiB/total 16 MiB/1000 rules deterministic eviction, outer strict decode/corrupt drop+ok=false backup mapping. Store fresh identity-verified `loadSyncListingState(s)` single snapshot/path-case-preserving account binding, fresh rule enabled/profile-bound `saveSyncListingState`, atomic `commitSyncListingAndSyncedIfRule` single DataStore edit records+listing state with rollback/mismatch rejection, `clearSyncListingState`/`clearAllSyncListingStates`; clear hooks on rule identity/scope/mode/filter/tree/passphrase/explicit record reset/profile delete/account username/URL change/profile record clear/config import REPLACE/MERGE failed intact/corrupt-oversize; disable preserves bounded state but rejects late writes; rename keeps; orphans omitted/pruned; corrupt key `"sync listing states"` backup mapping; ConfigArchive excludes state and import clears atomically (`ConfigArchiveUi` helper); no tokens/paths/secrets in logs/debug/share/archive.
- **Limits:** no engine REPORT wiring/opt-in UI; state device-local excluded from ConfigArchive/backups/share; path-case-preserving listing account binding documented while legacy `RuleOverlap.sameProfileAccount`/records remain case-insensitive; disable retains bounded state/rejects late writes, toggle-off clear deferred S5/S6; no Android/device tests; remaining DAV-02 S5 (engine REPORT opt-in/fallback/safety/removal confirmation/paging bounds/atomic commit/guards) and S6 (live skip/stale conformance/UI switch), owner decisions pending.
- **Reviews:** 3 specialist reviews no P0/P1; P2s identity-verified single snapshot/TOCTOU, path-case account binding, outer cap recheck, zero-record transition, 1000-state write amplification fixed `0ce5d37`; delta no P0/P1 (minor notes; `REVIEW.md` §43).
- **Files/tests:** new main `sync/SyncListingStoreCodec.kt`; changed main `data/StateCodec.kt`, `data/Store.kt`, `sync/ConfigArchive.kt`, `sync/SyncListingState.kt`, `ui/ConfigArchiveUi.kt`; new test `SyncListingPersistenceTest.kt` (21); changed tests `ConfigArchiveTest.kt` (46→47), `DebugBundleExportTest.kt` (11→12), `WebDavUrlAndCodecTest.kt` (34→35), support `EngineTestSupport.kt`. No build/deps/CI/scripts/version changes.

## R32. v0.8 Phase 8l DAV-02 Slice S4: REPORT sync-collection client transport (Partial — S1–S4 delivered; REPORT transport exists but engine/token commit/UI/opt-in absent, probe does not issue REPORT)

- **Status:** **DAV-02 Partial — S1–S4 delivered**; merged locally at `906074b` (branch `feature/v1-webdav-sync`, **14 commits ahead of `origin/main` `3e5eb7f`**; no local `main`; docs pending commit/push/CI; **unreleased**, version remains `0.7.0`/10, v0.7.0 released 2026-12-31 at `fb1a215`, v0.8.0 pending owner). Commits: `4bcd74a` feature (`feat/v08-dav02-s4`), `4427fee` review fixes (`feat/v08-dav02-s4-fix`), merge `906074b`. **Combined live-rclone verification on merged `906074b` passed** (`/tmp/opencode/v08-phase2e-live.log`, `EXIT:0`, BUILD SUCCESSFUL): **1851 total = 1850 passed + 1 rclone skip, 0 failures/errors, 91 suites**; worktree final `/tmp/opencode/wt/v08-dav02-s4-fix` `4427fee` **90 suites / 1827 total = 1822 passed + 5 skipped** (`/tmp/opencode/v08-dav02-s4-fix.log`); lint debug+release clean (6 hints), debug+androidTest APKs built. +24 tests/+1 suite vs base `3e5eb7f` 1707/83: new `SyncCollectionClientTest` 24 (4.010 s).
- **Delivered:** new `sync/SyncCollectionClient.kt` (`SyncCollectionFallbackReason`/`SyncCollectionReportResult`/`classifyHttpFallback`/`classifyParsedHttpFallback`); `RemoteApi.reportSyncCollection` default fail-closed `UNSUPPORTED_PROTOCOL`; `WebDavClient.reportSyncCollection` REPORT URL+trailing slash/`Depth: 0`/Content-Type/exact body/no Want-Digest/Expect, path validation, origin derived same-origin default-port equivalence (explicit override caller-trusted/test-only; production must derive), REPORT in idempotent retry list (429/502/503/504/network + Retry-After/global backoff), REPORT-only cancellation predicate before retries/backoff slices/global-cooldown slices/body reads (call cancel/thread interrupt abort in-flight; mid-connect limitation documented), 207 bounded ≤8 MiB/clamped parse streamed directly through cancellation-aware wrapper into `SyncCollection.parse(InputStream)` no double buffering, fallbacks TOKEN_EXPIRED/LIMIT_EXCEEDED/UNSUPPORTED_PROTOCOL matching S2, hard `HttpStatusException` for 401/non-token 403/404/429/other 5xx/redirects/non-207 2xx preserving status/Retry-After without leaks, strict UTF-8 single-parse 403/507 error bodies, redacted `Multistatus`/Fallback `toString`, encoded wire-path length cap; 404 hard error is S5 missing-root contract.
- **Limits:** no engine/token commit/opt-in UI wiring; no automatic REPORT in capability probe; REPORT transport exists but engine/UI/opt-in absent and probe does not issue REPORT; no live compliant REPORT server (rclone lacks REPORT), so MockWebServer/fakes/unit tests remain primary harness; paging loop bounds/repeated-token/removal confirmation/staleness/atomic commit/safety rollback S5; S6 live skip/stale conformance comment/UI switch; explicit origin override caller-trusted/test-only; REPORT-only cancellation predicate tiny non-REPORT delta; `Multistatus.toString` static errorMessage; no Android/device tests.
- **Reviews:** 3 specialist reviews no P0/P1; P2s result `toString` leaks, 207 double buffering, mid-flight/retry/cooldown cancellation, origin validation pre-request, lenient UTF-8/double-parse 403/507, KDoc/test gaps fixed `4427fee`; delta no P0/P1 (minor notes; `REVIEW.md` §44).
- **Files/tests:** new main `sync/SyncCollectionClient.kt`; changed main `sync/WebDavClient.kt`; new test `SyncCollectionClientTest.kt` (24). No build/deps/CI/scripts/version changes.

## R33. v0.8 Phase 8m ARCH-03 Slice B1: thread-safe engine support primitives and wiring (Historical phase status at `7e02e47` — Slice A + B1 merged; Slice B2 stage extraction + RuleRecordCommitter wiring subsequently delivered in Phase 8q R37 at `56f09c5`; C/D v0.9 remain)

- **Status:** **ARCH-03 Partial — Slice A + B1 merged**; merged locally at `7e02e47` (final local HEAD `bc69a81` after Phase 8n, branch `feature/v1-webdav-sync`, **7 commits ahead of `origin/main` `06ea828`**; no local `main`; docs pending commit/push/CI; **unreleased**, version remains `0.7.0`/10, `v0.7.0` released 2026-12-31 at `fb1a215`, `v0.8.0` pending owner). Commits: `61b9c70` feature (`feat/v08-arch03-b1`), `be482dc` review fixes (`feat/v08-arch03-b1-fix`), merge `7e02e47`. **Combined live-rclone verification on merged `bc69a81` passed** (`/tmp/opencode/v08-phase2f-live.log`, `EXIT:0`, BUILD SUCCESSFUL): **1927 total = 1926 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 96 suites**; worktree final `/tmp/opencode/wt/v08-arch03-b1-fix` `be482dc` **94 suites / 1880 total = 1875 passed + 5 skipped** (`/tmp/opencode/v08-arch03-b1-fix.log`, XML 189.73 s); lint debug+release clean (6 pre-existing hints), debug+androidTest APKs built; main XML total 251.27 s. +53 tests/+4 suites vs base `06ea828` 1851/91 live: new `QuotaBudgetTest` 7 (0.567 s), `HashCacheSessionTest` 12 (0.130 s), `RuleRecordCommitterTest` 15 (0.067 s), `Arch03B1EquivalenceTest` 6 (1.913 s); changed `TransferDiagnosticsTest` 8→10 (0.033 s), `TransferProgressTest` 17→27 (0.055 s), `QuotaAndChecksumTest` 33→34 (2.120 s).
- **Delivered:** new `sync/QuotaBudget.kt` open-reservation ownership bound to owning budget, cross-budget settlement no-op, base+open-reservation reconciliation without double credit/debit, single settlement/saturation/conservation, `updateRemainingBytes` no double-count/over-authorize; new `sync/RuleRecordCommitter.kt` per-queue independent commit/retention/return semantics, auto-flush per-queue docs, rejection handling, monotonic `nanoTime` clock, documented reentrancy, no partial-commit retry duplication/flush-after-rejection/callback-under-mutex deadlock; `HashCacheSession` extracted/guarded in `sync/LocalHashCache.kt` per-path compute tokens cancelled by invalidate/retain/recordKnown/newer staged writes (stale compute never stages/persists), compute-vs-invalidate/retain TOCTOU guards, lock-free volatile disabled fast path, documented checkpoint mutex; synchronized deterministic sequence in `sync/TransferDiagnostics.kt`; `TransferProgress` multi-active bounded 16 APIs preserving legacy bridging/primary oldest named job/no shadow duplicate/startFile commits active/pause retains active jobs+partial internally/hides snapshot/markResumed restores primary/paused speed excluded/monotonic aggregate/commit partial on cancel-done/capacity overflow rejects new distinct job (empty id documented) without eviction or active reuse/no-op emission suppression; `SyncEngine` quota/hash/stats/trash mutex wiring, synchronized conflict snapshot list O(1), per-run `localTrashMutexes` cleared in finally, no-op emission suppression, worker failure capture; expanded golden equivalence snapshots (logs/diagnostics/metrics/records/done; conflict/quota/expiry/deletion/encrypted scenarios). Workers stay 1/1/sequential; sequential behavior unchanged; no settings/parallel/Models/UI changes.
- **Limits:** Slice B2 stage extraction + `RuleRecordCommitter` wiring remains; C/D v0.9; no settings/parallel/Models/UI changes; workers stay 1/1/sequential; no Compose/device tests for parallel/queue UI; owner decisions pending from `/tmp/opencode/arch03-xfer01-research.md` (344 lines): default concurrency keep 1/1 opt-in vs 2/2, global vs per-rule UI, thermal/battery policy, failure policy `CONTINUE` default, Digest/dispatcher clamp, archive schema, parallel scope uploads/downloads only vs deletes, AUTH breaker, v0.8 cut A+B vs C+D.
- **Reviews:** 3 specialist reviews no P0; P1s (`QuotaBudget.updateRemainingBytes` open-reservation double-count/over-authorize + handles not bound to owning budget; `TransferProgressTracker` multi-active pause/resume partial/monotonic loss; mixed legacy/multi progress API double-counting bytes/files with named jobs) and P2s fixed `be482dc`; delta verification no P0/P1 (minor P2 notes; `REVIEW.md` §45).
- **Files/tests:** new main `sync/QuotaBudget.kt`, `sync/RuleRecordCommitter.kt`; changed main `sync/LocalHashCache.kt`, `sync/TransferProgress.kt`, `sync/TransferDiagnostics.kt`, `sync/SyncEngine.kt`; new tests `QuotaBudgetTest.kt` 7, `HashCacheSessionTest.kt` 12, `RuleRecordCommitterTest.kt` 15, `Arch03B1EquivalenceTest.kt` 6; changed tests `TransferDiagnosticsTest.kt` 8→10, `TransferProgressTest.kt` 17→27, `QuotaAndChecksumTest.kt` 33→34, support `EngineTestSupport.kt`. No build/deps/CI/scripts/version changes.

## R34. v0.8 Phase 8n XFER-07 Slice S2: journal generation invalidation and atomic record merge (Partial — Slices S1 + S2 merged; no engine wiring/journal writes/recovery/UI/worker; S3–S6 remain)

- **Status:** **XFER-07 Partial — Slices S1 + S2 merged**; merged locally at `bc69a81` (branch `feature/v1-webdav-sync`, **7 commits ahead of `origin/main` `06ea828`**; no local `main`; docs pending commit/push/CI; **unreleased**, version remains `0.7.0`/10, `v0.7.0` released 2026-12-31 at `fb1a215`, `v0.8.0` pending owner). Commits: `f4b28ca` feature (`feat/v08-xfer07-s2`), `d2e7b85` and `fdcaeed` review fixes (`feat/v08-xfer07-s2-fix`), merge `bc69a81`. **Combined live-rclone verification on merged `bc69a81` passed** (`/tmp/opencode/v08-phase2f-live.log`, `EXIT:0`, BUILD SUCCESSFUL): **1927 total = 1926 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 96 suites**; worktree final `/tmp/opencode/wt/v08-xfer07-s2-fix` `fdcaeed` **92 suites / 1874 total = 1869 passed + 5 skipped** (`/tmp/opencode/v08-xfer07-s2-fix.log`, XML 192.41 s); lint debug+release clean (6 pre-existing hints), debug+androidTest APKs built; main XML total 251.27 s. +23 tests/+1 suite vs base `06ea828` 1851/91 live: new `TransferJournalStoreIntegrationTest` 23 (1.587 s).
- **Delivered:** `journal_generation` main DataStore preference outside `AppState`/`ConfigState`/`ConfigArchive`; `SyncStore.currentJournalGeneration` default 0 + read-failure sentinel `CONFIG_GENERATION_UNAVAILABLE=-1` (negative rejected in apply/isCurrentGeneration, InMemory parity, generation redacted `toString`); atomic generation bumps on successful config import REPLACE/MERGE, rule delete/enabled/identity/scope/account change/record removal-reset, `saveSyncedFiles` removal/reset only, profile delete/account URL-username-auth/`clearRecordsForProfile`/`updateProfiles`, normalized profile auth Basic↔Digest changes via saveProfile/saveProfiles/updateProfiles, orphan-rule profile addition; invalid/blank URL unchanged no bump, unrelated edits no bump, `updateSynced` removals no-bump decision documented/tested; `TransferJournal` generation helpers + `invalidateForGeneration` (schema unchanged); new `sync/TransferJournalMerge.kt` (`JournalRuleBinding`/`JournalCompletion`/`completionsFromEntry`/`JournalMerge.apply`/`JournalCompletionResult`/`JournalMergeStatus`); `Store.applyJournalCompletions` single-edit atomic merge fresh enabled rule/profile/binding/generation (required non-null binding + non-negative generation, `INVALID_REQUEST`/`STALE_GENERATION`), protect paths, corrupt rules/profiles/synced fill-only-if-absent backups in the same atomic edit with raw preserved/backup failure rollback, idempotent upsert/tombstone/removal/integrity/`localUri` semantics, stale/identity/disabled reject, concurrent UI edits preserved, journal store untouched; completion safety guard (older no-op, equal upsert preserves protection/baseline, strictly newer clean transfer clears flags, tombstones preserve integrity/advance timestamps, older/equal protected removals rejected, markers preserve tombstone equal+newer, counts applied/changed accurate, nullable marker numeric fields null preserve unknown vs explicit 0, engine marker insert parity `UPLOAD`/remote baseline `0`/null etag-hash/explicit zero sizes, update preserves remote baseline/unknown local fields); direct `MAX_COMPLETIONS` 256/257; `ConfigArchive` schema unchanged/KDoc only; InMemory parity.
- **Limits:** no engine wiring/journal writes/recovery/UI/worker; S3–S6 remain (S3 engine upload/replace/delete/expiry intents; S4 downloads/conflict stages/sidecar cleanup; S5 best-effort clear/status/UI; S6 XFER-01 parallel); single-process/no cross-process lock; InMemory parity limits; S3/S4 pass binding+generation+protected paths/trim after merge; Android device tests absent; research `/tmp/opencode/xfer07-research.md` (1381 lines).
- **Reviews:** 3 specialist reviews no P0; P1s (stale/upsert completion clearing integrity marker/tombstone/newer baseline; corrupt config backup missing rules/profiles + corrupt synced backup overwriting existing; profile auth Basic↔Digest not bumping generation) and P2s fixed `d2e7b85`/`fdcaeed`; delta verifications no P0/P1 after final marker-tombstone fix (`REVIEW.md` §46).
- **Files/tests:** new main `sync/TransferJournalMerge.kt`; changed main `data/Store.kt`, `sync/TransferJournal.kt`, `sync/ConfigArchive.kt` (KDoc only/schema unchanged); new test `TransferJournalStoreIntegrationTest.kt` 23; support `EngineTestSupport.kt`; S1 tests unchanged. No build/deps/CI/scripts/version changes.

## R35. Historical v0.8 Phase 8o DAV-02 Slice S5: opt-in sync-collection engine flow (Partial — S1–S5 delivered; S6 subsequently delivered in Phase 8p R36; default opt-in off)
- **Status:** **DAV-02 Partial — S1–S5 delivered**; merged locally at `0326321` on `origin/main` docs `629a130` (branch `feature/v1-webdav-sync`, **3 commits ahead of `origin/main` `629a130`**; no local `main`; docs pending commit/push/CI; **unreleased**, version remains `0.7.0`/10, v0.7.0 released 2026-12-31 at `fb1a215`, v0.8.0 pending owner). Commits: `969670d` feature (`feat/v08-dav02-s5`), `5bd017e` review fixes (`feat/v08-dav02-s5-fix`), merge `0326321`. **Combined live-rclone verification on merged `0326321` passed** (`/tmp/opencode/v08-phase2g-live.log`, `EXIT:0`, BUILD SUCCESSFUL): **1963 total = 1962 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 97 suites**; worktree final `/tmp/opencode/wt/v08-dav02-s5-fix` `5bd017e` 97/1963 = 1958 passed + 5 skipped (`/tmp/opencode/v08-dav02-s5-fix.log`, XML 200.08 s); initial S5 `969670d` 97/1953 = 1948 passed + 5 skipped (`/tmp/opencode/v08-dav02-s5.log`, XML 198.77 s); lint debug+release clean (6 hints), debug+androidTest APKs built; main XML total 253.13 s. +36 tests/+1 suite vs base `629a130` 1927/96 live: new `SyncCollectionEngineTest` 33 (6.75 s), changed `SyncCollectionTest` 48→51 (+3, 0.10 s), support `EngineTestSupport.kt`.
- **Delivered:** `FolderRule.useSyncCollection=false` appended per-rule default OFF (excluded from `RuleIdentity`; strict StateCodec corrupt false preserving fields; ConfigArchive strict raw boolean validation/old archive default false/export-import includes; forms/presets/templates preserve stored value, no visible toggle S6; Store `saveRules`/`updateRulesAndSynced` clear only that rule's listing state on any toggle — off→on fresh baseline, true→true preserved, records/tombstones kept). Token-first baseline: `RemoteApi.fetchSyncToken`/`WebDavClient.fetchSyncToken` Depth-0 PROPFIND for `DAV:sync-token` only, strict `SyncCollection.parseSyncTokenPropfind` (root/namespace/self response/propstat/status/duplicate/limits/token validation/redacted `SyncTokenPropfindResult.toString`), token fetched BEFORE authoritative recursive PROPFIND; full-listing raw entries captured including reserved/hidden/encrypted before filtering; baseline via S2 `baselineFromFullListing`/`finishFullReconcile` with fresh `SyncListingBinding.identityFor`, level/counters/timestamps; persisted via S3 atomic commit; unavailable/malformed/missing token → full listing no new state persist + sanitized note; initial token fetch auth 401/403 propagate; transient token-only IOException/non-auth HTTP on fallback proceeds full listing with old state + note; REPORT 403 hard unless valid-sync-token; token PROPFIND 403 graceful `PROPERTY_UNSUPPORTED`; cancellation-aware token body read maps cancel/thread interrupt/predicate IOException→CancellationException (call cancel/thread interrupt abort in-flight; predicate-only cannot interrupt blocked socket mid-call documented). Incremental REPORT: `lastCapabilities.syncCollectionSupported == false` skips REPORT/token with note; unknown/true attempts via S2 pager (`beginIncrementalPaging`/`addPage` bounded/visited tokens; `initialSync=false`, `limit=null`, `origin=null` internally derived); sync-level recursive infinite/non-recursive 1; policy staleness 24 h/50 reports/7 d token age/clock rollback/level mismatch → full reconcile; 404 REPORT falls back existing missing-root creation flow; hard 401/403/429/5xx/IO propagate; fallback/malformed/propsUnavailable/unsupported traversal/truncation-page failure/projection failure → token-first authoritative full PROPFIND; clean fallback/removal confirmation rebuilds reconciled baseline with fresh token via `finishFullReconcile`/`confirmRemovalsWithFullListing` and commits atomically with records so next run resumes incremental; abnormal paused/cancelled/error/safety-blocked/commit mismatch/token unavailable retain old state/token; no remote delete synthesis/pending removals never persisted; any REPORT 404 triggers token-first full confirmation; NO_OP unchanged; projection parity mirrors full listing reserved/hidden/encryption/decryption/collision/remoteDirs/notes/checksum/weak ETag/plaintext-ignored/root and falls back on `SafetyPathException`/IO; tests parity plain/Unicode/hidden/filters/reserved/dirs/encrypted/checksum/reserved delta/removal. Atomic commit: `Store.commitSyncListingAndSyncedIfRule` single DataStore edit records transform matching existing merge + new encoded listing state with fresh enabled rule/profile/identity/opt-in match; only clean non-paused/cancelled/error runs; safety-blocked/paused/cancelled/error/commit-mismatch/concurrent edit-delete leave old state/token + records intact; old token retained so changes replay; records/planner/safety/quota/checksum/resume/hash cache/verify/bandwidth/metrics/diagnostics unchanged; conflict resolution remains full PROPFIND no token changes. Privacy: tokens/paths not in logs/debug/share/archive (sanitized enum notes); ConfigArchive excludes state; listing state device-local private; no UI toggle yet (S6).
- **Limits:** no visible opt-in toggle/help text/server capability wording yet (S6); no live compliant RFC 6578 server verified (rclone lacks REPORT; MockWebServer/fakes only); `origin` derived internally (engine passes null); conflict resolution full PROPFIND; REPORT/token cancellation predicate-only mid-socket limitation; capability explicitly false profiles full-listing + old state retained; fallback/confirmation abnormal retention not individually parameterized in tests; no Compose/device tests; owner decisions pending S6 exposure/help/capability wording; delta P2 notes `fetchSyncToken` KDoc 403/auth wording + missing cancellation cross-reference, token text-length branch reachability.
- **Reviews:** 3 specialist reviews (data-safety/design, implementation, tests/docs) no P0; P1s (cancellation during token-response body read escaped as IOException/RuleRunFailure instead of CancellationException; fallback/removal confirmation retained old snapshot/token with `persistBaseline=false` replaying REPORT→token PROPFIND→full PROPFIND each run until 24 h/7 d staleness) + P2s fixed `5bd017e`; delta verifications no P0/P1 (minor P2 notes above; `REVIEW.md` §47).
- **Files/tests:** changed main `data/Models.kt`, `data/StateCodec.kt`, `data/Store.kt`, `sync/ConfigArchive.kt`, `sync/RuleOverlap.kt` (KDoc), `sync/SyncCollection.kt`, `sync/SyncCollectionClient.kt`, `sync/SyncEngine.kt`, `sync/WebDavClient.kt`, `ui/App.kt` (form preservation), `ui/RuleTemplatesUi.kt`; new test `SyncCollectionEngineTest.kt` 33; changed `SyncCollectionTest.kt` 48→51, support `EngineTestSupport.kt`. No build/deps/CI/scripts/version changes.

## R36. v0.8 Phase 8p DAV-02 Slice S6: incremental sync UI, help and capability wording (Done-with-limits/Partial — S1–S6 delivered; experimental opt-in default off; owner decisions pending)
- **Status:** **DAV-02 Done-with-limits/Partial — S1–S6 delivered**; merged locally at `22323f9` on `origin/main` docs `405ee98` (branch `feature/v1-webdav-sync`, **3 commits ahead of `origin/main` `405ee98`**; no local `main`; docs pending commit/push/CI; **unreleased**, version remains `0.7.0`/10, v0.7.0 released 2026-12-31 at `fb1a215`, v0.8.0 pending owner). Commits: `83404fe` feature (`feat/v08-dav02-s6`), `3375875` review fixes (`feat/v08-dav02-s6-fix`), merge `22323f9`. **Combined live-rclone verification on merged `22323f9` passed** (`/tmp/opencode/v08-phase2h-live.log`, `EXIT:0`, BUILD SUCCESSFUL): **1973 total = 1971 passed + 2 skipped, 0 failures/errors, 99 suites** (skipped = `LiveWebDavTest` precondition 4 pass +1 skip + `LiveSyncCollectionTest` 1 skip dedicated env absent); lint debug+release clean (6 pre-existing hints), debug+androidTest APKs built; main XML total 249.38 s. Delta vs base `405ee98` 1963/97 live (1962 pass +1 skip): **+10 tests/+2 suites** = new `SyncCollectionUiTest` 6 (0.002 s), new `LiveSyncCollectionTest` 1 skipped (0.006 s), `ServerSettingsUiHelpersTest` 14→15 (+1, 0.255 s), `SyncPresentationTest` 29→30 (+1, 0.036 s), `SyncCollectionConformanceTest` 9→10 (+1, 0.452 s). Worktree final S6 fix `3375875` 99/1973 = 1967 passed + 6 skipped (`/tmp/opencode/v08-dav02-s6-fix.log`); initial `83404fe` same counts (copy/doc changes only). No build/deps/CI/scripts/version changes.
- **Delivered:** new pure `ui/SyncCollectionUi.kt`; FolderForm `Remote listing` heading + `Incremental sync (sync-collection, experimental)` toggle default off in conditions section with heading semantics/SwitchRow `Role.Switch` 48 dp; help 1598 chars/trust 548 chars cover RFC 6578 REPORT/DAV:sync-token, advertised-only server requirement, no REPORT during Test connection, automatic full-listing fallback on unsupported protocols/responses/stale 24 h/50 reports/7 d/clock rollback (auth/rate/5xx/network fail normally), bounded paging, full-listing confirmation for removals before local propagation, REPORT never deletes remote, device-local non-exported state cleared on toggle change keeping records, experimental compatibility warning; rule-card chip `Incremental listing (sync-collection)` only enabled; inspector `Remote listing` row always mode/off; conditions/review summaries; snapshot/dirty/save/rebind/reset/canonical save `updateSyncCollection=true`/legacy `preserveRuleSchedulingFields` preserves stored value/templates preserve choice default off (`RuleTemplatesUi` comment only matching unchanged). Capability report/share wording: advertised line `sync-collection: Advertised (not verified) — used when per-rule Incremental sync is enabled; protocol, token, response and 404 fallbacks use full listings, while hard HTTP and network errors surface normally`; not-advertised line `full folder listings are used; per-rule Incremental sync skips token and REPORT requests`; recommendation aligned; quota/lock/checksum lines unchanged; share/copy sanitized static booleans only no URLs/tokens/paths/credentials; probe/Test connection unchanged/no automatic REPORT/no capability verification. `SyncCollectionConformanceTest` 10 stale header/comments updated + small `WebDavClient` MockWebServer transport check exact REPORT body/Depth/Content-Type/path/initial+removed shapes/no DELETE (2 REPORTs). New `LiveSyncCollectionTest` 1 skipped dedicated env vars `WEBDAV_TEST_SYNC_COLLECTION_URL`/`_USER`/`_PASSWORD`; read-only token PROPFIND + REPORT smoke; skips only env absent/token `PROPERTY_UNSUPPORTED`/REPORT `UNSUPPORTED_PROTOCOL`/405/501, fails malformed/invalid token/parse/protocol/other fallback, no secrets logged, rclone unsupported skips, smoke only not compliance proof/only unchanged `SyncLevel.ONE`. Changed `ServerSettingsUiHelpersTest` 15, `SyncPresentationTest` 30; removed dead test-only helpers; stale Models/SyncListingState KDoc updated.
- **Limits:** experimental per-rule toggle default off; fallback limited to unsupported protocols/token/response/404 cases, hard 401/non-token 403/429/5xx/network/I/O surface as normal sync errors; unknown capability attempts REPORT/token while advertised false skips; clean fallback/removal confirmation rebuilds baseline with fresh token atomically while abnormal runs retain old state/token; tokens/paths not logged/shared/archived; no live compliant RFC 6578 server verified (rclone lacks REPORT; dedicated env absent skips; MockWebServer/raw OkHttp/fakes primary); no Compose/device UI tests; capability advertised-not-verified/no automatic REPORT probe/no capability verification; default off preserves behavior; delta verification minor P2 copy precision notes summary unqualified automatic fallback, 507-limit nuance, inspector row wording comments.
- **Owner decisions pending (documented, not made):** experimental toggle visible per rule vs advanced/feature-flag placement; final wording/trust presentation; templates own switch vs preserve choice only; fallback notes beyond logs/notifications; live compliant server/Compose/device tests; capability advertised-not-verified/no automatic REPORT probe; default off preserves behavior.
- **Reviews:** 3 specialist reviews (UX/design/data-safety, implementation, tests/docs) no P0/P1 code; P1 in UX review was docs absent/stale in branch relative to target `405ee98` (resolved by merging onto main preserving S5 docs and this S6 docs commit); P2s fixed `3375875` (copy accuracy fallback/hard-error classification, unknown capability behavior, baseline rebuild vs old-state wording, capability line no nested parens/overclaim, sanitized share/not-advertised/recommendation alignment, dead helper removal, stale KDoc, `LiveSyncCollectionTest` skip/fail matrix/no secrets, accurate `SyncPresentationTest` names); delta verification no P0/P1 (minor P2 copy precision notes above; `REVIEW.md` §48).
- **Files/tests:** new main `ui/SyncCollectionUi.kt`; changed main `ui/App.kt`, `ui/RuleTemplatesUi.kt`, `ui/ServerSettingsUi.kt`, `data/Models.kt` (KDoc), `sync/SyncListingState.kt` (KDoc); new tests `SyncCollectionUiTest.kt` 6, `LiveSyncCollectionTest.kt` 1 skipped; changed `ServerSettingsUiHelpersTest.kt` 14→15, `SyncPresentationTest.kt` 29→30, `SyncCollectionConformanceTest.kt` 9→10; no build/deps/CI/scripts/version changes. Then-in-flight unmerged worktree ARCH-03 Slice B2 `v08-arch03-b2-fix` from `1843999` (subsequently merged as Phase 8q `56f09c5`; reviews no P0, P1s/P2s fixed `8bdcf44`/`9315799`).

## R37. v0.8 Phase 8q ARCH-03 Slice B2: sequential job-stage executor and RuleRecordCommitter wiring (Partial — Slice A + B1 + B2 merged; workers 1/1; no settings/UI/parallel; C/D v0.9 remain)
- **Status:** **ARCH-03 Partial — Slice A + B1 + B2 merged**; merged locally at `56f09c5` on `origin/main` docs `0349a82` (branch `feature/v1-webdav-sync`, **4 commits ahead of `origin/main` `0349a82`**; no local `main`; docs pending commit/push/CI; **unreleased**, version remains `0.7.0`/10, v0.7.0 released 2026-12-31 at `fb1a215`, v0.8.0 pending owner). Commits: `1843999` (`refactor: drive engine phases through sequential job executor`, `feat/v08-arch03-b2`) + `8bdcf44` (`fix: harden B2 conflict, validation and progress boundaries`) + `9315799` (`fix: correct expiry stop boundary and paused conflict phase`, `feat/v08-arch03-b2-fix`), merge `56f09c5`. Combined live-rclone verification on merged `56f09c5` passed (`/tmp/opencode/v08-phase2i-live.log`, `EXIT:0`, BUILD SUCCESSFUL): **2007 total = 2005 passed + 2 skipped, 0 failures/errors, 100 suites** (skipped = `LiveWebDavTest` precondition 4 pass +1 skip + `LiveSyncCollectionTest` 1 skip dedicated env absent); lint debug+release clean (6 pre-existing hints), debug+androidTest APKs built; main XML total 253.98 s; worktree final B2 fix `9315799` 98/1997 = 1992 passed + 5 skipped (`/tmp/opencode/v08-arch03-b2-fix.log`), initial B2 `1843999` 98/1978 = 1973 passed + 5 skipped.
- **Delivered:** new `sync/RuleJobExecutor.kt` wraps existing `JobScheduler` hardcoded 1 upload/1 download workers (`FailurePolicy.FAIL_FAST` only for escaping stage/hook/cancel errors; per-action failures caught inside engine handlers continue), builds canonical `AtomicJobGroup` per planned path via `JobStages.forKind` preserving Planner order/duplicate paths, fail-closed PathKey account/root/local binding invalid identities/paths/roots, extraPaths same binding/>15 fail-closed; pre-validates groups before scheduler/stages/hooks; stage-index-aware stop boundaries (ordinary actions stop before PREFLIGHT once atomic body started; conflicts `{0,5,7}` COPY_LOCAL start/copy commit safe boundary/restore start with deferred restore safe stop after COMMIT_COPY; expiry `{0,2}` delete boundary with final `shouldStop` before `fs.delete`; COMMIT index not a stop point); phases uploads PREFLIGHT→UPLOAD (verify inside uploadFile)→VERIFY_UPLOAD no-op→COMMIT, downloads/replace PREFLIGHT guards + atomic downloadFile inside DOWNLOAD/PROMOTE_LOCAL + COMMIT, replace uploads PREFLIGHT verify/stop/TRASH_REMOTE fallback/UPLOAD→VERIFY_UPLOAD→COMMIT non-stoppable after trash, deletes PREFLIGHT baseline/root/hash safety/VERIFY_BASELINE/TRASH/COMMIT after verified trash, conflicts integrity/non-keep-both resolved/skip/fail/committed/deferred marking only on actual outcome (stopped-before-copy kept unresolved/log/protected), keep-both COPY_LOCAL→UPLOAD→COMMIT_COPY commits copy record then deferred restore/PROMOTE_LOCAL→COMMIT, expiry fresh PREFLIGHT rule/provider/root/VERIFY_BASELINE protected/other-rule/hash/DELETE_LOCAL+tombstone/halt skips remaining groups without hooks; escaping non-cancel stage/hook failures persist completed records/removals/tombstones NonCancellable before rethrow no S5 listing advance; cancellation partial merge NonCancellable; remote trash naming+MOVE serialized per trash dir mutex cleared with local mutexes; per-phase action maps ConcurrentHashMap; thread-safe RuleRunList/Set/Map wrapper semantics/read-only snapshots/testSchedulerHooks `@Volatile`; canonical stage no-op stub mappings documented. `RuleRecordCommitter` wired: `commitBatch(records, overrideCommit)` records-only forced merge callback including empty batches for prune/tombstone/baseline refresh (no hash flush); `flushHashOnly()` independent never retries failed records; one committer per rule run no auto-flush mid-run same persistence timing/write counts; non-S5 merges via `Store.updateSyncedIfRule`, S5 merges via single callback `commitSyncListingAndSyncedIfRule` preserving atomic listing+records; fresh rule/identity/account/opt-in rechecks/rejection unchanged; HashCacheSession checkpoints/flushes via committer hash queue same mutex; `mergeRuleRecords` null-committer fallback retained; planning-time `deps.store.updateSynced` stale-filter prune and explicit `resolveConflicts` direct Store writes unchanged.
- **Limits:** ARCH-03 Slice A+B1+B2 sequential only (workers hardcoded 1/1, default sequential, no settings/parallel/Models/UI changes, no observable sequential behavior change, no Compose/device tests); RuleJobExecutor directly constructs canonical groups (`JobGraphBuilder` rejects duplicate paths/lacks dynamic fields/conflict-copy names/encrypted folder caches/late conflicts); conflict-copy runtime path key not scheduler-lock-covered (B2 sequential only); parallel worker pools/settings/UI/fail-fast policy/per-call retry attribution deferred C/D; `ensureLocalDir`/`ensureRemoteDir` compound check-then-act and `RuleRunMap` cross-key/phase-local states need single-flight/pre-creation before >1 workers; diagnostics/progress/bandwidth/remote-client parallel hardening C/D; canonical stage no-op stubs documented; check-then-act limitations documented; owner decisions pending ARCH-03 defaults/UI/thermal/failure/Digest/archive/parallel scope/AUTH breaker/cut (research `/tmp/opencode/arch03-xfer01-research.md` 344 lines) and DAV-02 S6 exposure/help/trust/templates/fallback notes.
- **Reviews:** 3 specialist reviews (data-safety/design, implementation, tests/docs) no P0; P1s fixed `8bdcf44` (conflict pause/cancel between PREFLIGHT and COPY_LOCAL dropped conflict from unresolved/summary/log because handled mark set in preflight while COPY_LOCAL stoppable-before; `RuleJobExecutor.runPhase` ignored `ScheduleResult.validationErrors` fail-open clean phase/S5 token advance; lossy PathKey fallbacks lost account/root/local identity/collisions and invalid remote path mapped root `""`); P2s fixed `8bdcf44` (FAIL_FAST vs CONTINUE KDoc; extra stop boundaries after preflight skipped mutations old loop completes/progress stale; observeControl side effects before non-stoppable stages; escaping stage/hook failure dropped earlier completed records; expiry halt scheduled no-op groups; conflict-copy extra path key not group lock; RuleRunList/Map API/views/phase-local unguarded maps; commitBatch KDoc contradiction; testSchedulerHooks visibility; weak encrypted golden/single-path injection; committer commitBatch failure tests; executor edges); delta found two remaining P1s fixed `9315799` (expiry pre-delete boundary off-by-one `{0,3}`→`{0,2}` with final `shouldStop` before `fs.delete`; paused progress overwritten by CONFLICT phase guard enterPhase `stopReason==null`) plus P2s fixed `9315799` (extraPaths >15 fail-closed, blank localTreeUri invalid, runPhase pre-validates before scheduler/no hooks on invalid, RuleRunList.addAll index validation, tests); final quick delta no P0/P1/P2 (`REVIEW.md` §49).
- **Files/tests:** new main `sync/RuleJobExecutor.kt`; changed main `sync/SyncEngine.kt`, `sync/RuleRecordCommitter.kt`; new test `Arch03B2EquivalenceTest.kt` 30 (3.918 s); changed test `RuleRecordCommitterTest.kt` 15→19 (+4, 0.089 s); main delta vs base `0349a82` 1973/99 live (1971 pass +2 skip): **+34 tests/+1 suite**; no build/deps/version/CI changes.

## R38. v0.8 Phase 8r XFER-07 Slice S3a: opt-in engine write-ahead transfer journal recording (Partial — Slices S1 + S2 + S3a merged; no replay/reconciliation/S2 completion merge yet; S3b–S6 remain; journal disabled default)

- **Status:** **XFER-07 Partial — Slices S1 + S2 + S3a merged**; merged locally at `46d03f1` on `origin/main` docs `1e3fa00` (branch `feature/v1-webdav-sync`, **7 commits ahead of `origin/main` `1e3fa00`**; no local `main`; docs pending commit/push/CI; **unreleased**, version remains `0.7.0`/10, v0.7.0 released 2026-12-31 at `fb1a215`, v0.8.0 pending owner). Commits: `35602e9` (`feat: add optional engine write-ahead journal recording`, `feat/v08-xfer07-s3a`) + `d31602a` (`fix: make journal trash intents durable and fail-closed`) + `32ea1bc` (`fix: verify prepared local trash names and fail safe on provider rename`, `feat/v08-xfer07-s3a-fix`), merge `46d03f1`. Combined live-rclone verification on merged `46d03f1` passed (`/tmp/opencode/v08-phase2j-live.log`, `EXIT:0`, BUILD SUCCESSFUL): **2091 total = 2089 passed + 2 skipped, 0 failures/errors, 102 suites** (skipped = `LiveWebDavTest` precondition 4 pass +1 skip + `LiveSyncCollectionTest` 1 skip dedicated env absent); lint debug+release clean (6 pre-existing hints), debug+androidTest APKs built; main XML total 350.68 s; worktree final `32ea1bc` 101 suites/2076 total = 2070 passed + 6 skipped (`/tmp/opencode/v08-xfer07-s3a-fix.log`; XML 203.52 s).
- **Delivered:** new `sync/TransferJournalRecorder.kt`; `EngineDeps.journalStore: TransferJournalStore? = null` default disabled (productionDeps remains null/disabled, documented); `EngineDeps.journalHooks` test-only; per-rule `start` loads journal/fresh generation via `Store.currentJournalGeneration` negative sentinel fail-closed/invalidates generation-binding-disabled-missing rules/marks stale ACTIVE INTERRUPTED/creates ACTIVE run/prunes with reserved slot; `beginIntent` durably persists `IN_FLIGHT`/`REMOTE_TRASH_INTENT` before side effects fail-closed store/schema/cap/generation/prior protected conflict; `updateStage` `REMOTE_TRASH_INTENT→REMOTE_TRASHED→IN_FLIGHT`; `recordOutcome` `VERIFIED_DONE` before engine record merge; `recordFailure` `FAILED`/`AMBIGUOUS` allowlisted error class incl. `clearBackupRef`; `recordIntegrityMarker`; finish statuses/trim current-run `VERIFIED_DONE`/`INTEGRITY_MARKER` only after clean successful record merge; paused/cancelled/error/safety-blocked/failed-commit/interrupted retain entries. `SyncEngine` journaled write-ahead intents/outcomes for uploads, replace uploads (strong ETag/trash fallback), remote deletes, local deletes and expiry deletes; precomputed durable remote/local trash destinations persisted in intent before MOVE/rename and reused by actual moves (encrypted refs/reservation cleanup/conflict fail-safe); local provider auto-rename fails closed on listing errors/under-lock revalidation/exact target verified after rename/mismatch restores original path or protected `AMBIGUOUS` actual safe suffixed trash ref (records/tombstones never advanced/data preserved)/copy fallback rejects provider-renamed copies; records existing engine merge/committer/S5 path via `onRecordMerge` observation only; no S2 completion merging/recovery in S3a; pre-existing pending entries/prior-run protection; trim only after engine merge/S5 token commit; privacy allowlist sizes/mtimes/SHA-256/printable ETag/logical paths/refs no URLs/credentials/secrets/bodies/approvals, redacted toString, archive/debug exclusion.
- **Tests/reviews:** `TransferJournalEngineTest` 69 (3.384 s); support `EngineTestSupport.kt`; delta vs base `1e3fa00` **+69 tests/+1 suite**; worktree final `32ea1bc` 101/2076 = 2070 passed + 6 skipped. 3 specialist reviews (data-safety/design, implementation, tests/docs) no P0; P1s/P2s fixed `d31602a`: outcome-write failure then failure handler transitioned durable IN_FLIGHT→FAILED on recovered store contradicting last-intent contract; `start()` never pruned bounds so 9th ACTIVE header rejected CAP_EXCEEDED stuck journal/fail-closed every mutation; pre-MOVE/delete trash references not durable (replace-upload/delete-remote/delete-local/expiry intents null backupRef, crash after side effect before REMOTE_TRASHED/outcome unrecoverable); broad prior-run protection (different actions/VERIFIED_DONE overwritten); invalid backupRef sanitize/drop; replace-upload stale record localHash snapshot; unbounded knownStages/failed-write maps; post-side-effect outcome failure quota/hash bookkeeping; failed record merge zero errors marked FINISHED instead of INTERRUPTED; disabled parity/prior-run transaction/test gaps/crash matrix. Local provider auto-rename/collision suffix mismatch P1 found in delta fixed `32ea1bc`: `prepareLocalTrashName` fails closed on listing errors; prepared move lock revalidates strict listing/target absent/source present; exact target verified after rename; mismatch attempts restore original path (restore success FAILED backupRef cleared; restore failure protected AMBIGUOUS with actual safe suffixed trash ref); copy fallback rejects provider-renamed copies; recorder `recordFailure clearBackupRef`; remote prepared move pre-move/conflict failures clear never-created backupRef, transport ambiguous keeps ref, KDoc 4 attempts exact/no retry; tests. Final quick delta no P0/P1 (minor P2 notes: `recordFailure` sanitizes supplied backupRef before clearBackupRef; KDoc minor; coverage gaps remote transport keep ref/copy-fallback rename/recorder clearBackupRef unit; DELETE_REMOTE transport failure recorded FAILED not AMBIGUOUS but ref preserved; `REVIEW.md` §50).
- **Limits/owner decisions:** S3a records/recovery-ready state only — no replay/reconciliation/S2 `applyJournalCompletions` merge yet (S3b); downloads/conflict-copy/restore/explicit `resolveConflicts`/temp-sidecar-spool cleanup/`pendingCleanup` header not journaled (S4/S5); journal disabled default/production wiring owner decision; retention/TTL confirmation and recovery UX owner decisions pending; no recovery of INTERRUPTED/AMBIGUOUS/REMOTE_TRASHED yet; pre-existing pending entries can block intents fail-closed until S3b; expiry N/A backupRef; no docs changes in code commits.
- **Files/tests:** new main `sync/TransferJournalRecorder.kt`; changed main `sync/SyncEngine.kt`; new test `TransferJournalEngineTest.kt` 69; support `EngineTestSupport.kt`; no build/deps/version/CI/scripts changes.

## R39. v0.8 Phase 8s DAV-07 L2: persisted advisory lock capabilities, root capability parsing and probe fallback (Research — L1 + L2 capability layer delivered; no engine locking; engine go/no-go pending)

- **Status:** **DAV-07 Research/L1+L2 capability layer**; merged locally at `5c17762` on `origin/main` docs `1e3fa00` (branch `feature/v1-webdav-sync`, **7 commits ahead of `origin/main` `1e3fa00`**; no local `main`; docs pending commit/push/CI; **unreleased**, version remains `0.7.0`/10, v0.7.0 released 2026-12-31 at `fb1a215`, v0.8.0 pending owner). Commits: `d7fece3` (`feat: persist lock capabilities and report advisory lock support`, `feat/v08-dav07-l2`) + `4fb19eb` (`fix: harden lock capability parsing and fallback handling`, `feat/v08-dav07-l2-fix`), merge `5c17762`. Combined live-rclone verification on merged `46d03f1` passed (`/tmp/opencode/v08-phase2j-live.log`, `EXIT:0`, BUILD SUCCESSFUL): **2091 total = 2089 passed + 2 skipped, 0 failures/errors, 102 suites**; main XML total 350.68 s; worktree final `4fb19eb` 101 suites/2022 total = 2016 passed + 6 skipped (`/tmp/opencode/v08-dav07-l2-fix.log`; XML 479.16 s).
- **Delivered:** `ServerCapabilities` tri-state persisted `exclusiveWriteLockSupported`/`sharedWriteLockSupported`/`lockDiscoverySupported` Boolean? null unknown; derived fail-closed `lockCoordinationSupported = unlockSupported && lockDiscoverySupported == true && exclusiveWriteLockSupported == true`; custom serializer persists normalized derived boolean/ignores forged/recomputes on decode/non-boolean rejection/legacy missing null/false; existing lockSupported/unlockSupported unchanged; compat constructors/copy overloads; `PropfindParser.RootCapabilityProps` strict lock booleans + malformed flags via DavLock multistatus parsers root href, loose legacy supportedLockScopes retained; `DavLock.supportsSharedWriteLock`; `WebDavClient.probeCapabilities` requests `<lockdiscovery/>`, strict 2xx valid incl zero active locks true, 404/absent/malformed false, null only root props unavailable; notes advisory-only scopes/discovery + “not used by sync engine”; no tokens/hrefs persisted; probe non-mutating/bounded/no LOCK; rclone noncompliant 404/bare tokens → coordination false; ConfigArchive validation; UI sanitized “Locking (advisory)” section/recommendations/share, dialog dynamic; quota/checksum/sync-collection lines unchanged; Depth-1/large malformed multistatus root-only bounded XML isolation preserving root namespace declarations; one-time legacy PROPFIND body fallback on HTTP 400/405/501 at each depth without `<lockdiscovery/>` preserving quota/ETag/legacy results with strict lock fields null/unknown/static note, no retry on 401/403/429/5xx/redirect/network/cancel.
- **Tests/reviews:** new `DavLockCapabilityTest` 13 (121.620 s; includes 120.18 s non-retry wait test), changed `ConfigArchiveTest` 47→48 (51.989 s), `ServerSettingsUiHelpersTest` 15→16 (0.182 s), unchanged-count `ServerCapabilitiesTest` 16 (0.633 s)/`WebDavClientConformanceTest` 13 (0.569 s), support `EngineTestSupport.kt`; delta vs base `1e3fa00` **+15 tests/+1 suite**. 3 specialist reviews (spec/data-safety, implementation, tests/docs) no P0/P1 code; docs-accuracy P1 (live-env pass/skip delta caveat) documented; P2s fixed `4fb19eb`: strict persisted booleans using non-null JsonElement sentinel fields distinguishing legacy missing vs explicit JSON null (explicit null/strings/numbers/objects/arrays rejected SerializationException; nullable fields omitted on encode `@EncodeDefault(NEVER)`); unreachable/tautological coordination guard removed/document serializer guarantee + honest forged normalization tests; recommendation ordering prioritizes derived full coordination/`anyLockingAdvertised` so forged `lockSupported=false` with true prerequisites reports full coordination not “does not advertise locking”; Depth-1/large/malformed multistatus root-only bounded XML isolation preserving root namespace declarations so >256 siblings/>256 KiB/malformed siblings no longer degrade valid root flags; one-time legacy PROPFIND body fallback on HTTP 400/405/501 at each depth without `<lockdiscovery/>` preserving quota/ETag/legacy results with strict lock fields null/unknown/static note, no retry 401/403/429/5xx/redirect/network/cancel; tests. Delta verification no P0/P1 (minor P2 notes: no dedicated oversized isolated-root probe test; fallback non-retry matrix missing explicit redirect/cancel though code/other tests cover; `legacyFallbackCode` recorded only when legacy probe ok; `REVIEW.md` §51).
- **Limits/owner decisions:** no engine lock acquisition/client LOCK-UNLOCK/rule opt-in toggle/lease persistence/active lock detail; engine coordination research/deferred owner go/no-go pending; no shared/collection engine locks; no live compliant lock server verified; advertised-vs-verified fail-safe; compatibility fallback leaves strict lock fields unknown; owner decisions pending engine go/no-go, noncompliant server policy, UI visibility for lock details beyond sanitized advisory booleans, templates/opt-in exposure if engine locking approved; no docs changes in code commits.
- **Files/tests:** changed main `sync/ServerCapabilities.kt`, `sync/PropfindParser.kt`, `sync/DavLock.kt`, `sync/WebDavClient.kt`, `sync/ConfigArchive.kt`, `ui/ServerSettingsUi.kt`; new test `DavLockCapabilityTest.kt` 13; changed tests `ConfigArchiveTest.kt` 47→48, `ServerSettingsUiHelpersTest.kt` 15→16, `ServerCapabilitiesTest.kt`, `WebDavClientConformanceTest.kt`, support `EngineTestSupport.kt`; no build/deps/version/CI/scripts changes.

## Non-goals for v1
- Real-time/instant sync on file change (polling only; SAF folders have no
  reliable change events). "Insta-sync" = manual immediate run.
- Automatic newer-wins conflict policy (conflicts stay explicit; opt-in
  keep-both copies and trash-backed resolution only), versioning, shareable
  links, non-WebDAV backends.
- Direct `/sdcard` path typing: Android scoped storage requires the SAF
  folder picker.
- Nextcloud-specific protocols (OAuth, provider chunked-upload endpoints)
  and generic WebDAV resumable uploads/chunking (downloads do support
  cross-run resume under strong ETag + known size, Batch A `454036b`/v0.8 Phase 8d `6028808` authenticated v2 sidecar).
- iOS/desktop clients.

## Status (v0.8 Phases 8s + 8r merged locally at `46d03f1`, unreleased, version remains `0.7.0`/10, `v0.8.0` pending owner; branch `feature/v1-webdav-sync`, **7 commits ahead of `origin/main` `1e3fa00`**, no local `main`; docs pending commit/push/CI; combined live-rclone verification on merged `46d03f1` passed (`/tmp/opencode/v08-phase2j-live.log`, `EXIT:0`, BUILD SUCCESSFUL): 2091 total = 2089 passed + 2 skipped, 0 failures/errors, 102 suites (skipped = `LiveWebDavTest` precondition 4 pass +1 skip + `LiveSyncCollectionTest` 1 skip dedicated env absent); lint debug+release clean (6 hints), debug+androidTest APKs built; main XML total 350.68 s; worktrees final L2 fix `4fb19eb` 101/2022 (2016+6), final S3a `32ea1bc` 101/2076 (2070+6); +84 tests/+2 suites vs base `1e3fa00` 2007/100 live (2005+2): DAV-07 L2 +15/+1 (new `DavLockCapabilityTest` 13, `ConfigArchiveTest` 47→48, `ServerSettingsUiHelpersTest` 15→16), XFER-07 S3a +69/+1 (new `TransferJournalEngineTest` 69); reviews 3 specialist each no P0, L2 docs P1 documented/P2s fixed `4fb19eb`, delta no P0/P1 (minor P2 notes; `REVIEW.md` §51); S3a P1s/P2s fixed `d31602a`, local rename P1 fixed `32ea1bc`, final quick delta no P0/P1 (minor P2 notes; `REVIEW.md` §50); research `/tmp/opencode/arch03-xfer01-research.md` + `/tmp/opencode/xfer07-research.md` + `/tmp/opencode/dav02-dav07-research.md`; historical Phase 8q at `56f09c5` 2007/100 (`REVIEW.md` §49), Phase 8p at `22323f9` 1973/99 (`REVIEW.md` §48), Phase 8o at `0326321` 1963/97 (`REVIEW.md` §47), Phases 8m/8n at `bc69a81` 1927/96 (`REVIEW.md` §§45–46), Phases 8i–8l at `906074b` 1851/91 (`REVIEW.md` §§41–44), Phase 8h at `13e95a1` 1707/83 (`REVIEW.md` §40); historical Phase 8f/8g at `1d00641`/docs `5606fbe` 1671/82 (`REVIEW.md` §§38–39); historical Phase 8d/8e at `6028808`/docs `09e2004` 1584/79 (`REVIEW.md` §§36–37); historical Phase 8c at `122dec4`/docs `983898e` 1525/75 (`REVIEW.md` §§33–35); historical Phase 8b at `8ab3752`/docs `f100017` 1402/70; Phase 1 at `c88a7b9`/`7781f62` 1347/68; historical release baseline v0.7.0 released 2026-12-31 at `fb1a215`, tag `v0.7.0` remains there; pre-v0.8 mainline `81ccd57` post-release QA-07 parser hotfix CI green `52927249026`, then post-release docs `7017f67`; prior v0.6.0 released 2026-12-29 at `f4ce09a`; prior v0.5.1 released 2026-12-28 at `727cb39`)

Implemented: all R1–R39 above, including **v0.8 Phase 8s** at `5c17762` (R39 DAV-07 L2 advisory lock capability layer Research/L1+L2; no engine locking; go/no-go pending), **v0.8 Phase 8r** at `46d03f1` (R38 XFER-07 Slice S3a opt-in engine write-ahead journal recording Partial S1+S2+S3a; disabled default; S3b–S6 remain), **v0.8 Phase 8q** at `56f09c5` (R37 ARCH-03 Slice B2 sequential job-stage executor + `RuleRecordCommitter` wiring Partial A+B1+B2; workers 1/1; no settings/UI/parallel; C/D v0.9 remain), **v0.8 Phase 8p** at `22323f9` (R36 DAV-02 S6 experimental UI/help/capability wording/live skip Done-with-limits/Partial S1–S6; default opt-in off; owner decisions pending exposure/help/trust/templates/fallback notes) and **v0.8 Phase 8o** at `0326321` (R35 DAV-02 S5 engine opt-in flow Partial S1–S5), plus **v0.8 Phases 8m/8n** at `bc69a81` (R33 ARCH-03 Slice B1 thread-safe engine support primitives/wiring, R34 XFER-07 Slice S2 journal generation invalidation + atomic record merge; commits `61b9c70`/`be482dc` merge `7e02e47`, `f4b28ca`/`d2e7b85`/`fdcaeed` merge `bc69a81` on `origin/main` docs `06ea828`; **unreleased**, version remains `0.7.0`/10, `v0.8.0` pending owner). Historical **v0.8 Phases 8i–8l** at `906074b` (R29 ARCH-03 Slice A primitives, R30 XFER-07 Slice S1 journal model/store, R31 DAV-02 S3 listing state persistence, R32 DAV-02 S4 REPORT transport; commits `d77d9ac`/`5f7becc` merge `637cf96`, `8636c97`/`26505bd`/`682b90c`/`4ea42f9` merge `5f46d49`, `b43b7bd`/`0ce5d37` merge `f920339`, `4bcd74a`/`4427fee` merge `906074b` on `origin/main` docs `3e5eb7f`; **unreleased**, version remains `0.7.0`/10, `v0.8.0` pending owner). Historical **v0.8 Phase 8h** at `13e95a1` (R28 SYNC-02 remote content verification Done-with-limits/Partial; commits `b1c0672`/`25a9dd3`/`1f3d942` merge `13e95a1` on `origin/main` docs `5606fbe`; **unreleased**, version remains `0.7.0`/10, `v0.8.0` pending owner). Historical **v0.8 Phase 8f/8g** at `1d00641` (commits DAV-02 S2 `21cef20`/`e383389` merge `18036ef`; SYNC-01/ARCH-04 `b567dc8`/`69bb1f4`/`8217cc1` merge `1d00641` on `origin/main` docs `09e2004`; **unreleased**, version remains `0.7.0`/10, `v0.8.0` pending owner):
- **XFER-07 Slice S3a Partial (R38):** new `sync/TransferJournalRecorder.kt`; `EngineDeps.journalStore: TransferJournalStore? = null` default disabled (productionDeps null), `EngineDeps.journalHooks` test-only; per-rule start generation negative sentinel fail-closed/invalidation/stale ACTIVE INTERRUPTED/ACTIVE run/prune reserved slot; beginIntent durable IN_FLIGHT/REMOTE_TRASH_INTENT before side effects fail-closed store/schema/cap/generation/prior protected conflict; updateStage transitions; recordOutcome VERIFIED_DONE before engine record merge; recordFailure FAILED/AMBIGUOUS allowlisted error class incl clearBackupRef; recordIntegrityMarker; finish statuses/trim current-run VERIFIED_DONE/INTEGRITY_MARKER only after clean successful record merge; paused/cancelled/error/safety-blocked/failed-commit/interrupted retain entries; SyncEngine journaled uploads/replace uploads/remote deletes/local deletes/expiry deletes; precomputed durable remote/local trash destinations persisted in intent before MOVE/rename and reused by actual moves; local provider auto-rename/listing revalidation under lock/exact target verified/mismatch restore original or protected AMBIGUOUS actual safe suffixed ref/copy fallback rejects renamed copies; records existing engine merge/committer/S5 path via onRecordMerge observation only; no S2 completion merge/recovery in S3a; pre-existing pending entries/prior-run protection; trim only after engine merge/S5 token commit; privacy allowlist/no URLs/credentials/secrets/bodies/approvals, redacted toString, archive/debug exclusion. Tests `TransferJournalEngineTest` 69 at 3.384 s. Limits: S3a records/recovery-ready state only — no replay/reconciliation/S2 `applyJournalCompletions` merge yet (S3b); downloads/conflict-copy/restore/explicit `resolveConflicts`/temp-sidecar-spool cleanup/`pendingCleanup` header not journaled (S4/S5); journal disabled default/production wiring owner decision; no recovery of INTERRUPTED/AMBIGUOUS/REMOTE_TRASHED yet; pre-existing pending entries can block intents fail-closed until S3b; expiry N/A backupRef; retention/TTL confirmation/recovery UX owner decisions pending; P2 notes recordFailure sanitize supplied backupRef before clear/K-Doc/coverage gaps remote transport keep-ref/copy-fallback rename/recorder clearBackupRef/DELETE_REMOTE transport failure FAILED not AMBIGUOUS but ref preserved; `REVIEW.md` §50.
- **DAV-07 L2 Research capability layer (R39):** `ServerCapabilities` tri-state persisted `exclusiveWriteLockSupported`/`sharedWriteLockSupported`/`lockDiscoverySupported` Boolean? null unknown; derived fail-closed `lockCoordinationSupported = unlockSupported && lockDiscoverySupported == true && exclusiveWriteLockSupported == true`; custom serializer persists normalized derived boolean/ignores forged/recomputes on decode/non-boolean rejection/legacy missing null/false; existing lockSupported/unlockSupported unchanged; compat constructors/copy overloads; `PropfindParser.RootCapabilityProps` strict lock booleans + malformed flags via DavLock multistatus parsers root href, loose legacy supportedLockScopes retained; `DavLock.supportsSharedWriteLock`; `WebDavClient.probeCapabilities` requests `<lockdiscovery/>`, strict 2xx valid incl zero active locks true, 404/absent/malformed false, null only root props unavailable; notes advisory-only scopes/discovery + “not used by sync engine”; no tokens/hrefs persisted; probe non-mutating/bounded/no LOCK; rclone noncompliant 404/bare tokens → coordination false; ConfigArchive validation; UI sanitized “Locking (advisory)” section/recommendations/share, dialog dynamic; quota/checksum/sync-collection lines unchanged; Depth-1/large/malformed multistatus root-only bounded XML isolation preserving root namespace declarations; one-time legacy PROPFIND body fallback on HTTP 400/405/501 at each depth without `<lockdiscovery/>` preserving quota/ETag/legacy results with strict lock fields null/unknown/static note, no retry 401/403/429/5xx/redirect/network/cancel. Tests `DavLockCapabilityTest` 13 at 121.620 s, changed `ConfigArchiveTest` 47→48 at 51.989 s/`ServerSettingsUiHelpersTest` 15→16 at 0.182 s. Limits: no engine lock acquisition/client LOCK-UNLOCK/rule opt-in toggle/lease persistence/active lock detail/shared or collection locks; engine coordination research/deferred owner go/no-go pending; no live compliant lock server; advertised-vs-verified fail-safe; compatibility fallback leaves strict lock fields unknown; P2 notes no dedicated oversized isolated-root probe test/fallback non-retry matrix missing explicit redirect/cancel (code/other tests cover)/legacyFallbackCode only when legacy probe ok; `REVIEW.md` §51.
- **DAV-02 S6 Done-with-limits/Partial (R36):** experimental per-rule toggle `Incremental sync (sync-collection, experimental)` default off (`FolderRule.useSyncCollection=false` not `RuleIdentity`), heading `Remote listing`/SwitchRow `Role.Switch` 48 dp in conditions section, help 1598 chars/trust 548 chars, chip only enabled/inspector always/review+conditions summaries, snapshot/dirty/save/rebind/reset/canonical save `updateSyncCollection=true`/legacy preserve/templates preserve choice, capability advertised-not-verified wording `sync-collection: Advertised (not verified) — used when per-rule Incremental sync is enabled; protocol, token, response and 404 fallbacks use full listings, while hard HTTP and network errors surface normally` + aligned not-advertised/recommendation, quota/lock/checksum unchanged, sanitized static share/copy, probe/Test connection unchanged/no automatic REPORT/no capability verification, `LiveSyncCollectionTest` 1 skipped dedicated env vars read-only smoke, `SyncCollectionConformanceTest` 10 + REPORT MockWebServer checks, `SyncCollectionUiTest` 6; limits experimental default off/owner decisions pending exposure/help/trust/templates/fallback notes, fallback limited protocol/token/response/404 cases (hard 401/non-token 403/429/5xx/network/IO surface normally), unknown capability attempts REPORT/token while advertised false skips, baseline rebuild vs abnormal old state retained, no live compliant server (rclone lacks REPORT; dedicated env absent skips; MockWebServer/raw OkHttp/fakes primary), `LiveSyncCollectionTest` smoke only/not compliance proof/only unchanged `SyncLevel.ONE`, no Compose/device UI tests, tokens/paths not logged/shared/archived, default off preserves behavior; delta P2 copy precision notes summary unqualified automatic fallback/507-limit nuance/inspector row wording comments; `REVIEW.md` §48. In-flight unmerged worktree ARCH-03 Slice B2 `v08-arch03-b2-fix` from `1843999` (P1s being fixed conflict pause-before-COPY_LOCAL unresolved loss, scheduler validationErrors fail-open, PathKey fallback collisions).
- **ARCH-03 Slice A+B1+B2 Partial (R29/R33/R37):** Slice A primitives at `637cf96`, Slice B1 thread-safe engine support primitives/wiring at `7e02e47` (`61b9c70`/`be482dc`), and Slice B2 sequential job-stage executor + `RuleRecordCommitter` wiring at `56f09c5` (`1843999`, `8bdcf44`, `9315799`; new `sync/RuleJobExecutor.kt`, changed `SyncEngine.kt`/`RuleRecordCommitter.kt`, tests `Arch03B2EquivalenceTest` 30 + `RuleRecordCommitterTest` 15→19; workers hardcoded 1/1, no settings/UI/parallel/Models changes, no observable sequential behavior change, C/D v0.9 remain, limits documented in R37). B1 adds `sync/QuotaBudget.kt` (reservation ownership/cross-budget no-op/base+open-reservation reconciliation no double credit/debit/single settlement/saturation/conservation/`updateRemainingBytes`), `sync/RuleRecordCommitter.kt` (per-queue independent commit/retention/return/auto-flush docs/rejection/monotonic nanoTime/reentrancy), `HashCacheSession` extracted/guarded in `sync/LocalHashCache.kt` (per-path compute tokens cancelled by invalidate/retain/recordKnown/newer staged writes/stale compute never stages or persists/lock-free volatile disabled fast path/checkpoint mutex), synchronized deterministic `TransferDiagnostics`, multi-active bounded 16 `TransferProgress` APIs preserving legacy bridging/primary oldest named job/no shadow duplicate/startFile commits active/pause retains active jobs+partial internally/hides snapshot/markResumed restores primary/paused speed excluded/monotonic/commit partial on cancel-done/capacity overflow rejects new distinct job without eviction or active reuse/no-op emission suppression, `SyncEngine` quota/hash/stats/trash mutex wiring + synchronized conflict snapshot list O(1) + per-run `localTrashMutexes` cleared finally + no-op emission suppression + worker failure capture + expanded golden equivalence snapshots (logs/diagnostics/metrics/records/done; conflict/quota/expiry/deletion/encrypted scenarios). Workers stay 1/1/sequential; sequential behavior unchanged; no settings/parallel/Models/UI changes. Tests `QuotaBudgetTest` 7 at 0.567 s, `HashCacheSessionTest` 12 at 0.130 s, `RuleRecordCommitterTest` 15 at 0.067 s, `Arch03B1EquivalenceTest` 6 at 1.913 s; changed `TransferDiagnosticsTest` 8→10, `TransferProgressTest` 17→27, `QuotaAndChecksumTest` 33→34. Limits: Slice B2 stage extraction + RuleRecordCommitter wiring remains; C/D v0.9; owner decisions pending concurrency default/UI/thermal/failure/Digest/archive/parallel scope/AUTH breaker/cut; no Compose/device parallel/queue UI tests; `REVIEW.md` §45.
- **XFER-07 Slice S1+S2 Partial (R30/R34):** S1 model/codec/store at `5f46d49` plus S2 generation invalidation + atomic record merge at `bc69a81` (`f4b28ca`/`d2e7b85`/`fdcaeed`). S2 adds `journal_generation` main DataStore preference outside AppState/ConfigState/ConfigArchive, `SyncStore.currentJournalGeneration` default 0 + read-failure sentinel `CONFIG_GENERATION_UNAVAILABLE=-1`/negative rejection/InMemory parity/redacted toString, atomic bumps on config import REPLACE/MERGE/rule delete-enabled-identity-scope-account-record-reset/`saveSyncedFiles` removal-reset only/profile delete-account URL-username-auth-clearRecordsForProfile-updateProfiles/normalized Basic↔Digest auth/orphan-rule profile addition/invalid-blank URL unchanged/unrelated edits no bump/`updateSynced` removals no bump, `TransferJournal` generation helpers + `invalidateForGeneration` schema unchanged, new `sync/TransferJournalMerge.kt` (`JournalRuleBinding`/`JournalCompletion`/`completionsFromEntry`/`JournalMerge.apply`/`JournalCompletionResult`/`JournalMergeStatus`), `Store.applyJournalCompletions` single-edit atomic fresh enabled rule/profile/binding/generation required non-null/non-negative (`INVALID_REQUEST`/`STALE_GENERATION`), protect paths, corrupt rules/profiles/synced fill-only-if-absent backups same atomic edit/raw preserved/backup failure rollback, idempotent upsert/tombstone/removal/integrity/`localUri`, stale/identity/disabled reject, concurrent UI edits preserved, journal store untouched; completion safety guard older no-op/equal upsert preserves protection+baseline/strictly newer clean transfer clears flags/tombstones preserve integrity+advance timestamps/protected removals rejected/markers preserve tombstone equal+newer/nullable marker fields null preserve unknown vs explicit 0/engine marker insert parity `UPLOAD` remote baseline `0`/null etag-hash explicit zero sizes/update preserves remote baseline+unknown local fields; direct `MAX_COMPLETIONS` 256/257; `ConfigArchive` schema unchanged/KDoc only; InMemory parity. Tests `TransferJournalStoreIntegrationTest` 23 at 1.587 s. Limits: no engine wiring/journal writes/recovery/UI/worker; S3–S6 remain; single-process/no cross-process lock; InMemory parity limits; S3/S4 pass binding+generation+protected paths/trim after merge; S5 best-effort clear/status/UI; Android device tests absent; `REVIEW.md` §46.
- **DAV-02 S2 Partial (R26)**: pure `sync/SyncListingState.kt` canonical JSON v1 state/entry/identity/checksum/limits codec (caps 8 MiB/100k/4096/2048/32 depth dirs≤32 files≤33, unknown future fields tolerated, strict duplicate-key/depth/UTF-8/surrogate scanner, corrupt/missing/oversize never throws untrusted), full-listing baseline/reconcile/removal-confirmation (`REMOVAL_CONFIRMATION_REQUIRED` on 404, no snapshot mutation/descendant expansion/delete synthesis), incremental apply (ok&&complete only, fail-closed fallback/token/REPORT/clock rollback/path/hierarchy, NO_OP vs TOKEN_NOT_ADVANCED), opaque-token paging with bounded cycle detection PAGING_NO_PROGRESS/cross-page contradictions, 24 h/50/7 d policy + 403 token/507 limit/narrow HTTP fallbacks, `clearIfIdentityChanged`, `toRemoteListingView`; default unused/no engine-state-UI-client wiring; S3 store excluded from ConfigArchive/backups/share/clear rules/atomic commit/pending removal markers; S5 token-first baseline/guards/href-path cross-check/filters-reserved-name-encryption mapping/HTTP classification/no remote deletes from REPORT; opaque tokens equal replay only bounded by 24 h/50/7 d/clock rollback; schema v1 no legacy v0; responseFallbackReason does not simulate maxFiles/malformed entries; no Android/device tests; P2 notes KDoc overclaim+100k boundary test gap. `SyncListingStateTest` 37 at 0.817 s.
- **SYNC-01/ARCH-04 Done-with-limits/Partial (R27)**: opt-in local hash cache (`localHashCacheEnabled=false` default off owner decision pending), entries keyed `(ruleId, relativePath)` + SHA-256 v2 length-prefixed scope binding rule identity/profile account/local tree or MediaStore source/remote path/mode/filters/encryption settings; reuse only exact scope/path/algorithm `sha256-v1`/size/mtime; unknown/odd metadata never cached/reused; SafetyPaths path validation; deterministic bounded normalization 20k/rule 50k total 8 MiB UTF-8 oldest-first eviction/tie-breaks/single-pass newest-first encode; adaptive checkpoints 200→doubling→4,000 or 2 s monotonic inline sync coroutine no new worker/thread, staged writes flushed success/early stop/exception/cancellation via runRule finally NonCancellable, interrupted BASELINE/migration resumes without rehashing completed cached; StateCodec strict decode/encode missing empty ok/corrupt oversize semantic-invalid empty ok=false backup preserved; `EncodedLocalHashCache` exact persisted suffix; Store key `local_hash_cache_json` atomic scope/rule/enabled/setting-validated updates/removals/saves/clears (only update validates fresh rule/profile/scope/settings; others atomic+corrupt backup), single-entry decoded cache raw-equality seeded from persisted entries memory/disk/cold-restart/external edits invalidate/corrupt backup preserve, rejects late writes after rule delete/disable/scope change/settings disabled, legacy v1-scope valid never reused/purged; engine cache use only non-destructive local hashing (verifyContents pre-hash/MediaStore dedupe/legacy migration/BASELINE/conflict local hash/upload+download+conflict-copy seeding), fresh destructive replace/delete/expiry/post-download/restore guards, cooperative pause/cancel per file migration/prehash/baseline progress cleanup, invalidation/pruning on edits/renames/deletions/delete propagation/expiry/downloads/replacements/conflict resolution local trash KEEP_REMOTE/rule disable-delete-identity change/profile account removal/import, cache write failures swallowed; hashing progress `hashing/hashFilesCompleted/hashFilesTotal` + start/update/finishHashing throttled reusing SCANNING phase, SyncPresentation clamp, TransferUi/ActiveTransferCard/NotificationContent gating/clamp/privacy; HashCacheUi help/Settings toggle/status/entry count/Clear hash cache clears cache only/FormPreservation/settings draft/dirty/save/reset; ConfigArchive strict bool setting/excludes cache/import clears cache atomically Store.applyConfigImport + pure ConfigArchiveUi helper; debug/diagnostics bundle unchanged/no secrets; limits default OFF owner decision, entries retained while disabled until cleared/evicted/import/rule/profile changes, same-size+same-mtime stale-hash heuristic risk (strict verifyContents users keep off/clear; destructive/post-download/restore guards fresh), fixed caps/cadence, SCANNING phase reuse, no per-rule toggle, cache excluded config/debug/diagnostics bundles/no archive, archive payload schema remains v1 older strict readers reject new archives because localHashCacheEnabled always emitted (new readers decode old archives), scope-validated update only, no cross-run background worker beyond inline checkpoints, no Compose/device instrumentation. `LocalHashCacheTest` 22 at 3.763 s, `HashCacheIntegrationTest` 27 at 11.71 s, `TransferProgressTest` 16 at 0.012 s.
- **ARCH-03 Slice A Partial (R29):** primitives only default unused/unwired/zero behavior change — `sync/TransferJob.kt` (job/action/stage model, `StageSpec.stoppableBefore`/`commitBoundary`, canonical per-kind stages, `StageKind.COMMIT_COPY`, atomic replace-upload trash→upload→verify→commit, replace-download verify temp then backup/promote, conflict-copy commit before restore, `GroupOutcome`/`GroupResult.committedStages`/`PARTIAL_COMMIT`, `JobPlanInput.syncMode` TWO_WAY eligibility/integrity marker/keep-both, delete/expiry `MISSING_BASELINE_RECORD`, `conflictCopyPaths`/`extraPathKeys`, per-kind stage validation `AtomicJobGroup`, `JobLifecycle`/`lifecycleStage`, defensive copies); `sync/PathLockRegistry.kt` deterministic path locks/account normalization scheme/host/default-port preserving URL path case; `sync/TransferConcurrency.kt` shared bounded admission tokens/round-robin lane heads/dependency-aware no download starvation/deadlock/per-instance worker caps shared across concurrent `run()`; `sync/JobScheduler.kt` dependency validation/enforcement stable topological order/transitive `DEPENDENCY_FAILED`/`BLOCKED`/`FAIL_FAST`, iterative DFS/toposort 10k/5k scale/self-dep single error, isolated hook failures `ScheduleResult.hookFailures` no outcome change, caller cancellation only inactive, `afterGroup` once/implicit, `SchedulerAdmissionTracker` stats fix. Tests `TransferJobGraphTest` 17, `PathLockRegistryTest` 8, `TransferConcurrencyTest` 6, `JobSchedulerTest` 30. Limits: primitives only/no engine/settings/parallel UI; Slice B1 worktree `v08-arch03-b1` from `f920339` in progress unmerged (thread-safe engine support/wiring sequential unchanged, no settings/parallel); owner decisions pending default concurrency 1/1 opt-in vs 2/2, global vs per-rule UI, thermal/battery policy, failure policy CONTINUE default, Digest/dispatcher clamp, archive schema, parallel scope uploads/downloads only vs deletes, AUTH breaker, cut A+B vs C+D; research `/tmp/opencode/arch03-xfer01-research.md` 344 lines.
- **XFER-07 S1 Partial (R30):** `sync/TransferJournal.kt` pure model/codec schema v1 strict duplicate-key/depth/UTF-8/surrogate/control scanner, outcome/stage/direction/action/errorClass/PLANNED/conflict/heartbeat/cap consistency, deterministic tie-breaks/protected-stage-first, unmodifiable `JournalState`, redacted `toString`/`Valid`, structural privacy validation paths SafetyPaths/field allowlists/URI/SAF/Windows/credential/header/body/approval/nonce incl Base64 Basic padded/unpadded bounded token/delimiters allowing legitimate names; `data/TransferJournalStore.kt` separate Preferences DataStore `noBackupFilesDir/transfer_journal.preferences_pb` singleton/corruption file+JSON backup/fail-closed atomic updates/`clearRule`/`clearAll`, Committed/Rejected only durable edit success/post-transform failure Failed, protected stages excluded TTL, corruption copy failure preserves raw/`clearAll` removes backup/`clearRule` valid raw never backed up, explicit `expiresAt>0`, caps 256 entries/128 per rule/8 runs/256 KiB/field caps/default TTL 7 d/protected stages never evicted fail-closed over cap, no default fail-open `tryUpdate`. Tests `TransferJournalTest` 22, `TransferJournalStoreTest` 13. Limits: no engine/Store/UI/ConfigArchive wiring, single-process, Android noBackup/backup exclusion inspected not device-tested, follow-ups S2–S6; research `/tmp/opencode/xfer07-research.md` 1381 lines.
- **DAV-02 S3 Partial (R31):** `sync/SyncListingStoreCodec.kt`, `AppState.syncListingStates: Map<String,String>` ruleId→S2 canonical JSON DataStore key `sync_listing_states_json`, per-rule 8 MiB/total 16 MiB/1000 rules deterministic eviction, outer strict decode/corrupt drop+ok=false backup; Store fresh identity-verified `loadSyncListingState(s)` single snapshot/path-case-preserving account binding, fresh rule enabled/profile-bound `saveSyncListingState`, atomic `commitSyncListingAndSyncedIfRule` single edit records+listing state rollback/mismatch rejection, `clearSyncListingState`/`clearAllSyncListingStates`; clear hooks rule identity/scope/mode/filter/tree/passphrase/explicit record reset/profile delete/account username/URL change/profile record clear/config import REPLACE/MERGE failed intact/corrupt-oversize; disable preserves/rejects late writes, rename keeps/orphans pruned, corrupt `"sync listing states"` backup mapping, ConfigArchive excludes/import clears atomically, no tokens/paths/secrets logs/debug/share/archive. Tests `SyncListingPersistenceTest` 21, changed `ConfigArchiveTest` 47, `DebugBundleExportTest` 12, `WebDavUrlAndCodecTest` 35. Limits no engine REPORT wiring/opt-in UI, state device-local excluded from ConfigArchive/backups/share, disable retains bounded state/rejects late writes (toggle-off clear S5/S6), path-case account binding documented while legacy `RuleOverlap.sameProfileAccount`/records case-insensitive, no Android/device tests.
- **DAV-02 S4 Partial (R32):** `sync/SyncCollectionClient.kt` `SyncCollectionFallbackReason`/`SyncCollectionReportResult`/`classifyHttpFallback`/`classifyParsedHttpFallback`; `RemoteApi.reportSyncCollection` default fail-closed `UNSUPPORTED_PROTOCOL`; `WebDavClient.reportSyncCollection` REPORT URL+trailing slash/Depth 0/Content-Type/exact body/no Want-Digest/Expect, path validation, origin derived same-origin default-port equivalence (explicit override caller-trusted/test-only; production must derive), REPORT in idempotent retry list 429/502/503/504/network + Retry-After/global backoff, REPORT-only cancellation predicate before retries/backoff/global-cooldown/body reads (call cancel/thread interrupt aborts in-flight; mid-connect limitation documented), 207 bounded ≤8 MiB/clamped streamed direct through cancellation-aware wrapper into `SyncCollection.parse(InputStream)` no double buffering, fallbacks TOKEN_EXPIRED/LIMIT_EXCEEDED/UNSUPPORTED_PROTOCOL matching S2, hard `HttpStatusException` 401/non-token 403/404/429/other 5xx/redirects/non-207 2xx preserving status/Retry-After no leaks, strict UTF-8 single-parse 403/507 bodies, redacted `Multistatus`/Fallback `toString`, encoded wire-path length cap; 404 hard error is S5 missing-root contract. Test `SyncCollectionClientTest` 24. Limits no engine/token commit/opt-in UI/probe automatic REPORT, no live compliant REPORT server (rclone lacks REPORT), 404 S5 contract, paging bounds/repeated token/removal confirmation/staleness/atomic commit/safety rollback S5, S6 live skip/stale conformance/UI switch, explicit origin override caller-trusted/test-only, REPORT-only cancellation tiny non-REPORT delta, `Multistatus.toString` static errorMessage.
Historical v0.8 Phase 8d/8e at `6028808`
(commits QA-03 `f7701c3`/`bd23f94` merge `b31ef1f`; SYNC-03 `33b83ae`/`e4fae1c`/`3f6843a` merge `6028808` on Phase 8c docs `983898e`; **unreleased**, version remains `0.7.0`/10, `v0.8.0` pending owner):
- **SYNC-03 Done-with-limits/Partial (R24)**: authenticated v2 resume sidecars (`WDS-RESUME-SIDECAR` ≤2048 bytes) with full SHA-256 received partial wire prefix digest, 128-bit profile-bound binding, HMAC-SHA256 tag, strict decode rejecting legacy v1/tamper/truncation/reorder/duplicates/unknown/bounds/key/tag without throwing, `DigestAccumulator` bounded streaming SHA-256, constant-time compare; default fail-closed key provider + production `AndroidResumeKeyProvider` wrapped 32-byte per-install secret via KeystoreCrypto AES-GCM AAD `resume-sidecar-key:v1` app-private prefs process-wide locked/cached commit+read-back checked corrupt regeneration/null fail-safe; engine validates before Range append/splice, invalid/legacy/forged pairs discard for full redownload from byte 0 with target/record untouched, progress-gated checkpoint/refresh, cancellation-during-verification cleanup, every temp streaming wire digest, `writeRaw` fail-closed, final temp re-verification whenever resumed, lazy `wa` open, `resumeUsed` reset on 200, encrypted ciphertext digest, checksum/decrypt order unchanged, backups excluded; limits best-effort tamper-evidence not device-backed HMAC, non-atomic rewrite torn-detected, fail-safe resume disable, no ConfigArchive/backup support, no Android provider instrumentation, process-local lock, cache invalidation on restart only, zero-byte mtime edge, weak ETag codec accepted/engine strong, unencrypted partial plaintext up to 7 days. `ResumeSidecarTest` 11, `CrossRunResumeTest` 51.
- **QA-03 Partial/Done-with-limits (R25)**: tests-only DAV conformance suites `SyncCollectionConformanceTest` 9, `DavLockConformanceTest` 5, `WebDavClientConformanceTest` 13 (RFC 6578 sync-collection/parser §3.8–§3.13/§5.1 If, RFC 4918 L1 locks/examples/error/multistatus/hostile + rclone token rejection, conditional If/ETag/COPY/MOVE/207/status sanitization/encoding, quota Depth-0, checksum Want-Digest/Digest GET/PUT/HEAD/Range/PROPFIND malformed, capability probe fallback); no production bugs; strict fail-closed RFC literal decisions; limits partial PUT/chunk container not implemented/covered, REPORT transport/token store/paging/engine fallback not implemented, L1 lock unwired, moderate overlap, existing suites remain primary for exhaustive caps/fuzz/engine flows.
- **Files:** new main `sync/ResumeSidecar.kt`, `sync/ResumeAuth.kt`; changed main `sync/SyncEngine.kt`; new tests `ResumeSidecarTest.kt` 11, `SyncCollectionConformanceTest.kt` 9, `DavLockConformanceTest.kt` 5, `WebDavClientConformanceTest.kt` 13; changed `CrossRunResumeTest.kt` 30→51, support `EngineTestSupport.kt`. No build/deps/CI/scripts/version changes.

Historical v0.8 Phase 8c at `122dec4`
(commits DAV-02 `d48e2ca`/`0d83a02` merge `9095908`; DAV-07 `25f54bc`/`c6302be`/`9a3d701` merge `910d62c`; XFER-09/ARCH-08 `25cde1e`/`42c7118`/`4294241`/`43b59f2` merge `122dec4` on Phase 8b docs `f100017`; **unreleased**, version remains `0.7.0`/10, `v0.8.0` pending owner):
- **DAV-02 S1 Partial (R21)**: pure RFC 6578 builder/strict bounded parser/changed+removed/403 traversal/507 truncation/hierarchy+initialSync validation/token+error helpers; default unused zero behavior change, `ctag` removed; S2–S6 remaining; owner decisions pending (R20). `SyncCollectionTest` 48.
- **DAV-07 L1 Research primitives (R22)**: pure RFC 4918 LOCK create/refresh/UNLOCK builders, strict Depth/Timeout/Coded-URL/percent-escape token parity, bounded lockdiscovery/supportedlock/DAV:error + multistatus parsers, strict error/status mapping, redacted toString; not wired/no capability/UI/storage change; L2 optional/engine locking deferred/research; live rclone non-compliant strict rejection; owner decisions pending (R20). `DavLockTest` 19 + `DavConditionalTest` 5→6.
- **XFER-09 + ARCH-08 Done-with-limits/Partial (R23)**: structured local-only bounded transfer diagnostics (50/run, 100 global, eviction accounting, clear error classes/status mapping, safe labels, retry/ambiguous/plain-vs-wire bytes, new safe messages 408/412/500/502/504, debug bundle capped redaction, logs stay 200) and local run history/metrics (50 runs, overflow-safe, IEC/duration, bounded normalization, StateCodec/Store atomic `recordSyncObservability` corrupt backup, partial run counters preserved, non-negative record remoteSize + separate DownloadedFile.wireBytes, Home summary+3 runs, Logs card summary+5 runs+5 diagnostics via redacted paths, UNKNOWN labels, DEFERRED coalescing, ConfigArchive excludes observability, no telemetry); limits failed bytes excluded/expiry sweeps & explicit resolveConflicts not individual diagnostics/cancellation pre-rule may lack history/repeated deferrals changed reason append/batch without history drops global eviction count/OkHttp internal retries uncounted/no archive retention-import/no Compose-device tests. `TransferDiagnosticsTest` 8, `SyncMetricsTest` 30, `StoreObservabilityTest` 3.
- **Files/tests:** new main `sync/SyncCollection.kt`, `sync/DavLock.kt`, `sync/TransferDiagnostics.kt`, `sync/SyncMetrics.kt`; changed main `data/Models.kt`, `data/StateCodec.kt`, `data/Store.kt`, `sync/ConfigArchive.kt`, `sync/DavConditional.kt`, `sync/DiagnosticsBundle.kt`, `sync/LogRedaction.kt`, `sync/SyncEngine.kt`, `sync/WebDavClient.kt`, `ui/App.kt`, `ui/SecurityUi.kt`, `ui/SyncPresentation.kt`, `worker/SyncWorker.kt`; tests new `SyncCollectionTest` 48, `DavLockTest` 19, `TransferDiagnosticsTest` 8, `SyncMetricsTest` 30, `StoreObservabilityTest` 3; changed `ConfigArchiveTest` 44→46, `DavConditionalTest` 5→6, `DebugBundleExportTest` 10→11, `DiagnosticsBundleTest` 22→25, `LogRedactionTest` 58→60, `SecurityUiTest` 13→14, `WebDavTransportAndStatusTest` 22→25, `WebDavUrlAndCodecTest` 32→34, support `EngineTestSupport.kt`.
- **Tests/Review:** main combined live-rclone verification on `122dec4` passed (`/tmp/opencode/v08-phase2-live.log`, `EXIT:0`): **1525 total = 1524 passed + 1 rclone skip, 0 failures/errors, 75 suites**; worktree snapshots DAV-02 S1 fix `0d83a02` 1450/71 (1445+5), DAV-07 L1 fix `9a3d701` 1422/71 (1417+5), metrics fix `43b59f2` 1457/73 (1452+5); +123/+5 suites vs base `f100017` 1402/70; lint debug+release clean (6 hints); debug+androidTest APKs built. Reviews: 3 specialist each no P0, P1s fixed (`0d83a02`; `c6302be`/`9a3d701`; `42c7118`/`4294241`), deltas no P0/P1 (`REVIEW.md` §§33–35). Research `/tmp/opencode/dav02-dav07-research.md` completed; owner decisions pending (R20), none claimed decided.

**Historical v0.8 Phase 8b (XFER-04)** at `8ab3752`
(commits `5f65bbe` feature, `3fad070` review fixes, merge `8ab3752` on Phase 1
docs/PR `7781f62`; **unreleased at that stage**, version remains `0.7.0`/10, `v0.8.0` pending
owner):
- **XFER-04 Done-with-limits/Partial**: see R19 (per-profile/per-rule KiB/s
  upload/download limits 0=unlimited max 1_000_000 + metered profile; strict
  config/archive/state normalization; token-bucket limiter; only PUT/GET/Range
  bodies throttled wire bytes; pause/cancel cooperative release + hard-cancel
  wiring uploads never abort mid-PUT; production factory runtime wiring;
  resolveConflicts metered; Settings/FolderForm/summaries UI; limits no
  cross-rule concurrency/fresh limiters per run/upload finish residual/
  sampled-once network profile/corrupt fail-open/no separate bandwidth schedule
  window/no Compose tests; P2 doc-only KDoc note).
- **Files:** new `sync/Bandwidth.kt`, `ui/BandwidthUi.kt`; changed
  `data/Models.kt`, `data/StateCodec.kt`, `sync/ConfigArchive.kt`,
  `sync/WebDavClient.kt`, `sync/WebDavClientConfig.kt`, `sync/SyncEngine.kt`,
  `worker/SyncWorker.kt`, `ui/SyncViewModel.kt`, `ui/App.kt`; tests new
  `BandwidthTest` 33, `BandwidthUiTest` 5; changed `ConfigArchiveTest` 43→44,
  `RulesAndWorkerTest` 44→46, `WebDavClientTest` 74→86,
  `WebDavUrlAndCodecTest` 30→32.
- **Tests:** main combined live-rclone verification on `8ab3752` passed
  (`/tmp/opencode/v08-bandwidth-live.log`, `EXIT:0`): **1402 total = 1401
  passed + 1 rclone skip, 0 failures/errors, 70 suites**; worktree
  `/tmp/opencode/wt/v08-bandwidth-fix` 1402/70 (1397+5); +55 tests/+2 suites
  vs Phase 1 1347/68; lint debug+release clean (6 hints); debug+androidTest
  APKs built.
- **Review:** 3 specialist reviews (safety, implementation, tests/docs) no P0;
  P1 production pause/cancel did not interrupt bandwidth waits + P2s fixed
  `3fad070`; delta complete **no P0/P1**, all P1/P2 closed; one P2 doc-only
  KDoc note (`sync/Bandwidth.kt:45` “test-only” `cancelled` predicate vs
  production download hard-cancel `WebDavClient.kt:227`; `REVIEW.md` §32).

**Historical v0.8 Phase 1** at `c88a7b9` / docs PR `7781f62` (superseded by
Phase 8b/8c above; **unreleased**, 1347 tests/68 suites): DAV-08 Done-with-limits/
Partial, DAV-09 Done-with-limits/Partial, DAV-13 Partial/Done-with-limits,
ARCH-07 Done-with-limits/Partial, QA-04 Done-with-limits/Partial — see R18
(quota preflight/wire sizes/fail-open notes/UI; checksum parsing/selection/
wire-byte verification/persisted `integrityMismatch` marker blocking silent
corrupt acceptance; explicit presets/`allowWeakServerEtags`/`disableDepth0Stat`
fail-closed stat-disabled behavior/confirmation UI; performance harness/script;
seeded fuzz/property tests; documented limits); main live-rclone on `c88a7b9`
passed (`/tmp/opencode/v08-phase1-live.log`, `EXIT:0`): 1347 total = 1346
passed + 1 rclone skip, 68 suites; worktrees 1295/66 and 1331/66; reviews/delta
no P0/P1 (`REVIEW.md` §§30–31).

**Historical v0.7.0 release** at `fb1a215` (annotated tag `v0.7.0`; GitHub
Release published/verified; version `0.7.0`/10; 1279 tests/64 suites): all
R1–R17 above including **v0.7 Phase 8** at `b6c80b1`
(commits linear on Phase 7 docs `255d73f`: feature `20d9ed6`
`feat/v07-polish`, merge `b6c80b1`; released in v0.7.0 at `fb1a215`):
- **SEC-05 Done-with-limits / UX-06 Done-with-limits / DAV-01 Partial updated**
  certificate expiry warnings + capability report copy/share UI: see R17
  (pure `CertExpiryUi`, server settings/cards warnings, pinned UNKNOWN, manual
  rotation, `CapabilityReportDialog` Copy/Share sanitized builders, hidden
  without report, clipboard/chooser runCatching/NewTask only without Activity,
  share-failure clipboard fallback + liveRegion feedback; limits P2s/no Compose
  instrumentation tests).
- **Files:** new `ui/CertExpiryUi.kt`; changed `ui/App.kt`,
  `ui/ServerSettingsUi.kt`, `ServerSettingsUiHelpersTest.kt`; tests new
  `CertExpiryUiTest` 6, `ServerSettingsUiHelpersTest` 12→13.
- **Tests:** worktree polish **1279 total = 1274 passed + 5 skipped, 64
  suites**; main combined live-rclone verification on `b6c80b1` passed (`/tmp/opencode/v07-phase8-live.log`, `EXIT:0`): 1279 total = 1278 passed + 1 rclone skip, 0 failures/errors, 64 suites; +7
  tests/+1 suite vs Phase 7 1272/63; lint debug+release clean (6 pre-existing
  hints); debug+androidTest APKs built.
- **Review:** 2 specialist reviews no P0/P1 (P2 notes EXPIRING_SOON red
  styling, stale CA warning brief linger, direct huge-input cap ordering,
  share-failure clipboard fallback error color, no Compose instrumentation
  tests, pinned fingerprint UNKNOWN; `REVIEW.md` §29). Included in
  **v0.7.0 released 2026-12-31 at `fb1a215`** (version `0.7.0`/10; tag
  `v0.7.0`; GitHub Release published/verified).

**Historical v0.7 Phase 7** at `81f8535` (docs `255d73f` was its docs commit;
1272 tests/63 suites; QA `1ce6c86`/`ab57250`/merge `c359c13`, Media
`1036c8b`/`0205de4`/merge `ba0445c`/fast-forward `81f8535`; `REVIEW.md`
§§27–28):
- **AUTO-09 Done-with-limits** MediaStore camera backup source/template: see
  R16 (`MediaStoreSource` sentinels, `FolderRule.mediaStoreSource?` +
  `mediaStoreDedupeByHash=true`, StateCodec/ConfigArchive/RuleIdentity/
  RuleOverlap, pure `MediaStoreLayout` + `MediaStoreFs.kt` + `AndroidLocalFs`
  composite routing, read permissions incl `VISUAL_USER_SELECTED` and maxSdk32
  `READ_EXTERNAL_STORAGE`, Android 14 partial fail-closed, exact MIME/
  collection/IS_PENDING/top-level dirs/rename validation, RecoverableSecurityException/
  ownership/API<29 clear fail-safe messages, expiry per-item guards and
  skipped with any other enabled rule, `camera_backup` template, UI selector/
  labels/dedupe switch/warnings, local-within-run hash dedupe keeping
  lexicographically smallest/reusing persisted hashes/skipped records inert
  and protected).
- **QA-07 Done-with-limits/Partial** release checklist automation: see R16
  (`scripts/release-check.sh` 1305 lines, `scripts/release-check-test.sh`
  172 assertions, manual `.github/workflows/release-check.yml`; version/tag/
  changelog/docs/Gradle/test XML/live rclone/APK CN/SHA256/checksum/report
  checks; manual owner release gate; limits stub self-tests/checksum alias/
  rollback/readiness log/parser/ambient strictness/workflow skips live+signing).
- **Files:** new `sync/MediaStoreFs.kt`, `scripts/release-check.sh`,
  `scripts/release-check-test.sh`, `.github/workflows/release-check.yml`;
  changed `AndroidManifest.xml`, `data/Models.kt`, `data/StateCodec.kt`,
  `sync/ConfigArchive.kt`, `sync/LocalFs.kt`, `sync/RuleOverlap.kt`,
  `sync/Safety.kt`, `sync/SyncEngine.kt`, `ui/App.kt`,
  `ui/RuleTemplatesUi.kt`.
- **Tests:** worktree fix2 **1272 total = 1267 passed + 5 skipped, 63
  suites**; main combined live-rclone verification on `81f8535` passed
  (`/tmp/opencode/v07-phase7-live2.log`, `EXIT:0`): 1272 total = 1271 passed
  + 1 rclone skip, 0 failures/errors, 63 suites; +38 tests/+1 suite vs Phase 6 1234/62
  (new `MediaStoreLayoutTest` 14; changed `WebDavUrlAndCodecTest` 23→27,
  `ConfigArchiveTest` 41→42, `AutomationRuntimeTest` 25 unchanged count,
  `RuleTemplatesUiTest` 8→12, `SafetyTest` 19→21, `EngineSafetyTest` 20→33);
  feature +22/+1 (1256), fix `0205de4` +14 (1270), fix2 `81f8535` +2 (1272);
  QA self-tests 172 assertions; lint debug+release clean (6 pre-existing
  hints); debug+androidTest APKs built.
- **Review:** QA 3 specialist reviews P1 host-specific env.sh breaking GH
  workflow + P2s fixed `ab57250`, delta no P0/P1 (`REVIEW.md` §27); Media 3
  specialist reviews no P0, P1s (dedupe skipped locals/records, Android 14
  partial access, RecoverableSecurityException/expiry uncaught, MIME/
  collection corruption/API 26–28 writes, template claim mismatch, dedupe
  perf) + P2s fixed `0205de4`, delta no P0/P1 (P2 expiry single edge/
  unreadable dedupe re-read fixed `81f8535`; instrumentation coverage gap;
  `REVIEW.md` §28). Version remains `0.6.0`/9; **v0.7.0 release pending
  owner**.

**Historical v0.7 Phase 6** at `2aaee30` (docs `e83ac33`; 1234 tests/62
suites; `REVIEW.md` §26): AUTO-04/SEC-08 automation runtime, deep links and
plugin runtime. See R15. **Historical v0.7 Phase 5** at `436c9e4` (docs
`3649eca`; 1208 tests/61 suites; `REVIEW.md` §§24–25): SYNC-11/15 safety
brakes, root protection, DAV-01 deep probe/share helpers, DAV-10 conditionals/
COPY/429 backoff. See R14.

**Historical v0.7 Phase 4b** at `198d28e` (docs `ffc8d1e`; 1124 tests/56
suites; `REVIEW.md` §§22–23): transfer dashboard/notification privacy/
configuration backup UI + AUTO-04/SEC-08 automation contract core (partial,
not wired).

**Historical v0.7 Phase 4b implemented** at `198d28e`
(commits since Phase 4 backend docs `ffc8d1e`: merge `eecc281` = UI
`507eb3c` transfer dashboard/notification privacy/config backup UI +
`82b4aaa` fix `feat/v07-phase4-ui-fix`; merge `198d28e` = automation
`507570e` contract core + `cf9f062` fix `feat/v07-automation-fix`), linear on
`ffc8d1e`:
- **Transfer/notification/dashboard UI final**: see R12; `ActiveTransfer`
  process-local StateFlow hub snapshot (progress/source/paused/cancelled/
  startedAtMs/control; owner-scoped publishOwned/publishRetainedPaused/
  clearIfControl/releaseIfOwner; manual/scheduled/retry publishing; initial
  SCANNING; terminal clears; paused retained control=null);
  `SyncViewModel.pauseActiveTransfer`/`resumeActiveTransfer`/
  `cancelActiveTransfer`/`clearPausedTransfer`; Home dashboard/card via
  `ui/TransferUi.kt` phase/rule/queue/path/files/bytes/percent/speed/ETA/
  errors/expandable details, redaction-aware SecurityUi context cache
  preserving ready context during log/synced rebuilds/dropping on profile/
  rule/level changes, card hidden while context unavailable for non-NONE,
  Pause/Resume/Cancel, "Resume starts a new sync run", FlowRow/48dp/live
  region/large font; paused-card Cancel cancels pending retry/dismisses paused
  notification; Settings Privacy & diagnostics "Hide notification content"
  toggle wired persists/dirty/reset/FormPreservation, backend hides rule names/
  paths/error text counts/status remain, default false, corrupt fail-closed
  true with ok=false while missing/legacy false. Limits: hub process-local/no
  process-death recovery (paused card lost/notification remains), pause/cancel
  cooperative file boundaries, rules sequential/no per-file pause, per-rule
  result notifications app-level aggregate, Android receiver/worker/
  WorkManager pure-JVM tested only, no Compose/device tests; UX-01 dashboard
  active-transfer only not full historical queue/retry UI.
- **SEC-02 Done-with-limits**: see R11; configuration backup UI export/import
  passphrase bounds/NFC, optional include secrets default off with unreadable
  warnings, off-main PBKDF2/encryption/cancellation checks before+after
  (PBKDF2 non-abortable mid-call), SAF create/open document bounded 16 MiB
  stream, generation-gated jobs/summaries/errors, Activity-scoped pending
  state survives rotation/lock gate not process-death durable, default MERGE
  + FAIL with Replace/Merge + FAIL/SKIP_EXISTING/REPLACE_EXISTING and explicit
  confirmations for Replace/Merge+ReplaceExisting, `ConfigArchive.openArchive`/
  `mergeArchive` split preserves `importArchive`, `Store.applyConfigImport`
  single atomic DataStore edit fresh state config keys only preserves logs/
  lastSeenLogId/corruptKeys/storeReset/concurrent records/corrupt backups,
  pre-encrypted secrets flow updates only fields in ImportedSecrets preserving
  retained/skipped ciphertext and blanking failed fields with secret-free
  warnings never plaintext, APPLYING non-cancellable hides Stop/Cancel/shows
  Saving/cancel before apply honored, active-sync guard UI/VM/store process-
  local ActiveTransfer/Control + busy aborts before writes final guard
  process-local not cross-process documented caveat, scheduler rescheduled
  after success, Settings external-change reconcile rebases drafts/baseline
  with notice, import errors visible/saveable. Limits: no backup scheduling/
  separate encryption settings, no interactive warning reconciliation, v1
  only/no migration, excludes physical trash/sidecars/logs, String
  passphrase/payload zeroization limitation, no process-death pending state
  durability, Store single-transaction M3 caveat; P2 notes `REVIEW.md` §20/§22.
- **AUTO-04/SEC-08 Partial contract only (not wired)**: see R13;
  `automation/AutomationContract.kt`/`AutomationDeepLink.kt`/
  `AutomationPlugin.kt`/`AutomationSecurity.kt`; permission constant
  `com.webdavsync.permission.TRIGGER_AUTOMATION` protectionLevel deferred;
  actions SYNC_RULE/SYNC_ALL/PAUSE_SYNC/CANCEL_SYNC/OPEN_RULE/OPEN_SETTINGS,
  extras RULE_ID/BYPASS_CONDITIONS exact booleans, strict allowlists/caps,
  ruleId charset, bypass default false respects conditions skips gates only
  never safety, disabled never run, pause/cancel cooperative active-transfer
  only; deep links strict ASCII/2048/percent/traversal/encoded slash/backslash/
  null/duplicates/unknown no destructive routes, optional query safe default
  false, requiresUserConfirmation/DeepLinkAccessPolicy bypass request not
  authorization; Locale/Tasker/MacroDroid version 1 flat map/JSON strict
  duplicates/allowlist/caps PluginRequest subset no OPEN_SETTINGS notices
  blurb 160/desc 320 setting/action only not condition plugin; CallerIdentity
  same-app/permission/privileged-system policy generic denial integration
  derives from Binder/PackageManager not extras; audit always ruleId=null so
  health/schedule ignore audit entries target id only in sanitized message,
  sanitized/bounded toString, sanitizeAuditDetail STRICT first optional context
  then strips Unicode bidi/format/control/lone surrogates collapses whitespace
  safe-boundary ≤256 input cap 2048 log message 512, LogOutcome SUCCESS/ERROR,
  shares 200-log cap, conservative sanitizer cannot detect arbitrary plain
  words integration uses generated descriptions. Limits: no Manifest
  permission/receiver/plugin activity/intent filters/deep-link UI handler/
  audit persistence/runtime wiring/confirmation enforcement, protectionLevel/
  privileged allowlist binding pending, pure contract only; `REVIEW.md` §23.
- **Files**: new `automation/AutomationContract.kt`,
  `automation/AutomationDeepLink.kt`, `automation/AutomationPlugin.kt`,
  `automation/AutomationSecurity.kt`, `ui/ConfigArchiveUi.kt`,
  `ui/TransferUi.kt`; changed `data/Store.kt`, `sync/ConfigArchive.kt`,
  `sync/TransferControl.kt`, `sync/TransferProgress.kt`, `ui/App.kt`,
  `ui/SecurityUi.kt`, `ui/SyncViewModel.kt`,
  `worker/SyncNotificationActionReceiver.kt`, `worker/SyncWorker.kt`
  (manifest unchanged; no automation receiver/permission declared yet).
- **Tests**: main live-rclone on `198d28e` passed
  (`/tmp/opencode/v07-phase4b-live.log`, `EXIT:0`): **1124 total = 1123 passed
  + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 56 suites**; UI fix
  worktree `/tmp/opencode/wt/v07-phase4-ui-fix` **1092 total = 1087 passed + 5
  `LiveWebDavTest` skipped, 54 suites**; automation fix worktree
  `/tmp/opencode/wt/v07-automation-fix` **1086 total = 1081 passed + 5
  `LiveWebDavTest` skipped, 54 suites**; +70 tests/+4 suites vs Phase 4
  backend baseline 1054/52 (new `TransferUiTest` 14, `ConfigArchiveUiTest`
  21, `AutomationContractTest` 18, `AutomationLinksAndPluginTest` 14 = +67;
  changed `ConfigArchiveTest` 40→41 (+1), `RulesAndWorkerTest` 40→42 (+2));
  lint debug+release clean (6 pre-existing hints); debug+androidTest APKs
  built.
- **Review**: UI 3 specialist reviews found P0 merge-import secret wipe + P1
  job generation/stale snapshot non-atomic import/APPLYING cancel/Settings
  stale rebase (plus P2s), fixed `82b4aaa`; delta complete no P0/P1 (P2:
  process-local active-sync guard caveat, no Compose/device tests; `REVIEW.md`
  §22). Automation 3 specialist reviews found P1 audit entries hijacking rule
  health/schedule (plus P2s), fixed `cf9f062`; delta complete no P0/P1/P2 on
  contract; 1086/54 verified; merge integrity verified (`REVIEW.md` §23).
  Version remains `0.6.0`/9; **v0.7.0 release pending owner**.

**Historical v0.7 Phase 4 backends** at `5b1729a` (docs `ffc8d1e`; 1054
tests/52 suites; `REVIEW.md` §§20–21): SEC-02 engine only, transfer
progress/control/notifications backend, notification content privacy backend.

**Historical v0.7 Phase 3c security UI/integration** merged locally at
`d629a1c` (docs `f74e841`; 947 tests/49 suites; main live passed 946 passed
+ 1 rclone skip, 49 suites; final closure verification no P0/P1, P2 notes
`REVIEW.md` §19): SEC-01 Done-with-limits (app-lock gate/device credential),
SEC-04 Done-with-limits (log display/export redaction), UX-05 Partial
(Settings SAF debug bundle export), UX-11 Partial (app-lock/redaction/
export guidance).

**Historical v0.7 Phase 3** merged locally at `4f91d4c` (docs `e23e95e`) on
Phase 2 docs `3b8c3c8`:
- **AUTO-02 Done-with-limits**: `ScheduleSpec`/`TimeWindow` on `FolderRule`/
  `AppSettings`; interval 15..10080 min; ISO weekdays 1..7 (empty=all);
  same-day half-open local HH:mm windows (list; no visual picker/drag-drop/
  overlap/diff preview); 5-field numeric cron lists/ranges/steps DOW 0/7
  Sunday with Vixie star-flag DOM+DOW semantics (`*`/`*/step` star flag AND,
  both explicit OR); weekday/cron contradiction validation via exact bounded
  400-year Gregorian feasibility; `nextRun` bounded 146097 days covering
  Feb-29+weekday/century gaps; combined cron+interval; skip-if-recent
  1..10080; priority -10..10 effective clamp; due/never-run/catch-up once
  within current local day's qualifying cron occurrences/no duplicate
  same-minute; DST spring-forward gaps skipped/window start at transition,
  fall-back fires once at earlier offset; legacy `scheduleHours`/per-folder
  precedence preserved when spec null; global legacy gating enforced;
  scheduler tick calendar 15-min min tick/interval-only interval/legacy hours
  Long clamp 15..525600/mixed min/invalid unscheduled; invalid specs flagged
  Needs review/validation blocks save/no DEFERRED logs/retry; manual runs reset
  cadence (no trigger field); editor off-main cached cron validation/
  description (bounded LRU cache, pending save guard), off-main next-3 preview
  (60s bucket, actual cron occurrences, calendar-only single next instant),
  legacy chips disabled while advanced spec active with note, Settings
  canonical dirty reset, worker tick preview, priority Text+steppers,
  schedule+conditions hints. Limits: preview approximate/Doze, no visual
  picker/drag-drop/overlap-diff, same-day windows only, no exact alarms,
  WorkManager/cron minute precision best-effort.
- **AUTO-03 Done-with-limits**: `NetworkSnapshot` ethernet/vpn/metered/usb/
  networkSpeedKbps/powerSave/thermalStatus; rule+settings allowEthernet/
  allowUsb/allowVpn/pauseInPowerSave/pauseOnThermalStress/minNetworkSpeedKbps;
  WIFI_ONLY requires unmetered&&!metered plus allowed transport; ANY_NETWORK
  allows metered while honoring allow flags; conflicting snapshot conservative;
  VPN over allowed Wi-Fi SSID may fail closed if wifiName unavailable
  (on-device untested); thermal MODERATE(2) API29+; USB API31+; speed nominal
  downstream link kbps unknown/0 never defer; transient deferral statuses
  NETWORK/VPN/POWER_SAVE/THERMAL/SPEED/BATTERY; routine states NOT_DUE/
  MANUAL_ONLY/SCHEDULE_WINDOW/SCHEDULE_WEEKDAY/SKIP_RECENT/INVALID_SCHEDULE
  non-deferral success; documented `describeStatus` precedence; condition
  UI/validation/summaries. Limits: no per-network profiles, speed nominal,
  VPN+SSID on-device untested.
- **AUTO-08 Partial**: `ScheduleRescheduleReceiver` (`RECEIVE_BOOT_COMPLETED`;
  `BOOT_COMPLETED`/`MY_PACKAGE_REPLACED`/`TIME_SET`/`TIMEZONE_CHANGED`;
  exported protected broadcasts; rethrows CancellationException; finally
  finish) reschedules periodic + enqueues one-time unique catch-up
  `webdav-sync-catch-up` ExistingWorkPolicy.KEEP same constraints/30-min linear
  backoff; `schedule()` cancels stale catch-up; corrupt settings/rules/
  store-reset skips update/catch-up without cancelling existing work, valid
  manual-only cancels; rule toggle/delete reschedule off-main; rule save
  reschedules; battery-optimization status card (API guard,
  `ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS`, no new permission) + Doze
  guidance; schedule-only “Why didn't it run?” hides healthy eligible/not-due,
  shows blocked/invalid/deferred reasons with manual-only vs schedule-only
  labels. Limits: no exact alarms/watchdog, onboarding limited to battery
  card, corrupt servers/logs still reschedule, startup self-heal corruptKeys
  caveat, manual runs reset cadence.
- **SEC-01 historical (Phase 3)**: pure `AppLockPolicy` was added but not
  wired; Phase 3c wired it (see status above).
- **SEC-04 historical (Phase 3)**: pure `LogRedaction`/`DiagnosticsBundle`
  NONE/PATHS/STRICT helpers with always-on secrets and deterministic bundle
  were added but not wired; Phase 3c wired display/export (see above).
- **UX-07/UX-11 historical (Phase 3)**: schedule editor/cron preview/
  why-didn't-run/condition controls/priority/help snippets; still no visual
  schedule picker/drag-drop, overlap/diff preview, full guided onboarding/
  remediation.
- **Files historical (Phase 3)**: new `sync/CronExpression.kt`,
  `sync/ScheduleEvaluator.kt`, `sync/LogRedaction.kt`,
  `sync/DiagnosticsBundle.kt`, `sync/AppLockPolicy.kt`,
  `ui/ScheduleFormUi.kt`, `ui/ConditionFormUi.kt`, `ui/DiagnosticsUi.kt`,
  `worker/ScheduleRescheduleReceiver.kt`; changed `Models.kt`,
  `RuleConditions.kt`, `SyncEngine.kt`, `worker/SyncWorker.kt`,
  `worker/SyncScheduler.kt`, `ui/SyncPresentation.kt`, `ui/SyncViewModel.kt`,
  `ui/App.kt`, manifest.
- **Tests historical (Phase 3)**: main XML `app/build/test-results/testDebugUnitTest`: **892 total
  = 891 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 46
  suites** (non-live 887 passed + 5 skipped); +183 tests/+9 suites vs Phase 2
  709/37 (+157 new-suite +26 changed-suite) — new `CronExpressionTest` 8,
  `ScheduleEvaluatorTest` 26, `ExpandedConditionsTest` 9, `LogRedactionTest`
  48, `DiagnosticsBundleTest` 20, `AppLockPolicyTest` 15,
  `ScheduleFormUiTest` 20, `ConditionFormUiTest` 5, `DiagnosticsUiTest` 6;
  changed `RulesAndWorkerTest` 12→24, `SyncEngineTest` 68→69,
  `WebDavUrlAndCodecTest` 17→19, `SyncPresentationTest` 16→27,
  `RuleConditionsTest` 7→7 content updated; lint debug+release clean; debug+
  androidTest APKs built. **Live-rclone verification on main (`4f91d4c`)
  passed** (`/tmp/opencode/v07-phase3-ui-live.log`, `EXIT:0`): 892 total = 891
  passed + 1 rclone skip, 0 failures/errors, 46 suites.
- **Review historical (Phase 3)**: schedules 3 reviewers + 2 delta rounds + fix rounds; security 3
  reviewers + adversarial delta rounds fix2–fix6 + closure delta no P0/P1 on
  contract cases; UI 3 reviewers + 2 delta/fix rounds; remaining P2 notes
  documented in `REVIEW.md` §§16–18; **final UI delta verification of fix2/
  merge `4f91d4c` complete: no P0/P1** (P2 notes: CronExpression LRU eviction/concurrency not unit-tested (cache hit/trim tested); off-main UI coroutine cancellation not exercised by Compose/UI tests (safe by inspection); save status checks pending-cron before non-cron errors (field-level non-cron errors still immediate).
  P2/test gaps: pure-helper UI tests only (no Compose/instrumented UI tests;
  androidTest compile only); security helpers were unwired at Phase 3 (wired
  in Phase 3c above); preview approximate/Doze, no visual schedule picker/
  drag-drop/overlap-diff, same-day windows only, no exact alarms/watchdog;
  speed nominal; VPN+SSID/thermal/USB/battery-optimization on-device untested;
  `name:digits` host:port ambiguity; conservative settings-key false positives.
  Historical `origin/main` at Phase 3 was `3b8c3c8`; current `origin/main` is
  `e23e95e`; version `0.6.0`/9; **v0.7.0 release pending owner**.

**Historical v0.7 Phase 2** merged locally as commits `53c2e5b` (advanced
filters backend), `e505a24` (filter UI, templates, rule health), `d772c00`
(backend review fixes), `5a27d4d` (UI/worker review fixes) and `64d5a2e`
(final review fixes) on Phase 1 docs commit `677c09f` (docs `3b8c3c8`):
- **RULE-01/RULE-04 Done-with-limits**: 8 advanced `FolderRule` fields +
  `FileFilter`; glob/regex/size/date semantics, validation, deterministic
  char-access `MAX_MATCH_STEPS` fail-closed matching; symmetric planner/engine
  enforcement before all plan categories; unencrypted both sides must pass
  own metadata; encrypted local plaintext governs when local exists,
  remote-only skips bounds until downloaded/local; hidden records fully inert
  (no hash migration/pre-hash/baseline refresh/expiry/deletion); filtered
  paths never touched; conflict copies/upload only if pass current path+local
  metadata filters else unresolved conflict with note; `resolveConflicts`
  validates current filter, fresh local metadata for KEEP_LOCAL + safety for
  KEEP_REMOTE, filtered paths left untouched with failure log; invalid filter
  pre-validated before network/record mutation; `RuleIdentity` includes all
  fields (glob lists normalized sorted/deduped order-insensitive, regex/
  whitespace verbatim, blank patterns preserved), changes clear records;
  `EngineRules.recordBelongsToRule` checks path filters; metadata-filtered
  records stay inert and re-visible conflict detected; overlap stays
  conservative. Limits: file paths only not directories; tester single-side
  local metadata; char-access ReDoS budget not hard timeout/no absolute ReDoS
  guarantee; conservative overlap; date inputs validated text fields.
- **RULE-03 Done-with-limits**: built-in templates All files (two-way), Photos
  backup, Documents two-way, Offline mirror, Large media backup; legacy
  wizard preset labels/CSV preserved; wizard/edit picker confirmation on
  edited drafts + edit overwrite warning; selection tracking clears on manual
  managed-field edits; templates never touch encryption/schedule/notifications/
  paths/server. Limit: custom saved templates NOT persisted.
- **RULE-06 Partial/Done-with-limits**: pure `SyncPresentation` health
  helpers/UI in folder cards/Home/inspector: latest outcome/status, conflict
  count, tracked files/plaintext bytes (local size incl. real 0; encrypted
  unknown local 0 not ciphertext; metadata-filtered inert skipped when rules
  supplied; legacy/incomplete approximated), approximate next-run wording
  (global `Background schedule (approx.) · about every X h` via effective
  worker interval min(global, per-folder) matching `SyncScheduler`; per-folder
  from latest actual run vs `scheduleHours` incl. disabled/manual/no-log
  eligible/due/overdue; WorkManager/Doze may delay); shared latest-log
  timestamp + later-index tie-break Home/Logs/Inspector; per-rule DEFERRED
  logs + app-level summary via `WorkerGate`/`WorkerDeferrals`;
  `RuleConditions.latestRunByRule` ignores DEFERRED for scheduling so blocked
  rules retry with backoff not NOT_DUE while latest DEFERRED log shows
  Deferred in health; mixed runs log actual rule runs only. Limits: heuristic/
  approximate next-run; no storage/quota summary or quick actions.
- **UX-07 Partial / UX-11 Partial**: collapsible Advanced filters in
  FolderForm new/edit/wizard with patterns one per line (whitespace preserved,
  blank lines dropped), optional regex, min/max size with Bytes/KiB/MiB/GiB
  (1024), modified after/before validated `yyyy-MM-dd` text fields (no date
  picker; minimum 1970 epoch >=0; non-aligned stored epochs preserved when
  text unchanged; explicit-zone helpers), tester/preview with sample path/
  size/date showing INCLUDED/EXCLUDED + reason shared `FileFilter` semantics
  (tester single-side local metadata, encrypted note/warning when bounds
  active), inline validation blocks wizard Continue/Save, auto-expand
  advanced on error + error count header, summaries/chips/cards/inspector,
  dirty/discard/snapshot preservation, large-font FlowRow/scroll; help
  guidance snippets (filters syntax/examples, encrypted metadata note,
  weak-ETag/capability pointer, conflict-copy filter note, trash manual
  restore note). Limits: schedule picker/visual cron/overlap-diff preview and
  full guided onboarding/remediation not complete. `.wdsignore` (RULE-02) and
  rich notifications (AUTO-07) remain Planned.
- **Main files**: added `sync/FileFilter.kt`, `ui/FilterFormUi.kt`,
  `ui/RuleTemplatesUi.kt`; changed `Models.kt` (8 fields), `Planner.kt`,
  `SyncEngine.kt`, `LocalFs.kt` (`EngineRules`), `RuleOverlap.kt`,
  `RuleConditions.kt`, `worker/SyncWorker.kt` (`WorkerDeferrals`,
  `WorkerGate`), `WebDavClient.kt` (buffer-limit label MiB),
  `ui/SyncPresentation.kt`, `ui/App.kt`.
- **Tests at final Phase 2 worktree (`/tmp/opencode/wt/v07-filters-final`,
  `64d5a2e`): 709 total = 704 non-live passed + 5 `LiveWebDavTest` skipped,
  0 failures, 37 suites**; +78 tests/+3 suites vs Phase 1 631/34 — new
  `FileFilterTest` 19, `FilterFormUiTest` 18, `RuleTemplatesUiTest` 8;
  changed `PlannerTest` 23→30, `RuleConditionsTest` 6→7, `RuleOverlapTest`
  6→7, `RulesAndWorkerTest` 8→12, `SyncEngineTest` 56→68,
  `SyncPresentationTest` 9→16, `WebDavUrlAndCodecTest` 16→17; lint
  debug+release clean; debug+androidTest APKs built. **Live-rclone
  verification on main (`64d5a2e`) passed** (`/tmp/opencode/
  v07-filters-final-live.log`, `EXIT:0`): **709 total = 708 passed + 1 rclone
  skip, 0 failures/errors, 37 suites**; **focused final delta verification of
  `64d5a2e` complete: no P0/P1** (P2 notes: DEFERRED log volume on persistent
  deferrals — up to `MAX_DEFERRALS` retries per period, 30-min backoff,
  deliberate trade-off, could rotate 200-entry log cap; pre-existing
  manual/global scheduling edge now reflected in UI wording, KDoc at
  `SyncPresentation.kt:304-305` slightly broader than global branch — known
  note; no other issues).
- **Review**: Phase 2a backend 3 reviews + Phase 2b UI 3 reviews (no P0; P1s
  fixed in `d772c00`/`5a27d4d`/`64d5a2e`); two delta reviews (backend/UI)
  found P1s fixed in `64d5a2e` (`resolveConflicts` fresh local metadata,
  deferred-log scheduling). Final delta verification complete: no P0/P1; P2
  notes = DEFERRED log volume on persistent deferrals (up to `MAX_DEFERRALS`
  retries per period; 30-min backoff, deliberate trade-off; could rotate
  200-entry log cap), pre-existing manual/global scheduling edge now reflected
  in UI wording (KDoc at `SyncPresentation.kt:304-305` slightly broader than
  global branch — known note), and no other issues. P2/test gaps: pure-helper
  UI tests only (no
  Compose/instrumented UI tests; androidTest compile only), Android `Store`
  persistence of `WorkerDeferrals` notices not directly JVM-tested, tester
  single-side local metadata, deterministic char-access ReDoS budget not time
  interrupt, no custom saved templates, date text not picker, filters file
  paths not directories, overlap conservative. `origin/main` remains
  `677c09f` until push; docs dirty pending supervisor commit; version
  `0.6.0`/9; **v0.7.0 release pending owner**.

**Historical v0.7 Phase 1** merged locally as commits `5f4442a` (Phase 1a
protocol core), `68dbb61` (Phase 1b TLS/proxy/capability UI) and `95416d5`
(review fixes) on plan commit `2ea53d1` (docs `677c09f`):
- **DAV-01 Partial / UX-06 Done-with-limits** (historical Phase 1; Phase 8 at
  `b6c80b1` wires report dialog Copy/Share UI and adds expiry warnings):
  capability probe backend (`ServerCapabilities`,
  `WebDavClient.probeCapabilities`), persisted per-profile report tied to
  config fingerprint and saved only on committed save, health UI +
  recommendations, form validation; limits at Phase 1 were: no deep csync/
  checksum/partial-PUT probe, no capability report copy/share,
  sync-collection advertised-only.
- **DAV-03 Done-with-limits / SEC-05 Partial-Done-with-limits**: custom CA PEM
  import + system trust, PKCS#12 client cert encrypted in Keystore, cert
  metadata/remove UI, pin precedence, hostname verification always on,
  expired/future pinned certs rejected, 64-hex pin validation, unreadable
  secret guidance, cert parsing off main thread/debounced, TOFU fetch supports
  proxy/mTLS/transport; limits at Phase 1: TLS version hints absent, PKCS12
  device-bound re-import after restore, no automated expiry warning/rotation
  (Phase 8 adds UI expiry warnings for custom CA/client cert with pinned
  fingerprint UNKNOWN and manual rotation).
- **DAV-05 Done-with-limits**: per-profile HTTP/SOCKS proxy + HTTP Basic 407
  proxy auth wired through shared `WebDavClientConfig`; limits: no global
  proxy, SOCKS auth unsupported by OkHttp, HTTP Basic proxy auth only.
- **DAV-06 Done-with-limits**: per-profile timeouts 1..600 s (default
  15/120/120), `maxRequestAttempts` 1..10 default 2 (legacy `retryCount`
  migration), HTTP/2 toggle, Expect with 417 retry-once, HTTPS-only validated
  before client construction, injected timeout preservation; limits: no
  keep-alive tuning, ignored Expect can wait up to read timeout, retry sleep
  capped 2 s.
- **DAV-10 Partial / DAV-12 Done**: HTTP-date Retry-After strict GMT/UTC/ISO-Z,
  strict 207 multistatus MOVE/DELETE/PUT/putReplace/deleteRemoteConditional
  with capped failure detail (10/4096), strict status parsing, 413/423/424/
  507/417/429 mapping, upload ambiguity 207/507/all 4xx except 408 explicit,
  locale-independent percent encoding + path/Unicode/whitespace/traversal/
  no-double-encoding tests; remaining DAV-10: If header/lock tokens, COPY 207,
  If-Unmodified-Since, global 429 backoff; live cross-server/fuzz remains
  QA-02/QA-04.
- **DAV-13 Partial**: capability-aware recommendations only (no automatic
  fallback/presets).
- Shared `WebDavClientConfig.fromProfile`/`WebDavClient.fromProfile` used by
  engine, connection test, probe, picker; form save preserves all fields; new
  main files `ProfileSecrets.kt`, `ProxyConfig.kt`, `WebDavClientConfig.kt`,
  `ServerSettingsUi.kt`, `ServerCapabilities.kt`, `RetryAfter.kt`; test-only TLS
  fixtures under `app/src/test/resources/tls/` (RSA-2048/SHA-256 CA/server/
  client incl. expired/future fixtures; passwords `serverpass`/`clientpass`;
  valid to 2036; not packaged).
- **Historical Phase 1 tests (live rclone run at `95416d5`,
  `/tmp/opencode/v07-merge-live.log`): BUILD SUCCESSFUL — 631 total = 630
  passed + 1 skipped, 0 failures, 34 suites** (4/5 `LiveWebDavTest` pass, 1
  rclone precondition skip); without live env **626 non-live passed + 5
  `LiveWebDavTest` skipped**, 0 failures; `lintDebug` + `lintRelease` clean;
  `assembleDebug` + `assembleDebugAndroidTest` compiled. New/changed suites:
  `ServerCapabilitiesTest` 10, `WebDavTransportAndStatusTest` 11, `TlsProxyTest`
  15, `Phase1bFixesTest` 17, `ServerSettingsUiHelpersTest` 9; `PropfindParserTest`
  15→18, `WebDavPathsTest` 4→9, `WebDavUrlAndCodecTest` 12→16. Review: Phase 1a
  3 reviewers + Phase 1b 3 reviewers complete, fixes in `95416d5`, **delta
  verification complete: no P0/P1** (only P2 notes: legacy message fallback
  missing 507 code; direct-`<prop>` responses without status line tolerated;
  capability report dropped on edit-and-revert; cert-chain ordering edge; P12
  base64 fingerprint/encode main-thread work; `REVIEW.md` §14 historical).
  Phase 1 is superseded by historical Phase 2/3/3c/4/4b/5/6/7 and current Phase 8 above.

**Final v0.7.0 release summary:** **v0.7.0 "Everyday power & server
compatibility" released 2026-12-31 at `fb1a215`** (annotated tag `v0.7.0`;
version `0.7.0`/10; GitHub Release published non-draft/non-prerelease and
verified; release workflow `52925532793` success; assets
`webdav-sync-v0.7.0.apk` 2,565,681 B + `SHA256SUMS`; APK SHA-256
`ca9bdd1c62fcf0c7b77d8141cafcca11ac6ae933bd2e9d4183b5ccbb736f39bd`; V3 signer
DN `CN=WebDAV Sync, OU=Release, O=npnpatidar, L=India, ST=India, C=IN`,
cert SHA-256 `b56f9df1b3e937f40c8194752ef3f06732666c7a6bb9a43b85595a5ad3aa948d`;
main CI on `fb1a215` green `52923520195`; artifacts copied to
`~/Download/webdav-sync-v0.7.0.apk` + `.SHA256SUMS` and
`~/Download/webdav-sync-v0.7.0/`; local signed release build on `fb1a215`
passed full unit/lint/debug/androidTest/assembleRelease with 1279 tests, 0
failures, local APK SHA differs from authoritative published CI asset due
non-reproducible build while cert SHA matches). Post-release QA-07
release-check V3 parser hotfix `81ccd57` is on `origin/main` (CI green
`52927249026`; self-tests 220 assertions; real v0.7.0 APK parsing passes;
tag remains at `fb1a215`; docs follow-up pending commit). All v0.7 phases 1–8
complete and reviewed with no open P0/P1; **1279 tests across 64 suites**
(live rclone 1278 passed + 1 skip; non-live 1274 passed + 5 skipped, 0
failures/errors); `lintDebug`/`lintRelease` clean (6 pre-existing hints);
debug + androidTest APKs built. Documented per-phase limitations remain in
the sections above and `REVIEW.md` §§14–29.

Previously released baseline **`v0.6.0`** at `f4ce09a` (tag `v0.6.0`;
release-prep docs `15ae7f8`; released 2026-12-29): 557 tests across 29 suites, live rclone
verification 556 passed + 1 skipped, 0 failures; without live env 552 passed
+ 5 skipped. `v0.6.0` includes `verifyContents` content verification (requires
Propagate edits), BASELINE records for newly seen matching files, fail-closed
download/PUT hash handling, keep-both conflict copies, explicit conflict
resolution, `allowWeakServerEtags` weak/missing ETag compatibility, Batch A
copy-promote replace fallback + cross-run download resume (strong ETag +
known size only, stable `.wds-part-<key>`/`.wds-resume-<key>`, strict v1
sidecar, 7-day expiry, 1-hour orphan sweep, privacy note), remote trash
basename privacy under any encrypted rule, within-run Range resume, WDS4 size
padding, encrypted folder names, and an instrumented `androidTest` suite that
compiles in CI. Historical merged `8b8c050` verification: 500 tests = 499
passed + 1 skipped with live rclone, 26 suites; historical v0.5.1 at `af0315e`:
468 tests = 467 passed + 1 skipped, 25 suites; released v0.5.0: 419 tests =
418 passed + 1 skipped. PR #1 merged as `f3502ad`; PR #3 deferred.

Active v0.7 Phase 3c limitations: app lock device credential only/no in-app
PIN/no androidx.biometric prompt library, no lockout/audit/per-profile audit,
no notification/widget gating, no Compose/device instrumentation tests
(Intent/Keyguard/SAF wiring compile/inspection only), recovery from invalid
in-memory config via clear app data/reinstall/system settings (persisted
invalid timeout/flags normalized safely); redaction applies to in-app logs
and exported debug bundles only, notifications counts-only/no log text but no
content-hiding option, no sync metrics/structured transfer events/log
retention/archive, no debug bundle import/archive/retention UI and pending
export in-memory only (not process-death durable), no Compose/instrumented
tests; `SyncViewModel.consumeMessage` no direct unit test (UI wiring/clear
helper tested); generic path heuristic bounded/conservative with deliberate
over-redaction limits and PATHS may hide rule/profile names/segments;
extensionless arbitrary names only hidden when known from state; anchored
path/URL tails ≤4 continuation tokens/2048 URL chars, generic path 512 chars,
standalone filename ≤2 continuations/3 words with case guards; input 256 KiB/
output 64 KiB; prepared over-bound conflict chunks privacy-covering but cost
scales (UI context includes all state log conflicts, normally one pass);
unkeyed 12-hex pseudonyms offline-dictionary risk; `name:digits` host:port
ambiguity and conservative settings-key false positives (`keyboard*`/
`monkey*`/`hashtag*`/`author*`) documented; `FLAG_SECURE` already baseline
global. Main live-rclone verification on `d629a1c` passed
(`/tmp/opencode/v07-security-ui-live.log`, `EXIT:0`): 947 total = 946 passed + 1 rclone skip, 0 failures/errors, 49 suites; final closure verification
of `d629a1c` complete: no P0/P1 (P2 notes above).

Historical v0.7 Phase 3 limitations: schedule preview/WorkManager ticks
approximate (Doze/min 15 min; cron minute precision best-effort), no visual
schedule/cron picker or drag-drop/overlap-diff preview, same-day windows only,
no exact alarms/watchdog, invalid schedules unscheduled/no DEFERRED/retry,
manual runs reset cadence/no trigger field; conditions no per-network
profiles, speed nominal unknown/0 never defers, VPN+SSID on-device untested,
USB API31+/thermal API29+, conflicting snapshots conservative; reliability
corrupt servers/logs reschedule/startup self-heal corruptKeys caveat/
onboarding limited to battery card; INVALID_SCHEDULE/routine states
non-deferral; Phase 3 security helpers were pure/unwired then (wired in
historical Phase 3c above; notifications still not hidden then, Phase 4/4b adds content-hiding backend + wired UI toggle); pure-helper UI tests only
(no Compose/instrumented UI tests; androidTest compile-only); UI final delta
verification of fix2/merge `4f91d4c` complete: no P0/P1 (P2 notes:
CronExpression LRU eviction/concurrency not unit-tested (cache hit/trim
tested); off-main UI coroutine cancellation not exercised by Compose/UI tests
(safe by inspection); save status checks pending-cron before non-cron errors
(field-level non-cron errors still immediate); live-rclone verification on
main (`4f91d4c`) passed 892 total = 891 passed + 1 rclone skip, 0
failures/errors, 46 suites.

Historical v0.7 Phase 2 limitations: filters match file paths only (no directory
pruning), overlap checks conservative, deterministic char-access ReDoS budget
not a hard timeout/no absolute ReDoS guarantee, filter tester models
single-side local metadata, date fields validated text not pickers, custom
saved templates not persisted, templates leave encryption/schedule/
notifications/paths/server untouched, rule-health next-run wording
heuristic/approximate with no storage/quota summary or quick actions, tracked
totals approximated for legacy/incomplete records, pure-helper UI tests only
(no Compose/instrumented UI tests; androidTest compile-only), Android `Store`
persistence of `WorkerDeferrals` notices not directly JVM-tested; `.wdsignore`
(RULE-02), rich notifications (AUTO-07), date picker, visual schedule
picker/cron preview, full overlap/diff preview and full guided onboarding/
remediation remain unimplemented (UX-07/UX-11 Partial); focused final delta
verification of `64d5a2e` complete: no P0/P1 with P2 notes above; live-rclone
verification on main (`64d5a2e`) passed 709 total = 708 passed + 1 rclone skip,
0 failures/errors, 37 suites.

Historical v0.7 Phase 1 limitations: custom CA added to system trust (pin
takes precedence); hostname verification always on; TLS version hints absent;
PKCS12 device-bound re-import; no automated cert expiry warning/rotation then
(Phase 8 adds UI expiry warnings; pinned fingerprint UNKNOWN; rotation manual,
no push/automated rotation); per-profile proxy only (no global/PAC), SOCKS auth unsupported by OkHttp, HTTP
Basic proxy auth only; no keep-alive tuning; ignored Expect waits up to read
timeout; retry sleep capped 2 s; capability probe no deep csync/checksum/
partial-PUT probe, copy/share absent, sync-collection advertised-only,
recommendations only (DAV-13); remaining DAV-10 If/lock tokens, COPY 207,
If-Unmodified-Since, global 429 backoff.

Remaining v0.8 work (plus optional/device/P2 work including Phase 2 and historical v0.6.0 items): ARCH-03 C/D (parallel opt-in/client hardening; v0.9), XFER-07 S3b recovery/reconciliation/S2 completion merge next (or ARCH-03 C parallel opt-in foundations) + S4–S6 (downloads/conflict-copy/restore/sidecar cleanup; worker/app-start maintenance/notifications/clear/status/UI; parallel), XFER-07 owner decisions pending production enablement/storage (`EngineDeps.journalStore` null in productionDeps), retention/TTL confirmation, recovery UX; DAV-02 S6 owner decisions pending (R20/R36: experimental toggle placement/final wording/trust/templates own switch/fallback notes/live server/Compose-device tests/capability advertised-not-verified/no automatic REPORT probe/default off preserves behavior), DAV-07 L2 delivered (R39) with engine locking research/deferred and owner go/no-go/noncompliant policy/UI visibility/templates pending, XFER-01 parallel opt-in/client hardening, XFER-08 COPY/MOVE engine, XFER-05a/b, ARCH-01/02/05/06, QA-01/02, UX-01/12/13, DAV-10 wiring; Phase 8q ARCH-03 B2 limits (workers hardcoded 1/1 sequential, no settings/UI/parallel/Models changes, no observable sequential behavior change, RuleJobExecutor directly constructs canonical groups, conflict-copy runtime path key not scheduler-lock-covered sequential-only, parallel worker pools/settings/UI/fail-fast policy/per-call retry attribution deferred C/D, compound ensureLocalDir/ensureRemoteDir and RuleRunMap cross-key/phase-local states need single-flight/pre-creation before >1 workers, diagnostics/progress/bandwidth/remote-client parallel hardening C/D, canonical stage no-op stubs documented, no Compose/device tests, check-then-act limitations documented; `REVIEW.md` §49); historical Phase 8p DAV-02 S6 limits (experimental per-rule toggle default off `FolderRule.useSyncCollection=false`, owner decisions pending exposure/help/trust/templates/fallback notes, fallback limited to unsupported protocols/token/response/404 cases (hard 401/non-token 403/429/5xx/network/IO surface as normal sync errors), unknown capability attempts REPORT/token while advertised false skips, baseline rebuild vs abnormal old state retained, no live compliant RFC 6578 server verified (rclone lacks REPORT; dedicated env absent skips; MockWebServer/raw OkHttp/fakes primary), `LiveSyncCollectionTest` smoke only/not compliance proof/only unchanged `SyncLevel.ONE`, no Compose/device UI tests, capability advertised-not-verified/no automatic REPORT probe/no capability verification, quota/lock/checksum lines unchanged, sanitized static share/copy no URLs/tokens/paths/credentials, tokens/paths not logged/shared/archived, default off preserves behavior, delta P2 copy precision notes summary unqualified automatic fallback/507-limit nuance/inspector row wording comments; `REVIEW.md` §48); Phase 8o DAV-02 S5 historical limits (default opt-in off `FolderRule.useSyncCollection=false`, no visible toggle/help/server capability wording then (S6 delivered Phase 8p), no live compliant RFC 6578 server verified (rclone lacks REPORT; MockWebServer/fakes only), origin internally derived, conflict resolution full PROPFIND, REPORT/token cancellation predicate-only mid-socket limitation, capability explicitly false profiles full-listing + old state retained, token-first baseline/raw entries incl reserved/hidden/encrypted before filtering, clean fallback/removal confirmation rebuilds reconciled baseline with fresh token and commits atomically with records, abnormal paused/cancelled/error/safety-blocked/commit-mismatch/token-unavailable retain old state/token, no remote delete synthesis/pending removals never persisted, tokens/paths not logs/debug/share/archive, ConfigArchive excludes listing state, fallback abnormal retention not individually parameterized in tests, no Compose/device tests; delta P2 notes fetchSyncToken KDoc 403/auth wording + missing cancellation cross-reference, token text-length branch reachability; `REVIEW.md` §47); Phases 8m/8n limits (ARCH-03 Slice A+B1 thread-safe support/wiring only, workers stay 1/1/sequential/no settings/parallel/Models/UI changes, owner decisions pending concurrency default/UI/thermal/failure/Digest/archive/parallel scope/AUTH breaker/cut; XFER-07 S1+S2 no engine wiring/journal writes/recovery/UI/worker, S3–S6 remaining, single-process/no cross-process lock, InMemory parity limits, S3/S4 binding+generation+protected paths/trim after merge, Android device tests absent); Phases 8i–8l limits (ARCH-03 Slice A primitives historical; XFER-07 S1 no engine/Store/UI/ConfigArchive wiring/single-process/Android backup exclusion inspected not device-tested/protected-stage fail-closed-over-cap; DAV-02 S3 no engine REPORT wiring/opt-in UI/state device-local excluded from ConfigArchive/backups/share/disable preserves+rejects late writes/toggle-off clear S5–S6/path-case account binding documented/no device tests; DAV-02 S4 REPORT transport exists but engine/token commit/UI/opt-in absent and probe does not issue REPORT/no live compliant REPORT server (rclone lacks REPORT)/404 S5 missing-root contract/paging bounds+repeated token+removal confirmation+staleness+atomic commit+safety rollback S5/S6 live skip+stale conformance+UI switch/explicit origin override caller-trusted test-only/REPORT-only cancellation tiny non-REPORT delta/`Multistatus.toString` static errorMessage); Phase 8h SYNC-02 limits (opt-in global toggle only/no per-rule override/not RuleIdentity; encrypted always streaming GET/decrypt; destructive verification requires recorded localHash/legacy records block destructive when enabled; baseline mismatches no keep-both conflict copies; explicit conflict resolution/trash sweeps/conflict-copy normal uploads not verified; verification GET single attempt no engine retry loop; pause waits current verification operation; extra network/IO opt-in; no Compose/device tests; response Digest cannot avoid GET; ConfigArchive schema v1 older strict readers reject new archives because verifyRemoteContent always emitted; P2 notes markPaused partial bytes direct-use/pre-existing, direct tracker throttle interval); Phase 8f/8g/8d/8e/8c/8b/1 documented limits (see `REVIEW.md` §§30–46); run Compose/instrumented UI and Android `Store` WorkerDeferrals tests on device/KVM; add custom saved templates, date picker, directory filters and non-conservative advanced-filter overlap analysis if pursued; run instrumented tests on device/KVM; on-device verification of SAF/Keystore/WorkManager/TLS pinning; post-upload `stat` fallback; PR #3 deferred; optional P2 test-coverage additions from v0.6.0 delta verification, copy-promote non-atomic crash window/unknown-size backup copy fallback fail-closed, unencrypted partial plaintext may persist up to 7 days, cross-run resume strong-ETag/known-size only, weak-compat residual risks, and P2 limitations (local-only same-size/same-mtime edits not proactively uploaded when verifyContents is off, migration laundering, BASELINE one-time hash cost + timer start/reset + diff-bytes snapshot semantics, verifyContents Propagate-edits dependency/visible-only/legacy fallback, spooled pre-PUT digest caveat, local `.wds-trash-*` plaintext on device, blank-ETag stat size-only fallback when listing mtime unknown, stat residual race, empty quoted ETags rejected strictly, weak server ETag response requirement, expiry skip repeat, backup→promote TOCTOU) (see `TESTING.md`, `HANDOFF.md`).
on device/KVM; add custom saved templates, date picker, directory filters and
non-conservative advanced-filter overlap analysis if pursued; run
instrumented tests on device/KVM; on-device verification of SAF/Keystore/
WorkManager/TLS pinning; post-upload `stat` fallback; PR #3 deferred; optional
P2 test-coverage additions from v0.6.0 delta verification (cancel inside
`moveLocalToTrash` copy-drain test, direct `resolveConflicts` success-log
listing diagnostic test, blank-ETag mtime-unknown size-only fallback test),
copy-promote non-atomic crash window and unknown-size backup copy fallback
fail-closed, unencrypted partial plaintext may persist locally up to 7 days,
cross-run resume strong-ETag/known-size only (no upload resume/generic
chunking), weak-compat residual risks, and P2 limitations (local-only
same-size/same-mtime edits not proactively uploaded when verifyContents is off,
migration laundering, BASELINE one-time hash cost + timer start/reset +
diff-bytes snapshot semantics, verifyContents Propagate-edits
dependency/visible-only/legacy fallback, spooled pre-PUT digest caveat, local
`.wds-trash-*` plaintext on device, blank-ETag stat size-only fallback when
listing mtime unknown, stat residual race, empty quoted ETags rejected
strictly, weak server ETag response requirement, expiry skip repeat,
backup→promote TOCTOU) (see `TESTING.md`, `HANDOFF.md`).

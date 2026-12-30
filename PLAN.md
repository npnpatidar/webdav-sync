# Detailed plan — WebDAV Sync v1

Refined requirements: `REQUIREMENTS.md`. Toolchain copied from the proven
`/home/naresh/repo/mcq` setup (read-only reference): Gradle wrapper 9.6.1,
AGP 9.4.1, Kotlin 2.2.10, Compose BOM 2026.09.00, compileSdk 37 / targetSdk
36 / minSdk 26, JDK 17, `~/android-sdk`, QEMU AAPT2 override on this ARM64
NixOS host via `apk-build/env.sh` (see `BUILDING.md`).

---

# WebDAV best-in-class feature plan (living document)

**Last updated:** 2026-12-30 (IST) · **Released baseline:** v0.6.0 (`f4ce09a`, 557 tests) · **Current local main:** v0.7 Phase 4 (SEC-02 encrypted config archive engine + XFER-02/03/ARCH-03/AUTO-07/SEC-04 transfer progress controls & rich notifications) at `5b1729a` on branch `feature/v1-webdav-sync` (7 commits ahead of `origin/main` `f74e841`; docs dirty pending commit/push/CI): merge `07cb62f` (SEC-02 `df1d3b9` engine + `7293670` review fix `feat/v07-config-archive-fix`), merge `73cca8f` (transfer `6200201` backend + `af1a6c8` review fix `feat/v07-transfer-fix`), fast-forward `5b1729a` (transfer fix2: cancel running retry worker cooperatively), linear on Phase 3c docs `f74e841`; **worktree XML `/tmp/opencode/wt/v07-transfer-fix2/app/build/test-results/testDebugUnitTest`: 1054 total = 1049 passed + 5 `LiveWebDavTest` skips, 0 failures/errors, 52 suites**; **main live-rclone verification on `5b1729a` passed** (`/tmp/opencode/v07-phase4-live2.log`, `EXIT:0`): **1054 total = 1053 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 52 suites**; lint debug+release clean (6 pre-existing hints); debug + androidTest APKs built; **config archive delta verification complete: no P0/P1**; **final P1 cancel-running-retry fixed `5b1729a` and its focused delta verified no P0/P1/P2**; version still `0.6.0`/9 until owner-approved `v0.7.0` release (`v0.7.0` release pending owner). Reviews: config archive 3 specialist reviews no P0, P1s fixed in `7293670`, delta complete no P0/P1 (P2 notes in `REVIEW.md` §20); Transfer backend 3 specialist reviews no P0; P1s fixed in `af1a6c8`; delta reviews complete; final P1 cancel-running-retry fixed `5b1729a` and its focused delta verified no P0/P1/P2 (P2 notes in `REVIEW.md` §21). Historical Phase 3c security UI/integration at `d629a1c` (docs `f74e841`, 947 tests/49 suites; `REVIEW.md` §19); Phase 3 historical at `4f91d4c` (schedules/conditions/reliability, security/privacy core helpers, schedule/conditions UI; 892 tests/46 suites; `REVIEW.md` §§16–18); Phase 2 historical at `53c2e5b`/`e505a24`/`d772c00`/`5a27d4d`/`64d5a2e` (709 tests/37 suites; `REVIEW.md` §15); Phase 1 historical at `5f4442a`+`68dbb61`+`95416d5` on `2ea53d1`, docs `677c09f` (631 tests/34 suites; `REVIEW.md` §14). · **Research basis:** competitor comparison dated 2026-12-29 (FolderSync 4.17.0, Autosync Universal, EasySync 1.29, ArrowLoop 3.5.0, Round Sync forks, Syncthing-Fork 2.2.0.2, Nextcloud Android 35.1.1, ownCloud Android 5.0.0, Material Files 1.7.5, rclone 1.76.1, Unison 2.54.0).

## 0. Goal, scope and owner decisions

**Goal:** make WebDAV Sync the **best-in-class Android app for generic WebDAV folder sync** — across data safety, protocol correctness, performance/large files, automation, filtration, versioning/restore, security/TLS, accessibility and operability.

**Owner scope decisions (2026-12-29):**
1. **Distribution is out of scope** — no Play Store/F-Droid listing, ASO, marketing, store screenshots, staged rollout or in-app review prompts. Signed GitHub releases + CI remain.
2. **Non-WebDAV backends are out of scope** — no FTP/SFTP/SMB/S3/cloud drives/Nextcloud-ownCloud-specific APIs/OAuth/provider chunked upload/rclone wrapping/P2P Syncthing/cloud-to-cloud. Everything must work against **generic WebDAV** (HTTP/HTTPS + WebDAV methods) plus optional standard extension discovery.
3. Everything else from the 2026-12-29 research comparison is in scope, whether or not a competitor already ships it.

**Non-negotiable invariants (must remain true for every feature):**
- Generic WebDAV only; no Nextcloud-specific protocols/OAuth/provider chunked-upload endpoints (guidance text only).
- Data safety first: default sync never deletes remote files; destructive actions opt-in/explicit with confirmation; overwritten/deleted copies go to trash/versioning first where feasible; failed trash/protect step aborts safely; never silently overwrite both-sides edits.
- No ads, telemetry, analytics or cloud crash reporting; open source (MIT); signed releases with `SHA256SUMS`; dependency verification metadata maintained.
- Every feature ships with unit tests (positive + negative + regression), lint clean, review pass (3 specialist reviewers for significant/domain changes; delta review for fixes), live rclone WebDAV verification where transport is touched, docs/HANDOFF/CHANGELOG updates.
- No new third-party dependency without owner approval; if approved, regenerate `gradle/verification-metadata.xml` and verify on a fresh Gradle home.

## 1. Status legend and maintenance protocol

| Status | Meaning |
|---|---|
| **Done** | Implemented, tested, reviewed, merged and released/current |
| **Done (with limits)** | Core acceptance met and merged; the listed limitations/remaining scope are explicitly deferred/documented |
| **Partial** | Core exists; scope below lists the missing extension |
| **Next** | Highest-priority ready-to-start work |
| **Planned** | Committed backlog item with acceptance criteria; not yet started |
| **Research** | Design/spike required (server support/format/trade-off not settled) |
| **Deferred** | Known good idea, explicitly postponed (dependency/owner decision) |
| **Out of scope** | Excluded by §0 or by WebDAV/Android constraints |

**Maintenance rules**
- IDs are stable; add rows rather than renumber. Move status forward only when merged; record commit/release in the status note at bottom.
- Every **Planned** item has an acceptance-criteria cell that is testable. If a design changes, update the row and the milestone table together.
- Keep the **Research/Traceability** sections aligned with new competitor findings; record research date and URLs in §10.
- Priority: **P0** required for “best-in-class” claim; **P1** major differentiator/power-user need; **P2** polish/advanced; **P3** optional/experimental. Effort: **S** ≤1 day, **M** 2–4 days, **L** 1–2 weeks, **XL** multi-week/architecture change (rough, includes tests).
- Append a dated line to §9 when items complete.

## 2. Baseline — already implemented in v0.6.0 (historical; released `f4ce09a`)

> **Historical baseline note:** this table describes the **released v0.6.0**
> tree (`f4ce09a`, 557 tests across 29 suites). Current local main is **not
> v0.6.0**: v0.7 Phase 1 (`5f4442a`, `68dbb61`, `95416d5` on `2ea53d1`, docs
> `677c09f`) added capability probe/report + health UI, custom CA/client
> certificates + cert management UI, per-profile proxy, per-profile transport
> controls, strict status/207/Retry-After/encoding hardening (631 tests/34
> suites, historical); v0.7 Phase 2 (`53c2e5b`, `e505a24`, `d772c00`,
> `5a27d4d`, `64d5a2e` on `677c09f`, docs `3b8c3c8`) added advanced filters,
> filter/template UI and rule health (709 tests/37 suites, historical); v0.7
> Phase 3 (`4f91d4c`, docs `e23e95e`) added flexible schedules, expanded
> network/device conditions, background rescheduling/reliability diagnostics,
> pure log redaction/diagnostics bundle/app-lock policy helpers and the
> schedule/conditions UI (892 tests/46 suites, historical); v0.7 Phase 3c
> (`f8af5d3`, `0836f9c`, `d260a6f`, `d629a1c`, docs `f74e841`) wired the
> app-lock gate, settings/log display redaction, and sanitized debug bundle
> export via SAF (947 tests/49 suites, historical); and v0.7 Phase 4
> (`df1d3b9`, `7293670`, `6200201`, `af1a6c8`, `5b1729a`; merges `07cb62f`,
> `73cca8f`, fast-forward `5b1729a` on `f74e841`) adds the encrypted
> configuration archive export/import engine (SEC-02) and transfer
> progress/control backend plus rich worker notifications/AUTO-07/SEC-04
> content-privacy backend (**1054 tests/52 suites: 1049 non-live passed + 5
> live skipped** in worktree XML; **main live-rclone verification on `5b1729a`
> passed** (`/tmp/opencode/v07-phase4-live2.log`, `EXIT:0`, 1054 total = 1053 passed + 1
> rclone skip, 52 suites); non-live worktree 1049 passed + 5 skipped). `origin/main` is `f74e841` until Phase 4 docs/commit/push/CI;
> version remains `0.6.0`/9 until the owner-approved v0.7.0 release.

| Area | Shipped capability |
|---|---|
| WebDAV protocol | Generic WebDAV: PROPFIND Depth 0/1, MKCOL, PUT (`If-None-Match:*` create; `If-Match` replace), GET (plain/conditional/`Range`), HEAD, DELETE, MOVE (`Overwrite:F`, `If-Match`, trash/rename); Basic UTF-8 + Digest; TLS leaf pinning (TOFU SHA-256); identity encoding; redirects refused; retries for idempotent 429/502/503/504/network; `Retry-After` seconds; 8 GiB download / 512 MiB unknown-size caps; WDS4 max 8 GiB − 8 MiB; weak/missing-ETag compat mode + Depth-0 `stat` probe; malformed/wildcard `If-Match` rejected. |
| Rules & sync | Multiple profiles/rules; SAF tree folders; upload-only/download-only/two-way; extension include/exclude, recursive, hidden; missing-files-only default; per-rule + global coarse schedules (manual/1/4/6/12/24 h), network unmetered, Wi-Fi SSID allow-list, roaming, charging, battery %, notifications; manual WorkManager run + periodic work + foreground service; process-wide mutex; sequential transfers; rename/delete propagation opt-in (delete+create); delete-after-sync guarded expiry; post-upload stat baseline; BASELINE records; migration. |
| Conflict/data safety | ETag + SHA-256 `localHash` baselines; remote-only edit auto-download when local provably unchanged; both-changed conflict; keep-both conflict copies (two-way); manual conflict review Keep local/remote; failed/conflicted paths keep old baseline; hash-checked replace/delete/expiry/keep-both restore; mid-sync edit guards; fail-closed download/PUT hash; ambiguous PUT recovery; copy-promote fallback; trash retention (30 d default, 0 forever, shared max, stamp-only sweep, download-only no remote sweep); reserved `.wds-*`; opt-in `verifyContents` (requires Propagate edits; visible files); opt-in `allowWeakServerEtags`. |
| Transfers | Download Range resume within-run; cross-run resume (strong ETag + known size; `.wds-part-<key>` + strict `.wds-resume-<key>` sidecar; 7-day expiry; orphan sweep); encrypted two-temp download; upload spool for encrypted/unknown; plain PUT only; no chunking/resume for upload. |
| Encryption | Per-rule opt-in AES-256-GCM streaming WDS3 (600k PBKDF2); legacy WDS2; opt-in WDS4 4 KiB padded (encrypted exact length); encrypted file names (`wds1-`) + folder names (`wdsd1-`, domain-separated 600k KDF); Keystore-protected passwords/passphrases; random trash names for content/folder-only encryption. |
| UI/UX/tests | Material 3 adaptive shell, light/dark/system, edge-to-edge, wizard, labels/chips, remote folder picker (breadcrumbs/search/MKCOL), logs search/filter/conflict review, inspector, storage summary, reduced motion, `FLAG_SECURE`; 557 tests (29 suites; live WebDAV suite 4/5 on rclone), lintDebug/lintRelease clean, androidTest compiles, signed releases. |

## 3. Feature catalogue (backlog)

### 3.1 Sync engine, integrity & conflict policy

| ID | Feature / scope | Status | Pri | Effort | Basis | Acceptance criteria |
|---|---|---|---|---|---|---|
| SYNC-01 | Progressive/background hash baseline: cache local hashes/index, hash in background with progress, opt-in default strategy; avoid repeated reads where metadata already proves change | Planned | P1 | L | Our verifyContents/BASELINE costs; FolderSync/Round Sync analysis | Large library (10k files) first baseline hash resumes after interruption; hash cache reused when size+mtime unchanged; no UI jank; tests/fakes. |
| SYNC-02 | Remote content verification: optionally verify remote bytes at BASELINE / post-resume / post-ambiguous-PUT recovery / before destructive ops (download+hash compare or server checksum, DAV-09) | Planned | P1 | L | BASELINE byte-proof limitation; rclone/Nextcloud checksum | Baseline/recovery can prove remote plaintext/ciphertext hash matches local when enabled; mismatch becomes conflict/error; capped streaming, no temp leak; tests. |
| SYNC-03 | Partial-content digest in resume sidecar (per-chunk/full digest) and sidecar HMAC/tamper hardening | Planned | P1 | M | Design review P2 resume tamper gap | Corrupted/forged partial detected before splice; legacy sidecar rejected/migrated; tests tamper/truncation. |
| SYNC-04 | Rename tracking (local + remote): detect renames and propagate via MOVE when supported instead of delete+create; heuristics hash/size/mtime; fallback delete+create | Planned | P1 | L | rclone track-renames; Syncthing; FolderSync lacks rename detection | Rename on either side appears as MOVE on the other (no duplicate upload); collisions/ambiguous renames fall back safely to delete+create; one-way modes per matrix; tests. |
| SYNC-05 | Case-insensitive / Unicode-normalization collision detection & resolution (NFC/NFD, Windows/macOS servers, trailing spaces) | Planned | P1 | M | Syncthing case conflicts; WebDAV server differences | Colliding logical names flagged safely before transfer; no silent overwrite; option/conflict UI; tests Unicode/whitespace/case. |
| SYNC-06 | Empty-directory sync option (create/remove empty folders locally/remotely) with trash-backed delete | Planned | P2 | M | rclone `--create-empty-src-dirs`; file-manager expectations | Option off by default; with it on empty dirs created/removed symmetrically; deletion goes to trash where applicable; tests. |
| SYNC-07 | ETag/hash-aware tombstone resurrection: same-size remote edit after delete-after-sync expiry re-downloads when ETag/hash changed | Planned | P2 | S | Earlier review gap | Expired file re-downloads if remote ETag/hash changes; unchanged stays suppressed; tests. |
| SYNC-08 | Delete-after-sync "move to trash" option (instead of direct local delete) & configurable expiry behavior | Planned | P1 | S | Research data-safety comparison (FolderSync no trash) | Opt-in per rule: expired files go to local trash then retention; default preserved; tests guards/trash. |
| SYNC-09 | Conflict policy engine: per-rule `MANUAL` (default), `KEEP_BOTH`, `NEWER_WINS`, `PREFER_LOCAL`, `PREFER_REMOTE`, `SKIP`; overwrite choices trash-backed + explicit opt-in; equal-mtime fallback | Planned | P1 | M | FolderSync newest/left/right/overwrite; Autosync keep-both; rclone conflict-resolve; Nextcloud/ownCloud conflict dialogs | Policy applied consistently in all modes; loser always saved to trash/conflict copy for destructive policies; equal mtime defaults to manual/keep-both; tests matrix. |
| SYNC-10 | Conflict-copy customization: configurable suffix/location/pattern (timestamp/device), optional "both conflict copies" for newest-wins | Planned | P2 | S | rclone conflict-suffix; Autosync naming | Per-rule pattern validated; collision-safe; encrypted-name token limits respected; tests. |
| SYNC-11 | Mass-delete / mass-change safety brakes: empty-side guard, max-delete % / count per run, confirmation for mass renames/deletes, anomaly log | Planned | P1 | M | ArrowLoop brakes; rclone max-delete 50%; EasySync 404 wipe incident | Default threshold blocks/defer with confirmation; remote deletion/trash only after approve; tests 404-empty-listing/proxy scenarios. |
| SYNC-12 | Dry-run / pre-sync analysis: compute full plan, display uploads/downloads/replaces/deletes/conflicts with sizes and reasons, allow selective apply/exclude | Planned | P1 | L | FolderSync Analyze; ArrowLoop preview | Preview matches actual plan for all modes; selective run skips unchecked paths safely; no state mutation before apply; tests. |
| SYNC-13 | Undo last sync / sync journal: persisted per-run operations with reverse actions (restore trash/versions) and crash-safe transaction recovery | Planned | P2 | L | ArrowLoop transaction resume; trash/versioning | "Undo" restores replaced/deleted files from trash/versions where possible, refuses unsafe reversals with explanation; tests. |
| SYNC-14 | Additional one-way modes with safeguards: upload-mirror (delete remote extras, trash-backed), download-mirror (delete local extras, trash-backed), upload-and-clean (move/delete local after verified upload) | Planned | P2 | M | Autosync 7 methods; FolderSync mirror/cleanup | Opt-in modes with destructive confirmations/brakes; per-rule direction matrix documented/tested; default unchanged. |
| SYNC-15 | Rule-root & never-synced protection: never cascade-delete rule root or remote/local files with no baseline; explicit warnings | Partial | P1 | S | FolderSync/Autosync top-level folder guards; EasySync incident | Existing protections audited; root/top-pair/untracked deletion blocked or requires explicit confirmation; tests. |
| SYNC-16 | Pinned/"available offline" files or folders: always keep local copy, exempt from expiry/delete-after-sync, auto-download | Planned | P2 | M | Nextcloud/ownCloud offline favourites | Per-file/folder pin UI; pins survive sync; unpin respects normal rules; tests. |
| SYNC-17 | Optional direct filesystem access for folders SAF cannot handle (all-files / MediaStore; root/Shizuku optional) | Research | P3 | L | FolderSync/EasySync/ArrowLoop/Syncthing direct access | Decision on permission model/privacy; SAF remains default & supported; tests where feasible. |

### 3.2 Transfers, performance & large files

| ID | Feature / scope | Status | Pri | Effort | Basis | Acceptance criteria |
|---|---|---|---|---|---|---|
| XFER-01 | Configurable parallel transfers: upload/download worker pool, per-rule/global concurrency, bounded queue, fair scheduling; default safe value with battery/thermal awareness | Planned | P1 | XL | FolderSync parallel analysis/transfers; rclone `--transfers`; Round Sync forced 1 | N files transfer with configurable concurrency; deterministic tests; no regression on single file; per-rule mutual exclusion respected. |
| XFER-02 | Pause / resume / cancel active sync & individual transfers, including process restart recovery | Partial/Done-with-limits foundation (Phase 4 merged locally at `5b1729a`: `sync/TransferControl.kt` `TransferState` IDLE/RUNNING/PAUSED/CANCELLED + `TransferSource` + `TransferControl` + process-local `ActiveTransferControl` registry with source tracking; thread-safe atomic transitions — cancel terminal/idempotent wins, resume after cancel ignored, early pause/cancel preserved through `beginRun`, listeners/waiters outside lock, owner-checked cleanup; engine optional tracker/control preserving signatures; pause/cancel only at safe file boundaries (in-flight file finishes; no mid-PUT/GET abort), blockers around scanning/listing/hashing/planning/action loops/between conflict-copy upload→canonical download/inside expiry and local/remote trash sweep before destructive deletes; completed records persist `NonCancellable`; stopped runs defer expiry/sweep, preserve records/baselines and protect planned paths; stopped rule logs SUCCESS boundary messages, app-level between rules; `RunSummary.paused/cancelled`; `WorkerDecision` paused/cancelled SUCCESS; conflict double-fail fixed; deletion phase DELETING; callback safety; WebDavClient `putWithProgress`/`putReplaceWithProgress`/`openGetRangeWithProgress` default no-op overloads streaming no buffering with monotonic replay and encrypted ciphertext mapped onto plaintext total; Cancel active retry worker requests cooperative cancel only, no WorkManager cancel abort; paused/result notification IDs and stale IDs/flicker prevention; limits: pause state/control process-local with no process-death recovery, Resume starts a fresh immediate worker, rules sequential, no per-file pause or mid-transfer abort/no crash journal/worker pool (ARCH-03/XFER-07), in-app queue/dashboard UI and notification privacy UI toggle pending, no Compose/device tests) | P1 | L | FolderSync progress control; ArrowLoop transaction resume | User can pause/cancel; completed records persist; queued transfer resumes after restart where safe; tests cancellation. |
| XFER-03 | Per-file & overall progress UI/notification: bytes, %, speed, ETA, current file, retry/errors, completion summary; big-file throttled updates | Partial/Done-with-limits foundation (Phase 4 merged locally at `5b1729a`: `sync/TransferProgress.kt` `SyncPhase` IDLE/SCANNING/UPLOADING/DOWNLOADING/CONFLICT/DELETING/DONE/PAUSED/CANCELLED + `SyncProgressSnapshot` rule/queue index/name/path/files/bytes totals/current file/avg speed/ETA/errors/completion/updated + `TransferProgressTracker` with injected clock ≤1/s throttling and immediate terminal updates, paused time excluded from speed, unknown/zero totals no misleading ETA/no divide, monotonic clamping across replay/encrypted, actual completed/bytes in report (`markDone` preserves actuals not planned totals), overflow saturation, `forNotification(hideContent)` strips ruleId/name/path, `markStoppedBetweenRules` next-rule snapshot, listener exceptions swallowed; engine plan totals from plan actions and per-file start/bytes/complete/fail callbacks; WebDavClient streaming progress overloads default no-op, replay monotonic, encrypted ciphertext mapped onto plaintext total; foreground notification indeterminate→determinate progress with bytes/files/speed/ETA/current file/rule unless content hidden; limits: in-app transfer dashboard/queue screen UX-01 pending, no notification privacy UI toggle yet, per-rule result grouping remains app-level aggregate; rules sequential; no Compose/device tests) | P1 | M | FolderSync/Nextcloud/Autosync progress | Foreground notification + in-app dashboard update ≤1/s; no jank/battery; tests via fake clock. |
| XFER-04 | Bandwidth limits: global/per-rule upload & download limits, Wi-Fi vs mobile profiles, optional schedule | Planned | P2 | M | Syncthing-Fork rate limits; rclone bwlimit | Token-bucket limiter measurable in tests/fakes; applies to PUT/GET streams; no effect on control requests; docs. |
| XFER-05a | Server capability probe for RFC 9110 partial `PUT`/`Content-Range` upload resume + `If-Range`/`If-Match` | Research | P1 | M | FolderSync/Nextcloud chunking; generic WebDAV unclear | Probe via OPTIONS/documented trial; if unsupported falls back; no data corruption on servers ignoring range (restart verify); tests mock. |
| XFER-05b | App-managed resumable upload container (opt-in): chunk parts + manifest under hidden remote prefix, cross-run resume, reassembly on download, cleanup/orphan sweep, compatibility note (app-only files) | Research | P1 | XL | rclone chunker; Nextcloud chunked upload (provider-specific excluded) | 50 MB/large upload interrupted/resumed across runs, checksum verified, orphan cleanup, encrypted+plain support; visible-server docs/warnings; tests. |
| XFER-05c | Upload retry/backoff configuration and ambiguous-response verification (HEAD/stat/content compare); never duplicate-corrupt | Partial | P1 | M | FolderSync/rclone retries; our ambiguous-PUT caveat | Per-profile retries/timeouts; ambiguous PUT verified by size/stat/hash or fails safe; no silent overwrite; tests. |
| XFER-06 | Remove/raise hard caps via streaming & preflight: >8 GiB files when server/local support; configurable safety caps; free-space preflight; progress; unknown-size cap configurable | Planned | P2 | M | FolderSync no app cap; Nextcloud large files | Large file streaming memory-bounded; disk-space check errors clear before download/spool; caps documented & tested. |
| XFER-07 | Crash-safe transfer queue/journal: persist pending/completed actions, recover temp/sidecar/chunk state, orphan cleanup scheduled | Planned | P2 | L | ArrowLoop resume; our sidecar | Kill/restart mid-queue resumes safely; no duplicate uploads (create-only/preconditions); tests simulated crashes. |
| XFER-08 | Server-side COPY/MOVE/DirMove usage where advertised (conflict copies, versions, rename, trash) with fallback | Planned | P2 | M | rclone WebDAV COPY/MOVE/DirMove | Capability-gated; fallback to client copy; tests encoded/unicode paths. |
| XFER-09 | Transfer diagnostics: per-transfer timing/retry/bytes stats in sync logs (local only), optional debug bundle; server error mapping improvements | Planned | P2 | S | FolderSync history/debug export; our logs | Logs include optional structured transfer entries; export sanitized; tests redaction. |

### 3.3 WebDAV protocol, auth, TLS & server compatibility

| ID | Feature / scope | Status | Pri | Effort | Basis | Acceptance criteria |
|---|---|---|---|---|---|---|
| DAV-01 | Server capability discovery & health screen: DAV compliance classes, OPTIONS methods, PROPFIND depths, ETag strength/missing, Depth-0 stat, quota, checksums, sync-collection, lock, COPY/MOVE, partial PUT, server type/version; recommendations (e.g., enable weak compat) | Partial (Phase 1 merged locally: probe + persisted report + health UI + recommendations; limits: no deep csync/checksum/partial-PUT probe, no capability copy/share, sync-collection advertised-only) | P0 | M | FolderSync settings/FAQ; our weak-ETag diagnostics | "Test connection" produces structured report persisted per profile; drives capability-aware behavior/fallbacks; tests MockWebServer matrix. |
| DAV-02 | RFC 6578 WebDAV `REPORT sync-collection` + `DAV:sync-token`/ctag incremental listings, with periodic full PROPFIND reconciliation & fallback | Planned | P1 | L | Research: no reviewed WebDAV client implements it | Unchanged/unlisted files skipped via token; detected changes/deletions applied safely; token expiry/full resync; tests mock + live server if supported. |
| DAV-03 | TLS/auth expansion: custom CA import (user/PEM), client certificate (PKCS#12/Keystore-backed), certificate expiry/rotation UI, configurable hostname verification policy, TLS version hints | Done (with limits; Phase 1 merged locally: custom CA + system trust, PKCS#12 client cert encrypted in Keystore, cert metadata/remove UI, pin precedence, hostname verification always on; limits: TLS version hints not implemented, PKCS12 device-bound re-import after restore, no automated expiry warning/rotation) | P1 | L | FolderSync custom CA/client cert; Material Files user CA; EasySync user CA | Profiles with client cert/custom CA work against test TLS server; pinning still supported; clear errors/expiry; tests. |
| DAV-04 | Additional auth: NTLM/Negotiate (optional), Bearer token/custom headers, Digest SHA-512/`auth-int` support; auth preference order | Research | P2 | L | FolderSync NTLM/auth types; Material Files Bearer; rclone bearer | Each auth path tested against mock (and live where available); secrets Keystore-stored; no downgrade; docs. |
| DAV-05 | Proxy support: global/per-profile HTTP/HTTPS/SOCKS proxy, proxy auth, PAC not required; connect/test through proxy | Done (with limits; Phase 1 merged locally: per-profile HTTP/SOCKS proxy + HTTP Basic 407 proxy auth wired to all calls/test/probe; limits: no global proxy, SOCKS auth stored but unsupported by OkHttp, HTTP Basic proxy auth only) | P1 | M | Standard Android/OkHttp need; absent in reviewed apps | Proxy applies to all WebDAV calls/TLS; credentials encrypted; test proxy MockWebServer; UI validation. |
| DAV-06 | Transport controls: `Expect: 100-continue`, HTTP/1.1 vs HTTP/2 toggle, connect/read/write timeout overrides, retry/backoff counts, HTTPS-only enforcement option, keep-alive tuning | Done (with limits; Phase 1 merged locally: timeouts 1..600 default 15/120/120, `maxRequestAttempts` total attempts 1..10 default 2, legacy `retryCount` migration, HTTP/2 toggle, Expect with 417 retry-once sans Expect, HTTPS-only validated before client construction; limits: no keep-alive tuning, Expect ignored by server can wait up to read timeout, automatic retry sleep capped 2s) | P1 | S | FolderSync expect-continue/HTTP toggles; rclone retries | Settings persisted per profile; honored by client; tests header/timeout/retry behavior. |
| DAV-07 | WebDAV `LOCK`/`UNLOCK` optional mutation coordination with lock tokens in `If` header when server supports | Research | P2 | L | Research: none reviewed implement; RFC 4918 | Optional per rule; lock acquired/released around mutations; timeout/lock-lost handling; fallback no-lock; tests. |
| DAV-08 | Quota & server storage: PROPFIND quota-used/available, preflight large uploads, storage UI per profile/rule | Planned | P2 | S | Competitors none documented; best-in-class | Quota shown in UI when available; upload blocked/warned when insufficient; tests. |
| DAV-09 | Checksum property support: RFC 3230 `Digest`/`Want-Digest`, `getcontentmd5`, optional vendor checksum props; verify transfer integrity / enable SYNC-02 | Planned | P2 | M | rclone checksum option; Nextcloud checksum props (optional metadata) | Detects mismatch without full download where property present; gracefully ignores unsupported; tests. |
| DAV-10 | Full RFC 4918/9110 status handling: `If` header (tagged/no-tag lists, lock tokens), 207 Multi-Status parsing for MOVE/DELETE/COPY/PUT, 423/424/507/413 mapping, HTTP-date `Retry-After`, `If-Unmodified-Since` fallback, 429 global backoff | Partial (Phase 1 merged locally: HTTP-date Retry-After strict GMT/UTC/ISO-Z, 207 strict multistatus for MOVE/DELETE/PUT/putReplace/deleteRemoteConditional with capped failure detail, strict status parsing, 413/423/424/507/417/429 messages, upload ambiguity 207/507/all 4xx except 408 explicit; limits: `If` header/lock tokens, COPY 207, `If-Unmodified-Since`, global 429 backoff) | P1 | M | FolderSync/Nextcloud edge bugs; RFC specs; our weak-ETag review | 207 per-resource failures surface accurately without losing data; header syntax validated; retry-after date honored; tests MockWebServer. |
| DAV-11 | Optional PROPPATCH metadata support (e.g., last-modified/mtime where standard/allowed) for drift reduction | Research | P3 | M | rclone/Nextcloud mtime handling; generic servers vary | Only when server supports; never required for correctness; tests. |
| DAV-12 | URL/path/Unicode edge hardening: percent-encoding, long paths, trailing spaces/dots, root-prefix paths, case variants, multi-level remote roots; cross-server conformance tests | Done (Phase 1 merged locally: locale-independent percent encoding, path/Unicode/whitespace/traversal/no-double-encoding tests; limits: live cross-server/fuzz matrix remains QA-02/QA-04) | P1 | M | Our whitespace bugs/reviews; server diversity | Fuzz/edge suite passes; MKCOL/PUT/MOVE/GET round-trip exact names; no double encoding. |
| DAV-13 | Capability-aware automatic fallbacks and profile presets (e.g., auto-enable weak compat recommendation, no Depth-0 stat fallback, legacy server mode) driven by DAV-01, always visible/explainable | Partial (Phase 1 merged locally: capability-aware recommendations only; no automatic fallback/presets) | P1 | M | Our weak compat; FolderSync/compat settings | No silent weakening; default safety retained; UI offers/explains per-profile choices; tests. |

### 3.4 Deletions, trash, versioning & restore

| ID | Feature / scope | Status | Pri | Effort | Basis | Acceptance criteria |
|---|---|---|---|---|---|---|
| TRASH-01 | In-app trash browser & restore (local + remote `.wds-trash`): list entries per rule, metadata/size/time/original path if known, restore (overwrite/rename/skip), purge, filter/search | Planned | P0 | L | FolderSync lacks trash; ArrowLoop trash UI; Syncthing versions | Restores local/remote trashed files safely with conflict guard; works encrypted/folder-token rules; retention/countdown shown; tests. |
| TRASH-02 | File version history/versioning: configurable retention per rule (`last N versions`, age, staggered 1h/1d/1w/1m, trash-can style) for replaced/deleted files, local and/or remote, browse/restore/compare | Planned | P1 | XL | Syncthing 4 versioning modes; rclone backup-dir; ArrowLoop versions | Version entries on overwrite/delete; rotation bounded; restore verified; encrypted names handled; tests rotation/restore. |
| TRASH-03 | Undo last sync / snapshot rollback UI tied to SYNC-13 journal | Planned | P2 | M | ArrowLoop transaction resume; user safety | Undo shows exactly reversible ops, restores from trash/versions, aborts safely if remote changed; tests. |
| TRASH-04 | Trash/version storage governance: per-rule/global size/count quotas, retention policies, cleanup reporting, local encrypted trash names/contents option, remote trash folder privacy option | Planned | P2 | M | Privacy limitations; FolderSync no trash | Quotas enforced without deleting newest/needed; local trash optional encryption; docs; tests. |
| TRASH-05 | Conflict-copy management: list conflict copies, preview/compare with canonical, apply-to-canonical (trash canonical first), delete, auto-merge for text optional | Planned | P2 | M | ArrowLoop compare UI; Nextcloud/ownCloud conflict dialog | Conflict copy actions safe/undoable; encrypted names robust; tests. |
| TRASH-06 | Restore/import from external trash/version backups (encrypted app backup format) | Research | P3 | M | Config/backup portability expectation | Export/import format versioned, integrity-checked, Keystore/passphrase protected; tests. |

### 3.5 Scheduling, automation, watchers, notifications

| ID | Feature / scope | Status | Pri | Effort | Basis | Acceptance criteria |
|---|---|---|---|---|---|---|
| AUTO-01 | Instant/local change sync: optional watcher (foreground service while active/charging + lightweight polling/workmanager backstop) with debounce, per-rule; clearly documented SAF/Android limits; manual/periodic always works | Planned | P1 | L | FolderSync instant sync; Autosync FileObserver; Syncthing-Fork watcher; ArrowLoop real-time | Local changes sync within configured debounce when watcher active; battery/charging/network gates; backstop WorkManager; tests with fake clock + device test. |
| AUTO-02 | Flexible schedules: multiple windows per day, weekdays, time-of-day ranges, interval from 15 min, cron-like custom expression with validation/preview, skip-if-recent, per-rule priority | Done (with limits; Phase 3 merged locally: `ScheduleSpec`/`TimeWindow` on `FolderRule`/`AppSettings`; interval 15..10080 min; ISO weekdays 1..7 (empty=all); same-day half-open local HH:mm windows (list; no visual picker/drag-drop/overlap/diff preview); 5-field numeric cron lists/ranges/steps DOW 0/7 Sunday with Vixie star-flag DOM+DOW semantics (`*`/`*/step` star flag AND, both explicit OR); weekday/cron contradiction validation via exact 400-year Gregorian feasibility table; `nextRun` bounded 146097 days covering Feb-29+weekday/century gaps; cron+interval combined; `skipIfRecentMinutes` 1..10080; priority -10..10 effective clamp; due/never-run/catch-up once within current local day's qualifying cron occurrences/no duplicate same-minute; DST spring-forward gaps skipped/window start at transition, fall-back fires once at earlier offset; legacy `scheduleHours`/perFolderConditions precedence preserved when spec null; global legacy gating enforced (scheduleHours<=0 MANUAL_ONLY even offline, interval NOT_DUE from last non-DEFERRED non-future run); invalid specs flagged Needs review/validation blocks save and produce no DEFERRED logs/retry; manual runs reset cadence; no trigger field; WorkManager periodic min 15 best-effort/cron minute precision best-effort/no exact alarms; UI schedule editor with off-main cached cron validation/description (bounded LRU parse cache, Cron pending save guard), off-main next-3 preview (60s bucket, actual cron occurrences, calendar-only single next instant), legacy chips disabled while advanced spec active with note, Settings canonical dirty reset, worker tick draft preview, priority Text+steppers, schedule help snippets) | P1 | L | FolderSync cron/windows; ArrowLoop weekday/cron; Syncthing-Fork hourly | Schedule evaluator pure/JVM-tested across DST/timezones; WorkManager next-run computation; UI validation; no missed/duplicate runs on boot. |
| AUTO-03 | Expanded network/device conditions: Ethernet/USB, VPN, metered/unmetered, roaming, Wi-Fi SSID allow-list (done), charging/battery (done), power-save/thermal awareness, network-speed minimum optional | Done (with limits; Phase 3 merged locally: `NetworkSnapshot` ethernet/vpn/metered/usb/networkSpeedKbps/powerSave/thermalStatus; rule+settings fields `allowEthernet`, `allowUsb`, `allowVpn`, `pauseInPowerSave`, `pauseOnThermalStress`, `minNetworkSpeedKbps`; `WIFI_ONLY` requires `unmetered && !metered` plus allowed transport; `ANY_NETWORK` allows metered while honoring allow flags; conflicting snapshot conservative; VPN over allowed Wi-Fi SSID may fail closed if wifiName unavailable (on-device untested); thermal threshold MODERATE(2) API29+; USB transport API31+; speed nominal downstream link kbps unknown/0 never defer; transient deferral statuses NETWORK/VPN/POWER_SAVE/THERMAL/SPEED/BATTERY; routine states NOT_DUE/MANUAL_ONLY/SCHEDULE_WINDOW/SCHEDULE_WEEKDAY/SKIP_RECENT/INVALID_SCHEDULE are non-deferral success (no retry/DEFERRED log churn); `describeStatus` precedence documented (schedule eligibility/invalid/window/weekday/skip/not-due before network/VPN/transports/SSID/roaming/speed/battery/power-save/thermal; manual-only before network disconnect); UI condition fields/validation/summaries; limits: no per-network profiles, speed nominal, VPN+SSID on-device untested) | P1 | M | FolderSync network options; Syncthing-Fork run conditions | Evaluator tests all transport/status combos; worker diagnostics show why deferred; API 26+ safe. |
| AUTO-04 | External automation: exported broadcast/service intents with permission protection (sync rule/all, pause/cancel), Tasker/MacroDroid/Locale plugin-compatible bundles, deep links (`webdavsync://...`) for rule/settings | Planned | P1 | M | FolderSync Tasker/deep links; Autosync Tasker intents; Round Sync START_TASK | Documented contract, signature/permission restricted; triggers respect or explicitly bypass conditions per param; tests instrumentation/broadcast. |
| AUTO-05 | Shortcuts, widgets & Quick Settings tile: static/dynamic per-rule Sync now/status shortcuts, home widget (last sync/status/conflicts/quick sync), QS tile | Planned | P2 | M | FolderSync launcher shortcuts; gap in competitors | Widget/tile update state; sync actions wake engine safely; tests/glance? (no new deps without approval). |
| AUTO-06 | Outbound webhooks/notifications on sync events (success/conflict/error/deferred): configurable URL/method/headers/secret, signed payload option, retry | Planned | P3 | M | FolderSync webhook (paid) | Off by default; secrets encrypted; retry/backoff; no blocking sync; tests MockWebServer. |
| AUTO-07 | Rich notifications: progress/speed/ETA, pause/cancel/retry actions, conflict review action, error remediation hints, grouping per rule, content privacy/lock-screen redaction option | Partial/Done-with-limits backend/worker (Phase 4 merged locally at `5b1729a`: `worker/NotificationContent.kt`/`NotificationHelper.kt`/`SyncNotificationActionReceiver.kt` exported=false manifest receiver with explicit immutable PendingIntents and action allowlist no extras safe when process absent; channels `background_sync` low progress + `sync_status` default; foreground indeterminate→determinate bytes/files/speed/ETA/current file/rule unless hidden; actions Pause/Cancel running, Resume/Cancel paused, Pause/Resume/Cancel/Review/Retry routing; completion summary counts/errors/generic remediation; conflict Review opens MainActivity; Retry/Resume enqueues one-time unique `webdav-sync-retry` KEEP manual `KEY_MANUAL=true` + `KEY_RETRY=true` with CONNECTED/storage-not-low/no-charging constraints bypassing schedule/conditions so resumed/error/manual-only rules sync; Cancel active retry worker requests cooperative cancel only, Cancel active periodic/manual or no active cancels pending retry work; paused/result notification IDs/stale IDs and cancel flicker prevention; existing per-rule notify flags preserved; `AppSettings.hideNotificationContent=false` new field + StateCodec legacy/roundtrip/corrupt non-boolean fail-closed true preserving others/corrupt whole JSON fallback true with ok=false; limits: per-rule result notifications remain app-level aggregate documented limitation (`RunSummary` aggregate; per-rule group/id helpers implemented/tested unused), pause state process-local no process-death recovery, Resume starts fresh immediate worker, rules sequential, notification privacy UI toggle and UI dashboard/queue UX-01 pending, Android receiver/helper/WorkManager integration pure-tested only no Compose/device tests) | P1 | M | FolderSync/Autosync/Nextcloud notifications; our per-rule flags | Actions work via BroadcastReceiver/WorkManager; no leaked paths when privacy enabled; notification channel config; tests. |
| AUTO-08 | Background reliability & diagnostics: reschedule on boot/package update/time change, battery-optimisation onboarding, exact/inexact alarm/WorkManager deferral reason UI, "force run now" bypass, watchdog log | Partial (Phase 3 merged locally: `ScheduleRescheduleReceiver` on `RECEIVE_BOOT_COMPLETED` for `BOOT_COMPLETED`/`MY_PACKAGE_REPLACED`/`TIME_SET`/`TIMEZONE_CHANGED`, exported protected broadcasts, rethrows CancellationException, finally finish; reschedules periodic + enqueues one-time unique catch-up `webdav-sync-catch-up` ExistingWorkPolicy.KEEP with same constraints/30-min linear backoff; `schedule()` cancels stale catch-up; corrupt settings/rules/store-reset skips update/catch-up without cancelling existing work, valid manual-only cancels; rule toggle/delete reschedule off-main; rule save reschedules; battery-optimization status card (API guard, `ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS`, no new permission) + Doze guidance; schedule-only “Why didn't it run?” hides healthy eligible/not-due, shows blocked/invalid/deferred reasons with label (manual-only wording clear/refers Sync now; scheduled reasons labelled schedule-only/device conditions not evaluated); limits: no exact alarms/watchdog, onboarding limited to battery card, corrupt servers/logs still reschedule, startup self-heal corruptKeys caveat, manual runs reset cadence) | P2 | M | FolderSync boot/wake-lock/battery exemption; our deferred logs | Deterministic scheduling across reboot/timezone; user-visible reasons/actions; tests WorkerDecision. |
| AUTO-09 | Media/camera backup templates + optional MediaStore source (photos/videos) integrated with rules | Planned | P1 | M | Nextcloud/ownCloud auto-upload; FolderSync presets | Preset creates SAF/MediaStore-backed rule with sensible filters/schedule; dedupe by hash; works two-way/one-way; tests. |

### 3.6 Filters, rules & templates

| ID | Feature / scope | Status | Pri | Effort | Basis | Acceptance criteria |
|---|---|---|---|---|---|---|
| RULE-01 | Advanced filters: filename glob/regex include/exclude, path-depth/subpath patterns, size min/max, age/modified-date ranges, combined AND/OR categories, filter tester/preview | Done (with limits; Phase 2 merged locally: 8 `FolderRule` fields incl. include/exclude globs, regex, min/max size, modified after/before; `FileFilter`; glob `*`/`?` within segment, `**` crosses `/` DOTALL with star-run collapse and `**/` zero+ dirs, basename matching for slashless patterns, leading `/` stripped, whitespace significant, case-sensitive; Java regex whole-path `matches()` DOTALL; limits length 256 and 100 patterns/list; validation rejects blank/oversized/invalid regex/inverted bounds; deterministic per-match `MAX_MATCH_STEPS` character-access budget fail-closed for include/exclude (not a hard timeout; no absolute ReDoS guarantee); unknown size/mtime fails active bounds; file paths only, not directories; AND across categories, OR includes, excludes win; symmetric `Planner`/engine enforcement before all plan categories; hidden records fully inert (no hash migration/pre-hash/baseline refresh/expiry; no deletion of filtered files)); limits: filter tester models single-side local metadata, overlap checks stay conservative, date inputs are validated text fields not pickers | P1 | L | FolderSync size/age/regex/path filters; rclone/Syncthing filters; Autosync max-size | Pure filter engine with validation/ReDoS-safe regex limits; live preview counts/matches; applied consistently to local+remote+deletions; tests. |
| RULE-02 | Ignore-pattern file (`.wdsignore`/custom) per folder with documented syntax (gitignore-like/glob), comments, negations where safe; not uploaded or optional upload | Planned | P2 | M | Syncthing `.stignore`; rclone filters-file | Editing ignore file updates plan; ignore file itself never recursed accidentally; tests. |
| RULE-03 | Rule templates/presets: Photos backup (one-way upload, hidden/exclusions, battery/charging), Documents two-way, Offline mirror, Large media library; custom save/apply templates | Done (with limits; Phase 2 merged locally: built-in templates All files (two-way), Photos backup, Documents two-way, Offline mirror, Large media backup; legacy wizard preset labels/CSV preserved; wizard/edit picker with confirmation on edited drafts and edit overwrite warning; selection tracking clears on manual managed-field edits; templates never touch encryption/schedule/notifications/paths/server; custom saved templates NOT persisted) | P1 | M | FolderSync presets; Nextcloud/ownCloud auto-upload; our wizard | Wizard offers templates with clear summaries; validation/overlap checks identical; tests. |
| RULE-04 | Include/exclude subpaths per rule (prefix/path patterns) and per-rule remote root mapping improvements | Done (with limits; Phase 2 merged locally: glob/regex subpath include/exclude via shared `FileFilter`, symmetric enforcement on unencrypted both-present sides and local plaintext for encrypted rules; remote-only encrypted paths skip metadata bounds until downloaded/local; filtered paths never deleted; conflict copies only created/uploaded when passing current path+local metadata filters else unresolved conflict; `resolveConflicts` validates current filters and fresh local metadata; `RuleIdentity` includes all fields (glob lists normalized sorted/deduped order-insensitive, regex/whitespace verbatim), changes clear records; `EngineRules.recordBelongsToRule` checks path filters; limits: paths only not directories, conservative overlap, tester local single-side model) | P2 | M | FolderSync path filters; rclone filters | Subpath includes/excludes apply to bidirectional sync with correct remote mapping; tests encrypted/legacy folders. |
| RULE-05 | Large-rule performance: rule filter indices, skip unchanged scans, scan results cache | Planned | P2 | M | FolderSync/our large tree concerns | 50k-file scan with unchanged data below benchmark; correctness tests; no stale cache after edits. |
| RULE-06 | Rule health dashboard: last success/error/deferred, bytes/files, next schedule, conflicts, storage/quota, quick actions (sync/preview/pause/edit) | Partial/Done (with limits; Phase 2 merged locally: pure `SyncPresentation` health helpers/UI in folder cards/Home/inspector showing latest outcome/status, tracked files/plaintext bytes, conflict count and approximate next-run; shared latest-log timestamp + later-index tie-break helpers applied Home/Logs/Inspector; tracked bytes use local size incl. real 0, encrypted unknown local contributes 0 (not ciphertext), metadata-filtered inert records skipped when rules supplied, legacy/incomplete snapshots approximated; global rules show `Background schedule (approx.) · about every X h` using effective worker interval min(global, per-folder) matching `SyncScheduler`; per-folder derives from latest actual run vs `scheduleHours` incl. disabled/manual/no-log eligible/due/overdue; per-rule DEFERRED logs emitted by worker with app-level summary + `WorkerGate`/`WorkerDeferrals` pure helpers; `RuleConditions.latestRunByRule` ignores DEFERRED for scheduling so deferred rules retry with backoff not NOT_DUE while latest DEFERRED log shows Deferred in health; mixed runs log only actual rule runs; limits: next-run wording heuristic/approximate because WorkManager/Doze may delay; no storage/quota summary or quick actions) | P1 | M | FolderSync dashboard; our home screen | Accurate per-rule status in UI; updates after runs; tests presentation helpers. |

*(Existing extension include/exclude, recursion, hidden-file option, direction/mode, per-rule conditions, delete-after-days, opt-in propagation/keep-both/verifyContents/weak-compat are Done in v0.6.0; the rows above extend them.)*

### 3.7 Security, privacy & configuration

| ID | Feature / scope | Status | Pri | Effort | Basis | Acceptance criteria |
|---|---|---|---|---|---|---|
| SEC-01 | App lock: BiometricPrompt and/or PIN/pattern, lock on launch/resume after timeout, lock/sensitive-screen handling; optional per-profile audit | Done (with limits; Phase 3c merged locally at `d629a1c`: persisted `AppSettings` `appLockEnabled=false`, `appLockTimeoutSeconds=60` (allowed 0/15/30/60/120/300; persisted invalid/negative/overflow/non-numeric normalized to 60 on decode; programmatic invalid still fails closed), `appLockOnScreenOff=false` (corrupt flags fail closed enabled=true, screen-off false); pure `AppLockPolicy` + `ui/SecurityUi.kt` `AppLockController` (no Android imports) with monotonic `SystemClock.elapsedRealtime` wiring; root Compose gate covers every screen/dialog/snackbar and composes no content when locked; launch locked, resume timeout boundary, timeout 0 immediate, repeated background keeps first timestamp, screen-off receiver lock when configured, clock rollback fail closed, invalid enabled config fail closed even after auth, device becoming insecure fails closed and never auto-unlocks, enabling while unlocked locks immediately on save, disabling clears state/attempts; unlock via system device credential `KeyguardManager.createConfirmDeviceCredentialIntent(null,"Unlock WebDAV Sync")` (PIN/pattern/password/biometric per system); cancel/failure stays locked; missing activity/keyguard/insecure handled safely; insecure/invalid guidance + shortcut `ACTION_SECURITY_SETTINGS` fallback `ACTION_SETTINGS`; no auto-unlock/bypass; Settings “App lock” section (enable disabled/blocked if device not secure with guidance/security-settings shortcut, timeout Immediate/15s/30s/1m/2m/5m, lock on screen off, description device screen lock used, validation blocks save); `FLAG_SECURE` already baseline. Limits: device credential only (no in-app PIN), no androidx.biometric prompt library, no lockout/audit/per-profile audit, no notification/widget gating, no Compose/device instrumentation tests (Intent/Keyguard/SAF wiring compile/inspection only); invalid-config recovery via clearing app data/reinstall/system settings (persisted invalid timeout normalized so only programmatic/in-memory invalid remains)) | P1 | M | ownCloud passcode/biometric; RSAF biometric; Round Sync PR | Lock gate tested with BiometricPrompt wrapper/fakes; no bypass via intents/widgets; settings; tests. |
| SEC-02 | Encrypted configuration export/import/backup: profiles/rules/settings/records/trash-version metadata, versioned format, passphrase/Keystore protection, selective secret inclusion, merge/restore validation | Partial/Done-with-limits engine (Phase 4 merged locally at `5b1729a`: pure JVM `sync/ConfigArchive.kt` no UI/SAF integration; `ConfigState(profiles,rules,settings,syncedFiles)` + `AppState.toConfigState`; `ConfigSecrets` optional plaintext export secrets + separate `ImportedSecrets`; `ConfigArchive.export(state,passphrase,includeSecrets=false,secrets,createdAtEpochMs,appVersion)` / `importArchive(archive,passphrase,existing?,ImportOptions(REPLACE|MERGE, FAIL|SKIP_EXISTING|REPLACE_EXISTING))`; `ImportResult(state,secrets,metadata,mode,skippedRuleIds?,warnings...)`; `ConfigArchiveException` secret-free cause null; format `webdav-sync-config` formatVersion 1 payloadSchemaVersion 1; PBKDF2WithHmacSHA256 export 310,000 iterations, import bounds 210,000..310,000, random 16-byte salt; AES-256-GCM random 12-byte nonce 128-bit tag; length-prefixed AAD binds format/version/schema/KDF alg/salt/iters/cipher/nonce/timestamp/appVersion; strict JSON/base64/UTF-8, duplicate JSON keys rejected envelope and authenticated payload incl nested/escaped-equivalent keys (bounded linear scanner depth 256); caps archive 16 MiB/payload 8 MiB/passphrase max 1024/appVersion 64 ASCII printable/profiles 200/rules 1000/records 50k/list 1024/schedule windows 256/field caps IDs names URLs paths secrets P12; wrong passphrase/tamper same generic `DECRYPT_FAILED`, header errors specific secret-free; redacting toString on secrets/payload; payload buffers zeroed finally/early size checks/best-effort key cleanup; passphrase non-blank min 8 max 1024 raw and NFC-normalized lengths capped, NFC-normalized export/import; device-bound Keystore ciphertexts stripped by default (encryptedPassword/ClientP12/ClientCertPassword/ProxyPassword/Passphrase); imported payload rejects non-empty Keystore-bound fields; includeSecrets=true embeds plaintext secrets only inside encrypted payload; imported secrets returned separately for UI Keystore re-encryption (`profile:<id>:password`, `profile:<id>:client-p12`, `profile:<id>:client-cert-password`, `profile:<id>:proxy-password`, `rule:<id>:passphrase`); import validation parity with runtime `FileFilter.validate`, `ScheduleEvaluator.validate`, `RuleOverlap.conflictsWith` enabled rules archive/REPLACE/MERGE/cross-overlap (disabled and disjoint-extension same-root allowed), IDs/refs/duplicates/dangling; REPLACE exact archive state (empty archive default settings/empty); MERGE keeps existing settings with conflict policies FAIL default/SKIP_EXISTING/REPLACE_EXISTING; SKIP_EXISTING profile account mismatch (base URL/username via `RuleOverlap.sameProfileAccount`) skips imported rules/records/secrets with `skippedRuleIds` + id-free warnings, same-account attach; REPLACE_EXISTING rule with omitted imported records clears existing records for rule id (forces rescan), replaced profile changed account clears old rule records, skipped retain existing records/secrets, imported secrets only added/replaced; pure no partial mutation; included profiles/rules/settings/synced records incl tombstones/sync metadata; excluded physical SAF/remote trash folders, resume sidecars, logs, corruption markers/lastSeenLogId/storeReset; limits: engine only — no UI/SAF export/import, KDF progress, secret re-encryption wiring, schema migration (v1 only), trash/sidecar/log archive, per-field selective export beyond secrets, passphrase String memory limitation, validation of legacy/corrupt settings strict (`logRedactionLevel` enum strict vs StateCodec normalization), remote trash-remove metadata not included; P2 doc notes in REVIEW.md §20) | P1 | L | FolderSync config backup/restore; Round Sync encrypted config; RSAF | Export/import round-trip on device tests; tamper/wrong password fails safely; never leaks secrets in logs; schema versioned; tests. |
| SEC-03 | Local trash/version/sidecar privacy hardening: optional encrypted local trash names/contents, sidecar integrity digest/HMAC, configurable local metadata retention | Planned | P2 | M | Review privacy notes; Syncthing versions | Old local files optionally encrypted/hidden; sidecar tamper detected (SYNC-03); retention/config; tests. |
| SEC-04 | Privacy controls & sanitized diagnostics: log redaction levels (paths/names/URLs), optional notification content hiding, one-tap sanitized debug bundle export (no secrets), local-only sync metrics | Partial (log display/export redaction done and notification content-privacy backend in Phase 4; notification privacy UI toggle pending. Phase 3c merged locally at `d629a1c`: display+export redaction wired; persisted `logRedactionLevel` String default `NONE` (always removes secrets), unknown/corrupt persisted non-string/unknown normalized to `PATHS`, missing/blank `NONE`; UI levels None (secrets only)/Paths/Strict with accurate descriptions/limits note; state-derived `RedactionUiContext` includes rule/profile names, rule `localLabel`/`localTreeUri`/decoded/display components/`remotePath`, profile base-URL path, synced record relative paths/URIs, log conflict paths, usernames/hosts/SSIDs/encrypted blobs (no decryption); display redaction applied to Logs list/filter/attention/detail/conflict review, Home recent/folder rows, Folders inspector overview/activity, `SyncViewModel` completion snackbar; search filters redacted display text; conflict resolution uses raw paths internally; encrypted blobs treated as known secrets without decrypting; `PreparedRedactor`/`RedactionUiContext` cached matchers, snapshot built/warmed off-main (`Dispatchers.Default`), SYNCHRONIZED lazy, batched log redaction with loading states, off-main stale-context drops; generic PATHS/STRICT heuristic (bounded linear): absolute/relative/Windows/UNC paths, spaced/parenthesized path chains and URL/file-URI tails, angle/quote/apostrophe/inner-quote-delimited paths, `@`/`=` inside path/filename tokens, `content://`/`file://` URIs, standalone filenames with common extensions (not TLD-like com/net/org/local), unicode; limits: anchored path/URL tails up to 4 continuation tokens/2048 URL chars, generic path 512 chars, standalone filename max 2 continuations/3 words with case guards, input 256 KiB/output 64 KiB, unkeyed 12-hex placeholders/offline dictionary caveat, conservative over-redaction of path-like prose, PATHS does not guarantee rule/profile names visible (may hide segments/descriptors), arbitrary extensionless folder/display names only hidden when known from state, helper Prepared over-bound conflict chunks privacy-covering but cost scales (UI context includes all state log conflicts so one pass normally). Phase 4 merged locally at `5b1729a` adds notification content privacy backend: `AppSettings.hideNotificationContent=false` new field; StateCodec legacy/roundtrip; corrupt non-boolean fails closed true preserving other fields; corrupt whole settings JSON fallback `AppSettings(hideNotificationContent=true)` with ok=false while missing/legacy settings default false; `NotificationContentBuilder`/`TransferProgressTracker.forNotification(hideContent)` strips ruleId/name/path/error text while keeping counts/status when hidden; per-rule result notifications remain app-level aggregate. Limits: notification privacy UI toggle pending; notifications UI dashboard/queue UX-01 pending; no sync metrics/structured transfer events/log retention/archive; no Compose/instrumented tests) | P2 | M | FolderSync debug export; privacy comparison | Export never contains passwords/passphrases/ETags/names unless explicitly chosen; tests scanner; logs searchable. |
| SEC-05 | Certificate & secret management UI: view/rotate/forget pinned cert, expiry/SHA-256, custom CA store, client cert import/delete, Keystore key status, password re-entry flows | Partial/Done (with limits; Phase 1 merged locally: cert/secret management UI, metadata/removal confirmations, unreadable-secret guidance; limits: no automated expiry warning/rotation) | P1 | M | FolderSync cert options; MaterialFiles user CA; our TOFU | All cert operations safe/confirmed; profile uses updated cert; unreadable secret guidance; tests. |
| SEC-06 | Stronger KDF/cipher options: evaluate Argon2id/scrypt KDF and ChaCha20-Poly1305/NIST options in a versioned WDS5 format with benchmarks, backward compatibility WDS2/3/4; document security rationale | Research | P3 | L | FolderSync Argon2id/ChaCha20; rclone scrypt/SecretBox; OWASP | Design doc + benchmarks; optional per-rule/format version; legacy decrypt preserved; crypto tests/vectors; no silent downgrade. |
| SEC-07 | Optional encrypted rule-root name / parent path privacy beyond plaintext rule root (e.g., encrypted child root folder token) | Research | P3 | M | FolderSync encrypts path names; our root-visible limitation | Opt-in, backward compatible, clear migration warning; tests cross-device. |
| SEC-08 | Permission-protected automation surface (signature/custom permission) + audit log for intent-triggered runs | Planned | P1 | S | Our auto intents | Foreign apps cannot trigger without permission; audit entries; tests. |
| SEC-09 | Optional Cryptomator/vault-like compatibility or documented export? | Research | P3 | XL | ArrowLoop Cryptomator; user portability | Decision document; only pursue if format/spec stable and no security downgrade. |

### 3.8 UI/UX, accessibility & localization

| ID | Feature / scope | Status | Pri | Effort | Basis | Acceptance criteria |
|---|---|---|---|---|---|---|
| UX-01 | Transfer dashboard & active queue screen: progress/speed/ETA, pause/resume/cancel per transfer, retries, queued/in-progress/done, expandable errors | Partial (Phase 4 backend foundation merged locally at `5b1729a`: `SyncProgressSnapshot`/`TransferProgressTracker` throttled ≤1/s progress state with files/bytes/speed/ETA/current file/rule/errors/completion; `TransferControl`/`ActiveTransferControl` pause/cancel/resume controls at safe file boundaries; foreground progress + rich completion/result notifications with Pause/Cancel/Resume/Review/Retry actions; limits: no in-app transfer dashboard/queue screen UI, no per-file/per-transfer pause or mid-PUT/GET abort, no retries/queued/in-progress/done UI, rules sequential, process-local pause state, no Compose/device tests) | P1 | M | FolderSync/ArrowLoop/Syncthing progress; our sequential UX | Real-time updates ≤1s throttled; actions safe; works large font/tablet; tests VM/presentation. |
| UX-02 | Pre-sync preview/selective apply screen (SYNC-12) | Planned | P1 | M | FolderSync Analyze; ArrowLoop preview | Clear grouped diffs, reasons, warnings, selectable; accessible; tests. |
| UX-03 | Conflict compare & resolution workspace: side-by-side metadata, hash/size/mtime/ETag, text/image diff preview where feasible, keep local/remote/both, rename, bulk resolve, apply-to-canonical | Planned | P1 | L | FolderSync conflict review weak; ArrowLoop compare; Nextcloud/ownCloud dialogs | Preview safe/capped; bulk actions protected by confirmation when deleting; encrypted rules handled; tests. |
| UX-04 | Trash & version browser/restore UI (TRASH-01/02) | Planned | P1 | L | FolderSync none; ArrowLoop/Syncthing versions | Browse/search/filter, restore with conflict guard, retention/countdown; tests. |
| UX-05 | Logs & diagnostics upgrade: structured transfer events, filters by rule/outcome/date/text (done baseline extended), export/import sanitized debug bundle, retention/archive, "why didn't it run?" explanations | Partial (Phase 3c merged locally at `d629a1c`: schedule-only “Why didn't it run?” hides healthy eligible/not-due and shows blocked/invalid/deferred reasons with clear manual-only vs schedule-only labels; battery-optimization status card + Doze guidance; Settings “Privacy & diagnostics” debug bundle export via SAF `CreateDocument("application/json")` with `DiagnosticsBundle.fileName(now)`; pure `SecurityUi.buildDebugBundleInput` from saved state/logs + injected app version/device info/counts/safe settings summary keys (no secrets/certs/SSIDs/URLs/passphrases) + knownSecrets (profiles usernames/hosts/SSIDs/encrypted blobs) + rule/profile names + file paths (records relative paths/URIs/local folder metadata/conflicts); redaction level for export forced >=PATHS; `DiagnosticsBundle.build` on `Dispatchers.IO` (deterministic JSON, 128 KiB UTF-8 byte cap, 200 newest logs, bounded conflicts, truncation indicators); Activity-scoped `DebugBundleExportViewModel`/`DebugBundleExportState` outside lock gate survives rotation/lock-gate disposal/unlock (in-memory bounded 128 KiB payload, not process-death durable), pure transitions prepare overwrite/concurrent validation/write success/error/cancel/message clear, one-shot `consumeMessage` wired, SAF write on viewModelScope+IO app context, cleanup pending on success/cancel/error, no bundle content logged; export uses saved settings not unsaved drafts. Phase 4 at `5b1729a` adds notification content privacy backend + `hideNotificationContent` setting/default/corrupt fail-closed behavior and rich notification actions. Limits: no import/archive/retention UI (existing Store 200-log cap), no process-death pending export durability, notification privacy UI toggle still pending, no sync metrics/structured transfer events, no Compose/instrumented tests; debug bundle status message one-shot consumed, no stale replay) | P1 | M | FolderSync history/debug export; our logs | Export shareable, redacted; log retention bounded; tests. |
| UX-06 | Server capability/health screen (DAV-01) with actionable recommendations | Done (with limits; Phase 1 merged locally: report sections/recommendations + persisted-capability display, FlowRow large-font fixes; limit: copy/share absent) | P0 | M | FolderSync/our weak etag diagnostics | Readable report, per-check pass/fail/hint, copy/share; tests. |
| UX-07 | Schedule/filter/rule editor UX: visual schedule picker (days/time ranges/cron preview), filter builder with live match count, overlap/diff preview, templates | Partial (Phase 2+3 merged locally: Phase 2 collapsible Advanced filters in FolderForm new/edit/wizard — patterns one per line preserving whitespace/dropping blank lines, optional regex, min/max size with Bytes/KiB/MiB/GiB binary units, modified after/before validated `yyyy-MM-dd` text fields with epoch >=0 and lossless stored epochs when text unchanged, explicit-zone helpers; tester/preview with sample path/size/date showing INCLUDED/EXCLUDED + reason using shared `FileFilter` semantics, encrypted metadata note/warning; inline validation blocks wizard Continue/Save, auto-expand advanced section on error + error count header; summaries/chips/cards/inspector; dirty/discard/snapshot preservation; large-font FlowRow/scroll; templates picker/confirmation. Phase 3 schedule editor: off-main cached cron validation/description (bounded LRU parse cache, pending save guard), off-main next-3 preview (60s bucket, actual cron occurrences, calendar-only single next instant), legacy chips disabled while advanced spec active with note, Settings canonical dirty reset, worker tick draft preview, priority Text+steppers, condition fields/validation/summaries, schedule+conditions help hints; limits: no visual schedule picker/drag-drop, no visual cron/window picker, no overlap/diff preview) | P1 | L | FolderSync/Autosync UI; our current coarse schedule/filter | Validation/preview; no destructive save without summary; tests/presentation. |
| UX-08 | Widgets/shortcuts/Quick Settings/share target ("Save to WebDAV Sync" / open remote file from other apps via SAF export) | Planned | P2 | M | FolderSync shortcuts; Android integration best practice | Share/OPEN_DOCUMENT flows write safely into a chosen synced folder; tests/instrumentation. |
| UX-09 | Remote file browser/inspector: browse directories, metadata/checksum, single-file download/pin/preview (no destructive editing unless opt-in) | Planned | P3 | M | Round Sync file manager; Material Files browsing; not just folder picker | Read-only browse + download/pin; path encoding/encryption-aware; tests. |
| UX-10 | Storage & sync dashboard: per-profile quota, local/remote sizes, last run, history chart (local), storage savings; accessible | Partial | P2 | M | FolderSync dashboard; Nextcloud quota | Accurate stats; no telemetry; tests helpers. |
| UX-11 | Onboarding/help & error remediation: guided generic WebDAV setup, capability check, Nextcloud guidance copy, battery-optimisation/permission/weak-server guidance, conflict/tutorial help | Partial (Phase 2+3 merged locally; Phase 3c at `d629a1c` adds app-lock/device-credential guidance + system security-settings shortcut and redaction/debug-export limits notes: Phase 2 help snippets for filter syntax/examples, encrypted metadata note, weak-ETag/capability pointer, conflict-copy filter note, trash manual-restore note; Phase 3 battery-optimization status card + Doze/background reliability guidance, schedule/cron validation/next-3 preview hints, condition help/validation, schedule-only why-didn't-run explanations; Phase 3c App lock section description/validation/insecure-device guidance and Privacy & diagnostics levels/limits/export guidance; limits: full guided onboarding and remediation flows not complete, onboarding limited to battery card) | P1 | M | FolderSync/our wizard; EasySync incidents | User can resolve common failures from UI; docs links; tests strings maybe. |
| UX-12 | Accessibility & internationalization: TalkBack/roles/state/live regions audit, large-font/contrast/reduced-motion (baseline done), RTL, string resources/localization, localized dates/sizes, keyboard/D-pad focus for tablet | Planned | P2 | L | Material/Android accessibility; research UI gaps | Accessibility scanner clean; all user strings in resources; at least English + one RTL/locale test; instrumented UI checks. |
| UX-13 | Material 3 / adaptive polish: foldable/tablet pane layouts, dynamic color option, widgets/theme consistency, transitions respecting reduced motion, previews | Planned | P2 | M | FolderSync M3; our base adaptive | Responsive at compact/medium/expanded; tests screenshots/previews compile. |
| UX-14 | Plan/apply rule change confirmation summary (show what changes/reset records, identity effects) | Partial | P2 | S | Our identity warnings | Save shows explicit impact list for identity/data-affecting changes; tests. |

### 3.9 Architecture, persistence, performance & maintainability

| ID | Feature / scope | Status | Pri | Effort | Basis | Acceptance criteria |
|---|---|---|---|---|---|---|
| ARCH-01 | Split `App.kt` (~5.7k lines) into screens/forms/components packages; keep previews/tokens; no behavior change | Planned | P1 | L | Maintainability; research UI growth | Files ≤~500 lines; compile/lint/tests unchanged; no UI regressions. |
| ARCH-02 | Move sync records/logs/trash/version metadata from Preferences DataStore JSON to indexed storage (SQLite/Room decision with owner; avoid new deps unless approved), schema migration + import/export; keep backward-compatible upgrade | Planned | P1 | XL | Large-library performance; FolderSync/ArrowLoop state DB | 100k records open/edit/query fast; upgrade from v0.6.0 lossless; corruption recovery; tests/migration fixtures. |
| ARCH-03 | Engine job/queue abstraction: per-transfer state machine, worker pool, pause/cancel, crash journal, cancellation correctness, reentrancy tests | Partial (Phase 4 merged locally at `5b1729a`: `sync/TransferControl.kt` thread-safe atomic transfer state/source and process-local active registry, cooperative pause/cancel at safe file boundaries, owner-checked cleanup, callback/listener safety outside locks; engine stop checks around scan/list/hash/plan/action loops/between rules/conflict-copy transition/expiry+trash sweep before destructive deletes; NonCancellable record persistence and stopped-run deferral path protection; `RunSummary.paused/cancelled`; conflict double-fail fixed; `SyncEngine` optional tracker/control preserving existing signatures; limits: no general worker pool/parallel transfers, no persisted per-transfer/crash journal or process-death pause recovery, no reentrancy stress/crash simulation suite, sequential rules/files) | P1 | L | XFER-01/02/07; Syncthing/ArrowLoop architecture | Concurrency stress tests; no lost records; deterministic cancellation; no DataStore write races. |
| ARCH-04 | Incremental hashing/index cache (SYNC-01) integrated with storage | Planned | P1 | M | Performance/verifyContents cost | Hash cache consistent after edits/renames; bounded storage; tests. |
| ARCH-05 | Protocol client modularization: split WebDavClient into transport/auth/TLS/retry/capability/property modules with a conformance contract/tests | Planned | P1 | M | Maturity/readability; new DAV features | Same behavior via tests; per-module unit tests; fakes updated. |
| ARCH-06 | State/schema versioning & migrations framework (AppState, records, trash, sidecars, config export); corruption backup already exists | Planned | P1 | M | New fields/DB/export growth | Versioned migrations tested from v0.5/v0.6 fixtures; downgrade-safe read; migration failures preserve data. |
| ARCH-07 | Performance harness & benchmark fixtures: 10k/100k trees, large files, encrypted, conflict-heavy; regression thresholds in CI/local | Planned | P2 | M | Best-in-class performance goal | Reproducible benchmark script/report; thresholds enforced for planner/hash/DB/UI helpers. |
| ARCH-08 | Local observability: sync metrics/history summaries (bytes, durations, retries, conflicts, deferred reasons) stored locally, exportable; no telemetry | Planned | P2 | S | FolderSync history; privacy | Metrics local-only; dashboard uses them; export sanitized; tests. |
| ARCH-09 | Build/dependency maintenance: merge/dependabot PR #3 (Gradle wrapper + deps) after verification-metadata regeneration + full CI; routine SDK/AGP/Kotlin upgrade cadence | Planned | P2 | M | Research/maintenance; current PR #3 | Fresh-cache strict verification green; full live+device tests pass. |
| ARCH-10 | Documentation-as-code & feature flags: keep HANDOFF/REQUIREMENTS/this plan/README consistent per release; feature flags/defaults documented | Partial | P2 | S | Maintained plan requirement | Every feature release updates docs/counts; grep checks; no stale active claims. |

### 3.10 Testing, QA & release engineering

| ID | Feature / scope | Status | Pri | Effort | Basis | Acceptance criteria |
|---|---|---|---|---|---|---|
| QA-01 | Real-device/emulator instrumented test execution in CI (device farm or self-hosted emulator with KVM if available): Keystore, SAF/DocumentFile, WorkManager/FGS, Compose UI flows, notifications, TLS pinning, file watcher, app lock, config export | Planned | P1 | L | Current androidTest compile-only; research maturity gap | Green nightly/scheduled CI on at least one API 26 + one API 36 device image; results archived; failures block release. |
| QA-02 | Multi-server live WebDAV conformance matrix (scheduled CI + local harness): Apache mod_dav, nginx DAV, SabreDAV/Nextcloud generic WebDAV, ownCloud generic, rclone, IIS if available; Basic/Digest/custom CA/client cert; weak/no ETag; Unicode/whitespace/long names; 207/423/507; quota; checksums; csync; LOCK; partial PUT/chunker; partial failures | Planned | P1 | L | Research: weak server diversity; our rclone-only live suite | Each server scenario automated/skipped if unavailable with report; protocol regressions caught before release; docs matrix. |
| QA-03 | Protocol conformance tests for new DAV features (csync, LOCK, COPY/MOVE, 207 multi-status, If header/quoted ETags, quota, checksum, partial PUT, chunk container) with MockWebServer + live | Planned | P1 | M | Feature acceptance | Tests cover success/malformed/hostile/limits for each; no leaks/hangs; request counts exact. |
| QA-04 | Property-based/fuzz tests: planner diff invariants, filter engine, XML parser, URL encoding, sidecar/chunk manifests, config import, conflict policy matrix, version rotation | Planned | P2 | M | Robustness targets; prior parser hardening | Deterministic seeds; no crashes/OOM on hostile inputs; invariants checked. |
| QA-05 | Security test suite: crypto vectors/KDF options, tamper tests, TLS client cert/CA, app lock, intent permission, config backup encryption, log redaction, dependency verification | Planned | P1 | M | Security best-in-class | Automated tests in CI; no plaintext secret leakage; negative tests. |
| QA-06 | Device/OS compatibility matrix: API 26–37, OEM SAF providers (AOSP DocumentsUI, Samsung, Google, Syncthing-SAF?), storage permission variants, battery savers, foldable/tablet | Planned | P2 | M | Android real-world reliability | Documented tested matrix; known issues captured; regression tests where automatable. |
| QA-07 | Release checklist automation: tag/version, changelog, docs freshness, tests/lint/live, signed APK CN/SHA256, artifact verification; keep manual owner gate | Partial | P1 | S | Existing release flow; docs drift observed | Script/CI check for docs stale status? at least checklist enforced each release; verification artifacts. |

## 4. Research → coverage traceability matrix

Every capability identified in the 2026-12-29 comparison maps to Done, a plan ID, or an explicit exclusion.

| Competitor capability (source) | v0.6.0 status | Covered by |
|---|---|---|
| Two-way selective sync over generic WebDAV (FolderSync, Autosync, EasySync, ArrowLoop) | **Done** (SAF arbitrary folders) | Baseline |
| One-way upload/download (all) | **Done** | Baseline |
| Mirror/cleanup/delete-extra modes (Autosync 7 methods, FolderSync) | Missing | SYNC-14 |
| Instant/local file watcher (FolderSync, Autosync, Syncthing-Fork, ArrowLoop) | Missing | AUTO-01 |
| Cron/time windows/weekdays/multiple schedules (FolderSync, ArrowLoop) | **Done (limits)** (Phase 3: `ScheduleSpec`/`TimeWindow` interval 15..10080, ISO weekdays, same-day half-open windows, 5-field numeric cron Vixie DOM/DOW, 400-year validation, bounded `nextRun`, skip-if-recent, priority -10..10, combined cron+interval, DST handling, editor/cron preview/next-3 preview; limits: no visual picker/drag-drop/overlap-diff preview, same-day windows only, preview approximate/Doze, no exact alarms) | AUTO-02, UX-07 |
| Network conditions Ethernet/VPN/metered/roaming/SSID/charging/battery (FolderSync, Syncthing-Fork, Autosync) | **Done (limits)** (Phase 3: `NetworkSnapshot` Ethernet/USB/VPN/metered/speed/power-save/thermal; allowEthernet/allowUsb/allowVpn/pauseInPowerSave/pauseOnThermalStress/minNetworkSpeedKbps; conservative conflicts; transient deferral statuses; precedence documented; limits: no per-network profiles, speed nominal, VPN+SSID on-device untested) | AUTO-03 |
| Tasker/MacroDroid/intents/deep links (FolderSync, Autosync, Round Sync) | Missing | AUTO-04, SEC-08 |
| Webhooks on events (FolderSync paid) | Missing | AUTO-06 |
| Shortcuts/widgets/Quick Settings (FolderSync shortcuts; research no widget found) | Missing | AUTO-05 |
| Rich filters: size/age/date/path/regex/glob (FolderSync, rclone, Syncthing, Autosync max-size) | **Done (limits)** (Phase 2: 8 `FolderRule` fields + `FileFilter`, glob/regex/size/date symmetric planner enforcement, deterministic step-budget fail-closed matching, tester/preview; paths only, conservative overlap, single-side local tester model) | RULE-01, RULE-04 |
| Ignore-pattern file (Syncthing `.stignore`, rclone filters) | Missing | RULE-02 |
| Rule templates/camera backup/auto-upload presets (Nextcloud/ownCloud, FolderSync) | **Done (limits)** (Phase 2: 5 built-in templates + wizard/edit picker/confirmations; no custom saved templates; MediaStore auto-upload remains AUTO-09) | RULE-03, AUTO-09 |
| Rule health dashboard (FolderSync dashboard; home screen) | **Partial/Done (limits)** (Phase 2: latest outcome/status, tracked files/plaintext bytes, approximate next-run, per-rule deferred logs; heuristic/approx next-run, no storage/quota/quick actions) | RULE-06 |
| Offline/always-available pins (Nextcloud/ownCloud) | Missing | SYNC-16 |
| Direct filesystem/all-files/root access (FolderSync, EasySync, ArrowLoop, Syncthing) | Missing (SAF only) | SYNC-17 (Research, P3) |
| Parallel analysis/transfers (FolderSync, rclone; Round Sync forces 1) | Missing (sequential) | XFER-01 |
| Pre-sync analyze/dry-run preview (FolderSync, ArrowLoop) | Missing | SYNC-12, UX-02 |
| Bandwidth limits (Syncthing-Fork, rclone) | Missing | XFER-04 |
| Download resume (our cross-run; Autosync Pro resumable) | **Done** (strong ETag + known size) | Baseline, SYNC-03 |
| Upload chunking/resume (Nextcloud/ownCloud native provider-specific; rclone chunker; generic WebDAV unclear) | Missing | XFER-05a/b/c (generic partial PUT/app container; provider-specific excluded) |
| Server-side COPY/MOVE/DirMove (rclone WebDAV) | Partial (MOVE for trash; no COPY/DirMove) | XFER-08 |
| Conflict default skip/newest/left/right/overwrite/rename (FolderSync) | Partial (manual/keep-both/auto remote edit; no newer/prefer/skip policy) | SYNC-09, SYNC-10 |
| Keep-both conflict copies & compare UI (Autosync, Nextcloud/ownCloud, ArrowLoop) | **Partial** (keep-both done; compare UI missing) | Baseline, UX-03, TRASH-05 |
| Conflict review dialog keep local/remote/both (Nextcloud/ownCloud, ours) | **Done** (our dialog; "both" = keep-both) | Baseline; UX-03 enhancement |
| Trash/recycle bin (ArrowLoop; Syncthing trash-can versioning) | **Partial** (trash engine done; no browser/restore UI) | Baseline, TRASH-01, TRASH-03 |
| File version history/staggered/simple versioning (Syncthing, ArrowLoop, rclone backup-dir) | Missing | TRASH-02, TRASH-04, TRASH-06 |
| Mass-delete brakes/anomaly guard/preview (ArrowLoop, rclone max-delete, EasySync incident) | Partial (delete guard/opt-in; no %-brakes) | SYNC-11 |
| Transaction resume/undo (ArrowLoop) | Missing | SYNC-13, TRASH-03, XFER-07 |
| Track renames (rclone `--track-renames`; Syncthing block hashes) | Missing (rename=delete+create) | SYNC-04 |
| Case/Unicode conflict handling (Syncthing) | Missing | SYNC-05 |
| Empty dir sync option (rclone) | Missing | SYNC-06 |
| Client-side file encryption (FolderSync one-way ChaCha20/Argon2id; rclone crypt; ArrowLoop overlay; ours two-way WDS3/WDS4) | **Done** (ours two-way + padding + folder names + Keystore) | Baseline; SEC-06 KDF/cipher research; SEC-07 root privacy |
| Encrypted names + folder/path names (FolderSync, rclone, ours) | **Done** (below plaintext rule root) | Baseline; SEC-07 optional root |
| Size padding / hide exact size (FolderSync no, rclone no; ours WDS4) | **Done** (opt-in) | Baseline |
| E2EE / vault compatibility (Nextcloud E2EE server-specific; ArrowLoop Cryptomator) | Not applicable cloud-specific; vault interop optional | Out of scope (E2EE server API); SEC-09 research |
| Biometric/passcode app lock (ownCloud, RSAF) | **Done (limits)** (Phase 3c at `d629a1c`: persisted settings + root Compose gate + device-credential system prompt via `createConfirmDeviceCredentialIntent`, monotonic timeout/screen-off/fail-closed states, Settings UI/guidance, no bypass; limits: device credential only, no in-app PIN/biometric library, no lockout/audit, no notification/widget gating, no Compose/device tests) | SEC-01 |
| Encrypted config backup/export/import (FolderSync, Round Sync, RSAF) | **Partial/Done-with-limits engine** (Phase 4 at `5b1729a`: pure JVM `ConfigArchive` encrypted format v1, PBKDF2 310k export/210k..310k import bounds, AES-256-GCM + AAD, strict parser/duplicate-key rejection/caps, passphrase policy NFC, device-bound secret stripping + optional includeSecrets/ImportedSecrets, runtime-parity validation, REPLACE/MERGE/FAIL/SKIP_EXISTING/REPLACE_EXISTING semantics, pure no partial mutation; limits: no UI/SAF integration, KDF progress, Keystore re-encryption wiring, schema migration, trash/sidecar/log archive, per-field selective export beyond secrets) | SEC-02 |
| Client certificate & custom CA & NTLM (FolderSync; Material Files/EasySync user CA) | **Partial** (Phase 1: custom CA + system trust, PKCS#12 client cert in Keystore, cert metadata/remove UI; NTLM missing) | DAV-03, DAV-04, SEC-05 |
| Bearer token/custom headers (Material Files, rclone) | Missing | DAV-04 |
| Proxy support | **Done (limits)** (per-profile HTTP/SOCKS proxy + HTTP Basic 407 auth; no global proxy/PAC; SOCKS auth unsupported by OkHttp) | DAV-05 |
| Expect: 100-continue / HTTP toggles / timeout retries config (FolderSync, rclone) | **Done (limits)** (per-profile timeouts, total attempts 1..10, HTTP/2, Expect+417 retry, HTTPS-only; no keep-alive tuning; ignored Expect waits up to read timeout) | DAV-06, XFER-05c |
| Quota display/preflight | Missing | DAV-08 |
| Server checksum properties / checksum verify (rclone, Nextcloud optional props) | Partial (local hash + expected sizes) | DAV-09, SYNC-02 |
| RFC 6578 sync-collection delta (none reviewed) | Missing | DAV-02 (first-mover) |
| WebDAV LOCK coordination (none reviewed) | Missing | DAV-07 |
| 207 multi-status/423/424/HTTP-date retry-after/If header (edge correctness) | **Partial** (Phase 1: strict 207 multistatus MOVE/DELETE/PUT, HTTP-date Retry-After, 413/423/424/507/417/429 mapping, strict status parsing; missing If/lock tokens, COPY 207, If-Unmodified-Since, global 429 backoff) | DAV-10 |
| Server capability diagnostics | **Partial** (Phase 1: OPTIONS/PROPFIND capability probe + persisted per-profile report + health UI + recommendations; limits: no deep csync/checksum/partial-PUT probe, copy/share, sync-collection advertised-only) | DAV-01, UX-06 |
| URL/path/Unicode edge hardening | **Done (Phase 1)** (locale-independent percent encoding, Unicode/whitespace/traversal/no-double-encoding tests; live cross-server/fuzz matrix still QA-02/QA-04) | DAV-12 |
| Progress/speed/ETA/pause/cancel UI & notification (FolderSync, Nextcloud, Syncthing, ArrowLoop) | **Partial/Done-with-limits foundation** (Phase 4 at `5b1729a`: `TransferProgressTracker` snapshot + engine hooks + WebDavClient streaming progress overloads; `TransferControl`/`ActiveTransferControl` pause/cancel/resume at safe file boundaries; rich foreground/completion notifications with progress bytes/files/speed/ETA/current file/rule, Pause/Cancel/Resume/Review/Retry actions, `hideNotificationContent` backend; limits: no in-app transfer dashboard/queue UX-01, per-file/mid-transfer abort, process-death pause recovery, per-rule result grouping, notification privacy UI toggle, Compose/device tests) | XFER-02/03, UX-01, AUTO-07 |
| Logs/history/debug bundle/export (FolderSync, Round Sync, ArrowLoop) | **Partial/Done-with-limits** (baseline search/filter + Phase 2 rule health + Phase 3 schedule-only why-didn't-run/battery guidance; Phase 3c at `d629a1c`: wired persisted redaction levels NONE/PATHS/STRICT with state-derived context + generic path heuristic, redacted display across Logs/Home/Folders/inspector/completion snackbar and search matches redacted display text, sanitized deterministic debug bundle export via SAF with forced >=PATHS redaction, 128 KiB byte cap, Activity-scoped in-memory export state, one-shot status; Phase 4 at `5b1729a`: notification content privacy backend + `hideNotificationContent` fail-closed setting; limits: no notification privacy UI toggle, no import/archive/retention UI, no sync metrics/structured transfer events, no process-death pending export durability, no Compose/instrumented tests) | UX-05, SEC-04, XFER-09 |
| Large file handling: no low caps, disk preflight, chunking (FolderSync/Nextcloud) | Partial (8 GiB/512 MiB caps, plain PUT) | XFER-05, XFER-06 |
| Battery/charging/network scheduling & foreground reliability (all) | **Done/Partial** (WorkManager/FGS; Phase 3 reschedule on boot/package/time/timezone + unique catch-up + battery-optimization card/Doze guidance + why-didn't-run; no exact alarms/watchdog, onboarding limited to battery card) | Baseline, AUTO-08 |
| Background deferral diagnostics | **Done** (deferred logs; Phase 2 per-rule DEFERRED logs + `WorkerGate`/`WorkerDeferrals`; Phase 3 expanded status reasons/precedence and schedule-only why-didn't-run, transient-only DEFERRED with routine states non-deferral success) | Baseline; UX-05/AUTO-03/AUTO-08 polish |
| Self-hosted privacy/no ads/no telemetry (ours vs FolderSync free ads/Firebase) | **Done** | Baseline/invariants |
| Android accessibility/tablet/M3 (ours: adaptive shell, reduced motion, etc.) | **Done/Partial** (localization, UI audit missing) | UX-12, UX-13 |
| Automated tests/live suite/signed release (ours: 1054 tests on current worktree/Phase 4; 947 Phase 3c historical; 892 Phase 3 historical; 709 Phase 2 historical; 631 Phase 1 historical; 557 released v0.6.0; folder sync closed/proprietary) | **Partial** (current Phase 4 worktree `/tmp/opencode/wt/v07-transfer-fix2`: 1054 total = 1049 non-live passed + 5 live skipped, 0 failures/errors, 52 suites; main live-rclone verification on `5b1729a` passed (`/tmp/opencode/v07-phase4-live2.log`, `EXIT:0`): 1054 total = 1053 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 52 suites; config archive delta verification complete no P0/P1; final P1 cancel-running-retry fixed `5b1729a` and its focused delta verified no P0/P1/P2; live matrix/device tests missing) | Baseline, QA-01/02, QA-07 |
| Media streaming/DLNA serving (Round Sync/RCX) | Excluded (not sync) | Out of scope |
| File manager/remote browsing (Round Sync, Material Files) | Partial (picker only) | UX-09 optional P3 |
| Cloud-to-cloud / other protocols (FolderSync, Round Sync, rclone) | Excluded by owner | Out of scope |
| Play/F-Droid distribution/marketing | Excluded by owner | Out of scope |
| Ads/analytics/crash SDKs (FolderSync free) | Rejected by design | Invariant |

## 5. Explicitly out of scope / rejected

| Item | Reason |
|---|---|
| Play Store/F-Droid distribution, ASO, marketing, store screenshots, staged rollouts, in-app review prompts | Owner decision (2026-12-29); signed GitHub releases + CI stay |
| Other protocols/backends/cloud providers: FTP, SFTP, SMB, S3, Google Drive/Dropbox/OneDrive, rclone config/CLI wrapping, Syncthing P2P, WebDAV server, desktop/iOS apps | Owner decision (2026-12-29); generic WebDAV only |
| Nextcloud/ownCloud server-specific APIs, OAuth login flows, provider chunked-upload endpoints, Spaces/sharing features | Prior owner decision; generic WebDAV only (guidance copy allowed) |
| Cloud-to-cloud copy/proxy | Requires other backends; excluded |
| Ads, telemetry, analytics, cloud crash reporting | Privacy invariant |
| Media streaming/serving/DLNA/FTP server (Round Sync/RCX) | Not WebDAV sync |
| Syncthing P2P block-level delta, untrusted-device encryption | Non-WebDAV protocol; app chunk container covers resumable large transfers generically |
| Full dual-pane multi-protocol file manager | Out of product scope; limited remote browser UX-09 optional |
| Non-Android platforms | Product is Android |
| Server-side features requiring non-standard/vendor protocols (beyond optional standard/extension properties) | Generic WebDAV constraint; optional properties only if graceful fallback |

## 6. Milestones (suggested; owner decides release numbers)

| Milestone | Theme | Primary items |
|---|---|---|
| **v0.7.0** | Everyday power & server compatibility | DAV-01, DAV-03, DAV-05, DAV-06, DAV-10, DAV-12; AUTO-02, AUTO-03, AUTO-04, AUTO-07, AUTO-08, AUTO-09; RULE-01, RULE-03, RULE-06; SEC-01, SEC-02, SEC-04, SEC-05, SEC-08; UX-05, UX-06, UX-07, UX-11; XFER-02/03 foundations (ARCH-03 as needed); QA-07; SYNC-11, SYNC-15 |
| **v0.8.0** | Protocol depth & performance | DAV-02, DAV-07 (research), DAV-08, DAV-09, DAV-13; XFER-01, XFER-04, XFER-07, XFER-08, XFER-05a; ARCH-01, ARCH-02, ARCH-03, ARCH-05, ARCH-06; SYNC-01, SYNC-02, SYNC-03; QA-01, QA-02, QA-03; UX-01, UX-12 (incremental) |
| **v0.9.0** | Safety, versioning & automation | SYNC-04, SYNC-05, SYNC-06, SYNC-07, SYNC-08, SYNC-09, SYNC-10, SYNC-12, SYNC-13, SYNC-14; TRASH-01, TRASH-02, TRASH-03, TRASH-04, TRASH-05; UX-02, UX-03, UX-04, UX-09, UX-10; XFER-05b (spike→build), XFER-06; AUTO-01, AUTO-05; RULE-02, RULE-04, RULE-05; SEC-03, SEC-06 research, SEC-07 research; QA-04, QA-05; ARCH-04, ARCH-07, ARCH-08 |
| **v1.0.0** | Best-in-class hardening | Remaining P0/P1: AUTO-01/02 polish, DAV-04/07/11 decisions, XFER-05c, TRASH-06, SYNC-16/17 decision, SEC-09 decision, UX-08/13/14, QA-06, ARCH-09/10, performance targets, docs/HANDOFF/requirements complete; full device + multi-server live matrix green |

**Dependencies / sequencing notes**
- DAV-01 capability probe is a prerequisite for DAV-02/07/08/09, XFER-05a/b, XFER-08 and parts of DAV-13.
- ARCH-03 (job/queue model) precedes XFER-01/02/07 reliably; ARCH-02 (indexed storage) precedes large-scale versioning/trash UI TRASH-01/02 and RULE-05.
- QA-01/QA-02 should start before large protocol/transfer work; tests for each feature in its own PR.
- SYNC-01/02/03 harden the existing hash/resume/BASELINE layer that new features (rename, versioning, dry-run, newer-wins) rely on.
- SEC-02 config export depends on ARCH-06 schema versioning; TRASH-02 depends on trash/version storage design + ARCH-02.
- Avoid risky big-bang changes: ship in feature-flagged slices with backward-compatible state migrations and legacy crypto compatibility (WDS2/WDS3/WDS4).

**v0.7 progress (2026-12-30; Phase 4 backends merged locally at `5b1729a` on top of Phase 3c docs `f74e841`; `origin/main` still `f74e841`; docs dirty pending commit/push/CI; main live-rclone verification on `5b1729a` passed (`/tmp/opencode/v07-phase4-live2.log`, `EXIT:0`): 1054 total = 1053 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 52 suites; config archive delta complete no P0/P1; final P1 cancel-running-retry fixed `5b1729a` and its focused delta verified no P0/P1/P2):**
- **Current Phase 4 commits (linear on Phase 3c docs `f74e841`; `origin/main` still `f74e841`; branch `feature/v1-webdav-sync`, 7 ahead; docs dirty pending commit/push/CI):** merge `07cb62f` (SEC-02 `df1d3b9` encrypted config archive engine + `7293670` review fix `feat/v07-config-archive-fix`), merge `73cca8f` (transfer `6200201` rich notifications/progress/control backend + `af1a6c8` review fix `feat/v07-transfer-fix`), fast-forward `5b1729a` (transfer fix2: cancel running retry worker cooperatively).
- **Completed/updated in Phase 4:** SEC-02 Partial/Done-with-limits engine (`sync/ConfigArchive.kt`: `ConfigState(profiles,rules,settings,syncedFiles)` + `AppState.toConfigState`; `ConfigSecrets`/`ImportedSecrets`; `ConfigArchive.export`/`importArchive`/`ImportOptions(REPLACE|MERGE, FAIL|SKIP_EXISTING|REPLACE_EXISTING)`/`ImportResult`/`ConfigArchiveException` secret-free; format `webdav-sync-config` v1 payload schema 1; PBKDF2WithHmacSHA256 310,000 export iterations, import bounds 210,000..310,000, random 16-byte salt; AES-256-GCM random 12-byte nonce 128-bit tag; length-prefixed AAD binding format/version/schema/KDF/salt/iters/cipher/nonce/timestamp/appVersion; strict JSON/base64/UTF-8 and duplicate JSON key rejection in envelope + authenticated payload incl nested/escaped-equivalent keys (bounded linear scanner depth 256); caps archive 16 MiB/payload 8 MiB/passphrase max 1024/appVersion 64 ASCII printable/profiles 200/rules 1000/records 50k/list 1024/schedule windows 256/field caps IDs names URLs paths secrets P12; wrong passphrase/tamper same generic `DECRYPT_FAILED`, header errors specific secret-free; redacting toString on secrets/payload; payload buffers zeroed finally/early size checks/best-effort key cleanup, String zeroization limitation documented; passphrase non-blank min 8 max 1024 raw and NFC-normalized lengths capped, NFC-normalized export/import; device-bound Keystore ciphertexts stripped by default (`encryptedPassword`, `encryptedClientP12`, `encryptedClientCertPassword`, `encryptedProxyPassword`, `encryptedPassphrase`) and imported non-empty Keystore-bound fields rejected; `includeSecrets=true` embeds plaintext secrets only inside encrypted payload; imported secrets separate for UI Keystore re-encryption contexts `profile:<id>:password`, `profile:<id>:client-p12`, `profile:<id>:client-cert-password`, `profile:<id>:proxy-password`, `rule:<id>:passphrase`; import validation parity with runtime `FileFilter.validate` (regex ≤256+compile, glob limits/blanks, size/date bounds), `ScheduleEvaluator.validate` (window start<end, cron syntax/semantic, weekday/window, interval/skip bounds), `RuleOverlap.conflictsWith` on enabled rules archive/REPLACE/MERGE/cross-overlap (disabled and disjoint-extension same-root allowed), IDs/refs/duplicates/dangling; REPLACE exact archive state (empty archive default settings/empty); MERGE keeps existing settings with FAIL default/SKIP_EXISTING/REPLACE_EXISTING; SKIP_EXISTING profile account mismatch (base URL/username via `RuleOverlap.sameProfileAccount`) skips imported rules/records/secrets with `skippedRuleIds` + id-free warnings, same-account attach; REPLACE_EXISTING rule with omitted imported records clears existing records for rule id (forces rescan), replaced profile changed account clears old rule records, skipped retain existing records/secrets, imported secrets only added/replaced; pure no partial mutation; included profiles/rules/settings/synced records incl tombstones/sync metadata; excluded physical SAF/remote trash folders, resume sidecars, logs, corruption markers/lastSeenLogId/storeReset; limits: engine only — no UI/SAF export/import, KDF progress, secret re-encryption wiring, schema migration (v1 only), trash/sidecar/log archive, per-field selective export beyond secrets, passphrase String memory limitation, strict validation of legacy/corrupt settings (`logRedactionLevel` enum strict vs StateCodec normalization), P2 doc notes in REVIEW.md §20). XFER-02/XFER-03/ARCH-03 Partial/Done-with-limits foundation (`sync/TransferProgress.kt` `SyncPhase` IDLE/SCANNING/UPLOADING/DOWNLOADING/CONFLICT/DELETING/DONE/PAUSED/CANCELLED + `SyncProgressSnapshot` + `TransferProgressTracker` injected clock ≤1/s throttle/immediate terminal/paused-time-excluded speed/unknown-zero totals no misleading ETA/no divide/monotonic clamping actual completed/bytes (`markDone` preserves actuals)/overflow saturation/`forNotification(hideContent)` strips ruleId/name/path/`markStoppedBetweenRules`/listener exceptions swallowed; `sync/TransferControl.kt` `TransferState`/`TransferSource`/`TransferControl` atomic transitions cancel terminal/idempotent wins/resume after cancel ignored/early pause+cancel preserved through `beginRun`/listeners+waiters outside lock/owner-checked cleanup + process-local `ActiveTransferControl` source registry; engine optional tracker/control preserving signatures, plan totals from plan actions, per-file start/bytes/complete/fail; safe-boundary pause/cancel only (in-flight file finishes, no mid-PUT/GET abort), blockers around scanning/listing/hashing/planning/action loops/between conflict-copy upload→canonical download/inside expiry & local/remote trash sweep before destructive deletes; completed records persist NonCancellable; stopped runs defer expiry/sweep preserve records/baselines protect planned paths; stopped rule logs SUCCESS boundary messages/app-level between rules; `RunSummary.paused/cancelled`; `WorkerDecision` paused/cancelled SUCCESS; conflict double-fail fixed; deletion phase DELETING; callback safety; WebDavClient `putWithProgress`/`putReplaceWithProgress`/`openGetRangeWithProgress` default no-op overloads streaming no buffering, monotonic replay, encrypted ciphertext mapped onto plaintext total; existing behavior preserved; limits: no in-app transfer dashboard/queue UI UX-01, no per-file pause/mid-transfer abort/process-death recovery/crash journal/worker pool, rules sequential, paused state process-local, Resume starts fresh immediate worker). AUTO-07 Partial/Done-with-limits backend/worker + SEC-04 Partial notification content privacy backend (`worker/NotificationContent.kt`/`NotificationHelper.kt`/`SyncNotificationActionReceiver.kt` exported=false manifest receiver explicit immutable PendingIntents action allowlist no extras safe when process absent; channels `background_sync` low progress + `sync_status` default; foreground indeterminate→determinate bar bytes/files/speed/ETA/current file/rule unless hidden; actions Pause/Cancel running, Resume/Cancel paused, Pause/Resume/Cancel/Review/Retry routing; completion summary counts/errors/generic remediation; conflict Review opens MainActivity; Retry/Resume enqueues one-time unique `webdav-sync-retry` KEEP manual `KEY_MANUAL=true` + `KEY_RETRY=true` with CONNECTED/storage-not-low/no-charging constraints bypassing schedule/conditions so resumed/error/manual-only rules sync; Cancel active retry worker requests cooperative cancel only (no WorkManager cancel abort), Cancel active periodic/manual or no active also cancels pending retry work; paused/result notification IDs/stale IDs/cancel flicker prevention; existing per-rule notify flags preserved; per-rule result notifications remain app-level aggregate documented limitation (`RunSummary` aggregate; per-rule group/id helpers implemented/tested unused); pause state process-local no process-death recovery; Resume fresh immediate worker; rules sequential; Android receiver/helper/workmanager integration pure-tested only no Compose/device tests; UI dashboard/queue UX-01, notification privacy UI toggle, per-file pause pending; `AppSettings.hideNotificationContent=false` new field, StateCodec legacy/roundtrip, corrupt non-boolean fails closed true preserving others, corrupt whole settings JSON fallback `AppSettings(hideNotificationContent=true)` with ok=false while missing/legacy settings default false; notification content hides rule names/paths/error text keeping counts/status when true).
- **Phase 4 verification:** worktree `/tmp/opencode/wt/v07-transfer-fix2` XML `app/build/test-results/testDebugUnitTest`: **1054 total = 1049 passed + 5 `LiveWebDavTest` skipped, 0 failures/errors, 52 suites**; +107 tests/+3 suites vs Phase 3c 947/49 (+63 new-suite tests = ConfigArchiveTest 40 + TransferProgressTest 15 + TransferControlTest 8; +44 changed-suite tests = RulesAndWorkerTest 24→40 (+16), SyncEngineTest 69→87 (+18), TrashTest 38→40 (+2), WebDavClientTest 65→72 (+7), WebDavUrlAndCodecTest 21→22 (+1)); deltas by merge/feature: config archive +40/+1 suite, transfer backend +32/+2 suites, transfer fixes +30, transfer fix2 +5 → total +107/+3; lint debug+release clean (6 pre-existing hints); debug+androidTest APKs built. **Main live-rclone verification on `5b1729a` passed** (`/tmp/opencode/v07-phase4-live2.log`, `EXIT:0`): **1054 total = 1053 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 52 suites**. Reviews: config archive 3 specialist reviews no P0, P1s fixed in `7293670`, delta complete no P0/P1 (P2 notes: raw+normalized passphrase length cap wording, minor account-mismatch isolation test gap, internal test-seam validation-failure zeroing note, char-vs-byte payload precheck note; remaining P2 notes in `REVIEW.md` §20); Transfer backend 3 specialist reviews no P0; P1s fixed in `af1a6c8`; delta reviews complete; final P1 cancel-running-retry fixed `5b1729a` and its focused delta verified no P0/P1/P2 (P2 notes in `REVIEW.md` §21). Version remains `0.6.0`/9; `v0.7.0` release pending owner.
- **Historical Phase 3c commits (superseded as current by Phase 4 above; merged locally at `d629a1c` on Phase 3 docs `e23e95e`, docs `f74e841`):** `f8af5d3` feature (app-lock gate/settings, log privacy controls/display redaction, debug bundle export), `0836f9c` review fixes (generic path redaction, app-lock recovery/normalization, export state/VM), `d260a6f` fix2 (spaced/delimited paths and export transitions), `d629a1c` fix3 (full spaced/delimited path spans).
- **Historical Phase 3c completed/updated:** SEC-01 Done-with-limits (persisted `appLockEnabled=false`/`appLockTimeoutSeconds=60` (0/15/30/60/120/300)/`appLockOnScreenOff=false`; decode normalizes persisted invalid timeout to 60, corrupt flags fail closed enabled=true/screen-off=false, programmatic invalid fails closed; pure `AppLockPolicy` + `ui/SecurityUi.kt` `AppLockController`; monotonic `SystemClock.elapsedRealtime` wiring; root Compose gate prevents content composition when locked; launch locked, resume timeout boundary, timeout 0 immediate, repeated background keeps first timestamp, screen-off receiver lock when configured, rollback fail closed, invalid enabled config fail closed even after auth, device insecure fails closed/never auto-unlocks, enable locks immediately on save, disable clears state; unlock via system device credential `KeyguardManager.createConfirmDeviceCredentialIntent(null,"Unlock WebDAV Sync")`, cancel/failure stays locked, missing activity/keyguard/insecure safe; guidance + `ACTION_SECURITY_SETTINGS` fallback `ACTION_SETTINGS`; Settings App lock section enable/timeout/on-screen-off/validation; no auto-unlock/bypass; limits: device credential only/no in-app PIN/no androidx.biometric library, no lockout/audit/per-profile audit, no notification/widget gating, invalid-config recovery via clear data/reinstall/system settings, no Compose/device instrumentation tests). SEC-04 Done-with-limits (display+export wired; notifications still out): persisted `logRedactionLevel` String default `NONE` (always removes secrets), unknown/corrupt non-string/unknown normalized to `PATHS`, missing/blank `NONE`; UI levels None (secrets only)/Paths/Strict with descriptions/limits note; state-derived `RedactionUiContext` (rule/profile names, rule labels/tree/decoded/display components/remote path, profile base-URL path, synced relative paths/URIs, log conflict paths, usernames/hosts/SSIDs/encrypted blobs without decryption); applied to Logs list/filter/attention/detail/conflict review, Home recent/folder rows, Folders inspector overview/activity, SyncViewModel completion snackbar; search matches redacted display text; conflicts resolve with raw paths; `PreparedRedactor`/context cached, snapshot/warm-up off-main (`Dispatchers.Default`), SYNCHRONIZED lazy, batched redaction/loading states, off-main stale-context drops; generic PATHS/STRICT bounded heuristic (paths, spaced/delimited spans, URL/file-URI tails, `@`/`=` tokens, content/file URIs, extension filenames, unicode); limits: anchored path/URL tails up to 4 continuation tokens/2048 URL chars, generic path 512 chars, standalone filename max 2 continuations/3 words with case guards, input 256 KiB/output 64 KiB, 12-hex unkeyed placeholders/offline dictionary, conservative over-redaction, PATHS may hide rule/profile names/segments, arbitrary extensionless names only hidden when known from state, Prepared over-bound conflict chunks privacy-covering but cost scales (UI context includes all state log conflicts so one pass normally), notifications counts-only/no log text already, no sync metrics/notification content hiding yet). UX-05 Partial updated (Settings Privacy & diagnostics debug bundle export via SAF `CreateDocument("application/json")` + `DiagnosticsBundle.fileName(now)`; pure `SecurityUi.buildDebugBundleInput` from saved state/logs + injected app/device metadata/counts/safe settings summary keys + knownSecrets (usernames/hosts/SSIDs/encrypted blobs) + rule/profile names + file paths (record paths/URIs/folder metadata/conflicts); export redaction forced >=PATHS; build on `Dispatchers.IO` (deterministic JSON, 128 KiB UTF-8 byte cap, 200 newest logs, bounded conflicts, truncation indicators); Activity-scoped `DebugBundleExportViewModel`/`DebugBundleExportState` outside lock gate survives rotation/lock disposal/unlock (in-memory bounded 128 KiB, not process-death durable), pure prepare overwrite/concurrent validation/write success/error/cancel/message-clear transitions, one-shot `consumeMessage` wired, SAF write on viewModelScope+IO app context, cleanup pending on success/cancel/error, no content logged, saved settings not drafts; limits: no import/archive/retention UI (existing Store 200-log cap), no process-death pending export durability, no Compose/instrumented tests). UX-11 Partial updated (app-lock/device-credential guidance/security-settings shortcut + redaction/export limits notes).
- **Phase 3c verification:** worktree `/tmp/opencode/wt/v07-security-ui-fix2` XML `app/build/test-results/testDebugUnitTest`: **947 total = 942 passed + 5 `LiveWebDavTest` skipped, 0 failures/errors, 49 suites**; +55 tests/+3 suites vs Phase 3 892/46 (+39 new-suite +16 changed-suite): new `AppLockUiTest` 16, `SecurityUiTest` 13, `DebugBundleExportTest` 10; changed `LogRedactionTest` 48→58, `DiagnosticsBundleTest` 20→22, `SyncPresentationTest` 27→29, `WebDavUrlAndCodecTest` 19→21; intermediate counts feature 924/49, fixes 934, fix2 943, fix3 947; lint debug+release clean (6 pre-existing hints); debug+androidTest APKs built; **main live-rclone verification on `d629a1c` passed** (`/tmp/opencode/v07-security-ui-live.log`, `EXIT:0`): **947 total = 946 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 49 suites**. Reviews: 3 specialist reviews of `f8af5d3` (no P0; P1s PATHS path leaks/generic path misses + invalid persisted timeout lockout/unrecoverable recovery, plus P2s); fixes in `0836f9c`/`d260a6f`/`d629a1c`; multiple focused delta re-reviews; **final closure verification of `d629a1c` complete: no P0/P1** (P2 notes: `SyncViewModel.consumeMessage` no direct unit test though UI wiring/clear helper tested; generic path heuristic bounded/conservative over-redaction limits; prepared over-bound conflict chunks cost scales; no Compose/instrumented tests); remaining P2 notes in `REVIEW.md` §19.
- **Historical Phase 3 commits (superseded by Phase 3c and current Phase 4 above; merged locally at `4f91d4c` on Phase 2 docs `3b8c3c8`, docs `e23e95e`):** merge `293f6df` (10) schedules/conditions/reliability — `62a568d` backend (`ScheduleSpec`/`TimeWindow`, `CronExpression`, `ScheduleEvaluator`, expanded `RuleConditions`/`NetworkSnapshot`, scheduler worker tick/catch-up/legacy gating, `ScheduleRescheduleReceiver`, `SyncPresentation`/`SyncWorker`), `309fa46` review fixes (tick alignment/global gating/condition hardening), `82bbf53` final fixes (reschedule on rule toggle/delete, stale catch-up cleanup); merge `2b4bfc8` (11) security/privacy core — `f0cef84` core (`LogRedaction`, `DiagnosticsBundle`, `AppLockPolicy`, tests), `78fc32b` fixes, `45d5a00` fixes (linear scanners/URL/XML/query gaps), plus fast-forward fixes `c5ee7c5`, `e36f3c1`, `0b30ff8`, `c437c1d`; merge `4f91d4c` (12) schedule/conditions UI — `8036048` UI (`ScheduleFormUi`, `ConditionFormUi`, `DiagnosticsUi`, `App` editor/preview/help/diagnostics), `b1b1b9a` fixes (editor state/previews/diagnostics), `b7dc9e4` final fixes (hidden per-folder fields/cron catch-up previews).
- **Completed/updated in Phase 3 (historical):** AUTO-02 Done-with-limits (interval 15..10080, ISO weekdays 1..7, same-day half-open HH:mm windows, 5-field numeric cron Vixie DOM/DOW, exact 400-year Gregorian validation, bounded `nextRun`, combined cron+interval, skip-if-recent 1..10080, priority -10..10 clamp, catch-up once/no duplicate same-minute, DST spring/fall semantics, legacy precedence preserved, global legacy gating, invalid-spec no DEFERRED/retry, manual runs reset cadence, editor validation/description/next-3 preview/help; limits: no visual picker/drag-drop/overlap/diff preview, preview approximate/Doze, no exact alarms, same-day windows only), AUTO-03 Done-with-limits (network snapshot ethernet/vpn/metered/usb/speed/power-save/thermal; allow flags/min speed; WIFI_ONLY vs ANY_NETWORK semantics; conservative conflicts; transient-only deferrals; documented `describeStatus` precedence; condition UI/summaries; limits: no per-network profiles, speed nominal, VPN+SSID on-device untested), AUTO-08 Partial (`ScheduleRescheduleReceiver` boot/package/time/timezone, unique KEEP catch-up/30-min linear backoff, stale catch-up cancellation, corrupt-state safe skip vs valid manual-only cancel, rule toggle/delete/save reschedule, battery-optimization card API guard/no new permission + Doze guidance, schedule-only why-didn't-run, limits: no exact alarms/watchdog, onboarding limited to battery card, corrupt servers/logs still reschedule, startup self-heal corruptKeys caveat, manual runs reset cadence), SEC-01/SEC-04 Partial pure helpers not wired then, superceded by Phase 3c wiring, UX-07 Partial (schedule editor/cron preview/why-didn't-run/condition controls/priority/help snippets; no visual schedule picker/drag-drop, overlap/diff preview) and UX-11 Partial (schedule/conditions/battery/Doze help; no full guided onboarding/remediation).
- **Phase 3 verification (historical):** main XML `app/build/test-results/testDebugUnitTest`: **892 total = 891 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 46 suites**; non-live equivalent **887 passed + 5 `LiveWebDavTest` skipped**; +183 tests/+9 suites vs Phase 2 709/37 (+157 new-suite tests, +26 changed-suite tests) — new `CronExpressionTest` 8, `ScheduleEvaluatorTest` 26, `ExpandedConditionsTest` 9, `LogRedactionTest` 48, `DiagnosticsBundleTest` 20, `AppLockPolicyTest` 15, `ScheduleFormUiTest` 20, `ConditionFormUiTest` 5, `DiagnosticsUiTest` 6; changed `RulesAndWorkerTest` 12→24, `SyncEngineTest` 68→69, `WebDavUrlAndCodecTest` 17→19, `SyncPresentationTest` 16→27, `RuleConditionsTest` 7→7 (content updated); **line 4f91d4c live-rclone verification passed** (`/tmp/opencode/v07-phase3-ui-live.log`, `EXIT:0`) = 891 passed + 1 skip; lint debug+release clean; debug+androidTest APKs built; **final delta verification of UI fix2/merge `4f91d4c` complete: no P0/P1** (P2 notes: CronExpression LRU eviction/concurrency not unit-tested (cache hit/trim tested); off-main UI coroutine cancellation not exercised by Compose/UI tests (safe by inspection); save status checks pending-cron before non-cron errors (field-level non-cron errors still immediate). Reviews: Phase 3a schedules 3 reviewers + 2 delta rounds + fix rounds; security 3 reviewers + adversarial delta rounds fix2–fix6 + closure delta no P0/P1 on contract cases; UI 3 reviewers + 2 delta/fix rounds; remaining P2 notes in `REVIEW.md` §§16–18.
- **Historical Phase 2 commits (on Phase 1 docs commit `677c09f`, docs `3b8c3c8`):** `53c2e5b` (backend: 8 `FolderRule` fields + `FileFilter`, symmetric `Planner`/`SyncEngine`/`LocalFs`/`RuleOverlap`), `e505a24` (UI/templates/health: `FilterFormUi`, `RuleTemplatesUi`, `SyncPresentation`, `App`), `d772c00` (backend review fixes: inert filtered records, matcher hardening), `5a27d4d` (UI/worker review fixes: filter UI, health timing, deferred attribution), `64d5a2e` (final review fixes: fresh local metadata in `resolveConflicts`, deferred-log scheduling, buffer-limit MiB label).
- **Historical Phase 2 completed/updated:** RULE-01/RULE-04 Done-with-limits (advanced filters 8 fields/glob/regex/size/date/deterministic fail-closed matching; symmetric enforcement; inert hidden records; conservative overlap), RULE-03 Done-with-limits (5 built-in templates; no custom saved templates), RULE-06 Partial/Done-with-limits (health helpers/UI, tracked totals, approximate next-run, per-rule DEFERRED logs/`WorkerGate`, no storage/quota/quick actions), UX-07/UX-11 Partial (filter builder/tester/help snippets; no date picker/visual schedule/overlap-diff/full onboarding), RULE-02/AUTO-07 Planned.
- **Phase 2 verification (historical; final worktree `/tmp/opencode/wt/v07-filters-final` at `64d5a2e`):** **709 total = 704 non-live passed + 5 `LiveWebDavTest` skipped, 0 failures, 37 suites**; +78 tests/+3 suites vs Phase 1 631/34 — new `FileFilterTest` 19, `FilterFormUiTest` 18, `RuleTemplatesUiTest` 8; changed `PlannerTest` 23→30, `RuleConditionsTest` 6→7, `RuleOverlapTest` 6→7, `RulesAndWorkerTest` 8→12, `SyncEngineTest` 56→68, `SyncPresentationTest` 9→16, `WebDavUrlAndCodecTest` 16→17; lint debug+release clean; debug+androidTest APKs built. **Live-rclone verification on main (`64d5a2e`) passed** (`/tmp/opencode/v07-filters-final-live.log`, `EXIT:0`): **709 total = 708 passed + 1 rclone skip, 0 failures/errors, 37 suites**; **focused final delta verification of `64d5a2e` complete: no P0/P1** (P2 notes: DEFERRED log volume on persistent deferrals — up to `MAX_DEFERRALS` retries per period, 30-min backoff, deliberate trade-off, could rotate 200-entry log cap; pre-existing manual/global scheduling edge now reflected in UI wording, KDoc at `SyncPresentation.kt:304-305` slightly broader than global branch — known note; no other issues).
- **Phase 2 review (historical):** Phase 2a backend 3 reviews + Phase 2b UI 3 reviews (no P0; P1s fixed in `d772c00`, `5a27d4d`, `64d5a2e`); two delta reviews (backend/UI) found P1s fixed in `64d5a2e` (resolveConflicts fresh local metadata, deferred-log scheduling); P2 notes/test gaps documented in `REVIEW.md` §15.
- **Phase 1 (historical; merged locally as `5f4442a` Phase 1a protocol core + `68dbb61` Phase 1b TLS/proxy/capability UI + `95416d5` review fixes on plan commit `2ea53d1`, docs `677c09f`):** DAV-01 Partial (probe/persisted report/health UI/recommendations; no deep csync/checksum/partial-PUT probe, no copy/share, sync-collection advertised-only), DAV-03 Done-with-limits (custom CA + system trust, PKCS#12 client cert in Keystore, cert metadata/remove UI; limits: TLS version hints absent, PKCS12 device-bound re-import after restore, no automated expiry warning/rotation), DAV-05 Done-with-limits (per-profile HTTP/SOCKS proxy + HTTP Basic 407 auth; no global proxy, SOCKS auth unsupported by OkHttp), DAV-06 Done-with-limits (timeouts 1..600 default 15/120/120, `maxRequestAttempts` 1..10 default 2, legacy `retryCount` migration, HTTP/2 toggle, Expect with 417 retry-once, HTTPS-only pre-client validation; no keep-alive tuning, ignored Expect waits up to read timeout, retry sleep capped 2s), DAV-10 Partial (HTTP-date Retry-After, strict 207 multistatus MOVE/DELETE/PUT, capped failure detail, strict status parsing, 413/423/424/507/417/429 mapping, upload ambiguity explicit; If/lock tokens, COPY 207, If-Unmodified-Since, global 429 backoff remain), DAV-12 Done (locale-independent percent encoding + path/Unicode/whitespace/traversal/no-double-encoding tests; live cross-server/fuzz remains QA-02/QA-04), DAV-13 Partial (recommendations only), SEC-05 Partial/Done-with-limits, UX-06 Done-with-limits (no copy/share). Historical Phase 1 verification passed in its worktree/live run at that time: **631 total = 630 passed + 1 skipped, 0 failures, 34 suites** (without live 626 passed + 5 skipped); Phase 1a 3 + Phase 1b 3 reviewers, fixes in `95416d5`, delta verification complete: no P0/P1 (P2 notes in `REVIEW.md` §14). Shared wiring/new files in Phase 1: `ProfileSecrets.kt`, `ProxyConfig.kt`, `WebDavClientConfig.kt`, `ServerSettingsUi.kt`, `ServerCapabilities.kt`, `RetryAfter.kt`, test-only TLS fixtures under `app/src/test/resources/tls/`.
- **Remaining v0.7 backlog:** supervisor commits Phase 3c docs, pushes local branch/main and watches CI; **main live-rclone verification on `d629a1c` passed** (`/tmp/opencode/v07-security-ui-live.log`, `EXIT:0`): **947 total = 946 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 49 suites**; owner decides `v0.7.0` version bump/tag/release; next Phase 3d/remaining v0.7 items include AUTO-04 automation intents/deep links + SEC-08 permission-protected automation/audit, AUTO-07 rich notifications (content hiding/lock-screen redaction), SEC-02 encrypted config export/import/backup, and remaining DAV-01 deep probe/copy-share, DAV-10 `If`/lock tokens/COPY 207/If-Unmodified-Since/global 429 backoff, DAV-13 presets/fallbacks, AUTO-09 media backup, RULE-02 (`.wdsignore`), RULE-03 custom saved templates, RULE-05 performance, RULE-06 storage/quota/quick actions, SEC-04 notification content hiding/sync metrics/log retention, UX-05 import/archive/retention, UX-07 visual schedule picker/drag-drop/overlap-diff preview, UX-11 full guided onboarding/remediation, UX-14, XFER-02/03 foundations, XFER-01/04/05/06/07/08/09, QA-07, SYNC-11/15 and other remaining v0.7 XFER/DAV/QA/SYNC items, plus Phase 2/3 limits (date picker, directory filters, real-device Compose/instrumented UI tests, non-conservative overlap analysis, exact alarms/watchdog, per-network profiles, VPN+SSID on-device test, app-lock device-credential flow, SAF debug export).

## 7. Definition of done (per feature)

1. Spec/acceptance in this plan updated (status → In progress/Done; note commit/release in §9).
2. Implementation follows invariants in §0; docs (README/REQUIREMENTS/HANDOFF/CHANGELOG/this plan) updated.
3. Tests added: positive, negative, edge/regression; existing tests unchanged or intentional expectation updates documented; live WebDAV test where transport/protocol touched; device/instrumented where Android APIs touched (or clearly noted pending QA-01).
4. `:app:testDebugUnitTest :app:lintDebug :app:lintRelease :app:assembleDebug :app:assembleDebugAndroidTest` green; live rclone suite green (4 pass, 1 expected skip) where applicable; no new lint warnings; `gradle/verification-metadata.xml` regenerated if deps changed.
5. Independent review: 3 specialist reviewers for significant/domain/schema/format/security changes; delta review after fixes; no open P0/P1.
6. Signed release build verified when releasing (`apksigner` CN, SHA256SUMS) and artifacts archived.

## 8. Open decisions for owner (when reached)

- **SYNC-17** direct all-files/root access vs SAF-only privacy stance.
- **ARCH-02** storage engine choice (platform SQLite vs approved Room dependency).
- **XFER-05b** app-specific chunk container compatibility trade-off vs plain PUT-only.
- **DAV-04** NTLM/Bearer auth demand and **SEC-06** KDF/cipher upgrade (WDS5) scope.
- **SEC-09** vault/Cryptomator interop and **DAV-11** PROPPATCH/checksum vendor properties.
- **Milestone/version numbering** (v0.7→v1.0 or different).

## 9. Change log for this plan

- **2026-12-29:** Created comprehensive best-in-class feature plan from competitor research (FolderSync 4.17.0, Autosync, EasySync 1.29, ArrowLoop 3.5.0, Round Sync forks, Syncthing-Fork 2.2.0.2, Nextcloud 35.1.1, ownCloud 5.0.0, Material Files 1.7.5, rclone 1.76.1, Unison 2.54.0) at baseline v0.6.0 (`f4ce09a`). Distribution and non-WebDAV backends excluded per owner. Statuses: baseline Done; all backlog items Planned/Research/Partial as marked.
- **2026-12-29 — v0.7 Phase 1a+1b merged locally (pending push/CI/release; delta verification complete: no P0/P1):** commits `5f4442a` (Phase 1a protocol core), `68dbb61` (Phase 1b TLS/proxy/capability UI), `95416d5` (review fixes) on plan commit `2ea53d1`; `origin/main` remains `2ea53d1`; version remains `0.6.0`/9 and `v0.7.0` release is pending owner. Statuses updated: DAV-01 Partial (probe + persisted report + health/UX-06 UI + recommendations; deep csync/checksum/partial-PUT probe, copy/share, sync-collection advertised-only remain), DAV-03 Done-with-limits (custom CA + system trust, PKCS#12 client cert in Keystore, cert metadata/remove UI; pin precedence, hostname verification always on, expired/future pins rejected, 64-hex pin validated; TLS version hints absent, PKCS12 device-bound re-import after restore, no automated expiry warning/rotation), DAV-05 Done-with-limits (per-profile HTTP/SOCKS proxy + HTTP Basic 407 auth; no global proxy, SOCKS auth unsupported by OkHttp), DAV-06 Done-with-limits (timeouts 1..600 default 15/120/120, `maxRequestAttempts` 1..10 default 2, legacy `retryCount` migration, HTTP/2 toggle, Expect with 417 retry-once, HTTPS-only pre-client validation; no keep-alive tuning, ignored Expect waits up to read timeout, retry sleep capped 2s), DAV-10 Partial (HTTP-date Retry-After strict GMT/UTC/ISO-Z, strict 207 multistatus MOVE/DELETE/PUT/putReplace/deleteRemoteConditional, capped failure detail 10/4096, strict status parsing, 413/423/424/507/417/429 messages, upload ambiguity explicit 207/507/all 4xx except 408; If/lock tokens, COPY 207, If-Unmodified-Since, global 429 backoff remain), DAV-12 Done (locale-independent percent encoding + path/Unicode/whitespace/traversal/no-double-encoding tests; live cross-server/fuzz remains QA-02/QA-04), DAV-13 Partial (recommendations only, no automatic fallback/presets), SEC-05 Partial/Done-with-limits (cert/secret management UI, metadata/removal confirmations, unreadable-secret guidance; no automated expiry warning/rotation), UX-06 Done-with-limits (report/recommendations, no copy/share). Shared `WebDavClientConfig.fromProfile`/`WebDavClient.fromProfile` used by engine/connection test/probe/picker; form save preserves fields; capability report tied to config fingerprint and persisted only on committed save; cert parsing off main thread/debounced; Trust-server-certificate fetch supports proxy/mTLS/transport; FlowRow large-font fixes; new files `ProfileSecrets.kt`, `ProxyConfig.kt`, `WebDavClientConfig.kt`, `ServerSettingsUi.kt`, `ServerCapabilities.kt`, `RetryAfter.kt`; test-only TLS fixtures under `app/src/test/resources/tls/` (RSA-2048/SHA-256 CA/server/client incl. expired/future server fixtures; passwords `serverpass`/`clientpass`; valid to 2036; not packaged). Tests at worktree after fixes: **631 total = 626 non-live passed + 5 `LiveWebDavTest` skipped, 0 failures, 34 suites** (`ServerCapabilitiesTest` 10, `WebDavTransportAndStatusTest` 11, `TlsProxyTest` 15, `Phase1bFixesTest` 17, `ServerSettingsUiHelpersTest` 9, `PropfindParserTest` 18, `WebDavPathsTest` 9, `WebDavUrlAndCodecTest` 16); lint debug+release clean; androidTest APK compiled. Review round: Phase 1a 3 reviewers + Phase 1b 3 reviewers complete, fixes applied in `95416d5`, delta verification complete: no P0/P1 (only P2 notes: legacy message fallback missing 507 code; direct-`<prop>` responses without status line tolerated; capability report dropped on edit-and-revert; cert-chain ordering edge; P12 base64 fingerprint/encode main-thread work). Full live-rclone verification passed on main: **BUILD SUCCESSFUL — 631 total = 630 passed + 1 skipped, 0 failures, 34 suites** (4/5 `LiveWebDavTest` pass, 1 rclone precondition skip; without live env 626 non-live passed + 5 skipped); lint debug+release clean; androidTest APK compiled.

- **2026-12-30 — v0.7 Phase 2 merged locally (pushed docs/CI pending; focused final delta verification complete: no P0/P1; live-rclone verification on main passed):** commits `53c2e5b` (backend: 8 advanced `FolderRule` filter fields + `FileFilter`, glob/regex/size/date semantics, deterministic char-access `MAX_MATCH_STEPS` fail-closed matching, validation, symmetric `Planner`/`SyncEngine` enforcement, hidden records inert, conservative overlap, `RuleIdentity`/`EngineRules.recordBelongsToRule`), `e505a24` (UI/templates/health: `FilterFormUi` collapsible advanced filters/tester/preview/summaries/chips/validation/units/date text fields, `RuleTemplatesUi` 5 built-in templates/picker/confirmations, `SyncPresentation` rule health/latest-log/next-run/tracked plaintext totals, folder cards/Home/inspector, help snippets), `d772c00` (backend review fixes), `5a27d4d` (UI/worker review fixes incl. `WorkerGate`/`WorkerDeferrals` per-rule DEFERRED logs and health timing), `64d5a2e` (final review fixes: `resolveConflicts` fresh local metadata validation, DEFERRED logs ignored by `RuleConditions.latestRunByRule` for scheduling, `WebDavClient` buffer-limit label MiB) on Phase 1 docs commit `677c09f`; `origin/main` remains `677c09f` until push/CI; version remains `0.6.0`/9 and `v0.7.0` release is pending owner. Statuses updated: RULE-01 Done-with-limits (advanced filters; file paths only not directories; tester single-side local metadata; deterministic char-access budget not hard timeout/no absolute ReDoS guarantee; overlap conservative), RULE-04 Done-with-limits (subpath include/exclude symmetric enforcement; unencrypted both present sides must pass; encrypted rules local plaintext governs when local exists, remote-only skips metadata bounds until downloaded/local; filtered records inert incl. no hash migration/pre-hash/baseline refresh/expiry/delete; conflict copies/upload only if pass current path+local metadata filters else unresolved conflict with note; `resolveConflicts` validates current filter, fresh local metadata for KEEP_LOCAL and safety for KEEP_REMOTE, filtered left untouched with failure log; invalid filter pre-validated before network/record mutation; `RuleIdentity` includes all fields, glob lists normalized sorted/deduped order-insensitive, regex/whitespace verbatim, blank patterns preserved; changes clear records; `EngineRules.recordBelongsToRule` path checks; metadata-filtered records stay inert and re-visible conflict detected), RULE-03 Done-with-limits (All files two-way, Photos backup, Documents two-way, Offline mirror, Large media backup; legacy wizard labels/CSV preserved; wizard/edit picker confirmation/edit overwrite warning; selection tracking clears on manual managed-field edits; templates never touch encryption/schedule/notifications/paths/server; custom saved templates NOT persisted), RULE-06 Partial/Done-with-limits (health helpers/UI latest outcome/status, tracked files/plaintext bytes incl. real local 0, encrypted unknown local 0 not ciphertext, metadata-filtered inert skipped when rules supplied, legacy/incomplete approximated; latest-log timestamp + later-index tie-break shared Home/Logs/Inspector; approximate next-run global `Background schedule (approx.) · about every X h` via effective worker interval min(global, per-folder) matching `SyncScheduler`, per-folder from latest actual run vs `scheduleHours` incl. disabled/manual/no-log eligible/due/overdue, WorkManager/Doze may delay; per-rule DEFERRED logs + app-level summary via `WorkerGate`/`WorkerDeferrals`; `RuleConditions.latestRunByRule` ignores DEFERRED for scheduling so blocked rules retry with backoff not NOT_DUE while latest DEFERRED log shows Deferred in health; mixed runs log actual rule runs only; no storage/quota/quick actions), UX-07 Partial (filter builder/tester/units/dates/templates/help snippets; no date picker, schedule picker/visual cron, full overlap/diff preview), UX-11 Partial (help guidance snippets for filter syntax/examples, encrypted metadata note, weak-ETag/capability pointer, conflict-copy filter note, trash manual-restore note; full guided onboarding/remediation not complete); RULE-02 remains Planned (`.wdsignore`), AUTO-07 remains Planned. New main files `sync/FileFilter.kt`, `ui/FilterFormUi.kt`, `ui/RuleTemplatesUi.kt`; changed `Models.kt`, `Planner.kt`, `SyncEngine.kt`, `LocalFs.kt`, `RuleOverlap.kt`, `RuleConditions.kt`, `worker/SyncWorker.kt`, `WebDavClient.kt`, `ui/SyncPresentation.kt`, `ui/App.kt`. Final worktree verification `/tmp/opencode/wt/v07-filters-final`: **709 total = 704 non-live passed + 5 `LiveWebDavTest` skipped, 0 failures, 37 suites**; +78 tests/+3 suites vs Phase 1 631/34 — new `FileFilterTest` 19, `FilterFormUiTest` 18, `RuleTemplatesUiTest` 8; changed `PlannerTest` 23→30, `RuleConditionsTest` 6→7, `RuleOverlapTest` 6→7, `RulesAndWorkerTest` 8→12, `SyncEngineTest` 56→68, `SyncPresentationTest` 9→16, `WebDavUrlAndCodecTest` 16→17; lint debug+release clean; debug+androidTest APKs built. Review: Phase 2a backend 3 + Phase 2b UI 3 reviews no P0, P1s fixed in `d772c00`/`5a27d4d`/`64d5a2e`; two delta reviews (backend/UI) P1s fixed in `64d5a2e` (resolveConflicts fresh local metadata, deferred-log scheduling); **focused final delta verification of `64d5a2e` complete: no P0/P1** (P2 notes: DEFERRED log volume on persistent deferrals — up to `MAX_DEFERRALS` retries per period, 30-min backoff, deliberate trade-off, could rotate 200-entry log cap; pre-existing manual/global scheduling edge now reflected in UI wording, KDoc at `SyncPresentation.kt:304-305` slightly broader than global branch — known note; no other issues); **live-rclone verification on main (`64d5a2e`) passed** (`/tmp/opencode/v07-filters-final-live.log`, `EXIT:0`): **709 total = 708 passed + 1 rclone skip, 0 failures/errors, 37 suites**. P2/test gaps: pure-helper UI tests only (no Compose/instrumented UI tests; androidTest compile only), Android `Store` persistence of `WorkerDeferrals` notices not directly JVM-tested, tester models single-side local metadata not two-sided symmetric unencrypted remote behavior, ReDoS budget deterministic char-access not time interrupt, no custom saved templates, date fields text not picker, filters file paths not directories, overlap conservative.

- **2026-12-30 — v0.7 Phase 3 merged locally (main `4f91d4c`; docs commit/push/CI pending; live-rclone verification on main passed 892 total = 891 passed + 1 rclone skip, 0 failures, 46 suites; UI final delta verification complete: no P0/P1):** commits on Phase 2 docs `3b8c3c8` (`origin/main` still `3b8c3c8`): merge `293f6df` (schedules/conditions/reliability: `62a568d` backend, `309fa46` fixes, `82bbf53` fixes), merge `2b4bfc8` (security/privacy core: `f0cef84`, `78fc32b`, `45d5a00`, plus fast-forward `c5ee7c5`, `e36f3c1`, `0b30ff8`, `c437c1d`), merge `4f91d4c` (schedule/conditions UI: `8036048`, `b1b1b9a`, `b7dc9e4`). Statuses updated: AUTO-02 Done-with-limits (`ScheduleSpec`/`TimeWindow`, interval 15..10080, ISO weekdays, same-day half-open local windows, 5-field numeric cron Vixie DOM/DOW, 400-year validation, bounded `nextRun` 146097 days, combined cron+interval, skip-if-recent 1..10080, priority -10..10 clamp, due/never-run/catch-up once within current local day's qualifying cron occurrences/no duplicate same-minute, DST spring-forward gaps skipped/window transition, fall-back once at earlier offset, legacy precedence preserved, global legacy gating, invalid specs no DEFERRED/retry, manual runs reset cadence; limits: no visual picker/drag-drop/overlap-diff preview, preview approximate/Doze, same-day windows only, no exact alarms), AUTO-03 Done-with-limits (`NetworkSnapshot` ethernet/vpn/metered/usb/networkSpeedKbps/powerSave/thermalStatus; allowEthernet/allowUsb/allowVpn/pauseInPowerSave/pauseOnThermalStress/minNetworkSpeedKbps; WIFI_ONLY unmetered&&!metered+transport, ANY_NETWORK honors allow flags, conservative conflicts; thermal MODERATE(2) API29+, USB API31+, speed nominal unknown/0 never defer; transient deferral statuses NETWORK/VPN/POWER_SAVE/THERMAL/SPEED/BATTERY; routine NOT_DUE/MANUAL_ONLY/SCHEDULE_WINDOW/SCHEDULE_WEEKDAY/SKIP_RECENT/INVALID_SCHEDULE non-deferral success; `describeStatus` precedence documented; condition UI/validation/summaries; limits: no per-network profiles, speed nominal, VPN+SSID on-device untested), AUTO-08 Partial (`ScheduleRescheduleReceiver` on `RECEIVE_BOOT_COMPLETED` for `BOOT_COMPLETED`/`MY_PACKAGE_REPLACED`/`TIME_SET`/`TIMEZONE_CHANGED`, exported protected broadcasts, rethrows CancellationException, finally finish; reschedules periodic + one-time unique `webdav-sync-catch-up` ExistingWorkPolicy.KEEP same constraints/30-min linear backoff; `schedule()` cancels stale catch-up; corrupt settings/rules/store-reset skips update/catch-up without cancelling existing work, valid manual-only cancels; rule toggle/delete reschedule off-main; rule save reschedules; battery-optimization status card (API guard, `ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS`, no new permission) + Doze guidance; schedule-only “Why didn't it run?” hides healthy eligible/not-due, shows blocked/invalid/deferred reasons with manual-only wording clear/refers Sync now and schedule-only/device-condition label; limits: no exact alarms/watchdog, onboarding limited to battery card, corrupt servers/logs still reschedule, startup self-heal corruptKeys caveat, manual runs reset cadence), SEC-01 Partial (pure `AppLockPolicy` only: methods NONE/BIOMETRIC/PIN/BIOMETRIC_OR_PIN, timeouts 0/15/30/60/120/300s, `lockOnScreenOff`, launch locked, resume timeout boundary, repeated background keeps timer, screen-off, failed attempts saturating, invalid enabled NONE/timeout fail closed across transitions, clock rollback fail closed (recommend monotonic Android integration), disabled clears state; `FLAG_SECURE` already global baseline; not wired — no BiometricPrompt/PIN UI, persistence, lock gate, intent/widget gating, lockout/audit, notification hiding), SEC-04 Partial + UX-05 Partial (pure `LogRedaction` NONE/PATHS/STRICT + deterministic `DiagnosticsBundle` JSON not wired: strict redaction at all levels for PEM/URL userinfo/secret query keys incl. `;`, brackets, percent-encoded up to 3 passes/sensitive headers incl. folded continuations/assignments JSON/XML/quoted/angle/prefixed/underscore/known secrets/high-entropy heuristic; PATHS hashes paths/basenames/segments/URL paths/conflicts; STRICT hashes whole URLs/hosts/IPv4/domains/emails/rule/profile names/sensitive values/rule ids; 12-hex unkeyed SHA-256 pseudonyms with offline-dictionary risk documented; MAX_INPUT_CHARS 256 KiB safe token-boundary drop/MAX_OUTPUT_CHARS 64 KiB; 1-char path segments skipped; IPv6 not auto-detected STRICT; Base64 `/` excluded; XML linear scanner CDATA/nested same-name/attributes/self-closing/unclosed/malformed fail-closed; JSON composite balanced/unclosed fail-closed; URL authority heuristics fail-closed; `name:digits` host:port ambiguity documented; nested URL query recursion depth 3 + malformed userinfo fallback; fragment always redacted idempotent trailing punctuation; bundle formatVersion, injected metadata/counts/safe settings/logs/notes, 128 KiB UTF-8 byte cap binary drop oldest valid JSON, legacy `MAX_BUNDLE_CHARS` deprecated alias, 200 newest logs, MAX_CONTEXTS 20/log & 200 total conflicts `fieldsTruncated`, conservative substring settings key filter false positives `keyboard*/monkey*/hashtag*/author*` documented/`wifiOnly` allowed/`wifiName` rejected, duplicate trimmed keys deterministic smallest value wins, negative `generatedAtEpochMs` coerced 0, safe filename, non-circular structural-secret scanner tests; limits: no debug export/share UI, log retention/archive, notification hiding, sync metrics), UX-07/UX-11 Partial updated (schedule editor off-main cached cron validation/description bounded LRU parse cache/pending save guard, off-main next-3 preview 60s bucket actual cron occurrences/calendar-only single next instant, legacy chips disabled while advanced spec active with note, Settings canonical dirty reset, worker tick draft preview, priority Text+steppers, condition fields/validation/summaries, schedule+conditions/battery/Doze hints; still no visual schedule picker/drag-drop, overlap/diff preview, full guided onboarding/remediation). New files: `sync/CronExpression.kt`, `sync/ScheduleEvaluator.kt`, `sync/LogRedaction.kt`, `sync/DiagnosticsBundle.kt`, `sync/AppLockPolicy.kt`, `ui/ScheduleFormUi.kt`, `ui/ConditionFormUi.kt`, `ui/DiagnosticsUi.kt`, `worker/ScheduleRescheduleReceiver.kt`; changed `Models.kt`, `RuleConditions.kt`, `SyncEngine.kt`, `SyncWorker.kt`, `SyncScheduler.kt`, `SyncPresentation.kt`, `SyncViewModel.kt`, `App.kt`, manifest (`RECEIVE_BOOT_COMPLETED` + receiver). Tests: main XML **892 total = 891 passed + 1 rclone skip, 0 failures/errors, 46 suites** (non-live 887 passed + 5 skipped; +183 tests/+9 suites vs Phase 2 709/37: new `CronExpressionTest` 8, `ScheduleEvaluatorTest` 26, `ExpandedConditionsTest` 9, `LogRedactionTest` 48, `DiagnosticsBundleTest` 20, `AppLockPolicyTest` 15, `ScheduleFormUiTest` 20, `ConditionFormUiTest` 5, `DiagnosticsUiTest` 6; changed `RulesAndWorkerTest` 12→24, `SyncEngineTest` 68→69, `WebDavUrlAndCodecTest` 17→19, `SyncPresentationTest` 16→27, `RuleConditionsTest` 7→7 content updated); live-rclone verification on main (`4f91d4c`) passed (`/tmp/opencode/v07-phase3-ui-live.log`, `EXIT:0`): 892 total = 891 passed + 1 rclone skip, 0 failures/errors, 46 suites; lint debug+release clean; debug+androidTest APKs built. Reviews: Phase 3a schedules 3 reviewers + 2 delta rounds + fix rounds; security 3 reviewers + adversarial delta rounds fix2–fix6 + closure delta no P0/P1 on contract cases; UI 3 reviewers + 2 delta/fix rounds; UI final delta verification of fix2/merge `4f91d4c` complete: no P0/P1 (P2 notes: CronExpression LRU eviction/concurrency not unit-tested (cache hit/trim tested); off-main UI coroutine cancellation not exercised by Compose/UI tests (safe by inspection); save status checks pending-cron before non-cron errors (field-level non-cron errors still immediate); other P2 notes in `REVIEW.md` §§16–18. Version remains `0.6.0`/9; `v0.7.0` release pending owner; `origin/main` `3b8c3c8`; docs dirty pending commit/push/CI. *(Historical Phase 3 entry; superseded as current by Phase 3c entry below.)*

- **2026-12-30 — v0.7 Phase 3c security UI/integration merged locally (`d629a1c`; docs commit/push/CI pending; main live-rclone verification passed (`/tmp/opencode/v07-security-ui-live.log`, `EXIT:0`): 947 total = 946 passed + 1 rclone skip, 0 failures/errors, 49 suites; final closure verification complete: no P0/P1):** commits linear on Phase 3 docs `e23e95e` (`origin/main` still `e23e95e`; branch `feature/v1-webdav-sync`, 4 ahead): `f8af5d3` app-lock gate/settings + log privacy controls/display redaction + debug bundle export, `0836f9c` review fixes (generic path redaction/misses, app-lock recovery + persisted timeout normalization, export state/ViewModel), `d260a6f` fix2 (spaced/delimited paths and export transitions), `d629a1c` fix3 (full spaced/delimited path spans). Statuses updated: SEC-01 Done-with-limits (persisted `AppSettings` `appLockEnabled=false`/`appLockTimeoutSeconds=60` allowed 0/15/30/60/120/300/`appLockOnScreenOff=false`; decode normalizes persisted invalid/negative/overflow/non-numeric timeout to 60, corrupt flags fail closed enabled=true/screen-off=false, programmatic invalid still fails closed; pure `AppLockPolicy` + `ui/SecurityUi.kt` `AppLockController` (no Android imports) with monotonic `SystemClock.elapsedRealtime` wiring; root Compose gate covers every screen/dialog/snackbar without composing content when locked; launch locked, resume timeout boundary, timeout 0 immediate, repeated background preserves first timestamp, screen-off receiver lock when configured, clock rollback fail closed, invalid enabled config fail closed even after auth, device insecure fails closed and never auto-unlocks, enabling while unlocked locks immediately on save, disabling clears state/attempts; unlock via system device credential `KeyguardManager.createConfirmDeviceCredentialIntent(null,"Unlock WebDAV Sync")` (PIN/pattern/password/biometric per system), cancel/failure stays locked, missing activity/keyguard/insecure handled safely; insecure/invalid guidance + `ACTION_SECURITY_SETTINGS` fallback `ACTION_SETTINGS`; no auto-unlock/bypass; Settings App lock section enable disabled/blocked if device insecure with guidance/shortcut, timeout Immediate/15s/30s/1m/2m/5m, lock on screen off, description, validation blocks save; `FLAG_SECURE` baseline; limits: device credential only/no in-app PIN/no androidx.biometric prompt library, no lockout/audit/per-profile audit, no notification/widget gating, no Compose/device instrumentation tests (Intent/Keyguard/SAF wiring compile/inspection only), invalid-config recovery via clear app data/reinstall/system settings). SEC-04 Done-with-limits (display+export wired; notifications still out): persisted `logRedactionLevel` String default `NONE` (always removes secrets), unknown/corrupt persisted non-string/unknown normalized to `PATHS`, missing/blank `NONE`; UI levels None (secrets only)/Paths/Strict with descriptions/limits note; state-derived `RedactionUiContext` includes rule/profile names, rule `localLabel`/`localTreeUri`/decoded/display components/`remotePath`, profile base-URL path, synced record relative paths/URIs, log conflict paths, usernames/hosts/SSIDs/encrypted blobs (no decryption); display redaction applied to Logs list/filter/attention/detail/conflict review, Home recent/folder rows, Folders inspector overview/activity, `SyncViewModel` completion snackbar; search filters redacted display text; conflict resolution uses raw paths internally; encrypted blobs treated as known secrets without decrypting; `PreparedRedactor`/`RedactionUiContext` cached matchers, snapshot built/warmed off-main (`Dispatchers.Default`), SYNCHRONIZED lazy, batched log redaction with loading states, off-main stale-context drops; generic PATHS/STRICT heuristic (bounded linear): absolute/relative/Windows/UNC paths, spaced/parenthesized path chains and URL/file-URI tails, angle/quote/apostrophe/inner-quote-delimited paths, `@`/`=` inside path/filename tokens, `content://`/`file://` URIs, standalone filenames with common extensions (not TLD-like com/net/org/local), unicode; limits: anchored path/URL tails up to 4 continuation tokens/2048 URL chars, generic path 512 chars, standalone filename max 2 continuations/3 words with case guards, input 256 KiB/output 64 KiB, unkeyed 12-hex placeholders/offline dictionary caveat, conservative over-redaction of path-like prose, PATHS does not guarantee rule/profile names visible (may hide segments/descriptors), arbitrary extensionless folder/display names only hidden when known from state, helper Prepared over-bound conflict chunks privacy-covering but cost scales (UI context includes all state log conflicts so one pass normally), notifications content counts-only/no log text already, no sync metrics/notification content hiding option yet. UX-05 Partial updated (Settings “Privacy & diagnostics” debug bundle export via SAF `CreateDocument("application/json")` with `DiagnosticsBundle.fileName(now)`; pure `SecurityUi.buildDebugBundleInput` from saved state/logs + injected app version/device info/counts/safe settings summary keys (no secrets/certs/SSIDs/URLs/passphrases) + knownSecrets (profiles usernames/hosts/SSIDs/encrypted blobs) + rule/profile names + file paths (records relative paths/URIs/local folder metadata/conflicts); export redaction forced >=PATHS; `DiagnosticsBundle.build` on `Dispatchers.IO` (deterministic JSON, 128 KiB UTF-8 byte cap, 200 newest logs, bounded conflicts, truncation indicators); Activity-scoped `DebugBundleExportViewModel`/`DebugBundleExportState` outside lock gate survives rotation/lock-gate disposal/unlock (in-memory bounded 128 KiB payload, not process-death durable), pure transitions prepare overwrite/concurrent validation/write success/error/cancel/message clear, one-shot `consumeMessage` wired, SAF write on viewModelScope+IO app context, cleanup pending on success/cancel/error, no bundle content logged; export uses saved settings not unsaved drafts; limits: no import/archive/retention UI (existing Store 200-log cap), no process-death pending export durability, no Compose/instrumented tests; debug bundle status message one-shot consumed/no stale replay). UX-11 Partial updated (app-lock/device-credential guidance/security-settings shortcut + redaction/export limits notes). New file `ui/SecurityUi.kt`; changed `data/Models.kt` (AppSettings app-lock/redaction fields), `data/StateCodec.kt` (settings normalization), `sync/LogRedaction.kt` (generic path heuristic, state dictionaries/PreparedRedactor), `ui/App.kt` (root lock gate, device credential prompt, screen-off receiver, app-lock/privacy settings sections, redacted displays/search, export wiring), `ui/SyncPresentation.kt` (redacted display/search helpers), `ui/SyncViewModel.kt` (`resultMessage` redaction + `DebugBundleExportViewModel` and state/transitions); tests new `AppLockUiTest` 16 (`AppLockUiTest` includes `AppLockController` UI/lifecycle wiring helpers), `SecurityUiTest` 13, `DebugBundleExportTest` 10; changed `LogRedactionTest` 48→58, `DiagnosticsBundleTest` 20→22, `SyncPresentationTest` 27→29, `WebDavUrlAndCodecTest` 19→21. Verification worktree `/tmp/opencode/wt/v07-security-ui-fix2`: **947 total = 942 passed + 5 `LiveWebDavTest` skipped, 0 failures/errors, 49 suites**; +55 tests/+3 suites vs Phase 3 892/46 (+39 new-suite tests = 16+13+10; +16 changed-suite tests = 10+2+2+2); intermediate counts feature 924/49, fixes 934, fix2 943, fix3 947; lint debug+release clean (6 pre-existing hints); debug+androidTest APKs built. **Main live-rclone verification on `d629a1c` passed** (`/tmp/opencode/v07-security-ui-live.log`, `EXIT:0`): **947 total = 946 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 49 suites**. Reviews: 3 specialist reviews of `f8af5d3` (no P0; P1s PATHS path leaks/generic path misses + invalid persisted timeout lockout/unrecoverable recovery, plus P2s); fixes in `0836f9c`/`d260a6f`/`d629a1c`; multiple focused delta re-reviews; **final closure verification of `d629a1c` complete: no P0/P1** (P2 notes: `SyncViewModel.consumeMessage` has no direct unit test though UI wiring/clear helper tested; generic path heuristic bounded/conservative with deliberate over-redaction limits; prepared over-bound conflict chunks privacy-covering but cost scales; no Compose/instrumented tests); remaining P2 notes in `REVIEW.md` §19. Version remains `0.6.0`/9; `v0.7.0` release pending owner.

- **2026-12-30 — v0.7 Phase 4 backends merged locally (`5b1729a`; docs commit/push/CI pending; main live-rclone verification on `5b1729a` passed (`/tmp/opencode/v07-phase4-live2.log`, `EXIT:0`): 1054 total = 1053 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 52 suites; config archive delta verification complete no P0/P1; final P1 cancel-running-retry fixed `5b1729a` and its focused delta verified no P0/P1/P2):** commits linear on Phase 3c docs `f74e841` (`origin/main` still `f74e841`; branch `feature/v1-webdav-sync`, 7 ahead): merge `07cb62f` (SEC-02 `df1d3b9` engine + `7293670` review fixes `feat/v07-config-archive-fix`), merge `73cca8f` (transfer `6200201` backend + `af1a6c8` review fixes `feat/v07-transfer-fix`), fast-forward `5b1729a` (transfer fix2: cancel running retry worker cooperatively). Statuses updated: SEC-02 Partial/Done-with-limits engine (pure JVM `sync/ConfigArchive.kt`; `ConfigState`/`AppState.toConfigState`, `ConfigSecrets`/`ImportedSecrets`, `ConfigArchive.export`/`importArchive`, `ImportOptions(REPLACE|MERGE, FAIL|SKIP_EXISTING|REPLACE_EXISTING)`, `ImportResult` (`state,secrets,metadata,mode,skippedRuleIds?,warnings...`), secret-free `ConfigArchiveException`; `webdav-sync-config` formatVersion 1 payloadSchemaVersion 1; PBKDF2WithHmacSHA256 export 310,000 iterations/import bounds 210,000..310,000/random 16-byte salt; AES-256-GCM random 12-byte nonce/128-bit tag; length-prefixed AAD binds format/version/schema/KDF alg/salt/iters/cipher/nonce/timestamp/appVersion; strict JSON/base64/UTF-8, duplicate JSON keys rejected in envelope and authenticated payload incl nested/escaped-equivalent keys (bounded linear scanner depth 256); caps archive 16 MiB/payload 8 MiB/passphrase max 1024/appVersion 64 ASCII printable/profiles 200/rules 1000/records 50k/list 1024/schedule windows 256/field caps IDs names URLs paths secrets P12; wrong passphrase/tamper same generic `DECRYPT_FAILED`, header errors specific secret-free; redacting toString secrets/payload; payload buffers zeroed finally/early size checks/best-effort key cleanup with String immutable zeroization limitation documented; passphrase non-blank min 8 max 1024 raw and NFC-normalized lengths capped, NFC-normalized export/import; device-bound Keystore ciphertexts stripped by default (`encryptedPassword`/`encryptedClientP12`/`encryptedClientCertPassword`/`encryptedProxyPassword`/`encryptedPassphrase`) and imported non-empty Keystore-bound fields rejected; `includeSecrets=true` embeds plaintext secrets only inside encrypted payload; imported secrets separate for UI Keystore re-encryption contexts `profile:<id>:password`/`profile:<id>:client-p12`/`profile:<id>:client-cert-password`/`profile:<id>:proxy-password`/`rule:<id>:passphrase`; import validation parity with runtime `FileFilter.validate` (regex ≤256+compile, glob limits/blanks, size/date bounds), `ScheduleEvaluator.validate` (window start<end, cron syntax/semantic, weekday/window, interval/skip bounds), `RuleOverlap.conflictsWith` on enabled rules archive/REPLACE/MERGE/cross-overlap (disabled and disjoint-extension same-root allowed), IDs/refs/duplicates/dangling; REPLACE exact archive state (empty archive default settings/empty); MERGE keeps existing settings with FAIL default/SKIP_EXISTING/REPLACE_EXISTING; SKIP_EXISTING profile account mismatch (base URL/username via `RuleOverlap.sameProfileAccount`) skips imported rules/records/secrets with `skippedRuleIds` + id-free warnings, same-account attach; REPLACE_EXISTING rule with omitted imported records clears existing records for rule id (forces rescan), replaced profile changed account clears old rule records, skipped retain existing records/secrets, imported secrets only added/replaced; pure no partial mutation; included profiles/rules/settings/synced records incl tombstones/sync metadata; excluded physical SAF/remote trash folders, resume sidecars, logs, corruption markers/lastSeenLogId/storeReset; limits: engine only — no UI/SAF export/import, KDF progress, secret re-encryption wiring, schema migration (v1 only), trash/sidecar/log archive, per-field selective export beyond secrets, passphrase String memory limitation, validation of legacy/corrupt settings strict (`logRedactionLevel` enum strict vs StateCodec normalization), P2 doc notes in REVIEW.md §20). XFER-02/XFER-03/ARCH-03 Partial/Done-with-limits foundation (`sync/TransferProgress.kt` `SyncPhase` IDLE/SCANNING/UPLOADING/DOWNLOADING/CONFLICT/DELETING/DONE/PAUSED/CANCELLED + `SyncProgressSnapshot` rule/queue index/name/path/files/bytes totals/current file/avg speed/ETA/errors/completion/updated + `TransferProgressTracker` injected clock ≤1/s throttle/immediate terminal/paused time excluded from speed/unknown or zero totals no misleading ETA/no divide/monotonic clamping across replay+encrypted/actual completed and bytes in report (`markDone` preserves actuals not planned totals)/overflow saturation/`forNotification(hideContent)` strips ruleId/name/path/`markStoppedBetweenRules` next-rule snapshot/listener exceptions swallowed; `sync/TransferControl.kt` `TransferState`/`TransferSource`/`TransferControl` thread-safe atomic transitions cancel terminal+idempotent wins/resume after cancel ignored/early pause+cancel preserved through `beginRun`/listeners+waiters outside lock/owner-checked cleanup + process-local `ActiveTransferControl` source registry; engine optional tracker/control preserving signatures, plan totals from plan actions, per-file start/bytes/complete/fail; safe-boundary pause/cancel only (in-flight file finishes, no mid-PUT/GET abort), blockers around scanning/listing/hashing/planning/action loops/between conflict-copy upload→canonical download/inside expiry & local/remote trash sweep before destructive deletes; completed records persist NonCancellable; stopped runs defer expiry/sweep preserve records/baselines protect planned paths; stopped rule logs SUCCESS boundary messages/app-level between rules; `RunSummary.paused/cancelled`; `WorkerDecision` paused/cancelled SUCCESS; conflict double-fail fixed; deletion phase DELETING; callback safety; WebDavClient `putWithProgress`/`putReplaceWithProgress`/`openGetRangeWithProgress` default no-op overloads streaming no buffering, replay monotonic, encrypted ciphertext mapped onto plaintext total; existing behavior preserved; limits: no in-app transfer dashboard/queue UI UX-01, no per-file pause/mid-transfer abort/process-death recovery/crash journal/worker pool, rules sequential, paused state process-local, Resume starts fresh immediate worker). AUTO-07 Partial/Done-with-limits backend/worker + SEC-04 Partial notification content privacy backend (`worker/NotificationContent.kt`/`NotificationHelper.kt`/`SyncNotificationActionReceiver.kt` exported=false manifest, explicit immutable PendingIntents, action allowlist no extras safe absent process; channels `background_sync` low progress + `sync_status` default; foreground indeterminate→determinate bar bytes/files/speed/ETA/current file/rule unless hidden; actions Pause/Cancel running, Resume/Cancel paused, Pause/Resume/Cancel/Review/Retry routing; completion summary counts/errors/generic remediation; conflict Review opens MainActivity; Retry/Resume enqueues one-time unique `webdav-sync-retry` KEEP manual `KEY_MANUAL=true` + `KEY_RETRY=true` with CONNECTED/storage-not-low/no-charging constraints bypassing schedule/conditions so resumed/error/manual-only rules sync; Cancel active retry worker requests cooperative cancel only (no WorkManager cancel abort), Cancel active periodic/manual or no active also cancels pending retry work; paused/result notification IDs/stale IDs; cancel flicker prevention; existing per-rule notify flags; per-rule result notifications remain app-level aggregate documented limitation (`RunSummary` aggregate; per-rule group/id helpers implemented/tested unused); pause state process-local no process-death recovery; Resume fresh immediate worker; rules sequential; Android receiver/helper/workmanager integration pure-tested only no Compose/device tests; UI dashboard/queue screen UX-01, notification privacy UI toggle, per-file pause pending; `AppSettings.hideNotificationContent=false` new field, StateCodec legacy/roundtrip, corrupt non-boolean fails closed true preserving others, corrupt whole settings JSON fallback `AppSettings(hideNotificationContent=true)` with ok=false while missing/legacy settings default false; notification content hides rule names/paths/error text keeping counts/status when true). New main files `sync/ConfigArchive.kt`, `sync/TransferProgress.kt`, `sync/TransferControl.kt`, `worker/NotificationContent.kt`, `worker/NotificationHelper.kt`, `worker/SyncNotificationActionReceiver.kt`; changed `AndroidManifest.xml`, `data/Models.kt`, `data/StateCodec.kt`, `sync/SyncEngine.kt`, `sync/WebDavClient.kt`, `worker/SyncScheduler.kt`, `worker/SyncWorker.kt`. Tests: worktree `/tmp/opencode/wt/v07-transfer-fix2` XML **1054 total = 1049 passed + 5 `LiveWebDavTest` skipped, 0 failures/errors, 52 suites**; +107 tests/+3 suites vs Phase 3c 947/49 (+63 new-suite = `ConfigArchiveTest` 40, `TransferProgressTest` 15, `TransferControlTest` 8; +44 changed-suite = `RulesAndWorkerTest` 24→40 (+16), `SyncEngineTest` 69→87 (+18), `TrashTest` 38→40 (+2), `WebDavClientTest` 65→72 (+7), `WebDavUrlAndCodecTest` 21→22 (+1)); deltas config +40/+1 suite, transfer backend +32/+2 suites, transfer fixes +30, transfer fix2 +5; lint debug+release clean (6 pre-existing hints); debug+androidTest APKs built. Reviews: config archive 3 specialists no P0, P1s fixed `7293670`, delta complete no P0/P1 (P2 notes: raw+normalized passphrase length cap wording, minor account-mismatch isolation test gap, internal test-seam validation-failure zeroing note, char-vs-byte payload precheck note; remaining P2 notes in REVIEW.md §20); Transfer backend 3 specialist reviews no P0; P1s fixed in `af1a6c8`; delta reviews complete; final P1 cancel-running-retry fixed `5b1729a` and its focused delta verified no P0/P1/P2 (P2 notes in REVIEW.md §21). Main live-rclone verification on `5b1729a` passed (`/tmp/opencode/v07-phase4-live2.log`, `EXIT:0`): 1054 total = 1053 passed + 1 rclone `LiveWebDavTest` skip, 0 failures/errors, 52 suites. Version remains `0.6.0`/9; `v0.7.0` release pending owner.

## 10. Research sources (comparison 2026-12-29)

- **FolderSync:** https://foldersync.io/changelog/ · https://foldersync.io/docs/help/ · https://foldersync.io/docs/help/v2/encryption/ · https://foldersync.io/docs/help/v2/scheduling/ · https://foldersync.io/docs/help/automation/ · https://foldersync.io/docs/help/v2/filters/ · https://foldersync.io/docs/help/v2/folderpairs/ · Play listings `dk.tacit.android.foldersync.lite` / `.full`
- **Autosync Universal:** https://play.google.com/store/apps/details?id=com.ttxapps.autosync · https://metactrl.com/autosync/userguide/ · https://metactrl.com/autosync/license/ · https://metactrl.com/autosync/automation/
- **EasySync:** https://github.com/phpbg/easysync · issues #64/#59/#42 · https://f-droid.org/en/packages/com.phpbg.easysync/
- **ArrowLoop:** https://github.com/junkerderprovinz/arrowloop · https://junkerderprovinz.github.io/arrowloop/safety/ · https://junkerderprovinz.github.io/arrowloop/jobs/conflicts/ · https://junkerderprovinz.github.io/arrowloop/jobs/modes/
- **Round Sync / RCX:** https://github.com/newhinton/Round-Sync · issues/258 · https://github.com/gulp79/Round-Sync · https://github.com/thies2005/CloudBridge · https://github.com/x0b/rcx
- **Syncthing / Fork:** https://docs.syncthing.net/users/versioning.html · https://docs.syncthing.net/users/syncing.html · https://docs.syncthing.net/users/foldertypes.html · https://github.com/researchxxl/syncthing-android
- **Nextcloud Android:** https://github.com/nextcloud/android · https://docs.nextcloud.com/server/stable/user_manual/en/files/using_e2ee.html · issues 17570/16996/18045/18159
- **ownCloud Android:** https://github.com/owncloud/android · https://github.com/owncloud/android/releases/tag/v5.0.0
- **Material Files:** https://github.com/zhanghai/MaterialFiles · https://github.com/zhanghai/MaterialFiles/releases/tag/v1.7.0
- **rclone:** https://rclone.org/bisync/ · https://rclone.org/crypt/ · https://rclone.org/webdav/ · https://rclone.org/chunker/ · https://github.com/rclone/rclone/releases/tag/v1.76.1
- **Unison:** https://github.com/bcpierce00/unison · https://github.com/bcpierce00/unison/releases/tag/v2.54.0
- **RSAF:** https://github.com/chenxiaolong/RSAF
- **Nextcloud Native (nati.ve):** https://github.com/Obiente/native · https://nati.ve/guides/android/folder-sync

---

## Historical design log — v0.1 to v0.6 (preserved below)

> Everything below this line documents earlier designs/reviews (v0.1–v0.6) and is **historical**. Where it conflicts with the living plan above or later sections, the living plan and latest release notes (v0.6.0, `f4ce09a`) are authoritative.

## Review log (what changed after independent reviews)

> Historical v1 design notes. Where the text below conflicts with the code
> (WDS2 vs WDS3/WDS4 format, regex parser, worker ordering, manual sync,
> trash, Range resume, encrypted folder names), the **v0.5.0 architecture
> and delivery notes**, the later **verify contents / BASELINE / fail-closed
> hashes / trash privacy** section, and the **Batch A/B (resume fallback +
> weak ETag compat)** section at the end are the current source of truth.

Two reviews of the requirements/plan and three reviews of the UI ran before
freezing this design. Decisions adopted:

- **Delete-after-sync tombstones** (blocker): an expired, deleted download
  becomes a tombstone record and is not re-downloaded while the remote size
  is unchanged; tombstones are pruned when the remote file disappears.
  Deletion requires an unchanged **size + mtime** fingerprint; a document
  another enabled rule still needs is never deleted. Edited files are kept
  and their record dropped.
- **Overlap validation** (blocker): enabled rules that can touch the same
  file (same local folder or same account+remote dir with overlapping
  extension filters) are rejected at save time; same folder + disjoint
  types remains allowed. Re-enabling a disabled rule re-runs the check.
- **Missing-files semantics + conflict policy** stated explicitly (no edit
  propagation; same-size edits undetectable; renames/deletes not
  propagated — documented, not accidental).
- **Chunked AEAD (WDS2)** replaces whole-file GCM: Android's Conscrypt may
  buffer whole-file AEAD, and `CipherInputStream` can swallow tag failures
  as EOF. Each 64 KiB chunk has its own tag, verified before plaintext is
  written; terminal chunk detects truncation; trailing bytes rejected.
  Expected on-wire size (`FileCrypto.encryptedSize`) gives encrypted
  conflicts. PBKDF2-HMAC-SHA256 120k iterations per file (salt in header).
- **Foreground worker** (`setForeground`, `dataSync` service type,
  `FOREGROUND_SERVICE_DATA_SYNC` + `POST_NOTIFICATIONS` permissions) so
  long transfers are not cut at WorkManager's ~10 min limit; battery
  deferral retries with 30 min linear backoff, max 2 retries.
- **HTTP client hardening**: pre-emptive Basic auth, redirects disabled
  (OkHttp would turn 301 on PROPFIND/PUT into GET), trailing-slash
  collection URLs, `If-None-Match: *` on PUT, `Accept-Encoding: identity`
  (found via live rclone test: gzip HEAD reported compressed size), HEAD
  size untrusted on encoded responses, PROPFIND errors throw.
- **Transfer verification**: downloads land in `.wds-part-*` siblings,
  size/tag-verified, then renamed (copy fallback); a target appearing
  mid-download aborts without deleting it. Uploads are HEAD-size verified;
  on mismatch the engine does NOT delete the remote file (it could be
  another device's complete copy) — it logs the error instead. A
  changed-during-upload check avoids recording a torn read as synced.
- **Single-flight**: `SyncEngine` mutex + fresh state reload under lock, so
  manual and periodic runs cannot interleave or overwrite each other's
  records.
- **SAF**: persisted grant on picker result, warning if the provider
  refuses persistence, grant released only when no surviving rule uses the
  tree, delete confirmations for servers/rules/log clear, disable-
  encryption confirmation.
- **Encryption scope kept in v1** (owner's wish-list) with confirmation
  and irrecoverable-passphrase warning instead of deferral.
- **UI modernisation** (owner request): adaptive Material 3 shell —
  bottom `NavigationBar` <600 dp, `NavigationRail` 600–839 dp, permanent
  sidebar (`PermanentNavigationDrawer` + account footer) ≥840 dp; teal
  light/dark scheme, edge-to-edge; cards/chips/empty states; FAB + detail
  forms with sticky Save/Cancel bars; test-gated server save; LazyColumn
  lists; logs with All/Errors filter; icons from `material-icons-core`
  only (extended is the 34 MB trap; one custom folder vector).

Second review round after implementation (data-safety reviewer + UI
reviewer), all applied:

- **Shared record list across rules**: one `synced` list is carried through
  the whole run and saved after each rule; per-rule snapshots no longer
  clobber other rules' records/tombstones.
- **Expiry preconditions as a pure function** (`SyncConstraints.expiryDecision`):
  delete only if the run was clean for that file, the remote listing still
  shows the recorded size, no other enabled rule needs the doc, and the
  local size+mtime fingerprint is strictly unchanged (unknown `-1`/missing
  mtime → keep). Failed uploads/conflicts/outputs are protected paths.
- **Rule identity**: editing folder/account/remote/filters/recursive/
  encryption clears that rule's records and releases an unused old folder
  grant; deleting a rule removes its records; records outside the current
  tree/filters are pruned defensively; overlap is re-checked against fresh
  state inside the save IO.
- **Encrypted tombstones** compare remote size like plain ones (changed
  remote re-downloads); `..` traversal segments are dropped.
- **Upload verification** uses structured HEAD outcomes: `Failed` aborts
  the upload record, `Unsupported`/`Encoded` are tolerated, `Size`
  mismatches error without deleting the remote object. Unknown local size
  (`-1`) spools to a temp file for a known Content-Length.
- **PROPFIND** requires HTTP 207 + `<multistatus`; absolute-URL hrefs are
  reduced to their path (raw URI first, then percent-decode); empty
  `<getcontentlength>` is unknown (-1), never 0; self-entry skip is an
  exact path comparison (a child named like the collection is kept);
  hidden files are skipped on both sides.
- **Download fallback**: partial target deleted on copy failure; response
  body always closed; moved-URI derived from the tree if re-list misses it.
- **MKCOL tolerance** (found on the owner's live server, "MKCOL 403"):
  403/409/301/400/404 → PROPFIND existence probe → retry without trailing
  slash → probe again → only then error.
- **UI review fixes**: server test-gate snapshots values before the network
  call and disables fields while busy; logs filter highlight corrected;
  theme `background`/`onBackground`/inverse colours added; re-enabling
  encryption after confirming off requires a new passphrase; non-secret
  form fields + screen/edit state are `rememberSaveable`; root scope for
  saves; ServerCard chips and delete-day presets wrap in `FlowRow`; rail
  and sidebar destinations scroll on short heights; `imePadding()` +
  `adjustResize`; sidebar Logs badge; snackbar status cleared before show;
  FolderForm uses `weight(1f)` scroll + sticky bar; Folders screen
  redirects to Servers when no account exists.

## Architecture (single module `:app`, package `com.webdavsync`)

```
MainActivity ── MaterialTheme (teal light/dark) + enableEdgeToEdge
   └─ ui/App.kt  WebDavSyncApp: adaptive shell + screens
        Home (dashboard, Sync now), Servers (+ServerForm), Folders (+FolderForm),
        Settings, Logs — hoisted state/status/SyncEngine invocation
   ├─ data/Store.kt        DataStore<Preferences> + JSON (kotlinx-serialization):
   │                       profiles, rules, settings, synced-file records, logs (≤200)
   │   data/Models.kt      ServerProfile, FolderRule, AppSettings, enums,
   │                       SyncedFileRecord (size/mtime/remoteSize/tombstone), SyncLogEntry
   ├─ crypto/KeystoreCrypto.kt  Android Keystore AES-GCM for passwords/passphrases
   │   crypto/FileCrypto.kt     pure-JVM WDS3 chunked AES-256-GCM + PBKDF2 (legacy WDS2 decrypt)
   ├─ sync/ExtensionFilter.kt   pure: include/exclude matching
   │   sync/Planner.kt          pure: diff → uploads/downloads/conflicts (+tombstones,
   │                            expected encrypted sizes)
   │   sync/RuleOverlap.kt      pure: save-time overlap validation
   │   sync/PropfindParser.kt   pure linear-tokenizer PROPFIND multistatus parser
   │   sync/WebDavPaths.kt      pure: URL joining/encoding, `.enc` name mapping
   │   sync/SyncConstraints.kt  pure: battery/charging + size+mtime fingerprint + expiry
   │   sync/WebDavClient.kt     OkHttp: PROPFIND(list/test), MKCOL, PUT, HEAD, GET, DELETE
   │   sync/SyncEngine.kt       SAF walk + planner + verified transfers + records + expiry
   ├─ worker/SyncWorker.kt  CoroutineWorker (foreground): battery gate → engine.runAll()
   │   worker/SyncScheduler.kt WorkManager periodic request from AppSettings
   └─ ui/App.kt
```

Persistence without Room (v1): one DataStore, each collection as a JSON
string. Logs capped at 200; synced-file records are one row per tracked
file and are pruned of stale tombstones. Room is the later option if the
record set grows past a few thousand.

## Sync algorithm (per rule)

1. Resolve profile (decrypt password) and SAF tree (`DocumentFile`).
2. `MKCOL` the remote directory only for upload/two-way rules (never for
   download-only — the share may be read-only).
3. List local files (recursive if enabled; hidden files skipped) →
   `relativePath → (size, uri, mtime)`.
4. List remote files (PROPFIND Depth 1 per directory, BFS; failure aborts
   the rule) → `relativePath → size`; for encrypted rules strip `.enc`.
5. `Planner.plan(...)`:
   - UploadOnly: local files absent remotely (filtered).
   - DownloadOnly: remote files absent locally (filtered, tombstones
     suppressed while remote size unchanged).
   - TwoWay: both. Present on both with different size (or guarded
     expected-encrypted-size mismatch) → conflict, logged, never moved.
6. Transfers streaming; encrypted uploads spool to a cache temp file
   (known length). Downloads land in a unique `.wds-part-<8hex>`, are
   size-bounded and verified, then renamed (copy fallback); a target
   appearing mid-download aborts without touching it.
7. Record success in `synced_files` (localUri, ruleId, relativePath,
   localSize, localModified, remoteSize, direction, syncedAt,
   tombstone=false), merged atomically per rule on fresh state.
8. Expiry pass: for records older than N days (N>0) and after a clean run:
   re-check fresh state per file (rule still enabled/unchanged, remote copy
   confirmed, known unchanged size+mtime, recorded URI still the same file,
   no other enabled rule needs the doc); else keep. Deletes mark a
   tombstone. Already-gone docs become tombstones too.
9. Prune tombstones whose remote path is gone and records no longer
   matching the rule; save records; append a log entry with outcome and
   ruleId.

## Scheduling / constraints

- `SyncScheduler.schedule(context, settings)`: unique periodic work
  ("webdav-sync-periodic"), interval 1/4/6/12/24 h (0 = cancel), network
  UNMETERED (Wi-Fi/unmetered) or CONNECTED (any), `requiresCharging` if
  set, `ExistingPeriodicWorkPolicy.UPDATE`, 30 min linear backoff.
- Worker reads the sticky battery intent and pure
  `SyncConstraints.shouldRunNow(...)` BEFORE `setForeground`; if deferred →
  `Result.retry()` (up to two attempts, then failure; next period still
  runs). It then promotes itself with the `dataSync` FGS type (API 29+),
  catching FGS restriction errors, and runs the engine under its mutex.
- "Sync now" (Home hero, top-bar refresh, in-app) enqueues a unique
  one-time foreground WorkManager job with `KEY_MANUAL=true` via
  `SyncViewModel` (bypassing schedule/network/battery gates); busy and the
  completion message survive rotation and process recreation.

## Encryption format (FileCrypto, exact)

Current **WDS3**: `WDS3` magic (4 B) ‖ iterations (uint32 BE) ‖ salt
(16 B) ‖ baseNonce (8 B) ‖ chunks. Chunk i: `uint32BE(cipherLen)` ‖
ciphertext ‖ tag(16 B), nonce = baseNonce ‖ uint32BE(i), AAD = magic ‖
iteration params/header ‖ chunk index/plainLen/isLast. Data chunks 64 KiB,
never empty; terminal chunk plainLen 0, isLast 1. Key =
PBKDF2-HMAC-SHA256(passphrase, salt, 600_000, 256 bit). Remote name =
`<name>.enc`. Legacy **WDS2** (120,000 iterations, 28-byte header,
baseNonce-derived per-chunk nonce) is still decrypted; new files are always
WDS3. `FileCrypto.encryptedSizes(n)` returns both expected on-wire sizes so
existing WDS2 remote files are not flagged as conflicts.

The exact byte layout precedes each chunk; see `FileCrypto.kt` constants and
`FileCryptoTest` for the authoritative format.

## Testing

See `TESTING.md` for the matrix. Released v0.5.1 was verified live at
`af0315e`: 468 total = 467 passed + 1 skipped, 0 failures (live rclone run; 463
non-live + 5 live, the `If-None-Match` precondition test skips on rclone).
v0.5.1 **released 2026-12-28 at `727cb39`** (tag `v0.5.1`; version `0.5.1`/8;
PR #1 merged `f3502ad` CI green; PR #3 deferred). Released v0.5.0 baseline was
419 = 414 non-live + 5 live.

**`feat/verify-contents` merged locally as `8b8c050`** on `f3502ad` (PR #1)
+ `727cb39` (released v0.5.1); documented at `481b425`. On top of `481b425`,
Batch A is merged as `454036b` and Batch B + consolidated fixes as `c0eba36`
(historical snapshot; this tree was released as v0.6.0 at `f4ce09a`):
release-prep main was `15ae7f8` (`454036b` + `c0eba36` + docs, CI green
`52446140010`); version `0.6.0`/9. **Historical tree: 557 tests (552 non-live + 5 live) across 29 suites**; **merged-tree
live-rclone verification passed at `c0eba36`**: **BUILD SUCCESSFUL — 557 total
= 556 passed + 1 skipped, 0 failures, 29 suites** (4/5 `LiveWebDavTest` pass,
1 rclone precondition skip); without live env **552 non-live passed + 5
skipped**, 0 failures/errors;
`lintDebug` + `lintRelease` clean (6 pre-existing hints). **Delta verification
complete: no P0/P1** (only P2 test-coverage notes: no direct cancel inside
`moveLocalToTrash` copy-drain test, `resolveConflicts` success-log listing
diagnostic note not directly tested, pre-existing blank-ETag mtime-unknown
size-only fallback; code correct by inspection); A 3 reviews + B 3 reviews done,
consolidated fixes applied. Deltas: +89 vs v0.5.1 468; +57 vs `481b425` 500:
new `CrossRunResumeTest` 30, `ReplaceFallbackTest` 9, `WeakCompatTest` 17,
`WebDavUrlAndCodecTest` 11→12. Historical merged `8b8c050` live-rclone
verification: **500 total = 499 passed + 1 skipped** (4/5 `LiveWebDavTest`
pass, 1 rclone precondition skip), 0 failures/errors, 26 suites; without live
env 495 passed + 5 skipped; delta verification complete no P0/P1; P2 notes
documented (BASELINE snapshot/diff-bytes semantics + expiry-timer reset,
verifyContents dependency/visible-only/legacy fallback/laundering, local trash
plaintext on device). 29 suites include `CrossRunResumeTest` 30,
`ReplaceFallbackTest` 9, `WeakCompatTest` 17, `VerifyContentsTest` 30,
`HashHardeningTest` 25, `ContentHashTest` 3, 65 MockWebServer
`WebDavClientTest` tests, 56 end-to-end `SyncEngineTest` tests, 38 `TrashTest`,
40 `DownloadResumeTest`, 29 `EncryptedFoldersAndPaddingTest`, 43
`FinalReviewFixesTest`, 23 `PlannerTest`, 12 `WebDavUrlAndCodecTest`, 4
`DownloadCapTest`, and 5 opt-in `LiveWebDavTest` tests against a real rclone
WebDAV server (run in CI). Historical released v0.5.1 suite had 468 tests
(463 non-live + 5 live; +32 vs the 436 docs baseline, +49 vs v0.5.0 419);
hash hardening at `af0315e` had 25 suites with `HashHardeningTest` 25,
`ContentHashTest` 2, `WebDavUrlAndCodecTest` 10.
Gates: `:app:testDebugUnitTest :app:lintDebug :app:lintRelease
:app:assembleDebug :app:assembleDebugAndroidTest` (unsigned release R8
smoke) locally and in CI. On-device
smoke/instrumented tests (SAF grant across reboot, WorkManager/Doze,
Keystore, UI layouts) remain a documented follow-up — the `androidTest`
suite compiles only, no emulator/KVM on this host or CI.

## Build / release

- Local: `. apk-build/env.sh && ./gradlew :app:testDebugUnitTest
  :app:lintDebug :app:assembleDebug $WEBDAV_AAPT2_OVERRIDE --no-daemon`
- CI (`.github/workflows/build-apk.yml`, x86-64, pinned actions + Gradle
  wrapper validation/cache): test + lint + assemble debug + unsigned R8
  release smoke build, uploads debug APK + `SHA256SUMS` + reports; second
  job runs `LiveWebDavTest` against a throwaway rclone WebDAV server.
- Release (`.github/workflows/release.yml`): tag-driven (`vX.Y.Z` must
  match `versionName`), signs with a private keystore from GitHub secrets,
  verifies the certificate is not the debug key, publishes the signed APK
  and `SHA256SUMS` to a GitHub release.
- Fixed debug keystore committed (public `android` credentials), so local
  and CI debug APKs share one signer. Never used for release builds.

## Milestones

1. ✅ Docs, scaffold, build env (adapted from MCQ build scripts).
2. ✅ Independent reviews of requirements/plan; decisions applied.
3. ✅ Pure logic modules + unit tests.
4. ✅ Models + DataStore + KeystoreCrypto.
5. ✅ WebDavClient + SyncEngine (hardened after review).
6. ✅ Worker + scheduler.
7. ✅ Modern Compose UI (adaptive sidebar shell, teal light/dark).
8. ✅ Exhaustive tests (195 in the v0.2.0 suite, incl. live rclone server) + lint + APK.
9. ✅ Git repo on GitHub `npnpatidar/webdav-sync`, push, CI run, APK.
10. ✅ Notification + summary with APK path and SHA-256.
11. ✅ v0.1.0/v0.1.1 releases; consolidated 7-agent review (`REVIEW.md`).
12. ✅ v0.2.0 review fixes (all P0 and most P1 findings), Obiente-inspired UI
    adaptations (health badges, inspector sheet, dashboard, Logs search +
    outcome filters, SyncViewModel/WorkManager manual sync, animations),
    signed release workflow, remote-folder picker, 198 tests.
13. ✅ Second-round independent reviewers on v0.2.0; fix findings; release
    v0.2.0; on-device smoke tests.
14. ✅ v0.3.0: per-folder conditions (schedule/network/charging/notifications), guided add wizard, Folders labels, hidden files, encrypted filenames, Digest auth, pinned certificates, retries/upload recovery, conflict review, theme preference/tokens/reduced motion/previews, version catalog; 215 tests. v0.3.1 explicit conflict resolution.
15. ✅ v0.4.0: opt-in edit and deletion/rename propagation with ETag baselines/conditionals; conditional download replace; keep-both conflict copies.
16. ✅ v0.5.0 (released): trash & retention before destructive deletes, within-run Range-resume downloads, WDS4 padded encryption, `wdsd1-` encrypted folder names, ETag/MOVE hardening, post-upload `stat` baselines, direction-aware one-way deletion propagation, shared stamp-only trash retention, strict If-Match/206/200 validation, instrumented `androidTest` suite compiled in CI, fresh-CI dependency verification metadata; 419 tests (414 non-live + 5 live). Final review round complete with no P0 unfixed; signed release CN verified locally.
17. ✅ Post-v0.5.0 follow-ups on main (`b82a138` + docs `1e4be0a` + `82b255e`; released in v0.5.1 at `727cb39`): remote-edit auto-download/ETag policy, P0 baseline integrity, P1 mid-sync local-edit guard; `82b255e` weak-ETag GET response validation (3 `WebDavClientTest` tests → 439 total = 434 non-live + 5 live).
18. ✅ Hash hardening merged and pushed at `af0315e` on `82b255e` and **released in v0.5.1 on 2026-12-28 at `727cb39`**: `localHash` content baselines (uploads/replace/conflict-copy/downloads; one-time strict-metadata migration; legacy null fallback), replace-download pre-check late conflict, hash-confirmed keep-both restore even with unknown provider metadata, delete-local/expiry hash guards (expiry uses `effectiveBaselineHash = record.localHash ?: migratedLocalHashes[relativePath]` to catch same-run legacy edits while unchanged legacy still expires/deletes), expectedEtag weak-ETag GET response validation, fail-closed Depth-0 stat re-probe for weak/no-ETag replace-upload fallback/delete-remote/KEEP_LOCAL MOVE; 3 initial reviewers + delta verification complete (no P0 open; remaining P1 fixed; P2 documented); 468 tests total (467 passed + 1 skipped with live rclone; 463 passed + 5 skipped without live env); `HashHardeningTest` 25; lint clean; merged-tree live-rclone verification passed at `af0315e`. PR #1 merged `f3502ad` (CI green); PR #3 deferred.
19. ✅ Branch `feat/verify-contents` merged as **`8b8c050`** (on `f3502ad` PR #1 + `727cb39`; docs at `481b425`; included in v0.6.0 release prep): opt-in `verifyContents` (requires propagateEdits; extension-visible local files; detection-only, not identity; UI switch gated/helper/reset/chip only effective; expiry/delete/keep-both remain independently hash-guarded; legacy null/unreadable fallback; migration laundering not fixed), `BASELINE` records for newly seen matching files (one-time hash even verifyContents off; skips unreadable; `syncedAt = now` starts/resets delete-after-sync timer; accepted snapshot semantics — metadata + local hash without proving remote bytes equal local), fail-closed download temp hash and ambiguous PUT recovery requiring captured uploaded-byte digest (missing digest fails closed; next run baselines; spooled pre-PUT digest caveat), remote trash basename privacy under any encrypted rule (token when file names hidden, `<stamp>-<randomHex(8)>` otherwise; local trash plaintext on device), pre-hash cancellation + `ContentHash` per-chunk callback, unreadable legacy not reopened; **500 tests = 499 passed + 1 skipped with live rclone** (4/5 live pass, 1 precondition skip) / **495 non-live passed + 5 live skipped without live env**, 0 failures, 26 suites (+32 vs v0.5.1 468 / +12 since 488 review pass); `lintDebug` + `lintRelease` clean; merged-tree live-rclone verification passed at `8b8c050`; delta verification complete (no P0/P1; P2 notes documented; `REVIEW.md` §12).
20. ✅ **Batch A** — merged as **`454036b`** on `481b425` (included in v0.6.0 release prep): replace-existing copy-promote fallback (move-to-local-trash backup with verified copy fallback requiring known source size + SHA-256 source/copy verification; promote by rename or verified copy with name/size/hash checks; failure deletes only created target, restores backup by rename or verified copy-back under NonCancellable; else old copy stays safely in local trash with name in message; non-atomic crash window documented; unknown-size backup fails closed; local-trash copy fallback hash-verifies before deleting original) and cross-run download resume (strong quoted ETag + known listing size ≥ 0 only; weak/missing ETag/unknown size within-run only; key first 32 hex of SHA-256(`ruleId\nrelativePath\nremotePath`); stable `.wds-part-<key>`/`.wds-resume-<key>`; strict v1 sidecar `v=1`/`size=`/`etag=` base64url strong ETag/`enc=0|1`, ≤1024 bytes, all four required, no plaintext names/content; pair kept on retryable exhaustion/cancellation with >0 wire bytes; deleted on success/412/final 416/malformed/4xx/size/cap/decrypt/hash/target/promote/snapshot/invalid/non-resumable; complete adopted temp promotes without GET; encrypted resumes ciphertext then decrypts; replace-existing participates with snapshot/hash guard; octet-stream extensionless-safe stable names fall back to random non-resumable temp; 7-day expiry, 1-hour orphan sweep; `.wds-part-*`/`.wds-resume-*` reserved local+remote even includeHidden; privacy note unencrypted partial plaintext may persist locally up to 7 days; no upload resume/generic chunking). **3 reviewers found no P0; P1 fixes applied** (children error swallow, remote `.wds-resume-*` reserved, stable temp MIME, backup hash, sidecar strictness, complete temp promote without GET, 128-bit key); consolidated fixes applied; **delta verification complete: no P0/P1** (P2 test-coverage notes only: no direct cancel inside `moveLocalToTrash` copy-drain test, `resolveConflicts` success-log listing diagnostic note not directly tested, pre-existing blank-ETag mtime-unknown size-only fallback; code correct by inspection); merged-tree live-rclone verification passed at `c0eba36` (557 total = 556 passed + 1 skipped, 0 failures, 29 suites; without live env 552 passed + 5 skipped).
21. ✅ **Batch B + consolidated fixes** — merged as **`c0eba36`** on `454036b` (included in v0.6.0 release prep): opt-in `allowWeakServerEtags` (default false, not identity, legacy JSON false, UI switch "Allow weak/missing ETag servers" with warning/subtitle/summary/chip/inspector), default fail-closed with reason + capability hint, `verifyRemoteUnchangedBeforeMutation` Confirmed/Changed/Unconfirmable with definite size/mtime mismatches first/always Changed, compat trash-backed paths with compatibility note, replace-download/keep-both expectedEtag handling (strong always strict/conditional; default weak passed/weak-validated; malformed fail closed default; compat null+note; plain new null; cross-run resume strong-ETag only), once-per-listing diagnostic, `resolveConflicts` notes in failure IOException + success log entry. **3 reviewers + consolidated fixes applied** (design P0/P1 classification + diagnostic fixes); **delta verification complete: no P0/P1** (P2 test-coverage notes only, same three as above; code correct by inspection). Current tree **557 tests = 552 non-live passed + 5 live skipped without live env** / **merged-tree live-rclone 556 passed + 1 skipped**, 0 failures, **29 suites** (+89 vs v0.5.1 468 / +57 vs `481b425` 500: new `CrossRunResumeTest` 30, `ReplaceFallbackTest` 9, `WeakCompatTest` 17, `WebDavUrlAndCodecTest` 11→12); lint debug+release clean (6 pre-existing hints); `REVIEW.md` §13.
22. ⏳ Remaining optional/P2: automatic newer-wins conflict policy (with loser saved to trash/conflict copy), running instrumented tests on a device/KVM emulator, on-device verification of SAF/Keystore/WorkManager/real TLS pinning, PR #3 (Gradle wrapper + 10 deps group) deferred — regenerate metadata before merging if revisited (PR #1 merged `f3502ad`; PR #2 closed/superseded), MockWebServer `takeRequest()` short timeout, release workflow least-privilege split; optional P2 test-coverage additions from delta verification (cancel inside `moveLocalToTrash` copy-drain test, direct `resolveConflicts` success-log listing diagnostic test, blank-ETag mtime-unknown size-only fallback test); copy-promote non-atomic crash window (partial target + backup in trash; manual/next-sync recovery); unencrypted partial plaintext retention up to 7 days; weak-compat residual risks (stat exceptions/timeouts/missing metadata only opted in; trash retention recovery window; stat→MOVE/PUT race; malformed listing ETag treated as no ETag only compat mode); cross-run resume strong-ETag/known-size only (no upload resume); with Verify file contents off local-only same-size/same-mtime edits with remote unchanged not proactively uploaded (destructive paths hash-guarded); legacy migration laundering (verifyContents does not fix it); BASELINE one-time hash cost, `syncedAt` starts/resets expiry timer, snapshot/diff-bytes semantics (same-size create-both/post-recovery differing bytes can be recorded synced; later local deletion with deletion propagation could trash remote copy); verifyContents requires Propagate edits and hashes extension-visible local files only; local `.wds-trash-*` plaintext on device; spooled pre-PUT digest residual caveat; blank-ETag stat fallback size-only when listing mtime unknown, stat residual race, empty quoted ETags rejected strictly, weak server ETag response requirement, expiry skip repeat, backup→promote TOCTOU.


## v0.2.0 architecture and review resolution (2026-12-26)

The v0.2.0 tree rewrites several layers flagged in `REVIEW.md`:

- **WebDAV layer**: `WebDavUrl` validates/normalises base URLs;
  `WebDavClient` implements `RemoteApi`, uses UTF-8 Basic auth, reads
  bodies with an 8 MiB cap, maps HTTP errors (401/403/404/405/409/413/423/
  429+Retry-After/503/507) with actionable messages, never follows
  redirects, requires the self entry on PROPFIND listings, probes before
  accepting MKCOL 405/403 and retries without slash, and returns explicit
  `HeadResult` outcomes. `PropfindParser` is a linear tokenizer tree
  parser (depth/node caps, no entity expansion, propstat-status aware).
- **Crypto**: `FileCrypto` WDS3 (PBKDF2 600k, random base nonce,
  authenticated header, chunked AES-256-GCM) with legacy WDS2 decrypt and
  `PassphrasePolicy`. `KeystoreCrypto` uses versioned blobs
  (`0x01||iv||ct`) with AAD context per secret (`profile:<id>:password`,
  `rule:<id>:passphrase`), legacy fallback and `tryDecrypt`.
- **Data**: `data/StateCodec.kt` pure JSON codec; `Store` exposes
  `stateFlow` and atomic `edit` operations (`updateSynced`,
  `updateRulesAndSynced`, `updateProfiles`, log ops, corrupt backups);
  `AppState` tracks `corruptKeys`, `storeReset`, `lastSeenLogId`;
  `SyncLogEntry` has structured `outcome` and optional `ruleId`.
- **Engine**: `EngineDeps(store: SyncStore, fs: LocalFs, remotes:
  RemoteFactory, secrets: SecretCrypto, clock: EngineClock)` with
  production `SafLocalFs`/`WebDavClient` wiring and in-memory test fakes.
  `runAll()` reloads fresh state per rule, merges records atomically,
  guards against mid-run rule edits/deletes/disable, validates expiry
  preconditions against fresh state right before each delete, uses unique
  temp files, verifies sizes/HEAD, and logs `ruleId` + outcome. Legacy
  WDS2 files remain supported on download/decrypt/planner expected sizes.
- **Worker**: `SyncWorker` declares `dataSync` FGS type guarded by API
  level, checks battery before `setForeground`, catches FGS restriction
  errors, logs cancellation, uses testable `WorkerDecision`, and supports
  `KEY_MANUAL` runs started by `SyncViewModel` via unique one-time work.
- **UI**: `SyncViewModel`; `SyncPresentation` pure health/log helpers;
  folder inspector bottom sheet (Overview/Activity/Rules); Logs search,
  counted outcome chips and expandable cards; Home dashboard headline +
  "Needs attention" card; adaptive launcher icon/themes; `FLAG_SECURE`;
  accessibility semantics fixes; animations (keyed list items, log
  expand).
- **Obiente/native inspiration**: AGPL-3.0 reference used only for
  patterns/pure-model ideas (no code copied): health badge, read-only
  inspector, dashboard summary, Logs activity upgrades, state/motion
  touches. Heavier ideas (guided wizard, conflict resolution UI, token
  extraction, reduced-motion provider) are deferred; destructive and
  swipe-to-delete patterns were rejected. Details in the task handoff.

Second-round reviewers (security/crypto, engine/data, UI/accessibility,
build/CI/tests/docs) are re-run on this tree; findings are logged in
`REVIEW.md` §7 with resolution status.

## v0.5.0 architecture and delivery notes (2026-12-26)

v0.4.0 added ETag baselines (`DAV:getetag`), conditional `PUT`/`DELETE`/
`GET If-Match` (412 stops safely), opt-in edit/deletion propagation, explicit
conflict resolution (v0.3.1), keep-both conflict copies and conditional
download replacement with backup/restore. v0.5.0 builds on that:

- **Trash & retention (SyncEngine)**: destructive operations (conflict
  resolution, deletion propagation, no-ETag replace upload, replace-download,
  remote edit propagated to phone) move the old copy to hidden trash first —
  remote `<ruleRoot>/.wds-trash/<UTC stamp>-<name>` via WebDAV `MOVE`
  (`Destination` absolute URL, `Overwrite: F`, optional `If-Match`, only
  201/204 success, never retried; 412/409 fail safely), local
  `.wds-trash-<UTC stamp>-<name>` sibling (rename, or verified
  copy-then-delete fallback; unknown source size refuses copy fallback).
  Failures leave original + record untouched and log an error. With a usable
  ETag, a propagated server edit replaces in place via conditional `PUT
  If-Match` instead of trash. Per-rule `trashRetentionDays` (default 30,
  0 = keep forever) controls bounded, failure-tolerant sweeps run during sync
  after record merge: only entries carrying a valid UTC stamp are swept (no
  mtime fallback; arbitrary non-engine files in `.wds-trash*` untouched),
  shared trash locations (same local tree or same profile account +
  normalized remote root) use the maximum days across enabled sibling rules
  and any 0 disables sweeping there; download-only rules never sweep remote
  trash. Historically v0.5.0 hid trash basenames only when file-name hiding
  was on; `8b8c050` (see section below) hides remote
  trash basenames for any encrypted rule. Reserved names
  (`.wds-trash*`, `.wds-part-*`, `.wds-old-*`, exact local `.wds-trash`; Batch A
  later adds `.wds-resume-*`) are never synced even with hidden files on. Delete-after-sync expiry still
  deletes local files directly (after its guards) and is intentionally not
  trashed.
- **Within-run Range-resume downloads**: `WebDavClient.openGetRange` sends
  `Range: bytes=<offset>-`, `If-Range` and `If-Match`; returns `Full` (200),
  `Partial` (206 with validated `Content-Range`/ETag), `PreconditionFailed`
  (412) or `Unsatisfiable` (416, parsed total). Only strong quoted ETags are
  resume validators; weak/missing ETags restart from zero. Conditional 206
  requires a present response ETag strongly matching every sent validator;
  conditional 200 requires a present matching ETag; `If-Match` rejects
  wildcard `*`, whitespace/control and malformed values client-side.
  `SyncEngine` downloads raw wire bytes into one `.wds-part-*` temp across up
  to `MAX_DOWNLOAD_ATTEMPTS = 4` attempts (retryable network/408/429/5xx with
  clamped `Retry-After`), validates 206 start/end/total and ETag, restarts
  once on 200/416/provider append-ignore, enforces per-attempt and overall
  caps (listing size / exactly-8-GiB boundary / 512 MiB unknown), supports
  providers reporting temp size `-1` via bounded counted bytes, and for
  encrypted files decrypts the complete ciphertext temp into a second plain
  temp, cleaning both on success/failure/cancellation (including
  provider-renamed temps). Resume does not persist across runs (superseded by
  Batch A cross-run resume below).
  Replace-existing downloads require provider rename support (old file moved
  to local trash, temp renamed in; copy-promote fallback intentionally not
  implemented, clear error keeps previous file) — superseded by Batch A
  copy-promote fallback below.
- **WDS4 padded encryption**: `FileCrypto` supports `WDS4` (32-byte header,
  same magic/params layout as WDS3 but no length in header): payload is
  `uint64BE(plainLength) || plaintext || zero padding` to
  `paddedPlainSize` = 4 KiB buckets of the real length (0 → 0), so ciphertext
  length is deterministic yet only bucket-rounded; length is encrypted and
  authenticated, validated against `0..MAX_PLAIN_SIZE` (8 GiB − 8 MiB,
  keeping WDS4 ciphertext under the 8 GiB download cap). Unknown local size
  falls back to WDS3; legacy WDS3/WDS2 decrypt unchanged and all three
  expected sizes are accepted when padding is on. Rule flag
  `padEncryptedSizes` is in identity/codec/UI.
- **Encrypted folder names**: `EncryptedNames` adds `wdsd1-` tokens using a
  separate key (`PBKDF2(passphrase, "webdav-sync-dirname-v1", 600k)`), not
  interchangeable with `wds1-` file tokens. `SyncEngine` maps logical
  subdirectories below the plaintext rule root to tokens (or reuses legacy
  plaintext dirs discovered in listings), lists remote trees decoding tokens
  to logical paths while retaining raw paths for uploads/deletes/trash;
  wrong/invalid tokens fail loudly, duplicate logical names fail listing.
  Folder-token validation covers only directories needed by visible planned
  uploads/replacements/two-way conflict copies; a too-long planned upload
  fails before MKCOL/PUT while unrelated/excluded long local folders do not
  fail the run. Rule flag `encryptFolderNames` is in identity/codec/UI. All
  devices need the updated app + same passphrase; the rule root stays
  visible.
- **ETag/MOVE baselines & hardening**: `WebDavClient.stat` (Depth-0 PROPFIND)
  returns `RemoteStat(size, lastModified, etag)` best-effort; upload,
  replace-upload and conflict-copy records store post-upload baselines when
  available (null baseline otherwise until next listing merge). Changed
  remote ETag vs record baseline turns propagation/replace into conflicts
  instead of destructive actions in v0.5.0 (the edit-propagation part is
  superseded by the post-v0.5.0 follow-up below; deletion propagation still
  blocks on changed ETag). Weak/malformed ETags are filtered to null
  for all conditional PUT/GET/MOVE/DELETE paths (replace-upload falls back to
  trash+create, replace-download fresh GET, MOVE without If-Match,
  resolveConflicts same). One-way deletion propagation is direction-aware:
  upload-only local deletion moves remote to trash and deleted remote is
  re-uploaded from local; download-only remote deletion moves local to trash
  and local deletion never mutates remote/no `.wds-trash` MKCOL; two-way
  unchanged. Keep-both copies only for two-way rules. Cancellation checks in
  every transfer/delete/conflict loop persist completed records/removals
  under `NonCancellable` before rethrow and merge before sweeps.
  `resolveConflicts` takes the mutex non-blocking (fail fast if busy),
  KEEP_REMOTE works without profile/password, KEEP_LOCAL reports clear
  unreadable-secret errors, identity is rechecked before record removal.
  MOVE only accepts 201/204 and is never retried; trash sweeps never fail
  sync; `ensureCollection` preserves segment whitespace.
- **Instrumented suite & CI**: `app/src/androidTest/` has
  `KeystoreCryptoInstrumentedTest`, `StoreInstrumentedTest` and
  `MainActivitySmokeTest` (safe on populated devices: Keystore tests never
  delete a pre-existing production alias; Store tests skip when app data
  exists and restore state); CI runs `:app:assembleDebugAndroidTest` (compile
  check only). Dependency verification metadata covers all configurations
  including androidTest artifacts; fresh CI cache builds pass. `androidTest`
  is not executed on the build host/CI (no device/KVM).
- **Final review round (completed)**: three independent reviewers
  (design/domain+security, implementation/integration, tests/build/CI) on
  `8d2e96c`; all findings fixed in `5dad38c`–`a9e9a61`, no P0 left unfixed
  (see `REVIEW.md` §9). Signed `assembleRelease` locally verified with
  private keystore; `apksigner` shows V3 signer DN
  `CN=WebDAV Sync, OU=Release, O=npnpatidar, L=India, ST=India, C=IN`,
  SHA-256 `b56f9df1b3e937f40c8194752ef3f06732666c7a6bb9a43b85595a5ad3aa948d`.
- **Remaining optional/P2 work**: automatic newer-wins conflict policy (must
  still save the loser safely), running androidTest on device/KVM, real
  device verification (SAF/Keystore/WorkManager/TLS pinning), PR #3 deferred
  (#2 closed/superseded; PR #1 merged as `f3502ad`; regenerate metadata
  before merging), MockWebServer `takeRequest()` short timeout,
  release workflow least-privilege split; replace-existing downloads require
  provider rename support (historical; superseded by Batch A copy-promote
  fallback below); post-upload `stat` unavailable leaves baseline
  unknown until next listing merge. `v0.4.0` tag has no GitHub release
  (leave tag alone).

### Post-v0.5.0 follow-up — edit-propagation ETag policy and safety fixes (historical; released in v0.5.1 at `727cb39`, 2026-12-28)

Merged follow-up `b82a138` (on released v0.5.0 commit `4649bfe`;
subsequently `82b255e`; see the content-hash/weak-ETag section below; **v0.5.1
released 2026-12-28 at `727cb39`**) changes the `Propagate edits` ETag policy plus safety
fixes:

- A baseline ETag mismatch (only when both baseline and listing ETags are
  non-empty) is folded into `remoteChanged` alongside size/mtime instead of
  immediately becoming a conflict.
- Two-way and download-only rules auto-download a remote-only edit
  (`replaceDownloads`) when local is provably unchanged (known local size
  ≥ 0, both local mtimes > 0, same size+mtime): conditional GET with strong
  ETag, strict response ETag validation, verified temp, old local moved to
  `.wds-trash-*`, record baseline updated. Weak/missing ETag still
  auto-downloads remote size/mtime edits via a fresh GET without
  `If-Match`/`If-Range`; mid-download remote changes rely on response
  ETag/size validation and local snapshot protection, not `If-Match`.
- Both-sides-changed still conflicts (keep-both copies unchanged);
  upload-only remote-only edits still conflict; download-only local-only
  edits stay conflicts and upload-only local-only edits still upload;
  unknown local size, unknown/0 local mtime, or local change stays a
  conservative conflict.
- Deletion propagation is unchanged: a changed remote ETag still blocks
  `deleteRemotes`/remote delete propagation.
- P0 baseline integrity: failed/conflicted paths (upload/download/replace
  failures, `deleteRemotes`/`deleteLocals` failures, conflict paths,
  unresolved conflict-copy failures) keep their previous remote ETag/mtime
  baseline; `mergeRuleRecords` refreshes baselines only for non-protected
  existing records while fresh successful transfer records store new
  baselines. Failed auto-downloads retry next run, both-changed conflicts
  persist across runs instead of becoming overwrites, and failed downloads
  after local deletion retry instead of becoming remote deletion.
- P1 mid-sync local-edit safety: before a replace download (`replaceDownloads`
  or keep-both canonical restore) backs up/promotes, it requires known local
  snapshot metadata (size ≥ 0, mtime > 0) and re-checks the local target
  against the planned snapshot (size and mtime); unknown/unconfirmable
  metadata aborts before backup with "cannot confirm local file unchanged
  during download, kept existing", disappeared/changed target aborts with
  error; keeps the existing local file, creates no backup/trash, cleans temp,
  and leaves the record baseline unchanged (protected). Applies to keep-both
  canonical restores on providers with unknown local metadata.
- Known P2 limitations (historical v0.5.1 stage): coarse/same-size/same-mtime local edits with equal
  known size+mtime can still look unchanged (old local copy stays in local
  `.wds-trash-*` when replaced); weak/missing ETag auto-download uses a fresh
  GET without `If-Match`, so mid-download remote changes rely on response
  ETag/size validation and local snapshot protection rather than conditional
  GET; narrow backup→promote TOCTOU remains possible after the pre-backup
  snapshot check. `8b8c050` (§ below) adds opt-in content
  verification for visible local files (requires Propagate edits), BASELINE
  records, fail-closed download/PUT hashes, and trash basename privacy.
- Tests (historical `b82a138` stage; released v0.5.1 total was 468 — see below; merged `8b8c050` is 500 — see verify-contents section):
  436 total (431 non-live + 5 live; without live env 431 passed +
  5 skipped, 0 failures); +17 tests vs v0.5.0 (`FinalReviewFixesTest` 28→42,
  `PlannerTest` 20→23), changed-ETag tests updated in `TrashTest` (38) and
  `EncryptedFoldersAndPaddingTest` (29); includes
  `keepBothCanonicalRestoreAbortsWhenLocalSnapshotMetadataUnknown` (unknown
  size/mtime; superseded by hash-confirmation tests in the section below) and
  `sameSizeMtimeOnlyLocalEditDuringReplaceDownloadAbortsSafely`; author
  reports `lintDebug` + `lintRelease` clean. Delta review complete
  (`REVIEW.md` §10).

### Content-hash and weak-ETag hardening (historical; merged at `af0315e`, released in v0.5.1 at `727cb39`)

Hash hardening merged into main at `af0315e` on `82b255e` (3 initial
reviewers + delta safety verification complete: no P0 open, P1s fixed, P2
documented; **v0.5.1 released 2026-12-28 at `727cb39`**; CI green
`52070898662` at `880aa32`; PR #1 merged `f3502ad`, PR #3 deferred) adds:

- `SyncedFileRecord.localHash: String?` = SHA-256 hex of local plaintext at
  sync; stored on uploads (hash of bytes actually uploaded during
  spool/encryption/streaming), replace uploads, conflict-copy uploads,
  downloads (verified plaintext temp), replace downloads, keep-both canonical
  downloads. One-time migration hashes legacy non-tombstone records only when
  recorded size+mtime strictly match current local (never overwrites non-null;
  migrated hash used same run); legacy null-hash records keep metadata
  fallback until migrated/transferred.
- Replace-download pre-check compares current local hash against record/migrated
  hash; mismatch/unreadable → late conflict preserving both files, no
  overwrite/trash, baseline retained (keep-both applies if enabled; repeats
  otherwise). Legacy null-hash first replace allowed by metadata with runtime
  hash snapshot. `downloadFile` replace guard hash match confirms content even
  with unknown provider metadata (keep-both canonical restore succeeds), hash
  mismatch/unreadable aborts; without hash strict metadata guard remains.
- Delete-local propagation: baseline hash mismatch/unreadable keeps local,
  removes stale record, logs skip; next sync two-way/upload-only uploads local
  to restore remote; download-only leaves local untouched without remote
  mutation. Delete-after-sync expiry hash-guarded using
  `effectiveBaselineHash = record.localHash ?: migratedLocalHashes[relativePath]`:
  legacy null-hash expired records edited same run after start-of-run
  migration are kept (file+record, no tombstone/deletion, content-changed
  log); unchanged legacy still expires/deletes; edited/unreadable kept with
  record, skip logged, may repeat; legacy null with no migrated hash keeps
  metadata-only expiry.
- Weak/missing ETag response validation: replace downloads and keep-both
  canonical restore pass listing ETag as `expectedEtag` to GET; real client
  requires compatible 200/206 response ETag (strong exact; weak RFC 9110
  §8.8.3.2 weak comparison; missing/mismatch/malformed fails safely; plain new
  downloads pass null). Malformed listing ETag on replace fails closed.
- Pre-mutation Depth-0 `stat` re-probe for weak/no-ETag replace-upload fallback
  (trash old + create-only PUT), delete-remote MOVE, and `resolveConflicts`
  KEEP_LOCAL MOVE: fail closed (no MOVE/PUT/trash) on null stat, malformed
  expected ETag, missing/incompatible ETag from stat, unknown/mismatched size,
  or known missing/mismatched mtime; strong-ETag paths keep `If-Match`; residual
  non-atomic race remains and servers without working stat fail these paths
  safely.
- Remaining limitations (historical v0.5.1; superseded by `8b8c050` verify-contents section below): local-only same-size/same-mtime edits with remote
  unchanged were invisible to planner by default (destructive paths
  hash-guarded; not proactively uploaded until metadata/remote change/transfer;
  opt-in verifyContents + propagateEdits now detects extension-visible local
  edits at hashing cost); legacy migration
  launder; download-temp hash failure and ambiguous PUT recovery could record
  null hash (now fail-closed: missing digest errors and next run baselines;
  spooled pre-PUT digest caveat remains); blank-ETag stat fallback size-only when
  listing mtime unknown; stat re-probe non-atomic residual race; empty quoted
  ETags rejected strictly; weak/no-ETag weak server ETag response requirement;
  migration only on known unchanged size+mtime/legacy null fallback; expiry
  keep-skip may repeat; narrow backup→promote TOCTOU.
- Tests (historical v0.5.1 stage): 468 total (463 non-live + 5 live; without live env 463 passed +
  5 skipped, 0 failures) across 25 suites; +32 vs 436 docs baseline / +29 vs
  `82b255e` (main `82b255e` itself had 439 tests = +3 `WebDavClientTest` from
  weak-ETag validation); +49 vs v0.5.0 419. New `HashHardeningTest` 25
  (including `expiryUsesMigratedHashToCatchSameRunEditAndStillDeletesUnchangedLegacy`),
  `ContentHashTest` 2; `FinalReviewFixesTest` 43, `WebDavClientTest` 65,
  `WebDavUrlAndCodecTest` 10, `PlannerTest` 23, `TrashTest` 38,
  `EncryptedFoldersAndPaddingTest` 29. `lintDebug` + `lintRelease` clean;
  merged-tree live-rclone verification at `af0315e`: BUILD SUCCESSFUL, 468
  total = 467 passed + 1 skipped, 0 failures (4/5 live pass, 1 rclone
  precondition skip); without live env 463 passed + 5 skipped. Delta
  verification complete; merged at `af0315e` (`REVIEW.md` §11).

### Verify contents, BASELINE records, fail-closed hashes and trash privacy (historical; merged locally at `8b8c050`, docs at `481b425`)

`feat/verify-contents` merged locally as **`8b8c050`** on top of `f3502ad`
(PR #1) and `727cb39` (released v0.5.1); docs at `481b425`. At that historical
stage version was `0.5.1`/8; these changes are now included in **v0.6.0
release prep** (2026-12-29); later Batch A/B are in the section below. Adds:

- **Opt-in `FolderRule.verifyContents`** (default false; detection-only; NOT
  in `RuleIdentity`; `StateCodec` legacy default false / round-trip true):
  UI switch **Verify file contents** disabled with helper "Requires Propagate
  edits", resets when propagation is off, saved as `verifyContents &&
  propagateEdits`; chip/summary/inspector only when effective. Engine hashes
  only extension-visible local files each sync when `verifyContents &&
  propagateEdits`; `Planner` extends `localChanged` only when both record and
  current hashes are non-null: two-way/upload-only → `replaceUploads`,
  download-only → conflict, both changed → conflict; legacy null/unreadable
  metadata fallback. Hash read failure/null metadata fallback; expiry/delete/
  keep-both guards remain independently hash-guarded. Cost: reads/hashes
  visible local files each sync (battery/IO). Limitation: legacy migration
  still launders pre-existing same-size+mtime edits on first run; requires
  Propagate edits.
- **`BASELINE` records**: `SyncedFileRecord(direction = "BASELINE")` created
  for both-present, previously unrecorded, visible, in-sync paths (no planned
  action, no conflict/protected) using precomputed verify hash or one-time
  SHA-256 (skips unreadable). One-time hash cost even with verifyContents off.
  Closes ambiguous-PUT recovery one-shot (next run baselines instead of silent
  no-op) and pre-existing "created both sides same path/size never baselined"
  gap; baseline records trigger normal hash/ETag/expiry guards thereafter;
  `syncedAt = now` starts/resets delete-after-sync expiry timer for previously
  untracked matching files. Accepted P2 semantics: snapshots local/remote
  metadata + local hash without proving remote bytes equal local — a same-size
  create-both or post-ambiguous-recovery pair with differing bytes can be
  recorded as synced (later local deletion with deletion propagation could
  move the remote copy to trash).
- **Fail-closed null-hash handling**: download temp hash failure aborts before
  backup/promote (`cannot verify content hash of downloaded <name>`), temp
  cleaned, old local/baseline preserved, no record. Ambiguous PUT recovery
  accepted only with captured uploaded-byte digest (from spool/encryption/
  RequestBody after full copy); missing digest throws `cannot confirm uploaded
  content hash after recovery: <name>` — next run creates `BASELINE`; no
  post-PUT live re-read. Residual caveat: spooled digest computed before PUT,
  so recovery can still accept a pre-existing same-size object if request
  never sent (digest present); recovery flow documented.
- **Trash privacy**: remote `.wds-trash/` basename hidden for ANY encrypted
  rule: `<stamp>-<token>` when `encryptFilenames` on; `<stamp>-<randomHex(8)>`
  (16 hex chars) for content-only or folder-name-only encryption; plaintext
  rules keep `<stamp>-<basename>`. Collision suffix/retention stamp parsing
  unchanged. Local `.wds-trash-<UTC>-<name>` siblings remain plaintext on
  device (documented local-only). This supersedes the historical v0.5.0 note
  above ("encrypted rules hide trash basenames" only when file-name hiding
  was on).
- **Cancellation/robustness**: pre-hash loop `ensureActive` per file;
  `ContentHash.sha256` optional per-chunk callback; unreadable legacy records
  not re-opened during migration.
- Tests (historical `8b8c050` stage): **500 total = 499 passed + 1 skipped** with live rclone
  (4/5 `LiveWebDavTest` pass, 1 precondition skip), 0 failures/errors across
  **26 suites**; merged-tree live-rclone verification passed at `8b8c050`;
  without live env **495 non-live passed + 5 live skipped**, 0 failures. `VerifyContentsTest` 30 (was 19 at 488 review pass),
  `ContentHashTest` 3 (was 2), `WebDavUrlAndCodecTest` 11 (was 10),
  `SyncEngineTest` 56, other suites unchanged from v0.5.1 468. +32 vs v0.5.1
  468 (new `VerifyContentsTest` 30, `ContentHashTest` 2→3,
  `WebDavUrlAndCodecTest` 10→11); +12 since the 488 review pass
  (`VerifyContentsTest` 19→30, `WebDavUrlAndCodecTest` 10→11). `lintDebug` +
  `lintRelease` clean. Delta verification complete: **no P0/P1**; remaining
  P2 notes above and in `REVIEW.md` §12.
- Remaining limitations: verifyContents requires Propagate edits, hashes only
  extension-visible local files, costs a read/hash of each visible local file
  every sync, does not affect expiry/delete/keep-both guards (always
  hash-guarded), legacy null/unreadable hashes fall back to metadata; legacy
  migration laundering of pre-existing same-size+mtime edits is not fixed;
  BASELINE one-time hash cost even with verifyContents off, `syncedAt = now`
  starts/resets delete-after-sync timer, unreadable local skipped, and
  snapshot/diff-bytes semantics accepted (same-size create-both/post-recovery
  differing bytes can be recorded synced; later local deletion with deletion
  propagation could trash remote copy); ambiguous PUT recovery spooled pre-PUT
  digest caveat; local `.wds-trash-*` siblings remain plaintext on device;
  earlier v0.5.1 P2s remain unless superseded (blank-ETag stat fallback
  size-only when listing mtime unknown, stat residual race, strict empty
  quoted ETags, weak server ETag response requirement, expiry skip repeat,
  backup→promote TOCTOU; replace rename support and no cross-run resume are
  superseded by Batch A below; no newer-wins policy). Delta verification
  complete: no P0/P1.

### Batch A/B — replace copy-promote fallback, cross-run download resume, weak/missing ETag compatibility (merged locally as `454036b` + `c0eba36` on `481b425`; 2026-12-29)

- **Batch A (`454036b`, merged from local branch `feat/resume-fallback`) — replace-existing
  copy-promote fallback**: backup of existing local via move-to-local-trash
  with verified copy fallback (source size known; source/copy SHA-256 verified
  before deleting original; unknown-size backup still fails closed); promote
  temp via normal rename or verified copy into `baseName` (name/size/hash
  checks); failure deletes only created target and restores backup (rename or
  verified copy-back), else old stays safely in local trash with name in
  message; cancellation during restore runs under `NonCancellable`; non-atomic
  crash window documented (kill mid-copy can leave partial target + backup in
  trash; next sync handles/recover manually). Local trash copy fallback now
  hash-verifies source/copy before deleting original.
- **Batch A — cross-run download resume**: eligible only with strong quoted
  ETag + known listing size ≥ 0 (weak/missing ETag or unknown size stays
  within-run only, no sidecar); key = first 32 hex (128-bit) of
  SHA-256(`ruleId\nrelativePath\nremotePath`); stable hidden files
  `.wds-part-<key>` + `.wds-resume-<key>` in target folder; sidecar strict v1
  format `v=1`, `size=`, `etag=` (base64url strong ETag), `enc=0|1`; ≤1024
  bytes; all four required; corrupt/invalid/version mismatch/enc mismatch/
  size/etag mismatch/temp missing/size ≤0 or >expected/either mtime ≤0/stale
  >7 days → pair deleted and fresh start. No plaintext names/content in
  sidecar; local metadata size/encoded ETag/enc flag visible locally;
  unencrypted partial plaintext may persist locally up to 7 days after
  cancellation/network failure (privacy note). Pair kept on retryable
  network/read exhaustion and `CancellationException` when >0 wire bytes;
  deleted on success, 412, final 416, malformed/4xx, size/cap mismatch,
  decrypt/hash failure, target race/promote/snapshot failure, invalid sidecar,
  non-resumable. Complete adopted temp (`size == expected`) promotes directly
  next run without GET (no 416 re-download); encrypted resumes ciphertext then
  decrypts; replace-existing downloads participate with snapshot/hash guard;
  stable temp/sidecar creation uses octet-stream extensionless-safe names and
  falls back to random non-resumable temp if provider renames/rejects. 7-day
  pair expiry (either temp or sidecar mtime ≤0 treated stale), 1-hour orphan
  temp/sidecar sweep; `.wds-part-*`/`.wds-resume-*` reserved local AND remote
  (ignored even includeHidden; old orphan/expired files deleted by local
  sweep). No upload resume/generic chunking (still plain PUT only).
- **Batch B (`c0eba36` on `454036b`, merged from `feat/weak-compat`) — weak/missing ETag
  compatibility + diagnostics + review fixes**: `allowWeakServerEtags` (default
  false, not `RuleIdentity`, legacy JSON default false, UI switch "Allow
  weak/missing ETag servers" with warning/subtitle/summary/chip/inspector).
  Default fail-closed unchanged: `verifyRemoteUnchangedBeforeMutation` returns
  Confirmed/Changed/Unconfirmable; definite size/mtime mismatches evaluated
  FIRST and always Changed (weak/matching/malformed/missing ETag never masks
  definite change; weak ETag match never overrides explicit size/mtime mismatch
  default or weak mode); Changed always aborts replaceUploads no-strong-ETag
  fallback, deleteRemotes, resolveConflicts KEEP_LOCAL (no MOVE/PUT/trash,
  record/remote preserved). Unconfirmable (null stat/stat exception/unknown
  size/missing mtime/missing or malformed stat ETag/malformed expected ETag)
  fails closed by default with reason + capability hint ("enable 'Allow
  weak/missing ETag servers' …"); with flag on proceeds through existing
  trash-backed paths (remote MOVE/create; old copies in trash subject to trash
  retention default 30/0 forever) and logs compatibility note with reason
  (`weak-server compatibility used for <action> on <path> (<reason>)`).
  Replace downloads + keep-both canonical restore expected ETag: strong
  listing ETag always passed/strong-validated + If-Match/If-Range in both
  modes; default weak listing ETag passed as expectedEtag and weak-validated
  per RFC 9110; missing listing ETag already null; malformed listing ETag
  fails closed before GET in default mode; with flag on
  weak/missing/malformed/unusable listing ETag passes `expectedEtag = null`
  with compat note (local snapshot/hash guard, verified temp, local trash
  backup still active). Plain new downloads always expectedEtag null. Cross-run
  resume remains strong-ETag only even with compat flag on. Diagnostics:
  once-per-listing note when files exist, propagation enabled, compat off, and
  any listing ETag is weak/missing/unusable ("server returns
  weak/missing/unusable ETags; replace/delete propagation … may stop safely
  until 'Allow weak/missing ETag servers' is enabled"); resolveConflicts
  surfaces listing diagnostic notes and compat notes in failure IOException +
  logs success compat note as success log entry. Compat residual risks: stat
  exceptions/timeouts or missing metadata proceed only when opted in; trash
  retention window limits recovery of replaced/deleted copies; stat→MOVE/PUT
  non-atomic race remains; malformed listing ETag treated as no ETag only in
  compat mode; trash-backed paths still preserve old copies in trash.
- **Reviews/tests:** Batch A 3 reviewers (no P0; P1 fixes: children error
  swallow, remote `.wds-resume-*` reserved, stable temp MIME, backup hash,
  sidecar strictness, complete temp, 128-bit key) + Batch B 3 reviewers
  (design P0/P1 classification fixed, diagnostic fixes); consolidated fixes
  applied; **delta verification complete: no P0/P1** (only P2 test-coverage
  notes: no direct cancel inside `moveLocalToTrash` copy-drain test,
  `resolveConflicts` success-log listing diagnostic note not directly tested,
  pre-existing blank-ETag mtime-unknown size-only fallback; code correct by
  inspection). **Merged-tree live-rclone verification passed at `c0eba36`**:
  **557 total = 556 passed + 1 skipped, 0 failures, 29 suites** (4/5
  `LiveWebDavTest` pass, 1 rclone precondition skip); without live env **557
  total = 552 non-live passed + 5 `LiveWebDavTest` skipped**, 0 failures/errors
  across **29 suites** (XML verified: `CrossRunResumeTest` 30,
  `ReplaceFallbackTest` 9, `WeakCompatTest` 17, `WebDavUrlAndCodecTest` 12,
  `ContentHashTest` 3, `VerifyContentsTest` 30); +89 vs v0.5.1 468 / +57 vs
  `481b425` 500. Lint debug+release clean (6 pre-existing hints). **Main/origin
  HEAD `15ae7f8`** (`454036b` + `c0eba36` + docs, pushed, CI green
  `52446140010`); release-prep docs were then committed and **v0.6.0 was
  released at `f4ce09a`** (tag `v0.6.0`); version **`0.6.0`/9**. Reviews:
  `REVIEW.md` §13. Historical note: this v0.6.0 section predates v0.7; current local main is v0.7 Phase 4 at `5b1729a` (see living plan above).

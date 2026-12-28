# Handoff — WebDAV Sync (detailed)

Last updated: 2026-12-28 (IST)

This document is a complete onboarding brief for the next session/agent. It replaces prior context; the repo is the source of truth for code, tests and docs.

---

## 1. Current status at a glance

- **Repo:** `/home/naresh/repo/webdav-sync`
- **Branch:** `feature/v1-webdav-sync` tracking `origin/main`; **`v0.5.1` released 2026-12-28 at `727cb39`** (tag `v0.5.1`; version `0.5.1`/8). **Main local HEAD is `8b8c050`** (`feat: add opt-in content verification, baseline records and trash name privacy`, merged locally on `f3502ad` PR #1 + `727cb39`); docs are dirty on top, pending commit/push/CI (supervisor). **PR #3** (Gradle wrapper + 10 deps) **deferred**; next release **v0.5.2 pending owner**. Post-v0.5.0 commits: `af0315e` hash hardening + weak-ETag safeguards, `82b255e` weak-ETag GET validation, `1e4be0a` docs, `b82a138` remote-edit follow-up, `4649bfe` released v0.5.0.
- **At time of writing HEAD:** `8b8c050` (local commit; not yet pushed; docs pending commit; push/CI pending supervisor). v0.5.1 is released; `feat/verify-contents` is merged locally in `8b8c050`; docs describe v0.5.1 history plus the merged `[Unreleased]` delta (`CHANGELOG.md`, `REVIEW.md` §12, `PLAN.md`).
- **Merged feature commit:** `8b8c050` adds opt-in `verifyContents` (requires Propagate edits; extension-visible local files), `BASELINE` records, fail-closed download/PUT hash handling, remote trash basename privacy under any encrypted rule (local `.wds-trash-*` stays plaintext on device), and cancellation/robustness fixes. Version remains `0.5.1`/8; next release **v0.5.2 pending owner**.
- **App version in Gradle:** `versionCode = 8`, `versionName = "0.5.1"` (v0.5.1 tag matches `0.5.1`; released at `727cb39`)
- **Tests:** merged tree at `8b8c050`: **500 total = 499 passed + 1 skipped** with live rclone (4/5 `LiveWebDavTest` pass; 1 rclone precondition skip), 0 failures/errors across **26 suites**; merged-tree `:app:testDebugUnitTest :app:lintDebug :app:lintRelease :app:assembleDebug :app:assembleDebugAndroidTest --rerun-tasks` with `WEBDAV_TEST_URL`/`USER`/`PASSWORD` against rclone was **BUILD SUCCESSFUL**; `lintDebug` + `lintRelease` clean. Without live env: **500 total = 495 non-live passed + 5 `LiveWebDavTest` skipped**, 0 failures/errors. +32 vs v0.5.1 468: new `VerifyContentsTest` 30, `ContentHashTest` 2→3, `WebDavUrlAndCodecTest` 10→11; +12 since the 488 review pass (`VerifyContentsTest` 19→30, `WebDavUrlAndCodecTest` 10→11). **Delta verification complete: no P0/P1**; P2 notes documented below. Released v0.5.1 historical live-rclone verification at `af0315e` (main `app/build/test-results`): **BUILD SUCCESSFUL — 468 total = 467 passed + 1 skipped, 0 failures/errors** across 25 suites; without live env 463 passed + 5 skipped. Released v0.5.0 local verification at `a9e9a61` with live rclone: **419 total = 418 passed + 1 skipped, 0 failures/errors** (414 non-live pass + 4/5 live pass; without live env 414 pass + 5 skipped; `/tmp/opencode/final-build.log`, `BUILD SUCCESSFUL`, `EXIT:0`).
- **Build/lint at v0.5.0 release (`a9e9a61`):** `:app:testDebugUnitTest :app:lintDebug :app:lintRelease :app:assembleDebug :app:assembleDebugAndroidTest` all passed locally (`/tmp/opencode/final-build.log`). `androidTest` compiled only, not executed (no device/KVM). Signed `:app:assembleRelease` with private keystore passed separately; `apksigner verify --print-certs` shows V3 signer DN `CN=WebDAV Sync, OU=Release, O=npnpatidar, L=India, ST=India, C=IN`, SHA-256 `b56f9df1b3e937f40c8194752ef3f06732666c7a6bb9a43b85595a5ad3aa948d` (no private key details in docs). v0.5.1 historical hash hardening at `af0315e` also passed merged-tree live-rclone verification (468 = 467 passed + 1 skipped, 0 failures; 4/5 live pass; 1 rclone precondition skip); `lintDebug` + `lintRelease` clean; `androidTest` compiled via `:app:assembleDebugAndroidTest` (not executed, no device/KVM).
- **Releases:**
  - `v0.2.0`, `v0.3.0`, `v0.3.1` published and verified (signed APK + SHA256SUMS downloaded to `/home/naresh/Download/`).
  - `v0.4.0` tag exists at `814c9fe` on origin; **no GitHub release** (predates metadata fix; leave tag alone).
  - **`v0.5.0` released** (tag `v0.5.0` at `4649bfe`; changelog `[0.5.0]`) — historical.
  - **`v0.5.1` released 2026-12-28 at `727cb39`** (tag `v0.5.1`; changelog `[0.5.1] - 2026-12-28`; post-v0.5.0 commits `b82a138`, `1e4be0a`, `82b255e`, `af0315e`, `880aa32`). PR #1 merged as `f3502ad` (CI green); PR #3 deferred. Next release **v0.5.2 pending owner**.
- **Final review round:** v0.5.0 final round completed by three independent read-only reviewers on `8d2e96c`; all findings fixed across `5dad38c`, `619ddbf`, `315ac1b`, `a9e9a61`; no P0 unfixed (`REVIEW.md` §9). Post-v0.5.0 remote-edit follow-up review complete and merged (`b82a138`; `REVIEW.md` §10). Content-hash/weak-ETag hardening: 3 initial reviewers + delta safety verification complete — no P0 open, P1s fixed (including same-run migrated-hash expiry guard), P2 limitations documented; merged at `af0315e`, released in v0.5.1 (`REVIEW.md` §11). `feat/verify-contents`: 3 reviewers found no P0 and **delta verification complete: no P0/P1** (P1/P2 fixes applied: verifyContents gating/scope, BASELINE records, unreadable double-open, prehash cancellation, test tightening); remaining P2 notes documented (`REVIEW.md` §12), merged locally as `8b8c050`.
- **Build host:** ARM64 NixOS, no KVM/emulator. JDK 17, Android SDK at `~/android-sdk` (platforms android-37.0, build-tools 37.0.0), x86-64 `aapt2` runs through QEMU via `apk-build/env.sh`.

### Implemented in v0.5.0 (since v0.4.0)
- Trash & retention before destructive deletes (remote `.wds-trash` via WebDAV MOVE `Overwrite: F`/`If-Match`; local `.wds-trash-<UTC>-<name>`; per-rule `trashRetentionDays` default 30, 0 = forever; shared retention max across enabled sibling rules sharing local tree or profile+normalized remote root, any 0 disables; stamp-only sweeps, arbitrary files untouched; download-only never sweeps remote trash; failure-safe).
- Within-run Range-resume downloads (Range/If-Range/If-Match, strong ETag only, 200 restart, strict 206/conditional-200 ETag validation, bounded attempts/caps, encrypted two-temp decrypt, temp cleanup, temp-size -1 providers supported).
- WDS4 padded encrypted format via `padEncryptedSizes` (4 KiB buckets, exact length encrypted/authenticated, `MAX_PLAIN_SIZE` 8 GiB − 8 MiB, unknown/oversized falls back WDS3 with logged note, legacy WDS3/WDS2 readable).
- Encrypted folder names via `encryptFolderNames` (`wdsd1-` tokens, separate key domain `webdav-sync-dirname-v1`, 600k PBKDF2, subfolders below plaintext rule root; legacy plaintext folders readable/reused; token validation limited to visible planned uploads/replacements/two-way conflict copies; too-long planned upload fails before MKCOL/PUT).
- ETag-aware edit/delete/replace hardening: post-upload ETag/mtime baselines via best-effort Depth-0 PROPFIND `stat` (null baseline if unavailable until next listing merge); direction-aware one-way deletion propagation; weak/non-strong ETags filtered to null for all conditional paths; strict If-Match sanity; `ensureCollection` preserves segment whitespace; MOVE 201/204-only; conflict-copy/keep-both (two-way only); conditional replace; explicit conflict resolution moves to trash.
- Cancellation persistence, stream-leak fixes, `resolveConflicts` non-blocking mutex + no-profile KEEP_REMOTE + clear unreadable-secret errors + identity recheck; replace-existing downloads require provider rename support (clear error, copy-promote fallback intentionally not implemented).
- Instrumented `androidTest` suite exists and compiles in CI (`assembleDebugAndroidTest`), safe on populated devices; dependency verification metadata complete for fresh CI (aapt2, BOMs, androidTest artifacts).
- Earlier v0.4.0 work: ETag baselines, conditional `PUT`/`DELETE`/`GET If-Match`, opt-in edit and deletion/rename propagation, keep-both conflict copies.

### Released in v0.5.1 (historical; commits `b82a138`, `1e4be0a`, `82b255e`, `af0315e`, `880aa32`, base `4649bfe`)
- Remote-edit policy merged at `b82a138`: with **Propagate edits** on, a baseline ETag mismatch (only when both baseline and listing ETags are non-empty) is treated as a remote-side change (`remoteChanged`) alongside size/mtime instead of immediately forcing a conflict.
- Two-way and download-only: a remote-only edit auto-downloads (`REPL↓`) when local is provably unchanged (known local size ≥ 0, both local mtimes > 0, same size+mtime): conditional GET with strong ETag, strict response ETag validation, verified temp, old local moved to `.wds-trash-*`, record baseline updated. Weak/missing ETag: remote size/mtime edit still auto-downloads via fresh GET without `If-Match`/`If-Range`; for replace downloads the client requires a compatible response ETag against the listing ETag (strong exact, weak RFC 9110 weak comparison).
- Both sides changed still conflict (keep-both conflict copies unchanged); upload-only remote-only edit still conflicts; download-only local-only edit stays conflict; upload-only local-only edit still replaces upload; unknown/0 local size or mtime or local change stays a conservative conflict.
- **P0 baseline integrity (fixed):** failed/conflicted paths (`protectedPaths`: uploads/downloads/replace failures, `deleteRemotes`/`deleteLocals` failures, conflict paths, unresolved conflict-copy failures) keep their previous remote ETag/mtime baseline; `mergeRuleRecords` refreshes baselines only for non-protected existing records while fresh successful transfer records store new baselines. Failed auto-downloads retry next run; both-changed conflicts persist across runs instead of becoming overwrites; failed downloads after local deletion retry instead of becoming remote deletion.
- **P1 mid-sync local-edit guard (fixed, extended by hash hardening `af0315e`):** before a replace download (`replaceDownloads` or keep-both canonical restore) backs up/promotes, it requires known local snapshot metadata (size ≥ 0, mtime > 0) or a matching confident local hash, and re-checks the local target against the planned snapshot; hash match confirms content even when provider metadata is unknown (keep-both canonical restore succeeds), hash mismatch/unreadable aborts, and without a hash unknown metadata aborts before backup ("cannot confirm local file unchanged during download, kept existing"). Keeps existing local file, creates no backup/trash, cleans temp, and leaves record baseline unchanged (protected).
- **`82b255e` weak-ETag client validation:** replace downloads/keep-both canonical restore pass listing ETag as expectedEtag; 200/206 response ETag must be compatible (strong exact, weak RFC 9110 weak comparison); missing/mismatch/malformed expected fails safely; plain new downloads pass null and do not require response ETag. Malformed listing ETag on replace downloads fails closed.
- **`af0315e` hash hardening merged and pushed:** `ContentHash.kt`, `SyncedFileRecord.localHash`, hash migration/guards, expiry migrated-hash same-run guard (`effectiveBaselineHash = record.localHash ?: migratedLocalHashes[relativePath]`), expectedEtag validation, fail-closed Depth-0 stat re-probe; details in §5/§11 and `REVIEW.md` §11. 3 initial reviewers + delta safety verification complete; no P0 open, P1s fixed, P2 limitations documented. v0.5.1 was released 2026-12-28 at `727cb39`.
- Deletion propagation unchanged: changed remote ETag still blocks `deleteRemotes`/remote delete propagation; pre-mutation Depth-0 stat re-probe added for weak/no-ETag replace-upload fallback/delete-remote/KEEP_LOCAL MOVE (fail closed).
- Tests at v0.5.1: historical 468 total = 467 passed + 1 skipped with live rclone (4/5 live pass, 1 rclone precondition skip), 0 failures; without live env 463 passed + 5 skipped, 0 failures; +32 vs 436 docs baseline / +29 vs `82b255e` 439 / +49 vs v0.5.0 419; `HashHardeningTest` 25, `ContentHashTest` 2, `FinalReviewFixesTest` 43, `WebDavUrlAndCodecTest` 10, `WebDavClientTest` 65, `PlannerTest` 23, `TrashTest` 38, `EncryptedFoldersAndPaddingTest` 29. `lintDebug` + `lintRelease` clean (merged-tree live-rclone verification passed at `af0315e`).

### Merged in `8b8c050` (local main HEAD): `feat/verify-contents` (version 0.5.1/8; v0.5.2 pending owner; docs pending commit; push/CI pending supervisor)
- **Opt-in `verifyContents`**: `FolderRule.verifyContents` default `false`, detection-only, NOT `RuleIdentity`; `StateCodec` legacy default false / round-trip true. UI switch **Verify file contents** disabled with helper "Requires Propagate edits", resets when propagation off, saved as `verifyContents && propagateEdits`; chip/summary/inspector only when effective. Engine hashes only extension-visible local files each sync when `verifyContents && propagateEdits`; planner extends `localChanged` only when both record/local hashes non-null (two-way/upload-only replace uploads; download-only/both-changed conflict; legacy null/unreadable metadata fallback). Hash read failure/null metadata fallback; verifyContents does not affect expiry/delete/keep-both guards (always hash-guarded separately). Cost: reads/hashes visible local files each sync (battery/IO). P2 note: legacy migration still launders pre-existing same-size+mtime edits on first run; verifyContents+propagateEdits does not fix that; requires Propagate edits.
- **`BASELINE` records**: engine creates `direction = "BASELINE"` `SyncedFileRecord` for both-present, previously unrecorded, visible, in-sync paths (no planned action, no conflict/protected) using precomputed verify hash or one-time SHA-256 (skips unreadable). One-time hash cost even with verifyContents off. Closes ambiguous-PUT recovery one-shot (next run baselines instead of silent no-op) and pre-existing "created both sides same path/size never baselined" gap; baseline records trigger normal hash/ETag/expiry guards thereafter (`syncedAt = now` starts/resets expiry timer for previously untracked matching files). P2 note: a baseline snapshots local/remote metadata + local hash without proving remote bytes equal local bytes — a same-size create-both or post-ambiguous-recovery pair with differing bytes can be recorded as synced (a later local deletion with deletion propagation could then move the remote copy to trash); accepted baseline semantics; unreadable local skipped.
- **Fail-closed null-hash handling**: download temp hash failure aborts before backup/promote (`cannot verify content hash of downloaded <name>`), temp cleaned, old local/baseline preserved, no record. Ambiguous PUT recovery accepted only with captured uploaded-byte digest (spool/encryption/request-body after full copy); missing digest throws `cannot confirm uploaded content hash after recovery: <name>` — next run creates a `BASELINE` record; no post-PUT live re-read. Residual caveat: spooled digest is computed before PUT, so recovery can still accept a pre-existing same-size object if the request never sent (digest present); recovery flow documented.
- **Trash privacy**: remote `.wds-trash/` basename hidden for ANY encrypted rule: `<stamp>-<token>` when `encryptFilenames` on; `<stamp>-<randomHex(8)>` (16 hex chars) when content-only or folder-name-only encryption; plaintext rules keep `<stamp>-<basename>`. Collision suffix/retention stamp parsing unchanged. Local `.wds-trash-<UTC>-<name>` siblings remain plaintext on device (documented local-only).
- **Cancellation/robustness**: pre-hash loop `ensureActive` per file; `ContentHash.sha256` optional per-chunk callback; unreadable legacy records not re-opened during migration.
- Tests: **500 total = 499 passed + 1 skipped** with live rclone at `8b8c050` (4/5 `LiveWebDavTest` pass, 1 precondition skip), 0 failures across 26 suites; without live env **495 non-live passed + 5 live skipped**, 0 failures: `VerifyContentsTest` 30, `ContentHashTest` 3, `WebDavUrlAndCodecTest` 11, base v0.5.1 468 (+32 total: new `VerifyContentsTest` 30, `ContentHashTest` 2→3, `WebDavUrlAndCodecTest` 10→11; +12 since 488 review pass). `lintDebug` + `lintRelease` clean; **delta verification complete: no P0/P1**; remaining P2 notes above and in `REVIEW.md` §12.

### Still NOT done / limitations (including P2s)
- No cross-run resume for uploads or downloads (Range resume is within one run only); no resumable uploads, no generic WebDAV chunking, no Nextcloud OAuth/provider chunked upload (intentional, guidance only).
- No automatic newer-wins conflict policy.
- `androidTest` not executed on this host or CI (compile-only; device/KVM run needed).
- 8 GiB download cap (exactly 8 GiB boundary) / 512 MiB unknown-size cap; WDS4 plaintext max 8 GiB − 8 MiB.
- Encrypted size/folder flags need the updated app on all devices; folder tokens >240 chars fail safely; legacy plaintext folders are reused for new files under them; turning flags off exposes/changes conflicts as documented; padding only hides exact size when it succeeds.
- Trash sweeps are bounded best-effort and stamp-only; delete-after-sync expiry still deletes local files directly (not trashed) intentionally. Remote trash basenames are hidden under any encrypted rule (token or random hex); local `.wds-trash-<UTC>-<name>` siblings stay plaintext on device.
- Edit-propagation ETag / hash policy: released v0.5.0 treated any baseline ETag mismatch as a conflict; v0.5.1 (`b82a138`+`82b255e`+`af0315e`) treats it as a remote-side edit (auto-download remote-only edits in two-way/download-only when local unchanged; both-changed/upload-only/unknown-local remain conflicts; deletion propagation still blocks on changed ETag). Failed/conflicted paths keep old baseline; replace downloads require known local size/mtime or matching local hash (unknown metadata without hash aborts; hash match succeeds even with unknown provider metadata) and abort safely on mid-sync edits. v0.5.1 adds `localHash` to records, hash-guarded delete-local/expiry (including migrated hash same-run expiry guard), expectedEtag response validation, and fail-closed Depth-0 stat re-probe for weak/no-ETag remote mutations. `8b8c050` adds opt-in `verifyContents` + propagateEdits content detection for extension-visible local files (cost: hashes each sync; requires Propagate edits; expiry/delete/keep-both remain independently hash-guarded; legacy null/unreadable falls back to metadata; migration laundering not fixed), `BASELINE` records for newly seen matching files (one-time hash even verifyContents off; skips unreadable; `syncedAt = now` starts/resets expiry timer; snapshots metadata + local hash without proving remote bytes equal local, so same-size create-both/post-recovery differing bytes can be marked synced and later local deletion with deletion propagation could trash the remote copy — accepted P2), fail-closed download-temp hash (no null degradation) and ambiguous-PUT digest requirement (missing digest fails closed, next run baselines; spooled digest computed pre-PUT can still accept a pre-existing same-size object if request never sent), and remote trash basename privacy under any encrypted rule (local `.wds-trash-*` stays plaintext on device). Remaining limits: with verifyContents off, local-only same-size/same-mtime edits remain invisible until metadata/remote change/transfer (destructive paths still hash-guarded); legacy migration laundering of pre-existing same-size+mtime edit remains (verifyContents does not fix it); one-time BASELINE hash cost applies even with verifyContents off; blank-ETag stat fallback size-only when listing mtime unknown; weak/no-ETag stat residual race; empty quoted ETags rejected strictly; weak server ETag response requirement; expiry skip may repeat; narrow backup→promote TOCTOU. Transport 412 stops without overwrite; post-upload `stat` unavailable leaves baseline unknown until next listing merge; legacy null-hash records keep metadata fallback.
- Replace-existing downloads require SAF provider rename support (copy-promote fallback intentionally not implemented; non-replace downloads still use copy fallback).
- Documented P2s (not fixed): MockWebServer `takeRequest()` without short timeout; release workflow workflow-level `contents: write` not least-privilege split; PR #1 (setup-gradle SHA bump) merged as `f3502ad` (CI green); PR #3 (Gradle wrapper + 10 deps group; PR #2 wrapper-only bump closed/superseded by #3) **deferred** — regenerate `gradle/verification-metadata.xml` before merging; `v0.4.0` tag no GitHub release.

---

## 2. Environment and commands

### Standard local build

```sh
cd /home/naresh/repo/webdav-sync
. apk-build/env.sh
./gradlew :app:testDebugUnitTest :app:lintDebug :app:lintRelease \
  :app:assembleDebug :app:assembleDebugAndroidTest \
  $WEBDAV_AAPT2_OVERRIDE --no-daemon --console=plain
```

- `apk-build/env.sh` exports `JAVA_HOME` (Nix JDK 17), `ANDROID_HOME`/`ANDROID_SDK_ROOT`, and `WEBDAV_AAPT2_OVERRIDE=-Pandroid.aapt2FromMavenOverride=…/aapt2`.
- On NixOS, invoke `apksigner` with `bash "$ANDROID_HOME/build-tools/37.0.0/apksigner"` (its shebang uses `/bin/bash`, which does not exist).
- Gradle `--no-daemon` builds can take 1–5 minutes; disable Gradle caching only if debugging config cache issues.

### Live WebDAV suite

`LiveWebDavTest` is skipped unless **all three** env vars are set (`WEBDAV_TEST_URL`, `WEBDAV_TEST_USER`, `WEBDAV_TEST_PASSWORD`).

```sh
mkdir -p /tmp/opencode/webdav-test-root
rclone serve webdav /tmp/opencode/webdav-test-root \
  --addr 127.0.0.1:18080 --user testuser --pass testpass &
# verify:
curl -s -o /dev/null -w '%{http_code}\n' -u testuser:testpass \
  -X PROPFIND -H 'Depth: 0' http://127.0.0.1:18080/   # expect 207

WEBDAV_TEST_URL=http://127.0.0.1:18080 WEBDAV_TEST_USER=testuser \
WEBDAV_TEST_PASSWORD=testpass \
  ./gradlew :app:testDebugUnitTest $WEBDAV_AAPT2_OVERRIDE --no-daemon --console=plain
```

Notes:
- rclone ignores `If-None-Match: *` on PUT → `putRefusesToOverwriteAnExistingRemoteFileWhenServerEnforcesPreconditions` skips on rclone (`Assume`), passes on servers that enforce preconditions.
- Live tests clean up unique `wds-live-test-<timestamp>/` folders; `@After` guards uninitialized lateinits when the env is unset (important because JUnit runs `@After` after a failed `@Before` assumption).

### Signed release build locally

```sh
. apk-build/env.sh
export WEBDAV_RELEASE_STORE_FILE="$HOME/.config/webdav-sync/release.keystore"
export WEBDAV_RELEASE_STORE_PASSWORD="$(cat "$HOME/.config/webdav-sync/release.password")"
export WEBDAV_RELEASE_KEY_PASSWORD="$WEBDAV_RELEASE_STORE_PASSWORD"
export WEBDAV_RELEASE_KEY_ALIAS=webdav-sync
./gradlew :app:assembleRelease $WEBDAV_AAPT2_OVERRIDE --no-daemon --console=plain
bash "$ANDROID_HOME/build-tools/37.0.0/apksigner" verify --print-certs \
  app/build/outputs/apk/release/app-release.apk
```

- Release keystore: `~/.config/webdav-sync/release.keystore` + `release.password` (mode 600, outside repo). Never commit.
- Certificate subject includes `CN=WebDAV Sync` (release workflow greps for it and rejects `CN=Android Debug`).
- GitHub secrets already configured:
  - `WEBDAV_RELEASE_KEYSTORE_BASE64`
  - `WEBDAV_RELEASE_STORE_PASSWORD`
  - `WEBDAV_RELEASE_KEY_ALIAS` = `webdav-sync`
  - `WEBDAV_RELEASE_KEY_PASSWORD`
- If secrets are missing, `assembleRelease` still runs unsigned as an R8 smoke build. Blank env vars are ignored (`signingValue` treats blank as absent).

### Dependency verification metadata

`gradle/verification-metadata.xml` (SHA-256) is committed and Gradle enforces it. It now covers unit, debug, release **and androidTest** configurations (aapt2, BOMs) for fresh CI caches. **Whenever you add/change a dependency (including `androidTestImplementation`), regenerate and verify it:**

```sh
./gradlew --write-verification-metadata sha256 \
  :app:testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest \
  :app:assembleRelease $WEBDAV_AAPT2_OVERRIDE --no-daemon
```

Then verify a normal build still works without `--write-verification-metadata` (ideally with a fresh Gradle cache/simulated CI). If a fresh-cache CI run fails with missing metadata, run the write command including the failing task and commit the added entries.

### Instrumented `androidTest` compile

```sh
./gradlew :app:assembleDebugAndroidTest $WEBDAV_AAPT2_OVERRIDE --no-daemon --console=plain
```

CI runs this in the build job. It only compiles the 3 instrumented test classes; running them needs a device/KVM emulator (`./gradlew :app:connectedDebugAndroidTest`), which this host lacks.

---

## 3. Product and owner decisions

**Goal:** Android selective folder sync between a phone (SAF folders) and any generic WebDAV server. Nextcloud help text is shown as guidance, but **no Nextcloud-specific protocols** (no OAuth, no provider chunked-upload endpoints) — the owner explicitly rejected adding those. "Sync now" is a manual immediate run; scheduled runs are best-effort WorkManager jobs.

Owner decisions/preferences already applied:
- Multiple WebDAV accounts; per-folder direction (upload only / download only / two-way), extension include/exclude filters, recursive, hidden files option, delete-local-after-days (0 = never), optional encryption, per-folder schedule/network/charging/battery/notification conditions, optional edit/deletion propagation, optional keep-both conflict copies.
- Adaptive shell: bottom bar phone, rail 600–839 dp, permanent sidebar ≥840 dp; Material 3 "Tidal teal" palette; light/dark/system appearance setting; edge-to-edge; large-font-safe action bars.
- Data safety first: never silently overwrite files on both sides; default conflict behavior leaves both and logs; explicit resolution required.
- Deletion:
  - default sync never deletes remote files;
  - destructive deletes (conflict resolution, deletion propagation, no-ETag replace, replacing an existing download) move the old copy to hidden trash first — remote `<ruleRoot>/.wds-trash/` via WebDAV MOVE (`Overwrite: F`, optional `If-Match`; only 201/204 succeed), local `.wds-trash-<UTC>-<name>` siblings — and fail safely if the move fails;
  - per-rule `trashRetentionDays` (default 30, 0 = keep forever) sweeps older trash entries during sync (bounded, failure-tolerant; download-only rules never sweep remote trash; remote entries aged by UTC stamp in name, not mtime);
  - delete-after-sync deletes only local files with strict guards (clean run, remote confirmed same size, known unchanged local size+mtime, same file at recorded URI, not a directory, rule still enabled/identical, no other enabled rule needs the document, tombstones prevent re-download loops) and is intentionally NOT trashed;
  - explicit conflict resolution deletes only the side the user confirms (by moving it to trash);
  - opt-in edit propagation replaces the unchanged other side (ETag-conditional; on main `b82a138`+`82b255e`+`af0315e`, a baseline ETag mismatch counts as a remote-side edit, so remote-only edits auto-download in two-way/download-only when local is unchanged with old local → trash and baseline updated; failed/conflicted paths keep their old baseline; replace downloads require known local size/mtime or a matching local hash and abort safely on mid-sync local edits or unknown metadata without a hash; replace downloads/keep-both canonical restore pass listing ETag as expectedEtag and require compatible 200/206 response ETag; hash commit `af0315e` adds `localHash` baselines, hash-guarded delete-local/expiry/keep-both restore, and fail-closed Depth-0 stat re-probe for weak/no-ETag replace-upload fallback/delete-remote/KEEP_LOCAL MOVE; no-ETag fallback moves old remote to trash then create-only PUT after stat check / fresh GET);
  - opt-in deletion/rename propagation moves the unchanged other side to trash (ETag-conditional remote MOVE, strong ETag only) and is direction-aware: upload-only local deletion → remote trash, deleted remote re-uploaded from local; download-only remote deletion → local trash, local deletion never mutates remote/no `.wds-trash` MKCOL; two-way both ways.
- Encryption: opt-in WDS4 size padding (`padEncryptedSizes`) and encrypted folder names (`encryptFolderNames`, `wdsd1-` tokens) in addition to hidden file names (`wds1-`); legacy WDS3/WDS2 and legacy plaintext folders remain readable.
- No reliance on Robolectric/instrumented tests on this host; pure-JVM fakes for engine logic, MockWebServer for HTTP. `androidTest` suite compiles in CI only.

---

## 4. Architecture and file map

Single module `:app`, package `com.webdavsync`.

```
app/src/main/java/com/webdavsync/
  MainActivity.kt                 edge-to-edge, FLAG_SECURE, WebDavSyncApp()
  crypto/
    FileCrypto.kt                 WDS3 streaming chunked AES-256-GCM (600k PBKDF2,
                                  random base nonce, authenticated header), opt-in
                                  WDS4 padded (4 KiB buckets, encrypted/authenticated
                                  length prefix, MAX_PLAIN_SIZE 8 GiB - 8 MiB),
                                  legacy WDS2 decrypt, encryptedSize/encryptedSizes/
                                  encryptedSizePadded, PassphrasePolicy (min 12 chars,
                                  >=3 distinct), encryptLegacyV2 test hook
    KeystoreCrypto.kt             AndroidKeyStore AES-256-GCM; versioned blob
                                  0x01||iv||ct with AAD "v1|<context>"; legacy
                                  unversioned iv||ct fallback; legacy IV starting
                                  0x01 falls back after failed versioned auth;
                                  internal framing helpers for JVM tests
  data/
    Models.kt                     ServerProfile, FolderRule, AppSettings,
                                  SyncedFileRecord (incl. localHash SHA-256 hex),
                                  SyncLogEntry, ConflictInfo, enums SyncMode,
                                  NetworkMode, ThemeMode, WebDavAuth, LogOutcome
                                  constants
    StateCodec.kt                 pure JSON codec via kotlinx.serialization;
                                  unknown keys ignored, fallback + ok flag
    Store.kt                      single DataStore singleton, corrupt-file
                                  backup + reset sentinel, stateFlow, atomic
                                  edits, SyncStore interface for engine,
                                  profile migration from legacy URL userinfo
  sync/
    LocalFs.kt                    FsNode/LocalFs interfaces, SafLocalFs, MimeTypes,
                                  EngineRules (docId/docIdentity/recordBelongsToRule/
                                  otherRuleNeedsDocument)
    Planner.kt                    pure diff: uploads, downloads, conflicts,
                                  replaceUploads, replaceDownloads, deleteLocals,
                                  deleteRemotes; tombstones; expected encrypted sizes
    ContentHash.kt                streaming SHA-256 hex
                                  helpers (bounded 64 KiB chunks; does not close input)
    SyncConstraints.kt            battery/charging + strict size+mtime fingerprint +
                                  expiryDecision
    RuleOverlap.kt                overlap validation, duplicate account handling,
                                  RuleIdentity.sameIdentity (includes propagate? no —
                                  identity fields only), sameProfileAccount
    RuleConditions.kt             per-folder due/network/WiFi-name/roaming/battery
                                  eligibility + latestRunByRule + describeStatus
    WebDavPaths.kt                URL/path encoding, normalizeRemotePath (trims user
                                  path) vs normalizeRelativePath (preserves segment
                                  whitespace), remoteFileName/logicalFileName
    WebDavUrl.kt                  validateAndNormalize (http(s), no userinfo/query/
                                  fragment), legacyUserInfo, stripCredentials
    PropfindParser.kt             linear tokenizer XML tree parser with depth/node
                                  caps, no entity expansion, propstat 200-only,
                                  getcontentlength/getlastmodified/getetag, href
                                  normalization (XML-unescaped once)
    EncryptedNames.kt             reversible AES-256-GCM token names:
                                  file "wds1-"+Base64url(iv||ct), key=PBKDF2(passphrase,
                                  "webdav-sync-filename-v1", 120k); folder
                                  "wdsd1-" tokens with separate key=PBKDF2(passphrase,
                                  "webdav-sync-dirname-v1", 600k); 240-char token limit;
                                  legacy plaintext names/folders pass through
    WebDavClient.kt               OkHttp client implementing RemoteApi:
                                  Basic UTF-8 auth, Digest authenticator (MD5/SHA-256,
                                  qop=auth), pinned self-signed leaf SHA-256 TLS,
                                  retry interceptor for idempotent methods on
                                  429/502/503/504 + IOException, 8 MiB response cap,
                                  MKCOL probe/retry preserving segment whitespace,
                                  getetag PROPFIND body, RemoteStat + Depth-0 stat
                                  (best-effort post-upload baselines),
                                  openGet/openGetChecked(If-Match),
                                  openGetRange(Range/If-Range/If-Match; strict
                                  206/conditional-200 ETag validation),
                                  put (If-None-Match:*), putReplace(If-Match),
                                  deleteRemote, deleteRemoteConditional(If-Match),
                                  moveRemote(MOVE Destination/Overwrite:F/If-Match,
                                  201/204 only, never retried),
                                  If-Match sanity (reject */control/malformed;
                                  weak sent only if caller passes), HeadResult
                                  outcomes; never follows redirects;
                                  Accept-Encoding identity
    TlsCertificate.kt             TOFU fetch of leaf cert SHA-256 + pinned SSL setup
                                  (lint-suppressed CustomX509TrustManager with
                                  justification; only used when pinned)
    SyncEngine.kt                 EngineDeps DI + production ctor; runAll/runRules;
                                  mutex; per-rule fresh state; collect local/remote;
                                  Planner; uploads/downloads (within-run Range
                                  resume; post-upload stat baselines); replace/delete/
                                  conflict copies (two-way keep-both only); trash
                                  moves + shared stamp-only retention sweeps;
                                  conditional merges; expiry; cancellation
                                  persistence; resolveConflicts (non-blocking mutex);
                                  logging
  worker/
    SyncWorker.kt                 CoroutineWorker; foreground dataSync FGS (API 29+
                                  guarded), deferred eligibility logging, per-rule
                                  notification flags, cancellation log, WorkerDecision
    SyncScheduler.kt              periodic unique work ("webdav-sync-periodic"),
                                  interval = min(global, per-folder schedules),
                                  constraints relaxed only when any active source
                                  allows network/charging; storage-not-low
  ui/
    App.kt                        ~4.7k lines: shell, screens, forms, dialogs,
                                  previews (split later if desired)
    SyncPresentation.kt           pure health/log helpers: SyncHealth, latestLogForRule,
                                  dashboardHeadline, relativeTime, formatBytes,
                                  outcomeCounts, LogFilter/filterLogs, attentionLogs,
                                  groupLogsByDay
    SyncViewModel.kt              manual unique WorkManager job + periodic work
                                  observation -> busy; retained completion message
    RemoteFolderUi.kt             pure remote picker helpers (breadcrumbs, parent,
                                  newFolderPath, subdirectories)
    Motion.kt                     Motion durations + LocalReducedMotion +
                                  rememberReducedMotion (animator scale observer)
    theme/Theme.kt                colors, AppSpacing/AppRadii/AppExtraColors,
                                  WebDavSyncTheme(darkTheme)
app/src/main/res/                 adaptive icon, themes (v31 splash icon bg), colors,
                                  data_extraction_rules
app/src/test/java/com/webdavsync/  pure JVM + MockWebServer tests (see §8):
                                  incl. TrashTest, DownloadResumeTest,
                                  EncryptedFoldersAndPaddingTest, DownloadCapTest,
                                  FinalReviewFixesTest
app/src/androidTest/java/com/webdavsync/  instrumented suite (compiled only, safe on
                                  populated devices): KeystoreCryptoInstrumentedTest,
                                  StoreInstrumentedTest, MainActivitySmokeTest
gradle/libs.versions.toml         version catalog
gradle/verification-metadata.xml  dependency SHA-256 verification (complete incl. androidTest)
.github/workflows/build-apk.yml   CI test/lint/debug/unsigned release/androidTest compile + live rclone
.github/workflows/release.yml     tag v* signed release + verification
.github/dependabot.yml
```

### Key model fields (current HEAD)

`FolderRule`:
- identity: `id`, `profileId`, `name`, `localTreeUri`, `localLabel`, `remotePath`, `mode`, `includeExtensions`, `excludeExtensions`, `recursive`, `includeHidden`, `encryptionEnabled`, `encryptFilenames`, `padEncryptedSizes`, `encryptFolderNames`, `encryptedPassphrase`, `enabled`
- data safety/behavior: `deleteAfterDays` (default 0), `trashRetentionDays` (default 30, 0 = forever), `propagateEdits`, `verifyContents` (default false; requires propagateEdits; NOT identity), `propagateDeletions`, `keepBothConflictCopies`
- per-folder conditions: `perFolderConditions`, `scheduleHours` (0 = manual only), `networkMode`, `allowedWifiNames`, `syncOnRoaming`, `chargingOnly`, `minBatteryPercent`, `notifySuccess`, `notifyChanges`, `notifyErrors`
- NOT present at HEAD: automatic newer-wins conflict policy (remaining optional work).

`SyncedFileRecord`: `localUri`, `ruleId`, `relativePath`, `syncedAtEpochMs`, `direction` (`"UPLOAD"`, `"DOWNLOAD"` or `"BASELINE"`), `localSize`, `localModified`, `remoteSize`, `tombstone`, `remoteModified`, `remoteEtag`, `localHash` (SHA-256 hex or null).
`ServerProfile`: `id`, `name`, `baseUrl`, `username`, `encryptedPassword`, `auth` (BASIC/DIGEST), `pinnedCertSha256`.
`AppSettings`: `scheduleHours`, `networkMode`, `chargingOnly`, `minBatteryPercent`, `themeMode`.
`SyncLogEntry`: `id`, `timestampEpochMs`, `title`, `message`, `success`, `outcome` (SUCCESS/CONFLICTS/ERROR/DEFERRED), `ruleId`, `conflicts: List<ConflictInfo(relativePath, localSize, remoteSize)>`.

`RuleIdentity.sameIdentity` includes: profileId, localTreeUri, normalized remotePath, normalized include/exclude sets, recursive, includeHidden, encryptionEnabled, encryptFilenames, padEncryptedSizes, encryptFolderNames, encryptedPassphrase. Conditions/propagation/trash flags and `verifyContents` are NOT identity fields (changing them doesn't clear records). Edit/delete propagation use record baselines.

---

## 5. Sync engine flow (`SyncEngine.runRules`)

1. Take process-wide `runMutex`; if busy return `RunSummary(skippedBusy = true)`.
2. Load initial state; iterate enabled rule ids (optionally restricted to `onlyRuleIds` for scheduled eligibility).
3. For each rule reload fresh state before running; if rule deleted/disabled skip.
4. `runRule(rule, state)`:
   - Resolve profile + decrypt password (clear message if Keystore secret unreadable).
   - If encryption enabled, decrypt passphrase; if `encryptFilenames` derive `fileNameKey` (PBKDF2 120k); if `encryptFolderNames` derive `folderNameKey` (PBKDF2 600k, `wdsd1-` domain).
   - Drop stale records not belonging to rule (`updateSynced` filter via `EngineRules.recordBelongsToRule`).
   - Create `RemoteApi` from `deps.remotes` (production `WebDavClient` with profile auth/retries=2/pinned cert).
   - For upload/two-way rules: `ensureCollection(normalizeRemotePath(rule.remotePath))`; download-only never MKCOLs.
   - Resolve local SAF tree root; readable checks.
   - Collect local files (`collectLocalFiles`; skips reserved `.wds-part-*`, `.wds-trash-*`, `.wds-old-*`; sweeps stale `.wds-part-*` older than 1h; skips hidden unless `includeHidden`; reports unknown sizes).
   - List remote BFS (`listRemoteFiles`): reserved names filtered before decryption; folder tokens decoded (`EncryptedNames.decryptFolderName`; legacy plaintext folders reused; undecryptable tokens fail loudly); file names decoded (`EncryptedNames`; legacy plaintext `.enc` fallback); ignores non-`.enc` when encrypted (counts note); validates duplicate logical names (file/file, folder/folder, file/folder); hidden filter; caps depth 32 / files 100k; builds `RemoteListing(files, notes, remotePaths, remoteDirs)` mapping logical relative path → actual raw remote path (needed for encrypted folders/files, legacy names, raw trash destinations).
   - `Planner.plan(...)` with local entries (size + mtime + optional `contentHash`), remote entries (size + mtime + etag), include/exclude, tombstones, expected encrypted sizes (WDS2/WDS3 + WDS4 when padded), `syncedRecords`, `propagateEdits`, `propagateDeletions`, `verifyContents` (merged in `8b8c050`): when `verifyContents && propagateEdits`, engine pre-hashes extension-visible local files (cancellation checked per file; unreadable → null) and reuses those hashes for migration; `verifyContents` without `propagateEdits` skips pre-hash entirely:
     - both present & propagateEdits & record exists: local/remote changed vs local fingerprint/remote size+mtime+ETag baseline (and with `verifyContents`, a local/remote hash mismatch only when both record and local hashes are non-null) → replaceUploads / replaceDownloads / conflict / no-op; baseline ETag mismatch (only when both baseline and listing ETags are non-empty) is folded into `remoteChanged` alongside size/mtime; direction-aware: remote-only edit → `replaceDownloads` in two-way/download-only (auto-download when local unchanged: known local size ≥ 0, both local mtimes > 0, same size+mtime) but conflict in upload-only; local-only edit (or verifyContents hash mismatch) → `replaceUploads` except download-only conflict; both changed → conflict; unknown local size, unknown/0 local mtime or local change keeps conservative conflict; null hash on either side falls back to metadata.
     - otherwise existing conflict rule (known size mismatch or encrypted expected-size mismatch; unknown sizes never conflict; same size considered in sync).
     - one-way deletion propagation: upload-only `deleteRemotes` only for local deletion; a deleted remote file is re-uploaded from local; download-only `deleteLocals` only for remote deletion; a deleted local file never mutates remote/downloads/unMKCOLs `.wds-trash`; two-way both ways. `deleteLocals`/`deleteRemotes` require unchanged record + non-changed remote ETag (ETag mismatch still blocks remote deletion).
     - tombstone suppression for downloads if remote size unknown/equal; changed remote downloads.
   - Execute (with cancellation checks in every loop; completed records/removals persisted under `NonCancellable` before rethrow):
     - `BASELINE` records (merged in `8b8c050`): before transfers, create `SyncedFileRecord(direction = "BASELINE", syncedAtEpochMs = now, localHash = ...)` for both-present, previously unrecorded, visible, in-sync paths not in planned/conflict/protected paths, using precomputed verify hash or one-time `hashNode` (skip unreadable); this closes failed ambiguous-PUT recovery and create-both matching-file gaps and starts/refreshes baseline protections/expiry timer (`syncedAt = now`). P2: snapshots local/remote metadata + local hash without proving remote bytes equal local (same-size create-both/post-recovery differing bytes can be recorded as synced; later local deletion with deletion propagation could trash remote copy).
     - validate planned folder tokens only for visible planned uploads/replacements/two-way conflict copies (reusing legacy dirs); too-long planned upload fails before MKCOL/PUT.
     - uploads: `uploadFile` (create-only `PUT If-None-Match:*`; encrypted/tmp spool; WDS4 when `padEncryptedSizes` and local size known 0..MAX_PLAIN_SIZE, else WDS3 + logged padding-skipped note; `putWithRecovery` for ambiguous failures; HEAD size verification; changed-during-upload guard; best-effort `client.stat` post-upload baseline stored when size matches/unknown, null otherwise; returns UploadOutcome; v0.5.1 `af0315e`: SHA-256 plaintext `localHash` computed during spool/encryption/request-body streaming of actually uploaded bytes; `8b8c050`: digest only set after full copy; ambiguous PUT recovery succeeds only if captured digest is non-null, otherwise throws `cannot confirm uploaded content hash after recovery: <name>` and does not persist a record — next run creates `BASELINE`; no post-PUT live re-read; spooled pre-PUT digest residual caveat documented).
     - downloads: `downloadFile` (within-run Range resume; raw bytes in one `.wds-part-*` temp, up to `MAX_DOWNLOAD_ATTEMPTS=4` attempts; `Range`/`If-Range`/`If-Match` using strong quoted ETag only; 200/weak-ETag/provider-append-ignored restarts from zero; 206 validates `Content-Range` start/end/total + matching strong response ETag; conditional 200 requires present matching ETag; 416 parsed total, restarts once; retryable network/408/429/5xx with clamped `Retry-After`; caps listing size / 8 GiB absolute / 512 MiB unknown; providers with temp size `-1` trusted via bounded counted bytes; encrypted decrypts complete ciphertext temp to second plain temp and deletes cipher temp in finally; all temps cleaned on failure/cancellation/provider-renamed node; final size verify; replace downloads/keep-both canonical restore pass listing ETag as expectedEtag to GET and client requires compatible 200/206 response ETag (strong exact, weak RFC 9110 §8.8.3.2 weak comparison; malformed expected fails closed; plain new downloads pass null); hash of verified plaintext temp stored as `localHash` on download records — `8b8c050`: failed hash read throws `cannot verify content hash of downloaded <name>` before backup/promote, cleans temp, preserves old local/baseline and creates no record; race guard: target present aborts unless explicit `replaceExisting`; replace-existing requires provider rename: moves existing local file to local trash and renames temp in, restoring backup on failure, clear error if provider cannot rename — no copy-promote fallback for replace).
     - `replaceUploads`: strong ETag present → `PUT If-Match` (in place, no trash); 412 → error, remote untouched; no usable ETag → pre-mutation Depth-0 `stat` re-probe first (fail closed without MOVE/PUT/trash on null stat/malformed expected ETag/missing-incompatible ETag/unknown-mismatched size/known missing-mismatched mtime; residual non-atomic race), then move old remote to `.wds-trash` and create-only PUT (raw path).
     - `replaceDownloads`: conditional `GET If-Match` only with strong ETag (weak/missing = fresh GET without `If-Match`/`If-Range` but still passes listing ETag as expectedEtag) + `replaceExisting=true` trash-backup/rename/restore; pre-check compares current local hash against record/migrated hash (mismatch/unreadable → late conflict preserving both sides, no overwrite/trash, baseline retained, keep-both applies if enabled, repeats without keep-both; legacy null-hash first replace allowed by metadata and passes runtime hash as expected snapshot); before backup/promote (also keep-both canonical restore) hash match confirms content even with unknown provider metadata, hash mismatch/unreadable aborts, without hash require known local snapshot metadata (size ≥ 0, mtime > 0) and re-check local target against planned snapshot (size and mtime); unknown/unconfirmable metadata without hash aborts before backup ("cannot confirm local file unchanged during download, kept existing"), disappeared/changed target aborts with error; keeps existing file, no backup/trash, temp cleaned, baseline protected.
     - `deleteRemotes`: when no strong ETag, pre-mutation Depth-0 stat re-probe (fail closed) before MOVE; move remote file to `<ruleRoot>/.wds-trash/<UTC stamp>-<name>` via `moveRemote` (optional strong `If-Match`; only 201/204 succeed; 412/409 safe fail; `8b8c050`: ANY encrypted rule hides the basename — token when `encryptFilenames` on, `<stamp>-<randomHex(8)>` for content-only/folder-name-only encryption; plaintext rules keep `<stamp>-<basename>`; collision suffix/retention stamp parsing unchanged; local `.wds-trash-*` stays plaintext on device); failure keeps remote + record, adds path to `protectedPaths`, and logs error.
     - `deleteLocals`: move local file to `.wds-trash-<UTC>-<name>` sibling (rename, verified copy-then-delete fallback; unknown size refuses copy fallback); removes record only on success; failure adds path to `protectedPaths`; `af0315e`: if baseline hash (record or migrated) present and current local hash differs/unreadable, keeps local, removes stale record, logs skip (next sync two-way/upload-only uploads local to restore remote; download-only leaves local untouched without remote mutation).
     - conflicts: keep-both only if `keepBothConflictCopies && mode == TWO_WAY`: local version copied to `name.conflict-phone-<UTC>.ext` (partial copy deleted/input closed on failure), uploaded with baseline stat and localHash, original local replaced by conditional (strong ETag) download of server version with hash/metadata snapshot guard, handled conflict removed from `unresolvedConflicts`; otherwise stays in conflicts and logged.
   - Retention sweep after record merge: fresh rule identity/profile account rechecked; enabled sibling rules sharing same local tree or profile account + normalized remote root → effective days = max(`trashRetentionDays`); any 0 = no sweep; only valid engine UTC stamp entries swept (no mtime fallback; arbitrary files in `.wds-trash*` untouched); local `.wds-trash*` and non-download-only remote `.wds-trash/` swept; bounded (remote 200/run; local caps entries/visits/depth 32), failure-tolerant; cancellation rethrown only after merge.
   - Prune tombstones whose remote vanished; compute expiry via `applyExpiry`:
     - requires rule.deleteAfterDays > 0; re-checks fresh rule + profile account identity before each delete; local doc must exist, be regular file with expected name; other enabled rule needing same physical document blocks; `SyncConstraints.expiryDecision` requires clean run, remote listing size == recorded remote size, local size+mtime unchanged/known; hash commit `af0315e` adds hash guard using `effectiveBaselineHash = record.localHash ?: migratedLocalHashes[relativePath]`: legacy null-hash expired records edited in the same run after start-of-run migration are kept (file+record, no tombstone/deletion, content-changed log); unchanged legacy still expires/deletes; edited/unreadable local file and record are kept (skip logged, may repeat on later runs); legacy null hash with no migrated hash keeps metadata-only expiry; delete is DIRECT `fs.delete` (intentionally not trashed) and marks tombstone; deletion failures keep record; cancellation persists partial expiry sets.
   - Persist with `mergeRuleRecords` inside `updateSyncedIfRule` (fresh rule + profile account identity check inside DataStore edit): filters stale records, prunes, removes deleted paths, applies tombstones, adds new records, refreshes remoteModified + remoteEtag baselines only for non-protected existing rule records (failed/conflicted `protectedPaths` keep old baselines; fresh successful transfer records carry their own), persists migrated `localHash` for legacy records when strictly unchanged (never overwrites non-null). Final merge happens before trash sweep.
   - Log outcome (ERROR if errors, CONFLICTS if unresolved, else SUCCESS), message summary (first 8 bullet lines), conflict details, ruleId.
5. Cancellation: transfer/delete/conflict loops check cancellation and persist completed new records/removals under `NonCancellable`; expiry catch persists tombstones; outer catch logs error; CancellationException rethrown.
6. `resolveConflicts(ruleId, paths, KEEP_LOCAL|KEEP_REMOTE)`: explicit user action; takes `runMutex.tryLock()` and fails fast if busy; KEEP_REMOTE works without profile/password (moves local files to local trash); KEEP_LOCAL needs profile/passphrase with clear unreadable-secret error messages and lists remote to move mapped raw paths (strong ETag only; `af0315e`: when no strong ETag, Depth-0 stat re-probe fails closed before MOVE) to remote trash; rule identity rechecked before record removal; removes records only for paths whose trash move succeeded; next sync transfers chosen side. UI shows destructive confirmation.

### Conditional/ETag semantics

- PROPFIND requests `resourcetype`, `getcontentlength`, `getlastmodified`, `getetag`; parser exposes `PropfindEntry(decodedPath, size, lastModifiedEpochMs, isCollection, etag)`.
- `WebDavClient`:
  - `put` = create-only `PUT` with `If-None-Match: *`.
  - `putReplace(path, body, etag)` = `PUT` with `If-Match: etag`; returns false on 412; throws mapped error otherwise.
  - `deleteRemote(path)` best-effort unconditional; `deleteRemoteConditional(path, etag)` = `DELETE` with `If-Match`; false on 412; 404 treated true.
  - `stat(path)` = Depth-0 PROPFIND returning `RemoteStat(size, lastModifiedEpochMs, etag)` or null on non-207/malformed/collection/IO; used best-effort for post-upload baselines.
  - `openGetChecked(path, etag)` = legacy conditional `GET` with `If-Match`; 412 throws IOException, rejects forced Content-Encoding.
  - `openGetRange(path, offset, ifMatchEtag, ifRangeEtag)` = `Range: bytes=<offset>-` (only offset > 0), optional `If-Range` (strong validated only), optional `If-Match`; returns `Full` (200), `Partial` (206 validated), `PreconditionFailed` (412), `Unsatisfiable` (416, parsed total); rejects forced Content-Encoding, invalid/mismatched `Content-Range`; 206 with sent validator requires present matching strong response ETag; conditional 200 requires present matching ETag.
  - `moveRemote(from, to, ifMatchEtag)` = `MOVE` with absolute URL-encoded `Destination`, `Overwrite: F`, optional `If-Match`; only 201/204 true; 412/409 false; others throw; never retried.
  - `If-Match` sanity: rejects wildcard `*`, control/whitespace and malformed values client-side; blank omitted; weak sent only if caller passes (engine filters weak/non-strong to null before all conditional paths).
  - Redirects never followed; identity encoding; retries only idempotent methods (GET/HEAD/PROPFIND/DELETE/MKCOL/OPTIONS) never PUT/MOVE.
- Records carry `localHash: String?` (SHA-256 hex of local plaintext; null for legacy/unknown) and refresh remoteEtag/remoteModified after each listing through merge baselines (non-protected existing records only; failed/conflicted paths keep prior ETag/mtime baseline so retries and conflicts persist safely); uploads/replace-uploads/conflict-copy uploads store post-upload `stat` baseline when available and `localHash` of actually uploaded bytes; downloads/replace downloads/keep-both canonical store hash of verified plaintext temp. One-time migration hashes legacy non-tombstone records only when recorded size+mtime strictly match current local (never overwrites non-null; used same run for guards; `8b8c050` reuses precomputed hashes and does not reopen unreadable files); legacy null-hash records keep metadata fallback until migrated/transferred. `8b8c050` `BASELINE` records (`direction = "BASELINE"`) baseline newly seen both-present in-sync files with one-time hash (skips unreadable; `syncedAt = now` starts expiry timer; snapshots metadata + local hash without proving remote bytes equal local — same-size create-both/post-recovery differing bytes can be recorded as synced; accepted P2). Download temp hash failure fails closed (no null record); ambiguous PUT recovery requires captured uploaded-byte digest (missing digest fails closed, next run baselines); spooled pre-PUT digest residual caveat documented. A changed remote ETag vs record is a remote-side change for edit propagation from `b82a138` (two-way/download-only auto-download when local unchanged; otherwise conflict) and still blocks delete propagation. Weak/missing ETag: replace downloads require compatible 200/206 response ETag against listing ETag (`expectedEtag`, strong exact / weak RFC 9110 comparison; malformed/missing/mismatch fail closed); weak/no-ETag replace-upload fallback/delete-remote/KEEP_LOCAL MOVE do fail-closed Depth-0 stat re-probe (null/malformed/missing-incompatible tag/unknown-mismatched size/known missing-mismatched mtime abort before MOVE/PUT/trash; residual non-atomic race remains); replace-upload no-ETag fallback moves old remote to trash then create-only PUT after stat check; delete MOVE omits If-Match. With verifyContents off, local-only same-size/same-mtime edits with remote unchanged remain invisible to planner (hash guards protect destructive paths only); with verifyContents + propagateEdits they are detected for extension-visible local files (cost: hashes each sync; expiry/delete/keep-both guards remain independently hash-guarded; legacy null/unreadable falls back to metadata; migration laundering not fixed); narrow backup→promote TOCTOU remains.

---

## 6. Crypto details

- **FileCrypto WDS3** (unpadded current): magic `WDS3`, params header, PBKDF2-HMAC-SHA256 600,000 iterations, random 16-byte salt + 8-byte base nonce, 64 KiB chunks with unique nonces, per-chunk/file AAD, terminal chunk, truncation/trailing checks. Legacy WDS2 (120k iterations, 28-byte header) decrypts; planner accepts both sizes (`FileCrypto.encryptedSizes`).
- **WDS4 padded** (opt-in `padEncryptedSizes`): magic `WDS4`, same 32-byte header shape as WDS3 with **no length or plaintext in the cleartext header**. Payload is `plainLength` uint64BE (8 bytes) ‖ real `plainLength` bytes ‖ zero padding to `paddedPlainSize(plainLength)` = deterministic 4 KiB buckets (0 → 0), so payload = `8 + paddedPlainSize(plainLength)` bytes; header 32 bytes, 64 KiB chunks with 4-byte lengths + 16-byte tags + 20-byte terminal chunk. Encryption AAD = magic `WDS4` ‖ uint64BE(i) ‖ plainLen u64 ‖ isLast (exact length authenticity from GCM over payload). Decrypt validates encrypted length in `0..MAX_PLAIN_SIZE` (`8 GiB − 8 MiB`), expected payload size, all padding bytes zero, total size, and emits only `plainLength` bytes. Unknown local size falls back to WDS3 (no padding). `encryptedSizePadded(n)` / `expectedEncryptedSizes` handle all three formats; `WDS4` remote is a conflict if padding flag is off.
- `encryptedSize(n)` deterministic; remote name `<name>.enc` unless `encryptFilenames` uses `EncryptedNames` token `wds1-<base64url>.enc`.
- **EncryptedNames**: file-token key = PBKDF2-HMAC-SHA256(passphrase, "webdav-sync-filename-v1", 120k, 256 bit); folder-token key = PBKDF2-HMAC-SHA256(passphrase, "webdav-sync-dirname-v1", 600k, 256 bit) — separate keys and prefixes (`wds1-` vs `wdsd1-`), not interchangeable. AES-256-GCM with random 12-byte IV; token limit 240 chars (throws IOException if too long); decrypt rejects unsafe names; legacy plaintext file stems/folders pass through (`decryptFileName`/`decryptFolderName` null → fallback only for non-prefixed names; a `wdsd1-` token that fails decryption fails listing loudly, no plaintext fallback).
- **Folder-name mapping**: only subfolders below the plaintext rule root are tokenized; the rule root stays visible. Listing records discovered actual dirs (`remoteDirs`) and reuses legacy plaintext dirs for new files in the same logical folder; new logical dirs get deterministic tokens. Encoded/raw paths are used for uploads, deletes, conflict resolution and raw `.wds-trash/` moves. Duplicate logical folders/file-folder collisions fail listing. Disabling the flag exposes token folders under their encrypted names.
- Keystore contexts: `profile:<id>:password`, `rule:<id>:passphrase`. Legacy unversioned blobs decrypt without AAD. Unreadable secrets produce clear "cannot be read on this device — re-enter" messages.
- Passphrase policy: ≥12 chars, ≥3 distinct chars.

---

## 7. UI summary

- Entry: `WebDavSyncApp` wraps content in `WebDavSyncTheme(darkTheme = themeMode or system)` + `CompositionLocalProvider(LocalReducedMotion)`; inner `WebDavSyncAppContent` owns state/Store/ViewModel/shell.
- Shell: adaptive bottom bar (<600 dp), NavigationRail (600–839 dp), PermanentNavigationDrawer (≥840 dp); Logs badge for unseen issue; snackbar status pipeline keyed by unique `StatusEvent` cleared after show; saveable state holder per tab; discard unsaved changes dialog; `formOpen` shared across forms/settings.
- Home: hero Sync now button, headline, needs-attention card, overview, setup checklist, storage? (storage is Settings), folders preview, latest activity, corrupt-data/reset warnings (reset has Dismiss).
- Folders: cards with labels **Local Folder**, **Remote Folder**, **Sync Conditions** + chips (mode, subfolders, types, hidden, delete-after, trash retention, encryption/encrypted names/padded sizes/hidden folder names, per-folder schedule/network/Wi-Fi/charging/battery, edit/deletion/conflict-copy propagation; `8b8c050` adds **Content verification** chip only when `propagateEdits && verifyContents`); long-press opens actions; read-only inspector sheet (Overview/Activity/Rules) with Sync now/Edit/Delete; grouped menu actions; atomic toggle/delete with fresh overlap checks.
- Rule form has **Trash retention** presets/custom (default 30, 0 = keep forever) with accurate warning copy (conditional `PUT If-Match` in place when usable ETag; otherwise trash+create; remote edit propagated to phone moves old local to trash; failure deletes nothing; retention cleanup/0 forever); under encryption: **Hide file names on server** ("Upload file names as encrypted tokens; subfolders stay visible unless folder-name hiding is on"), **Pad encrypted sizes** ("Use WDS4 4 KiB padding to hide the exact file size when possible; unknown or very large files upload unpadded (WDS3)"), **Hide folder names on server** ("Upload subfolder names as encrypted tokens; the rule's remote root stays visible") with encryption card copy: remote non-`.enc` ignored/reported not conflicts; legacy plaintext folders readable/reused; updated app + same passphrase on all devices; WDS3/WDS2 readable; padding only hides exact size when it succeeds and reveals approximate size otherwise; disabling padding makes existing padded files conflicts; folder tokens below root, root plaintext, disabling exposes token folders; disabling file hiding exposes `wds1-*` literal names and resets records; >240-char tokens fail with error, never plaintext fallback; `8b8c050`: remote `.wds-trash/` basenames hidden for any encrypted rule (token or random hex), local `.wds-trash-*` stays plaintext on device. `8b8c050` **Verify file contents** switch: title "Verify file contents", subtitle "Requires Propagate edits. Hashes visible local files each sync to catch same-size/same-mtime edits; more battery and IO", disabled unless Propagate edits is on, unchecked/reset to false when propagation is turned off, saved as `verifyContents && propagateEdits`; summary/inspector only when effective. **Keep both sides on conflicts** switch subtitle says two-way rules only and is gated/saved false on one-way rules. Conflict review dialog explains paths move to hidden trash first (remote `.wds-trash`, local `.wds-trash-*`), failure keeps files, and for encrypted rules notes server sizes are encrypted on-wire sizes with label "Server copy size (encrypted on-wire)" vs "Remote Folder copy" for non-encrypted.
- Server: Basic/Digest selector, Test connection gate snapshot, Nextcloud guidance text, inline test failure + "Trust server certificate…" TOFU SHA-256 dialog, pinned fingerprint display + forget, duplicate-account warning, stored-password unreadable handling.
- Add folder wizard (4 steps: Folders → Direction → Sync conditions → Review) with presets All/Photos & videos/Documents, file-type fields, propagation/conflict switches, per-folder conditions (schedule chips, network rows, allowed Wi-Fi names, roaming/charging/battery, notification switches), review summary, WizardFooter large-font stacking. Edit uses full scroll form + StickyActionBar.
- Remote folder picker: Modal dialog with profile name, current path, breadcrumbs, in-folder search, directory list (PROPFIND Depth 1), empty/error/retry/parent, inline New folder via MKCOL, confirm root/folder; disables browsing with clear reason if profile/password unreadable.
- Logs: search, counted outcome chips all/issues/failed/conflicts/success (deferred counts in issues), attention strip (latest 3 non-clean), day groups Today/Yesterday/date, show older pagination (30), expandable LogCards with outcome colors/labels, conflict Review button opens `ConflictReviewDialog` with per-path sides and explicit Keep local/Keep remote + destructive confirmation, Clear log confirmation.
- Settings: Appearance (System/Light/Dark), Storage & sync records summary (tracked files, tombstones, recorded local/server bytes via formatBytes), schedule, network, battery, background reliability (battery optimisation settings intent), dirty state + Apply settings summary dialog + discard confirmation + BackHandler.
- Accessibility: semantic headings, roles, stateDescription/liveRegion, item-specific action labels, decorative icons null descriptions; reduced motion disables log/list animations; theme `AppTheme.extra` colors.

---

## 8. Tests and coverage

Location: `app/src/test/java/com/webdavsync/` (pure JVM + OkHttp MockWebServer; no Robolectric). Instrumented tests live in `app/src/androidTest/java/com/webdavsync/` (compiled only; not run on host/CI).

**Current results at `8b8c050` (merged `feat/verify-contents`; local main HEAD `8b8c050` on `f3502ad` PR #1 + `727cb39` released v0.5.1; docs dirty pending commit/push/CI; version remains 0.5.1/8; v0.5.2 pending owner):** 26 suites, **500 total = 499 passed + 1 skipped** with live rclone (4/5 `LiveWebDavTest` pass, 1 rclone precondition skip), 0 failures/errors; without live env **500 total = 495 non-live passed + 5 live skipped**, 0 failures. Merged-tree `:app:testDebugUnitTest :app:lintDebug :app:lintRelease :app:assembleDebug :app:assembleDebugAndroidTest --rerun-tasks` with `WEBDAV_TEST_URL`/`USER`/`PASSWORD` against rclone was BUILD SUCCESSFUL; `lintDebug` + `lintRelease` clean. **Delta verification complete: no P0/P1**; remaining P2 notes documented below and in `REVIEW.md` §12. +32 vs v0.5.1 468: new `VerifyContentsTest` 30, `ContentHashTest` 2→3, `WebDavUrlAndCodecTest` 10→11; +12 since the 488 review pass (`VerifyContentsTest` 19→30, `WebDavUrlAndCodecTest` 10→11). Historical released v0.5.1 results at `af0315e` on `82b255e`: 25 suites, live-rclone verification **468 total = 467 passed + 1 skipped, 0 failures/errors** (4/5 `LiveWebDavTest` pass, 1 rclone precondition skip); without live env at v0.5.1 (hash-worktree XML in `/tmp/opencode/wt/hash-baseline`): 468 total = 463 passed + 5 skipped, 0 failures. Released v0.5.0 verification at `a9e9a61` with live rclone: 419 total = 418 passed + 1 skipped, 0 failures (414 non-live all pass; 4/5 `LiveWebDavTest` pass, 1 skipped on rclone `If-None-Match` precondition; without live env 414 pass + 5 skipped).

| Suite | Tests | Focus |
|---|---|---|
| `VerifyContentsTest` | 30 | `8b8c050`: opt-in verifyContents planner/engine hash mismatch in all modes, null-hash fallback, remote-change combos, requires propagateEdits/no prehash, extension-visible only, unreadable fallback, legacy migration reuses precomputed hash/no double open/unreadable not reopened, pre-hash cancellation, BASELINE creation (ambiguous PUT failure, create-both same-size, skip excluded/conflict/error/unreadable), download temp hash failure abort (plain/encrypted/replace), ambiguous PUT captured digest (plain/spooled encrypted/WDS4/plaintext digest), download plaintext hash, remote trash basename hidden for folder-name-only/content-only/folder+file encryption, random-hex collision suffix, token collision unchanged, plaintext basename kept, hidden trash retention sweep |
| `ContentHashTest` | 3 | SHA-256 known vectors; per-chunk callback aborts/propagates cancellation; streaming in bounded 64 KiB chunks without closing input |
| `HashHardeningTest` | 25 | content-hash hardening: plain upload/replace/conflict-copy records store `localHash`; encrypted WDS3/WDS4 uploads/downloads store plaintext hash; legacy migration only on strict unchanged metadata (negative cases do not overwrite/hash changed records), migrated hash catches same-run edit before replace/delete-local, expiry uses migrated hash to catch same-run edit and still deletes unchanged legacy, persisted hash triggers later late conflict; legacy null-hash replace stores new hash; same-size/same-mtime edit before replace becomes late conflict and keep-both resolves both sides; mid-replace hash guard aborts; delete-local hash mismatch keeps local/removes stale record and next run uploads (two-way) or leaves local without remote mutation (download-only); replace/keep-both downloads pass listing ETag as `expectedEtag`; upload hash reflects actually uploaded bytes when local edited during upload; expiry hash guard keeps edited/unreadable file and deletes unchanged; keep-both hash-unavailable with unknown metadata aborts fail-safe; strong ETag paths skip stat probe; replace-upload/delete-remote/KEEP_LOCAL MOVE weak/no-ETag stat re-probe confirms or aborts safely |
| `FinalReviewFixesTest` | 43 | post-upload baseline/same-size remote edit auto-download when local unchanged (old local trashed, baseline updated); upload-only remote-only ETag edit conflict; two-way both-sides same-size changed conflict; second-device edit download + baseline update, third sync no-op; weak/missing ETag remote edit downloads via fresh GET without If-Match but unknown local size/mtime conflicts; baseline integrity (failed replace-download keeps baseline and retries, both-changed conflict keeps baseline across runs, failed download after local deletion keeps baseline then retries); mid-sync local edit during replace-download or keep-both canonical restore aborts safely (keeps existing local, no trash, temp cleaned, baseline unchanged); keep-both canonical restore with unknown provider metadata succeeds via hash confirmation, aborts when hash changes mid-restore; same-size mtime-only local edit aborts safely; malformed ETag fail-closed tests (stat re-probe / replace-download); changed weak ETag same-size edit via fresh GET; mtime-only remote change; stat-unavailable; conflict-copy baseline; one-way deletion propagation; shared trash retention max/keep-forever; `.wds-trash` exclusion; stamp-only sweep; keep-both one-way ignored; cancellation persistence; temp size -1 plaintext/encrypted; resolveConflicts no profile/clear errors/identity/busy; stream-leak fixes; padding-skipped note |
| `DownloadCapTest` | 4 | exactly 8 GiB pre-GET boundary; 8 GiB+1 rejected pre-GET; unknown-size 206 total >512 MiB rejected; within-cap unknown total works |
| `DownloadResumeTest` | 40 | within-run Range resume, strong-ETag only, 200/416/provider-append restarts, strict 206/conditional-200 ETag, retries/caps, encrypted two-temp cleanup, cancellation/provider-renamed temps, replace backup/trash, conflict-copy restore, unknown-size wildcard rejection, unknown temp size, FakeRemote stat |
| `TrashTest` | 38 | trash naming + collisions + copy fallback, remote MOVE If-Match/fail-safe, no-ETag replace, replace-download backup/restore, conflict resolution partial failures, reserved names excluded, retention sweeps (stamp not mtime, 0 forever, caps, download-only, encrypted), changed-ETag downloads remote edit when local unchanged (old local trashed, baseline updated), changed-ETag still blocks delete propagation, ETag baseline stored |
| `EncryptedFoldersAndPaddingTest` | 29 | WDS4 cross-device round-trip, legacy WDS3/WDS2 accepted, pad-off WDS4 conflict, edit converts to WDS4, changed-ETag remote-only edit downloads with old copy trashed and baseline updated, unknown-size WDS3 fallback, HEAD mismatch, folder-token mixed tree + legacy reuse, planned too-long upload fails before mutation, unrelated/excluded long folders do not fail, legacy long remote folder reuse, wrong/invalid token fails loudly, duplicate logical names, encoded delete/replace/conflict paths, raw trash sweep, WDS4 Range resume |
| `FileCryptoTest` | 30 | WDS3 round-trips/legacy WDS2/tamper/truncation/sizes/policy; WDS4 bucket boundaries, accepted WDS3/WDS2/WDS4 sizes, no cleartext length, tampered length/padding/non-zero padding/forged length, MAX_PLAIN_SIZE, bounded-memory streaming, auto-detect/tampered WDS2 |
| `EncryptedNamesTest` | 9 | file/folder key domain separation + 600k folder KDF, token round-trips, 240-char limit, wrong key/plaintext/tamper rejection, unsafe names rejected, non-interchangeable tokens, legacy filename unchanged |
| `WebDavClientTest` | 65 | MockWebServer request shapes/counts: diagnostics, UTF-8 Basic, Digest, retries, redirects, error mapping, body cap, MKCOL probes + whitespace preservation, Depth-0 stat, PUT create-only+412, conditional PUT/DELETE/GET If-Match, If-Match sanity, MOVE, Range GET (200/206/412/416, Content-Range validation, strict strong response ETag validation, expectedEtag 200/206 validation incl. weak RFC 9110 comparison and malformed expected rejection), HEAD outcomes, encoding rejection, URL building |
| `PropfindParserTest` | 15 | namespaces, encoded names, propstat ordering, missing status, Nextcloud fixture, truncation/garbage, hostile linear time, 5000 entries, decoys, single unescape |
| `PlannerTest` | 23 | modes, conflicts, split rules, encrypted expected sizes (WDS3/WDS4/WDS2), tombstones, edit/delete propagation, ETag mismatch as remote-side change with mode/local-change matrix (two-way/download-only auto-download, upload-only conflict, both-changed conflict, unknown local size/mtime conservative), deletion propagation still blocked by ETag mismatch, direction-aware one-way deletion propagation, padded fallback |
| `SyncConstraintsTest` | 7 | battery/charging, strict fingerprint, expiry boundaries/decision |
| `RuleOverlapTest` | 6 | disjoint allowed, overlaps rejected, catch-all vs specific, same remote, disabled, self-edit |
| `RuleConditionsTest` | 6 | per-folder schedule/network/Wi-Fi/roaming/charging/battery/eligibility/latest-run |
| `RulesAndWorkerTest` | 8 | RuleIdentity fields (renames/filters/recursion/hidden/encryption/pad/folder/passphrase), duplicate profiles, doc identity, record membership, other-rule guard, MimeTypes, WorkerDecision |
| `SyncEngineTest` | 56 | end-to-end with fakes: upload/download/two-way, logs/ruleId/conflictInfo, 412/HEAD/unknown-size/whitespace/expiry matrix, mid-run edits/deletes/profile change, multi-rule merge, errors, encrypted cross-device/names, temp cleanup, caps, races, rename fallback, stale temps, recovery, conditional replace/delete, keep-both, conflict resolution, edit/deletion propagation |
| `SyncPresentationTest` | 9 | health precedence, latest log, review rules, dashboard, relative time, attention logs, day grouping, counts/filters, formatBytes |
| `RemoteFolderPickerTest` | 4 | breadcrumbs, parent, new-folder validation, subdirectory filter/search/sort |
| `WebDavUrlAndCodecTest` | 11 | URL validation/strip legacy credentials, codec round-trips incl. trash/pad/folder flags, `localHash` (and legacy default null) + legacy defaults, `verifyContents` legacy default false + true round-trip + not identity, TlsCertificate SHA-256 |
| `EdgeCasesTest` | 21 | absolute hrefs, missing length, non-multistatus, no-prefix XML, XXE, ISO dates, planner edges, nested trees, tree IDs, crypto chunks |
| `ExtensionFilterTest` | 5 | include/exclude/dotfiles/extension normalisation |
| `KeystoreCryptoTest` | 4 | versioned+AAD, legacy unversioned, legacy IV 0x01 fallback, tamper |
| `WebDavPathsTest` | 4 | path normalisation, traversal drop, encoding, `.enc` suffix |
| `LiveWebDavTest` (live rclone) | 5 | round-trip/unicode/empty/nested/second client, encrypted round-trip/wrong pass/tamper, missing folder/bad credentials, MKCOL idempotent, create-only precondition (all 5 skipped without live env; skips on rclone, 1 skipped in v0.5.0 live run) |

`androidTest` (compiled via `:app:assembleDebugAndroidTest`, not executed, safe on populated devices): `KeystoreCryptoInstrumentedTest` (3 tests; never deletes pre-existing production alias), `StoreInstrumentedTest` (5 tests; skips on existing app data, restores state), `MainActivitySmokeTest` (1 test).

Not covered on this host: running `androidTest` on device/KVM; real AndroidKeyStore/SAF/WorkManager/DataStore migration/TLS pinning; UI rendering/clicks; cross-run download/upload resume; replace-existing downloads on providers without rename support; live-server Range/MOVE/WDS4/folder-token behaviour (covered by MockWebServer/engine fakes only); post-upload stat fallback on real servers.

---

## 9. CI / releases

- `.github/workflows/build-apk.yml`:
  - Trigger push `main` (tags-ignore v*), pull_request, workflow_dispatch.
  - `permissions: contents: read`, concurrency cancel-in-progress.
  - SHA-pinned actions: checkout v7.0.1 (`3d3c42…`), setup-java v6.3.0 (`d1374f…`), gradle/actions/setup-gradle v6.5.0 (`d9d69b…`, validate-wrappers, cache), setup-android v4.0.4 (`be39fa…`), upload-artifact v7.0.2 (`cf430e…`).
  - Installs platforms;android-37.0 + build-tools;37.0.0.
  - `build` job: `:app:testDebugUnitTest :app:lintDebug :app:lintRelease :app:assembleDebug :app:assembleRelease :app:assembleDebugAndroidTest` (unsigned release smoke + compile-only instrumented suite), prepares `dist/webdav-sync-debug.apk` + SHA256SUMS, uploads artifacts + test/lint reports (`lint-results-debug.*`, `lint-results-release.*`).
  - Dependency verification metadata covers fresh CI caches including `androidTest` artifacts. Released v0.5.0 is at `4649bfe` (tag `v0.5.0`) — historical. **v0.5.1 released 2026-12-28 at `727cb39`** (tag `v0.5.1`; 468 tests = 467 passed + 1 skipped with live rclone / 463 passed + 5 skipped without live env; historical merged-tree live-rclone verified at `af0315e`; remote-edit delta review complete, hash hardening 3 reviews + delta verification complete). Main local HEAD is **`8b8c050`** (merged `feat/verify-contents` on `f3502ad` PR #1 + `727cb39`); PR #3 deferred; docs dirty pending commit/push/CI. `8b8c050`: 500 tests = 499 passed + 1 skipped with live rclone (4/5 live pass, 1 precondition skip) / 495 non-live passed + 5 live skipped without live env, 0 failures, 26 suites; lint debug+release clean; delta verification complete (no P0/P1; P2 notes documented); next release v0.5.2 pending owner.
  - `live-webdav` job: installs rclone via apt, starts `rclone serve webdav` on 127.0.0.1:18080 (testuser/testpass), runs `--tests 'com.webdavsync.LiveWebDavTest'`, uploads reports.
- `.github/workflows/release.yml`:
  - On tags `v*`; permissions contents: write; pinned actions; SDK install.
  - Verifies `tag vX.Y.Z` == `versionName` in `app/build.gradle.kts`; fails otherwise.
  - Validates all 4 signing secrets non-empty; decodes base64 keystore to `$RUNNER_TEMP/release.keystore`.
  - Runs `:app:testDebugUnitTest :app:lintRelease :app:assembleRelease` with signing env.
  - `apksigner verify --print-certs`: requires output to contain `CN=WebDAV Sync`; rejects if `CN=Android Debug`.
  - Copies APK to `dist/webdav-sync-<tag>.apk`, generates `SHA256SUMS`, creates GitHub release (`gh release create --generate-notes --verify-tag`), uploads artifact.
- Release verification procedure:
  ```sh
  gh run list --workflow "Build & Test" --limit 1   # watch with gh run watch <id> --exit-status in background
  gh run list --workflow Release --limit 1
  gh release view vX.Y.Z --json assets
  gh release download vX.Y.Z --dir ~/Download/webdav-sync-vX.Y.Z
  (cd ~/Download/webdav-sync-vX.Y.Z && sha256sum -c SHA256SUMS)
  bash "$ANDROID_HOME/build-tools/37.0.0/apksigner" verify --print-certs ~/Download/webdav-sync-vX.Y.Z/webdav-sync-vX.Y.Z.apk
  ```
  Also copy to `~/Download/webdav-sync-vX.Y.Z.apk` + `.SHA256SUMS`, then `notify "WebDAV Sync vX.Y.Z released" "…" 3`.
  Signed local release check for v0.5.0 (done): `assembleRelease` with private keystore succeeded; `apksigner verify --print-certs` shows V3.0 signer DN `CN=WebDAV Sync, OU=Release, O=npnpatidar, L=India, ST=India, C=IN`, SHA-256 `b56f9df1b3e937f40c8194752ef3f06732666c7a6bb9a43b85595a5ad3aa948d`. Never record private key details.

- **Dependabot PRs**: PR #1 (setup-gradle SHA bump) merged as `f3502ad` with CI green; PR #3 (Gradle wrapper + 10 deps group) is **deferred** (PR #2 wrapper-only bump was closed/superseded by #3). Regenerate `gradle/verification-metadata.xml` (incl. androidTest tasks) before ever merging PR #3.

---

## 10. Remaining work (detailed, prioritized)

> **Superseded:** old §10.2–§10.6 (trash/retention, Range-resume downloads,
> WDS4 padding + encrypted folder names, androidTest suite) are **implemented
> and tested** at `a9e9a61`, and the final review round is complete — see
> §1, §5, §6, §8 and `REVIEW.md` §9. What remains is below.

### 10.1 Current main state and releases (v0.5.1 released; `8b8c050` merged locally; v0.5.2 pending owner)
- `v0.5.0` is **released** (tag `v0.5.0` at `4649bfe`, changelog `[0.5.0]`) — historical.
- **`v0.5.1` is released 2026-12-28 at `727cb39`** (tag `v0.5.1`, changelog `[0.5.1] - 2026-12-28`, version `0.5.1`/8). Main local HEAD is **`8b8c050`** (`feat: add opt-in content verification, baseline records and trash name privacy`, merged locally on `f3502ad` PR #1 + `727cb39`; docs dirty pending commit/push/CI supervisor). PR #3 deferred. Version remains `0.5.1`/8; next release **v0.5.2 pending owner**. Docs describe v0.5.1 history plus `[Unreleased]`/`REVIEW.md` §12.
- Tests: `8b8c050` has **500 tests = 499 passed + 1 skipped with live rclone** (4/5 live pass, 1 precondition skip) / **495 non-live passed + 5 live skipped without live env**, 0 failures across 26 suites (`VerifyContentsTest` 30, `ContentHashTest` 3, `WebDavUrlAndCodecTest` 11; +32 vs v0.5.1 468; +12 since 488 review pass); `lintDebug` + `lintRelease` clean; merged-tree live-rclone verification passed. **Delta verification complete: no P0/P1**; P2 notes documented (BASELINE snapshot/diff-bytes semantics + expiry-timer reset; verifyContents dependency/visible-only/legacy fallback/laundering; local trash plaintext on device). Historical v0.5.1 live-rclone verification at `af0315e` passed — 468 total = 467 passed + 1 skipped, 0 failures across 25 suites; without live env 463 passed + 5 skipped. Released v0.5.0 baseline at `a9e9a61`: 419 total = 418 passed + 1 skipped with live rclone; signed `assembleRelease` + cert check passed.
- Remaining: supervisor commits docs, pushes `8b8c050` + docs and watches CI; owner decides on v0.5.2 (bump version/changelog, tag/release after approval).
- `v0.4.0` tag exists at `814c9fe` on origin but has **no GitHub release** — leave tag alone (predates metadata fix) or note the gap.

### 10.2 Optional next refinements / P2s
- **Newer-wins-with-backup conflict policy**: consider per-rule policy enum (`MANUAL` / `KEEP_BOTH` / `NEWER_WINS`); newer wins must still save the loser as conflict copy/trash before replacing, use conditional PUT/GET with ETag, never silent overwrite; test equal-mtime fallback (manual/keep-both).
- **Run instrumented `androidTest` on a device/KVM emulator**: suite already compiles (`KeystoreCryptoInstrumentedTest`, `StoreInstrumentedTest`, `MainActivitySmokeTest`) and is safe on populated devices; CI/host lacks KVM. Add WorkManager/SAF tests if a device runner is added.
- **Dependabot PRs**: PR #1 merged as `f3502ad` (CI green); PR #3 (Gradle wrapper + 10 deps group) is **deferred** (PR #2 closed/superseded by #3). Check `gh pr list`, regenerate `gradle/verification-metadata.xml` (incl. androidTest tasks) before merging PR #3.
- **Documented P2s / limitations**: MockWebServer `takeRequest()` without short timeout (test-only hardening); release workflow least-privilege split (workflow-level `contents: write` not narrowed); replace-existing downloads require provider rename support (copy-promote fallback intentionally not implemented); post-upload `stat` unavailable leaves baseline unknown until next listing merge; local-only same-size/same-mtime edits still invisible when Verify file contents is off (destructive paths hash-guarded; with verifyContents + propagateEdits extension-visible local files are hashed each sync); legacy migration laundering pre-existing same-size+mtime edit (verifyContents does not fix it); BASELINE records hash unseen matching files once even with verifyContents off (`syncedAt = now` starts/resets delete-after-sync timer) and snapshot metadata + local hash without proving remote bytes equal local (same-size create-both/post-recovery differing bytes can be recorded as synced; later local deletion with deletion propagation could trash the remote copy — accepted baseline semantics; unreadable local skipped); verifyContents requires Propagate edits and does not affect expiry/delete/keep-both guards (always hash-guarded), legacy null/unreadable fallback to metadata; remote trash basenames hidden under any encrypted rule while local `.wds-trash-*` siblings stay plaintext on device; download-temp hash failure is fail-closed (no null degradation); ambiguous PUT recovery requires captured uploaded-byte digest and fails closed (missing digest error; next run BASELINE); spooled pre-PUT digest residual caveat can accept pre-existing same-size object if request never sent; blank-ETag stat fallback size-only when listing mtime unknown; stat re-probe non-atomic residual race; empty quoted ETags rejected strictly; weak server ETag response requirement; expiry hash keep-skip may repeat; narrow backup→promote TOCTOU.
- **Future review rounds**: prior reports in `REVIEW.md`; §9 completed v0.5.0 final review, §10 completed remote-edit follow-up, §11 completed 3 reviews + delta verification for content-hash/weak-ETag hardening, §12 covers `feat/verify-contents` merged locally as `8b8c050` (3 reviewers no P0; delta verification complete no P0/P1; P2 notes documented). Do not add Nextcloud-specific protocols.

## 11. Known limitations / gotchas

- **No Nextcloud-specific protocols** (no OAuth, no provider chunked upload); Nextcloud setup hints in UI/README are guidance only. Don't add OAuth.
- **No resumable partial uploads** in generic WebDAV: uploads are plain PUT with retries and ambiguous-response HEAD recovery (`putWithRecovery` treats explicit 4xx like 412 as non-recoverable; preserves create-only guard). Large encrypted uploads spool to app cache.
- **Downloads:** within-run Range resume only (max 4 attempts; no cross-run partial files); strong quoted ETag only (weak/missing restarts from zero); `If-Range`+`If-Match`; 206 validates start/end/total and requires present matching strong response ETag; conditional 200 requires present matching ETag; 200/416/provider-append-ignore restart; encrypted downloads use ciphertext temp + plaintext temp, cleanup on all exits including provider-renamed temps; providers reporting temp size `-1` use bounded counted bytes. Size caps: listing size / 8 GiB absolute (exactly 8 GiB boundary) / 512 MiB unknown; WDS4 plaintext max 8 GiB − 8 MiB. `8b8c050`: download temp/plaintext hash read failure aborts fail-closed (`cannot verify content hash of downloaded <name>`) before backup/promote, cleans temp, preserves old local/baseline and creates no record (no `localHash = null` degradation). Replace-existing downloads require provider rename support: existing local file moves to local trash, temp renamed in, backup restored on failure; copy-promote fallback intentionally not implemented (clear error keeps previous file). Non-replace downloads still use copy fallback.
- **Encryption formats:** WDS3 current unpadded (600k PBKDF2), legacy WDS2 (120k), opt-in WDS4 padded (`padEncryptedSizes`, 4 KiB buckets, encrypted/authenticated length prefix, no cleartext length; unknown/oversized local size falls back WDS3 and logs a padding-skipped note; turning padding off makes existing WDS4 files conflicts). File tokens `wds1-` (legacy 120k KDF) and folder tokens `wdsd1-` (separate `webdav-sync-dirname-v1` domain, 600k, not interchangeable). Folder tokens only below plaintext rule root; 240-char limit fails safely; folder-token validation only covers directories needed by visible planned uploads/replacements/two-way conflict copies (unrelated/excluded long folders don't fail the run); legacy plaintext folders readable and reused for new files under them; undecryptable/invalid tokens fail listing loudly; duplicate logical names fail listing. All devices need updated app + same passphrase; disabling folder hiding exposes token folder names; disabling file hiding exposes `wds1-*` literal names and resets records.
- **Trash paths are raw**: remote `<ruleRoot>/.wds-trash/<UTC stamp>-<name>` (never encrypted folder path; `8b8c050`: basename hidden for **any encrypted rule** — `<stamp>-<token>` when `encryptFilenames` on, `<stamp>-<randomHex(8)>` (16 hex chars) for content-only/folder-name-only encryption; plaintext rules keep `<stamp>-<basename>`; token >200 chars falls back to random hex); local `.wds-trash-<UTC>-<name>` siblings remain plaintext on device (local-only). Reserved remote/local names `.wds-trash*`, `.wds-part-*`, `.wds-old-*` plus exact local `.wds-trash` are never synced even with includeHidden. MOVE only 201/204 succeed, never retried; failure = safe abort. Retention sweep bounded (remote max 200/run; local caps 10k entries/200k visits/depth 32), failure-tolerant, **stamp-only** (no mtime fallback; arbitrary files in `.wds-trash*` untouched; hidden random/token trash names parse the same stamp), shared per trash location using maximum days of enabled sibling rules sharing local tree or profile account+normalized remote root, any 0 disables sweep there; download-only never sweeps remote trash. Delete-after-sync expiry is direct local delete, intentionally not trashed.
- **Conflict behavior:** default leaves both originals and logs; with **Propagate edits** on (main `b82a138`+`82b255e`+`af0315e`), a remote-only edit auto-downloads in two-way/download-only rules when local is unchanged (old local → trash, baseline updated), while both-changed, upload-only remote-only, download-only local-only, unknown/0 local size/mtime without hash confirmation, and failed/conflicted paths keep conservative behavior (failed/conflicted paths keep old baseline so conflicts persist; replace-download pre-check hash mismatch/unreadable becomes late conflict preserving both sides/no trash/baseline retained, keep-both applies if enabled and repeats otherwise; mid-sync local edit or unknown metadata without hash aborts replace safely; keep-both restore succeeds with unknown provider metadata when hash matches, aborts if hash changes/unreadable); review dialog explicit choose-side moves other side to trash after confirmation (labels encrypted server sizes as encrypted on-wire sizes); keep-both copies (two-way rules only; switch gated/saved false on one-way) restore server version at original name and upload phone copy as conflict copy; resolveConflicts fails fast if sync busy, KEEP_REMOTE works without profile/password, KEEP_LOCAL gives clear unreadable-secret errors, identity rechecked before record removal; weak/no-ETag KEEP_LOCAL MOVE uses fail-closed Depth-0 stat re-probe. Automatic newer-wins not implemented.
- **Edit/deletion propagation / ETag / content hash:** depends on local mtime & remote lastModified/size/ETag baselines plus `localHash` (SHA-256 hex of local plaintext; released in v0.5.1 at `af0315e`). `b82a138`+`82b255e`: changed remote ETag vs record is a remote-side change for edit propagation (two-way/download-only auto-download when local provably unchanged; otherwise conflict) while still blocking delete propagation; failed/conflicted paths keep prior baseline; replace downloads/keep-both canonical restore pass listing ETag as expectedEtag and require compatible 200/206 response ETag (strong exact, weak RFC 9110 §8.8.3.2 weak comparison; missing/mismatch/malformed fails safely; plain new downloads null). `af0315e`: `localHash` stored for uploads (bytes actually uploaded during spool/encryption/streaming), replace uploads, conflict-copy uploads, downloads (verified plaintext temp), replace downloads, keep-both canonical downloads; one-time legacy migration hashes non-tombstone records only on strict size+mtime match (never overwrites non-null; used same run), null-hash records keep metadata fallback; replace-download pre-check compares current local hash to record/migrated hash (mismatch/unreadable late conflict; legacy null first replace by metadata + runtime hash snapshot); `downloadFile` replace guard hash match confirms content even with unknown provider metadata, hash mismatch/unreadable aborts, without hash strict metadata guard (unknown metadata aborts); delete-local propagation hash mismatch/unreadable keeps local, removes stale record, logs skip (next sync uploads local in two-way/upload-only; download-only untouched); delete-after-sync expiry hash-guarded using `effectiveBaselineHash = record.localHash ?: migratedLocalHashes[relativePath]` (legacy null-hash expired record edited same run after migration kept with record, no tombstone/deletion, content-changed log; unchanged legacy still expires/deletes; edited/unreadable kept with record, skip logged, may repeat; legacy null with no migrated hash metadata-only); weak/no-ETag replace-upload fallback (trash+create-only PUT), delete-remote MOVE, KEEP_LOCAL MOVE re-probe Depth-0 stat and fail closed on null stat/malformed expected ETag/missing-incompatible stat ETag/unknown-mismatched size/known missing-mismatched mtime (no MOVE/PUT/trash; blank-ETag stat fallback size-only when listing mtime unknown; residual non-atomic race remains; servers without working stat fail these paths safely). Weak/malformed ETags are filtered to null for all conditional paths; replace-upload fallback moves old remote to trash then create-only PUT, replace-download fresh GET without If-Match but still expectedEtag response check, delete MOVE without If-Match after stat check; empty quoted ETags rejected strictly. `8b8c050`: `verifyContents` (default false; requires propagateEdits; not identity) hashes extension-visible local files each sync when effective and planner extends localChanged only with both record/local hashes non-null (two-way/upload-only replace uploads, download-only/both changed conflict; legacy null/unreadable metadata fallback; expiry/delete/keep-both guards independent); `BASELINE` records (`direction = "BASELINE"`) for both-present unrecorded visible in-sync paths with one-time hash (skips unreadable; `syncedAt = now` starts/resets expiry timer; one-time cost even verifyContents off; snapshots metadata + local hash without proving remote bytes equal local — same-size create-both/post-recovery differing bytes can be recorded as synced, later local deletion with deletion propagation could trash remote copy — accepted baseline semantics); download temp hash failure aborts fail-closed (no null); ambiguous PUT recovery needs captured uploaded-byte digest (digest only after full copy; missing digest error `cannot confirm uploaded content hash after recovery`, next run baselines; no post-PUT live re-read; spooled pre-PUT digest residual caveat). Remaining limits: with verifyContents off, local-only same-size/same-mtime edits with remote unchanged remain invisible to planner (destructive paths hash-guarded; not proactively uploaded until metadata/remote change/transfer); legacy migration can launder pre-existing same-size+mtime edit (verifyContents does not fix it); BASELINE one-time hash cost and accepted snapshot semantics; local `.wds-trash-*` siblings remain plaintext on device; weak/no-ETag stat residual race; weak server ETag response requirement; expiry skip may repeat; narrow backup→promote TOCTOU remains. Direction-aware one-way deletion propagation: upload-only local deletion moves remote to trash and deleted remote is re-uploaded from local; download-only remote deletion moves local to trash and local deletion never mutates remote/no `.wds-trash` MKCOL; two-way both ways. `If-Match` rejects `*`/control/whitespace/malformed values client-side.
- **Deletion policy:** default never deletes remote; delete-after-sync only local with guards (hash-guarded using record or migrated baseline hash; legacy null with no migrated hash metadata-only); explicit resolution and opt-in propagation move discarded side to trash first.
- **Per-folder conditions:** checked in scheduled worker; manual Sync now bypasses them. WorkManager constraints relaxed if any active scheduled rule allows; Wi-Fi SSID may be `<unknown ssid>` without location permission → allowed-Wi-Fi lists will block with deferred log. Battery/network reads in SyncWorker use `ConnectivityManager`/sticky battery intent; lint requires API 29 guard for `NetworkCapabilities.transportInfo`.
- **UI:** `App.kt` still large single file; theme/tokens extracted; Compose previews at bottom of App.kt; `PrimaryScrollableTabRow` in inspector; `SnackbarHost` padding 76dp when form open to clear sticky bars.
- **DataStore:** singleton via `StoreDataStore`; corruption handler writes `store_reset=1` + copies corrupt prefs file to `filesDir/datastore/webdav_sync_corrupt_backup.preferences_pb`; UI shows snackbar each launch until user taps "Dismiss warning" on Home. `stateFlow` emits reset sentinel on read IOException (rather than silent empty).
- **Legacy URL migration:** `Store.load()` migrates URL-embedded credentials inside DataStore edit; aborts a profile migration if Keystore encryption fails (does not drop password); `decode()` sanitizes for display.
- **Keystore:** device-bound; versioned blobs with context AAD; legacy fallback; lint suppression for custom X509TrustManager only on TlsCertificate (TOFU fetch + pinned trust manager + default hostname verifier).
- **Workers:** `SyncWorker` foreground `dataSync` type only API 29+ (2-arg ForegroundInfo below); catches IllegalState/SecurityException for FGS refusal and logs; cancellation logs & persists partial rule state in engine. `SyncViewModel` busy observes manual unique work + periodic unique work RUNNING state; result message retained in StateFlow until consumed.
- **Testing fakes:** `EngineTestSupport.kt` FakeLocalFs/FakeRemote/InMemorySyncStore/FakeSecrets/EngineFixture; FakeRemote supports `files`, `listedSizes`, `etags`, `headOverrides`, `failPut`, `failPutAfterBody`, `beforePut`, `putReplaceResult`, `putReplaceCalls`, `deleteConditionalCalls`, MOVE/Range hooks, etc. Add new RemoteApi methods to FakeRemote or defaults break compile/tests. `8b8c050` adds open-input tracking/predicates for prehash/cancellation/hash-failure tests.
- **Testing/instrumented:** `androidTest` compiles in CI/local (`assembleDebugAndroidTest`) but is not executed (no device/KVM); tests are safe on populated devices (Keystore never deletes pre-existing production alias; Store skips on existing app data and restores state). `LiveWebDavTest` skips without the three env vars and the precondition test skips on rclone `If-None-Match` (4/5 pass in local live run).
- **Gradle:** `verification-metadata.xml` strict and complete for fresh CI incl. androidTest; adding deps requires regeneration (`--write-verification-metadata sha256` with testDebugUnitTest + assembleDebug + assembleDebugAndroidTest + assembleRelease). Wrapper distribution checksum pinned. `lint { abortOnError=true; warningsAsErrors=true; checkReleaseBuilds=true; disable = AndroidGradlePluginVersion, GradleDependency, NewerVersionAvailable, OldTargetApi }`. `buildToolsVersion = "37.0.0"`; compileSdk 37; targetSdk 36; minSdk 26; JDK 17; Kotlin 2.2.10; AGP 9.4.1; Gradle 9.6.1; Compose BOM 2026.09.00. Version `0.5.1`/`versionCode 8` (tag must match `v0.5.1`).
- **Git/release rules:** never auto-commit/push without user? Project workflow in prior sessions: commit conventional messages, push to `main`/branch, tag for release; user asked repeated implementations. Keep branch upstream `origin`. Never commit keystores or `local.properties`.
- **Notifications:** send `notify "title" "message" [priority] [topic] [tags]` (priority 3 normal, 4+ failures/owner-blocked; title <10 words, message <30 words) at milestones/release.
- **Obsolete/removed:** no `material-icons-extended`, no Hilt/Koin/Navigation-Compose/Room; no Nextcloud OAuth/chunked upload; no Obiente AGPL code copied (design inspiration only; reference clones under `/tmp/opencode/obiente-native*` may not exist next session).

---

## 12. Useful commands / diagnostics

```sh
# test counts per suite
for f in app/build/test-results/testDebugUnitTest/TEST-*.xml; do
  grep -o 'name="[^"]*" tests="[0-9]*"' "$f" | head -n1
done

# total tests quick
grep -h 'tests=' app/build/test-results/testDebugUnitTest/*.xml |
  sed 's/ timestamp.*//' |
  awk -F'"' '{s+=$4; f+=$8; e+=$10; sk+=$6} END {print "total="s" failures="f" errors="e" skipped="sk}'

# lint report errors
grep -E 'Error:' -A 5 app/build/reports/lint-results-debug.txt | head -n 60

# git state
git status --short; git log --oneline -10; git branch -vv

# CI runs
gh run list --repo npnpatidar/webdav-sync --branch main --limit 5
gh run watch <id> --repo npnpatidar/webdav-sync --exit-status --interval 20

# GitHub releases
gh release list --repo npnpatidar/webdav-sync --limit 5
gh release view v0.4.0 --repo npnpatidar/webdav-sync --json tagName,assets

# notify owner
notify "WebDAV Sync vX.Y.Z released" "Signed APK verified at ~/Download/webdav-sync-vX.Y.Z.apk." 3
```

## 13. Quick task triangle for next session

1. Confirm state: **v0.5.1 released 2026-12-28 at `727cb39`** (tag `v0.5.1`; version `0.5.1`/8); PR #1 merged as `f3502ad` (CI green; PR #3 deferred); **main local HEAD `8b8c050`** (merged `feat/verify-contents`); docs dirty pending commit/push/CI (supervisor). `8b8c050`: 500 tests = 499 passed + 1 skipped with live rclone (4/5 live pass, 1 precondition skip), 495 non-live passed + 5 live skipped without live env, 0 failures, 26 suites; lint debug+release clean; **delta verification complete: no P0/P1**, P2 notes documented. Historical v0.5.1 live-rclone verification at `af0315e` passed: 468 total = 467 passed + 1 skipped, 0 failures; released v0.5.0 baseline 419 = 418 passed + 1 skipped with live rclone / 414 pass + 5 skipped without live env. Re-run tests/lint/androidTest compile after any doc-only edit if desired.
2. Next: supervisor commits docs, pushes `8b8c050` + docs, watches CI. **v0.5.2 pending owner** (version remains 0.5.1/8 until owner approves version bump/release). Leave `v0.4.0` tag alone (no GitHub release).
3. Optional next: newer-wins-with-backup conflict policy; run `androidTest` on a device/KVM; PR #3 deferred (regenerate metadata before merging if revisited; PR #2 closed/superseded); address P2s (MockWebServer `takeRequest()` timeout, release workflow least-privilege split).

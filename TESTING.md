# Testing — WebDAV Sync

Owner priority: **data must not be lost.** Tests therefore concentrate on
the pure decision logic (planner, expiry/tombstone, overlap, filter,
crypto, parser), the real HTTP client against a fake server, end-to-end
engine behaviour against in-memory SAF/WebDAV fakes, and a live round-trip
against a real WebDAV server.

## How to run

```sh
. apk-build/env.sh
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug \
  :app:assembleDebugAndroidTest $WEBDAV_AAPT2_OVERRIDE --no-daemon
```

Pure-JVM + MockWebServer tests run everywhere (this ARM64 host included).
`:app:assembleDebugAndroidTest` compiles the instrumented suite but does
not run it (no device/KVM here or in CI).

Signed release build + certificate check:

```sh
. apk-build/env.sh
export WEBDAV_RELEASE_STORE_FILE="$HOME/.config/webdav-sync/release.keystore"
export WEBDAV_RELEASE_STORE_PASSWORD="$(cat "$HOME/.config/webdav-sync/release.password")"
export WEBDAV_RELEASE_KEY_PASSWORD="$WEBDAV_RELEASE_STORE_PASSWORD"
export WEBDAV_RELEASE_KEY_ALIAS=webdav-sync
./gradlew :app:assembleRelease :app:lintRelease $WEBDAV_AAPT2_OVERRIDE --no-daemon
bash "$ANDROID_HOME/build-tools/37.0.0/apksigner" verify --print-certs \
  app/build/outputs/apk/release/app-release.apk | grep -E "Signer|DN:|SHA-256"
```

The release certificate must show DN `CN=WebDAV Sync` (verified locally:
V3 signer `CN=WebDAV Sync, OU=Release, O=npnpatidar, L=India, ST=India,
C=IN`, SHA-256
`b56f9df1b3e937f40c8194752ef3f06732666c7a6bb9a43b85595a5ad3aa948d`), never
`CN=Android Debug`. Private key details are not recorded in docs.

### Live WebDAV server suite

`LiveWebDavTest` is skipped unless **all three** env vars are set:
`WEBDAV_TEST_URL`, `WEBDAV_TEST_USER`, `WEBDAV_TEST_PASSWORD`. A throwaway
rclone server (rclone `serve webdav`) is used locally and in CI:

```sh
mkdir -p /tmp/opencode/webdav-test-root
rclone serve webdav /tmp/opencode/webdav-test-root \
  --addr 127.0.0.1:18080 --user testuser --pass testpass &

WEBDAV_TEST_URL=http://127.0.0.1:18080 \
WEBDAV_TEST_USER=testuser WEBDAV_TEST_PASSWORD=testpass \
./gradlew :app:testDebugUnitTest $WEBDAV_AAPT2_OVERRIDE --no-daemon
```

The suite writes only under a unique `wds-live-test-<timestamp>/` folder
and deletes tracked paths deepest-first afterwards, including the top
folder. rclone ignores `If-None-Match` on PUT, so
`putRefusesToOverwriteAnExistingRemoteFileWhenServerEnforcesPreconditions`
is skipped on rclone and passes on servers that enforce preconditions
(e.g. Nextcloud); header/412 handling itself is covered by
`WebDavClientTest`.

## Current suite: 436 tests (431 non-live + 5 opt-in live)

Merged local post-v0.5.0 follow-up (`b82a138` on released v0.5.0 commit
`4649bfe`; docs pending commit): **436 tests total** across 23 suites.
Merged-tree verification without live env (`app/build/test-results/
testDebugUnitTest/TEST-*.xml` in `/tmp/opencode/wt/conflict-policy`):
**431 passed, 5 skipped, 0 failures/errors** — all 431 non-live tests pass
and all 5 `LiveWebDavTest` tests skip when the live env vars are unset
(author also reports `lintDebug` + `lintRelease` clean; main repo XML still
held the prior 419-test live baseline when these docs were updated). This
adds 17 tests over released v0.5.0 (`FinalReviewFixesTest` 28→42,
`PlannerTest` 20→23; changed-ETag tests updated in `TrashTest` 38 and
`EncryptedFoldersAndPaddingTest` 29). The
released v0.5.0 live rclone verification at `a9e9a61` was **419 tests total
= 418 passed + 1 skipped, 0 failures/errors** (all 414 non-live tests passed,
4 of 5 `LiveWebDavTest` passed, and the `If-None-Match` precondition test
skipped on rclone because rclone ignores it; Nextcloud enforces it). Without
live env that baseline was 414 pass + 5 skipped. Per-suite counts below are
read from the merged-tree `TEST-*.xml` results.

| Suite | Tests | Focus |
|---|---|---|
| `FinalReviewFixesTest` | 42 | final review regressions and post-v0.5.0 ETag-policy follow-up: post-upload ETag/mtime baseline detects same-size remote edits and auto-downloads remote-only edits when local is unchanged (old local trashed, baseline updated); upload-only remote-only ETag edit stays conflict; two-way both-sides same-size changed conflict; second-device edit downloads and updates baseline, third sync no-op; weak/missing ETag remote edit downloads via fresh GET without If-Match, but unknown local size/mtime conflicts; baseline integrity: failed replace-download keeps old baseline and retries, both-changed conflict keeps old baseline across runs, failed download after local deletion keeps baseline then retries; mid-sync local edit during replace-download/keep-both canonical restore aborts safely (keeps existing local, no trash, temp cleaned, baseline unchanged); keep-both canonical restore with unknown local snapshot metadata (size/mtime) aborts before backup with clear error; same-size mtime-only local edit during replace-download aborts safely; changed weak ETag same-size remote edit downloads via fresh GET; mtime-only remote change auto-downloads; stat-unavailable null baseline; conflict-copy baseline; direction-aware one-way deletion propagation (upload-only/download-only/two-way); weak/malformed ETags never sent for replace-upload/delete/replace-download; shared trash retention max days and keep-forever; different roots/trees do not share; exact `.wds-trash` skipped with hidden files; stamp-only sweeps leave unknown entries untouched; keep-both ignored for one-way; cancellation during upload/replace-download/sweep persists completed records; temp size `-1` for plaintext and encrypted WDS3/WDS4; conflict resolution without profile/password (KEEP_REMOTE), clear unreadable secret error (KEEP_LOCAL), identity recheck, busy fail-fast; stream leak fixes (conflict copy/local trash/download copy fallback input close + partial delete); padding-skipped note only on fallback |
| `DownloadCapTest` | 4 | listed size exactly 8 GiB not rejected pre-GET; 8 GiB+1 rejected before any GET; unknown-size 206 total above 512 MiB rejected with no target/temp; unknown-size numeric total within cap downloads small file |
| `DownloadResumeTest` | 40 | within-run Range resume: mid-stream reset resumes with `Range`/`If-Range` and leaves no temps; `200`/If-Range mismatch/weak or missing ETag restarts from zero without splicing; bounded attempts + retryable HTTP/backoff/Retry-After; malformed/wildcard `Content-Range` rejected; conditional 200/206 ETag strictness; `416` restarts once then fails; per-attempt and overall caps; provider append-ignored restart; encrypted WDS3/WDS4/WDS2 resume with two temps; wrong-passphrase/cancellation/provider-renamed temp cleanup; replace-existing backup/trash; target race; conflict-copy restore; replace-path weak ETag restart; unknown temp size counted bytes; FakeRemote stat baseline check |
| `TrashTest` | 38 | trash naming (`.wds-trash-<UTC>-<name>`, remote `.wds-trash`), local rename + verified copy fallback, collisions, remote `MOVE` `If-Match`/`Overwrite: F` + fail-safe on false/exception, no-ETag replace and replace-download trash/restore, conflict resolution failure handling, reserved/trash entries excluded even with hidden files, local/remote retention sweeps (stamp not mtime, 0 = forever, bounded caps, failures tolerated, download-only remote untouched, encrypted rules), changed-ETag downloads remote edit when local is unchanged (old local trashed, baseline updated), changed-ETag still blocks delete propagation, ETag baseline recorded |
| `EncryptedFoldersAndPaddingTest` | 29 | WDS4 padded cross-device round-trip, legacy WDS3/WDS2 accepted without conflict, pad-off rejects WDS4 as conflict, edit replaces WDS3 with WDS4, changed-ETag remote-only edit with local unchanged auto-downloads (old local copy trashed, baseline updated), unknown-size falls back WDS3, HEAD mismatch fails, folder-token tree round-trip, legacy plaintext folder readable/reused, planned too-long upload fails before network mutation, unrelated/excluded long local folders do not fail (download-only, extension-excluded two-way), legacy long plaintext remote folder reused for new uploads, wrong/invalid token fails loudly, duplicate logical names fail, encoded delete/replace/conflict paths, raw trash sweep, WDS4 Range resume under token paths |
| `FileCryptoTest` | 30 | WDS3 round-trips + legacy WDS2 decrypt, header/iteration checks, no plaintext, wrong passphrase/tamper/truncation/trailing, sizes, `PassphrasePolicy`; WDS4 bucket-boundary round-trips, accepted WDS3/WDS2/WDS4 sizes, cleartext header leaks no length/plaintext, tampered length/padding/non-zero padding/forged length rejected, `MAX_PLAIN_SIZE` cap, bounded-memory streaming, auto-detect legacy/tampered WDS2 |
| `EncryptedNamesTest` | 9 | file (`wds1-`) and folder (`wdsd1-`) key separation/iterations, token round-trips (ASCII/Unicode/emoji/spaces), 240-char limit, wrong key/plaintext null, tamper rejection, unsafe decrypted names rejected, non-interchangeable tokens, legacy file-name behaviour unchanged |
| `ExtensionFilterTest` | 5 | normalisation, include/exclude, dotfiles, no-extension, exclude wins |
| `PlannerTest` | 23 | upload/download/two-way, conflicts in all modes, same-folder split rules, encrypted expected-size conflicts (WDS3/WDS4/legacy WDS2), tombstone suppression + changed-remote re-download, edit/delete propagation planning, ETag mismatch as remote-side change with mode/local-change matrix (two-way/download-only remote-only auto-download, upload-only conflict, both-changed conflict, unknown local mtime or unknown local size conservative), deletion propagation still blocked by ETag mismatch, direction-aware one-way deletion propagation (upload-only only local deletion, download-only only remote deletion, two-way both), oversized padded expected-size fallback |
| `PropfindParserTest` | 15 | linear tokenizer parser: namespaces/prefixes, encoded names, self-closing lengths, propstat 404-before-200, missing status, Nextcloud fixture, truncation/garbage rejection, hostile-input linear time, 5000 entries, decoy properties, single XML unescape |
| `KeystoreCryptoTest` | 4 | JVM framing: versioned + context AAD, legacy unversioned decrypt, legacy blob whose random IV starts with 0x01, tamper failure |
| `WebDavPathsTest` | 4 | path normalisation, `..` traversal dropped, URL encoding (spaces, unicode), `.enc` suffix round-trip |
| `WebDavUrlAndCodecTest` | 9 | URL validation/normalisation (scheme, userinfo, query/fragment), legacy URL userinfo detection/stripping, state JSON codec round-trips incl. trash/padding/folder-name flags and legacy defaults, legacy log defaults, unknown keys, corrupt fallback |
| `SyncConstraintsTest` | 7 | charging-only, min-battery deferral (charging bypass), strict size+mtime fingerprint (unknown `-1`/missing mtime → keep), expiry boundaries, `expiryDecision` for every keep/delete precondition |
| `RuleOverlapTest` | 6 | disjoint types allowed, overlaps rejected, catch-all vs specific, same remote, disabled rules, self-edit |
| `RuleConditionsTest` | 6 | per-folder schedule due/manual-only, network/allowed Wi-Fi/roaming, charging/battery, eligibility filtering, effective global fallback, latest-run map |
| `RemoteFolderPickerTest` | 4 | breadcrumbs, parent, new-folder name validation, subdirectory filtering/search/sort/exact whitespace |
| `RulesAndWorkerTest` | 8 | `RuleIdentity` (name/enabled/expiry/conditions ignored; behaviour incl. encryption flags, padSizes, folderNames, passphrase compared), duplicate profiles count as one account, docId percent-decoding + child-grant identity + opaque authority/docId identity, record membership filters, other-rule document guard, MIME types, `WorkerDecision` mapping incl. busy/battery deferral |
| `SyncEngineTest` | 56 | end-to-end engine with fake SAF + fake remote + in-memory store: upload/download/two-way, records/logs with ruleId, 412 race, HEAD mismatch/Unsupported/Encoded/Failed, unknown local size spooling, whitespace names, expiry delete/tombstone/re-download, expiry safety matrix, mid-run rule edit/delete/profile change, multi-rule record merge, stale record prune, early-return errors, unreadable secrets, single-flight busy skip, encrypted cross-device round-trip, plaintext remote ignored, wrong passphrase temp cleanup, bounded download caps (known / 8 GiB / unknown 512 MiB), target race, rename-unsupported fallback, auto-renamed directory abort, stale temp sweep, listing failure, sibling nested dirs cache, encrypted edited during spooled upload rejected, upload response-loss recovery, conditional replace/delete with ETag/412, keep-both conflict copies, conflict resolution, edit/deletion propagation opt-in |
| `SyncPresentationTest` | 9 | health precedence (disabled before syncing), latest log ignores other/legacy unattributed logs, rules needing review, dashboard headline states, relative time across timezones, attention logs, day grouping (Today/Yesterday/date, newest first), log counts incl. deferred + filter/search combinations |
| `EdgeCasesTest` | 21 | absolute-URL hrefs normalised to paths, missing `getcontentlength` = unknown (-1), non-multistatus detection, no-prefix XML, XXE non-expansion, ISO dates, bad percent, planner edges (unknown sizes never conflict, encrypted tombstone re-downloads when remote size changed, tombstone stays for unknown remote size), nested local trees & nested remote paths (ancestor only blocks when recursive), tree-id decoding, crypto chunk tamper + exact chunk boundaries |
| `WebDavClientTest` (MockWebServer) | 62 | strict request-shape assertions: PROPFIND Depth 0/1 + UTF-8 Basic auth, Digest handshake/response, 401/403/404/405/409/413/423/429+Retry-After/503/507 mapped, 200 HTML/login and non-multistatus rejected, redirects refused (no follow, body not re-sent), malformed URL/userinfo rejected, list self-entry + 8 MiB cap, MKCOL cumulative paths/probe/trailing-slash retry/Nextcloud hint + segment whitespace preserved, Depth-0 `stat` parsing/nulls/encoding, PUT create-only + 412, conditional `putReplace`/`deleteRemoteConditional`/`openGetChecked` `If-Match` + 412, If-Match sanity (wildcard/malformed/control rejected, weak sent as header only when caller passes, blank omitted), `MOVE` (`Destination`, `Overwrite: F`, optional `If-Match`, 201/204 only, 412/409 false, never retried), Range GET (`Range`/`If-Range`/`If-Match`, `200`/`206`/412/416, wildcard/bytes `Content-Range` validation, strict response ETag match for 206 and conditional 200, weak/malformed If-Range omitted, forced-encoding rejection, status-preserving errors), HEAD outcomes, retries |
| `LiveWebDavTest` (real rclone) | 5 | byte-exact PUT/HEAD/GET round-trip incl. unicode/space names, nested dir, empty file, second client sees identical bytes; encrypted upload/download/wrong-passphrase/tamper; missing folder + bad credentials fail loudly; MKCOL idempotent; PUT-to-existing precondition (skipped on rclone, enforced on Nextcloud) |

Instrumented (`androidTest`, compiled only via `:app:assembleDebugAndroidTest`,
never run on this host/CI): `KeystoreCryptoInstrumentedTest` (3 tests:
context binding, tamper, legacy blob; never deletes a pre-existing
production Keystore alias), `StoreInstrumentedTest` (5 tests:
profile/rule/settings/secrets round-trip, record clearing, conditional
merge, fresh profiles, legacy URL migration; skips on devices with existing
app data and restores captured empty state on teardown), `MainActivitySmokeTest`
(1 test: launches resumed + `FLAG_SECURE`).

### Real bugs caught by the live suite

- rclone gzips responses when OkHttp sends `Accept-Encoding: gzip`. GET was
  transparently decompressed, **HEAD was not** — `headSize()` returned the
  compressed length (20 for a 26-byte file) and upload verification would
  have failed / recorded wrong sizes. Fix: send `Accept-Encoding: identity`,
  reject forced Content-Encoding on GET, and ignore HEAD sizes on encoded
  responses.
- rclone's WebDAV server ignores `If-None-Match` on PUT (documented above).

## Data-loss scenarios covered by tests

| Scenario | Expected | Test |
|---|---|---|
| Multi-rule run: rule 1 uploads/expires, rule 2 runs after | Rule 1's records/tombstones survive (atomic merge per rule) | `SyncEngineTest.multiRuleRunKeepsEveryRulesRecords` |
| Upload failed this run (remote copy vanished) | Expired local file is KEPT, never deleted | `SyncEngineTest.expiryKeptWhenRemoteCopyMissingAndUploadFailsThisRun` |
| Path is a conflict this run | Expired local file is KEPT | `SyncEngineTest.expiryKeptWhenFileIsInConflictThisRun` |
| Remote file missing or size changed vs record | Expired local file is KEPT (local is the only good copy) | `SyncEngineTest.expiryKeptWhenRemoteIsNoLongerListed` |
| Another enabled rule still needs the document | Expiry delete skipped | `SyncEngineTest.expiryBlockedWhenAnotherEnabledRuleStillNeedsTheSameDocument` |
| Unrelated rule with same filename | Does not block, its file is kept | `SyncEngineTest.expiryOtherRuleGuardUsesDocumentIdentityNotRelativePath` |
| Rule edited/deleted/disabled mid-run | Records not resurrected; expiry stops; deleted rule leaves no zombie records | `SyncEngineTest.ruleEditedMidRunDoesNotResurrectClearedRecords`, `ruleDeletedMidRunDoesNotLeaveZombieRecords`, `expiryStopsWhenTheRuleIsDisabledDuringTheRun` |
| Rule edited (folder/remote/filters/encryption changed) | Old records/tombstones cleared; old folder grant released if unused | UI `FolderForm` + `RuleIdentity`, `SyncEngineTest.ruleEditedMidRun…` |
| Rule deleted | Its records/tombstones are removed | UI `FoldersScreen` atomic update |
| Encrypted tombstone, another device uploaded a new version | Re-downloaded (size changed) | `EdgeCasesTest` (`plannerEncryptedTombstoneReDownloadsWhenRemoteSizeChanged`) |
| File on both sides, different size | Conflict, neither side overwritten (all modes) | `PlannerTest`, `EdgeCasesTest`, `SyncEngineTest.twoWayUploadsAndDownloadsMissingFilesAndKeepsConflicts` |
| Encrypted file edited locally | Conflict via expected on-wire size | `PlannerTest` |
| Expired download deleted locally | Not re-downloaded while remote unchanged; re-downloaded when remote size changes | `SyncEngineTest.expiredDownloadIsDeletedTombstonedNotReDownloadedAndRefreshedOnRemoteChange` |
| File edited after sync (size or mtime) | Never auto-deleted | `SyncEngineTest.expiryKeepsSameSizeEditAndDropsItsRecord`, `expiryKeepsFilesWhenProviderReportsNoMtime` |
| Symlink/dir now at recorded URI | Never deleted | `SyncEngineTest.expiryNeverDeletesADirectoryAtTheRecordsUri` |
| Timestamp before sync (clock change) | Not expired | `EdgeCasesTest` |
| Wrong passphrase / tampered / truncated encrypted file | Hard failure, no plausible plaintext written, temp cleaned | `FileCryptoTest`, `EdgeCasesTest`, `SyncEngineTest.wrongPassphraseDownloadFailsAndLeavesNoTargetOrTempBehind`, `DownloadResumeTest`, `LiveWebDavTest` |
| WDS4 padded/tampered length or padding, > `MAX_PLAIN_SIZE` | Failure, no plausible plaintext, no cleartext length in header | `FileCryptoTest` WDS4 tests, `EncryptedFoldersAndPaddingTest` |
| Interrupted download mid-stream | Resumes with Range/If-Range only on strong ETag; weak/missing ETag or `200` restarts from zero; temp cleaned on failure/cancel; conditional 200/206 requires matching response ETag | `DownloadResumeTest`, `DownloadCapTest`, `WebDavClientTest` |
| Download at/over caps | Exactly 8 GiB accepted at pre-GET check, 8 GiB+1 rejected before GET, unknown-size 512 MiB enforced via 206 total | `DownloadCapTest`, `SyncEngineTest` |
| Another device wrote a file after our listing | PUT fails on `If-None-Match: *` instead of overwriting; download target race aborts | `WebDavClientTest.putThrowsOn412`, `SyncEngineTest.uploadRejectedByCreateOnlyGuard…`, `downloadTargetRaceAbortsKeepingTheExistingFile` |
| Provider auto-renames created folders | Abort safely, no files misplaced | `SyncEngineTest.providerAutoRenamedDirectoryAbortsSafelyInsteadOfMisplacingFiles` |
| Destructive delete wants to trash old copy | Moved to `.wds-trash*` first; move failure leaves original + record untouched; retention sweep honours stamp and 0 = forever | `TrashTest`, `EncryptedFoldersAndPaddingTest` |
| Conflict resolution / deletion propagation / replace | Moves discarded or replaced copy to trash, only removes records for succeeded paths; one-way rules never mutate the opposite side | `TrashTest`, `FinalReviewFixesTest`, `EncryptedFoldersAndPaddingTest`, `SyncEngineTest` |
| Sibling rules share a trash location | Retention uses max days across enabled siblings; any 0 = keep forever disables sweep; stamp-only sweep leaves arbitrary files untouched; exact `.wds-trash` never synced even with hidden | `FinalReviewFixesTest`, `TrashTest` |
| Remote ETag changed since baseline, or same-size edit after sync | With Propagate edits on, a remote-only edit auto-downloads in two-way/download-only rules when local is unchanged (conditional GET with strong ETag, strict response validation, verified temp, old local → trash, baseline updated); both-sides-changed, upload-only remote-only, and unknown/0 local metadata stay conflicts; uploads record post-upload stat baseline when available; deletion propagation still blocked by changed ETag; failed/conflicted paths keep old baseline so retries and conflicts persist safely across runs | `FinalReviewFixesTest`, `PlannerTest`, `TrashTest`, `EncryptedFoldersAndPaddingTest`, `DownloadResumeTest` |
| Remote edit races a local edit during replace download | Mid-sync target re-check (requires known local size ≥ 0 and mtime > 0) aborts safely on changed target or unknown/unconfirmable metadata ("cannot confirm local file unchanged during download, kept existing"), keeps existing local file, creates no backup/trash, cleans temp, leaves baseline unchanged | `FinalReviewFixesTest` |
| Remote edit with Propagate edits on | Two-way/download-only remote-only edit (ETag mismatch or size/mtime) auto-downloads when local unchanged; both-changed and upload-only remote-only stay conflicts (keep-both still applies to two-way); download-only local-only stays conflict | `FinalReviewFixesTest`, `PlannerTest`, `TrashTest` |
| Weak/malformed ETags | Never used as If-Match/If-Range resume validators; remote-only size/mtime edit still auto-downloads via fresh GET without If-Match (mid-download remote changes rely on response ETag/size validation + local snapshot protection, not If-Match); replace-upload falls back to trash+create, MOVE without If-Match | `FinalReviewFixesTest`, `WebDavClientTest`, `DownloadResumeTest` |
| Cancellation mid-run | Completed records/removals persisted before rethrow and before trash sweep; temp/copy inputs closed, partial copies deleted | `FinalReviewFixesTest`, `DownloadResumeTest` |
| Wrong/too-long/invalid encrypted folder token | Fail loudly, no plaintext fallback, no network mutation; only visible planned uploads/replacements validate new folder tokens | `EncryptedFoldersAndPaddingTest`, `EncryptedNamesTest` |
| Auth failure / 404 / redirect / 200 login page during listing | Rule error, never an "empty remote" that triggers wrong uploads | `WebDavClientTest` list/redirect tests |
| Server omits `getcontentlength` or SAF `length()` is -1 | Unknown size: never a conflict, never an expiry delete | `EdgeCasesTest`, `SyncConstraintsTest`, `SyncEngineTest.unknownLocalSizeIsSpooledWithRealLengthAndRecordedUnknown` |
| MKCOL returns 403 on existing collection (live) | Confirmed via PROPFIND and tolerated; truly missing still errors | `WebDavClientTest.ensureCollection…` tests |
| Corrupt stored JSON | Fallback to defaults, raw data backed up, `corruptKeys` surfaced, no crash | `WebDavUrlAndCodecTest` |
| Credentials at rest | Android Keystore AES-GCM, versioned blob + context AAD, `allowBackup=false`, `FLAG_SECURE` | `KeystoreCrypto`, manifest, `MainActivity` |
| Server password / passphrase in logs | Never logged; unreadable secret produces a clear re-entry message | `SyncEngineTest.unreadableStoredSecrets…`, code review |
| Manual sync state on rotation/process death | Unique foreground WorkManager job monitored by `SyncViewModel` | `WorkerDecision` mapping; on-device follow-up |

## Not yet covered (needs a real device; follow-up)

- Instrumented `androidTest` suite (`KeystoreCryptoInstrumentedTest`,
  `StoreInstrumentedTest`, `MainActivitySmokeTest`): **compiled only** on
  this host and CI; not executed (no device/emulator/KVM). Run on a device
  or KVM emulator with `./gradlew :app:connectedDebugAndroidTest`. Tests are
  now safe on populated devices (Keystore tests never delete a pre-existing
  production alias; Store tests skip when app data exists and restore safely).
- SAF picker grant across reboot, permission revocation, SD-card providers,
  `DocumentFile.createFile` auto-rename behaviour on a specific OEM provider,
  and append behaviour (`openOutput` mode) behind Range resume on real SAF
  providers.
- `SafLocalFs` real implementation (pure engine logic is tested via the
  fake; SAF glue is review-verified).
- WorkManager foreground execution, battery/charging intent, Doze and
  `POST_NOTIFICATIONS` flow on Android 13–16.
- `KeystoreCrypto` round-trip on device (requires AndroidKeyStore).
- UI smoke at 360 dp / 600 dp / 840 dp, 200% font and dark mode (no
  emulator/KVM on the build host).
- Manual "Sync now" job lifecycle across process death on device.
- New v0.3.0–v0.5.0 UI paths (wizard steps, per-folder conditions form,
  conflict review dialog, theme setting, trash retention, padded-sizes and
  folder-name switches), Digest auth and certificate pinning against a live
  TLS server, and per-folder condition enforcement in SyncWorker are
  review/JVM-unit-verified only on this host (no device/emulator).
- UI-only glue paths are review-verified, not unit-tested (no Robolectric/
  Compose test dependency): snackbar event pipeline, passphrase-change
  confirmation and record clearing, settings apply/discard dialogs, SAF
  pending-grant release, `SyncWorker` `ForegroundInfo` type/order, and the
  `SyncViewModel` completion message during rotation.
- Cross-run download/upload resume: Range resume is within a single run
  only; no persistent partial files across runs, no resumable uploads and
  no generic WebDAV chunking.
- Replace-existing downloads require SAF provider rename support: the
  copy-promote fallback is intentionally not implemented, so providers that
  cannot rename fail replace-existing downloads with a clear error leaving
  the previous file intact (non-replace downloads still use copy fallback).
- Post-upload `stat` unavailable leaves the remote ETag/mtime baseline
  unknown until the next listing merge; same-size remote edits before then
  may not be detected.
- Coarse/same-size/same-mtime local edits with equal known size+mtime can
  still look unchanged to the planner; when replaced, the old local copy is
  preserved in local `.wds-trash-*`.
- Weak/missing ETag remote-only auto-download uses a fresh GET without
  `If-Match`/`If-Range`; mid-download remote changes rely on response
  ETag/size validation and local snapshot protection, not `If-Match`.
- A narrow backup→promote TOCTOU window remains possible after the pre-backup
  local snapshot check.
- No automatic newer-wins conflict policy (explicit resolution/keep-both
  only).
- Real-server verification of Range/`If-Range`/`If-Match`, Depth-0 `stat`,
  and WebDAV `MOVE` behaviour is covered by MockWebServer + engine fakes,
  not `LiveWebDavTest` (rclone does not exercise all Range/ETag edge cases).
- WDS4 padded and folder-token formats are covered by unit/engine tests;
  no live-server round-trip or cross-version migration test on a real server.
- Dependency verification metadata is committed and covers unit, debug,
  release and androidTest configurations; fresh-cache CI runs are the
  practical validation. Released v0.5.0 (`4649bfe`, tag `v0.5.0`) is released;
  post-v0.5.0 follow-up is merged locally at `b82a138` (docs pending commit;
  delta review complete; v0.5.1 release pending owner decision).

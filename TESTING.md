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
  $WEBDAV_AAPT2_OVERRIDE --no-daemon
```

Pure-JVM + MockWebServer tests run everywhere (this ARM64 host included).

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

## Current suite: 198 tests (191 pure-JVM + 5 opt-in live)

With no live env vars: 193 pass, 5 skipped. Against local rclone with live
env vars: 197 pass, 1 skipped (the precondition test above). 0 failures.

| Suite | Tests | Focus |
|---|---|---|
| `ExtensionFilterTest` | 5 | normalisation, include/exclude, dotfiles, no-extension, exclude wins |
| `PlannerTest` | 11 | upload/download/two-way, conflicts in all modes, same-folder split rules, encrypted expected-size conflicts (WDS3 + legacy WDS2), tombstone suppression + changed-remote re-download |
| `PropfindParserTest` | 15 | linear tokenizer parser: namespaces/prefixes, encoded names, self-closing lengths, propstat 404-before-200, missing status, Nextcloud fixture, truncation/garbage rejection, hostile-input linear time, 5000 entries, decoy property names |
| `KeystoreCryptoTest` | 4 | JVM framing tests for Keystore blobs: versioned + context AAD, legacy unversioned decrypt, legacy blob whose random IV starts with 0x01, tamper failure |
| `FileCryptoTest` | 16 | WDS3 round-trips (empty/1 B/64 KiB boundary/200 KB), legacy WDS2 decrypt, header/iteration checks, no plaintext in output, wrong passphrase, tamper first/later chunk, truncation, trailing bytes, bad chunk length/iterations, blank passphrase, `encryptedSize`/`encryptedSizes`, `PassphrasePolicy` |
| `WebDavPathsTest` | 4 | path normalisation, `..` traversal dropped, URL encoding (spaces, unicode), `.enc` suffix round-trip |
| `WebDavUrlAndCodecTest` | 9 | URL validation/normalisation (scheme, userinfo, query/fragment), legacy URL userinfo detection/stripping, state JSON codec round-trips, legacy log defaults, unknown keys, corrupt fallback |
| `SyncConstraintsTest` | 7 | charging-only, min-battery deferral (charging bypass), strict size+mtime fingerprint (unknown `-1`/missing mtime → keep), expiry boundaries, `expiryDecision` for every keep/delete precondition |
| `RuleOverlapTest` | 6 | disjoint types allowed, overlaps rejected, catch-all vs specific, same remote, disabled rules, self-edit |
| `RuleConditionsTest` | 6 | per-folder schedule due/manual-only, network/allowed Wi-Fi/roaming, charging/battery, eligibility filtering, effective global fallback, latest-run map |
| `RemoteFolderPickerTest` | 4 | remote-folder picker helpers: breadcrumbs, parent, new-folder name validation, subdirectory filtering/search/sort/exact whitespace |
| `RulesAndWorkerTest` | 7 | `RuleIdentity` (name/enabled/expiry ignored; behaviour + passphrase compared), duplicate profiles for same base URL+username count as one account, docId percent-decoding + child-grant identity + opaque authority/docId identity, record-belongs-to-rule filters/recursion/opaque URIs, other-rule document guard, MIME types, `WorkerDecision` mapping incl. busy/battery deferral |
| `SyncEngineTest` | 47 | end-to-end engine with fake SAF + fake remote + in-memory store: upload/download/two-way, records/logs with ruleId, 412 race, HEAD mismatch/Unsupported/Encoded/Failed, unknown local size spooling, whitespace names, expiry delete/tombstone/re-download, expiry safety (upload failure, conflict, remote unlisted, same-size edit, mtime 0, directory at URI, rule disabled mid-run, unrelated same-filename rule, other enabled rule needing document), mid-run rule edit/delete, multi-rule record merge, stale record prune, early-return errors, unreadable secrets, single-flight busy skip, encrypted cross-device round-trip, plaintext remote ignored, wrong passphrase temp cleanup, bounded download size mismatch (known size / absolute 8 GiB hard cap / unknown-size 512 MiB cap), target race, rename-unsupported fallback, auto-renamed directory abort, stale temp sweep, listing failure, two sibling nested remote directories reuse cached ancestor, encrypted file edited during spooled upload rejected, listed size above 8 GiB hard cap rejected before GET |
| `SyncPresentationTest` | 9 | health precedence (disabled before syncing), latest log ignores other/legacy unattributed logs, rules needing review, dashboard headline states, relative time across timezones, attention logs, day grouping (Today/Yesterday/date, newest first), log counts incl. deferred + filter/search combinations |
| `EdgeCasesTest` | 21 | absolute-URL hrefs normalised to paths, missing `getcontentlength` = unknown (-1), non-multistatus detection, no-prefix XML, XXE non-expansion, ISO dates, bad percent, planner edges (unknown sizes never conflict, encrypted tombstone re-downloads when remote size changed, tombstone stays for unknown remote size), nested local trees & nested remote paths (ancestor only blocks when recursive), tree-id decoding, crypto chunk tamper + exact chunk boundaries |
| `WebDavClientTest` (MockWebServer) | 39 | strict request-shape assertions: PROPFIND Depth 0/1 + UTF-8 Basic auth, 401/403/404/409/413/423/429+Retry-After/503/507 mapped, 200 HTML/login page and non-multistatus rejected, redirect diagnostics + Location/https hint, malformed URL, userinfo rejected in constructor, list requires self folder entry + 8 MiB body cap, MKCOL cumulative paths, 405-file / 403 probes before accepting, trailing-slash retry, 403-truly-missing throws with Nextcloud hint, PUT + `If-None-Match: *` + 412, GET/HEAD/DELETE, explicit HEAD outcomes (Size/Encoded/Unsupported/Failed), forced Content-Encoding rejected, identity encoding, URL decoding |
| `LiveWebDavTest` (real rclone) | 5 | byte-exact PUT/HEAD/GET round-trip incl. unicode/space names, nested dir, empty file, second client (second device) sees identical bytes; encrypted upload/download/wrong-passphrase/tamper; missing folder + bad credentials fail loudly; MKCOL idempotent; PUT-to-existing precondition (skipped on rclone, enforced on Nextcloud) |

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
| Wrong passphrase / tampered / truncated encrypted file | Hard failure, no plausible plaintext written, temp cleaned | `FileCryptoTest`, `EdgeCasesTest`, `SyncEngineTest.wrongPassphraseDownloadFailsAndLeavesNoTargetOrTempBehind`, `LiveWebDavTest` |
| Another device wrote a file after our listing | PUT fails on `If-None-Match: *` instead of overwriting; download target race aborts | `WebDavClientTest.putThrowsOn412`, `SyncEngineTest.uploadRejectedByCreateOnlyGuard…`, `downloadTargetRaceAbortsKeepingTheExistingFile` |
| Provider auto-renames created folders | Abort safely, no files misplaced | `SyncEngineTest.providerAutoRenamedDirectoryAbortsSafelyInsteadOfMisplacingFiles` |
| Auth failure / 404 / redirect / 200 login page during listing | Rule error, never an "empty remote" that triggers wrong uploads | `WebDavClientTest` list/redirect tests |
| Server omits `getcontentlength` or SAF `length()` is -1 | Unknown size: never a conflict, never an expiry delete | `EdgeCasesTest`, `SyncConstraintsTest`, `SyncEngineTest.unknownLocalSizeIsSpooledWithRealLengthAndRecordedUnknown` |
| MKCOL returns 403 on existing collection (live) | Confirmed via PROPFIND and tolerated; truly missing still errors | `WebDavClientTest.ensureCollection…` tests |
| Corrupt stored JSON | Fallback to defaults, raw data backed up, `corruptKeys` surfaced, no crash | `WebDavUrlAndCodecTest` |
| Credentials at rest | Android Keystore AES-GCM, versioned blob + context AAD, `allowBackup=false`, `FLAG_SECURE` | `KeystoreCrypto`, manifest, `MainActivity` |
| Server password / passphrase in logs | Never logged; unreadable secret produces a clear re-entry message | `SyncEngineTest.unreadableStoredSecrets…`, code review |
| Manual sync state on rotation/process death | Unique foreground WorkManager job monitored by `SyncViewModel` | `WorkerDecision` mapping; on-device follow-up |

## Not yet covered (needs a real device; follow-up)

- SAF picker grant across reboot, permission revocation, SD-card providers,
  `DocumentFile.createFile` auto-rename behaviour on a specific OEM provider.
- `SafLocalFs` real implementation (pure engine logic is tested via the
  fake; SAF glue is review-verified).
- WorkManager foreground execution, battery/charging intent, Doze and
  `POST_NOTIFICATIONS` flow on Android 13–16.
- `KeystoreCrypto` round-trip on device (requires AndroidKeyStore).
- UI smoke at 360 dp / 600 dp / 840 dp, 200% font and dark mode (no
  emulator/KVM on the build host).
- Manual "Sync now" job lifecycle across process death on device.
- New v0.3.0 UI paths (wizard steps, per-folder conditions form, conflict
  review dialog, theme setting), Digest auth and certificate pinning against
  a live TLS server, and per-folder condition enforcement in SyncWorker are
  review/JVM-unit-verified only on this host (no device/emulator).
- UI-only glue paths are review-verified, not unit-tested (no Robolectric/
  Compose test dependency): snackbar event pipeline, passphrase-change
  confirmation and record clearing, settings apply/discard dialogs, SAF
  pending-grant release, `SyncWorker` `ForegroundInfo` type/order, and the
  `SyncViewModel` completion message during rotation.
- `FileCrypto` WDS3 tests now cover 600k-iteration derivation (slower suite);
  legacy WDS2 decrypt is covered explicitly.
- Dependency verification metadata is a follow-up (wrapper checksum exists).

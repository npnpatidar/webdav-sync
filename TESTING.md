# Testing — WebDAV Sync

Owner priority: **data must not be lost.** Tests therefore concentrate on
the pure decision logic (planner, expiry/tombstone, overlap, filter,
crypto, parser), the real HTTP client against a fake server, and a live
round-trip against a real WebDAV server.

## How to run

```sh
. apk-build/env.sh
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug \
  $WEBDAV_AAPT2_OVERRIDE --no-daemon
```

Pure-JVM + MockWebServer tests run everywhere (this ARM64 host included).

### Live WebDAV server suite

`LiveWebDavTest` is skipped unless env vars are set. A throwaway rclone
server (rclone `serve webdav`, v1.76.1) is used locally:

```sh
mkdir -p /tmp/opencode/webdav-test-root
rclone serve webdav /tmp/opencode/webdav-test-root \
  --addr 127.0.0.1:18080 --user testuser --pass testpass &

WEBDAV_TEST_URL=http://127.0.0.1:18080 \
WEBDAV_TEST_USER=testuser WEBDAV_TEST_PASSWORD=testpass \
./gradlew :app:testDebugUnitTest $WEBDAV_AAPT2_OVERRIDE --no-daemon
```

The suite writes only under a unique `wds-live-test-<timestamp>/` folder
and deletes it afterwards (verified: server root is empty after a run).

## Current suite: 95 tests, 0 failures

| Suite | Tests | Focus |
|---|---|---|
| `ExtensionFilterTest` | 5 | normalisation, include/exclude, dotfiles, no-extension, exclude wins |
| `PlannerTest` | 10 | upload/download/two-way, conflicts in all modes, same-folder split rules, encrypted expected-size conflicts, tombstone suppression + changed-remote re-download |
| `PropfindParserTest` | 5 | collections vs files, `%20`/`%2B` decoding, date parsing, entities, garbage input |
| `FileCryptoTest` | 8 | WDS2 round-trips (empty/1 B/64 KiB boundary/200 KB), wrong passphrase, tamper, truncation, trailing bytes, `encryptedSize()`, blank passphrase |
| `WebDavPathsTest` | 4 | path normalisation, `..` traversal dropped, URL encoding (spaces, unicode), `.enc` suffix round-trip |
| `SyncConstraintsTest` | 6 | charging-only, min-battery deferral (charging bypass), strict size+mtime fingerprint (unknown `-1`/missing mtime → keep), expiry boundaries, `expiryDecision` for every keep/delete precondition |
| `RuleOverlapTest` | 6 | disjoint types allowed, overlaps rejected, catch-all vs specific, same remote, disabled rules, self-edit |
| `EdgeCasesTest` | 21 | absolute-URL hrefs normalised to paths, missing `getcontentlength` = unknown (-1), non-multistatus detection, no-prefix XML, XXE non-expansion, ISO dates, bad percent, planner edges (unknown sizes never conflict, encrypted tombstone re-downloads when remote size changed, tombstone stays for unknown remote size), nested local trees & nested remote paths (ancestor only blocks when recursive), tree-id decoding, crypto chunk tamper + exact chunk boundaries |
| `WebDavClientTest` (MockWebServer) | 26 | PROPFIND Depth 0/1 + Basic auth, 401/404 throw, 200 HTML/login page and non-multistatus rejected, testConnection requires 207+multistatus, MKCOL cumulative paths, 403-means-exists probe (Depth 0 then Depth 1 fallback), trailing-slash retry, 403-truly-missing throws, PUT + `If-None-Match: *` + 412, GET/HEAD/DELETE, explicit HEAD outcomes (Size/Encoded/Unsupported/Failed), connection diagnostics incl. Nextcloud 403 hint, identity encoding, redirects not followed |
| `LiveWebDavTest` (real rclone) | 4 | byte-exact PUT/HEAD/GET round-trip incl. unicode/space names, nested dir, empty file, second client (second device) sees identical bytes; encrypted upload/download/wrong-passphrase/tamper; missing folder + bad credentials fail loudly; MKCOL idempotent |

### Real bug caught by the live suite

rclone gzips responses when OkHttp sends `Accept-Encoding: gzip`. GET was
transparently decompressed, **HEAD was not** — `headSize()` returned the
compressed length (20 for a 26-byte file) and upload verification would
have failed / recorded wrong sizes. Fix: send `Accept-Encoding: identity`
and ignore HEAD sizes on encoded responses. Regression tests:
`requestsUseIdentityEncodingAndEncodedHeadIsUntrusted`,
`plainRoundTripAndSecondClientSeesSameData`.

## Data-loss scenarios covered by tests

| Scenario | Expected | Test |
|---|---|---|
| Multi-rule run: rule 1 uploads/expires, rule 2 runs after | Rule 1's records/tombstones survive (one shared list, saved per rule) | engine design, review-verified |
| Upload failed this run (remote copy vanished) | Expired local file is KEPT, never deleted | `SyncConstraintsTest.expiryDecisionKeepsUnlessEveryPreconditionHolds` (`KEEP_PROTECTED`) + engine |
| Path is a conflict this run | Expired local file is KEPT | same (`KEEP_PROTECTED`) |
| Remote file missing or size changed vs record | Expired local file is KEPT (local is the only good copy) | same (`KEEP_REMOTE_UNCONFIRMED`) |
| Another enabled rule still needs the document | Expiry delete skipped | same (`KEEP_OTHER_RULE`) + engine guard |
| Rule edited (folder/remote/filters/encryption changed) | Old records/tombstones cleared; old folder grant released if unused | UI `FolderForm` + engine `recordBelongsToRule`; review-verified |
| Rule deleted | Its records/tombstones are removed | UI `FoldersScreen`; review-verified |
| Encrypted tombstone, another device uploaded a new version | Re-downloaded (size changed) | `EdgeCasesTest.plannerEncryptedTombstoneReDownloadsWhenRemoteSizeChanged` |
| File on both sides, different size | Conflict, neither side overwritten (all modes) | `PlannerTest`, `EdgeCasesTest` |
| Encrypted file edited locally | Conflict via expected on-wire size | `PlannerTest.encryptedLocalEditWithDifferentExpectedSizeIsConflict` |
| Expired download deleted locally | Not re-downloaded while remote unchanged; re-downloaded when remote size changes | `PlannerTest.tombstonedDownloadIsNotResurrectedWhileRemoteUnchanged`, `tombstoneDoesNotBlockChangedRemote` |
| File edited after sync (size or mtime) | Never auto-deleted | `SyncConstraintsTest.unchangedFingerprintRequiresSizeAndMtimeMatch` |
| Another enabled rule still needs the file | Expiry delete skipped for that document | engine guard (`deleteExpiredLocalFiles`), review-verified |
| Timestamp before sync (clock change) | Not expired | `EdgeCasesTest.batteryAndExpiryEdges` |
| Wrong passphrase / tampered / truncated encrypted file | Hard failure, no plausible plaintext written | `FileCryptoTest`, `EdgeCasesTest`, `LiveWebDavTest` |
| Another device wrote a file after our listing | PUT fails on `If-None-Match: *` instead of overwriting; download target race aborts | `WebDavClientTest.putThrowsOn412`, engine guard |
| Auth failure / 404 / redirect / 200 login page during listing | Rule error, never an "empty remote" that triggers wrong uploads | `WebDavClientTest.listThrowsOn404…`, `listThrowsOn401…`, `redirectsAreNotFollowed`, `listRejects200HtmlLoginPage`, `listRejects200WithoutMultistatusRoot` |
| Server omits `getcontentlength` or SAF `length()` is -1 | Unknown size: never a conflict, never an expiry delete | `EdgeCasesTest.plannerUnknownSizesNeverConflict`, `SyncConstraintsTest.unchangedFingerprintIsStrictWhenUnknown` |
| MKCOL returns 403 on existing collection (live server) | Confirmed via PROPFIND and tolerated; truly missing still errors | `WebDavClientTest.ensureCollectionTolerates403ForExistingCollection`, `…RetriesWithoutTrailingSlashAfter403`, `…403ForTrulyMissingDirectoryThrows` |
| Credentials at rest | Android Keystore AES-GCM, `allowBackup=false` | `KeystoreCrypto` (device), manifest |
| Server password / passphrase in logs | Never logged | code review |

## Not yet covered (needs a real device; follow-up)

- SAF picker grant across reboot, permission revocation, SD-card providers,
  `DocumentFile.createFile` auto-rename behaviour on a specific OEM provider.
- `SyncEngine` end-to-end on-device (it uses SAF + Keystore; the pure parts
  and the HTTP client are tested, the glue is review-verified only).
- WorkManager constraint behaviour (charging / battery / Doze) — pure
  decision logic is tested; scheduling is WorkManager's.
- `KeystoreCrypto` round-trip on device (requires AndroidKeyStore).
- UI smoke at 360 dp / 600 dp / 840 dp and dark mode (no emulator on the
  build host; no KVM).

# Building an APK on this machine

Toolchain: Gradle wrapper 9.6.1, AGP 9.4.1, Kotlin 2.2.10, Compose BOM
2026.09.00, compileSdk 37 / targetSdk 36 / minSdk 26, build-tools 37.0.0,
JDK 17. This host is ARM64 NixOS, so the SDK's x86-64 `aapt2` runs via QEMU
through `apk-build/env.sh` + `apk-build/setup-env.sh` (adapted from the MCQ
`apk-build/` scripts).

```sh
cd /home/naresh/repo/webdav-sync
. apk-build/env.sh        # reuses /tmp/mcq-apk-env if present, else builds /tmp/webdav-sync-apk-env
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug \
  :app:assembleDebugAndroidTest $WEBDAV_AAPT2_OVERRIDE --no-daemon
sha256sum app/build/outputs/apk/debug/app-debug.apk
```

- `env.sh` exports `JAVA_HOME` (Nix JDK 17), `ANDROID_HOME`/`ANDROID_SDK_ROOT`
  (`~/android-sdk`, platforms android-37.0 + build-tools 37.0.0) and
  `WEBDAV_AAPT2_OVERRIDE=-Pandroid.aapt2FromMavenOverride=…/aapt2`.
- `/tmp` is volatile: after a reboot, sourcing `env.sh` re-runs
  `setup-env.sh` automatically (seconds — Nix store keeps the artefacts).
- All unit tests are pure-JVM (no Robolectric), so they run on this ARM64
  host. The instrumented `androidTest` suite lives under
  `app/src/androidTest/` and is **compiled** with `:app:assembleDebugAndroidTest`
  (also in CI); it is not run on this host or CI because there is no
  device/KVM emulator. The instrumented tests are safe on populated devices:
  Keystore tests never delete a pre-existing production alias; Store tests
  skip if app data exists and restore state on teardown.
- Debug APKs share one committed fixed debug keystore
  (`apk-build/debug.keystore`, public `android` credentials), so local and
  CI builds install over each other. Never sign a distributed release with it.
- Lint is configured with `abortOnError = true` and `warningsAsErrors = true`
  (advisory version-bump checks are disabled). Keep lint clean.

## Release signing (private key)

Release builds read signing details from environment variables (or an
untracked `keystore.properties` at the repo root):

| Environment variable | keystore.properties key | Meaning |
|---|---|---|
| `WEBDAV_RELEASE_STORE_FILE` | `storeFile` | Absolute or repo-relative path to the keystore |
| `WEBDAV_RELEASE_STORE_PASSWORD` | `storePassword` | Keystore password |
| `WEBDAV_RELEASE_KEY_ALIAS` | `keyAlias` | Key alias (currently `webdav-sync`) |
| `WEBDAV_RELEASE_KEY_PASSWORD` | `keyPassword` | Key password |

If all four are present, `:app:assembleRelease` produces a signed,
R8-minified release APK at `app/build/outputs/apk/release/app-release.apk`.
If they are absent, `assembleRelease` still runs (unsigned) as an R8 smoke
build — no debug key is ever substituted.

```sh
export WEBDAV_RELEASE_STORE_FILE="$HOME/.config/webdav-sync/release.keystore"
export WEBDAV_RELEASE_STORE_PASSWORD="$(cat "$HOME/.config/webdav-sync/release.password")"
export WEBDAV_RELEASE_KEY_PASSWORD="$WEBDAV_RELEASE_STORE_PASSWORD"
export WEBDAV_RELEASE_KEY_ALIAS=webdav-sync
./gradlew :app:assembleRelease :app:lintRelease $WEBDAV_AAPT2_OVERRIDE --no-daemon
bash "$ANDROID_HOME/build-tools/37.0.0/apksigner" verify --print-certs \
  app/build/outputs/apk/release/app-release.apk
```

On NixOS call `apksigner` through `bash` (its shebang is `/bin/bash`).
Check the output shows a V3 signer certificate with DN `CN=WebDAV Sync`
(verified locally for v0.5.0: `CN=WebDAV Sync, OU=Release, O=npnpatidar,
L=India, ST=India, C=IN`, SHA-256
`b56f9df1b3e937f40c8194752ef3f06732666c7a6bb9a43b85595a5ad3aa948d`) and
never `CN=Android Debug`. Private key details must not be committed or
recorded in docs.

The private keystore lives outside the repo (`~/.config/webdav-sync/` on
this machine, mode 600). Never commit it. Losing the key means users must
uninstall/reinstall to move to a new signing key. The release certificate
subject must contain `CN=WebDAV Sync` (the release workflow checks this and
fails if the APK is signed with `CN=Android Debug`); update both the
certificate and the workflow guard if the key is rotated. Known P2 (not
changed): the release workflow still has workflow-level `contents: write`
instead of a least-privilege split.

Dependency verification metadata (`gradle/verification-metadata.xml`) is
committed; Gradle verifies SHA-256 checksums of downloaded artifacts,
including `androidTest` artifacts (aapt2, BOMs) for fresh CI caches. The
wrapper checksum and SHA-pinned CI actions are also in place. Whenever
dependencies change, regenerate and verify (fresh-cache procedure: run the
write command including every task/configuration whose artifacts are needed,
commit added entries, then run a normal build with an empty/fresh Gradle
cache to prove metadata completeness):

```sh
./gradlew --write-verification-metadata sha256 \
  :app:testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest \
  :app:assembleRelease $WEBDAV_AAPT2_OVERRIDE --no-daemon
# then run a normal build without --write-verification-metadata
```

## CI and releases

`.github/workflows/build-apk.yml` (pinned actions, Gradle wrapper
validation + cache):

1. **build** — job runs unit tests, `lintDebug`, `lintRelease`,
   `assembleDebug`, an unsigned `assembleRelease` R8 smoke build and
   `assembleDebugAndroidTest` (compile-only instrumented suite); uploads the
   debug APK, `SHA256SUMS`, test reports and lint reports.
2. **live-webdav** — starts a throwaway `rclone serve webdav` on
   `127.0.0.1:18080` and runs `LiveWebDavTest`.

`.github/workflows/release.yml` triggers on `v*` tags:

1. Fails if the tag (`vX.Y.Z`) does not match `versionName` in
   `app/build.gradle.kts`.
2. Decodes `WEBDAV_RELEASE_KEYSTORE_BASE64` into a temp keystore and exports
   `WEBDAV_RELEASE_STORE_FILE`, `WEBDAV_RELEASE_STORE_PASSWORD`,
   `WEBDAV_RELEASE_KEY_ALIAS`, `WEBDAV_RELEASE_KEY_PASSWORD` from GitHub
   secrets.
3. Runs tests, `lintRelease`, `assembleRelease`, verifies the APK is signed
   with the release certificate (fails if signed with `CN=Android Debug`),
   creates `webdav-sync-<tag>.apk` + `SHA256SUMS`, and publishes a GitHub
   release.

Required repository secrets:

- `WEBDAV_RELEASE_KEYSTORE_BASE64` — base64 of the release keystore
- `WEBDAV_RELEASE_STORE_PASSWORD`
- `WEBDAV_RELEASE_KEY_ALIAS`
- `WEBDAV_RELEASE_KEY_PASSWORD`

On a normal x86-64 host/CI no `aapt2` override is needed: set
`ANDROID_HOME`, install `platforms;android-37.0` + `build-tools;37.0.0`,
run the same Gradle tasks.

# Building an APK on this machine

Toolchain (same proven setup as the reference MCQ project, whose repo is
read-only for this work): Gradle wrapper 9.6.1, AGP 9.4.1, Kotlin 2.2.10,
Compose BOM 2026.09.00, compileSdk 37 / targetSdk 36 / minSdk 26, JDK 17.
This host is ARM64 NixOS, so the SDK's x86-64 `aapt2` runs via QEMU through
`apk-build/env.sh` + `apk-build/setup-env.sh` (adapted from MCQ
`apk-build/`, to which they are faithful copies modulo names).

```sh
cd /home/naresh/repo/webdav-sync
. apk-build/env.sh        # reuses /tmp/mcq-apk-env if present, else builds /tmp/webdav-sync-apk-env
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug \
  $WEBDAV_AAPT2_OVERRIDE --no-daemon
sha256sum app/build/outputs/apk/debug/app-debug.apk
```

- `env.sh` exports `JAVA_HOME` (Nix JDK 17), `ANDROID_HOME`/`ANDROID_SDK_ROOT`
  (`~/android-sdk`, platforms android-37.0 + build-tools 37.0.0) and
  `WEBDAV_AAPT2_OVERRIDE=-Pandroid.aapt2FromMavenOverride=…/aapt2`.
- `/tmp` is volatile: after a reboot, sourcing `env.sh` re-runs
  `setup-env.sh` automatically (seconds — Nix store keeps the artefacts).
- No `gradle/verification-metadata.xml` exists in this repo, so
  `--dependency-verification=lenient` (needed by the old MCQ checkout) is
  **not** used here.
- All unit tests are pure-JVM (no Robolectric), so they run on this ARM64
  host; there are no instrumented tests yet.
- Debug APKs share one committed fixed debug keystore
  (`apk-build/debug.keystore`, public `android` credentials), so local and
  CI builds install over each other. Never sign a distributed release with it.

On a normal x86-64 host/CI no override is needed: set `ANDROID_HOME`, install
`platforms;android-37.0` + `build-tools;37.0.0`, run the same Gradle tasks.
`.github/workflows/build-apk.yml` does exactly this and uploads `app-debug.apk`.

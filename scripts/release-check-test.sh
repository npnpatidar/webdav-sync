#!/usr/bin/env bash
#
# release-check-test.sh — fast self-tests for scripts/release-check.sh.
#
# Runs entirely against temporary fixture roots and stub binaries
# (gradlew/apksigner/rclone/curl); no real Gradle, Android SDK, rclone or
# network access is needed.
#
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)"
CHECK="$SCRIPT_DIR/release-check.sh"
ORIG_PATH="$PATH"

if [ ! -f "$CHECK" ]; then
  echo "release-check-test: missing $CHECK" >&2
  exit 1
fi

WORK_BASE="${TMPDIR:-/tmp}"
WORK="$(mktemp -d "$WORK_BASE/release-check-test.XXXXXX")"

cleanup_work() {
  local rc=$?
  trap - EXIT INT TERM HUP
  rm -rf "$WORK" 2>/dev/null || true
  exit "$rc"
}
trap cleanup_work EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
trap 'exit 129' HUP

TESTS_PASSED=0
TESTS_FAILED=0

pass() {
  TESTS_PASSED=$((TESTS_PASSED + 1))
  printf 'ok - %s\n' "$1"
}

fail() {
  TESTS_FAILED=$((TESTS_FAILED + 1))
  printf 'not ok - %s\n' "$1" >&2
}

OUT=""
RC=0

dump_out() {
  printf '%s\n' "$OUT" | sed 's/^/    | /' >&2
}

assert_rc() {
  local expected="$1" label="$2"
  if [ "$RC" -eq "$expected" ]; then
    pass "$label"
  else
    fail "$label (expected exit $expected, got $RC)"
    dump_out
  fi
}

assert_contains() {
  local label="$1" needle="$2"
  case "$OUT" in
    *"$needle"*) pass "$label" ;;
    *)
      fail "$label (missing: $needle)"
      dump_out
      ;;
  esac
}

assert_not_contains() {
  local label="$1" needle="$2"
  case "$OUT" in
    *"$needle"*)
      fail "$label (unexpected: $needle)"
      dump_out
      ;;
    *) pass "$label" ;;
  esac
}

assert_file_contains() {
  local label="$1" file="$2" needle="$3"
  if [ -f "$file" ] && grep -Fq -- "$needle" "$file"; then
    pass "$label"
  else
    fail "$label (file $file missing or lacks: $needle)"
    if [ -f "$file" ]; then
      sed 's/^/    | /' "$file" >&2
    fi
  fi
}

# Create a complete passing fixture and export stub environment for it.
new_fixture() {
  FIX="$(mktemp -d "$WORK/fix.XXXXXX")"
  mkdir -p \
    "$FIX/app" \
    "$FIX/app/build/test-results/testDebugUnitTest" \
    "$FIX/app/build/outputs/apk/release" \
    "$FIX/apk-build" \
    "$FIX/bin"

  cat > "$FIX/app/build.gradle.kts" <<'EOF'
android {
    defaultConfig {
        versionCode = 42
        versionName = "1.2.3"
    }
}
EOF

  cat > "$FIX/CHANGELOG.md" <<'EOF'
# Changelog

## [Unreleased]

- Unreleased development notes.

## [1.2.3] - 2026-01-01

### Added
- Release checklist fixture notes.
EOF

  for doc in README.md PLAN.md HANDOFF.md TESTING.md; do
    cat > "$FIX/$doc" <<EOF
# $doc

Current version: 1.2.3 (fixture).
EOF
  done

  cat > "$FIX/app/build/test-results/testDebugUnitTest/TEST-com.webdavsync.SampleTest.xml" <<'EOF'
<?xml version="1.0" encoding="UTF-8"?>
<testsuite name="com.webdavsync.SampleTest" tests="10" skipped="1" failures="0" errors="0" time="1.0">
  <testcase name="one" classname="com.webdavsync.SampleTest" time="0.1"/>
</testsuite>
EOF

  printf 'fake release apk fixture\n' > "$FIX/app/build/outputs/apk/release/app-release.apk"

  mkdir -p "$FIX/fake-jdk/bin" "$FIX/fake-sdk/build-tools/37.0.0"
  printf '#!/bin/sh\nexit 0\n' > "$FIX/fake-jdk/bin/java"
  printf '#!/bin/sh\nexit 0\n' > "$FIX/fake-aapt2"
  printf '#!/bin/sh\nexit 0\n' > "$FIX/fake-sdk/build-tools/37.0.0/aapt2"
  chmod +x "$FIX/fake-jdk/bin/java" "$FIX/fake-aapt2" "$FIX/fake-sdk/build-tools/37.0.0/aapt2"

  cat > "$FIX/apk-build/env.sh" <<EOF
export JAVA_HOME="$FIX/fake-jdk"
export ANDROID_HOME="$FIX/fake-sdk"
export ANDROID_SDK_ROOT="$FIX/fake-sdk"
export WEBDAV_AAPT2_OVERRIDE="-Pandroid.aapt2FromMavenOverride=$FIX/fake-aapt2"
if [ -n "\${ENV_MARKER:-}" ]; then
  printf 'sourced\n' >> "\$ENV_MARKER"
fi
EOF

  cat > "$FIX/gradlew" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
log="${GRADLE_ARG_LOG:-/dev/null}"
{
  printf 'ARGS=%s\n' "$*"
  printf 'AAPT2=%s\n' "${WEBDAV_AAPT2_OVERRIDE:-}"
  printf 'LIVE_URL=%s\n' "${WEBDAV_TEST_URL:-}"
  printf 'LIVE_USER=%s\n' "${WEBDAV_TEST_USER:-}"
  printf 'LIVE_PASS=%s\n' "${WEBDAV_TEST_PASSWORD:-}"
} >> "$log"
if [[ " $* " == *" --tests "* ]]; then
  if [ "${GRADLE_LIVE_EXIT:-0}" -ne 0 ]; then
    echo "stub gradle: live test failure" >&2
    exit "${GRADLE_LIVE_EXIT}"
  fi
  mkdir -p app/build/test-results/testDebugUnitTest
  rm -f app/build/test-results/testDebugUnitTest/TEST-*.xml
  cat > app/build/test-results/testDebugUnitTest/TEST-com.webdavsync.LiveWebDavTest.xml <<'XML'
<?xml version="1.0" encoding="UTF-8"?>
<testsuite name="com.webdavsync.LiveWebDavTest" tests="5" skipped="1" failures="0" errors="0" time="1.0">
  <testcase name="live" classname="com.webdavsync.LiveWebDavTest" time="0.1"/>
</testsuite>
XML
  exit 0
fi
if [ "${GRADLE_EXIT:-0}" -ne 0 ]; then
  echo "stub gradle: failure" >&2
  exit "${GRADLE_EXIT}"
fi
exit 0
EOF
  chmod +x "$FIX/gradlew"

  cat > "$FIX/bin/apksigner" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
log="${APKSIGNER_LOG:-/dev/null}"
{
  printf 'SIGNER=%s\n' "$0"
  printf 'ARGS=%s\n' "$*"
} >> "$log"
if [ -n "${APKSIGNER_FAIL:-}" ]; then
  echo "stub apksigner: verification failed" >&2
  exit 1
fi
format="${FAKE_SIGNER_FORMAT:-legacy}"
cn="${FAKE_CERT_CN:-WebDAV Sync}"
sha="${FAKE_CERT_SHA:-b56f9df1b3e937f40c8194752ef3f06732666c7a6bb9a43b85595a5ad3aa948d}"
sha1="d410be0759828a418b40d6b9c60f162e133e6f51"
md5="47eb2e155b960f0e83ef9ef310a0a621"
case "$format" in
  legacy)
    printf 'Signer #1 certificate DN: CN=%s, OU=Release, O=Test, L=Test, C=IN\n' "$cn"
    printf 'Signer #1 certificate SHA-256 digest: %s\n' "$sha"
    ;;
  v3)
    printf 'V3.0 Signer: certificate DN: CN=%s, OU=Release, O=Test, L=Test, C=IN\n' "$cn"
    printf 'V3.0 Signer: certificate SHA-256 digest: %s\n' "$sha"
    printf 'V3.0 Signer: certificate SHA-1 digest: %s\n' "$sha1"
    printf 'V3.0 Signer: certificate MD5 digest: %s\n' "$md5"
    ;;
  mixed)
    printf 'Signer #1 certificate DN: CN=%s, OU=Release, O=Test, L=Test, C=IN\n' "$cn"
    printf 'Signer #1 certificate SHA-256 digest: %s\n' "$sha"
    printf 'V3.0 Signer: certificate DN: CN=%s, OU=Release, O=Test, L=Test, C=IN\n' "$cn"
    printf 'V3.0 Signer: certificate SHA-256 digest: %s\n' "$sha"
    printf 'V3.0 Signer: certificate SHA-1 digest: %s\n' "$sha1"
    printf 'V3.0 Signer: certificate MD5 digest: %s\n' "$md5"
    ;;
  sha1only)
    printf 'Signer #1 certificate DN: CN=%s, OU=Release, O=Test, L=Test, C=IN\n' "$cn"
    printf 'Signer #1 certificate SHA-1 digest: %s\n' "$sha1"
    printf 'Signer #1 certificate MD5 digest: %s\n' "$md5"
    ;;
  none)
    printf 'Verified using v3 scheme (APK Signature Scheme v3): true\n'
    ;;
  *)
    echo "stub apksigner: unknown FAKE_SIGNER_FORMAT=$format" >&2
    exit 2
    ;;
esac
EOF
  chmod +x "$FIX/bin/apksigner"

  cat > "$FIX/bin/rclone" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
if [ -n "${RCLONE_PID_FILE:-}" ]; then
  printf '%s\n' "$$" > "$RCLONE_PID_FILE"
fi
if [ -n "${RCLONE_LOG:-}" ]; then
  printf '%s\n' "$*" >> "$RCLONE_LOG"
fi
if [ -n "${RCLONE_ROOT_FILE:-}" ]; then
  printf '%s\n' "${3:-}" > "$RCLONE_ROOT_FILE"
fi
if [ "${RCLONE_IGNORE_TERM:-0}" = "1" ]; then
  trap '' TERM
  exec sleep 300
fi
exec sleep 300
EOF
  chmod +x "$FIX/bin/rclone"

  cat > "$FIX/bin/curl" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
if [ -n "${CURL_LOG:-}" ]; then
  printf '%s\n' "$*" >> "$CURL_LOG"
fi
case "${CURL_MODE:-ok}" in
  timeout)
    printf 'curl: (28) Operation timed out after 2000 milliseconds\n' >&2
    exit 28
    ;;
  fail)
    printf 'curl: (22) The requested URL returned error: 500\n' >&2
    printf '500'
    exit 22
    ;;
  badstatus)
    printf '404'
    exit 0
    ;;
  *)
    printf '207'
    exit 0
    ;;
esac
EOF
  chmod +x "$FIX/bin/curl"

  export PATH="$FIX/bin:$ORIG_PATH"
  export APKSIGNER="$FIX/bin/apksigner"
  unset ANDROID_HOME ANDROID_SDK_ROOT JAVA_HOME WEBDAV_AAPT2_OVERRIDE 2>/dev/null || true
  export GRADLE_ARG_LOG="$FIX/gradle-args.log"
  export APKSIGNER_LOG="$FIX/apksigner.log"
  export RCLONE_LOG="$FIX/rclone.log"
  export RCLONE_PID_FILE="$FIX/rclone.pid"
  export RCLONE_ROOT_FILE="$FIX/rclone.root"
  export CURL_LOG="$FIX/curl.log"
  export ENV_MARKER="$FIX/env.marker"
  export FAKE_CERT_CN="WebDAV Sync"
  export FAKE_CERT_SHA="b56f9df1b3e937f40c8194752ef3f06732666c7a6bb9a43b85595a5ad3aa948d"
  unset FAKE_SIGNER_FORMAT GRADLE_EXIT GRADLE_LIVE_EXIT APKSIGNER_FAIL 2>/dev/null || true
  unset RELEASE_CHECK_EXPECTED_CN 2>/dev/null || true
  unset WEBDAV_RELEASE_STORE_FILE WEBDAV_RELEASE_STORE_PASSWORD \
    WEBDAV_RELEASE_KEY_ALIAS WEBDAV_RELEASE_KEY_PASSWORD 2>/dev/null || true
  unset CURL_MODE RCLONE_IGNORE_TERM RELEASE_CHECK_AMBIENT_ENV \
    RELEASE_CHECK_LIVE_READY_ATTEMPTS RELEASE_CHECK_LIVE_READY_INTERVAL \
    RELEASE_CHECK_LIVE_STOP_TENTHS 2>/dev/null || true
}

run_check() {
  local root="$1"; shift
  OUT=""
  RC=0
  set +e
  OUT="$("$CHECK" --root "$root" "$@" 2>&1)"
  RC=$?
  set -e
}

# ---- 1. Help and argument errors ------------------------------------------

run_help() {
  OUT=""
  RC=0
  set +e
  OUT="$("$CHECK" --help 2>&1)"
  RC=$?
  set -e
}
run_help
assert_rc 0 "help exits 0"
assert_contains "help lists options" "--expected-cn"
assert_contains "help documents expected CN env" "RELEASE_CHECK_EXPECTED_CN"
assert_contains "help documents skip flags" "--skip-build"
assert_contains "help documents exit codes" "Exit status"

set +e
OUT="$("$CHECK" --does-not-exist 2>&1)"
RC=$?
set -e
assert_rc 2 "unknown option exits 2"
assert_contains "unknown option explains usage" "unknown option"

set +e
OUT="$("$CHECK" --root "$WORK/does-not-exist" 2>&1)"
RC=$?
set -e
assert_rc 2 "missing root exits 2"

# ---- 2. Full passing fixture (Gradle, live, APK, env override) ------------

new_fixture
run_check "$FIX" --tag v1.2.3
assert_rc 0 "full fixture with matching tag passes"
assert_contains "version parsed" "versionName=1.2.3 versionCode=42"
assert_contains "tag matches" "tag v1.2.3 matches versionName 1.2.3"
assert_contains "changelog checked" "CHANGELOG.md has a non-empty section for 1.2.3"
assert_contains "docs checked" "README.md PLAN.md HANDOFF.md TESTING.md mention 1.2.3"
assert_contains "unit counts parsed" "tests=10 passed=9 failures=0 errors=0 skipped=1 suites=1"
assert_contains "repo not git warns" "not a git work tree"
assert_contains "live result parsed" "tests=5 passed=4 failures=0 errors=0 skipped=1 suites=1"

assert_file_contains "gradle env.sh sourced" "$FIX/env.marker" "sourced"
assert_file_contains "gradle receives tasks" "$FIX/gradle-args.log" ":app:testDebugUnitTest :app:lintDebug :app:lintRelease :app:assembleDebug :app:assembleDebugAndroidTest"
assert_file_contains "gradle receives aapt2 override" "$FIX/gradle-args.log" "-Pandroid.aapt2FromMavenOverride=$FIX/fake-aapt2"
assert_file_contains "live gradle receives filter" "$FIX/gradle-args.log" "--tests com.webdavsync.LiveWebDavTest"
assert_file_contains "live gradle receives URL" "$FIX/gradle-args.log" "LIVE_URL=http://127.0.0.1:"
assert_file_contains "live gradle receives user" "$FIX/gradle-args.log" "LIVE_USER=testuser"
assert_file_contains "rclone serve args" "$FIX/rclone.log" "serve webdav"
assert_file_contains "rclone addr localhost" "$FIX/rclone.log" "--addr 127.0.0.1:"
assert_file_contains "rclone test user" "$FIX/rclone.log" "--user testuser"
assert_file_contains "rclone test password arg" "$FIX/rclone.log" "--pass testpass"
assert_file_contains "curl readiness probe" "$FIX/curl.log" "-X PROPFIND"
assert_not_contains "output never prints test password" "testpass"
assert_contains "apk hash printed" "APK SHA-256:"

if [ -f "$FIX/apksigner.log" ] && grep -Fq -- "--print-certs" "$FIX/apksigner.log"; then
  pass "apksigner invoked with --print-certs"
else
  fail "apksigner invoked with --print-certs"
fi
assert_contains "apksigner cert CN match" "certificate CN 'WebDAV Sync' matches"
assert_contains "apksigner cert sha printed" "Cert SHA-256: $FAKE_CERT_SHA"

if [ -f "$FIX/rclone.pid" ]; then
  rclone_pid="$(cat "$FIX/rclone.pid")"
  if kill -0 "$rclone_pid" 2>/dev/null; then
    fail "rclone process cleaned up after live test"
    kill "$rclone_pid" 2>/dev/null || true
  else
    pass "rclone process cleaned up after live test"
  fi
else
  fail "rclone pid file was written"
fi
if [ -f "$FIX/rclone.root" ] && [ ! -e "$(cat "$FIX/rclone.root")" ]; then
  pass "live WebDAV temp directory cleaned up"
else
  fail "live WebDAV temp directory cleaned up"
fi

expected_sha="$(sha256sum "$FIX/app/build/outputs/apk/release/app-release.apk" | awk '{print $1}')"
assert_contains "APK sha256 matches file" "APK SHA-256: $expected_sha"

# Report contents.
run_check "$FIX" --tag v1.2.3 --report "$FIX/release-report.txt"
assert_rc 0 "report run passes"
if [ -f "$FIX/release-report.txt" ]; then
  pass "report file written"
  assert_file_contains "report has header" "$FIX/release-report.txt" "# Release check report"
  assert_file_contains "report has version" "$FIX/release-report.txt" "Version: 1.2.3 (versionCode 42)"
  assert_file_contains "report has APK sha" "$FIX/release-report.txt" "APK SHA-256: $expected_sha"
  assert_file_contains "report has pass checklist" "$FIX/release-report.txt" "[PASS] Unit test results"
  assert_file_contains "report has summary" "$FIX/release-report.txt" "Summary:"
  if grep -Fq -- "testpass" "$FIX/release-report.txt"; then
    fail "report never contains test password"
  else
    pass "report never contains test password"
  fi
else
  fail "report file written"
fi

# ---- 3. Version/tag/changelog/docs failures and allow-unreleased ----------

new_fixture
run_check "$FIX" --tag v9.9.9 --skip-live
assert_rc 1 "tag mismatch fails"
assert_contains "tag mismatch message" "does not match v<versionName>"

new_fixture
run_check "$FIX" --tag not-a-tag --skip-live
assert_rc 1 "malformed tag fails"
assert_contains "malformed tag message" "invalid tag format"

new_fixture
cat > "$FIX/CHANGELOG.md" <<'EOF'
# Changelog

## [Unreleased]

- dev
EOF
run_check "$FIX" --skip-live
assert_rc 1 "missing changelog section fails"
assert_contains "changelog failure names file" "CHANGELOG.md has no section for 1.2.3"

new_fixture
cat > "$FIX/CHANGELOG.md" <<'EOF'
# Changelog

## [1.2.3] - 2026-01-01

## [1.2.2] - 2025-12-01

- older
EOF
run_check "$FIX" --skip-live
assert_rc 1 "empty changelog section fails"
assert_contains "empty changelog message" "section for 1.2.3 is empty"

new_fixture
for doc in README.md PLAN.md HANDOFF.md TESTING.md; do
  printf '# %s\n\nNo version here.\n' "$doc" > "$FIX/$doc"
done
run_check "$FIX" --skip-live
assert_rc 1 "stale docs fail"
assert_contains "docs failure lists README" "README.md"
assert_contains "docs failure lists TESTING" "TESTING.md"
assert_contains "docs failure action hint" "--skip-docs-version"

run_check "$FIX" --skip-live --skip-docs-version
assert_rc 0 "--skip-docs-version skips freshness"
assert_contains "docs skip recorded" "[SKIP] Docs freshness"

new_fixture
cat > "$FIX/CHANGELOG.md" <<'EOF'
# Changelog

## [Unreleased]

- dev only
EOF
for doc in README.md PLAN.md HANDOFF.md TESTING.md; do
  printf '# %s\n\nNo version here.\n' "$doc" > "$FIX/$doc"
done
run_check "$FIX" --tag v9.9.9 --allow-unreleased --skip-live
assert_rc 0 "--allow-unreleased relaxes tag/changelog/docs version checks"
assert_contains "allow-unreleased tag warning" "[WARN] Tag consistency"
assert_contains "allow-unreleased changelog warning" "[WARN] Changelog section"
assert_contains "allow-unreleased docs warning" "[WARN] Docs freshness"

# ---- 4. Test XML parsing, skip-build, skip-gradle -------------------------

new_fixture
cat > "$FIX/app/build/test-results/testDebugUnitTest/TEST-com.webdavsync.SampleTest.xml" <<'EOF'
<testsuite name="com.webdavsync.BadTest" tests="10" skipped="1" failures="2" errors="0">
  <testcase name="bad" classname="com.webdavsync.BadTest" time="0.1"/>
</testsuite>
EOF
run_check "$FIX" --skip-build --skip-live --skip-apk
assert_rc 1 "test XML failures fail"
assert_contains "test failure counts printed" "tests=10 passed=7 failures=2 errors=0 skipped=1"

new_fixture
cat > "$FIX/app/build/test-results/testDebugUnitTest/TEST-com.webdavsync.SampleTest.xml" <<'EOF'
<testsuite name="com.webdavsync.BadTest" tests="4" skipped="0" failures="0" errors="3">
  <testcase name="bad" classname="com.webdavsync.BadTest" time="0.1"/>
</testsuite>
EOF
run_check "$FIX" --skip-build --skip-live --skip-apk
assert_rc 1 "test XML errors fail"
assert_contains "test errors counts printed" "tests=4 passed=1 failures=0 errors=3 skipped=0"

new_fixture
rm -rf "$FIX/app/build/test-results/testDebugUnitTest"
run_check "$FIX" --skip-build --skip-live --skip-apk
assert_rc 1 "missing test XML fails under --skip-build"
assert_contains "missing test XML actionable" "missing TEST-*.xml"

# --skip-build must not run Gradle but still parses XML.
new_fixture
run_check "$FIX" --skip-build --skip-live --skip-apk
assert_rc 0 "--skip-build passes with existing XML"
if [ ! -f "$FIX/gradle-args.log" ]; then
  pass "--skip-build does not invoke Gradle"
else
  fail "--skip-build does not invoke Gradle"
fi

# --skip-gradle skips XML checking even when results are absent.
new_fixture
rm -rf "$FIX/app/build/test-results/testDebugUnitTest"
run_check "$FIX" --skip-gradle --skip-live --skip-apk
assert_rc 0 "--skip-gradle skips Gradle and XML checks"
assert_contains "skip-gradle recorded" "[SKIP] Gradle tests/lint/build"
assert_contains "skip-gradle XML recorded" "[SKIP] Unit test results"

# Release signing configuration adds assembleRelease without being required.
new_fixture
cat > "$FIX/keystore.properties" <<'EOF'
storeFile=/tmp/does-not-exist.keystore
storePassword=dummy
keyAlias=dummy
keyPassword=dummy
EOF
run_check "$FIX" --skip-live --skip-apk
assert_rc 0 "release signing config run passes (no real signing in self-test)"
assert_file_contains "release assemble added when signing configured" "$FIX/gradle-args.log" ":app:assembleRelease"

# Multiple XML files are summed.
new_fixture
cat > "$FIX/app/build/test-results/testDebugUnitTest/TEST-com.webdavsync.SecondTest.xml" <<'EOF'
<testsuite name="com.webdavsync.SecondTest" tests="5" skipped="0" failures="0" errors="0"/>
EOF
run_check "$FIX" --skip-build --skip-live --skip-apk
assert_rc 0 "multiple XML files pass"
assert_contains "multiple XML summed" "tests=15 passed=14 failures=0 errors=0 skipped=1 suites=2"

# ---- 5. Live WebDAV matrix cleanup on failure and missing rclone -----------

new_fixture
export GRADLE_LIVE_EXIT=1
run_check "$FIX" --skip-apk
unset GRADLE_LIVE_EXIT
assert_rc 1 "live Gradle failure fails checklist"
assert_contains "live failure message" "LiveWebDavTest Gradle run failed"
if [ -f "$FIX/rclone.pid" ]; then
  rclone_pid="$(cat "$FIX/rclone.pid")"
  if kill -0 "$rclone_pid" 2>/dev/null; then
    fail "rclone process cleaned up after live failure"
    kill "$rclone_pid" 2>/dev/null || true
  else
    pass "rclone process cleaned up after live failure"
  fi
else
  fail "rclone launched before live failure"
fi
if [ -f "$FIX/rclone.root" ] && [ ! -e "$(cat "$FIX/rclone.root")" ]; then
  pass "live temp directory cleaned up after failure"
else
  fail "live temp directory cleaned up after failure"
fi

new_fixture
run_check "$FIX" --skip-live --skip-build --skip-apk
assert_rc 0 "--skip-live skips live matrix"
assert_contains "skip-live recorded" "[SKIP] Live WebDAV matrix: --skip-live"

# Missing rclone: use a minimal PATH with only the commands static checks need.
new_fixture
MINBIN="$FIX/minbin"
mkdir -p "$MINBIN"
for cmd in bash dirname sed head awk; do
  ln -s "$(command -v "$cmd")" "$MINBIN/$cmd"
done
set +e
OUT="$(PATH="$MINBIN" "$CHECK" --root "$FIX" --skip-apk --skip-docs-version 2>&1)"
RC=$?
set -e
assert_rc 1 "missing rclone fails unless --skip-live"
assert_contains "missing rclone actionable" "rclone not found in PATH"
assert_contains "missing rclone mentions skip-live" "--skip-live"
run_check "$FIX" --skip-live --skip-build --skip-apk
assert_rc 0 "--skip-live allows missing rclone"

# ---- 6. APK signature, checksum and missing APK ---------------------------

new_fixture
APK_DIR="$FIX/app/build/outputs/apk/release"
(cd "$APK_DIR" && sha256sum app-release.apk > SHA256SUMS)
run_check "$FIX" --skip-build --skip-live
assert_rc 0 "sibling SHA256SUMS matching passes"
assert_contains "checksum file pass recorded" "SHA256SUMS contains matching SHA-256"

printf '%064d  app-release.apk\n' 0 > "$APK_DIR/SHA256SUMS"
run_check "$FIX" --skip-build --skip-live
assert_rc 1 "sibling SHA256SUMS mismatch fails"
assert_contains "checksum mismatch message" "does not contain expected SHA-256"

new_fixture
export FAKE_CERT_CN="Android Debug"
run_check "$FIX" --skip-build --skip-live
assert_rc 1 "wrong certificate CN fails"
assert_contains "CN mismatch message" "certificate CN mismatch"
assert_contains "CN mismatch expected value" "expected 'WebDAV Sync'"
assert_contains "CN mismatch actual value" "Android Debug"

run_check "$FIX" --skip-build --skip-live --expected-cn "Android Debug"
assert_rc 0 "--expected-cn override matches custom CN"

export FAKE_CERT_CN="Custom Signer"
run_check "$FIX" --skip-build --skip-live --expected-cn "Custom Signer"
assert_rc 0 "custom expected CN matches"

new_fixture
export APKSIGNER_FAIL=1
run_check "$FIX" --skip-build --skip-live
unset APKSIGNER_FAIL
assert_rc 1 "apksigner failure fails"
assert_contains "apksigner failure message" "apksigner failed"

new_fixture
rm -f "$FIX/app/build/outputs/apk/release/app-release.apk"
run_check "$FIX" --skip-build --skip-live
assert_rc 1 "missing APK fails"
assert_contains "missing APK message" "APK not found"
run_check "$FIX" --skip-build --skip-live --skip-apk
assert_rc 0 "--skip-apk skips APK verification"
assert_contains "skip-apk recorded" "[SKIP] APK verification"

# APKSIGNER env override with custom --apk path and latest build-tools pick.
new_fixture
mkdir -p "$FIX/sdk/build-tools/36.0.0" "$FIX/sdk/build-tools/37.0.0"
cp "$FIX/bin/apksigner" "$FIX/sdk/build-tools/36.0.0/apksigner"
cp "$FIX/bin/apksigner" "$FIX/sdk/build-tools/37.0.0/apksigner"
cp "$FIX/fake-aapt2" "$FIX/sdk/build-tools/36.0.0/aapt2"
cp "$FIX/fake-aapt2" "$FIX/sdk/build-tools/37.0.0/aapt2"
chmod +x "$FIX/sdk/build-tools/36.0.0/apksigner" "$FIX/sdk/build-tools/37.0.0/apksigner"
unset APKSIGNER
export ANDROID_HOME="$FIX/sdk"
export JAVA_HOME="$FIX/fake-jdk"
run_check "$FIX" --skip-build --skip-live --ambient-env
assert_rc 0 "latest ANDROID_HOME build-tools apksigner selected"
assert_file_contains "build-tools 37 selected" "$FIX/apksigner.log" "37.0.0/apksigner"

new_fixture
mv "$FIX/app/build/outputs/apk/release/app-release.apk" "$FIX/custom.apk"
run_check "$FIX" --skip-build --skip-live --apk "$FIX/custom.apk"
assert_rc 0 "--apk custom path verified"
assert_contains "custom apk path printed" "APK: $FIX/custom.apk"

# ---- 6b. apksigner output formats, multi-signer and digest parsing --------

# Legacy v1 `Signer #1 certificate ...` fixture still passes.
new_fixture
run_check "$FIX" --skip-build --skip-live
assert_rc 0 "Signer #1 certificate fixture passes"
assert_contains "Signer #1 DN printed" "Cert DN: CN=WebDAV Sync, OU=Release, O=Test, L=Test, C=IN"
assert_contains "Signer #1 pass mentions signer count" "matches for 1 signer(s)"

# V3.0-only output (real apksigner 37 V3-only/no-v1 shape) passes.
new_fixture
export FAKE_SIGNER_FORMAT=v3
run_check "$FIX" --skip-build --skip-live
assert_rc 0 "V3.0-only signer output passes"
assert_contains "V3.0 DN printed" "Cert DN: CN=WebDAV Sync, OU=Release, O=Test, L=Test, C=IN"
assert_contains "V3.0 SHA-256 printed" "Cert SHA-256: $FAKE_CERT_SHA"
assert_contains "V3.0 pass mentions signer count" "matches for 1 signer(s)"
assert_not_contains "V3.0 SHA-1 digest not printed" "d410be0759828a418b40d6b9c60f162e133e6f51"
assert_not_contains "V3.0 MD5 digest not printed" "47eb2e155b960f0e83ef9ef310a0a621"

# Exact real-ish v0.7.0 release APK apksigner sample.
new_fixture
cat > "$FIX/realish-apksigner" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
printf '%s\n' 'V3.0 Signer: certificate DN: CN=WebDAV Sync, OU=Release, O=npnpatidar, L=India, ST=India, C=IN'
printf '%s\n' 'V3.0 Signer: certificate SHA-256 digest: b56f9df1b3e937f40c8194752ef3f06732666c7a6bb9a43b85595a5ad3aa948d'
printf '%s\n' 'V3.0 Signer: certificate SHA-1 digest: d410be0759828a418b40d6b9c60f162e133e6f51'
printf '%s\n' 'V3.0 Signer: certificate MD5 digest: 47eb2e155b960f0e83ef9ef310a0a621'
EOF
chmod +x "$FIX/realish-apksigner"
export APKSIGNER="$FIX/realish-apksigner"
run_check "$FIX" --skip-build --skip-live
assert_rc 0 "real-ish v0.7.0 apksigner output passes"
assert_contains "real-ish DN extracted" "Cert DN: CN=WebDAV Sync, OU=Release, O=npnpatidar, L=India, ST=India, C=IN"
assert_contains "real-ish SHA-256 extracted" "Cert SHA-256: b56f9df1b3e937f40c8194752ef3f06732666c7a6bb9a43b85595a5ad3aa948d"
assert_not_contains "real-ish SHA-1 value omitted" "d410be0759828a418b40d6b9c60f162e133e6f51"
assert_not_contains "real-ish MD5 value omitted" "47eb2e155b960f0e83ef9ef310a0a621"

# Both legacy and V3.0 lines for the same certificate are de-duplicated.
new_fixture
export FAKE_SIGNER_FORMAT=mixed
run_check "$FIX" --skip-build --skip-live
assert_rc 0 "mixed Signer #1 and V3.0 output passes"
assert_contains "mixed format dedupe signer count" "matches for 1 signer(s)"
if [ "$(printf '%s\n' "$OUT" | grep -c '^Cert DN:')" -eq 1 ]; then
  pass "mixed format prints Cert DN once"
else
  fail "mixed format prints Cert DN once"
  dump_out
fi
if [ "$(printf '%s\n' "$OUT" | grep -c '^Cert SHA-256:')" -eq 1 ]; then
  pass "mixed format prints Cert SHA-256 once"
else
  fail "mixed format prints Cert SHA-256 once"
  dump_out
fi

# Spacing variants in both signer line formats are accepted.
new_fixture
cat > "$FIX/spacing-apksigner" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
printf '  Signer # 1 certificate  DN : CN=WebDAV Sync, OU=Release, C=IN\n'
printf 'Signer#1 certificate SHA - 256 digest: %s\n' "${FAKE_CERT_SHA}"
printf '   V3.1  Signer :  certificate   DN :  CN=WebDAV Sync, OU=Release, C=IN\n'
printf 'V3.1 Signer:certificate SHA256 digest:%s\n' "${FAKE_CERT_SHA}"
EOF
chmod +x "$FIX/spacing-apksigner"
export APKSIGNER="$FIX/spacing-apksigner"
run_check "$FIX" --skip-build --skip-live
assert_rc 0 "spacing variants in signer output pass"
assert_contains "spacing variants dedupe signer count" "matches for 1 signer(s)"
if [ "$(printf '%s\n' "$OUT" | grep -c '^Cert DN:')" -eq 1 ]; then
  pass "spacing variants print Cert DN once"
else
  fail "spacing variants print Cert DN once"
  dump_out
fi

# CN extraction handles reordered RDNs and escaped commas.
new_fixture
cat > "$FIX/cn-apksigner" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
printf 'V3.0 Signer: certificate DN: OU=Release, C=IN, CN=WebDAV\\, Sync\n'
printf 'V3.0 Signer: certificate SHA-256 digest: %s\n' "${FAKE_CERT_SHA}"
EOF
chmod +x "$FIX/cn-apksigner"
export APKSIGNER="$FIX/cn-apksigner"
run_check "$FIX" --skip-build --skip-live --expected-cn "WebDAV, Sync"
assert_rc 0 "CN extraction handles reordered RDN and escaped comma"
assert_contains "escaped-comma CN matches expected" "certificate CN 'WebDAV, Sync' matches for 1 signer(s)"

# Multiple signers: every signer is checked and all matching CNs pass.
new_fixture
cat > "$FIX/multi-ok-apksigner" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
printf 'V3.0 Signer: certificate DN: CN=WebDAV Sync, OU=Release, O=First, C=IN\n'
printf 'V3.0 Signer: certificate SHA-256 digest: 1111111111111111111111111111111111111111111111111111111111111111\n'
printf 'V3.0 Signer: certificate DN: CN=WebDAV Sync, OU=Release, O=Second, C=IN\n'
printf 'V3.0 Signer: certificate SHA-256 digest: 2222222222222222222222222222222222222222222222222222222222222222\n'
EOF
chmod +x "$FIX/multi-ok-apksigner"
export APKSIGNER="$FIX/multi-ok-apksigner"
run_check "$FIX" --skip-build --skip-live
assert_rc 0 "multiple matching signers pass"
assert_contains "multiple signers count reported" "matches for 2 signer(s)"
assert_contains "multiple signer first digest printed" "Cert SHA-256: 1111111111111111111111111111111111111111111111111111111111111111"
assert_contains "multiple signer second digest printed" "Cert SHA-256: 2222222222222222222222222222222222222222222222222222222222222222"
assert_contains "multiple signer digests in pass detail" "cert SHA-256=1111111111111111111111111111111111111111111111111111111111111111, 2222222222222222222222222222222222222222222222222222222222222222"

# Mixed duplicate + second mismatching signer: dedupe yet check every signer.
new_fixture
cat > "$FIX/multi-mismatch-apksigner" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
printf 'Signer #1 certificate DN: CN=WebDAV Sync, OU=Release, O=First, C=IN\n'
printf 'Signer #1 certificate SHA-256 digest: 1111111111111111111111111111111111111111111111111111111111111111\n'
printf 'V3.0 Signer: certificate DN: CN=WebDAV Sync, OU=Release, O=First, C=IN\n'
printf 'V3.0 Signer: certificate SHA-256 digest: 1111111111111111111111111111111111111111111111111111111111111111\n'
printf 'V3.0 Signer: certificate DN: CN=Rogue Signer, OU=Release, O=Second, C=IN\n'
printf 'V3.0 Signer: certificate SHA-256 digest: 2222222222222222222222222222222222222222222222222222222222222222\n'
EOF
chmod +x "$FIX/multi-mismatch-apksigner"
export APKSIGNER="$FIX/multi-mismatch-apksigner"
run_check "$FIX" --skip-build --skip-live
assert_rc 1 "multi-signer mismatch fails"
assert_contains "multi-signer mismatch message" "certificate CN mismatch"
assert_contains "multi-signer lists all actual CNs" "got 'WebDAV Sync, Rogue Signer'"
assert_contains "multi-signer reports checked count" "(2 signer(s)"
assert_contains "multi-signer prints rogue DN" "Cert DN: CN=Rogue Signer, OU=Release, O=Second, C=IN"
if [ "$(printf '%s\n' "$OUT" | grep -c '^Cert DN:')" -eq 2 ]; then
  pass "multi-signer dedupe prints two unique DNs"
else
  fail "multi-signer dedupe prints two unique DNs"
  dump_out
fi

# SHA-1/MD5-only output must not be mistaken for a SHA-256 digest.
new_fixture
export FAKE_SIGNER_FORMAT=sha1only
run_check "$FIX" --skip-build --skip-live
assert_rc 1 "SHA-1-only signer output fails"
assert_contains "SHA-1-only reports missing SHA-256" "no signer certificate SHA-256 digest"
assert_contains "SHA-1-only explains ignored digests" "SHA-1/MD5"
assert_not_contains "SHA-1-only prints no Cert SHA-256 line" "Cert SHA-256:"
assert_not_contains "SHA-1-only does not print SHA-1 value" "d410be0759828a418b40d6b9c60f162e133e6f51"

# Output lacking any recognized signer certificate lines fails clearly.
new_fixture
export FAKE_SIGNER_FORMAT=none
run_check "$FIX" --skip-build --skip-live
assert_rc 1 "output without signer certificate lines fails"
assert_contains "missing DN message names recognized formats" "no signer certificate DN"
assert_contains "missing DN message shows V3 format" "Vx.y Signer: certificate DN:"

# RELEASE_CHECK_EXPECTED_CN env default and --expected-cn flag precedence.
new_fixture
export RELEASE_CHECK_EXPECTED_CN="Env Signer"
export FAKE_CERT_CN="Env Signer"
run_check "$FIX" --skip-build --skip-live
assert_rc 0 "RELEASE_CHECK_EXPECTED_CN env matches certificate CN"
assert_contains "env expected CN in pass message" "certificate CN 'Env Signer' matches for 1 signer(s)"
run_check "$FIX" --skip-build --skip-live --expected-cn "WebDAV Sync"
assert_rc 1 "--expected-cn flag overrides env"
assert_contains "flag override expected value" "expected 'WebDAV Sync'"
assert_contains "flag override actual value" "got 'Env Signer'"

# ---- 7. Repository cleanliness in a git fixture ---------------------------

if command -v git >/dev/null 2>&1; then
  new_fixture
  git -C "$FIX" init -q
  git -C "$FIX" config user.email "release-test@example.invalid"
  git -C "$FIX" config user.name "Release Check Test"
  git -C "$FIX" add -A
  git -C "$FIX" commit -qm "fixture"
  run_check "$FIX" --skip-gradle --skip-build --skip-apk --skip-live
  assert_rc 0 "clean git fixture passes"
  assert_contains "clean repo pass recorded" "[PASS] Repository clean"

  printf 'untracked\n' > "$FIX/untracked.txt"
  run_check "$FIX" --skip-gradle --skip-build --skip-apk --skip-live
  assert_rc 1 "untracked file fails repo cleanliness"
  assert_contains "untracked file named" "untracked.txt"
  rm -f "$FIX/untracked.txt"

  printf '\nlocal edit\n' >> "$FIX/README.md"
  run_check "$FIX" --skip-gradle --skip-build --skip-apk --skip-live
  assert_rc 1 "tracked modification fails repo cleanliness"
  assert_contains "dirty repo names file" "README.md"
  git -C "$FIX" checkout -- README.md

  # A pre-existing untracked report inside the root is ignored.
  printf 'old report\n' > "$FIX/release-report.txt"
  run_check "$FIX" --skip-gradle --skip-build --skip-apk --skip-live --report "$FIX/release-report.txt"
  assert_rc 0 "untracked report path ignored by repo cleanliness"
else
  echo "skip - git not available; repository cleanliness tests skipped" >&2
fi

# ---- 8. Environment sourcing, ambient toolchain and broken env scripts -----

# Workflow explicitly opts into the ambient env so host-specific env.sh is skipped.
if grep -Fq -- "--ambient-env" "$SCRIPT_DIR/../.github/workflows/release-check.yml"; then
  pass "release-check workflow passes --ambient-env"
else
  fail "release-check workflow passes --ambient-env"
fi

# Valid ambient toolchain is preferred automatically even when env.sh exists.
new_fixture
export JAVA_HOME="$FIX/fake-jdk"
export ANDROID_HOME="$FIX/fake-sdk"
run_check "$FIX" --skip-live --skip-apk
assert_rc 0 "valid ambient toolchain passes without sourcing env.sh"
assert_contains "ambient toolchain preferred" "using valid ambient environment"
if [ ! -e "$FIX/env.marker" ]; then
  pass "env.sh not sourced when ambient toolchain is valid"
else
  fail "env.sh not sourced when ambient toolchain is valid"
fi
assert_file_contains "ambient gradle lacks aapt2 override" "$FIX/gradle-args.log" "AAPT2="
if grep -Fq -- "AAPT2=-Pandroid" "$FIX/gradle-args.log"; then
  fail "ambient run did not receive project aapt2 override"
else
  pass "ambient run did not receive project aapt2 override"
fi

# Explicit --ambient-env and --no-project-env skip env.sh even without gradle.
new_fixture
export JAVA_HOME="$FIX/fake-jdk"
export ANDROID_HOME="$FIX/fake-sdk"
run_check "$FIX" --skip-live --skip-apk --ambient-env
assert_rc 0 "--ambient-env succeeds with valid toolchain"
assert_contains "--ambient-env records project env skip" "using ambient toolchain (project env skipped)"
if [ ! -e "$FIX/env.marker" ]; then
  pass "--ambient-env does not source env.sh"
else
  fail "--ambient-env does not source env.sh"
fi

new_fixture
export JAVA_HOME="$FIX/fake-jdk"
export ANDROID_HOME="$FIX/fake-sdk"
run_check "$FIX" --skip-live --skip-apk --no-project-env
assert_rc 0 "--no-project-env alias succeeds with valid toolchain"
if [ ! -e "$FIX/env.marker" ]; then
  pass "--no-project-env does not source env.sh"
else
  fail "--no-project-env does not source env.sh"
fi

new_fixture
export JAVA_HOME="$FIX/fake-jdk"
export ANDROID_HOME="$FIX/fake-sdk"
export RELEASE_CHECK_AMBIENT_ENV=1
run_check "$FIX" --skip-live --skip-apk
assert_rc 0 "RELEASE_CHECK_AMBIENT_ENV=1 succeeds with valid toolchain"
if [ ! -e "$FIX/env.marker" ]; then
  pass "RELEASE_CHECK_AMBIENT_ENV=1 does not source env.sh"
else
  fail "RELEASE_CHECK_AMBIENT_ENV=1 does not source env.sh"
fi

# --ambient-env with missing toolchain fails clearly instead of falling back.
new_fixture
run_check "$FIX" --skip-live --skip-apk --ambient-env
assert_rc 1 "--ambient-env with incomplete toolchain fails"
assert_contains "ambient incomplete diagnostic" "ambient environment requested but incomplete"
assert_contains "ambient incomplete names JAVA_HOME" "JAVA_HOME"
assert_contains "ambient failure skips gradle" "skipped: project environment validation failed"
if [ ! -e "$FIX/env.marker" ]; then
  pass "--ambient-env failure does not source env.sh"
else
  fail "--ambient-env failure does not source env.sh"
fi

# Broken env.sh that exits 0 but exports nonexistent paths must fail and restore.
new_fixture
cat > "$FIX/apk-build/env.sh" <<EOF
export JAVA_HOME="$FIX/missing-jdk"
export ANDROID_HOME="$FIX/missing-sdk"
export ANDROID_SDK_ROOT="$FIX/missing-sdk"
export WEBDAV_AAPT2_OVERRIDE="-Pandroid.aapt2FromMavenOverride=$FIX/missing-aapt2"
EOF
run_check "$FIX" --skip-live --skip-apk
assert_rc 1 "env.sh with broken paths fails despite exit 0"
assert_contains "broken env reports invalid environment" "apk-build/env.sh set invalid environment"
assert_contains "broken env names missing paths" "JAVA_HOME"
assert_contains "broken env mentions restore" "restored previous environment"
assert_contains "broken env skips gradle" "skipped: project environment validation failed"
if [ ! -f "$FIX/gradle-args.log" ]; then
  pass "gradle not run after broken env.sh"
else
  fail "gradle not run after broken env.sh"
fi

# env.sh exiting nonzero is detected and also fails clearly.
new_fixture
cat > "$FIX/apk-build/env.sh" <<'EOF'
return 3
EOF
run_check "$FIX" --skip-live --skip-apk
assert_rc 1 "nonzero env.sh exit fails"
assert_contains "nonzero env.sh exit reported" "apk-build/env.sh failed (exit 3)"
assert_contains "nonzero env.sh mentions restore" "restored previous environment"

# ---- 9. Version parsing robustness ----------------------------------------

new_fixture
cat > "$FIX/app/build.gradle.kts" <<'EOF'
/*
 * versionName = "9.9.9"
 * versionCode = 999
 */
android {
    defaultConfig {
        // versionName = "8.8.8"
        // versionCode = 888
        /* versionName = "7.7.7"; versionCode = 777 */
        someVersionName = "4.4.4"
        otherVersionCode = 55
        versionCode   =    42 // trailing comment
        versionName   =   '1.2.3'
    }
}
EOF
run_check "$FIX" --tag v1.2.3 --skip-live --skip-apk
assert_rc 0 "version parser ignores comments/decoys and handles single quotes"
assert_contains "single-quoted versionName parsed" "versionName=1.2.3 versionCode=42"

new_fixture
cat > "$FIX/app/build.gradle.kts" <<'EOF'
android {
    defaultConfig {
        // versionName = "0.0.1"
        versionName = "1.2.3"
        versionCode = 42
    }
}
EOF
run_check "$FIX" --tag v1.2.3 --skip-live --skip-apk
assert_rc 0 "version parser handles double quotes with commented decoy"
assert_contains "double-quoted versionName parsed" "versionName=1.2.3 versionCode=42"

# ---- 10. Checksum filename binding ----------------------------------------

new_fixture
APK_DIR="$FIX/app/build/outputs/apk/release"
sha="$(sha256sum "$APK_DIR/app-release.apk" | awk '{print $1}')"
printf '%s  wrong-name.apk\n' "$sha" > "$APK_DIR/SHA256SUMS"
run_check "$FIX" --skip-build --skip-live
assert_rc 1 "matching hash with different filename fails checksum"
assert_contains "different filename checksum failure" "does not contain expected SHA-256"

new_fixture
APK_DIR="$FIX/app/build/outputs/apk/release"
(cd "$APK_DIR" && sha="$(sha256sum app-release.apk | awk '{print $1}')" && printf '%s *app-release.apk\n' "$sha" > SHA256SUMS)
run_check "$FIX" --skip-build --skip-live
assert_rc 0 "SHA256SUMS binary marker *filename passes"

# Custom APK may be listed as app-release.apk or its own basename.
new_fixture
APK_DIR="$FIX/app/build/outputs/apk/release"
mv "$APK_DIR/app-release.apk" "$FIX/custom.apk"
sha="$(sha256sum "$FIX/custom.apk" | awk '{print $1}')"
printf '%s  app-release.apk\n' "$sha" > "$FIX/SHA256SUMS"
run_check "$FIX" --skip-build --skip-live --apk "$FIX/custom.apk"
assert_rc 0 "SHA256SUMS app-release.apk name allowed for custom APK basename"

# ---- 11. Signing detection requires non-blank values ---------------------

new_fixture
cat > "$FIX/keystore.properties" <<'EOF'
storeFile=
storePassword=   
keyAlias=
keyPassword=
EOF
run_check "$FIX" --skip-live --skip-apk
assert_rc 0 "blank keystore.properties still passes checklist"
if [ -f "$FIX/gradle-args.log" ] && grep -Fq -- ":app:assembleRelease" "$FIX/gradle-args.log"; then
  fail "blank keystore.properties does not add assembleRelease"
else
  pass "blank keystore.properties does not add assembleRelease"
fi

new_fixture
cat > "$FIX/keystore.properties" <<'EOF'
storeFile=/tmp/dummy.keystore
storePassword=
keyAlias=dummy
keyPassword=dummy
EOF
run_check "$FIX" --skip-live --skip-apk
assert_rc 0 "partially blank keystore.properties passes checklist"
if [ -f "$FIX/gradle-args.log" ] && grep -Fq -- ":app:assembleRelease" "$FIX/gradle-args.log"; then
  fail "partially blank keystore.properties does not add assembleRelease"
else
  pass "partially blank keystore.properties does not add assembleRelease"
fi

new_fixture
export WEBDAV_RELEASE_STORE_FILE="   "
export WEBDAV_RELEASE_STORE_PASSWORD="   "
export WEBDAV_RELEASE_KEY_ALIAS="   "
export WEBDAV_RELEASE_KEY_PASSWORD="   "
run_check "$FIX" --skip-live --skip-apk
unset WEBDAV_RELEASE_STORE_FILE WEBDAV_RELEASE_STORE_PASSWORD \
  WEBDAV_RELEASE_KEY_ALIAS WEBDAV_RELEASE_KEY_PASSWORD
assert_rc 0 "blank release signing env vars pass checklist"
if [ -f "$FIX/gradle-args.log" ] && grep -Fq -- ":app:assembleRelease" "$FIX/gradle-args.log"; then
  fail "blank release signing env vars do not add assembleRelease"
else
  pass "blank release signing env vars do not add assembleRelease"
fi

# ---- 12. Live readiness failure, timeout and stubborn server cleanup ------

new_fixture
export CURL_MODE=fail
export RELEASE_CHECK_LIVE_READY_ATTEMPTS=2
export RELEASE_CHECK_LIVE_READY_INTERVAL=0
run_check "$FIX" --skip-apk
assert_rc 1 "live readiness HTTP failure fails checklist"
assert_contains "readiness failure diagnostic" "did not become ready"
assert_contains "readiness failure reports curl exit" "curl_exit=22"
assert_contains "readiness failure reports status" "http_status=500"
assert_file_contains "readiness probe uses curl --fail" "$FIX/curl.log" "--fail"
if [ -f "$FIX/rclone.pid" ] && ! kill -0 "$(cat "$FIX/rclone.pid")" 2>/dev/null; then
  pass "rclone cleaned up after readiness failure"
else
  fail "rclone cleaned up after readiness failure"
fi
if [ -f "$FIX/rclone.root" ] && [ ! -e "$(cat "$FIX/rclone.root")" ]; then
  pass "live temp directory cleaned up after readiness failure"
else
  fail "live temp directory cleaned up after readiness failure"
fi

new_fixture
export CURL_MODE=timeout
export RELEASE_CHECK_LIVE_READY_ATTEMPTS=2
export RELEASE_CHECK_LIVE_READY_INTERVAL=0
run_check "$FIX" --skip-apk
assert_rc 1 "live readiness timeout fails checklist"
assert_contains "readiness timeout diagnostic" "did not become ready"
assert_contains "readiness timeout reports curl error" "Operation timed out"
assert_contains "readiness timeout reports curl exit" "curl_exit=28"
if [ -f "$FIX/rclone.pid" ] && ! kill -0 "$(cat "$FIX/rclone.pid")" 2>/dev/null; then
  pass "rclone cleaned up after readiness timeout"
else
  fail "rclone cleaned up after readiness timeout"
fi

new_fixture
export RCLONE_IGNORE_TERM=1
export RELEASE_CHECK_LIVE_STOP_TENTHS=5
run_check "$FIX" --skip-apk
assert_rc 0 "live matrix passes with server ignoring TERM (KILL escalation)"
if [ -f "$FIX/rclone.pid" ]; then
  stubborn_pid="$(cat "$FIX/rclone.pid")"
  if kill -0 "$stubborn_pid" 2>/dev/null; then
    fail "TERM-ignoring rclone killed after escalation"
    kill -KILL "$stubborn_pid" 2>/dev/null || true
  else
    pass "TERM-ignoring rclone killed after escalation"
  fi
else
  fail "TERM-ignoring rclone pid recorded"
fi
if [ -f "$FIX/rclone.root" ] && [ ! -e "$(cat "$FIX/rclone.root")" ]; then
  pass "live temp directory cleaned up after stubborn server"
else
  fail "live temp directory cleaned up after stubborn server"
fi

# ---- 13. Portable apksigner selection and non-bash shebang ---------------

new_fixture
unset APKSIGNER
mkdir -p "$FIX/sdk-ver/build-tools/9.0.0" "$FIX/sdk-ver/build-tools/10.0.0"
cp "$FIX/bin/apksigner" "$FIX/sdk-ver/build-tools/9.0.0/apksigner"
cp "$FIX/bin/apksigner" "$FIX/sdk-ver/build-tools/10.0.0/apksigner"
cp "$FIX/fake-aapt2" "$FIX/sdk-ver/build-tools/9.0.0/aapt2"
cp "$FIX/fake-aapt2" "$FIX/sdk-ver/build-tools/10.0.0/aapt2"
chmod +x "$FIX/sdk-ver/build-tools/9.0.0/apksigner" "$FIX/sdk-ver/build-tools/10.0.0/apksigner"
export JAVA_HOME="$FIX/fake-jdk"
export ANDROID_HOME="$FIX/sdk-ver"
run_check "$FIX" --skip-build --skip-live --ambient-env
assert_rc 0 "numeric build-tools 10.0.0 selected over 9.0.0"
assert_file_contains "build-tools 10 selected portably" "$FIX/apksigner.log" "10.0.0/apksigner"

new_fixture
cat > "$FIX/posix-apksigner" <<'EOF'
#!/bin/sh
set -eu
if [ -n "${APKSIGNER_LOG:-}" ]; then
  printf 'POSIX_SIGNER=%s\n' "$0" >> "$APKSIGNER_LOG"
fi
printf 'Signer #1 certificate DN: CN=%s, OU=Release, O=Test, L=Test, C=IN\n' "${FAKE_CERT_CN:-WebDAV Sync}"
printf 'Signer #1 certificate SHA-256 digest: %s\n' "${FAKE_CERT_SHA:-b56f9df1b3e937f40c8194752ef3f06732666c7a6bb9a43b85595a5ad3aa948d}"
EOF
chmod +x "$FIX/posix-apksigner"
export APKSIGNER="$FIX/posix-apksigner"
run_check "$FIX" --skip-build --skip-live
assert_rc 0 "non-bash posix apksigner is executed directly"
assert_file_contains "posix apksigner invoked" "$FIX/apksigner.log" "POSIX_SIGNER=$FIX/posix-apksigner"

# ---- Summary ---------------------------------------------------------------


TOTAL=$((TESTS_PASSED + TESTS_FAILED))
printf '\n%s passed, %s failed (%s assertions)\n' "$TESTS_PASSED" "$TESTS_FAILED" "$TOTAL"
if [ "$TESTS_FAILED" -gt 0 ]; then
  exit 1
fi
exit 0

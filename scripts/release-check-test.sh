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

  cat > "$FIX/apk-build/env.sh" <<EOF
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
cn="${FAKE_CERT_CN:-WebDAV Sync}"
sha="${FAKE_CERT_SHA:-b56f9df1b3e937f40c8194752ef3f06732666c7a6bb9a43b85595a5ad3aa948d}"
printf 'Signer #1 certificate DN: CN=%s, OU=Release, O=Test, L=Test, C=IN\n' "$cn"
printf 'Signer #1 certificate SHA-256 digest: %s\n' "$sha"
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
exec sleep 300
EOF
  chmod +x "$FIX/bin/rclone"

  cat > "$FIX/bin/curl" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
if [ -n "${CURL_LOG:-}" ]; then
  printf '%s\n' "$*" >> "$CURL_LOG"
fi
exit 0
EOF
  chmod +x "$FIX/bin/curl"

  export PATH="$FIX/bin:$ORIG_PATH"
  export APKSIGNER="$FIX/bin/apksigner"
  unset ANDROID_HOME ANDROID_SDK_ROOT 2>/dev/null || true
  export GRADLE_ARG_LOG="$FIX/gradle-args.log"
  export APKSIGNER_LOG="$FIX/apksigner.log"
  export RCLONE_LOG="$FIX/rclone.log"
  export RCLONE_PID_FILE="$FIX/rclone.pid"
  export RCLONE_ROOT_FILE="$FIX/rclone.root"
  export CURL_LOG="$FIX/curl.log"
  export ENV_MARKER="$FIX/env.marker"
  export FAKE_CERT_CN="WebDAV Sync"
  export FAKE_CERT_SHA="b56f9df1b3e937f40c8194752ef3f06732666c7a6bb9a43b85595a5ad3aa948d"
  unset GRADLE_EXIT GRADLE_LIVE_EXIT APKSIGNER_FAIL 2>/dev/null || true
  unset WEBDAV_RELEASE_STORE_FILE WEBDAV_RELEASE_STORE_PASSWORD \
    WEBDAV_RELEASE_KEY_ALIAS WEBDAV_RELEASE_KEY_PASSWORD 2>/dev/null || true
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
chmod +x "$FIX/sdk/build-tools/36.0.0/apksigner" "$FIX/sdk/build-tools/37.0.0/apksigner"
unset APKSIGNER
export ANDROID_HOME="$FIX/sdk"
run_check "$FIX" --skip-build --skip-live
assert_rc 0 "latest ANDROID_HOME build-tools apksigner selected"
assert_file_contains "build-tools 37 selected" "$FIX/apksigner.log" "37.0.0/apksigner"

new_fixture
mv "$FIX/app/build/outputs/apk/release/app-release.apk" "$FIX/custom.apk"
run_check "$FIX" --skip-build --skip-live --apk "$FIX/custom.apk"
assert_rc 0 "--apk custom path verified"
assert_contains "custom apk path printed" "APK: $FIX/custom.apk"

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

# ---- Summary ---------------------------------------------------------------

TOTAL=$((TESTS_PASSED + TESTS_FAILED))
printf '\n%s passed, %s failed (%s assertions)\n' "$TESTS_PASSED" "$TESTS_FAILED" "$TOTAL"
if [ "$TESTS_FAILED" -gt 0 ]; then
  exit 1
fi
exit 0

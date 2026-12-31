#!/usr/bin/env bash
#
# release-check.sh — QA-07 release checklist automation for WebDAV Sync.
#
# Read-only checklist runner: never commits, pushes, tags, signs or publishes.
# The owner still performs the release/tag/push gate manually.
#
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)"

usage() {
  cat <<'EOF'
Usage: scripts/release-check.sh [options]

Release checklist automation for WebDAV Sync (QA-07). Runs static version,
changelog and documentation checks, Gradle unit tests/lint/APKs, the opt-in
live WebDAV tests and APK signature/SHA-256 verification. It never tags,
commits, pushes, signs or publishes anything — those remain manual owner
gates.

Options:
  --tag vX.Y.Z          Expected release tag; must equal v<versionName>.
  --apk <path>          Release APK to verify (default:
                        app/build/outputs/apk/release/app-release.apk).
                        Relative paths are resolved against --root.
  --root <dir>          Project root (default: current directory).
  --report <path>       Write the pass/fail checklist to this file
                        (relative paths are resolved from the current dir).
  --expected-cn <CN>    Expected APK signing certificate CN
                        (default: "WebDAV Sync"; env: RELEASE_CHECK_EXPECTED_CN).
  --skip-gradle         Skip all Gradle invocations (build/tests/lint and
                        live WebDAV tests) and skip parsing test XML.
  --skip-build          Skip all Gradle invocations, including live tests,
                        but still require and parse existing unit test XML
                        under app/build/test-results/testDebugUnitTest/.
  --skip-live           Skip the rclone-backed LiveWebDavTest matrix.
  --skip-apk            Skip APK existence/signature/checksum verification.
  --skip-docs-version   Skip README/PLAN/HANDOFF/TESTING freshness check.
  --allow-unreleased    Relax version/tag/changelog/docs-version checks for
                        pre-release dev builds (reported as WARN, not FAIL).
  --ambient-env, --no-project-env
                        Do not source apk-build/env.sh; require a valid ambient
                        JAVA_HOME/ANDROID_HOME toolchain (also enabled by
                        RELEASE_CHECK_AMBIENT_ENV=1).
  --help, -h            Show this help and exit.

Checks:
  * Repository clean: tracked modifications and untracked files fail when
    --root is a git work tree (ignored files are allowed; the --report path
    is ignored if it already exists untracked inside the root).
  * Version: parses versionName/versionCode from app/build.gradle.kts.
    When --tag is given, it must be vX.Y.Z and equal v<versionName>.
  * Changelog: CHANGELOG.md must contain a non-empty section for the
    current versionName (e.g. "## [0.6.0] - 2026-12-29").
  * Docs freshness: README.md, PLAN.md, HANDOFF.md and TESTING.md must each
    mention the current version string or tag.
  * Gradle: prefers a valid ambient JAVA_HOME/ANDROID_HOME toolchain (with
    build-tools aapt2); otherwise sources apk-build/env.sh when present and
    validates the resulting toolchain paths (failing and restoring the
    previous environment on errors). Appends $WEBDAV_AAPT2_OVERRIDE when set. Runs
    :app:testDebugUnitTest :app:lintDebug :app:lintRelease
    :app:assembleDebug :app:assembleDebugAndroidTest.
    If release signing is configured (WEBDAV_RELEASE_* env vars or
    keystore.properties) and --apk is not supplied, :app:assembleRelease is
    added too. Release signing is never required for the unit/lint checks.
    Unit test XML is parsed for tests/passed/failures/errors/skipped and
    fails on failures/errors > 0 or missing results.
  * Live WebDAV: unless skipped, requires rclone and curl, starts a
    throwaway `rclone serve webdav` on a random free localhost port with
    testuser/testpass, runs
    :app:testDebugUnitTest --tests com.webdavsync.LiveWebDavTest with
    WEBDAV_TEST_URL/WEBDAV_TEST_USER/WEBDAV_TEST_PASSWORD, parses the XML
    result and always kills/removes the server and temp directory (including
    on errors/signals). If rclone is missing this fails unless --skip-live
    is given.
  * APK verification: requires the APK unless --skip-apk. Picks the latest
    $ANDROID_HOME/build-tools/*/apksigner (override: APKSIGNER), runs
    `apksigner verify --print-certs`, verifies every signer certificate CN
    matches --expected-cn (or $RELEASE_CHECK_EXPECTED_CN), prints each
    certificate SHA-256 and the APK SHA-256, and verifies a sibling
    SHA256SUMS or .SHA256SUMS file when one exists. Accepts both
    `Signer #N certificate ...` (v1) and `Vx.y Signer: certificate ...`
    (v2/v3) output formats, ignores SHA-1/MD5 lines, and de-duplicates
    repeated signer DN/SHA-256 entries. (apksigner is invoked through bash
    when its shebang uses bash, matching the NixOS note in BUILDING.md.)

Exit status: 0 when all checks pass (warnings/skips allowed), 1 on any
failed check, 2 on invalid arguments. Passwords and signing secrets are
never printed.
EOF
}

die_usage() {
  echo "release-check: $*" >&2
  echo "Try 'scripts/release-check.sh --help' for usage." >&2
  exit 2
}

umask 022

ROOT="."
TAG=""
APK_ARG=""
REPORT=""
EXPECTED_CN="${RELEASE_CHECK_EXPECTED_CN:-WebDAV Sync}"
SKIP_GRADLE=0
SKIP_BUILD=0
SKIP_LIVE=0
SKIP_APK=0
SKIP_DOCS_VERSION=0
ALLOW_UNRELEASED=0
AMBIENT_ENV=0

while [ "$#" -gt 0 ]; do
  case "$1" in
    --help|-h)
      usage
      exit 0
      ;;
    --tag)
      [ "$#" -ge 2 ] || die_usage "--tag requires a value"
      [ -n "$2" ] || die_usage "--tag requires a non-empty value"
      TAG="$2"; shift 2
      ;;
    --tag=*)
      TAG="${1#*=}"; [ -n "$TAG" ] || die_usage "--tag requires a non-empty value"; shift
      ;;
    --apk)
      [ "$#" -ge 2 ] || die_usage "--apk requires a value"
      [ -n "$2" ] || die_usage "--apk requires a non-empty value"
      APK_ARG="$2"; shift 2
      ;;
    --apk=*)
      APK_ARG="${1#*=}"; [ -n "$APK_ARG" ] || die_usage "--apk requires a non-empty value"; shift
      ;;
    --report)
      [ "$#" -ge 2 ] || die_usage "--report requires a value"
      [ -n "$2" ] || die_usage "--report requires a non-empty value"
      REPORT="$2"; shift 2
      ;;
    --report=*)
      REPORT="${1#*=}"; [ -n "$REPORT" ] || die_usage "--report requires a non-empty value"; shift
      ;;
    --expected-cn)
      [ "$#" -ge 2 ] || die_usage "--expected-cn requires a value"
      [ -n "$2" ] || die_usage "--expected-cn requires a non-empty value"
      EXPECTED_CN="$2"; shift 2
      ;;
    --expected-cn=*)
      EXPECTED_CN="${1#*=}"; [ -n "$EXPECTED_CN" ] || die_usage "--expected-cn requires a non-empty value"; shift
      ;;
    --root)
      [ "$#" -ge 2 ] || die_usage "--root requires a value"
      [ -n "$2" ] || die_usage "--root requires a non-empty value"
      ROOT="$2"; shift 2
      ;;
    --root=*)
      ROOT="${1#*=}"; [ -n "$ROOT" ] || die_usage "--root requires a non-empty value"; shift
      ;;
    --skip-gradle) SKIP_GRADLE=1; shift ;;
    --skip-build) SKIP_BUILD=1; shift ;;
    --skip-live) SKIP_LIVE=1; shift ;;
    --skip-apk) SKIP_APK=1; shift ;;
    --skip-docs-version) SKIP_DOCS_VERSION=1; shift ;;
    --allow-unreleased) ALLOW_UNRELEASED=1; shift ;;
    --ambient-env|--no-project-env) AMBIENT_ENV=1; shift ;;
    --)
      shift
      [ "$#" -eq 0 ] || die_usage "unexpected positional argument: $1"
      ;;
    -*)
      die_usage "unknown option: $1"
      ;;
    *)
      die_usage "unexpected positional argument: $1"
      ;;
  esac
done

if [ "${RELEASE_CHECK_AMBIENT_ENV:-}" = "1" ] || [ "${RELEASE_CHECK_AMBIENT_ENV:-}" = "true" ]; then
  AMBIENT_ENV=1
fi

if [ ! -d "$ROOT" ]; then
  echo "release-check: --root directory not found: $ROOT" >&2
  exit 2
fi

CALLER_PWD="$(pwd -P)"
ROOT_ABS="$(cd "$ROOT" && pwd -P)"

if [ -n "$REPORT" ]; then
  case "$REPORT" in
    /*) ;;
    *) REPORT="$CALLER_PWD/$REPORT" ;;
  esac
fi

# ---- checklist bookkeeping -------------------------------------------------

PASS_COUNT=0
FAIL_COUNT=0
SKIP_COUNT=0
WARN_COUNT=0
CHECK_LINES=()

record() {
  local status="$1" name="$2" detail="${3:-}"
  detail="${detail//$'\r'/}"
  detail="${detail//$'\n'/; }"
  local line="[$status] $name"
  if [ -n "$detail" ]; then
    line="$line: $detail"
  fi
  CHECK_LINES+=("$line")
  printf '%s\n' "$line"
  case "$status" in
    PASS) PASS_COUNT=$((PASS_COUNT + 1)) ;;
    FAIL) FAIL_COUNT=$((FAIL_COUNT + 1)) ;;
    SKIP) SKIP_COUNT=$((SKIP_COUNT + 1)) ;;
    WARN) WARN_COUNT=$((WARN_COUNT + 1)) ;;
  esac
}

# Relax checks covered by --allow-unreleased (pre-release dev builds).
relax_or_fail() {
  local name="$1" detail="$2"
  if [ "$ALLOW_UNRELEASED" -eq 1 ]; then
    record WARN "$name" "$detail (relaxed by --allow-unreleased)"
  else
    record FAIL "$name" "$detail"
  fi
}

# ---- cleanup traps ---------------------------------------------------------

LIVE_TMPDIR=""
LIVE_RCLONE_PID=""

stop_live_server() {
  local pid="${LIVE_RCLONE_PID:-}"
  if [ -n "$pid" ]; then
    if kill -0 "$pid" 2>/dev/null; then
      kill -TERM "$pid" 2>/dev/null || true
      local tenths="${RELEASE_CHECK_LIVE_STOP_TENTHS:-50}"
      local i=0 state=""
      while [ "$i" -lt "$tenths" ]; do
        if ! kill -0 "$pid" 2>/dev/null; then
          break
        fi
        state="$(ps -o stat= -p "$pid" 2>/dev/null || true)"
        state="${state//[[:space:]]/}"
        case "$state" in
          Z*) break ;;
        esac
        sleep 0.1
        i=$((i + 1))
      done
      if kill -0 "$pid" 2>/dev/null; then
        state="$(ps -o stat= -p "$pid" 2>/dev/null || true)"
        state="${state//[[:space:]]/}"
        case "$state" in
          Z*) ;;
          *) kill -KILL "$pid" 2>/dev/null || true ;;
        esac
      fi
    fi
    wait "$pid" 2>/dev/null || true
    LIVE_RCLONE_PID=""
  fi
  if [ -n "${LIVE_TMPDIR:-}" ] && [ -d "$LIVE_TMPDIR" ]; then
    rm -rf "$LIVE_TMPDIR" 2>/dev/null || true
    LIVE_TMPDIR=""
  fi
}

cleanup() {
  local rc=$?
  trap - EXIT INT TERM HUP
  stop_live_server
  exit "$rc"
}

trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
trap 'exit 129' HUP

# ---- helpers ---------------------------------------------------------------

ENV_DONE=0
ENV_OK=1

nonblank() {
  [[ "${1:-}" =~ [^[:space:]] ]]
}

override_path_valid() {
  local override="${WEBDAV_AAPT2_OVERRIDE:-}"
  if [ -z "$override" ]; then
    return 0
  fi
  local -a tokens=()
  read -r -a tokens <<< "$override"
  local tok path found=0
  for tok in "${tokens[@]}"; do
    case "$tok" in
      -Pandroid.aapt2FromMavenOverride=*)
        path="${tok#*=}"
        if [ -n "$path" ] && [ -e "$path" ]; then
          found=1
        fi
        ;;
    esac
  done
  [ "$found" -eq 1 ]
}

has_build_tools_aapt2() {
  local sdk="$1" d
  [ -n "$sdk" ] && [ -d "$sdk/build-tools" ] || return 1
  for d in "$sdk"/build-tools/*; do
    [ -d "$d" ] || continue
    if [ -x "$d/aapt2" ]; then
      return 0
    fi
  done
  return 1
}

ambient_toolchain_problems() {
  local problems="" sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
  if [ -z "${JAVA_HOME:-}" ] || [ ! -x "${JAVA_HOME:-}/bin/java" ]; then
    problems="$problems JAVA_HOME (java executable)"
  fi
  if [ -z "$sdk" ] || [ ! -d "$sdk" ]; then
    problems="$problems ANDROID_HOME (directory)"
  elif ! has_build_tools_aapt2 "$sdk"; then
    problems="$problems ANDROID_HOME/build-tools/aapt2"
  fi
  if ! override_path_valid; then
    problems="$problems WEBDAV_AAPT2_OVERRIDE (aapt2 path)"
  fi
  printf '%s' "$problems"
}

sourced_env_problems() {
  local problems="" sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
  if [ -z "${JAVA_HOME:-}" ] || [ ! -x "${JAVA_HOME:-}/bin/java" ]; then
    problems="$problems JAVA_HOME (java executable)"
  fi
  if [ -z "$sdk" ] || [ ! -d "$sdk" ]; then
    problems="$problems ANDROID_HOME (directory)"
  elif ! has_build_tools_aapt2 "$sdk"; then
    problems="$problems ANDROID_HOME/build-tools/aapt2"
  fi
  if ! override_path_valid; then
    problems="$problems WEBDAV_AAPT2_OVERRIDE (aapt2 path)"
  fi
  printf '%s' "$problems"
}

ensure_project_env() {
  if [ "$ENV_DONE" -eq 1 ]; then
    [ "$ENV_OK" -eq 1 ]
    return
  fi
  ENV_DONE=1

  local env_file="$ROOT_ABS/apk-build/env.sh"
  local problems=""

  if [ "$AMBIENT_ENV" -eq 1 ]; then
    problems="$(ambient_toolchain_problems)"
    if [ -n "$problems" ]; then
      record FAIL "Project environment" "ambient environment requested but incomplete:${problems# }"
      ENV_OK=0
      return 1
    fi
    record PASS "Project environment" "using ambient toolchain (project env skipped)"
    ENV_OK=1
    return 0
  fi

  # Prefer a valid ambient toolchain; only source the host-specific project
  # env when ambient is incomplete and the script exists.
  problems="$(ambient_toolchain_problems)"
  if [ -z "$problems" ]; then
    local sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
    record PASS "Project environment" "using valid ambient environment (JAVA_HOME=$JAVA_HOME ANDROID_HOME=$sdk)"
    ENV_OK=1
    return 0
  fi

  if [ ! -f "$env_file" ]; then
    record SKIP "Project environment" "no apk-build/env.sh present; using ambient environment"
    ENV_OK=1
    return 0
  fi

  # Snapshot the variables the env script may change so a failed or broken
  # script can be rolled back instead of poisoning later checks.
  local had_java=0 old_java="" had_android=0 old_android=""
  local had_sdkroot=0 old_sdkroot="" had_override=0 old_override=""
  local old_path="$PATH"
  if [ "${JAVA_HOME+x}" = x ]; then had_java=1; old_java="$JAVA_HOME"; fi
  if [ "${ANDROID_HOME+x}" = x ]; then had_android=1; old_android="$ANDROID_HOME"; fi
  if [ "${ANDROID_SDK_ROOT+x}" = x ]; then had_sdkroot=1; old_sdkroot="$ANDROID_SDK_ROOT"; fi
  if [ "${WEBDAV_AAPT2_OVERRIDE+x}" = x ]; then had_override=1; old_override="$WEBDAV_AAPT2_OVERRIDE"; fi

  local rc=0
  set +u
  set +e
  # Source into this shell so JAVA_HOME/ANDROID_HOME/WEBDAV_AAPT2_OVERRIDE
  # persist. Route the env script's informational output to stderr so the
  # checklist stdout stays clean.
  # shellcheck disable=SC1091
  . "$env_file" >&2
  rc=$?
  set -e
  set -u

  if [ "$rc" -ne 0 ]; then
    if [ "$had_java" -eq 1 ]; then export JAVA_HOME="$old_java"; else unset JAVA_HOME || true; fi
    if [ "$had_android" -eq 1 ]; then export ANDROID_HOME="$old_android"; else unset ANDROID_HOME || true; fi
    if [ "$had_sdkroot" -eq 1 ]; then export ANDROID_SDK_ROOT="$old_sdkroot"; else unset ANDROID_SDK_ROOT || true; fi
    if [ "$had_override" -eq 1 ]; then export WEBDAV_AAPT2_OVERRIDE="$old_override"; else unset WEBDAV_AAPT2_OVERRIDE || true; fi
    export PATH="$old_path"
    record FAIL "Project environment" "apk-build/env.sh failed (exit $rc); restored previous environment"
    ENV_OK=0
    return 1
  fi

  problems="$(sourced_env_problems)"
  if [ -n "$problems" ]; then
    if [ "$had_java" -eq 1 ]; then export JAVA_HOME="$old_java"; else unset JAVA_HOME || true; fi
    if [ "$had_android" -eq 1 ]; then export ANDROID_HOME="$old_android"; else unset ANDROID_HOME || true; fi
    if [ "$had_sdkroot" -eq 1 ]; then export ANDROID_SDK_ROOT="$old_sdkroot"; else unset ANDROID_SDK_ROOT || true; fi
    if [ "$had_override" -eq 1 ]; then export WEBDAV_AAPT2_OVERRIDE="$old_override"; else unset WEBDAV_AAPT2_OVERRIDE || true; fi
    export PATH="$old_path"
    record FAIL "Project environment" "apk-build/env.sh set invalid environment (missing:${problems# }); restored previous environment"
    ENV_OK=0
    return 1
  fi

  record PASS "Project environment" "sourced apk-build/env.sh"
  ENV_OK=1
  return 0
}

GRADLE_CMD=()
setup_gradle_cmd() {
  GRADLE_CMD=()
  if [ -x "$ROOT_ABS/gradlew" ]; then
    GRADLE_CMD=("$ROOT_ABS/gradlew")
  elif [ -f "$ROOT_ABS/gradlew" ]; then
    GRADLE_CMD=(bash "$ROOT_ABS/gradlew")
  fi
  if [ -n "${WEBDAV_AAPT2_OVERRIDE:-}" ]; then
    local extra=()
    # Intentionally split like the documented unquoted $WEBDAV_AAPT2_OVERRIDE
    # usage in BUILDING.md (normally one -Pandroid.aapt2FromMavenOverride=...).
    read -r -a extra <<< "$WEBDAV_AAPT2_OVERRIDE"
    if [ "${#extra[@]}" -gt 0 ]; then
      GRADLE_CMD+=("${extra[@]}")
    fi
  fi
}

run_gradle() {
  # Usage: run_gradle <task> [task...]
  (cd "$ROOT_ABS" && "${GRADLE_CMD[@]}" "$@" --no-daemon --console=plain)
}

# parse_test_results <dir>
# Populates TEST_TOTAL, TEST_PASSED, TEST_FAILURES, TEST_ERRORS,
# TEST_SKIPPED, TEST_SUITES. Returns 1 when no TEST-*.xml exist.
TEST_TOTAL=0
TEST_PASSED=0
TEST_FAILURES=0
TEST_ERRORS=0
TEST_SKIPPED=0
TEST_SUITES=0

parse_test_results() {
  local dir="$1"
  local files=()
  shopt -s nullglob
  files=("$dir"/TEST-*.xml)
  shopt -u nullglob
  if [ "${#files[@]}" -eq 0 ]; then
    TEST_TOTAL=0; TEST_PASSED=0; TEST_FAILURES=0; TEST_ERRORS=0
    TEST_SKIPPED=0; TEST_SUITES=0
    return 1
  fi
  local summary
  summary="$(awk '
    function attr(line, name,    re, val) {
      re = name "=\"[0-9]+\""
      if (match(line, re)) {
        val = substr(line, RSTART + length(name) + 2, RLENGTH - length(name) - 3)
        return val + 0
      }
      return 0
    }
    BEGIN { tests=0; skipped=0; failures=0; errors=0; suites=0 }
    /<testsuite[[:space:]]/ {
      suites++
      tests += attr($0, "tests")
      skipped += attr($0, "skipped")
      failures += attr($0, "failures")
      errors += attr($0, "errors")
    }
    END { printf "%d %d %d %d %d %d\n", tests, skipped, failures, errors, suites, 0 }
  ' "${files[@]}")"
  local tests skipped failures errors suites _dummy
  read -r tests skipped failures errors suites _dummy <<< "$summary"
  TEST_TOTAL="$tests"
  TEST_SKIPPED="$skipped"
  TEST_FAILURES="$failures"
  TEST_ERRORS="$errors"
  TEST_SUITES="$suites"
  TEST_PASSED=$((TEST_TOTAL - TEST_SKIPPED - TEST_FAILURES - TEST_ERRORS))
  if [ "$TEST_PASSED" -lt 0 ]; then
    TEST_PASSED=0
  fi
  return 0
}

test_summary_detail() {
  printf 'tests=%d passed=%d failures=%d errors=%d skipped=%d suites=%d' \
    "$TEST_TOTAL" "$TEST_PASSED" "$TEST_FAILURES" "$TEST_ERRORS" \
    "$TEST_SKIPPED" "$TEST_SUITES"
}

format_dirty_summary() {
  local raw="$1"
  local max_lines=8
  local shown=0 line out=""
  while IFS= read -r line; do
    if [ -z "$line" ]; then continue; fi
    if [ "$shown" -ge "$max_lines" ]; then
      out="$out; ..."
      break
    fi
    if [ -n "$out" ]; then
      out="$out; $line"
    else
      out="$line"
    fi
    shown=$((shown + 1))
  done <<< "$raw"
  printf '%s' "$out"
}

# ---- 1. Repository cleanliness --------------------------------------------

if command -v git >/dev/null 2>&1 && git -C "$ROOT_ABS" rev-parse --is-inside-work-tree >/dev/null 2>&1; then
  dirty_raw=""
  dirty_rc=0
  if dirty_raw="$(git -C "$ROOT_ABS" status --porcelain --untracked-files=all 2>&1)"; then
    dirty_filtered=""
    if [ -n "$dirty_raw" ]; then
      report_rel=""
      if [ -n "$REPORT" ]; then
        case "$REPORT" in
          "$ROOT_ABS"/*) report_rel="${REPORT#"$ROOT_ABS"/}" ;;
        esac
      fi
      while IFS= read -r line; do
        if [ -z "$line" ]; then continue; fi
        if [ -n "$report_rel" ] && { [ "$line" = "?? $report_rel" ] || [ "$line" = "?? \"$report_rel\"" ]; }; then
          continue
        fi
        dirty_filtered="${dirty_filtered}${line}"$'\n'
      done <<< "$dirty_raw"
    fi
    if [ -n "$dirty_filtered" ]; then
      record FAIL "Repository clean" "dirty tracked/untracked files: $(format_dirty_summary "$dirty_filtered")"
    else
      record PASS "Repository clean" "no modified tracked or untracked files"
    fi
  else
    dirty_rc=$?
    record FAIL "Repository clean" "git status failed in $ROOT_ABS (exit $dirty_rc)"
  fi
else
  record WARN "Repository clean" "not a git work tree; cleanliness check skipped"
fi

# ---- 2. Version parsing and tag consistency --------------------------------

GRADLE_FILE="$ROOT_ABS/app/build.gradle.kts"
VERSION_NAME=""
VERSION_CODE=""

if [ ! -f "$GRADLE_FILE" ]; then
  record FAIL "Version parse" "missing app/build.gradle.kts at $GRADLE_FILE"
else
  version_info="$(awk '
    function strip_comments(line,   i, n, c, nxt, out, q) {
      out = ""
      q = ""
      i = 1
      n = length(line)
      while (i <= n) {
        c = substr(line, i, 1)
        nxt = substr(line, i + 1, 1)
        if (in_block) {
          if (c == "*" && nxt == "/") { in_block = 0; i += 2; continue }
          i++
          continue
        }
        if (q != "") {
          out = out c
          if (c == q && (i == 1 || substr(line, i - 1, 1) != "\\")) q = ""
          i++
          continue
        }
        if (c == "\"" || c == "'"'"'") { q = c; out = out c; i++; continue }
        if (c == "/" && nxt == "/") break
        if (c == "/" && nxt == "*") { in_block = 1; i += 2; continue }
        out = out c
        i++
      }
      return out
    }
    BEGIN { in_block = 0; vname = ""; vcode = "" }
    {
      line = strip_comments($0)
      if (vname == "" && line ~ /^[[:space:]]*versionName[[:space:]]*=/) {
        rest = line
        sub(/^[[:space:]]*versionName[[:space:]]*=[[:space:]]*/, "", rest)
        q = substr(rest, 1, 1)
        if (q == "\"" || q == "'"'"'") {
          rest = substr(rest, 2)
          idx = index(rest, q)
          if (idx > 1) vname = substr(rest, 1, idx - 1)
        }
      }
      if (vcode == "" && line ~ /^[[:space:]]*versionCode[[:space:]]*=/) {
        rest = line
        sub(/^[[:space:]]*versionCode[[:space:]]*=[[:space:]]*/, "", rest)
        if (match(rest, /^[0-9]+/)) vcode = substr(rest, RSTART, RLENGTH)
      }
    }
    END { print vname; print vcode }
  ' "$GRADLE_FILE")"
  {
    IFS= read -r VERSION_NAME || true
    IFS= read -r VERSION_CODE || true
  } <<< "$version_info"
  if [ -z "$VERSION_NAME" ] || [ -z "$VERSION_CODE" ]; then
    record FAIL "Version parse" "could not parse versionName/versionCode from app/build.gradle.kts"
    VERSION_NAME=""
    VERSION_CODE=""
  elif ! [[ "$VERSION_CODE" =~ ^[0-9]+$ ]]; then
    record FAIL "Version parse" "invalid versionCode '$VERSION_CODE' in app/build.gradle.kts"
  else
    record PASS "Version parse" "versionName=$VERSION_NAME versionCode=$VERSION_CODE"
  fi
fi

tag_format_valid=1
if [ -z "$TAG" ]; then
  # If HEAD is exactly tagged with a v* tag, verify it agrees with versionName.
  if command -v git >/dev/null 2>&1 && git -C "$ROOT_ABS" rev-parse --is-inside-work-tree >/dev/null 2>&1; then
    head_tags="$(git -C "$ROOT_ABS" tag --points-at HEAD 2>/dev/null | grep '^v' || true)"
    if [ -n "$head_tags" ] && [ -n "$VERSION_NAME" ]; then
      head_ok=1
      head_bad=""
      while IFS= read -r t; do
        if [ -z "$t" ]; then continue; fi
        if [ "$t" != "v$VERSION_NAME" ]; then
          head_ok=0
          head_bad="$t"
        fi
      done <<< "$head_tags"
      if [ "$head_ok" -eq 1 ]; then
        record PASS "Tag consistency" "HEAD tag matches v$VERSION_NAME"
      else
        relax_or_fail "Tag consistency" "HEAD tag '$head_bad' does not match versionName 'v$VERSION_NAME'"
      fi
    else
      record SKIP "Tag consistency" "no --tag supplied and HEAD has no v* tag (tagging is an owner manual gate)"
    fi
  else
    record SKIP "Tag consistency" "no --tag supplied (tagging is an owner manual gate)"
  fi
else
  if ! [[ "$TAG" =~ ^v[0-9]+\.[0-9]+\.[0-9]+([-+][0-9A-Za-z0-9.-]+)?$ ]]; then
    tag_format_valid=0
    record FAIL "Tag consistency" "invalid tag format '$TAG' (expected vX.Y.Z)"
  elif [ -z "$VERSION_NAME" ]; then
    record FAIL "Tag consistency" "cannot compare tag '$TAG': versionName not parsed"
  elif [ "$TAG" = "v$VERSION_NAME" ]; then
    record PASS "Tag consistency" "tag $TAG matches versionName $VERSION_NAME"
  else
    relax_or_fail "Tag consistency" "tag $TAG does not match v<versionName> = v$VERSION_NAME"
  fi
fi

# ---- 3. Changelog section --------------------------------------------------

changelog="$ROOT_ABS/CHANGELOG.md"
if [ -z "$VERSION_NAME" ]; then
  record FAIL "Changelog section" "cannot check CHANGELOG.md: versionName not parsed"
elif [ ! -f "$changelog" ]; then
  relax_or_fail "Changelog section" "CHANGELOG.md not found at $changelog"
else
  changelog_state="$(awk -v ver="$VERSION_NAME" '
    function is_heading(line) { return line ~ /^##[[:space:]]/ }
    BEGIN {
      found=0; body=0; insec=0; done=0
      ver_re = ver
      gsub(/[.\[\]()+*?^$|\\]/, "\\\\&", ver_re)
    }
    {
      line=$0
      if (is_heading(line)) {
        if (insec) { done=1; exit }
        if (line ~ ("^##[[:space:]]+\\[v?" ver_re "\\]([[:space:]]|$)") ||
            line ~ ("^##[[:space:]]+v?" ver_re "([[:space:]]|$)")) {
          insec=1; found=1; next
        }
      }
      if (insec) {
        t=line
        gsub(/^[[:space:]]+|[[:space:]]+$/, "", t)
        if (t != "" && t !~ /^<!--.*-->$/) body=1
      }
    }
    END {
      if (found && body) print "OK"
      else if (found) print "EMPTY"
      else print "MISSING"
    }
  ' "$changelog")"
  case "$changelog_state" in
    OK)
      record PASS "Changelog section" "CHANGELOG.md has a non-empty section for $VERSION_NAME"
      ;;
    EMPTY)
      relax_or_fail "Changelog section" "CHANGELOG.md section for $VERSION_NAME is empty; add release notes (e.g. '## [$VERSION_NAME] - YYYY-MM-DD')"
      ;;
    *)
      relax_or_fail "Changelog section" "CHANGELOG.md has no section for $VERSION_NAME; add a non-empty '## [$VERSION_NAME] - YYYY-MM-DD' section"
      ;;
  esac
fi

# ---- 4. Docs freshness -----------------------------------------------------

if [ "$SKIP_DOCS_VERSION" -eq 1 ]; then
  record SKIP "Docs freshness" "--skip-docs-version"
elif [ -z "$VERSION_NAME" ]; then
  record FAIL "Docs freshness" "cannot check docs: versionName not parsed"
else
  doc_missing=""
  doc_present=""
  for doc in README.md PLAN.md HANDOFF.md TESTING.md; do
    doc_path="$ROOT_ABS/$doc"
    if [ ! -f "$doc_path" ]; then
      doc_missing="$doc_missing $doc(missing)"
      continue
    fi
    found=0
    if grep -Fq -- "$VERSION_NAME" "$doc_path"; then
      found=1
    elif [ -n "$TAG" ] && grep -Fq -- "$TAG" "$doc_path"; then
      found=1
    fi
    if [ "$found" -eq 1 ]; then
      doc_present="$doc_present $doc"
    else
      doc_missing="$doc_missing $doc"
    fi
  done
  doc_expect="$VERSION_NAME"
  if [ -n "$TAG" ]; then
    doc_expect="$VERSION_NAME (or $TAG)"
  fi
  if [ -n "$doc_missing" ]; then
    relax_or_fail "Docs freshness" "missing current version '$doc_expect' in:${doc_missing# }; update README.md, PLAN.md, HANDOFF.md, TESTING.md, or pass --skip-docs-version"
  else
    record PASS "Docs freshness" "README.md PLAN.md HANDOFF.md TESTING.md mention $doc_expect"
  fi
fi

# ---- 5. Gradle tests/lint/build -------------------------------------------

keystore_property_nonblank() {
  local file="$1" key="$2"
  [ -f "$file" ] || return 1
  awk -v key="$key" '
    BEGIN { found = 0 }
    {
      line = $0
      sub(/\r$/, "", line)
      if (line ~ /^[[:space:]]*[#!]/) next
      sub(/^[[:space:]]+/, "", line)
      if (index(line, key) == 1) {
        rest = substr(line, length(key) + 1)
        if (rest ~ /^[[:space:]]*[=:]/ || rest ~ /^[[:space:]]+/) {
          sub(/^[[:space:]]*[=:]?[[:space:]]*/, "", rest)
          if (rest ~ /[^[:space:]]/) { found = 1; exit }
        }
      }
    }
    END { exit found ? 0 : 1 }
  ' "$file"
}

signing_field_nonblank() {
  local env_value="$1" key="$2"
  if nonblank "$env_value"; then
    return 0
  fi
  keystore_property_nonblank "$ROOT_ABS/keystore.properties" "$key"
}

release_signing_configured=0
if signing_field_nonblank "${WEBDAV_RELEASE_STORE_FILE:-}" "storeFile" && \
   signing_field_nonblank "${WEBDAV_RELEASE_STORE_PASSWORD:-}" "storePassword" && \
   signing_field_nonblank "${WEBDAV_RELEASE_KEY_ALIAS:-}" "keyAlias" && \
   signing_field_nonblank "${WEBDAV_RELEASE_KEY_PASSWORD:-}" "keyPassword"; then
  release_signing_configured=1
fi

if [ "$SKIP_GRADLE" -eq 1 ]; then
  record SKIP "Gradle tests/lint/build" "--skip-gradle"
  record SKIP "Unit test results" "--skip-gradle"
elif [ "$SKIP_BUILD" -eq 1 ]; then
  record SKIP "Gradle tests/lint/build" "--skip-build: reusing existing test results without running Gradle"
else
  ensure_project_env || true
  if [ "$ENV_OK" -ne 1 ]; then
    record SKIP "Gradle tests/lint/build" "skipped: project environment validation failed"
  elif [ ! -f "$ROOT_ABS/gradlew" ]; then
    record FAIL "Gradle tests/lint/build" "gradlew not found at $ROOT_ABS/gradlew"
  else
    setup_gradle_cmd
    gradle_tasks=(
      :app:testDebugUnitTest
      :app:lintDebug
      :app:lintRelease
      :app:assembleDebug
      :app:assembleDebugAndroidTest
    )
    if [ "$release_signing_configured" -eq 1 ] && [ -z "$APK_ARG" ]; then
      gradle_tasks+=(:app:assembleRelease)
    fi
    printf '==> Running Gradle: %s\n' "${gradle_tasks[*]}"
    gradle_rc=0
    if run_gradle "${gradle_tasks[@]}"; then
      record PASS "Gradle tests/lint/build" "tasks completed: ${gradle_tasks[*]}"
    else
      gradle_rc=$?
      record FAIL "Gradle tests/lint/build" "Gradle failed (exit $gradle_rc): ${gradle_tasks[*]}"
    fi
  fi
fi

# Parse existing unit test XML (also under --skip-build).
if [ "$SKIP_GRADLE" -eq 1 ]; then
  : # already recorded SKIP above
else
  results_dir="$ROOT_ABS/app/build/test-results/testDebugUnitTest"
  if ! parse_test_results "$results_dir"; then
    record FAIL "Unit test results" "missing TEST-*.xml results under app/build/test-results/testDebugUnitTest/ (run Gradle tests, or omit --skip-build/--skip-gradle)"
  else
    detail="$(test_summary_detail)"
    if [ "$TEST_TOTAL" -eq 0 ]; then
      record FAIL "Unit test results" "$detail (no tests recorded)"
    elif [ "$TEST_FAILURES" -gt 0 ] || [ "$TEST_ERRORS" -gt 0 ]; then
      record FAIL "Unit test results" "$detail"
    else
      record PASS "Unit test results" "$detail"
    fi
  fi
fi

# ---- 6. Live WebDAV matrix -------------------------------------------------

pick_free_port() {
  local attempt port
  for attempt in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17 18 19 20; do
    port=$((20000 + (RANDOM % 30000)))
    if ! (exec 3<>"/dev/tcp/127.0.0.1/$port") 2>/dev/null; then
      printf '%s\n' "$port"
      return 0
    fi
  done
  return 1
}

run_live_webdav() {
  ensure_project_env || true
  if [ "$ENV_OK" -ne 1 ]; then
    record SKIP "Live WebDAV matrix" "skipped: project environment validation failed"
    return 0
  fi
  if [ ! -f "$ROOT_ABS/gradlew" ]; then
    record FAIL "Live WebDAV matrix" "gradlew not found at $ROOT_ABS/gradlew"
    return 0
  fi

  LIVE_TMPDIR="$(mktemp -d "${TMPDIR:-/tmp}/webdav-release-check-live.XXXXXX")" || {
    record FAIL "Live WebDAV matrix" "could not create temporary directory"
    LIVE_TMPDIR=""
    return 0
  }
  local server_root="$LIVE_TMPDIR/webdav-root"
  mkdir -p "$server_root"
  local port=""
  if ! port="$(pick_free_port)"; then
    record FAIL "Live WebDAV matrix" "could not find a free localhost port for rclone"
    stop_live_server
    return 0
  fi

  rclone serve webdav "$server_root" --addr "127.0.0.1:$port" \
    --user testuser --pass testpass >"$LIVE_TMPDIR/rclone.log" 2>&1 &
  LIVE_RCLONE_PID=$!

  local ready=0 attempt probe_rc=0 probe_status="" probe_err=""
  local attempts="${RELEASE_CHECK_LIVE_READY_ATTEMPTS:-30}"
  local interval="${RELEASE_CHECK_LIVE_READY_INTERVAL:-1}"
  local attempts_done=0
  local curl_err_file="$LIVE_TMPDIR/curl-readiness.err"
  for ((attempt = 1; attempt <= attempts; attempt++)); do
    attempts_done=$attempt
    if ! kill -0 "$LIVE_RCLONE_PID" 2>/dev/null; then
      break
    fi
    probe_status=""
    probe_rc=0
    probe_err=""
    probe_status="$(curl -sS --fail --connect-timeout 2 --max-time 2 \
      -o /dev/null -w '%{http_code}' -u testuser:testpass \
      -X PROPFIND -H "Depth: 0" "http://127.0.0.1:$port/" 2>"$curl_err_file")" || probe_rc=$?
    if [ "$probe_rc" -eq 0 ] && { [ "$probe_status" = "207" ] || [ "$probe_status" = "200" ]; }; then
      ready=1
      break
    fi
    probe_err="$(head -n 1 "$curl_err_file" 2>/dev/null || true)"
    if [ "$attempt" -lt "$attempts" ]; then
      sleep "$interval"
    fi
  done

  if [ "$ready" -ne 1 ]; then
    local diag="curl_exit=$probe_rc http_status=${probe_status:-none} attempts=$attempts_done"
    if [ -n "$probe_err" ]; then
      diag="$diag curl_error=$probe_err"
    fi
    if ! kill -0 "$LIVE_RCLONE_PID" 2>/dev/null; then
      diag="$diag rclone_exited_early=yes"
    fi
    record FAIL "Live WebDAV matrix" "rclone WebDAV server did not become ready on 127.0.0.1:$port ($diag)"
    stop_live_server
    return 0
  fi

  printf '==> Running live WebDAV tests against rclone on 127.0.0.1:%s\n' "$port"
  setup_gradle_cmd
  local live_args=(:app:testDebugUnitTest --tests com.webdavsync.LiveWebDavTest)
  local gradle_rc=0
  if (cd "$ROOT_ABS" && \
        WEBDAV_TEST_URL="http://127.0.0.1:$port" \
        WEBDAV_TEST_USER="testuser" \
        WEBDAV_TEST_PASSWORD="testpass" \
        "${GRADLE_CMD[@]}" "${live_args[@]}" --no-daemon --console=plain); then
    :
  else
    gradle_rc=$?
    record FAIL "Live WebDAV matrix" "LiveWebDavTest Gradle run failed (exit $gradle_rc)"
    stop_live_server
    return 0
  fi

  local results_dir="$ROOT_ABS/app/build/test-results/testDebugUnitTest"
  if ! parse_test_results "$results_dir"; then
    record FAIL "Live WebDAV matrix" "missing TEST-*.xml results after LiveWebDavTest run"
  else
    local detail
    detail="$(test_summary_detail)"
    if [ "$TEST_TOTAL" -eq 0 ]; then
      record FAIL "Live WebDAV matrix" "$detail (no live tests recorded)"
    elif [ "$TEST_FAILURES" -gt 0 ] || [ "$TEST_ERRORS" -gt 0 ]; then
      record FAIL "Live WebDAV matrix" "$detail"
    else
      record PASS "Live WebDAV matrix" "$detail"
    fi
  fi
  stop_live_server
}

if [ "$SKIP_LIVE" -eq 1 ]; then
  record SKIP "Live WebDAV matrix" "--skip-live"
elif [ "$SKIP_GRADLE" -eq 1 ] || [ "$SKIP_BUILD" -eq 1 ]; then
  record SKIP "Live WebDAV matrix" "requires Gradle test run; skipped by --skip-gradle/--skip-build"
elif ! command -v rclone >/dev/null 2>&1; then
  record FAIL "Live WebDAV matrix" "rclone not found in PATH; install rclone or re-run with --skip-live"
elif ! command -v curl >/dev/null 2>&1; then
  record FAIL "Live WebDAV matrix" "curl not found in PATH; install curl or re-run with --skip-live"
else
  run_live_webdav
fi

# ---- 7. APK verification ---------------------------------------------------

resolve_apk_path() {
  if [ -z "$APK_ARG" ]; then
    printf '%s\n' "$ROOT_ABS/app/build/outputs/apk/release/app-release.apk"
    return 0
  fi
  case "$APK_ARG" in
    /*) printf '%s\n' "$APK_ARG" ;;
    *)
      if [ -e "$ROOT_ABS/$APK_ARG" ]; then
        printf '%s\n' "$ROOT_ABS/$APK_ARG"
      elif [ -e "$CALLER_PWD/$APK_ARG" ]; then
        printf '%s\n' "$CALLER_PWD/$APK_ARG"
      else
        printf '%s\n' "$ROOT_ABS/$APK_ARG"
      fi
      ;;
  esac
}

find_apksigner() {
  local candidate=""
  if [ -n "${APKSIGNER:-}" ]; then
    if [ -f "$APKSIGNER" ]; then
      printf '%s\n' "$APKSIGNER"
      return 0
    fi
    candidate="$(command -v "$APKSIGNER" 2>/dev/null || true)"
    if [ -n "$candidate" ]; then
      printf '%s\n' "$candidate"
      return 0
    fi
    return 1
  fi
  local sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
  [ -n "$sdk" ] || return 1
  [ -d "$sdk/build-tools" ] || return 1
  local d name entries=()
  for d in "$sdk"/build-tools/*; do
    [ -d "$d" ] || continue
    [ -f "$d/apksigner" ] || continue
    name="${d##*/}"
    entries+=("$name"$'\t'"$d/apksigner")
  done
  [ "${#entries[@]}" -gt 0 ] || return 1
  local latest=""
  latest="$(printf '%s\n' "${entries[@]}" | awk -F '\t' '
    function cmpver(a, b,   pa, pb, na, nb, n, i, x, y, ma, mb, sa, sb) {
      na = split(a, pa, ".")
      nb = split(b, pb, ".")
      n = (na > nb ? na : nb)
      for (i = 1; i <= n; i++) {
        x = (i <= na ? pa[i] : "0")
        y = (i <= nb ? pb[i] : "0")
        if (match(x, /^[0-9]+/)) {
          ma = substr(x, 1, RLENGTH)
          sa = substr(x, RLENGTH + 1)
        } else {
          ma = "0"; sa = x
        }
        if (match(y, /^[0-9]+/)) {
          mb = substr(y, 1, RLENGTH)
          sb = substr(y, RLENGTH + 1)
        } else {
          mb = "0"; sb = y
        }
        sub(/^0+/, "", ma); if (ma == "") ma = "0"
        sub(/^0+/, "", mb); if (mb == "") mb = "0"
        if (length(ma) != length(mb)) return (length(ma) < length(mb)) ? -1 : 1
        if (ma != mb) return ((ma + 0) < (mb + 0)) ? -1 : 1
        if (sa == "" && sb != "") return 1
        if (sa != "" && sb == "") return -1
        if (sa != sb) return (sa < sb) ? -1 : 1
      }
      return 0
    }
    BEGIN { best = ""; bestpath = "" }
    {
      name = $1
      path = $2
      if (best == "" || cmpver(name, best) > 0) {
        best = name
        bestpath = path
      }
    }
    END { if (bestpath != "") print bestpath }
  ')"
  if [ -n "$latest" ] && [ -f "$latest" ]; then
    printf '%s\n' "$latest"
    return 0
  fi
  return 1
}

run_apksigner_verify() {
  local signer="$1" apk="$2"
  local shebang=""
  if [ -f "$signer" ]; then
    shebang="$(head -n 1 "$signer" 2>/dev/null || true)"
  fi
  case "$shebang" in
    *bash*)
      # NixOS has no /bin/bash shebang target; call through bash explicitly.
      bash "$signer" verify --print-certs "$apk"
      ;;
    *)
      "$signer" verify --print-certs "$apk"
      ;;
  esac
}

verify_apk_checksum_files() {
  local apk_path="$1" apk_sha="$2"
  local apk_dir base
  apk_dir="$(dirname "$apk_path")"
  base="$(basename "$apk_path")"
  local candidates=()
  if [ -f "$apk_dir/SHA256SUMS" ]; then candidates+=("$apk_dir/SHA256SUMS"); fi
  if [ -f "$apk_dir/.SHA256SUMS" ]; then candidates+=("$apk_dir/.SHA256SUMS"); fi
  if [ -f "$apk_path.sha256" ]; then candidates+=("$apk_path.sha256"); fi
  if [ "${#candidates[@]}" -eq 0 ]; then
    record SKIP "APK checksum file" "no sibling SHA256SUMS/.SHA256SUMS found for $base; computed hash printed only"
    return 0
  fi
  local candidate
  for candidate in "${candidates[@]}"; do
    if awk -v expected="$apk_sha" -v base="$base" '
      function basename(p,   parts, n) {
        n = split(p, parts, "/")
        return parts[n]
      }
      /^[[:space:]]*$/ { next }
      /^[[:space:]]*#/ { next }
      {
        line=$0
        gsub(/\r/, "", line)
        sub(/^[[:space:]]+/, "", line)
        n=split(line, fields, /[[:space:]]+/)
        if (n >= 2 && tolower(fields[1]) == tolower(expected)) {
          fname=fields[2]
          sub(/^\*/, "", fname)
          sub(/^\.\//, "", fname)
          bn=basename(fname)
          if (bn == base || bn == "app-release.apk" || fname == base || fname == "app-release.apk") {
            found=1
            exit
          }
        }
      }
      END { exit found ? 0 : 1 }
    ' "$candidate"; then
      record PASS "APK checksum file" "$candidate contains matching SHA-256 for $base"
    else
      record FAIL "APK checksum file" "$candidate does not contain expected SHA-256 $apk_sha for $base"
    fi
  done
}

parse_apksigner_cert_lines() {
  # Parses `apksigner verify --print-certs` stdout on stdin and emits unique
  # signer certificate lines as tab-separated records:
  #   DN<TAB><CN><TAB><full DN>
  #   SHA256<TAB><digest>
  # Supports both `Signer #N certificate ...` (v1) and
  # `Vx.y Signer: certificate ...` (v2/v3) formats, accepts spacing variants,
  # ignores SHA-1/MD5 digest lines, and de-duplicates repeated DNs/digests
  # (e.g. when apksigner prints both v1 and v3 signer blocks for one cert).
  awk '
    function trim(s) {
      sub(/^[[:space:]]+/, "", s)
      sub(/[[:space:]]+$/, "", s)
      return s
    }
    function hexval(h,    i, c, v, n) {
      n = 0
      for (i = 1; i <= length(h); i++) {
        c = tolower(substr(h, i, 1))
        if (c >= "0" && c <= "9") v = index("0123456789", c) - 1
        else if (c >= "a" && c <= "f") v = index("abcdef", c) + 9
        else return -1
        n = n * 16 + v
      }
      return n
    }
    function unescape_value(s,    out, i, n, c, pair, val) {
      out = ""
      i = 1
      n = length(s)
      while (i <= n) {
        c = substr(s, i, 1)
        if (c == "\\" && i < n) {
          pair = substr(s, i + 1, 2)
          if (length(pair) == 2 && pair ~ /^[0-9A-Fa-f][0-9A-Fa-f]$/) {
            val = hexval(pair)
            if (val > 0) out = out sprintf("%c", val)
            i += 3
            continue
          }
          out = out substr(s, i + 1, 1)
          i += 2
          continue
        }
        out = out c
        i++
      }
      return out
    }
    function extract_cn(dn,    i, n, c, esc, quote, start, part, eq, name, val) {
      n = length(dn)
      esc = 0
      quote = 0
      start = 1
      for (i = 1; i <= n + 1; i++) {
        c = (i <= n ? substr(dn, i, 1) : ",")
        if (esc) { esc = 0; continue }
        if (c == "\\") { esc = 1; continue }
        if (c == "\"") { quote = !quote; continue }
        if ((c == "," || c == "+") && !quote) {
          part = trim(substr(dn, start, i - start))
          start = i + 1
          eq = index(part, "=")
          if (eq > 0) {
            name = trim(substr(part, 1, eq - 1))
            val = trim(substr(part, eq + 1))
            if (tolower(name) == "cn") {
              val = unescape_value(val)
              if (length(val) >= 2 && substr(val, 1, 1) == "\"" && substr(val, length(val), 1) == "\"") {
                val = substr(val, 2, length(val) - 2)
              }
              return val
            }
          }
        }
      }
      return ""
    }
    function normalize_dn(dn,    s) {
      s = trim(dn)
      gsub(/[[:space:]]*,[[:space:]]*/, ",", s)
      return s
    }
    {
      line = $0
      sub(/\r$/, "", line)
      low = tolower(line)
      kind = ""
      tail = ""
      if (match(low, /^[[:space:]]*signer[[:space:]]*#[[:space:]]*[0-9]+[[:space:]]+certificate[[:space:]]+dn[[:space:]]*:/)) {
        kind = "DN"
        tail = substr(line, RLENGTH + 1)
      } else if (match(low, /^[[:space:]]*v[0-9]+(\.[0-9]+)*[[:space:]]+signer[[:space:]]*:[[:space:]]*certificate[[:space:]]+dn[[:space:]]*:/)) {
        kind = "DN"
        tail = substr(line, RLENGTH + 1)
      } else if (match(low, /^[[:space:]]*signer[[:space:]]*#[[:space:]]*[0-9]+[[:space:]]+certificate[[:space:]]+sha[[:space:]-]*256[[:space:]]+digest[[:space:]]*:/)) {
        kind = "SHA256"
        tail = substr(line, RLENGTH + 1)
      } else if (match(low, /^[[:space:]]*v[0-9]+(\.[0-9]+)*[[:space:]]+signer[[:space:]]*:[[:space:]]*certificate[[:space:]]+sha[[:space:]-]*256[[:space:]]+digest[[:space:]]*:/)) {
        kind = "SHA256"
        tail = substr(line, RLENGTH + 1)
      }
      if (kind == "") next
      value = trim(tail)
      if (value == "") next
      if (kind == "DN") {
        key = normalize_dn(value)
        if (key in dn_seen) next
        dn_seen[key] = 1
        printf "DN\t%s\t%s\n", extract_cn(value), value
      } else {
        key = tolower(value)
        if (key in sha_seen) next
        sha_seen[key] = 1
        printf "SHA256\t%s\n", value
      }
    }
  '
}

if [ "$SKIP_APK" -eq 1 ]; then
  record SKIP "APK verification" "--skip-apk"
else
  APK_PATH="$(resolve_apk_path)"
  if [ ! -f "$APK_PATH" ]; then
    record FAIL "APK artifact" "APK not found at $APK_PATH (build a signed release APK, pass --apk <path>, or use --skip-apk)"
    record SKIP "APK signature" "no APK artifact to verify"
    record SKIP "APK checksum file" "no APK artifact to verify"
  else
    apk_sha=""
    if command -v sha256sum >/dev/null 2>&1; then
      apk_sha="$(sha256sum "$APK_PATH" | awk '{print $1}')"
    elif command -v shasum >/dev/null 2>&1; then
      apk_sha="$(shasum -a 256 "$APK_PATH" | awk '{print $1}')"
    fi
    if [ -z "$apk_sha" ]; then
      record FAIL "APK artifact" "could not compute SHA-256 for $APK_PATH (need sha256sum or shasum)"
    else
      printf 'APK: %s\n' "$APK_PATH"
      printf 'APK SHA-256: %s\n' "$apk_sha"
      record PASS "APK artifact" "$APK_PATH exists; sha256=$apk_sha"
      verify_apk_checksum_files "$APK_PATH" "$apk_sha"

      ensure_project_env || true
      apksigner_bin=""
      if [ "$ENV_OK" -ne 1 ]; then
        record SKIP "APK signature" "project environment validation failed"
      elif ! apksigner_bin="$(find_apksigner)"; then
        record FAIL "APK signature" "apksigner not found (APKSIGNER=${APKSIGNER:-<unset>}); set APKSIGNER or ANDROID_HOME with build-tools"
      else
        signer_output=""
        signer_rc=0
        if signer_output="$(run_apksigner_verify "$apksigner_bin" "$APK_PATH" 2>&1)"; then
          parsed_signers="$(printf '%s\n' "$signer_output" | parse_apksigner_cert_lines)"
          dn_count=0
          sha_count=0
          cert_ok=1
          actual_cns=""
          cert_sha_lines=""
          while IFS=$'\t' read -r rec_kind rec_val rec_dn; do
            case "$rec_kind" in
              DN)
                cn="$rec_val"
                dn="$rec_dn"
                printf 'Cert DN: %s\n' "$dn"
                if [ -n "$actual_cns" ]; then
                  actual_cns="$actual_cns, $cn"
                else
                  actual_cns="$cn"
                fi
                dn_count=$((dn_count + 1))
                if [ -z "$cn" ] || [ "$cn" != "$EXPECTED_CN" ]; then
                  cert_ok=0
                fi
                ;;
              SHA256)
                digest="$rec_val"
                printf 'Cert SHA-256: %s\n' "$digest"
                if [ -n "$cert_sha_lines" ]; then
                  cert_sha_lines="$cert_sha_lines, $digest"
                else
                  cert_sha_lines="$digest"
                fi
                sha_count=$((sha_count + 1))
                ;;
            esac
          done <<< "$parsed_signers"

          if [ "$dn_count" -eq 0 ]; then
            record FAIL "APK signature" "apksigner output contained no signer certificate DN (recognized 'Signer #N certificate DN:' and 'Vx.y Signer: certificate DN:')"
          elif [ "$sha_count" -eq 0 ]; then
            record FAIL "APK signature" "apksigner output contained no signer certificate SHA-256 digest (SHA-1/MD5 digest lines are ignored)"
          elif [ "$cert_ok" -eq 1 ]; then
            record PASS "APK signature" "certificate CN '$EXPECTED_CN' matches for $dn_count signer(s); cert SHA-256=$cert_sha_lines; apksigner=$apksigner_bin"
          else
            record FAIL "APK signature" "certificate CN mismatch: expected '$EXPECTED_CN', got '$actual_cns' ($dn_count signer(s); cert SHA-256=$cert_sha_lines)"
          fi
        else
          signer_rc=$?
          signer_err="$(printf '%s\n' "$signer_output" | head -n 5)"
          record FAIL "APK signature" "apksigner failed (exit $signer_rc): $signer_err"
        fi
      fi
    fi
  fi
fi

# ---- 8. Summary and optional report ---------------------------------------

SUMMARY="Summary: $PASS_COUNT passed, $FAIL_COUNT failed, $WARN_COUNT warnings, $SKIP_COUNT skipped"
printf '%s\n' "$SUMMARY"

FINAL_RC=0
if [ "$FAIL_COUNT" -gt 0 ]; then
  FINAL_RC=1
fi

if [ -n "$REPORT" ]; then
  report_dir="$(dirname "$REPORT")"
  mkdir -p "$report_dir" 2>/dev/null || true
  report_tmp=""
  if report_tmp="$(mktemp "${REPORT}.tmp.XXXXXX" 2>/dev/null)"; then
    {
      echo "# Release check report"
      echo "Root: $ROOT_ABS"
      echo "Generated: $(date '+%Y-%m-%d %H:%M:%S %Z' 2>/dev/null || echo unknown)"
      echo "Tag: ${TAG:-<none>}"
      echo "Version: ${VERSION_NAME:-<unknown>} (versionCode ${VERSION_CODE:-<unknown>})"
      echo "APK: ${APK_PATH:-<skipped>}"
      echo "APK SHA-256: ${apk_sha:-<not computed>}"
      echo
      if [ "${#CHECK_LINES[@]}" -gt 0 ]; then
        printf '%s\n' "${CHECK_LINES[@]}"
      fi
      echo
      echo "$SUMMARY"
    } > "$report_tmp"
    if mv "$report_tmp" "$REPORT"; then
      echo "Report written: $REPORT"
      rm -f "$report_tmp" 2>/dev/null || true
    else
      rm -f "$report_tmp" 2>/dev/null || true
      echo "release-check: failed to write report: $REPORT" >&2
      FINAL_RC=1
    fi
  else
    echo "release-check: failed to write report: $REPORT" >&2
    FINAL_RC=1
  fi
fi

exit "$FINAL_RC"

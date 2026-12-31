#!/usr/bin/env bash
#
# perf-harness.sh — ARCH-07 deterministic JVM performance harness runner.
#
# Runs only the pure-JVM PerformanceHarnessTest suite (no live WebDAV server,
# no network, no secrets), extracts per-test timings + PERF markers from the
# JUnit XML report, and prints/writes a small reproducible performance report.
# It never commits, pushes, edits sources or runs release/APK tasks.
#
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)"
ROOT="$(cd "$SCRIPT_DIR/.." && pwd -P)"
QUICK=0
REPORT=""
AMBIENT_ENV=0
TEST_CLASS="com.webdavsync.PerformanceHarnessTest"

if [ "${WEBDAV_PERF_QUICK:-}" = "1" ]; then
  QUICK=1
fi

usage() {
  cat <<'EOF'
Usage: scripts/perf-harness.sh [options]

Runs the ARCH-07 deterministic JVM performance harness:
  :app:testDebugUnitTest --tests com.webdavsync.PerformanceHarnessTest
with --rerun-tasks --no-daemon --console=plain, then prints a simple report of
test counts, per-test timings and the PERF|... benchmark markers emitted by
the tests. Thresholds are asserted inside the tests; the report is for local
baseline comparison and CI logs. No live server, network or secrets are used.

Options:
  --quick                  Run smaller fixture sizes (exports
                           WEBDAV_PERF_QUICK=1 to the test JVM) for a fast
                           sanity check. Default runs the full fixtures.
  --report <path>          Also write the report to <path> (relative paths are
                           resolved from the current directory; '-' = stdout).
  --root <dir>             Project root containing gradlew (default: the repo
                           root containing this script).
  --ambient-env, --no-project-env
                           Do not source apk-build/env.sh; use the ambient
                           JAVA_HOME/ANDROID_HOME toolchain.
  --help, -h               Show this help and exit.

Exit status: Gradle's exit status (0 on success, non-zero on test/compile
failure or missing results). Invalid arguments exit 2.
EOF
}

die_usage() {
  echo "perf-harness: $*" >&2
  echo "Try 'scripts/perf-harness.sh --help' for usage." >&2
  exit 2
}

while [ "$#" -gt 0 ]; do
  case "$1" in
    --help|-h) usage; exit 0 ;;
    --quick) QUICK=1; shift ;;
    --report)
      [ "$#" -ge 2 ] || die_usage "--report requires a value"
      [ -n "$2" ] || die_usage "--report requires a non-empty value"
      REPORT="$2"; shift 2
      ;;
    --report=*)
      REPORT="${1#*=}"; [ -n "$REPORT" ] || die_usage "--report requires a non-empty value"; shift
      ;;
    --root)
      [ "$#" -ge 2 ] || die_usage "--root requires a value"
      [ -n "$2" ] || die_usage "--root requires a non-empty value"
      ROOT="$2"; shift 2
      ;;
    --root=*)
      ROOT="${1#*=}"; [ -n "$ROOT" ] || die_usage "--root requires a non-empty value"; shift
      ;;
    --ambient-env|--no-project-env) AMBIENT_ENV=1; shift ;;
    --)
      shift
      [ "$#" -eq 0 ] || die_usage "unexpected positional argument: $1"
      ;;
    -*) die_usage "unknown option: $1" ;;
    *) die_usage "unexpected positional argument: $1" ;;
  esac
done

umask 022

if ! ROOT_ABS="$(cd "$ROOT" 2>/dev/null && pwd -P)"; then
  die_usage "project root not found: $ROOT"
fi
GRADLEW="$ROOT_ABS/gradlew"
if [ ! -f "$GRADLEW" ]; then
  echo "perf-harness: gradlew not found at $GRADLEW" >&2
  exit 2
fi

ENV_FILE="$ROOT_ABS/apk-build/env.sh"
if [ "$AMBIENT_ENV" -ne 1 ] && [ -f "$ENV_FILE" ]; then
  echo "perf-harness: sourcing $ENV_FILE" >&2
  # shellcheck disable=SC1091
  set +u
  . "$ENV_FILE" >&2
  set -u
elif [ -z "${JAVA_HOME:-}" ]; then
  echo "perf-harness: warning: JAVA_HOME is unset and no apk-build/env.sh was sourced; using ambient PATH toolchain" >&2
fi

GRADLE_CMD=()
if [ -x "$GRADLEW" ]; then
  GRADLE_CMD=("$GRADLEW")
else
  GRADLE_CMD=(bash "$GRADLEW")
fi
if [ -n "${WEBDAV_AAPT2_OVERRIDE:-}" ]; then
  extra=()
  # Match the documented unquoted $WEBDAV_AAPT2_OVERRIDE usage: split words.
  read -r -a extra <<< "$WEBDAV_AAPT2_OVERRIDE"
  if [ "${#extra[@]}" -gt 0 ]; then
    GRADLE_CMD+=("${extra[@]}")
  fi
fi

if [ "$QUICK" -eq 1 ]; then
  export WEBDAV_PERF_QUICK=1
else
  unset WEBDAV_PERF_QUICK || true
fi

RESULTS_DIR="$ROOT_ABS/app/build/test-results/testDebugUnitTest"
XML="$RESULTS_DIR/TEST-$TEST_CLASS.xml"
rm -f "$XML"

GRADLE_ARGS=(
  :app:testDebugUnitTest
  --tests "$TEST_CLASS"
  --rerun-tasks
  --no-daemon
  --console=plain
)

printf '==> perf-harness: %s %s (mode=%s)\n' \
  "${GRADLE_CMD[*]}" "${GRADLE_ARGS[*]}" "$(if [ "$QUICK" -eq 1 ]; then echo quick; else echo full; fi)" >&2

GRADLE_RC=0
set +e
(cd "$ROOT_ABS" && "${GRADLE_CMD[@]}" "${GRADLE_ARGS[@]}")
GRADLE_RC=$?
set -e

TEST_TOTAL=0
TEST_PASSED=0
TEST_FAILED=0
TEST_SKIPPED=0
SUITE_TIME="unknown"
TEST_CASES=""
PERF_LINES=""

xml_attr() {
  # xml_attr <file> <attribute>
  local file="$1" key="$2" line
  line="$(grep -m1 '<testsuite ' "$file" 2>/dev/null || true)"
  [ -n "$line" ] || { printf ''; return 0; }
  printf '%s\n' "$line" | sed -n "s/.*[[:space:]]$key=\"\([^\"]*\)\".*/\1/p"
}

if [ -f "$XML" ]; then
  TEST_TOTAL="$(xml_attr "$XML" tests)"; TEST_TOTAL="${TEST_TOTAL:-0}"
  TEST_FAILED_RAW="$(xml_attr "$XML" failures)"; TEST_FAILED_RAW="${TEST_FAILED_RAW:-0}"
  TEST_ERRORS_RAW="$(xml_attr "$XML" errors)"; TEST_ERRORS_RAW="${TEST_ERRORS_RAW:-0}"
  TEST_SKIPPED="$(xml_attr "$XML" skipped)"; TEST_SKIPPED="${TEST_SKIPPED:-0}"
  SUITE_TIME="$(xml_attr "$XML" time)"; SUITE_TIME="${SUITE_TIME:-unknown}"
  TEST_FAILED=$(( ${TEST_FAILED_RAW:-0} + ${TEST_ERRORS_RAW:-0} ))
  TEST_PASSED=$(( TEST_TOTAL - TEST_FAILED - TEST_SKIPPED ))
  if [ "$TEST_PASSED" -lt 0 ]; then TEST_PASSED=0; fi

  TEST_CASES="$(
    grep '<testcase ' "$XML" | awk '
      {
        name = ""; time = ""
        if (match($0, /name="[^"]*"/)) {
          name = substr($0, RSTART + 6, RLENGTH - 7)
        }
        if (match($0, /time="[^"]*"/)) {
          time = substr($0, RSTART + 6, RLENGTH - 7)
        }
        if (name != "") {
          printf "  - %s: %ss\n", name, (time == "" ? "?" : time)
        }
      }
    '
  )"
  PERF_LINES="$(
    grep -E '^PERF(_NOTE)?\|' "$XML" 2>/dev/null | sed 's/&amp;/\&/g; s/&lt;/</g; s/&gt;/>/g; s/&quot;/"/g' || true
  )"
fi

TIMESTAMP="$(date '+%Y-%m-%d %H:%M:%S %Z' 2>/dev/null || date)"
MODE="full"
if [ "$QUICK" -eq 1 ]; then MODE="quick (WEBDAV_PERF_QUICK=1)"; fi

format_report() {
  printf 'WebDAV Sync performance harness report (ARCH-07)\n'
  printf 'Generated: %s\n' "$TIMESTAMP"
  printf 'Mode: %s\n' "$MODE"
  printf 'Task: :app:testDebugUnitTest --tests %s (--rerun-tasks --no-daemon --console=plain)\n' "$TEST_CLASS"
  printf 'Gradle exit: %s\n' "$GRADLE_RC"
  if [ -f "$XML" ]; then
    printf 'Test results: total=%s passed=%s failed=%s skipped=%s suite_time=%ss\n' \
      "$TEST_TOTAL" "$TEST_PASSED" "$TEST_FAILED" "$TEST_SKIPPED" "$SUITE_TIME"
    printf 'Per-test timings (from JUnit XML):\n'
    if [ -n "$TEST_CASES" ]; then
      printf '%s\n' "$TEST_CASES"
    else
      printf '  (none)\n'
    fi
    printf 'Benchmark markers:\n'
    if [ -n "$PERF_LINES" ]; then
      printf '%s\n' "$PERF_LINES"
    else
      printf '  (none captured)\n'
    fi
  else
    printf 'Test results: MISSING (%s was not produced; Gradle failed before/while running %s)\n' \
      "app/build/test-results/testDebugUnitTest/TEST-$TEST_CLASS.xml" "$TEST_CLASS"
  fi
  printf 'Thresholds: enforced by the tests (generous regression ceilings; see PerformanceHarnessTest.kt)\n'
  printf 'Notes: deterministic pure-JVM fixtures only; no live WebDAV server or secrets.\n'
}

REPORT_TEXT="$(format_report)"

if [ -n "$REPORT" ] && [ "$REPORT" != "-" ]; then
  REPORT_DIR="$(dirname "$REPORT")"
  if [ "$REPORT_DIR" != "." ] && [ ! -d "$REPORT_DIR" ]; then
    mkdir -p "$REPORT_DIR"
  fi
  printf '%s\n' "$REPORT_TEXT" > "$REPORT"
  echo "perf-harness: wrote report to $REPORT" >&2
fi
printf '%s\n' "$REPORT_TEXT"

if [ "$GRADLE_RC" -ne 0 ]; then
  exit "$GRADLE_RC"
fi
if [ ! -f "$XML" ]; then
  echo "perf-harness: missing test result XML for $TEST_CLASS" >&2
  exit 1
fi
if [ "${TEST_FAILED:-0}" -gt 0 ] || [ "${TEST_TOTAL:-0}" -eq 0 ]; then
  exit 1
fi
exit 0

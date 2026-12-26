#!/usr/bin/env bash
#
# Source this to build APKs on this host:
#   . apk-build/env.sh
#   ./gradlew :app:assembleDebug $WEBDAV_AAPT2_OVERRIDE --no-daemon
#
# It exports JAVA_HOME / ANDROID_HOME / ANDROID_SDK_ROOT / WEBDAV_AAPT2_OVERRIDE
# and runs apk-build/setup-env.sh first if the environment is missing or was
# lost to a reboot. On this host it reuses the shared toolchain directory
# built for the reference MCQ project (/tmp/mcq-apk-env) when present.

if [ -n "${WEBDAV_APK_ENV_DIR:-}" ]; then
  ENV_DIR="$WEBDAV_APK_ENV_DIR"
elif [ -x /tmp/mcq-apk-env/jdk17/bin/java ] && [ -x /tmp/mcq-apk-env/aapt2/aapt2 ]; then
  ENV_DIR=/tmp/mcq-apk-env
else
  ENV_DIR=/tmp/webdav-sync-apk-env
fi
SDK="${WEBDAV_ANDROID_SDK:-$HOME/android-sdk}"

_here="$(cd "$(dirname "${BASH_SOURCE[0]:-$0}")" && pwd)"

if [ ! -x "$ENV_DIR/aapt2/aapt2" ] || [ ! -x "$ENV_DIR/jdk17/bin/java" ]; then
  echo "env.sh: environment missing — running setup-env.sh"
  sh "$_here/setup-env.sh"
fi

export JAVA_HOME="$ENV_DIR/jdk17"
export ANDROID_HOME="$SDK"
export ANDROID_SDK_ROOT="$SDK"
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/platform-tools:$ANDROID_HOME/cmdline-tools/latest/bin:$PATH"

# Pass unquoted on the gradlew command line; empty on native-x86 hosts.
export WEBDAV_AAPT2_OVERRIDE="-Pandroid.aapt2FromMavenOverride=$ENV_DIR/aapt2/aapt2"

echo "webdav-sync env: JAVA_HOME=$JAVA_HOME"
echo "webdav-sync env: ANDROID_HOME=$ANDROID_HOME"
echo "webdav-sync env: WEBDAV_AAPT2_OVERRIDE=$WEBDAV_AAPT2_OVERRIDE"

#!/bin/bash
# Run E2E instrumentation tests on the running emulator, without the rest of tools/check.sh.
#   tools/e2e.sh Class[#method][,Class[#method]…]  (short names prefixed with io.github.stremioauto.)
#   tools/e2e.sh all                               every E2E test
#   LIVE=1 tools/e2e.sh …                          enable live-network E2E tests
#   tools/e2e.sh --stop                            stop an in-progress E2E run
set -uo pipefail
cd "$(dirname "$0")/.."
. tools/env.sh

export ANDROID_SERIAL="${ANDROID_SERIAL:-$(adb devices | sed -n 's/^\(emulator-[0-9]*\)[[:space:]]*device$/\1/p' | sed -n 1p)}"
[ -n "$ANDROID_SERIAL" ] || { echo "e2e: no emulator (tools/emulator.sh up)" >&2; exit 1; }

if [ "${1:-}" = "--stop" ]; then
  pkill -f "tools/check.sh" 2>/dev/null || true
  pkill -f "connectedDebugAndroidTest" 2>/dev/null || true
  for p in androidx.test.orchestrator androidx.test.services io.github.stremioauto.debug.test io.github.stremioauto.debug io.github.stremioauto; do
    adb shell am force-stop "$p" 2>/dev/null || true
  done
  adb shell "pkill -f 'am instrument'" 2>/dev/null || true
  echo "e2e: stopped"
  exit 0
fi

[ $# -ge 1 ] || { echo "usage: tools/e2e.sh Class[#method][,…] | all | --stop" >&2; exit 2; }

adb shell 'rm -rf /sdcard/Download/stremio-auto-e2e'

args=()
if [ "$1" != "all" ]; then
  classes="$(python3 -c "import sys; print(','.join(c if c.startswith('io.github.stremioauto.') else 'io.github.stremioauto.' + c for c in sys.argv[1].split(',')))" "$1")"
  args+=("-Pandroid.testInstrumentationRunnerArguments.class=$classes")
fi
if [ -n "${LIVE:-}" ] && [ "${LIVE}" != "0" ]; then
  args+=("-Pandroid.testInstrumentationRunnerArguments.live=1")
fi

mkdir -p app/build
fail=0
./gradlew --console=plain :app:connectedDebugAndroidTest ${args[@]+"${args[@]}"} >app/build/e2e.log 2>&1 || fail=1
grep -E "FAILED|BUILD|AssertionError|Exception:|^e: " app/build/e2e.log | grep -v "^stremio_auto(AVD)" | cut -c1-400 || true

rm -rf app/build/e2e-shots
mkdir -p app/build/e2e-shots
for f in $(adb shell 'ls /sdcard/Download/stremio-auto-e2e/ 2>/dev/null' | tr -d '\r'); do
  case "$f" in
    *.png) adb pull "/sdcard/Download/stremio-auto-e2e/$f" app/build/e2e-shots/ >/dev/null ;;
  esac
done
ls app/build/e2e-shots 2>/dev/null || true

[ $fail = 1 ] && adb logcat -d -s E2E 2>/dev/null | grep "screen:" | tail -2 | cut -c1-1500 || true
exit $fail

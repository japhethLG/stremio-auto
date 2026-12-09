#!/bin/bash
# Full verification suite:
#   1. Emulator up (left running unless --down is passed)
#   2. JVM unit tests (:app:testDebugUnitTest)
#   3. Release APK build (:app:assembleRelease -> StremioAuto.apk)
#   4. Instrumentation E2E tests (:app:connectedDebugAndroidTest)
#   5. Pull screenshots from /sdcard/Download/stremio-auto-e2e -> app/build/e2e-shots
#   6. Release APK smoke test on emulator
#   7. Combined unit + androidTest summary
#
#   tools/check.sh [--down]
#   E2E=Class[#method][,…]  run only matching E2E test(s)
#   LIVE=1                  enable live-network E2E tests
set -uo pipefail
cd "$(dirname "$0")/.."
. tools/env.sh

fail=0
step() { echo; echo "==> $*"; }

step "emulator"
tools/emulator.sh up || exit 1
export ANDROID_SERIAL="${ANDROID_SERIAL:-$(adb devices | sed -n 's/^\(emulator-[0-9]*\)[[:space:]]*device$/\1/p' | sed -n 1p)}"
[ -n "$ANDROID_SERIAL" ] || { echo "check: no emulator found" >&2; exit 1; }

step "unit tests"
./gradlew --console=plain -q :app:testDebugUnitTest || fail=1

step "release build"
./gradlew --console=plain -q :app:assembleRelease || fail=1

step "e2e tests on the emulator"
adb shell 'rm -rf /sdcard/Download/stremio-auto-e2e'
args=()
if [ -n "${E2E:-}" ]; then
  classes="$(python3 -c "import sys; print(','.join(c if c.startswith('io.github.stremioauto.') else 'io.github.stremioauto.' + c for c in sys.argv[1].split(',')))" "$E2E")"
  args+=("-Pandroid.testInstrumentationRunnerArguments.class=$classes")
fi
if [ -n "${LIVE:-}" ] && [ "${LIVE}" != "0" ]; then
  args+=("-Pandroid.testInstrumentationRunnerArguments.live=1")
fi
log=app/build/e2e.log
mkdir -p app/build
./gradlew --console=plain :app:connectedDebugAndroidTest ${args[@]+"${args[@]}"} >"$log" 2>&1 || fail=1
grep -E "FAILED|BUILD|AssertionError|Exception:|^e: " "$log" | grep -v "^stremio_auto(AVD)" || true

rm -rf app/build/e2e-shots
mkdir -p app/build/e2e-shots
for f in $(adb shell 'ls /sdcard/Download/stremio-auto-e2e/ 2>/dev/null' | tr -d '\r'); do
  case "$f" in
    *.png) adb pull "/sdcard/Download/stremio-auto-e2e/$f" app/build/e2e-shots/ >/dev/null ;;
  esac
done
ls app/build/e2e-shots | grep -q . && echo "screenshots: app/build/e2e-shots"

step "release smoke test"
if [ -f StremioAuto.apk ]; then
  adb logcat -c
  adb install -r StremioAuto.apk || fail=1
  adb shell am start -n io.github.stremioauto/.MainActivity || fail=1
  sleep 5
  pid="$(adb shell pidof io.github.stremioauto 2>/dev/null | tr -d '\r')"
  if [ -z "$pid" ]; then
    echo "smoke: io.github.stremioauto is not running after launch"
    fail=1
  else
    echo "smoke: io.github.stremioauto running (pid $pid)"
  fi
  if adb logcat -d *:E | grep -A 5 "FATAL EXCEPTION" | grep -q "io.github.stremioauto"; then
    echo "smoke: FATAL EXCEPTION detected for io.github.stremioauto"
    adb logcat -d *:E | grep -A 20 "FATAL EXCEPTION" | head -n 40
    fail=1
  fi
  adb uninstall io.github.stremioauto >/dev/null 2>&1 || true
else
  echo "smoke: StremioAuto.apk not found"
  fail=1
fi

python3 - <<'PY'
import glob, re
tot = fails = 0
xml_files = sorted(set(
    glob.glob("app/build/test-results/testDebugUnitTest/*.xml")
    + glob.glob("app/build/outputs/androidTest-results/connected/**/*.xml", recursive=True)
))
for f in xml_files:
    s = open(f).read()
    tot += len(re.findall(r"<testcase ", s))
    fails += len(re.findall(r"<(?:failure|error)\b", s))
print(f"\n{tot} tests, {fails} failed")
PY

if [ "${1:-}" = "--down" ]; then
  tools/emulator.sh down
fi
[ $fail = 0 ] && echo "check: OK" || { echo "check: FAILED"; exit 1; }

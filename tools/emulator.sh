#!/bin/bash
# The test emulator (AVD "stremio_auto", Android 15, Google APIs): headless, muted.
#   tools/emulator.sh up | down
# `up` makes the AVD if it's missing and waits until Android has booted.
set -euo pipefail
. "$(dirname "$0")/env.sh"

# The emulator's serial, and adb for it alone: other devices may be attached (a phone, a TV).
serial() { adb devices | sed -n 's/^\(emulator-[0-9]*\)[[:space:]]*device$/\1/p' | sed -n 1p; }
emu() { adb -s "$(serial)" "$@"; }

settle() {
  # no animations, a screen that stays on, and no first-run prompts in the way
  emu shell settings put global window_animation_scale 0
  emu shell settings put global transition_animation_scale 0
  emu shell settings put global animator_duration_scale 0
  emu shell svc power stayon true
  emu shell input keyevent KEYCODE_WAKEUP
  emu shell wm dismiss-keyguard || true
}

up() {
  if [ -n "$(serial)" ]; then
    echo "emulator: already running ($(serial))"
    settle
    return
  fi
  mkdir -p "$ANDROID_AVD_HOME"
  if [ ! -d "$ANDROID_AVD_HOME/stremio_auto.avd" ]; then
    echo no | "$ANDROID_HOME/cmdline-tools/latest/bin/avdmanager" create avd -n stremio_auto \
      -k "system-images;android-35;google_apis;arm64-v8a" -d pixel_7 >/dev/null
  fi
  nohup emulator -avd stremio_auto -no-window -no-audio -no-boot-anim -gpu swiftshader_indirect \
    -no-snapshot-save -netdelay none -netspeed full >"$ANDROID_AVD_HOME/emulator.log" 2>&1 </dev/null &
  for _ in $(seq 1 60); do [ -n "$(serial)" ] && break; sleep 1; done
  [ -n "$(serial)" ] || { echo "emulator: failed to appear in adb devices" >&2; exit 1; }
  for _ in $(seq 1 180); do
    [ "$(emu shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ] && break
    sleep 2
  done
  [ "$(emu shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ] || { echo "emulator: boot timed out" >&2; exit 1; }
  settle
  echo "emulator: up ($(serial))"
}

down() {
  adb devices | grep "^emulator-" | cut -f1 | while read -r d; do adb -s "$d" emu kill || true; done
  echo "emulator: down"
}

case "${1:-}" in
  up) up ;;
  down) down ;;
  *) echo "usage: $0 up|down" >&2; exit 2 ;;
esac

#!/usr/bin/env bash
# Drives the writer through each scenario while the observer logs what it can see.
set -euo pipefail
cd "$(dirname "$0")"
adb() { "$ANDROID_HOME/platform-tools/adb" "$@"; }
mark() { adb shell log -t PROBE "'=== $*'"; }
writer() {
  adb shell am start -n probe.writer/.W --es cmd "$1" > /dev/null
  sleep "$2"
}

api="$(adb shell getprop ro.build.version.sdk | tr -d '\r')"
adb logcat -G 8M
adb install -r -g out/writer.apk
adb install -r -g out/observer.apk
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard || true

start_observer() {
  adb shell am force-stop probe.observer
  adb shell am start-foreground-service -n probe.observer/.O > /dev/null
  sleep 4
}

mark "API $api: VIDEO, recorder set up in preview"
start_observer
writer prepare 4
mark "recorder set up, idle"
writer ready-video 8
mark "tap record"
writer start 4
mark "pause"
writer pause 4
mark "stop"
writer stop 4

mark "API $api: TIME LAPSE at 5 frames a second"
start_observer
writer prepare 0
writer ready-timelapse 0
mark "tap record"
writer start 6
mark "stop"
writer stop 4

mark "API $api: SLOW TIME LAPSE at one frame every 4 seconds"
start_observer
writer prepare 0
writer ready-slow-timelapse 0
mark "tap record"
writer start 24
mark "stop"
writer stop 6

adb shell "mount | grep -E ' /data | /storage/emulated '" || true
adb logcat -d -v time -s PROBE:V AndroidRuntime:E | tee /tmp/probe.log
grep -q 'OBSERVER poll' /tmp/probe.log
